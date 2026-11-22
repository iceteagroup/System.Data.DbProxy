// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// MySQL / MariaDB through mysql2, reproducing what MySqlConnector 3 reports.
//
// mysql2 opens and authenticates the connection. Commands run through a small mysql2 "command" (RawQuery) that
// reads the text protocol itself: column definitions, raw row values (copied as bytes, so nothing is converted
// by mysql2), OK/EOF packets with warning counts and status flags. Rows are queued as they arrive and the
// connection is paused when the consumer falls behind, so a reader stays open on the connection.

import mysql from 'mysql2';
import { NoticeSink } from './index.js';
import { substitute, literal, normalizeName } from './mysql-sql.js';
import { dbError, invalidOperation, notSupported, canceledError, E_FAIL, ClientError } from '../errors.js';
import {
  V, NULL, Tag, ValueErrors, parseDecimal, dayNumber, TICKS_PER_DAY, guidFromString, toSystemDecimal,
} from '../protocol/values.js';
import { IsolationLevel, ExecuteMode, CommandBehavior, Direction } from '../protocol/constants.js';
import { mysqlSchemaTable, mysqlColumnSchema, mysqlGetSchema } from './mysql-schema.js';

const MYSQL_EXCEPTION = 'MySqlConnector.MySqlException';
const SERVER_MORE_RESULTS_EXISTS = 0x08;
const SERVER_STATUS_NO_BACKSLASH_ESCAPES = 0x200;
const OUT_PARAMETER_SENTINEL = '\b\v';
const TRANSIENT = new Set([1040, 1042, 1205, 1213, 1614]);
const HIGH_WATER = 2000;

/** Max bytes per character by collation id, per target (loaded once from information_schema). */
const charsetCache = new Map();

function mysqlError(errno, sqlState, message) {
  return dbError({
    message,
    exceptionType: MYSQL_EXCEPTION,
    number: errno,
    sqlState: sqlState || undefined,
    isTransient: TRANSIENT.has(errno),
  });
}

let RawPacketBase = null;

// ------------------------------------------------------------------------------------------------ raw command

/** A mysql2 command that sends COM_QUERY and hands every protocol event to the reader through a queue. */
class RawQuery {
  constructor(sql, conn) {
    this.sql = sql;
    this.conn = conn;
    this.queue = [];
    this.waiter = null;
    this.state = 'start';
    this.done = false;
  }

  push(m) {
    if (this.waiter) {
      const w = this.waiter;
      this.waiter = null;
      w(m);
    } else {
      this.queue.push(m);
      if (this.queue.length > HIGH_WATER && !this.conn.paused) {
        this.conn.paused = true;
        this.conn.my.pause();
      }
    }
  }

  next() {
    if (this.queue.length) {
      const m = this.queue.shift();
      if (this.conn.paused && this.queue.length < HIGH_WATER / 4) {
        this.conn.paused = false;
        setImmediate(() => this.conn.resumeQuietly());
      }
      return m;
    }
    if (this.conn.paused) {
      this.conn.paused = false;
      setImmediate(() => this.conn.resumeQuietly());
    }
    return new Promise((resolve) => {
      this.waiter = resolve;
    });
  }

  /** Fatal connection error (socket closed...). */
  onResult(err) {
    if (this.done) return;
    this.done = true;
    this.push({ type: 'fatal', error: err });
  }

  execute(packet, connection) {
    try {
      return this.step(packet, connection);
    } catch (e) {
      this.done = true;
      this.push({ type: 'fatal', error: e });
      return true;
    }
  }

