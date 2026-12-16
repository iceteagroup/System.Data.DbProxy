// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Oracle through node-oracledb (thin mode, no Oracle Client libraries), reproducing what ODP.NET
// (Oracle.ManagedDataAccess.Core 23) reports.
//
// node-oracledb opens the connection and runs the statements. The hooks of oracle-patch.js keep the exact NUMBER
// text, the exact bytes of DATE/TIMESTAMP values, the precision/scale of every described column and bind numbers and
// timestamps without going through JavaScript numbers and Dates. This module maps the described columns to the
// OracleDbType names and CLR types ODP.NET reports, converts the values as ODP.NET's accessors do, binds parameters
// positionally (ODP.NET's default, BindByName = false) with ODP.NET's type inference, and reproduces its errors
// (ORA-nnnnn messages followed by the help URL, OracleException, ErrorCode E_FAIL).

import oracledb from 'oracledb';
import { NoticeSink } from './index.js';
import { installOracleHooks, RAW, EXACT, PRECISION, SCALE, ExactNumber, ExactDate } from './oracle-patch.js';
import { oracleSchemaTable, oracleColumnSchema, oracleGetSchema } from './oracle-schema.js';
import {
  dbError, invalidOperation, notSupported, argumentError, invalidCast, canceledError, ClientError, E_FAIL,
} from '../errors.js';
import {
  V, NULL, Tag, parseDecimal, dayNumber, TICKS_PER_DAY, TICKS_PER_SECOND, splitTicks, fromDayNumber,
} from '../protocol/values.js';
import { IsolationLevel, ExecuteMode, CommandBehavior, Direction, DbType } from '../protocol/constants.js';

installOracleHooks();

export const ORACLE_EXCEPTION = 'Oracle.ManagedDataAccess.Client.OracleException';

/** Rows ODP.NET receives with the execute round trip; later fetches bring larger blocks. */
const FIRST_FETCH_ROWS = 25;
const FETCH_ROWS = 1000;
const TICKS_PER_MINUTE = 600000000n;

// ------------------------------------------------------------------------------------------------ errors

/** Message as ODP.NET shows it: the server text, a newline and the help URL without node-oracledb's "Help: ". */
export function oracleMessage(message) {
  return String(message ?? '').replace(/\nHelp: (https:\/\/)/g, '\n$1');
}

/** The OracleException for an ORA-nnnnn error. */
export function oracleError(number, message) {
  const text = oracleMessage(message);
  return dbError({
    message: text,
    exceptionType: ORACLE_EXCEPTION,
    errorCode: E_FAIL,
    number,
    errors: [{ message: text, number }],
  });
}

/** An ORA-nnnnn error ODP.NET raises itself (with Oracle's message text and help URL). */
export function clientOracleError(number, text) {
  const code = String(number).padStart(5, '0');
  return oracleError(number, `ORA-${code}: ${text}\nhttps://docs.oracle.com/error-help/db/ora-${code}/`);
}

export const cancelError = () => clientOracleError(1013, 'User requested cancel of current operation.');

/** Maps a node-oracledb error to what ODP.NET raises. */
function mapError(e) {
  if (e instanceof ClientError) return e;
  if (e && typeof e.errorNum === 'number' && /^ORA-\d+/.test(e.message ?? '')) {
    if (e.errorNum === 1013) return cancelError();
    return oracleError(e.errorNum, e.message);
  }
  const code = e?.code ?? '';
  if (code === 'NJS-098') {
    // node-oracledb checks the number of positional binds; the server would have refused the statement
    const m = /(\d+) bind placeholders were used in the SQL statement but (\d+) bind values were provided/.exec(e.message ?? '');
    if (m && Number(m[2]) > Number(m[1])) return clientOracleError(1006, 'Bind variable does not exist.');
    return clientOracleError(1008, 'value for bind variable placeholder  was not provided');
  }
  if (/^NJS-(500|501|503|521)/.test(code) || code === 'NJS-003') return brokenError();
  return e;
}

const brokenError = () => clientOracleError(3113, 'end-of-file on communication channel');

// ------------------------------------------------------------------------------------------------ types

/** ODP.NET's OracleDbType names (GetDataTypeName) and ProviderType values. */
export const OracleDbType = {
  BFile: 101, Blob: 102, Byte: 103, Char: 104, Clob: 105, Date: 106, Decimal: 107, Double: 108, Long: 109, LongRaw: 110,
  Int16: 111, Int32: 112, Int64: 113, IntervalDS: 114, IntervalYM: 115, NClob: 116, NChar: 117, NVarchar2: 119,
  Raw: 120, RefCursor: 121, Single: 122, TimeStamp: 123, TimeStampLTZ: 124, TimeStampTZ: 125, Varchar2: 126,
  XmlType: 127, BinaryDouble: 132, BinaryFloat: 133, Boolean: 134, Json: 135, ArrayAsJson: 136, ObjectAsJson: 137,
  Vector: 138,
};

/** Decimal digits of FLOAT(binary precision). */
const floatDigits = (b) => Math.ceil(b * 0.30103);

