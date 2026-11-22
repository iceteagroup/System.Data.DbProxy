// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// PostgreSQL through `pg` (connection and authentication) and the extended query protocol driven directly
// (pg-wire.js), reproducing what Npgsql 11 reports.
//
// Like Npgsql, a command is sent as one pipeline: Parse/Bind/Describe/Execute per statement, then a single Sync
// (so a multi-statement command runs in one implicit transaction). Results are read lazily from the socket.

import pg from 'pg';
import { NoticeSink } from './index.js';
import { PgWire, msg, sendCancelRequest } from './pg-wire.js';
import { PgTypeCatalog, describeColumn, encodeParameter } from './pg-types.js';
import { npgsqlTypesQuery, loadNpgsqlTypes } from './pg-datatypes.js';
import { parseSql, trimmedName } from './pg-sql.js';
import { dbError, invalidOperation, notSupported, ClientError, canceledError, operationCanceled, E_FAIL } from '../errors.js';
import { V, NULL, Tag } from '../protocol/values.js';
import { IsolationLevel, ExecuteMode, CommandBehavior, Direction } from '../protocol/constants.js';
import { pgSchemaTable, pgColumnSchema, pgGetSchema } from './pg-schema.js';

const POSTGRES_EXCEPTION = 'Npgsql.PostgresException';
const NPGSQL_EXCEPTION = 'Npgsql.NpgsqlException';
const DETAIL_REDACTED = "Detail redacted as it may contain sensitive data. Specify 'Include Error Detail' in the connection string to include this information.";
const TRANSIENT_STATES = new Set(['53000', '53100', '53200', '53300', '53400', '57P03', '58000', '58030', '40001', '40P01', '55P03', '55006', '55000', '08000', '08003', '08006', '08001', '08004', '08007']);

/** Per data source type catalogs (Npgsql loads types once per data source). */
const catalogs = new Map();

/** PostgresException (or PostgresNotice) fields from an ErrorResponse/NoticeResponse. */
export function pgErrorInfo(f, includeDetail) {
  const sqlState = f.C ?? '';
  const messageText = f.M ?? '';
  const position = f.P ? parseInt(f.P, 10) : 0;
  const internalPosition = f.p ? parseInt(f.p, 10) : 0;
  let detail = f.D ?? null;
  if (detail != null && !includeDetail) detail = DETAIL_REDACTED;
  let message = `${sqlState}: ${messageText}`;
  if (position) message += `\n\nPOSITION: ${position}`;
  if (detail != null && detail.trim()) message += `\n\nDETAIL: ${detail}`;
  const props = [];
  const add = (k, v) => {
    if (v != null && v !== 0) props.push([k, typeof v === 'number' ? V.int32(v) : V.string(v)]);
  };
  add('Severity', f.S);
  add('InvariantSeverity', f.V ?? f.S);
  add('MessageText', messageText);
  add('Detail', detail);
  add('Hint', f.H);
  add('Position', position);
  add('InternalPosition', internalPosition);
  add('InternalQuery', f.q);
  add('Where', f.W);
  add('SchemaName', f.s);
  add('TableName', f.t);
  add('ColumnName', f.c);
  add('DataTypeName', f.d);
  add('ConstraintName', f.n);
  add('File', f.F);
  add('Line', f.L);
  add('Routine', f.R);
  return { message, sqlState, messageText, properties: props };
}

function postgresError(f, includeDetail) {
  const info = pgErrorInfo(f, includeDetail);
  return dbError({
    message: info.message,
    exceptionType: POSTGRES_EXCEPTION,
    sqlState: info.sqlState,
    isTransient: TRANSIENT_STATES.has(info.sqlState),
    properties: info.properties,
  });
}

function npgsqlError(message, isTransient = false, exceptionType = NPGSQL_EXCEPTION) {
  return dbError({ message, exceptionType, isTransient, errorCode: E_FAIL });
}