  step(packet, connection) {
    if (this.state === 'start') {
      connection._resetSequenceId();
      const body = Buffer.isBuffer(this.sql) ? this.sql : Buffer.from(this.sql, 'utf8');
      const buf = Buffer.allocUnsafe(5 + body.length);
      buf[4] = 0x03; // COM_QUERY
      body.copy(buf, 5);
      connection.writePacket({
        buffer: buf,
        length: () => buf.length,
        writeHeader(seq) {
          buf.writeUIntLE(buf.length - 4, 0, 3);
          buf[3] = seq;
        },
      });
      this.state = 'header';
      return false;
    }
    if (packet.isError()) {
      const err = packet.asError(connection.clientEncoding);
      this.done = true;
      this.push({ type: 'error', errno: err.errno, sqlState: err.sqlState, message: err.sqlMessage ?? err.message });
      return true;
    }
    switch (this.state) {
      case 'header': {
        const first = packet.peekByte();
        if (first === 0x00) {
          packet.readInt8();
          const affectedRows = packet.readLengthCodedNumber();
          const insertId = packet.readLengthCodedNumber();
          const status = packet.readInt16();
          const warnings = packet.readInt16();
          this.conn.status = status;
          this.push({ type: 'ok', affectedRows, insertId, status, warnings });
          if (status & SERVER_MORE_RESULTS_EXISTS) return false;
          this.done = true;
          this.push({ type: 'done' });
          return true;
        }
        if (first === 0xfb) {
          // LOCAL INFILE request: refused (send an empty file)
          const empty = Buffer.alloc(4);
          connection.writePacket({ buffer: empty, length: () => 4, writeHeader(seq) { empty.writeUIntLE(0, 0, 3); empty[3] = seq; } });
          this.push({ type: 'error', errno: 0, sqlState: null, message: 'LOAD DATA LOCAL INFILE is not supported by DbProxy.' });
          return false;
        }
        this.columnCount = packet.readLengthCodedNumber();
        this.columns = [];
        this.state = 'columns';
        return false;
      }
      case 'columns': {
        this.columns.push(parseColumnDefinition(packet, connection));
        if (this.columns.length === this.columnCount) {
          this.push({ type: 'fields', columns: this.columns });
          this.state = 'fieldsEof';
        }
        return false;
      }
      case 'fieldsEof':
        // EOF after the column definitions (CLIENT_DEPRECATE_EOF is not negotiated by mysql2)
        this.state = 'rows';
        return false;
      case 'rows': {
        if (packet.isEOF()) {
          const warnings = packet.eofWarningCount();
          const status = packet.eofStatusFlags();
          this.conn.status = status;
          this.push({ type: 'eof', warnings, status });
          if (status & SERVER_MORE_RESULTS_EXISTS) {
            this.state = 'header';
            return false;
          }
          this.done = true;
          this.push({ type: 'done' });
          return true;
        }
        const values = new Array(this.columnCount);
        for (let i = 0; i < this.columnCount; i++) {
          if (packet.buffer[packet.offset] === 0xfb) {
            packet.offset++;
            values[i] = null;
          } else {
            values[i] = Buffer.from(packet.readLengthCodedBuffer());
          }
        }
        this.push({ type: 'row', values });
        return false;
      }
      default:
        return false;
    }
  }
}

function parseColumnDefinition(packet, connection) {
  const str = () => packet.readLengthCodedString('utf8');
  const catalog = str();
  const schema = str();
  const table = str();
  const orgTable = str();
  const name = str();
  const orgName = str();
  let extendedType = null;
  if (connection._mariadbExtendedMetadata) {
    const len = packet.readLengthCodedNumber() || 0;
    const end = packet.offset + len;
    while (packet.offset < end) {
      const id = packet.readInt8();
      const value = packet.readLengthCodedString('ascii');
      if (id === 0) extendedType = value;
    }
  }
  packet.skip(1);
  const charset = packet.readInt16();
  const length = packet.readInt32();
  const type = packet.readInt8();
  const flags = packet.readInt16();
  const decimals = packet.readInt8();
  return { catalog, schema, table, orgTable, name, orgName, charset, length, type, flags, decimals, extendedType };
}

// ------------------------------------------------------------------------------------------------ types

const T = {
  DECIMAL: 0, TINY: 1, SHORT: 2, LONG: 3, FLOAT: 4, DOUBLE: 5, NULL: 6, TIMESTAMP: 7, LONGLONG: 8, INT24: 9, DATE: 10,
  TIME: 11, DATETIME: 12, YEAR: 13, NEWDATE: 14, VARCHAR: 15, BIT: 16, JSON: 245, NEWDECIMAL: 246, ENUM: 247, SET: 248,
  TINY_BLOB: 249, MEDIUM_BLOB: 250, LONG_BLOB: 251, BLOB: 252, VAR_STRING: 253, STRING: 254, GEOMETRY: 255,
};
const UNSIGNED = 0x20;
const ENUM_FLAG = 0x100;
const SET_FLAG = 0x800;
const BINARY_CHARSET = 63;