/** The OracleDbType ODP.NET reports for a NUMBER column of the given precision and scale. */
export function numberType(p, s) {
  if (s === -127) {
    // FLOAT(b) (unconstrained NUMBER when the precision is 0)
    if (p === 0) return 'Decimal';
    return floatDigits(p) <= 15 ? 'Double' : 'Decimal';
  }
  if (p === 0) return 'Decimal';
  if (s <= 0) {
    const digits = p - s;
    if (digits < 5) return 'Int16';
    if (digits < 10) return 'Int32';
    if (digits < 19) return 'Int64';
    return 'Decimal';
  }
  if (p <= 7) return 'Single';
  if (p <= 15) return 'Double';
  return 'Decimal';
}

const CLR = {
  Int16: 'System.Int16', Int32: 'System.Int32', Int64: 'System.Int64', Decimal: 'System.Decimal', Single: 'System.Single',
  Double: 'System.Double', BinaryFloat: 'System.Single', BinaryDouble: 'System.Double', Char: 'System.String',
  NChar: 'System.String', Varchar2: 'System.String', NVarchar2: 'System.String', Long: 'System.String', Clob: 'System.String',
  NClob: 'System.String', Raw: 'System.Byte[]', LongRaw: 'System.Byte[]', Blob: 'System.Byte[]', BFile: 'System.Byte[]',
  Date: 'System.DateTime', TimeStamp: 'System.DateTime', TimeStampTZ: 'System.DateTimeOffset', TimeStampLTZ: 'System.DateTime',
  IntervalYM: 'System.Int64', IntervalDS: 'System.TimeSpan', Boolean: 'System.Boolean', Json: 'System.String',
  XmlType: 'System.String', Vector: 'System.Object', RefCursor: 'System.Object', Object: 'System.Object',
};

/** The OracleDbType name of a described column (node-oracledb metadata). */
export function oracleTypeName(m) {
  const t = m.dbType;
  switch (t) {
    case oracledb.DB_TYPE_NUMBER:
      return numberType(m[PRECISION] ?? m.precision ?? 0, m[SCALE] ?? m.scale ?? -127);
    case oracledb.DB_TYPE_BINARY_INTEGER:
      return 'Int32';
    case oracledb.DB_TYPE_BINARY_FLOAT:
      return 'BinaryFloat';
    case oracledb.DB_TYPE_BINARY_DOUBLE:
      return 'BinaryDouble';
    case oracledb.DB_TYPE_CHAR:
      return 'Char';
    case oracledb.DB_TYPE_NCHAR:
      return 'NChar';
    case oracledb.DB_TYPE_VARCHAR:
      return 'Varchar2';
    case oracledb.DB_TYPE_NVARCHAR:
      return 'NVarchar2';
    case oracledb.DB_TYPE_LONG:
    case oracledb.DB_TYPE_LONG_NVARCHAR:
      return 'Long';
    case oracledb.DB_TYPE_CLOB:
      return 'Clob';
    case oracledb.DB_TYPE_NCLOB:
      return 'NClob';
    case oracledb.DB_TYPE_RAW:
      return 'Raw';
    case oracledb.DB_TYPE_LONG_RAW:
      return 'LongRaw';
    case oracledb.DB_TYPE_BLOB:
      return 'Blob';
    case oracledb.DB_TYPE_BFILE:
      return 'BFile';
    case oracledb.DB_TYPE_DATE:
      return 'Date';
    case oracledb.DB_TYPE_TIMESTAMP:
      return 'TimeStamp';
    case oracledb.DB_TYPE_TIMESTAMP_TZ:
      return 'TimeStampTZ';
    case oracledb.DB_TYPE_TIMESTAMP_LTZ:
      return 'TimeStampLTZ';
    case oracledb.DB_TYPE_INTERVAL_YM:
      return 'IntervalYM';
    case oracledb.DB_TYPE_INTERVAL_DS:
      return 'IntervalDS';
    case oracledb.DB_TYPE_BOOLEAN:
      return 'Boolean';
    case oracledb.DB_TYPE_JSON:
      return 'Json';
    case oracledb.DB_TYPE_ROWID:
    case oracledb.DB_TYPE_UROWID:
      return 'Varchar2';
    case oracledb.DB_TYPE_XMLTYPE:
      return 'XmlType';
    case oracledb.DB_TYPE_VECTOR:
      return 'Vector';
    case oracledb.DB_TYPE_CURSOR:
      return 'RefCursor';
    default:
      return 'Object';
  }
}

/** Field description of a described column: name, OracleDbType name, CLR type (and INTERVAL precisions). */
export function describeColumn(m) {
  const dataTypeName = oracleTypeName(m);
  const f = { name: m.name, dataTypeName, fieldType: CLR[dataTypeName] ?? 'System.Object', meta: m };
  if (dataTypeName === 'IntervalDS' || dataTypeName === 'IntervalYM') {
    f.precision = m[PRECISION];
    f.scale = m[SCALE];
  }
  return f;
}

/** Fetch types: BFILEs as their contents, NUMBER as exact text (see oracle-patch.js). CLOB/BLOB stay locators, read
 * when the row is read, so that an empty LOB is told from NULL. */
function fetchTypeHandler(m) {
  switch (m.dbType) {
    case oracledb.DB_TYPE_BFILE:
      return { type: oracledb.BUFFER };
    default:
      return undefined;
  }
}
fetchTypeHandler[EXACT] = true;

// ------------------------------------------------------------------------------------------------ values

