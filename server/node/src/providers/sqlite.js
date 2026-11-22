// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// SQLite through better-sqlite3, reproducing what Microsoft.Data.Sqlite 11 reports.
//
// better-sqlite3 is synchronous: every call below runs on the event loop thread. Statements are prepared one at a
// time (lazily, as Microsoft.Data.Sqlite does), results are read with stmt.iterate() so the reader stays open on
// the connection, and 64-bit integers are read as BigInt (safeIntegers).

import Database from 'better-sqlite3';
import { NoticeSink } from './index.js';
import { splitStatements } from './sqlite-sql.js';
import { dbError, invalidOperation, argumentError, notSupported, ClientError } from '../errors.js';
import {
  V, Tag, NULL, formatTicks, formatTimeSpan, formatOffset, formatDecimal, formatDate, guidToString, guidToDotnetBytes,
  TICKS_PER_DAY, UNIX_EPOCH_TICKS, TICKS_PER_MS,
} from '../protocol/values.js';
import { DbType, IsolationLevel, ExecuteMode, Direction } from '../protocol/constants.js';
import { sqliteSchemaTable, sqliteColumnSchema, sqliteGetSchema } from './sqlite-schema.js';

const SQLITE_EXCEPTION = 'Microsoft.Data.Sqlite.SqliteException';

/** Result codes by name (sqlite3.h). better-sqlite3 reports the extended code's name. */
const PRIMARY = {
  OK: 0, ERROR: 1, INTERNAL: 2, PERM: 3, ABORT: 4, BUSY: 5, LOCKED: 6, NOMEM: 7, READONLY: 8, INTERRUPT: 9,
  IOERR: 10, CORRUPT: 11, NOTFOUND: 12, FULL: 13, CANTOPEN: 14, PROTOCOL: 15, EMPTY: 16, SCHEMA: 17, TOOBIG: 18,
  CONSTRAINT: 19, MISMATCH: 20, MISUSE: 21, NOLFS: 22, AUTH: 23, FORMAT: 24, RANGE: 25, NOTADB: 26, NOTICE: 27,
  WARNING: 28,
};
const EXTENDED = {
  ERROR_MISSING_COLLSEQ: 257, ERROR_RETRY: 513, ERROR_SNAPSHOT: 769, ERROR_RESERVESIZE: 1025, ERROR_KEY: 1281,
  ERROR_UNABLE: 1537, IOERR_READ: 266, IOERR_SHORT_READ: 522, IOERR_WRITE: 778, IOERR_FSYNC: 1034,
  IOERR_DIR_FSYNC: 1290, IOERR_TRUNCATE: 1546, IOERR_FSTAT: 1802, IOERR_UNLOCK: 2058, IOERR_RDLOCK: 2314,
  IOERR_DELETE: 2570, IOERR_BLOCKED: 2826, IOERR_NOMEM: 3082, IOERR_ACCESS: 3338, IOERR_CHECKRESERVEDLOCK: 3594,
  IOERR_LOCK: 3850, IOERR_CLOSE: 4106, IOERR_DIR_CLOSE: 4362, IOERR_SHMOPEN: 4618, IOERR_SHMSIZE: 4874,
  IOERR_SHMLOCK: 5130, IOERR_SHMMAP: 5386, IOERR_SEEK: 5642, IOERR_DELETE_NOENT: 5898, IOERR_MMAP: 6154,
  IOERR_GETTEMPPATH: 6410, IOERR_CONVPATH: 6666, IOERR_VNODE: 6922, IOERR_AUTH: 7178, IOERR_BEGIN_ATOMIC: 7434,
  IOERR_COMMIT_ATOMIC: 7690, IOERR_ROLLBACK_ATOMIC: 7946, IOERR_DATA: 8202, IOERR_CORRUPTFS: 8458,
  IOERR_IN_PAGE: 8714, LOCKED_SHAREDCACHE: 262, LOCKED_VTAB: 518, BUSY_RECOVERY: 261, BUSY_SNAPSHOT: 517,
  BUSY_TIMEOUT: 773, CANTOPEN_NOTEMPDIR: 270, CANTOPEN_ISDIR: 526, CANTOPEN_FULLPATH: 782, CANTOPEN_CONVPATH: 1038,
  CANTOPEN_DIRTYWAL: 1294, CANTOPEN_SYMLINK: 1550, CORRUPT_VTAB: 267, CORRUPT_SEQUENCE: 523, CORRUPT_INDEX: 779,
  READONLY_RECOVERY: 264, READONLY_CANTLOCK: 520, READONLY_ROLLBACK: 776, READONLY_DBMOVED: 1032,
  READONLY_CANTINIT: 1288, READONLY_DIRECTORY: 1544, ABORT_ROLLBACK: 516, CONSTRAINT_CHECK: 275,
  CONSTRAINT_COMMITHOOK: 531, CONSTRAINT_FOREIGNKEY: 787, CONSTRAINT_FUNCTION: 1043, CONSTRAINT_NOTNULL: 1299,
  CONSTRAINT_PRIMARYKEY: 1555, CONSTRAINT_TRIGGER: 1811, CONSTRAINT_UNIQUE: 2067, CONSTRAINT_VTAB: 2323,
  CONSTRAINT_ROWID: 2579, CONSTRAINT_PINNED: 2835, CONSTRAINT_DATATYPE: 3091, NOTICE_RECOVER_WAL: 283,
  NOTICE_RECOVER_ROLLBACK: 539, NOTICE_RBU: 795, WARNING_AUTOINDEX: 284, AUTH_USER: 279,
};