/** MySqlConnector's MySqlDbType for a column definition → { dataTypeName, fieldType, kind }. */
function describeColumn(col, maxBytes) {
  const unsigned = (col.flags & UNSIGNED) !== 0;
  const binary = col.charset === BINARY_CHARSET;
  const d = (dataTypeName, fieldType, kind) => ({ name: col.name, dataTypeName, fieldType, kind, column: col });
  switch (col.type) {
    case T.TINY:
      if (unsigned) return d('TINYINT', 'System.Byte', 'uint8');
      return col.length === 1 ? d('BOOL', 'System.Boolean', 'bool') : d('TINYINT', 'System.SByte', 'int8');
    case T.SHORT:
      return unsigned ? d('SMALLINT', 'System.UInt16', 'uint16') : d('SMALLINT', 'System.Int16', 'int16');
    case T.INT24:
      return unsigned ? d('MEDIUMINT', 'System.UInt32', 'uint32') : d('MEDIUMINT', 'System.Int32', 'int32');
    case T.LONG:
      return unsigned ? d('INT', 'System.UInt32', 'uint32') : d('INT', 'System.Int32', 'int32');
    case T.LONGLONG:
      return unsigned ? d('BIGINT', 'System.UInt64', 'uint64') : d('BIGINT', 'System.Int64', 'int64');
    case T.BIT:
      return d('BIT', 'System.UInt64', 'bit');
    case T.FLOAT:
      return d('FLOAT', 'System.Single', 'float');
    case T.DOUBLE:
      return d('DOUBLE', 'System.Double', 'double');
    case T.DECIMAL:
    case T.NEWDECIMAL:
      return d('DECIMAL', 'System.Decimal', 'decimal');
    case T.NULL:
      return d('NULL', 'System.Object', 'null');
    case T.DATE:
    case T.NEWDATE:
      return d('DATE', 'System.DateTime', 'datetime');
    case T.DATETIME:
      return d('DATETIME', 'System.DateTime', 'datetime');
    case T.TIMESTAMP:
      return d('TIMESTAMP', 'System.DateTime', 'datetime');
    case T.TIME:
      return d('TIME', 'System.TimeSpan', 'time');
    case T.YEAR:
      return d('YEAR', 'System.Int32', 'int32');
    case T.JSON:
      return d('JSON', 'System.String', 'string');
    case T.GEOMETRY:
      return d('GEOMETRY', 'System.Byte[]', 'binary');
    case T.ENUM:
      return d('ENUM', 'System.String', 'string');
    case T.SET:
      return d('SET', 'System.String', 'string');
    case T.STRING: {
      if (col.flags & ENUM_FLAG) return d('ENUM', 'System.String', 'string');
      if (col.flags & SET_FLAG) return d('SET', 'System.String', 'string');
      if (binary) return d('BLOB', 'System.Byte[]', 'binary');
      const chars = Math.floor(col.length / (maxBytes(col.charset) || 1));
      if (chars === 36) return d('CHAR(36)', 'System.Guid', 'guid');
      return d(`CHAR(${chars})`, 'System.String', 'string');
    }
    case T.VARCHAR:
    case T.VAR_STRING:
      return binary ? d('BLOB', 'System.Byte[]', 'binary') : d('VARCHAR', 'System.String', 'string');
    case T.TINY_BLOB:
    case T.MEDIUM_BLOB:
    case T.LONG_BLOB:
    case T.BLOB:
      return binary ? d('BLOB', 'System.Byte[]', 'binary') : d('VARCHAR', 'System.String', 'string');
    default:
      return d('VARCHAR', 'System.String', 'string');
  }
}

const ZERO_DATE = 'Unable to convert MySQL date/time to System.DateTime, set AllowZeroDateTime=True or ConvertZeroDateTime=True in the connection string. See https://mysqlconnector.net/connection-options/';

function parseDateTimeText(s) {
  const m = /^(\d{4})-(\d\d)-(\d\d)(?: (\d\d):(\d\d):(\d\d)(?:\.(\d{1,6}))?)?$/.exec(s);
  if (!m) return ValueErrors.format(`Couldn't interpret value as a valid DateTime: ${s}`);
  const y = parseInt(m[1], 10);
  const mo = parseInt(m[2], 10);
  const da = parseInt(m[3], 10);
  if (y === 0 || mo === 0 || da === 0) return ValueErrors.invalidCast(ZERO_DATE);
  let ticks = BigInt(dayNumber(y, mo, da)) * TICKS_PER_DAY;
  if (m[4]) {
    ticks += BigInt(parseInt(m[4], 10) * 3600 + parseInt(m[5], 10) * 60 + parseInt(m[6], 10)) * 10000000n;
    if (m[7]) ticks += BigInt(m[7].padEnd(7, '0'));
  }
  return V.dateTime(ticks, 0);
}