/** { year, month, day, hour, minute, second, nanos } of the bytes of an Oracle DATE/TIMESTAMP. */
function dateParts(b) {
  return {
    year: (b[0] - 100) * 100 + (b[1] - 100),
    month: b[2],
    day: b[3],
    hour: b[4] - 1,
    minute: b[5] - 1,
    second: b[6] - 1,
    nanos: b.length >= 11 ? b.readUInt32BE(7) : 0,
  };
}

function partsTicks(p) {
  return BigInt(dayNumber(p.year, p.month, p.day)) * TICKS_PER_DAY
    + BigInt(p.hour * 3600 + p.minute * 60 + p.second) * TICKS_PER_SECOND
    + BigInt(Math.floor(p.nanos / 100));
}

/** Offset (minutes) of an Oracle TIMESTAMP WITH TIME ZONE value; region-based values report UTC. */
function tzOffset(b) {
  if (b.length < 13 || (b[11] & 0x80) !== 0) return 0;
  return (b[11] - 20) * 60 + (b[12] - 60);
}

/** Offset (minutes) of this process's local time zone at the given UTC ticks (the session time zone). */
function localOffsetAt(utcTicks) {
  const ms = Number((utcTicks - 621355968000000000n) / 10000n);
  const d = new Date(ms);
  return Number.isNaN(d.getTime()) ? 0 : -d.getTimezoneOffset();
}

/** A NUMBER text as { unscaled, scale } (node-oracledb writes ".5", "-1.25", "1e+125"...). */
function numberParts(text) {
  return parseDecimal(String(text));
}

/** Converts a fetched value as ODP.NET's GetValue does for the field. */
export function convert(field, v, conn) {
  if (v === null || v === undefined) return NULL;
  switch (field.dataTypeName) {
    case 'Decimal': {
      const d = numberParts(v);
      return d ? V.decimal(d.unscaled, d.scale) : V.string(String(v));
    }
    case 'Int16':
      return V.int16(Number(v));
    case 'Int32':
      return V.int32(Number(v));
    case 'Int64':
      return V.int64(BigInt(String(v).replace(/\.0*$/, '')));
    case 'Single':
      return V.single(Math.fround(Number(v)));
    case 'Double':
      return V.double(Number(v));
    case 'BinaryFloat':
      return V.single(Math.fround(Number(v)));
    case 'BinaryDouble':
      return V.double(Number(v));
    case 'Raw':
    case 'LongRaw':
    case 'Blob':
    case 'BFile':
      return V.binary(Buffer.isBuffer(v) ? v : Buffer.from(v));
    case 'Date': {
      const p = dateParts(v[RAW]);
      p.nanos = 0;
      return V.dateTime(partsTicks(p), 0);
    }
    case 'TimeStamp':
      return V.dateTime(partsTicks(dateParts(v[RAW])), 0);
    case 'TimeStampTZ': {
      const b = v[RAW];
      const offset = tzOffset(b);
      return V.dateTimeOffset(partsTicks(dateParts(b)) + BigInt(offset) * TICKS_PER_MINUTE, offset);
    }
    case 'TimeStampLTZ': {
      // stored in the database time zone; ODP.NET shows it in the session time zone (the machine's)
      const utc = partsTicks(dateParts(v[RAW])) - BigInt(conn?.dbTzOffset ?? 0) * TICKS_PER_MINUTE;
      return V.dateTime(utc + BigInt(localOffsetAt(utc)) * TICKS_PER_MINUTE, 0);
    }
    case 'IntervalYM':
      return V.int64(BigInt(v.years) * 12n + BigInt(v.months));
    case 'IntervalDS':
      return V.timeSpan(
        (BigInt(v.days) * 86400n + BigInt(v.hours) * 3600n + BigInt(v.minutes) * 60n + BigInt(v.seconds)) * TICKS_PER_SECOND
          + BigInt(Math.trunc(v.fseconds / 100)),
      );
    case 'Boolean':
      return V.bool(!!v);
    case 'Json':
      return V.string(typeof v === 'string' ? v : JSON.stringify(v));
    default:
      if (Buffer.isBuffer(v)) return V.string(v.toString('utf8'));
      if (typeof v === 'object' && typeof v.toString === 'function' && !(v instanceof Date)) return V.string(String(v));
      return V.string(String(v));
  }
}

// ------------------------------------------------------------------------------------------------ parameters

/** Exact decimal text of a wire number value (ODP.NET binds doubles with 15 significant digits). */
function numberText(tv) {
  switch (tv.t) {
    case Tag.Decimal: {
      const unscaled = BigInt(tv.v);
      const neg = unscaled < 0n;
      let digits = (neg ? -unscaled : unscaled).toString();
      let scale = tv.scale;
      while (scale > 0 && digits.length > 1 && digits.endsWith('0')) {
        digits = digits.slice(0, -1);
        scale--;
      }
      let s;
      if (scale <= 0) s = digits + (digits === '0' ? '' : '0'.repeat(-scale));
      else if (digits.length > scale) s = digits.slice(0, digits.length - scale) + '.' + digits.slice(digits.length - scale);
      else s = '0.' + '0'.repeat(scale - digits.length) + digits;
      return (neg && s !== '0' ? '-' : '') + s;
    }
    case Tag.Double:
      return significant(tv.v, 15);
    case Tag.Single:
      return significant(tv.v, 7);
    case Tag.True:
      return '1';
    case Tag.False:
      return '0';
    case Tag.String: {
      const d = parseDecimal(tv.v);
      if (!d) throw invalidCast('Specified cast is not valid.');
      return numberText({ t: Tag.Decimal, v: d.unscaled, scale: d.scale });
    }
    default:
      return String(tv.v);
  }
}