/** Records affected by a CommandComplete tag, as Npgsql counts them (SELECT and DDL do not count). */
function countOf(tag) {
  const m = /^(INSERT|UPDATE|DELETE|MERGE|COPY|MOVE)\b.*?(\d+)$/.exec(tag);
  return m ? Number(m[2]) : null;
}

function parseBool(v) {
  return ['true', 'yes', '1', 'on'].includes(String(v).trim().toLowerCase());
}

// ------------------------------------------------------------------------------------------------ connection

export async function open(target, settings) {
  const c = new PgConnection(target, settings);
  await c.connect(target.connection.database);
  return c;
}

class PgConnection extends NoticeSink {
  constructor(target, settings) {
    super();
    this.provider = 'postgresql';
    this.target = target;
    this.settings = settings;
    this.inTransaction = false;
    this.includeErrorDetail = false;
    this.dialect = {
      quotePrefix: '"',
      quoteSuffix: '"',
      parameterMarker: '@',
      supportsNamedParameters: true,
      supportsSavepoints: true,
      canCreateBatch: true,
    };
    this.active = null; // the reader occupying the connection
    this.busy = false;
  }

  clientConfig(database) {
    const c = this.target.connection;
    const config = {
      host: c.host,
      port: c.port ?? 5432,
      database,
      user: this.settings.user ?? undefined,
      password: this.settings.password ?? undefined,
      ssl: c.ssl ?? false,
      keepAlive: true,
      connectionTimeoutMillis: (this.settings.connectTimeout > 0 ? this.settings.connectTimeout : 15) * 1000,
    };
    if (c.applicationName) config.application_name = c.applicationName;
    const options = [];
    if (c.options) options.push(c.options);
    for (const { key, value } of this.settings.options ?? []) {
      switch (key) {
        case 'Application Name':
          config.application_name = value;
          break;
        case 'Search Path':
          options.push(`-c search_path=${value.replace(/[\s\\]/g, (m) => '\\' + m)}`);
          break;
        case 'Timezone':
          options.push(`-c TimeZone=${value.replace(/[\s\\]/g, (m) => '\\' + m)}`);
          break;
        case 'Options':
          options.push(value);
          break;
        case 'Include Error Detail':
          this.includeErrorDetail = parseBool(value);
          break;
        case 'Client Encoding':
          config.client_encoding = value;
          break;
        default:
          break; // pooling and keepalive settings have no equivalent for a single session connection
      }
    }
    if (options.length) config.options = options.join(' ');
    return config;
  }

  async connect(database) {
    const config = this.clientConfig(database);
    const client = new pg.Client(config);
    const params = {};
    client.connection.on('parameterStatus', (m) => {
      params[m.parameterName] = m.parameterValue;
    });
    client.on('error', () => {});
    try {
      await client.connect();
    } catch (e) {
      try {
        await client.end();
      } catch {
        // ignore
      }
      if (e && e.code && e.severity) {
        throw postgresError({ C: e.code, M: e.message, S: e.severity, D: e.detail, H: e.hint, R: e.routine, F: e.file, L: e.line }, this.includeErrorDetail);
      }
      throw npgsqlError(`Failed to connect to ${config.host}:${config.port}`, true);
    }
    this.client = client;
    this.params = params;
    this.processId = client.processID;
    this.secretKey = client.secretKey;
    this.database = database;
    this.serverVersion = params.server_version ?? '';
    this.dataSource = `tcp://${config.host}:${config.port}`;
    this.broken = false;
    this.wire = new PgWire(client.connection.stream, {
      onNotice: (f) => {
        const info = pgErrorInfo(f, this.includeErrorDetail);
        this.addNotice({ message: info.messageText, sqlState: info.sqlState, properties: info.properties });
      },
      onParameterStatus: (k, v) => {
        params[k] = v;
      },
      onClose: () => {
        this.broken = true;
      },
    });
    const key = `${config.host}:${config.port}/${database}`;
    let catalog = catalogs.get(key);
    if (!catalog) {
      catalog = new PgTypeCatalog();
      const rows = await this.simpleQuery(
        'SELECT t.oid, n.nspname, t.typname, t.typtype, t.typelem, t.typbasetype, t.typcategory FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace',
      );
      catalog.load(rows.map(([oid, nspname, typname, typtype, typelem, typbasetype, typcategory]) => ({ oid, nspname, typname, typtype, typelem, typbasetype, typcategory })));
      // the types as Npgsql's DatabaseInfo loads them (GetSchema("DataTypes")), with the same query and order
      catalog.npgsqlTypes = loadNpgsqlTypes(await this.simpleQuery(npgsqlTypesQuery(parseInt(this.serverVersion, 10) || 14)));
      catalogs.set(key, catalog);
    }
    this.catalog = catalog;
  }