function parseTimeText(s) {
  const m = /^(-)?(\d+):(\d\d):(\d\d)(?:\.(\d{1,6}))?$/.exec(s);
  if (!m) return ValueErrors.format(`Couldn't interpret value as a valid TimeSpan: ${s}`);
  let ticks = BigInt(parseInt(m[2], 10) * 3600 + parseInt(m[3], 10) * 60 + parseInt(m[4], 10)) * 10000000n;
  if (m[5]) ticks += BigInt(m[5].padEnd(7, '0'));
  return V.timeSpan(m[1] ? -ticks : ticks);
}

/** Converts a text-protocol value (raw bytes) as MySqlConnector's column readers do. */
function convert(field, b) {
  if (b === null) return NULL;
  const s = () => b.toString('utf8');
  switch (field.kind) {
    case 'bool':
      return V.bool(parseInt(s(), 10) !== 0);
    case 'int8':
      return V.sbyte(parseInt(s(), 10));
    case 'uint8':
      return V.byte(parseInt(s(), 10));
    case 'int16':
      return V.int16(parseInt(s(), 10));
    case 'uint16':
      return V.uint16(parseInt(s(), 10));
    case 'int32':
      return V.int32(parseInt(s(), 10));
    case 'uint32':
      return V.uint32(Number(s()));
    case 'int64':
      return V.int64(BigInt(s()));
    case 'uint64':
      return V.uint64(BigInt(s()));
    case 'bit': {
      let v = 0n;
      for (const x of b) v = (v << 8n) | BigInt(x);
      return V.uint64(v);
    }
    case 'float':
      return V.single(Math.fround(Number(s())));
    case 'double':
      return V.double(Number(s()));
    case 'decimal': {
      const d = parseDecimal(s());
      // MySqlConnector parses with decimal.Parse: values beyond System.Decimal fail with FormatException
      if (!d || toSystemDecimal(d.unscaled, d.scale) === null) return ValueErrors.format('The input string was not in a correct format.');
      return V.decimal(d.unscaled, d.scale);
    }
    case 'datetime':
      return parseDateTimeText(s());
    case 'time':
      return parseTimeText(s());
    case 'guid': {
      const g = guidFromString(s());
      return g ? V.guid(g) : ValueErrors.format(`Could not parse CHAR(36) value as Guid: ${s()}`);
    }
    case 'binary':
      return V.binary(Buffer.from(b));
    case 'null':
      return NULL;
    default:
      return V.string(s());
  }
}

// ------------------------------------------------------------------------------------------------ connection

export async function open(target, settings) {
  const c = new MySqlConnection(target, settings);
  await c.connect(target.connection.database);
  return c;
}

function parseBool(v) {
  return ['true', 'yes', '1', 'on'].includes(String(v).trim().toLowerCase());
}

class MySqlConnection extends NoticeSink {
  constructor(target, settings) {
    super();
    this.provider = 'mysql';
    this.target = target;
    this.settings = settings;
    this.inTransaction = false;
    this.allowUserVariables = false;
    this.dialect = {
      quotePrefix: '`',
      quoteSuffix: '`',
      parameterMarker: '@',
      supportsNamedParameters: true,
      supportsSavepoints: true,
      canCreateBatch: true,
    };
    this.active = null;
    this.paused = false;
    this.status = 0;
  }

  config(database) {
    const c = this.target.connection;
    const config = {
      host: c.host,
      port: c.port ?? 3306,
      database: database ?? undefined,
      user: this.settings.user ?? undefined,
      password: this.settings.password ?? undefined,
      ssl: c.ssl ?? undefined,
      charset: c.charset ?? 'utf8mb4_general_ci',
      multipleStatements: true,
      supportBigNumbers: true,
      bigNumberStrings: true,
      dateStrings: true,
      connectTimeout: (this.settings.connectTimeout > 0 ? this.settings.connectTimeout : 15) * 1000,
      connectAttributes: {},
    };
    for (const { key, value } of this.settings.options ?? []) {
      switch (key) {
        case 'Application Name':
          config.connectAttributes = { ...config.connectAttributes, program_name: value };
          break;
        case 'Allow User Variables':
          this.allowUserVariables = parseBool(value);
          break;
        case 'Character Set':
          config.charset = value;
          break;
        case 'Use Affected Rows':
          if (parseBool(value)) config.flags = '-FOUND_ROWS';
          break;
        case 'Database':
          config.database = value;
          break;
        default:
          break;
      }
    }
    return config;
  }