/** A double rounded to the given significant digits, as plain decimal text. */
function significant(d, digits) {
  if (!Number.isFinite(d)) throw argumentError('Value does not fall within the expected range.');
  if (d === 0) return '0';
  const p = parseDecimal(d.toPrecision(digits));
  return numberText({ t: Tag.Decimal, v: p.unscaled, scale: p.scale });
}

function ticksParts(ticks) {
  const day = Number(BigInt(ticks) / TICKS_PER_DAY);
  const rest = BigInt(ticks) % TICKS_PER_DAY;
  const { year, month, day: d } = fromDayNumber(day);
  const secs = Number(rest / TICKS_PER_SECOND);
  return {
    year, month, day: d, hour: Math.floor(secs / 3600), minute: Math.floor(secs / 60) % 60, second: secs % 60,
    nanos: Number(rest % TICKS_PER_SECOND) * 100,
  };
}

/** The text ODP.NET binds for a value given to a string parameter (Convert.ToString). */
function stringOf(tv) {
  switch (tv.t) {
    case Tag.String:
      return tv.v;
    case Tag.Char:
      return String.fromCharCode(tv.v);
    case Tag.True:
      return 'True';
    case Tag.False:
      return 'False';
    case Tag.Decimal:
    case Tag.Double:
    case Tag.Single:
      return numberText(tv);
    case Tag.Array:
      return `System.${arrayElementName(tv.elementTag)}[]`;
    default:
      return tv.v == null ? '' : String(tv.v);
  }
}

function arrayElementName(tag) {
  const names = {
    [Tag.String]: 'String', [Tag.Int32]: 'Int32', [Tag.Int64]: 'Int64', [Tag.Int16]: 'Int16', [Tag.Byte]: 'Byte',
    [Tag.Double]: 'Double', [Tag.Single]: 'Single', [Tag.Decimal]: 'Decimal', [Tag.True]: 'Boolean', [Tag.False]: 'Boolean',
  };
  return names[tag] ?? 'Object';
}

/** The OracleDbType ODP.NET infers from a parameter's value (no DbType set). */
function inferredType(tv) {
  if (!tv || tv.t === Tag.Null) return 'Varchar2';
  switch (tv.t) {
    case Tag.Int32:
    case Tag.Int64:
    case Tag.Int16:
    case Tag.Byte:
    case Tag.Decimal:
    case Tag.Double:
    case Tag.Single:
      return 'Decimal';
    case Tag.True:
    case Tag.False:
      return 'Boolean';
    case Tag.String:
    case Tag.Char:
      return 'Varchar2';
    case Tag.Binary:
      return 'Raw';
    case Tag.DateTime:
      return 'TimeStamp';
    case Tag.DateTimeOffset:
      return 'TimeStampTZ';
    case Tag.TimeSpan:
      return 'IntervalDS';
    case Tag.Array:
      if (tv.elementTag === Tag.String) return 'Varchar2';
      throw invalidCast('Unable to cast object of type \'System.Int32[]\' to type \'System.IConvertible\'.');
    default:
      throw argumentError('Value does not fall within the expected range.');
  }
}

/** The OracleDbType ODP.NET uses for an explicit DbType. */
function explicitType(dbType) {
  switch (dbType) {
    case DbType.AnsiString:
    case DbType.String:
      return 'Varchar2';
    case DbType.AnsiStringFixedLength:
    case DbType.StringFixedLength:
      return 'Char';
    case DbType.Int16:
      return 'Int16';
    case DbType.Int32:
      return 'Int32';
    case DbType.Int64:
      return 'Int64';
    case DbType.Byte:
      return 'Byte';
    case DbType.Decimal:
      return 'Decimal';
    case DbType.Double:
      return 'Double';
    case DbType.Single:
      return 'Single';
    case DbType.Boolean:
      return 'Boolean';
    case DbType.Date:
      return 'Date';
    case DbType.DateTime:
      return 'TimeStamp';
    case DbType.DateTimeOffset:
      return 'TimeStampTZ';
    case DbType.Binary:
      return 'Raw';
    case DbType.Time:
      throw argumentError("ORA-50028: Invalid parameter binding (Parameter 'ParameterName')");
    default:
      // DbType.Object...: refused when the command runs
      throw argumentError('ORA-50028: Invalid parameter binding');
  }
}

const NUMERIC = new Set(['Int16', 'Int32', 'Int64', 'Byte', 'Decimal', 'Double', 'Single']);