  async close() {
    const client = this.client;
    this.client = null;
    if (!client) return;
    if (this.active) {
      this.active.abandon();
      this.active = null;
    }
    if (this.inTransaction && !this.broken) {
      try {
        await this.simpleQuery('ROLLBACK');
      } catch {
        // closing anyway
      }
    }
    try {
      await Promise.race([client.end(), new Promise((r) => setTimeout(r, 2000).unref())]);
    } catch {
      // ignore
    }
    try {
      client.connection.stream.destroy();
    } catch {
      // ignore
    }
  }

  /** Runs SQL with the simple query protocol; returns rows as arrays of strings (null for NULL). */
  async simpleQuery(sql) {
    this.wire.write(msg.query(sql));
    const rows = [];
    let error = null;
    for (;;) {
      const m = await this.wire.next();
      if (m.type === 'D') rows.push(m.fields.map((f) => (f == null ? null : f.toString('utf8'))));
      else if (m.type === 'E') error = postgresError(m.fields, this.includeErrorDetail);
      else if (m.type === 'G') this.wire.write(msg.copyFail('COPY is not supported by DbProxy'));
      else if (m.type === 'Z') {
        this.txStatus = m.status;
        break;
      }
    }
    if (error) throw error;
    return rows;
  }

  checkIdle() {
    if (this.broken) throw npgsqlError('Exception while reading from stream', true);
    if (this.active) {
      throw dbError({
        message: `A command is already in progress: ${this.active.cmd.text}`,
        exceptionType: 'Npgsql.NpgsqlOperationInProgressException',
        errorCode: E_FAIL,
      });
    }
  }

  async execute(cmd) {
    this.checkIdle();
    const reader = new PgReader(this, cmd);
    reader.prepare();
    this.active = reader;
    try {
      await reader.start();
    } catch (e) {
      if (this.active === reader) this.active = null;
      throw e;
    }
    if (cmd.mode === ExecuteMode.Reader) return { reader };
    try {
      if (cmd.mode === ExecuteMode.Scalar) {
        const row = reader.fields.length ? await reader.read() : null;
        await reader.close();
        return { scalar: row ? row[0] : undefined };
      }
      await reader.close();
      return { recordsAffected: reader.recordsAffected };
    } finally {
      if (this.active === reader) this.active = null;
    }
  }

  async runControl(sql) {
    this.checkIdle();
    this.busy = true;
    try {
      await this.simpleQuery(sql);
    } finally {
      this.busy = false;
    }
  }

  async begin(level) {
    this.checkIdle();
    if (this.inTransaction) throw invalidOperation("A transaction is already in progress; nested/concurrent transactions aren't supported.");
    let sql;
    let reported = level;
    switch (level) {
      case IsolationLevel.Unspecified:
        sql = 'BEGIN';
        reported = IsolationLevel.ReadCommitted;
        break;
      case IsolationLevel.ReadUncommitted:
        sql = 'BEGIN TRANSACTION ISOLATION LEVEL READ UNCOMMITTED';
        break;
      case IsolationLevel.ReadCommitted:
        sql = 'BEGIN TRANSACTION ISOLATION LEVEL READ COMMITTED';
        break;
      case IsolationLevel.RepeatableRead:
      case IsolationLevel.Snapshot:
        sql = 'BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ';
        break;
      case IsolationLevel.Serializable:
        sql = 'BEGIN TRANSACTION ISOLATION LEVEL SERIALIZABLE';
        break;
      default:
        throw notSupported(`Unsupported IsolationLevel: ${Object.keys(IsolationLevel).find((k) => IsolationLevel[k] === level) ?? level}`);
    }
    await this.runControl(sql);
    this.inTransaction = true;
    return { isolationLevel: reported, supportsSavepoints: true };
  }