/** Converts a better-sqlite3 error into Microsoft.Data.Sqlite's SqliteException (or the BCL exception it throws). */
export function mapSqliteError(e) {
  if (e instanceof ClientError) return e;
  if (e && typeof e.code === 'string' && e.code.startsWith('SQLITE_')) {
    const name = e.code.slice(7);
    let extended = EXTENDED[name];
    let primary;
    if (extended != null) primary = extended & 0xff;
    else {
      primary = PRIMARY[name] ?? PRIMARY[name.split('_')[0]] ?? 1;
      extended = primary;
    }
    return dbError({
      message: `SQLite Error ${primary}: '${e.message}'.`,
      exceptionType: SQLITE_EXCEPTION,
      number: primary,
      isTransient: primary === 5 || primary === 6,
      properties: [['SqliteExtendedErrorCode', V.int32(extended)]],
    });
  }
  return e;
}

const STORAGE = { INTEGER: 'INTEGER', REAL: 'REAL', TEXT: 'TEXT', BLOB: 'BLOB' };
const FIELD_TYPE = { INTEGER: 'System.Int64', REAL: 'System.Double', TEXT: 'System.String', BLOB: 'System.Byte[]' };

function storageClassOf(v) {
  if (v === null || v === undefined) return null;
  if (typeof v === 'bigint') return 'INTEGER';
  if (typeof v === 'number') return 'REAL';
  if (typeof v === 'string') return 'TEXT';
  return 'BLOB';
}

/** Microsoft.Data.Sqlite's affinity rule for a type name (numeric affinity reads as TEXT). */
export function affinityOf(typeName) {
  const t = (typeName ?? '').toUpperCase();
  if (typeName == null) return 'BLOB';
  if (t.includes('INT')) return 'INTEGER';
  if (t.includes('CHAR') || t.includes('CLOB') || t.includes('TEXT')) return 'TEXT';
  if (t.includes('BLOB')) return 'BLOB';
  if (t.includes('REAL') || t.includes('FLOA') || t.includes('DOUB')) return 'REAL';
  return 'TEXT';
}