/** node-oracledb bind for a parameter (ODP.NET binds by position, in collection order). */
function bindOf(p) {
  const tv = p.value;
  const type = p.dbType !== undefined ? explicitType(p.dbType) : inferredType(tv);
  p.oracleType = type;
  const isNull = !tv || tv.t === Tag.Null;
  const dir = p.direction === Direction.Input ? oracledb.BIND_IN
    : p.direction === Direction.InputOutput ? oracledb.BIND_INOUT : oracledb.BIND_OUT;
  const input = dir !== oracledb.BIND_OUT;
  const out = (bind) => {
    if (dir !== oracledb.BIND_IN && bind.maxSize === undefined && bind.type === oracledb.DB_TYPE_VARCHAR) bind.maxSize = p.size > 0 ? p.size * 4 : 32767;
    if (dir === oracledb.BIND_IN) delete bind.maxSize;
    return bind;
  };
  if (NUMERIC.has(type)) {
    // output numbers come back as text, so that no digit is lost
    if (dir !== oracledb.BIND_IN) {
      return out({ dir, type: oracledb.DB_TYPE_VARCHAR, val: input && !isNull ? numberText(tv) : undefined });
    }
    return { dir, type: oracledb.DB_TYPE_NUMBER, val: isNull ? null : new ExactNumber(numberText(tv)) };
  }
  switch (type) {
    case 'Varchar2':
    case 'Char': {
      const s = input && !isNull ? stringOf(tv) : null;
      return out({ dir, type: type === 'Char' ? oracledb.DB_TYPE_CHAR : oracledb.DB_TYPE_VARCHAR, val: s === null ? null : s, maxSize: s === null ? undefined : Math.max(Buffer.byteLength(s), 1) });
    }
    case 'Boolean':
      return out({ dir, type: oracledb.DB_TYPE_BOOLEAN, val: input && !isNull ? tv.t === Tag.True || (tv.t !== Tag.False && Number(tv.v) !== 0) : null });
    case 'Raw':
      return out({ dir, type: oracledb.DB_TYPE_RAW, val: input && !isNull ? Buffer.from(tv.v) : null, maxSize: p.size > 0 ? p.size : 32767 });
    case 'Date':
    case 'TimeStamp':
    case 'TimeStampTZ': {
      const bindType = type === 'Date' ? oracledb.DB_TYPE_DATE : type === 'TimeStamp' ? oracledb.DB_TYPE_TIMESTAMP : oracledb.DB_TYPE_TIMESTAMP_TZ;
      if (!input || isNull) return { dir, type: bindType, val: null };
      let parts;
      if (tv.t === Tag.DateTimeOffset) {
        parts = { ...ticksParts(tv.v), offsetMinutes: type === 'TimeStampTZ' ? tv.offset : 0 };
      } else if (tv.t === Tag.DateTime) {
        parts = { ...ticksParts(tv.v), offsetMinutes: type === 'TimeStampTZ' ? localOffsetAt(BigInt(tv.v)) : 0 };
      } else {
        throw invalidCast('Specified cast is not valid.');
      }
      if (type === 'Date') parts.nanos = 0;
      return { dir, type: bindType, val: new ExactDate(parts) };
    }
    case 'IntervalDS': {
      if (!input || isNull) return { dir, type: oracledb.DB_TYPE_INTERVAL_DS, val: null };
      const ticks = BigInt(tv.v);
      const neg = ticks < 0n;
      const a = neg ? -ticks : ticks;
      const sgn = neg ? -1 : 1;
      const totalSeconds = a / TICKS_PER_SECOND;
      return {
        dir,
        type: oracledb.DB_TYPE_INTERVAL_DS,
        val: new oracledb.IntervalDS({
          days: sgn * Number(totalSeconds / 86400n),
          hours: sgn * Number((totalSeconds / 3600n) % 24n),
          minutes: sgn * Number((totalSeconds / 60n) % 60n),
          seconds: sgn * Number(totalSeconds % 60n),
          fseconds: sgn * Number(a % TICKS_PER_SECOND) * 100,
        }),
      };
    }
    default:
      throw argumentError('Value does not fall within the expected range.');
  }
}

/** Output value as ODP.NET reports it for the parameter's DbType. */
function outValue(p, v) {
  if (v === null || v === undefined) return NULL;
  switch (p.oracleType) {
    case 'Int16':
      return V.int16(Number(v));
    case 'Int32':
      return V.int32(Number(v));
    case 'Int64':
      return V.int64(BigInt(String(v).split('.')[0]));
    case 'Byte':
      return V.byte(Number(v));
    case 'Double':
      return V.double(Number(v));
    case 'Single':
      return V.single(Math.fround(Number(v)));
    case 'Decimal': {
      const d = parseDecimal(String(v));
      return d ? V.decimal(d.unscaled, d.scale) : V.string(String(v));
    }
    case 'Boolean':
      return V.bool(!!v);
    case 'Raw':
      return V.binary(Buffer.from(v));
    case 'Date': {
      const parts = dateParts(v[RAW]);
      parts.nanos = 0;
      return V.dateTime(partsTicks(parts), 0);
    }
    case 'TimeStamp':
      return V.dateTime(partsTicks(dateParts(v[RAW])), 0);
    case 'TimeStampTZ': {
      const b = v[RAW];
      const offset = tzOffset(b);
      return V.dateTimeOffset(partsTicks(dateParts(b)) + BigInt(offset) * TICKS_PER_MINUTE, offset);
    }
    case 'IntervalDS':
      return convert({ dataTypeName: 'IntervalDS' }, v);
    default:
      return V.string(String(v));
  }
}

// ------------------------------------------------------------------------------------------------ SQL