  async commit() {
    try {
      await this.runControl('COMMIT');
    } finally {
      this.inTransaction = false;
    }
  }

  async rollback() {
    try {
      await this.runControl('ROLLBACK');
    } finally {
      this.inTransaction = false;
    }
  }

  checkSavepointName(name) {
    if (name.includes(';')) throw invalidOperation("Savepoint name cannot contain semicolon");
  }

  async rollbackTo(name) {
    this.checkSavepointName(name);
    await this.runControl(`ROLLBACK TO SAVEPOINT ${name}`);
  }

  async save(name) {
    this.checkSavepointName(name);
    await this.runControl(`SAVEPOINT ${name}`);
  }

  async release(name) {
    this.checkSavepointName(name);
    await this.runControl(`RELEASE SAVEPOINT ${name}`);
  }

  /** NpgsqlConnection.ChangeDatabase closes and reopens the connection on the other database. */
  async changeDatabase(name) {
    this.checkIdle();
    const old = this.client;
    this.client = null;
    this.inTransaction = false;
    try {
      await Promise.race([old.end(), new Promise((r) => setTimeout(r, 2000).unref())]);
    } catch {
      // ignore
    }
    await this.connect(name);
  }

  async getSchema(collection, restrictions) {
    this.checkIdle();
    return pgGetSchema(this, collection, restrictions);
  }

  /** mode 1: DbCommand.Cancel(); mode 2: the CancellationToken of the running call. */
  cancel(mode) {
    const r = this.active;
    if ((!r || r.finished) && !this.busy) return;
    if (r) r.cancelMode = mode;
    sendCancelRequest(this.target.connection.host, this.target.connection.port ?? 5432, this.processId, this.secretKey).catch(() => {});
  }
}

// ------------------------------------------------------------------------------------------------ reader

class PgReader {
  constructor(conn, cmd) {
    this.conn = conn;
    this.cmd = cmd;
    this.fields = [];
    this.hasRows = false;
    this.recordsAffected = -1;
    this.finished = false; // ReadyForQuery received
    this.resultDone = true;
    this.peeked = null;
    this.cancelMode = 0;
    this.timedOut = false;
    this.schemaOnly = (cmd.behavior & CommandBehavior.SchemaOnly) !== 0;
    this.singleRow = (cmd.behavior & CommandBehavior.SingleRow) !== 0;
    this.outputsPending = cmd.parameters.some((p) => p.direction !== Direction.Input);
  }

  /** Builds the statements and encodes the parameters (errors here are raised before anything is sent). */
  prepare() {
    const cmd = this.cmd;
    let text = cmd.text;
    let params = cmd.parameters;
    if (cmd.type === 4) {
      // CommandType.StoredProcedure: CALL name(...) with the input parameters, named when they have names
      const inputs = params.map((p, i) => ({ p, i })).filter(({ p }) => p.direction !== Direction.ReturnValue);
      const args = inputs.map(({ p }, k) => (p.name ? `"${trimmedName(p.name).replaceAll('"', '""')}" := $${k + 1}` : `$${k + 1}`));
      text = `CALL ${cmd.text}(${args.join(', ')})`;
      this.statements = [{ sql: text, params: inputs.map(({ i }) => i) }];
    } else if (cmd.type === 512) {
      text = `SELECT * FROM ${cmd.text}`;
      this.statements = [{ sql: text, params: [] }];
    } else {
      this.statements = parseSql(text, params);
    }
    const encoded = new Map();
    for (const s of this.statements) {
      for (const i of s.params) {
        if (!encoded.has(i)) encoded.set(i, encodeParameter(params[i], this.conn.catalog));
      }
    }
    this.encoded = encoded;
  }