function cell(v) {
  switch (typeof v) {
    case 'bigint':
      return { t: Tag.Int64, v };
    case 'number':
      return { t: Tag.Double, v };
    case 'string':
      return { t: Tag.String, v };
    default:
      if (v === null || v === undefined) return NULL;
      return { t: Tag.Binary, v };
  }
}

// ------------------------------------------------------------------------------------------- parameter binding

const DBTYPE_INTEGER = new Set([DbType.Boolean, DbType.Byte, DbType.Int16, DbType.Int32, DbType.Int64, DbType.SByte, DbType.UInt16, DbType.UInt32, DbType.UInt64]);

/** SqliteType derived from DbType as SqliteParameter.DbType does. */
function sqliteTypeOf(dbType) {
  if (dbType === undefined) return 'TEXT';
  if (dbType === DbType.Binary) return 'BLOB';
  if (DBTYPE_INTEGER.has(dbType)) return 'INTEGER';
  if (dbType === DbType.Double || dbType === DbType.Single) return 'REAL';
  return 'TEXT';
}

function localTicks(tv) {
  // kind 2: the client's local clock; the server only knows the instant (documented deviation).
  if (tv.kind !== 2) return tv.v;
  const ms = Number((tv.v - UNIX_EPOCH_TICKS) / TICKS_PER_MS);
  const offsetMin = -new Date(ms).getTimezoneOffset();
  return tv.v + BigInt(offsetMin) * 600000000n;
}

const julian = (ticks) => Number(ticks) / Number(TICKS_PER_DAY) + 1721425.5;

/** "0.0###########################" formatting of a System.Decimal. */
export function dotnetDecimalText(unscaled, scale) {
  let s = formatDecimal(unscaled, scale);
  if (!s.includes('.')) return s + '.0';
  s = s.replace(/0+$/, '');
  if (s.endsWith('.')) s += '0';
  return s;
}

/** Converts a wire value to the value better-sqlite3 binds, as SqliteValueBinder binds the .NET value. */
function bindValue(p) {
  const tv = p.value;
  const sqliteType = p.dbType === undefined ? null : sqliteTypeOf(p.dbType);
  let out;
  switch (tv.t) {
    case Tag.Null:
      return null;
    case Tag.False:
      return 0n;
    case Tag.True:
      return 1n;
    case Tag.Byte:
    case Tag.SByte:
    case Tag.Int16:
    case Tag.UInt16:
    case Tag.Int32:
    case Tag.UInt32:
      return BigInt(tv.v);
    case Tag.Int64:
      return tv.v;
    case Tag.UInt64:
      return BigInt.asIntN(64, tv.v);
    case Tag.Single:
    case Tag.Double:
      return tv.v;
    case Tag.Decimal:
      out = dotnetDecimalText(tv.v, tv.scale);
      break;
    case Tag.String:
      out = tv.v;
      break;
    case Tag.Char:
      if (sqliteType === 'INTEGER') return BigInt(tv.v);
      out = String.fromCharCode(tv.v);
      break;
    case Tag.Guid:
      if (sqliteType === 'BLOB') out = guidToDotnetBytes(tv.v);
      else out = guidToString(tv.v).toUpperCase();
      break;
    case Tag.Binary:
      out = tv.v;
      break;
    case Tag.DateTime: {
      const ticks = localTicks(tv);
      if (sqliteType === 'REAL') return julian(ticks);
      out = formatTicks(ticks, { digits: 7, trimFraction: true });
      break;
    }
    case Tag.DateTimeOffset:
      if (sqliteType === 'REAL') return julian(tv.v - BigInt(tv.offset) * 600000000n);
      out = formatTicks(tv.v, { digits: 7, trimFraction: true }) + formatOffset(tv.offset);
      break;
    case Tag.TimeSpan:
      if (sqliteType === 'REAL') return Number(tv.v) / Number(TICKS_PER_DAY);
      out = formatTimeSpan(tv.v);
      break;
    case Tag.DateOnly:
      if (sqliteType === 'REAL') return julian(BigInt(tv.v) * TICKS_PER_DAY);
      out = formatDate(tv.v);
      break;
    case Tag.TimeOnly:
      if (sqliteType === 'REAL') return Number(tv.v) / Number(TICKS_PER_DAY);
      out = formatTicks(tv.v, { digits: 7, trimFraction: true }).slice(11);
      break;
    case Tag.Array:
      throw invalidOperation(`No mapping exists from object type ${arrayTypeName(tv)} to a known managed provider native type.`);
    default:
      throw invalidOperation('No mapping exists from object type to a known managed provider native type.');
  }
  if (p.size > 0) {
    if (typeof out === 'string' && out.length > p.size) out = out.slice(0, p.size);
    else if (Buffer.isBuffer(out) && out.length > p.size) out = out.subarray(0, p.size);
  }
  return out;
}