/** Statement kind of SQL text (comments and whitespace skipped): 'select' | 'dml' | 'plsql' | 'ddl' | 'other'. */
export function statementKind(sql) {
  const s = String(sql).replace(/^(\s|--[^\n]*\n?|\/\*[\s\S]*?\*\/)*/, '');
  const m = /^\(*\s*([A-Za-z]+)/.exec(s);
  const w = m ? m[1].toUpperCase() : '';
  if (w === 'SELECT' || w === 'WITH') return 'select';
  if (['INSERT', 'UPDATE', 'DELETE', 'MERGE'].includes(w)) return 'dml';
  if (['BEGIN', 'DECLARE', 'CALL'].includes(w)) return 'plsql';
  if (['CREATE', 'DROP', 'ALTER', 'TRUNCATE', 'GRANT', 'REVOKE', 'COMMENT', 'RENAME', 'ANALYZE', 'AUDIT', 'NOAUDIT', 'PURGE', 'FLASHBACK'].includes(w)) return 'ddl';
  return 'other';
}

/** True when SQL text has a :name or :n placeholder outside literals, quoted identifiers and comments. */
function hasPlaceholder(sql) {
  const re = /'(?:[^']|'')*'|"(?:[^"]|"")*"|--[^\n]*|\/\*[\s\S]*?\*\/|:(?:[A-Za-z_][A-Za-z0-9_$#]*|\d+)/g;
  let m;
  while ((m = re.exec(sql))) if (m[0][0] === ':') return true;
  return false;
}

function quoteIdentifier(name) {
  return '"' + String(name).replaceAll('"', '""') + '"';
}

/** Statement for CommandType.StoredProcedure: an anonymous block calling it with positional binds. */
function procedureSql(cmd) {
  const ret = cmd.parameters.find((p) => p.direction === Direction.ReturnValue);
  const args = cmd.parameters.filter((p) => p.direction !== Direction.ReturnValue);
  const ordered = ret ? [ret, ...args] : args;
  let n = 0;
  const marks = args.map(() => `:${++n + (ret ? 1 : 0)}`);
  const call = `${cmd.text.trim()}(${marks.join(', ')})`;
  return { sql: ret ? `BEGIN :1 := ${call}; END;` : `BEGIN ${call}; END;`, ordered };
}

// ------------------------------------------------------------------------------------------------ connection

export async function open(target, settings) {
  const c = new OracleConnection(target, settings);
  await c.connect();
  return c;
}

class OracleConnection extends NoticeSink {
  constructor(target, settings) {
    super();
    this.provider = 'oracle';
    this.target = target;
    this.settings = settings;
    this.inTransaction = false;
    this.dialect = {
      quotePrefix: '"',
      quoteSuffix: '"',
      parameterMarker: ':',
      supportsNamedParameters: true,
      supportsSavepoints: true,
      canCreateBatch: false,
    };
    this.active = null;
    this.database = '';
    this.fetchTypeHandler = fetchTypeHandler;
    this.mapError = mapError;
  }

  async connect() {
    const c = this.target.connection;
    const connectString = c.connectString ?? `${c.host}:${c.port ?? 1521}/${c.service ?? c.serviceName ?? c.database}`;
    const timeout = this.settings.connectTimeout > 0 ? this.settings.connectTimeout : 15;
    try {
      this.ora = await oracledb.getConnection({
        user: this.settings.user ?? undefined,
        password: this.settings.password ?? undefined,
        connectString,
        connectTimeout: timeout,
        transportConnectTimeout: timeout,
        // ODP.NET (Self Tuning off) describes every execution: a cached cursor would keep the bind types of its first run
        stmtCacheSize: 0,
        ...(c.options ?? {}),
      });
    } catch (e) {
      const m = mapError(e);
      if (m instanceof ClientError) throw m;
      throw clientOracleError(12541, `Cannot connect. No listener at host ${c.host} port ${c.port ?? 1521}.`);
    }
    this.serverVersion = this.ora.oracleServerVersionString ?? '';
    this.dataSource = connectString;
    this.broken = false;
    // ODP.NET sets the session time zone to the machine's (TIMESTAMP WITH LOCAL TIME ZONE, SESSIONTIMEZONE)
    try {
      const tz = process.env.TZ || Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
      await this.ora.execute(`ALTER SESSION SET TIME_ZONE = '${tz.replaceAll("'", "''")}'`);
    } catch {
      // unknown region: keep the database default
    }
    try {
      const r = await this.ora.execute('SELECT DBTIMEZONE FROM DUAL');
      const m = /^([+-])(\d\d):(\d\d)$/.exec(String(r.rows?.[0]?.[0] ?? ''));
      this.dbTzOffset = m ? (m[1] === '-' ? -1 : 1) * (parseInt(m[2], 10) * 60 + parseInt(m[3], 10)) : 0;
    } catch {
      this.dbTzOffset = 0;
    }
  }

  async close() {
    const ora = this.ora;
    this.ora = null;
    if (!ora) return;
    if (this.active) await this.active.closeQuietly();
    try {
      if (this.inTransaction) await ora.rollback();
    } catch {
      // closing anyway
    }
    try {
      await ora.close();
    } catch {
      // ignore
    }
  }

  checkIdle() {
    if (!this.ora || this.broken) throw invalidOperation('Connection must be open for this operation');
  }