  async connect(database) {
    const config = this.config(database);
    const my = mysql.createConnection(config);
    my.on('error', () => {
      this.broken = true;
    });
    try {
      await new Promise((resolve, reject) => my.connect((err) => (err ? reject(err) : resolve())));
    } catch (e) {
      try {
        my.destroy();
      } catch {
        // ignore
      }
      if (e && e.errno && e.sqlMessage) throw mysqlError(e.errno, e.sqlState, e.sqlMessage);
      throw dbError({ message: 'Unable to connect to any of the specified MySQL hosts.', exceptionType: MYSQL_EXCEPTION, number: 1042, isTransient: true });
    }
    this.my = my;
    this.database = config.database ?? '';
    this.serverVersion = my._handshakePacket?.serverVersion ?? '';
    this.dataSource = config.host;
    this.threadId = my.threadId;
    this.broken = false;
    const key = `${config.host}:${config.port}`;
    if (!charsetCache.has(key)) {
      const rows = await this.query('SELECT co.ID, cs.MAXLEN FROM information_schema.COLLATIONS co JOIN information_schema.CHARACTER_SETS cs ON cs.CHARACTER_SET_NAME = co.CHARACTER_SET_NAME');
      charsetCache.set(key, new Map(rows.map((r) => [Number(r[0]), Number(r[1])])));
    }
    const charsets = charsetCache.get(key);
    this.maxBytes = (id) => charsets.get(id) ?? (id === 63 ? 1 : 4);
  }

  /** Resumes reading from the socket (scheduled; the connection may have been closed meanwhile). */
  resumeQuietly() {
    try {
      this.my?.resume();
    } catch {
      // closed
    }
  }

  async close() {
    const my = this.my;
    this.my = null;
    if (!my) return;
    if (this.active) this.active.finished = true;
    if (this.inTransaction && !this.broken && !this.active) {
      try {
        await this.query('ROLLBACK');
      } catch {
        // closing anyway
      }
    }
    try {
      my.destroy();
    } catch {
      // ignore
    }
  }

  run(sql) {
    const cmd = new RawQuery(sql, this);
    this.my.addCommand(cmd);
    return cmd;
  }

  /** Runs SQL to completion; returns the rows of the last result set as strings. Raises the first error. */
  async query(sql) {
    const cmd = this.run(sql);
    let rows = [];
    let error = null;
    for (;;) {
      let m = cmd.next();
      if (m instanceof Promise) m = await m;
      if (m.type === 'fields') rows = [];
      else if (m.type === 'row') rows.push(m.values.map((v) => (v == null ? null : v.toString('utf8'))));
      else if (m.type === 'error') error ??= mysqlError(m.errno, m.sqlState, m.message);
      else if (m.type === 'fatal') {
        this.broken = true;
        throw dbError({ message: 'Connection must be Open; current state is Broken', exceptionType: MYSQL_EXCEPTION, number: 0 });
      }
      if (cmd.done && cmd.queue.length === 0 && (m.type === 'done' || m.type === 'error' || m.type === 'fatal')) break;
    }
    if (error) throw error;
    return rows;
  }

  checkIdle() {
    if (this.active) throw invalidOperation('There is already an open DataReader associated with this Connection which must be closed first.');
    if (!this.my || this.broken) throw invalidOperation('Connection must be Open; current state is Broken');
  }

  async execute(cmd) {
    this.checkIdle();
    if (this.inTransaction && !cmd.inTransaction) {
      throw invalidOperation("The transaction associated with this command is not the connection's active transaction; see https://fl.vu/mysql-trans");
    }
    const options = { allowUserVariables: this.allowUserVariables, noBackslashEscapes: (this.status & SERVER_STATUS_NO_BACKSLASH_ESCAPES) !== 0 };
    let sql;
    let outParams = null;
    if (cmd.type === 4) {
      ({ sql, outParams } = await this.procedureSql(cmd, options));
    } else if (cmd.type === 512) {
      sql = `SELECT * FROM ${cmd.text}`;
    } else {
      sql = substitute(cmd.text, cmd.parameters, options);
    }
    const reader = new MySqlReader(this, cmd, sql, outParams);
    this.active = reader;
    try {
      await reader.start();
    } catch (e) {
      await reader.drain().catch(() => {});
      throw e;
    }
    if (cmd.mode === ExecuteMode.Reader) return { reader };
    try {
      if (cmd.mode === ExecuteMode.Scalar) {
        const row = reader.fields.length ? await reader.read() : null;
        await reader.drain();
        return { scalar: row ? row[0] : undefined };
      }
      await reader.drain();
      return { recordsAffected: reader.recordsAffected };
    } finally {
      if (this.active === reader) this.active = null;
    }
  }