  async start() {
    const parts = [];
    for (const s of this.statements) {
      const enc = s.params.map((i) => this.encoded.get(i));
      parts.push(msg.parse('', s.sql, enc.map((e) => e.oid)));
      if (this.schemaOnly) {
        parts.push(msg.describe('S', ''));
      } else {
        parts.push(msg.bind('', '', enc.map((e) => e.value), enc.map((e) => e.format), 0));
        parts.push(msg.describe('P', ''));
        parts.push(msg.execute('', this.singleRow ? 1 : 0));
      }
    }
    parts.push(msg.sync());
    this.conn.wire.write(Buffer.concat(parts));
    this.started = Date.now();
    await this.nextResult();
    if (this.outputsPending) this.populateOutputs();
  }

  /** Npgsql fills output parameters from the first row of the first result: by name, then by position. */
  populateOutputs() {
    this.outputsPending = false;
    const row = this.peeked;
    if (!row) return;
    const taken = new Set();
    const pending = [];
    for (const p of this.cmd.parameters) {
      if (p.direction === Direction.Input) continue;
      const name = trimmedName(p.name);
      let idx = this.fields.findIndex((f) => f.name === name);
      if (idx < 0) idx = this.fields.findIndex((f) => f.name.toLowerCase() === name.toLowerCase());
      if (idx >= 0) {
        p.outValue = materialize(row[idx]);
        taken.add(idx);
      } else pending.push(p);
    }
    for (let i = 0; pending.length && i < this.fields.length; i++) {
      if (!taken.has(i)) pending.shift().outValue = materialize(row[i]);
    }
  }

  /** Next backend message, applying the command timeout (Npgsql's socket read timeout). */
  async recv() {
    const next = this.conn.wire.next();
    if (!(next instanceof Promise)) return next;
    const timeout = this.cmd.timeout;
    if (!timeout || this.timedOut) return next;
    let timer;
    const timed = new Promise((_, reject) => {
      timer = setTimeout(() => reject(TIMEOUT), timeout * 1000);
      timer.unref?.();
    });
    try {
      return await Promise.race([next, timed]);
    } catch (e) {
      if (e !== TIMEOUT) throw this.lost(e);
      this.timedOut = true;
      const c = this.conn;
      sendCancelRequest(c.target.connection.host, c.target.connection.port ?? 5432, c.processId, c.secretKey).catch(() => {});
      // Npgsql waits for the cancellation to be acknowledged before raising the timeout
      let grace;
      const graceful = new Promise((_, reject) => {
        grace = setTimeout(() => reject(TIMEOUT), 2000);
        grace.unref?.();
      });
      try {
        return await Promise.race([next, graceful]);
      } catch (e2) {
        this.conn.broken = true;
        this.conn.client?.connection.stream.destroy();
        throw npgsqlError('Exception while reading from stream', true);
      } finally {
        clearTimeout(grace);
      }
    } finally {
      clearTimeout(timer);
    }
  }

  lost(e) {
    this.finished = true;
    this.conn.broken = true;
    return npgsqlError('Exception while reading from stream', true);
  }

  /** Error of an ErrorResponse, as Npgsql raises it (cancellation and timeouts become their own exceptions). */
  errorFor(fields) {
    if (fields.C === '57014' && this.timedOut) return npgsqlError('Exception while reading from stream', true);
    if (fields.C === '57014' && this.cancelMode === 2) return canceledError('Query was cancelled');
    if (fields.C === '57014' && this.cancelMode === 1) return operationCanceled('Query was cancelled');
    return postgresError(fields, this.conn.includeErrorDetail);
  }