const ELEMENT_NAMES = {
  [Tag.True]: 'System.Boolean', [Tag.Byte]: 'System.Byte', [Tag.SByte]: 'System.SByte', [Tag.Int16]: 'System.Int16',
  [Tag.UInt16]: 'System.UInt16', [Tag.Int32]: 'System.Int32', [Tag.UInt32]: 'System.UInt32', [Tag.Int64]: 'System.Int64',
  [Tag.UInt64]: 'System.UInt64', [Tag.Single]: 'System.Single', [Tag.Double]: 'System.Double', [Tag.Decimal]: 'System.Decimal',
  [Tag.String]: 'System.String', [Tag.Char]: 'System.Char', [Tag.Guid]: 'System.Guid', [Tag.Binary]: 'System.Byte[]',
  [Tag.DateTime]: 'System.DateTime', [Tag.DateTimeOffset]: 'System.DateTimeOffset', [Tag.TimeSpan]: 'System.TimeSpan',
  [Tag.DateOnly]: 'System.DateOnly', [Tag.TimeOnly]: 'System.TimeOnly', [Tag.Null]: 'System.Object',
};

export function arrayTypeName(tv) {
  let n = ELEMENT_NAMES[tv.elementTag] ?? 'System.Object';
  if (tv.nullable) n = `System.Nullable\`1[${n}]`;
  return n + (tv.lengths.length === 1 ? '[]' : `[${','.repeat(tv.lengths.length - 1)}]`);
}

/**
 * Binds the command's parameters to one statement as Microsoft.Data.Sqlite does: each parameter is matched by
 * exact name, or (when its name has no prefix) by '@', '$' or ':' + name; every statement parameter must be bound.
 */
function bindParameters(stmtParams, parameters) {
  const values = new Map(); // statement parameter name -> bound value
  for (const p of parameters) {
    if (!p.name) throw invalidOperation('ParameterName must be set.');
    let match = null;
    if (stmtParams.includes(p.name)) match = p.name;
    else if (!'@$:'.includes(p.name[0])) {
      for (const prefix of ['@', '$', ':']) {
        if (stmtParams.includes(prefix + p.name)) {
          if (match) {
            throw invalidOperation(`Cannot bind the value for parameter '${p.name}' because multiple matching parameters were found in the command text. Specify the parameter name with the symbol prefix, e.g. '@${p.name}'.`);
          }
          match = prefix + p.name;
        }
      }
    }
    if (!match) continue;
    if (p.value === undefined) throw invalidOperation('Value must be set.');
    values.set(match, bindValue(p));
  }
  const missing = stmtParams.filter((n) => n === null || !values.has(n));
  if (missing.length > 0) {
    throw invalidOperation(`Must add values for the following parameters: ${missing.map((n) => n ?? '').join(', ')}`);
  }
  const named = {};
  const positional = [];
  for (const n of stmtParams) {
    const key = n.slice(1);
    if (/^\?\d+$/.test(n)) positional[parseInt(key, 10) - 1] = values.get(n);
    else named[key] = values.get(n);
  }
  const args = [];
  if (positional.length) args.push(...positional);
  if (stmtParams.some((n) => !/^\?\d+$/.test(n))) args.push(named);
  return args;
}