  /** CALL statement as MySqlConnector's StoredProcedureCommandExecutor builds it (outputs via user variables). */
  async procedureSql(cmd, options) {
    let schema = this.database;
    let name = cmd.text.trim();
    const parts = name.split('.');
    if (parts.length === 2) {
      schema = parts[0].replace(/^`|`$/g, '');
      name = parts[1];
    }
    name = name.replace(/^`|`$/g, '');
    const q = (s) => "'" + String(s).replace(/\\/g, '\\\\').replace(/'/g, "''") + "'";
    const exists = await this.query(`SELECT COUNT(*) FROM information_schema.routines WHERE ROUTINE_SCHEMA = ${q(schema)} AND ROUTINE_NAME = ${q(name)}`);
    if (Number(exists[0]?.[0] ?? 0) === 0) {
      throw dbError({ message: `Procedure or function '${name}' cannot be found in database '${schema}'.`, exceptionType: MYSQL_EXCEPTION, number: 0 });
    }
    const meta = await this.query(
      `SELECT ORDINAL_POSITION, PARAMETER_MODE, PARAMETER_NAME, DTD_IDENTIFIER FROM information_schema.parameters WHERE SPECIFIC_SCHEMA = ${q(schema)} AND SPECIFIC_NAME = ${q(name)} AND ORDINAL_POSITION > 0 ORDER BY ORDINAL_POSITION`,
    );
    const byName = new Map(cmd.parameters.map((p) => [normalizeName(p.name), p]));
    const args = [];
    const outParams = [];
    let sets = '';
    // binary values become X'..' literals here (the CALL text is built as a string)
    const text = (p) => {
      const l = literal(p, options);
      return Buffer.isBuffer(l) ? `X'${p.value.v.toString('hex')}'` : l;
    };
    meta.forEach(([, , pname, dtd], i) => {
      const p = byName.get(String(pname).toLowerCase());
      if (!p) throw invalidOperation(`Parameter '${pname}' not found in the collection.`);
      const outName = `@outParam${i}`;
      switch (p.direction) {
        case Direction.Output:
          outParams.push({ p, dtd });
          args.push(outName);
          break;
        case Direction.InputOutput:
          sets += `SET ${outName}=${text(p)}; `;
          outParams.push({ p, dtd });
          args.push(outName);
          break;
        default:
          args.push(text(p));
      }
    });
    let sql = `${sets}CALL \`${schema.replaceAll('`', '``')}\`.\`${name.replaceAll('`', '``')}\`(${args.join(', ')});`;
    if (outParams.length && !(cmd.behavior & CommandBehavior.SchemaOnly)) {
      sql += `SELECT '${OUT_PARAMETER_SENTINEL}' AS '${OUT_PARAMETER_SENTINEL}', ${outParams.map((_, k) => `@outParam${meta.findIndex(([, , n]) => normalizeName(outParams[k].p.name) === String(n).toLowerCase())}`).join(', ')};`;
    }
    return { sql, outParams };
  }

  async control(sql) {
    this.checkIdle();
    await this.query(sql);
  }

  async begin(level) {
    this.checkIdle();
    if (this.inTransaction) throw invalidOperation('Transactions may not be nested.');
    const names = {
      [IsolationLevel.ReadUncommitted]: 'read uncommitted',
      [IsolationLevel.ReadCommitted]: 'read committed',
      [IsolationLevel.RepeatableRead]: 'repeatable read',
      [IsolationLevel.Serializable]: 'serializable',
      [IsolationLevel.Snapshot]: 'repeatable read',
      [IsolationLevel.Unspecified]: null,
    };
    if (!(level in names)) {
      throw notSupported(`IsolationLevel.${Object.keys(IsolationLevel).find((k) => IsolationLevel[k] === level) ?? level} is not supported.`);
    }
    const iso = names[level];
    await this.control((iso ? `set transaction isolation level ${iso}; ` : '') + (level === IsolationLevel.Snapshot ? 'start transaction with consistent snapshot;' : 'start transaction;'));
    this.inTransaction = true;
    return { isolationLevel: level, supportsSavepoints: true };
  }

  async commit() {
    try {
      await this.control('commit;');
    } finally {
      this.inTransaction = false;
    }
  }

  async rollback() {
    try {
      await this.control('rollback;');
    } finally {
      this.inTransaction = false;
    }
  }

  async rollbackTo(name) {
    await this.control(`rollback to savepoint ${quoteIdentifier(name)};`);
  }

  async save(name) {
    await this.control(`savepoint ${quoteIdentifier(name)};`);
  }

  async release(name) {
    await this.control(`release savepoint ${quoteIdentifier(name)};`);
  }

  async changeDatabase(name) {
    this.checkIdle();
    await this.query(`USE ${quoteIdentifier(name)}`);
    this.database = name;
  }

  async getSchema(collection, restrictions) {
    this.checkIdle();
    return mysqlGetSchema(this, collection, restrictions);
  }

  /** mode 1 = Cancel() (KILL QUERY), mode 2 = cancellation token (KILL QUERY; the call reports cancellation). */
  cancel(mode) {
    const r = this.active;
    if (!r || r.finished) return;
    r.cancelMode = mode;
    this.killQuery().catch(() => {});
  }

  async killQuery() {
    const config = this.config(this.database);
    const other = mysql.createConnection({ ...config, multipleStatements: false });
    other.on('error', () => {});
    await new Promise((resolve) => {
      other.query(`KILL QUERY ${this.threadId}`, () => {
        other.destroy();
        resolve();
      });
    });
  }
}

function quoteIdentifier(name) {
  return '`' + String(name).replaceAll('`', '``') + '`';
}

// ------------------------------------------------------------------------------------------------ reader

class MySqlReader {
  constructor(conn, cmd, sql, outParams) {
    this.conn = conn;
    this.cmd = cmd;
    this.sql = sql;
    this.outParams = outParams;
    this.fields = [];
    this.hasRows = false;
    this.recordsAffected = -1;
    this.finished = false;
    this.resultDone = true;
    this.peeked = null;
    this.lastWarnings = 0;
    this.cancelMode = 0;
    this.timedOut = false;
    this.schemaOnly = (cmd.behavior & CommandBehavior.SchemaOnly) !== 0;
    this.singleRow = (cmd.behavior & CommandBehavior.SingleRow) !== 0;
    this.rowsRead = 0;
    this.resultIndex = -1;
  }