  async fail(fields) {
    const err = this.errorFor(fields);
    await this.drain();
    throw err;
  }

  /** Reads up to ReadyForQuery, ignoring results (after an error or when closing). Returns the first error seen. */
  async drain() {
    let error = null;
    while (!this.finished) {
      const m = await this.recv();
      if (m.type === 'Z') this.finish(m);
      else if (m.type === 'E' && !error) error = this.errorFor(m.fields);
      else if (m.type === 'C') this.addCount(m.tag);
      else if (m.type === 'G') this.conn.wire.write(msg.copyFail('COPY is not supported by DbProxy'));
    }
    return error;
  }

  finish(m) {
    this.finished = true;
    this.resultDone = true;
    this.conn.txStatus = m.status;
    if (this.conn.active === this) this.conn.active = null;
  }

  addCount(tag) {
    const n = countOf(tag);
    if (n != null) this.recordsAffected = this.recordsAffected === -1 ? n : this.recordsAffected + n;
  }

  /** Moves to the next statement that returns rows (Npgsql skips the others). */
  async nextResult() {
    // the rest of the current result
    while (!this.resultDone) {
      const r = await this.read();
      if (r === null) break;
    }
    this.peeked = null;
    this.fields = [];
    this.hasRows = false;
    while (!this.finished) {
      const m = await this.recv();
      switch (m.type) {
        case 'T': {
          this.fields = m.columns.map((c) => describeColumn(this.conn.catalog, c));
          this.columns = m.columns;
          if (this.schemaOnly) {
            this.resultDone = true;
            return true;
          }
          this.resultDone = false;
          const first = await this.recv();
          if (first.type === 'D') {
            this.peeked = this.parseRow(first);
            this.hasRows = true;
          } else if (first.type === 'E') {
            await this.fail(first.fields);
          } else {
            this.endOfResult(first);
          }
          return true;
        }
        case 'C':
          this.addCount(m.tag);
          break;
        case 'E':
          await this.fail(m.fields);
          break;
        case 'Z':
          this.finish(m);
          break;
        case 'G':
          this.conn.wire.write(msg.copyFail('COPY is not supported by DbProxy'));
          break;
        default:
          break; // ParseComplete, BindComplete, NoData, ParameterDescription, EmptyQueryResponse
      }
    }
    return false;
  }

  endOfResult(m) {
    this.resultDone = true;
    if (m.type === 'C') this.addCount(m.tag);
  }

  parseRow(m) {
    const f = this.fields;
    const out = new Array(f.length);
    for (let i = 0; i < f.length; i++) {
      const b = m.fields[i];
      out[i] = b == null ? NULL : f[i].parse(b);
    }
    return out;
  }

  async read() {
    if (this.peeked) {
      const r = this.peeked;
      this.peeked = null;
      return r;
    }
    if (this.resultDone) return null;
    const m = await this.recv();
    switch (m.type) {
      case 'D':
        return this.parseRow(m);
      case 'E':
        this.resultDone = true;
        return this.fail(m.fields);
      case 'C':
      case 's':
      case 'I':
        this.endOfResult(m);
        return null;
      default:
        this.resultDone = true;
        return null;
    }
  }

  /** Consumes the remaining results (executing the remaining statements); raises their first error. */
  async close() {
    if (this.finished) return;
    this.resultDone = true;
    this.peeked = null;
    const error = await this.drain();
    if (error) throw error;
  }

  /** Session ends while the reader is open: the socket is closed by the connection. */
  abandon() {
    this.finished = true;
  }

  schemaTable() {
    return pgSchemaTable(this.conn, this);
  }

  columnSchema() {
    return pgColumnSchema(this.conn, this);
  }
}

const TIMEOUT = Symbol('timeout');

/** The value GetValue would return (ValueErrors stay; they become the exception on the client). */
function materialize(tv) {
  return tv;
}

export { PgConnection, PgReader, Tag };