// ------------------------------------------------------------------------------------------- connection

export async function open(target, settings) {
  const c = new SqliteConnection(target, settings);
  c.open();
  return c;
}

class SqliteConnection extends NoticeSink {
  constructor(target, settings) {
    super();
    this.provider = 'sqlite';
    this.target = target;
    this.file = target.connection.file;
    this.options = settings.options ?? [];
    this.db = null;
    this.inTransaction = false;
    this.readers = new Set();
    this.dialect = {
      quotePrefix: '"',
      quoteSuffix: '"',
      parameterMarker: '@',
      supportsNamedParameters: true,
      supportsSavepoints: true,
      canCreateBatch: false,
    };
    this.busyTimeoutMs = 30000;
  }

  open() {
    const conn = this.target.connection;
    let foreignKeys = conn.foreignKeys;
    let recursiveTriggers = conn.recursiveTriggers;
    for (const { key, value } of this.options) {
      const v = value.trim().toLowerCase();
      if (key === 'Foreign Keys') foreignKeys = v === 'true' || v === '1' || v === 'yes';
      else if (key === 'Recursive Triggers') recursiveTriggers = v === 'true' || v === '1' || v === 'yes';
      else if (key === 'Default Timeout') this.busyTimeoutMs = Math.max(0, parseInt(value, 10) || 0) * 1000;
    }
    try {
      this.db = new Database(this.file, {
        readonly: conn.readonly === true,
        fileMustExist: conn.fileMustExist === true,
        timeout: this.busyTimeoutMs,
      });
    } catch (e) {
      throw mapSqliteError(e);
    }
    this.db.defaultSafeIntegers(true);
    if (foreignKeys !== undefined) this.db.pragma(`foreign_keys = ${foreignKeys ? 1 : 0}`);
    if (recursiveTriggers !== undefined) this.db.pragma(`recursive_triggers = ${recursiveTriggers ? 1 : 0}`);
    this.serverVersion = this.db.prepare('SELECT sqlite_version()').pluck().get();
    this.database = 'main';
    this.dataSource = this.file;
  }

  async close() {
    for (const r of [...this.readers]) r.dispose();
    this.readers.clear();
    if (this.db) {
      try {
        if (this.db.inTransaction) this.db.exec('ROLLBACK');
      } catch {
        // closing anyway
      }
      this.db.close();
      this.db = null;
    }
  }

  /** better-sqlite3 refuses writes while an iterator is open; open readers buffer their remaining rows first. */
  releaseIterators(except) {
    for (const r of this.readers) if (r !== except) r.materialize();
  }

  /** Runs a statement that is not part of a reader (transaction control). */
  run(sql) {
    this.releaseIterators(null);
    try {
      this.db.prepare(sql).run();
    } catch (e) {
      throw mapSqliteError(e);
    }
  }

  setBusyTimeout(seconds) {
    const ms = seconds > 0 ? seconds * 1000 : 0x7fffffff;
    if (ms !== this.currentBusy) {
      this.db.pragma(`busy_timeout = ${ms}`);
      this.currentBusy = ms;
    }
  }