  async start() {
    this.raw = this.conn.run(this.sql);
    await this.nextResult();
  }

  /** Next protocol event, with the command timeout (MySqlConnector kills the query when it expires). */
  async recv() {
    let m = this.raw.next();
    if (!(m instanceof Promise)) return m;
    const timeout = this.cmd.timeout;
    if (!timeout || this.timedOut) return m;
    let timer;
    const t = new Promise((resolve) => {
      timer = setTimeout(() => resolve(TIMEOUT), timeout * 1000);
      timer.unref?.();
    });
    const r = await Promise.race([m, t]);
    clearTimeout(timer);
    if (r !== TIMEOUT) return r;
    this.timedOut = true;
    this.conn.killQuery().catch(() => {});
    return m;
  }

  errorOf(m) {
    if (m.type === 'fatal') {
      this.conn.broken = true;
      return dbError({ message: 'Failed to read the result set.', exceptionType: MYSQL_EXCEPTION, number: 0 });
    }
    if (this.timedOut) {
      return dbError({ message: 'The Command Timeout expired before the operation completed.', exceptionType: MYSQL_EXCEPTION, number: -1 });
    }
    if (this.cancelMode === 2 && m.errno === 1317) return canceledError('Query execution was interrupted');
    return mysqlError(m.errno, m.sqlState, m.message);
  }

  async fail(m) {
    this.finish();
    throw this.errorOf(m);
  }

  finish() {
    this.finished = true;
    this.resultDone = true;
    if (this.conn.active === this) this.conn.active = null;
  }

  /** Moves to the next result set with columns (MySqlConnector skips OK results); handles the out-parameter set. */
  async nextResult() {
    while (!this.resultDone) {
      const r = await this.readRaw();
      if (r === null) break;
    }
    this.peeked = null;
    this.fields = [];
    this.hasRows = false;
    this.rowsRead = 0;
    while (!this.finished) {
      const m = await this.recv();
      switch (m.type) {
        case 'ok':
          this.recordsAffected = (this.recordsAffected === -1 ? 0 : this.recordsAffected) + Number(m.affectedRows);
          this.lastWarnings = m.warnings;
          break;
        case 'fields': {
          this.columns = m.columns;
          this.fields = m.columns.map((c) => describeColumn(c, this.conn.maxBytes));
          this.resultDone = false;
          if (this.outParams && m.columns[0]?.name === OUT_PARAMETER_SENTINEL) {
            await this.readOutParameters();
            break;
          }
          if (this.schemaOnly) {
            while (!this.resultDone) await this.readRaw();
            return true;
          }
          const first = await this.readRaw();
          if (first) {
            this.peeked = first;
            this.hasRows = true;
          }
          return true;
        }
        case 'done':
          this.finish();
          await this.showWarnings();
          break;
        case 'error':
        case 'fatal':
          await this.fail(m);
          break;
        default:
          break;
      }
    }
    this.fields = [];
    return false;
  }

