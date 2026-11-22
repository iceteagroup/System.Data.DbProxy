// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Server hooks (docs/HOOKS.md): handlers that run before and after every DbProxy operation.
//
//   service.hooks
//     .before(['execute'], async (ctx) => { if (/\bDROP\b/i.test(ctx.command.text)) ctx.reject('No DDL.', 50001, '42000'); })
//     .after('*', (ctx) => log(ctx.operation, ctx.error ? 'failed' : 'ok'));
//
// Every operation runs as: Before-handlers (in registration order) → the operation → After-handlers (in order).
// A Before-handler may change the input, take over (ctx.handled = true, with ctx.result) or refuse (ctx.reject(...)
// or throw). After-handlers run for every outcome and may replace ctx.result, set ctx.error (cancel), clear it
// (recover) or set ctx.handled (skip the remaining After-handlers). Whatever ctx.error holds at the end is sent to the
// client; nothing escapes the service.

import { NULL } from './protocol/values.js';
import { CommandBehavior } from './protocol/constants.js';
import { toJs, fromJs, toWire, typeOfJs, isWireValue } from './js-values.js';
import { invalidOperation, DbProxyRejectedError } from './errors.js';
import { V } from './protocol/values.js';

/** Operation names (docs/HOOKS.md "What each operation offers"). */
export const HookOperation = Object.freeze({
  Open: 'open',
  Close: 'close',
  Ping: 'ping',
  ChangeDatabase: 'changeDatabase',
  BeginTransaction: 'beginTransaction',
  Commit: 'commit',
  Rollback: 'rollback',
  Savepoint: 'savepoint',
  Execute: 'execute',
  ExecuteBatch: 'executeBatch',
  Fetch: 'fetch',
  NextResult: 'nextResult',
  CloseReader: 'closeReader',
  ReaderSchema: 'readerSchema',
  GetSchema: 'getSchema',
  Cancel: 'cancel',
  SessionEnded: 'sessionEnded',
});

const ALL_OPERATIONS = Object.freeze(Object.values(HookOperation));
const KNOWN = new Set(ALL_OPERATIONS);

/** Protocol operation names accepted as aliases. */
const ALIASES = {
  begin: 'beginTransaction',
  'change-database': 'changeDatabase',
  'next-result': 'nextResult',
  'close-reader': 'closeReader',
  'reader-schema': 'readerSchema',
  'get-schema': 'getSchema',
  'execute-batch': 'executeBatch',
};

function operationSet(operations) {
  if (operations === '*' || operations === 'all') return new Set(ALL_OPERATIONS);
  if (typeof operations === 'string') operations = [operations];
  if (operations == null || typeof operations[Symbol.iterator] !== 'function') {
    throw new TypeError('DbProxy hook operations must be an operation name, an array or Set of names, or "*".');
  }
  const set = new Set();
  for (const o of operations) {
    if (o === '*' || o === 'all') {
      for (const a of ALL_OPERATIONS) set.add(a);
      continue;
    }
    const name = ALIASES[o] ?? o;
    if (!KNOWN.has(name)) throw new TypeError(`Unknown DbProxy hook operation '${o}'. Known: ${ALL_OPERATIONS.join(', ')}.`);
    set.add(name);
  }
  return set;
}

/** The registered hooks; handlers run in registration order. */
export class DbProxyHooks {
  #handlers = [];

  /**
   * Adds a handler that runs before the given operations.
   * @param {string|Iterable<string>} operations operation name(s) (HookOperation), or '*' for all
   * @param {(ctx: HookContext) => void|Promise<void>} handler
   */
  before(operations, handler) {
    return this.#add(operations, 'before', handler);
  }

  /** Adds a handler that runs after the given operations (for every outcome). */
  after(operations, handler) {
    return this.#add(operations, 'after', handler);
  }