  /** Runs SQL and returns all rows as arrays (internal queries). */
  async query(sql, binds = []) {
    const r = await this.ora.execute(sql, binds, { outFormat: oracledb.OUT_FORMAT_ARRAY, fetchTypeHandler, autoCommit: false });
    return r;
  }

  async execute(cmd) {
    this.checkIdle();
    if (this.active) await this.active.closeQuietly();
    if (this.inTransaction && !cmd.inTransaction) {
      // ODP.NET runs the command inside the connection's transaction anyway
    }
    let sql = cmd.text;
    let params = cmd.parameters;
    if (cmd.type === 4) {
      const p = procedureSql(cmd);
      sql = p.sql;
      params = p.ordered;
    } else if (cmd.type === 512) {
      sql = `SELECT * FROM ${cmd.text}`;
    }
    let binds = params.map((p) => bindOf(p));
    if (cmd.type !== 4 && binds.length > 0 && !hasPlaceholder(sql)) {
      // ODP.NET binds nothing when the statement has no placeholder
      binds = [];
      params = [];
    }
    const reader = new OracleReader(this, cmd, sql, binds, params);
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

  async run(sql, binds = [], options = {}) {
    const call = this.ora.execute(sql, binds, { autoCommit: !this.inTransaction, ...options });
    return call;
  }

  async control(sql) {
    this.checkIdle();
    if (this.active) await this.active.closeQuietly();
    try {
      await this.ora.execute(sql, [], { autoCommit: false });
    } catch (e) {
      throw mapError(e);
    }
  }

  async begin(level) {
    this.checkIdle();
    if (this.inTransaction) throw invalidOperation('ORA-50006: Connection is already part of a local or a distributed transaction');
    let sql;
    switch (level) {
      case IsolationLevel.Unspecified:
      case IsolationLevel.ReadCommitted:
        sql = 'SET TRANSACTION ISOLATION LEVEL READ COMMITTED';
        level = IsolationLevel.ReadCommitted;
        break;
      case IsolationLevel.Serializable:
        sql = 'SET TRANSACTION ISOLATION LEVEL SERIALIZABLE';
        break;
      default:
        throw argumentError("ORA-50002: IsolationLevel must be ReadCommitted or Serializable (Parameter 'isolationLevel')");
    }
    await this.control(sql);
    this.inTransaction = true;
    return { isolationLevel: level, supportsSavepoints: true };
  }

  async commit() {
    this.checkIdle();
    if (this.active) await this.active.closeQuietly();
    try {
      await this.ora.commit();
    } catch (e) {
      throw mapError(e);
    } finally {
      this.inTransaction = false;
    }
  }

  async rollback() {
    this.checkIdle();
    if (this.active) await this.active.closeQuietly();
    try {
      await this.ora.rollback();
    } catch (e) {
      throw mapError(e);
    } finally {
      this.inTransaction = false;
    }
  }

  // ODP.NET runs savepoint statements in an anonymous block, with the name as given (unquoted)
  async rollbackTo(name) {
    await this.control(`BEGIN ROLLBACK TO SAVEPOINT ${name}; END;`);
  }

  async save(name) {
    await this.control(`BEGIN SAVEPOINT ${name}; END;`);
  }

  async release() {
    // OracleTransaction.Release does nothing
  }

  async changeDatabase() {
    this.checkIdle();
    throw notSupported('Specified method is not supported.');
  }

  async getSchema(collection, restrictions) {
    this.checkIdle();
    if (this.active) await this.active.closeQuietly();
    return oracleGetSchema(this, collection, restrictions);
  }

  /** mode 1 = Cancel() (ORA-01013), mode 2 = cancellation token (the call reports cancellation). */
  cancel(mode) {
    const r = this.active;
    if (!r || r.finished) return;
    r.cancelMode = mode;
    this.ora?.break().catch(() => {});
  }
}

// ------------------------------------------------------------------------------------------------ reader

/** The contents of a LOB locator ('' / empty buffer for an empty LOB). */
async function readLob(lob) {
  try {
    const data = await lob.getData();
    if (data !== null) return data;
    return lob.type === oracledb.DB_TYPE_BLOB ? Buffer.alloc(0) : '';
  } finally {
    lob.destroy();
  }
}

const COMPILATION_ERROR = 'ORA-24344: A compilation error occurred while creating an object.\nhttps://docs.oracle.com/error-help/db/ora-24344/';

class OracleReader {
  constructor(conn, cmd, sql, binds, params) {
    this.conn = conn;
    this.cmd = cmd;
    this.sql = sql;
    this.binds = binds;
    this.params = params;
    this.fields = [];
    this.hasRows = false;
    this.recordsAffected = -1;
    this.finished = false;
    this.cancelMode = 0;
    this.timedOut = false;
    this.schemaOnly = (cmd.behavior & CommandBehavior.SchemaOnly) !== 0;
    this.singleRow = (cmd.behavior & CommandBehavior.SingleRow) !== 0;
    this.singleResult = (cmd.behavior & CommandBehavior.SingleResult) !== 0;
    this.results = [];
    this.current = null;
    this.buffer = [];
    this.rowsRead = 0;
    this.pendingError = null;
  }