  async readOutParameters() {
    const row = await this.readRaw();
    while (!this.resultDone) await this.readRaw();
    if (!row) return;
    this.outParams.forEach(({ p, dtd }, i) => {
      p.outValue = convertOut(row[i + 1], dtd);
    });
    this.fields = [];
  }

  async showWarnings() {
    if (!this.lastWarnings) return;
    this.lastWarnings = 0;
    try {
      const rows = await this.conn.query('SHOW WARNINGS;');
      for (const [, code, message] of rows) this.conn.addNotice({ message, number: Number(code) });
    } catch {
      // warnings are informational
    }
  }

  async readRaw() {
    if (this.resultDone) return null;
    const m = await this.recv();
    switch (m.type) {
      case 'row':
        return this.fields.map((f, i) => convert(f, m.values[i]));
      case 'eof':
        this.resultDone = true;
        this.lastWarnings = m.warnings;
        return null;
      case 'error':
      case 'fatal':
        this.resultDone = true;
        return this.fail(m);
      default:
        this.resultDone = true;
        return null;
    }
  }

  async read() {
    if (this.singleRow && this.rowsRead >= 1) return null;
    let r;
    if (this.peeked) {
      r = this.peeked;
      this.peeked = null;
    } else {
      r = await this.readRaw();
    }
    if (r) this.rowsRead++;
    return r;
  }

  /**
   * Closes the data reader as MySqlDataReader.Dispose does: the remaining rows and results are consumed and server
   * errors met there are not raised (verified with MySqlConnector 3: an error in an unread row of the current result
   * and a failing later statement alike; the connection stays usable).
   */
  async close() {
    try {
      await this.drain();
    } catch (e) {
      if (!(e instanceof ClientError)) throw e;
    }
  }

  /** Consumes the remaining results and raises the first error (ExecuteNonQuery and ExecuteScalar report them). */
  async drain() {
    let error = null;
    this.peeked = null;
    while (!this.finished) {
      try {
        await this.nextResult();
      } catch (e) {
        error ??= e;
      }
    }
    if (this.conn.active === this) this.conn.active = null;
    if (error) throw error;
  }

  schemaTable() {
    return mysqlSchemaTable(this.conn, this);
  }

  columnSchema() {
    return mysqlColumnSchema(this.conn, this);
  }
}

const TIMEOUT = Symbol('timeout');

/** Output parameter value converted to the procedure parameter's declared type (MySqlConnector uses its metadata). */
function convertOut(tv, dtd) {
  if (!tv || tv.t === Tag.Null) return tv ?? NULL;
  const t = String(dtd ?? '').toLowerCase();
  const unsigned = t.includes('unsigned');
  const raw = tv.t === Tag.String ? tv.v : tv.t === Tag.Decimal ? null : tv.v;
  const num = () => (tv.t === Tag.Decimal ? Number(tv.v) / 10 ** tv.scale : Number(raw));
  if (/^(int|integer|mediumint)\b/.test(t)) return unsigned ? V.uint32(num()) : V.int32(num());
  if (/^bigint\b/.test(t)) return unsigned ? V.uint64(BigInt(raw)) : V.int64(BigInt(raw));
  if (/^smallint\b/.test(t)) return unsigned ? V.uint16(num()) : V.int16(num());
  if (/^tinyint\(1\)/.test(t) && !unsigned) return V.bool(num() !== 0);
  if (/^tinyint\b/.test(t)) return unsigned ? V.byte(num()) : V.sbyte(num());
  if (/^(varchar|char|text|tinytext|mediumtext|longtext|enum|set|json)\b/.test(t)) {
    return tv.t === Tag.String ? tv : V.string(tv.t === Tag.Binary ? tv.v.toString('utf8') : String(tv.v));
  }
  return tv;
}

export { MySqlConnection, MySqlReader, ClientError, E_FAIL };