  async execute(cmd) {
    if (this.inTransaction && !cmd.inTransaction) {
      throw invalidOperation('Execute requires the command to have a transaction object when the connection assigned to the command is in a pending local transaction.  The Transaction property of the command has not been initialized.');
    }
    if (cmd.type !== 1) throw argumentError(`The CommandType '${cmd.type === 4 ? 'StoredProcedure' : 'TableDirect'}' is not supported.`);
    if (!cmd.text) {
      const op = cmd.mode === ExecuteMode.NonQuery ? 'ExecuteNonQuery' : cmd.mode === ExecuteMode.Scalar ? 'ExecuteScalar' : 'ExecuteReader';
      throw invalidOperation(`${op} can only be called when CommandText is set. The current value is empty.`);
    }
    this.setBusyTimeout(cmd.timeout);
    const reader = new SqliteReader(this, cmd);
    this.readers.add(reader);
    try {
      reader.nextResult();
    } catch (e) {
      reader.dispose();
      throw e;
    }
    if (cmd.mode === ExecuteMode.Reader) return { reader };
    try {
      if (cmd.mode === ExecuteMode.Scalar) {
        const row = reader.fields.length > 0 ? reader.read() : null;
        const scalar = row ? row[0] : undefined;
        reader.close();
        return { scalar };
      }
      reader.close();
      return { recordsAffected: reader.recordsAffected };
    } finally {
      reader.dispose();
    }
  }

  async begin(level) {
    if (this.inTransaction) throw invalidOperation('SqliteConnection does not support nested transactions.');
    let sql;
    switch (level) {
      case IsolationLevel.Unspecified:
      case IsolationLevel.ReadCommitted:
      case IsolationLevel.RepeatableRead:
      case IsolationLevel.Serializable:
        sql = 'BEGIN IMMEDIATE;';
        break;
      case IsolationLevel.ReadUncommitted:
        sql = 'BEGIN;';
        break;
      default:
        throw argumentError(`The IsolationLevel '${isolationName(level)}' is not supported.`);
    }
    this.run(sql);
    this.inTransaction = true;
    return { isolationLevel: IsolationLevel.Serializable, supportsSavepoints: true };
  }

  async commit() {
    try {
      this.run('COMMIT;');
    } finally {
      this.inTransaction = !!this.db?.inTransaction;
    }
  }

  async rollback() {
    try {
      this.run('ROLLBACK;');
    } finally {
      this.inTransaction = !!this.db?.inTransaction;
    }
  }

  async rollbackTo(name) {
    this.run(`ROLLBACK TO SAVEPOINT "${name.replaceAll('"', '""')}";`);
  }

  async save(name) {
    this.run(`SAVEPOINT "${name.replaceAll('"', '""')}";`);
  }

  async release(name) {
    this.run(`RELEASE SAVEPOINT "${name.replaceAll('"', '""')}";`);
  }

  async changeDatabase() {
    throw notSupported('Specified method is not supported.');
  }

  async getSchema(collection, restrictions) {
    return sqliteGetSchema(this, collection, restrictions);
  }

  cancel() {
    // better-sqlite3 runs statements synchronously; nothing can be running while a cancel request is processed.
  }
}

function isolationName(level) {
  return Object.keys(IsolationLevel).find((k) => IsolationLevel[k] === level) ?? String(level);
}

// ------------------------------------------------------------------------------------------- reader

class SqliteReader {
  constructor(conn, cmd) {
    this.conn = conn;
    this.cmd = cmd;
    this.statements = splitStatements(cmd.text);
    this.next = 0;
    this.recordsAffected = -1;
    this.fields = [];
    this.hasRows = false;
    this.stmt = null;
    this.iter = null;
    this.buffer = null; // materialized rows
    this.peek = undefined; // first row, read when the result starts
    this.disposed = false;
  }

  addChanges(n) {
    this.recordsAffected = this.recordsAffected === -1 ? n : this.recordsAffected + n;
  }