  /** Runs node-oracledb's call with the command timeout (ODP.NET breaks the call: ORA-01013). */
  async call(promiseFn) {
    const timeout = this.cmd.timeout;
    let timer = null;
    if (timeout > 0) {
      timer = setTimeout(() => {
        this.timedOut = true;
        this.conn.ora?.break().catch(() => {});
      }, timeout * 1000);
      timer.unref?.();
    }
    try {
      return await promiseFn();
    } catch (e) {
      throw this.errorOf(e);
    } finally {
      if (timer) clearTimeout(timer);
    }
  }

  errorOf(e) {
    if (this.cancelMode === 2 && e?.errorNum === 1013) return canceledError();
    const m = mapError(e);
    if (m === e && !(e instanceof ClientError)) {
      if (!this.conn.ora || /^NJS-/.test(e?.code ?? '')) {
        this.conn.broken = true;
        return brokenError();
      }
    }
    return m;
  }

  async start() {
    const kind = statementKind(this.sql);
    this.kind = kind;
    if (this.schemaOnly && kind === 'select') {
      const info = await this.call(() => this.conn.ora.getStatementInfo(this.sql));
      this.fields = (info.metaData ?? []).map(describeColumn);
      this.finished = true;
      return;
    }
    const result = await this.call(() => this.conn.run(this.sql, this.binds, {
      resultSet: true,
      outFormat: oracledb.OUT_FORMAT_ARRAY,
      fetchTypeHandler,
      prefetchRows: FIRST_FETCH_ROWS,
      fetchArraySize: FETCH_ROWS,
    }));
    this.applyOutputs(result.outBinds);
    if (result.warning?.code === 'NJS-700') this.conn.addNotice({ message: COMPILATION_ERROR, number: 24344 });
    if (kind === 'dml' && typeof result.rowsAffected === 'number') this.recordsAffected = result.rowsAffected;
    if (result.resultSet) this.results.push(result.resultSet);
    if (result.implicitResults) this.results.push(...result.implicitResults);
    if (this.results.length === 0) {
      this.fields = [];
      this.finished = true;
      return;
    }
    await this.open(this.results.shift());
  }

  applyOutputs(outBinds) {
    if (!outBinds) return;
    const outs = this.params.map((p, i) => ({ p, i })).filter(({ p }) => p.direction !== Direction.Input);
    const values = Array.isArray(outBinds) ? outBinds : Object.values(outBinds);
    outs.forEach(({ p }, k) => {
      p.outValue = outValue(p, values[k]);
    });
  }

  async open(rs) {
    this.current = rs;
    this.fields = (rs.metaData ?? []).map(describeColumn);
    this.buffer = [];
    this.first = true;
    this.rowsRead = 0;
    this.exhausted = false;
    this.hasRows = false;
    await this.fill();
    this.hasRows = this.buffer.length > 0;
  }

  /** Fetches the next block of rows (the rows of a block that fails are not delivered, as with ODP.NET). */
  async fill() {
    if (this.exhausted || !this.current) return;
    const n = this.first ? FIRST_FETCH_ROWS : FETCH_ROWS;
    this.first = false;
    let rows;
    try {
      rows = await this.call(() => this.current.getRows(n));
    } catch (e) {
      this.exhausted = true;
      if (this.buffer.length === 0 && !this.hasRows && this.rowsRead === 0 && this.pendingErrorOnOpen !== false) {
        // an error with the first block is raised by Read (the reader itself opens)
      }
      this.pendingError = e;
      return;
    }
    if (rows.length < n) this.exhausted = true;
    for (const r of rows) this.buffer.push(r);
  }

  async read() {
    if (this.finished || !this.current) return null;
    if (this.singleRow && this.rowsRead >= 1) return null;
    if (this.buffer.length === 0 && !this.exhausted) await this.fill();
    if (this.buffer.length === 0) {
      if (this.pendingError) {
        const e = this.pendingError;
        this.pendingError = null;
        throw e;
      }
      return null;
    }
    const row = this.buffer.shift();
    this.rowsRead++;
    for (let i = 0; i < row.length; i++) {
      if (row[i] instanceof oracledb.Lob) row[i] = await this.call(() => readLob(row[i]));
    }
    return this.fields.map((f, i) => convert(f, row[i], this.conn));
  }

  async nextResult() {
    await this.closeCurrent();
    if (this.singleResult || this.results.length === 0) {
      await this.finish();
      this.fields = [];
      return false;
    }
    await this.open(this.results.shift());
    return true;
  }

  async closeCurrent() {
    const rs = this.current;
    this.current = null;
    this.buffer = [];
    this.pendingError = null;
    if (rs) {
      try {
        await rs.close();
      } catch {
        // closing anyway
      }
    }
  }

  async finish() {
    for (const rs of this.results) {
      try {
        await rs.close();
      } catch {
        // ignore
      }
    }
    this.results = [];
    this.finished = true;
    if (this.conn.active === this) this.conn.active = null;
  }

  async close() {
    await this.closeCurrent();
    await this.finish();
  }

  async closeQuietly() {
    try {
      await this.close();
    } catch {
      // ignore
    }
  }

  schemaTable() {
    return oracleSchemaTable(this.conn, this);
  }

  columnSchema() {
    return oracleColumnSchema(this.conn, this);
  }
}

export { OracleConnection, OracleReader, splitTicks };