  /** Adds a hook object { operations, before?(ctx), after?(ctx) }. */
  add(hook) {
    if (!hook || hook.operations == null) throw new TypeError('A DbProxy hook object needs an `operations` property.');
    if (typeof hook.before === 'function') this.#add(hook.operations, 'before', (ctx) => hook.before(ctx));
    if (typeof hook.after === 'function') this.#add(hook.operations, 'after', (ctx) => hook.after(ctx));
    return this;
  }

  #add(operations, phase, handler) {
    if (typeof handler !== 'function') throw new TypeError('A DbProxy hook handler must be a function.');
    this.#handlers.push({ operations: operationSet(operations), phase, handler });
    return this;
  }

  get isEmpty() {
    return this.#handlers.length === 0;
  }

  has(operation) {
    return this.#handlers.some((h) => h.operations.has(operation));
  }

  *handlersFor(operation, phase) {
    for (const h of this.#handlers) if (h.phase === phase && h.operations.has(operation)) yield h.handler;
  }
}

/**
 * A parameter of an execute request as hooks see it. `value` is the JavaScript form of the value (see toJs);
 * assigning it converts by JavaScript type (fromJs), `typedValue` is the exact wire value.
 */
export class HookParameter {
  #p;

  constructor(init = {}, internal = null) {
    this.#p = internal ?? {
      index: -1,
      name: '',
      direction: 1,
      dbType: undefined,
      size: 0,
      precision: 0,
      scale: 0,
      isNullable: false,
      value: undefined,
      dataTypeName: null,
      outValue: undefined,
    };
    if (!internal) {
      for (const k of ['name', 'direction', 'dbType', 'size', 'precision', 'scale', 'isNullable', 'dataTypeName']) {
        if (init[k] !== undefined) this[k] = init[k];
      }
      if (init.typedValue !== undefined) this.typedValue = init.typedValue;
      else if ('value' in init) this.value = init.value;
    }
  }

  /** @internal the provider-facing parameter */
  get internal() {
    return this.#p;
  }

  get index() {
    return this.#p.index;
  }

  get name() {
    return this.#p.name;
  }

  set name(v) {
    this.#p.name = String(v ?? '');
  }

  /** 1 Input, 2 Output, 3 InputOutput, 6 ReturnValue (System.Data.ParameterDirection). */
  get direction() {
    return this.#p.direction;
  }

  set direction(v) {
    this.#p.direction = v | 0;
  }

  /** System.Data.DbType number, or undefined when the client did not set one. */
  get dbType() {
    return this.#p.dbType;
  }

  set dbType(v) {
    this.#p.dbType = v == null ? undefined : v | 0;
  }

  get size() {
    return this.#p.size;
  }

  set size(v) {
    this.#p.size = v | 0;
  }

  get precision() {
    return this.#p.precision;
  }

  set precision(v) {
    this.#p.precision = v | 0;
  }

  get scale() {
    return this.#p.scale;
  }

  set scale(v) {
    this.#p.scale = v | 0;
  }

  get isNullable() {
    return this.#p.isNullable;
  }

  set isNullable(v) {
    this.#p.isNullable = !!v;
  }

  get dataTypeName() {
    return this.#p.dataTypeName;
  }

  set dataTypeName(v) {
    this.#p.dataTypeName = v ?? null;
  }

  get value() {
    return toJs(this.#p.value);
  }

  set value(v) {
    const tv = v === undefined ? undefined : fromJs(v);
    this.#p.value = tv;
    this.#p.outValue = tv;
  }

  get typedValue() {
    return this.#p.value;
  }

  set typedValue(tv) {
    if (tv !== undefined && !isWireValue(tv)) throw new TypeError('typedValue must be a wire value (see `values`).');
    this.#p.value = tv;
    this.#p.outValue = tv;
  }

  /** After the operation: the output value the driver produced (JavaScript form). */
  get outputValue() {
    return toJs(this.#p.outValue);
  }

  toJSON() {
    return { name: this.name, direction: this.direction, dbType: this.dbType, value: this.value };
  }
}

/** Everything a hook sees and can change for one operation (docs/HOOKS.md). */
export class HookContext {
  constructor(operation, init = {}) {
    /** Operation name (HookOperation). */
    this.operation = operation;
    /** 'before' or 'after'. */
    this.phase = 'before';
    /** The framework's request object (node:http IncomingMessage, Express or Fastify request); null for sessionEnded. */
    this.request = init.request ?? null;
    this.clientAddress = init.clientAddress ?? null;
    /** The session's target name and its configuration (for open: the requested target, once known). */
    this.targetName = init.targetName ?? null;
    this.target = init.target ?? null;
    /** First 8 hex digits of the session id (diagnostics); null before open. */
    this.sessionId = init.sessionId ?? null;
    this.userName = init.userName ?? null;
    /** State that lives as long as the session (set it in open hooks, read it later). */
    this.sessionItems = init.sessionItems ?? new Map();
    /** The provider connection of the session (internal interface; for open: after it succeeded). */
    this.connection = init.connection ?? null;
    /** Id of the session's current transaction (0 = none). */
    this.transactionId = init.transactionId ?? 0;
    /** Aborted when the client cancels the running operation. */
    this.signal = init.signal ?? null;

    // input (operation-specific; see docs/SERVER-NODE.md)
    this.openRequest = null;
    this.command = null;
    this.executeMode = null;
    this.behavior = 0;
    this.reader = null;
    this.isolationLevel = null;
    this.savepointName = null;
    this.databaseName = null;
    this.schemaCollection = null;
    this.schemaRestrictions = null;
    this.cancelMode = null;
    this.sessionEndReason = null;

    // outcome
    this.handled = false;
    this.result = undefined;
    this.error = null;
  }

  /** Refuses the operation: the client receives a DbProxyException of kind "rejected". */
  reject(message, number = 0, sqlState = null) {
    this.error = new DbProxyRejectedError(message, number, sqlState);
  }
}

const thrown = (e) => (e === undefined || e === null ? new Error(`A DbProxy hook threw ${e}.`) : e);

async function closeQuietly(value) {
  if (value && typeof value === 'object' && typeof value.close === 'function' && !isWireValue(value) && !Buffer.isBuffer(value)) {
    try {
      await value.close();
    } catch {
      // the outcome is already decided
    }
  }
}

/**
 * Runs the Before chain, the operation and the After chain; returns ctx.result or throws ctx.error.
 * @param {DbProxyHooks} hooks
 * @param {HookContext} ctx
 * @param {() => Promise<any>} operation
 * @param {{canTakeOver?: boolean}} [options] operations that cannot be taken over ignore ctx.handled (it only ends the Before chain)
 */
export async function runHooked(hooks, ctx, operation, { canTakeOver = true } = {}) {
  ctx.phase = 'before';
  for (const handler of hooks.handlersFor(ctx.operation, 'before')) {
    try {
      await handler(ctx);
    } catch (e) {
      ctx.error = thrown(e);
    }
    if (ctx.error || ctx.handled) break;
  }

  let produced;
  if (!canTakeOver) ctx.handled = false;
  if (!ctx.error && !ctx.handled) {
    try {
      produced = await operation();
      ctx.result = produced;
    } catch (e) {
      ctx.error = thrown(e);
    }
  }

  ctx.phase = 'after';
  ctx.handled = false;
  for (const handler of hooks.handlersFor(ctx.operation, 'after')) {
    try {
      await handler(ctx);
    } catch (e) {
      ctx.error = thrown(e);
    }
    if (ctx.handled) break;
  }

  if (ctx.error) {
    // a resource the operation produced (reader, connection) is not handed out when the outcome is a failure
    await closeQuietly(produced);
    if (ctx.result !== produced) await closeQuietly(ctx.result);
    throw ctx.error;
  }
  // a reader or connection that a hook replaced is released
  if (produced !== undefined && ctx.result !== produced) await closeQuietly(produced);
  return ctx.result;
}

/** Runs notification hooks (sessionEnded): returns the first failure instead of throwing. */
export async function notifyHooks(hooks, ctx) {
  ctx.phase = 'after';
  let first = null;
  for (const handler of hooks.handlersFor(ctx.operation, 'after')) {
    try {
      await handler(ctx);
    } catch (e) {
      first ??= thrown(e);
    }
  }
  return first;
}

// ---------------------------------------------------------------------------------------- synthetic readers

const shortName = (type) => (type.startsWith('System.') ? type.slice(7) : type);

function inferColumnType(rows, i, name) {
  let type = null;
  for (const row of rows) {
    const v = Array.isArray(row) ? row[i] : row?.[name];
    const t = typeOfJs(v);
    if (!t) continue;
    if (type === null) type = t;
    else if (type !== t) {
      const numeric = ['System.Int32', 'System.Int64', 'System.Double'];
      if (numeric.includes(type) && numeric.includes(t)) type = type === 'System.Double' || t === 'System.Double' ? 'System.Double' : 'System.Int64';
      else return 'System.String';
    }
  }
  return type ?? 'System.String';
}

function normalizeResultSet(set) {
  if (!set || !Array.isArray(set.columns)) throw invalidOperation('A DbProxy result set needs a `columns` array.');
  const rows = set.rows ?? [];
  if (!Array.isArray(rows)) throw invalidOperation('The `rows` of a DbProxy result set must be an array.');
  const columns = set.columns.map((c, i) => {
    const col = typeof c === 'string' ? { name: c } : { ...c };
    col.name = String(col.name ?? `Column${i + 1}`);
    col.type ??= inferColumnType(rows, i, col.name);
    col.dataTypeName ??= shortName(col.type);
    return col;
  });
  return {
    columns,
    rows,
    fields: columns.map((c) => ({ name: c.name, fieldType: c.type, dataTypeName: c.dataTypeName })),
    convert(row) {
      return columns.map((c, i) => toWire(Array.isArray(row) ? row[i] : row?.[c.name], c.type));
    },
  };
}

/**
 * A reader over rows supplied by a hook (take-over of execute in reader mode), read by the same machinery as a
 * driver's reader: the client sees the given column names, .NET types (GetFieldType) and data type names.
 */
export class ResultReader {
  /**
   * @param {{columns: Array<string|{name: string, type?: string, dataTypeName?: string, allowDBNull?: boolean}>,
   *          rows?: Array<Array<any>|object>} | Array<object>} spec one result set or an array of result sets
   * @param {{recordsAffected?: number}} [options]
   */
  constructor(spec, { recordsAffected = -1 } = {}) {
    const sets = Array.isArray(spec) ? spec : [spec];
    this.sets = sets.map(normalizeResultSet);
    this.index = 0;
    this.position = 0;
    this.recordsAffected = recordsAffected;
    this.closed = false;
  }

  get current() {
    return this.sets[this.index] ?? null;
  }

  get fields() {
    return this.current?.fields ?? [];
  }

  get hasRows() {
    return (this.current?.rows.length ?? 0) > 0;
  }

  read() {
    const set = this.current;
    if (!set || this.closed || this.position >= set.rows.length) return null;
    return set.convert(set.rows[this.position++]);
  }

  nextResult() {
    if (this.index + 1 < this.sets.length) {
      this.index++;
      this.position = 0;
      return true;
    }
    this.index = this.sets.length;
    return false;
  }

  close() {
    this.closed = true;
  }

  schemaTable() {
    const set = this.current;
    if (!set) return null;
    const cols = [
      ['ColumnName', 'System.String'], ['ColumnOrdinal', 'System.Int32'], ['ColumnSize', 'System.Int32'],
      ['NumericPrecision', 'System.Int16'], ['NumericScale', 'System.Int16'], ['DataType', 'System.Type'],
      ['DataTypeName', 'System.String'], ['AllowDBNull', 'System.Boolean'], ['IsKey', 'System.Boolean'],
      ['IsUnique', 'System.Boolean'], ['IsLong', 'System.Boolean'], ['IsReadOnly', 'System.Boolean'],
      ['BaseColumnName', 'System.String'],
    ];
    return {
      name: 'SchemaTable',
      columns: cols.map(([name, type]) => ({ name, type })),
      rows: set.columns.map((c, i) => [
        V.string(c.name), V.int32(i), V.int32(c.size ?? -1), NULL, NULL, V.typeRef(c.type), V.string(c.dataTypeName),
        V.bool(c.allowDBNull ?? true), V.bool(false), V.bool(false), V.bool(false), V.bool(false), V.string(c.name),
      ]),
    };
  }

  columnSchema() {
    return (this.current?.columns ?? []).map((c, i) => ({
      ColumnName: c.name,
      ColumnOrdinal: i,
      ColumnSize: c.size ?? -1,
      DataType: c.type,
      DataTypeName: c.dataTypeName,
      AllowDBNull: c.allowDBNull ?? true,
      BaseColumnName: c.name,
    }));
  }
}

/** True for an object implementing the internal reader interface (driver readers and ResultReader). */
export function isReader(x) {
  return !!x && typeof x === 'object' && Array.isArray(x.fields) && typeof x.read === 'function' && typeof x.close === 'function';
}

/** A reader from a hook result: a reader, or result-set specs ({ columns, rows } or an array of them). */
export function asReader(result, operation) {
  if (isReader(result)) return result;
  if (result && typeof result === 'object' && (Array.isArray(result) || Array.isArray(result.columns))) return new ResultReader(result);
  throw invalidOperation(
    `The DbProxy hooks of operation ${operation} produced a result of type ${describe(result)}; expected a reader or { columns, rows }.`,
  );
}

/**
 * A DataTable-like result ({ name, columns: [{ name, type }], rows }) with cells converted to wire values by column
 * type, so hooks may build or change tables with JavaScript values.
 */
export function asTable(result, operation) {
  if (!result || typeof result !== 'object' || !Array.isArray(result.columns) || !Array.isArray(result.rows)) {
    throw invalidOperation(`The DbProxy hooks of operation ${operation} produced a result of type ${describe(result)}; expected a table { name, columns, rows }.`);
  }
  const columns = result.columns.map((c, i) => {
    const col = typeof c === 'string' ? { name: c } : c;
    return { name: String(col.name ?? `Column${i + 1}`), type: col.type ?? inferColumnType(result.rows, i, col.name) };
  });
  return {
    name: result.name ?? '',
    columns,
    rows: result.rows.map((row) => columns.map((c, i) => toWire(Array.isArray(row) ? row[i] : row?.[c.name], c.type))),
  };
}

export function describe(x) {
  if (x === null) return 'null';
  if (x === undefined) return 'undefined';
  return x?.constructor?.name ?? typeof x;
}

/** System.Data.IsolationLevel values; hooks may also assign the names. */
export const IsolationLevel = Object.freeze({
  Unspecified: -1,
  Chaos: 16,
  ReadUncommitted: 256,
  ReadCommitted: 4096,
  RepeatableRead: 65536,
  Serializable: 1048576,
  Snapshot: 16777216,
});

export function isolationLevelOf(v) {
  if (typeof v === 'number') return v;
  if (typeof v === 'string') {
    const key = Object.keys(IsolationLevel).find((k) => k.toLowerCase() === v.toLowerCase());
    if (key) return IsolationLevel[key];
  }
  throw invalidOperation(`'${v}' is not an isolation level.`);
}

export { CommandBehavior, DbProxyRejectedError };