  /** Advances to the next statement that returns columns, executing the others (SqliteDataReader.NextResult). */
  nextResult() {
    this.finishCurrent();
    const db = this.conn.db;
    while (this.next < this.statements.length) {
      const s = this.statements[this.next++];
      let stmt;
      try {
        stmt = db.prepare(s.sql);
      } catch (e) {
        throw mapSqliteError(e);
      }
      const args = bindParameters(s.params, this.cmd.parameters);
      if (stmt.reader) {
        stmt.raw(true);
        if (!stmt.readonly) this.conn.releaseIterators(this);
        this.totalBefore = stmt.readonly ? null : totalChanges(db);
        let first;
        try {
          this.iter = stmt.iterate(...args);
          first = this.iter.next();
        } catch (e) {
          this.iter = null;
          throw mapSqliteError(e);
        }
        this.stmt = stmt;
        this.peek = first.done ? null : first.value;
        this.hasRows = !first.done;
        if (first.done) this.endStatement();
        this.describe(stmt, this.peek);
        return true;
      }
      this.conn.releaseIterators(this);
      let info;
      try {
        info = stmt.run(...args);
      } catch (e) {
        throw mapSqliteError(e);
      }
      this.addChanges(info.changes);
    }
    this.fields = [];
    this.hasRows = false;
    this.stmt = null;
    return false;
  }

  describe(stmt, firstRow) {
    const cols = stmt.columns();
    this.fields = cols.map((c, i) => {
      const v = firstRow ? firstRow[i] : null;
      const sc = storageClassOf(v);
      let dataTypeName;
      if (c.type != null) {
        const p = c.type.indexOf('(');
        dataTypeName = p === -1 ? c.type : c.type.slice(0, p);
      } else dataTypeName = sc ?? 'BLOB';
      const fieldType = FIELD_TYPE[sc ?? affinityOf(c.type == null ? dataTypeName : dataTypeName)];
      return {
        name: c.name,
        dataTypeName,
        fieldType,
        dynamic: true,
        dataTypeFromValue: c.type == null,
        column: c,
        firstStorage: sc,
      };
    });
  }

  /** Ends the statement of the current result (adds the changes of data-modifying statements). */
  endStatement() {
    if (this.iter) {
      try {
        this.iter.return?.();
      } catch {
        // already finished
      }
      this.iter = null;
    }
    if (this.totalBefore != null) {
      this.addChanges(totalChanges(this.conn.db) - this.totalBefore);
      this.totalBefore = null;
    }
  }

  read() {
    if (this.peek !== undefined) {
      const r = this.peek;
      this.peek = undefined;
      if (r === null) return null;
      return r.map(cell);
    }
    if (this.buffer) {
      const r = this.buffer.shift();
      if (r !== undefined) return r.map(cell);
      if (this.pendingError) {
        const e = this.pendingError;
        this.pendingError = null;
        throw e;
      }
      return null;
    }
    if (!this.iter) return null;
    let n;
    try {
      n = this.iter.next();
    } catch (e) {
      this.iter = null;
      throw mapSqliteError(e);
    }
    if (n.done) {
      this.endStatement();
      return null;
    }
    return n.value.map(cell);
  }

  /** Buffers the rest of the current result so that the connection can run other statements. */
  materialize() {
    if (!this.iter) return;
    const rows = [];
    try {
      for (;;) {
        const n = this.iter.next();
        if (n.done) break;
        rows.push(n.value);
      }
    } catch (e) {
      this.pendingError = mapSqliteError(e);
    }
    this.iter = null;
    this.buffer = rows;
    this.endStatement();
  }

  finishCurrent() {
    this.peek = undefined;
    this.buffer = null;
    this.endStatement();
  }

  /** Closes the reader; remaining statements are executed (SqliteDataReader.Dispose). */
  close() {
    if (this.disposed) return;
    try {
      while (this.nextResult()) {
        // executes the remaining statements
      }
    } finally {
      this.dispose();
    }
  }

  dispose() {
    if (this.disposed) return;
    this.disposed = true;
    this.finishCurrent();
    this.conn.readers.delete(this);
  }

  schemaTable() {
    return sqliteSchemaTable(this.conn, this);
  }

  columnSchema() {
    return sqliteColumnSchema(this.conn, this);
  }
}

function totalChanges(db) {
  return Number(db.prepare('SELECT total_changes()').pluck().get());
}

export { SqliteConnection, SqliteReader, Direction };
