// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// SQL Server through tedious, reproducing what Microsoft.Data.SqlClient 7 reports.
//
// - Text commands without parameters are SQL batches; with parameters they are sp_executesql RPCs whose @params
//   declaration is built as SqlClient builds it. Values whose JavaScript representation would lose precision
//   (decimal, money, date/time types) travel as strings that SQL Server converts to the declared type.
// - Values are read from the exact TDS bytes (tds-patch.js) and converted like SqlClient does.
// - Errors and informational messages are grouped per DONE token as SqlClient groups them: messages of a statement
//   that failed become the SqlException (errors first, then warnings); otherwise they are InfoMessage notices.

import { createRequire } from 'node:module';
import { NoticeSink } from './index.js';
import { installTediousHooks, DBPROXY, RAW } from './tds-patch.js';
import {
  dbError, invalidOperation, argumentError, argumentOutOfRange, E_FAIL, ClientError,
} from '../errors.js';
import {
  V, NULL, Tag, dayNumber, TICKS_PER_DAY, guidFromString, formatDecimal, formatTicks, clockTicks, formatOffset,
} from '../protocol/values.js';
import { DbType, IsolationLevel, ExecuteMode, CommandBehavior, Direction } from '../protocol/constants.js';
import { sqlServerSchemaTable, sqlServerColumnSchema, sqlServerGetSchema } from './sqlserver-schema.js';

const require = createRequire(import.meta.url);
const tedious = require('tedious');
const cjs = (m) => m.default ?? m;
const RpcRequestPayload = cjs(require('tedious/lib/rpcrequest-payload.js'));
const SqlBatchPayload = cjs(require('tedious/lib/sqlbatch-payload.js'));
const { TYPE: PACKET_TYPE } = require('tedious/lib/packet.js');
const SpecialStoredProcedure = cjs(require('tedious/lib/special-stored-procedure.js'));
const { TYPES, ISOLATION_LEVEL } = tedious;

installTediousHooks();

const SQL_EXCEPTION = 'Microsoft.Data.SqlClient.SqlException';
const SQL_ERROR_CODE = -2146232060;
const DONE_SELECT = 0xc1;
const HIGH_WATER = 2000;
const TRANSIENT = new Set([4060, 4221, 40143, 40197, 40501, 40540, 40613, 42108, 42109, 49918, 49919, 49920, 615, 926]);
const BASE_1900 = BigInt(dayNumber(1900, 1, 1)) * TICKS_PER_DAY;

// ------------------------------------------------------------------------------------------------ errors

function msgInfo(t) {
  return {
    message: t.message,
    number: t.number,
    state: t.state,
    class: t.class,
    server: t.serverName ?? '',
    procedure: t.procName ?? '',
    lineNumber: t.lineNumber ?? 0,
  };
}

/** SqlException from the error and warning tokens of one failed statement. */
function sqlException(errors, warnings = []) {
  const all = [...errors, ...warnings].map(msgInfo);
  const first = all[0];
  return dbError({
    message: all.map((e) => e.message).join('\n'),
    exceptionType: SQL_EXCEPTION,
    errorCode: SQL_ERROR_CODE,
    number: first.number,
    state: first.state,
    class: first.class,
    server: first.server,
    procedure: first.procedure,
    lineNumber: first.lineNumber,
    isTransient: TRANSIENT.has(first.number),
    errors: all,
  });
}

function syntheticException(server, ...messages) {
  return sqlException(messages.map(([number, cls, message]) => ({ number, state: 0, class: cls, message, serverName: server, procName: '', lineNumber: 0 })));
}

const CANCEL_MESSAGES = [
  [0, 11, 'A severe error occurred on the current command.  The results, if any, should be discarded.'],
  [0, 11, 'Operation cancelled by user.'],
];
const TIMEOUT_MESSAGE = [-2, 11, 'Execution Timeout Expired.  The timeout period elapsed prior to completion of the operation or the server is not responding.'];

// ------------------------------------------------------------------------------------------------ values

function readUIntLE(b, off, len) {
  let v = 0n;
  for (let i = len - 1; i >= 0; i--) v = (v << 8n) | BigInt(b[off + i]);
  return v;
}

const pow10 = (n) => 10n ** BigInt(n);

function decodeDecimal(b, scale) {
  // [len][sign][magnitude LE]
  const len = b[0];
  const sign = b[1];
  const mag = readUIntLE(b, 2, len - 1);
  return V.decimal(sign === 1 ? mag : -mag, scale);
}

function moneyOf(b, off, len) {
  if (len === 4) return V.decimal(BigInt(b.readInt32LE(off)), 4);
  const high = BigInt(b.readInt32LE(off));
  const low = BigInt(b.readUInt32LE(off + 4));
  return V.decimal((high << 32n) + low, 4);
}

function dateTimeOf(b, off, len) {
  if (len === 4) {
    const days = b.readUInt16LE(off);
    const minutes = b.readUInt16LE(off + 2);
    return V.dateTime(BASE_1900 + BigInt(days) * TICKS_PER_DAY + BigInt(minutes) * 600000000n, 0);
  }
  const days = b.readInt32LE(off);
  const time = b.readUInt32LE(off + 4);
  // SqlDateTime.ToDateTime: milliseconds = (long)(time / 0.3 + 0.5)
  const ms = Math.floor(time / 0.3 + 0.5);
  return V.dateTime(BASE_1900 + BigInt(days) * TICKS_PER_DAY + BigInt(ms) * 10000n, 0);
}

const timeTicksOf = (b, off, len, scale) => readUIntLE(b, off, len) * pow10(7 - scale);
const dateDaysOf = (b, off) => b[off] | (b[off + 1] << 8) | (b[off + 2] << 16);

/** Exact value of a raw TDS value captured by the hook (bytes as read by tedious, including length prefixes). */
function decodeRaw(typeName, raw, metadata, jsValue) {
  switch (typeName) {
    case 'DecimalN':
    case 'NumericN':
    case 'Decimal':
    case 'Numeric':
      return decodeDecimal(raw, metadata.scale);
    case 'Money':
      return moneyOf(raw, 0, 8);
    case 'SmallMoney':
      return moneyOf(raw, 0, 4);
    case 'MoneyN':
      return moneyOf(raw, 1, raw[0]);
    case 'DateTime':
      return dateTimeOf(raw, 0, 8);
    case 'SmallDateTime':
      return dateTimeOf(raw, 0, 4);
    case 'DateTimeN':
      return dateTimeOf(raw, 1, raw[0]);
    case 'Date':
      return V.dateTime(BigInt(dateDaysOf(raw, 1)) * TICKS_PER_DAY, 0);
    case 'Time':
      return V.timeSpan(timeTicksOf(raw, 1, raw[0], metadata.scale));
    case 'DateTime2': {
      const len = raw[0];
      const t = timeTicksOf(raw, 1, len - 3, metadata.scale);
      return V.dateTime(BigInt(dateDaysOf(raw, 1 + len - 3)) * TICKS_PER_DAY + t, 0);
    }
    case 'DateTimeOffset': {
      const len = raw[0];
      const t = timeTicksOf(raw, 1, len - 5, metadata.scale);
      const utc = BigInt(dateDaysOf(raw, 1 + len - 5)) * TICKS_PER_DAY + t;
      const offset = raw.readInt16LE(1 + len - 2);
      return V.dateTimeOffset(utc + BigInt(offset) * 600000000n, offset);
    }
    case 'Variant':
      return decodeVariant(raw, jsValue);
    default:
      return null;
  }
}

/** sql_variant: [u32 length][base type][prop bytes][props][value]. */
function decodeVariant(raw, jsValue) {
  const baseType = raw[4];
  const propBytes = raw[5];
  const data = 6 + propBytes;
  const len = raw.length - data;
  switch (baseType) {
    case 0x6a:
    case 0x6c: {
      const scale = raw[7];
      const sign = raw[data];
      const mag = readUIntLE(raw, data + 1, len - 1);
      return V.decimal(sign === 1 ? mag : -mag, scale);
    }
    case 0x3c:
      return moneyOf(raw, data, 8);
    case 0x7a:
      return moneyOf(raw, data, 4);
    case 0x3d:
      return dateTimeOf(raw, data, 8);
    case 0x3a:
      return dateTimeOf(raw, data, 4);
    case 0x28:
      return V.dateTime(BigInt(dateDaysOf(raw, data)) * TICKS_PER_DAY, 0);
    case 0x29:
      return V.timeSpan(timeTicksOf(raw, data, len, raw[6]));
    case 0x2a:
      return V.dateTime(BigInt(dateDaysOf(raw, data + len - 3)) * TICKS_PER_DAY + timeTicksOf(raw, data, len - 3, raw[6]), 0);
    case 0x2b: {
      const utc = BigInt(dateDaysOf(raw, data + len - 5)) * TICKS_PER_DAY + timeTicksOf(raw, data, len - 5, raw[6]);
      const offset = raw.readInt16LE(data + len - 2);
      return V.dateTimeOffset(utc + BigInt(offset) * 600000000n, offset);
    }
    case 0x30:
      return V.byte(raw[data]);
    case 0x34:
      return V.int16(raw.readInt16LE(data));
    case 0x38:
      return V.int32(raw.readInt32LE(data));
    case 0x7f:
      return V.int64(raw.readBigInt64LE(data));
    case 0x32:
      return V.bool(raw[data] !== 0);
    case 0x3b:
      return V.single(raw.readFloatLE(data));
    case 0x3e:
      return V.double(raw.readDoubleLE(data));
    case 0x24:
      return V.guid(guidFromString(String(jsValue)));
    case 0xa5:
    case 0xad:
      return V.binary(Buffer.from(raw.subarray(data + 0)));
    default:
      return typeof jsValue === 'string' ? V.string(jsValue) : V.string(String(jsValue));
  }
}

/** SqlClient's GetDataTypeName / GetFieldType for a tedious column metadata entry. */
export function describeColumn(meta) {
  const t = meta.type.name;
  const len = meta.dataLength;
  const d = (dataTypeName, fieldType) => ({ name: meta.colName, dataTypeName, fieldType, meta });
  switch (t) {
    case 'TinyInt':
      return d('tinyint', 'System.Byte');
    case 'SmallInt':
      return d('smallint', 'System.Int16');
    case 'Int':
      return d('int', 'System.Int32');
    case 'BigInt':
      return d('bigint', 'System.Int64');
    case 'IntN':
      return len === 1 ? d('tinyint', 'System.Byte') : len === 2 ? d('smallint', 'System.Int16') : len === 8 ? d('bigint', 'System.Int64') : d('int', 'System.Int32');
    case 'Bit':
    case 'BitN':
      return d('bit', 'System.Boolean');
    case 'Real':
      return d('real', 'System.Single');
    case 'Float':
      return d('float', 'System.Double');
    case 'FloatN':
      return len === 4 ? d('real', 'System.Single') : d('float', 'System.Double');
    case 'Money':
      return d('money', 'System.Decimal');
    case 'SmallMoney':
      return d('smallmoney', 'System.Decimal');
    case 'MoneyN':
      return len === 4 ? d('smallmoney', 'System.Decimal') : d('money', 'System.Decimal');
    case 'Decimal':
    case 'DecimalN':
    case 'Numeric':
    case 'NumericN':
      return d('decimal', 'System.Decimal');
    case 'DateTime':
      return d('datetime', 'System.DateTime');
    case 'SmallDateTime':
      return d('smalldatetime', 'System.DateTime');
    case 'DateTimeN':
      return len === 4 ? d('smalldatetime', 'System.DateTime') : d('datetime', 'System.DateTime');
    case 'Date':
      return d('date', 'System.DateTime');
    case 'Time':
      return d('time', 'System.TimeSpan');
    case 'DateTime2':
      return d('datetime2', 'System.DateTime');
    case 'DateTimeOffset':
      return d('datetimeoffset', 'System.DateTimeOffset');
    case 'Char':
    case 'BigChar':
      return d('char', 'System.String');
    case 'VarChar':
    case 'BigVarChar':
      return d('varchar', 'System.String');
    case 'NChar':
      return d('nchar', 'System.String');
    case 'NVarChar':
      return d('nvarchar', 'System.String');
    case 'Text':
      return d('text', 'System.String');
    case 'NText':
      return d('ntext', 'System.String');
    case 'Xml':
      return d('xml', 'System.String');
    case 'Binary':
    case 'BigBinary':
      return meta.userType === 80 ? d('timestamp', 'System.Byte[]') : d('binary', 'System.Byte[]');
    case 'VarBinary':
    case 'BigVarBinary':
      return meta.userType === 80 ? d('timestamp', 'System.Byte[]') : d('varbinary', 'System.Byte[]');
    case 'Image':
      return d('image', 'System.Byte[]');
    case 'UniqueIdentifier':
      return d('uniqueidentifier', 'System.Guid');
    case 'Variant':
      return d('sql_variant', 'System.Object');
    case 'UDT':
      return d(meta.udtInfo?.typeName ?? 'udt', 'System.Byte[]');
    default:
      return d(String(t).toLowerCase(), 'System.String');
  }
}

/**
 * SqlClient returns xml through SqlXml (an XmlReader written back with XmlWriter): empty elements get a space
 * before '/>' and '>' is escaped in text and attribute values. SQL Server's own serialization differs only there.
 */
export function dotnetXml(s) {
  let out = '';
  let i = 0;
  const n = s.length;
  while (i < n) {
    if (s.startsWith('<!--', i)) {
      const e = s.indexOf('-->', i);
      const j = e < 0 ? n : e + 3;
      out += s.slice(i, j);
      i = j;
    } else if (s.startsWith('<?', i)) {
      const e = s.indexOf('?>', i);
      const j = e < 0 ? n : e + 2;
      out += s.slice(i, j);
      i = j;
    } else if (s.startsWith('<![CDATA[', i)) {
      const e = s.indexOf(']]>', i);
      const j = e < 0 ? n : e + 3;
      out += s.slice(i, j);
      i = j;
    } else if (s[i] === '<') {
      let tag = '<';
      i++;
      let quote = null;
      while (i < n) {
        const c = s[i];
        if (quote) {
          if (c === quote) quote = null;
          tag += c === '>' ? '&gt;' : c;
          i++;
          continue;
        }
        if (c === '"' || c === "'") quote = c;
        if (c === '>') {
          i++;
          if (tag.endsWith('/') && !/\s\/$/.test(tag)) tag = tag.slice(0, -1) + ' /';
          tag += '>';
          break;
        }
        tag += c;
        i++;
      }
      out += tag;
    } else {
      out += s[i] === '>' ? '&gt;' : s[i];
      i++;
    }
  }
  return out;
}

/** Converts a tedious column value (or the raw bytes captured by the hook) to the wire value SqlClient yields. */
function cellOf(field, value) {
  if (value === null || value === undefined) return NULL;
  if (field.dataTypeName === 'xml') return V.string(dotnetXml(String(value)));
  if (typeof value === 'object' && value[RAW]) {
    const v = decodeRaw(field.meta.type.name, value[RAW], field.meta, value.value);
    if (v) return v;
    value = value.value;
  }
  switch (field.fieldType) {
    case 'System.Byte':
      return V.byte(value);
    case 'System.Int16':
      return V.int16(value);
    case 'System.Int32':
      return V.int32(value);
    case 'System.Int64':
      return V.int64(BigInt(value));
    case 'System.Boolean':
      return V.bool(!!value);
    case 'System.Single':
      return V.single(value);
    case 'System.Double':
      return V.double(value);
    case 'System.Guid':
      return V.guid(guidFromString(String(value)));
    case 'System.Byte[]':
      return V.binary(Buffer.isBuffer(value) ? value : Buffer.from(value));
    case 'System.String':
      return V.string(String(value));
    default:
      if (Buffer.isBuffer(value)) return V.binary(value);
      if (typeof value === 'number') return Number.isInteger(value) ? V.int32(value) : V.double(value);
      return V.string(String(value));
  }
}

// ------------------------------------------------------------------------------------------------ parameters

const CLR_OF = {
  [Tag.SByte]: 'System.SByte', [Tag.UInt16]: 'System.UInt16', [Tag.UInt32]: 'System.UInt32', [Tag.UInt64]: 'System.UInt64',
};

function noMapping(tv) {
  let name = CLR_OF[tv.t];
  if (tv.t === Tag.Array) name = (tv.elementTag === Tag.Int32 ? 'System.Int32' : tv.elementTag === Tag.String ? 'System.String' : 'System.Object') + '[]';
  return argumentError(`No mapping exists from object type ${name ?? 'System.Object'} to a known managed provider native type.`);
}

/** Precision and scale SqlClient derives from a decimal value (SqlDecimal). */
function decimalFacets(tv) {
  const digits = (tv.v < 0n ? -tv.v : tv.v).toString().replace(/^0+/, '').length;
  const scale = Math.max(0, tv.scale);
  return { precision: Math.max(digits, scale, 1), scale };
}

const pad2 = (n) => String(n).padStart(2, '0');

/** Text of a DateTime as SqlClient's datetime conversion rounds it (to 1/300 s), in ISO format. */
function datetimeText(ticks) {
  const day = ticks / TICKS_PER_DAY;
  const timeTicks = Number(ticks % TICKS_PER_DAY);
  // SqlDateTime(DateTime): time = (int)(ms * 0.3 + 0.5) in 1/300 s
  let t300 = Math.floor((timeTicks / 10000) * 0.3 + 0.5);
  let d = day;
  if (t300 >= 25920000) {
    t300 -= 25920000;
    d += 1n;
  }
  const ms = Math.floor(t300 / 0.3 + 0.5);
  const all = d * TICKS_PER_DAY + BigInt(ms) * 10000n;
  return formatTicks(all, { digits: 3, separator: 'T' });
}

/** The declaration type, the carrier (tedious type and value) and whether the value is sent at all. */
function sqlParameter(p) {
  const s = sqlParameterCore(p);
  // SqlClient leaves an input parameter whose Value is null out of the RPC (it stays declared); output parameters
  // are always sent
  if (p.direction !== Direction.Input) s.omit = false;
  if (s.type === TYPES.VarBinary && s.length === undefined && !/max/.test(s.decl)) s.length = parseInt(/\((\d+)\)/.exec(s.decl)?.[1] ?? '8000', 10);
  if (s.type === TYPES.VarBinary && /max/.test(s.decl)) s.length = undefined;
  return s;
}

function sqlParameterCore(p) {
  const tv = p.value;
  const output = p.direction === Direction.Output || p.direction === Direction.InputOutput;
  let dbType = p.dbType;
  if (dbType === undefined && p.dataTypeName) {
    const bare = p.dataTypeName.split('(')[0].trim().toLowerCase();
    dbType = TYPE_NAME_DBTYPE[bare];
  }
  const isNull = tv === undefined || tv.t === Tag.Null;
  if (dbType === undefined || dbType === DbType.Object) {
    if (isNull) {
      if (dbType === DbType.Object) return { decl: 'sql_variant', type: TYPES.NVarChar, value: null, omit: tv === undefined };
      return { decl: stringDecl('nvarchar', p, 4000), type: TYPES.NVarChar, value: null, omit: tv === undefined, length: p.size || undefined };
    }
    const inferred = inferFromValue(p, tv);
    if (dbType === DbType.Object) return { ...inferred, decl: 'sql_variant' };
    return inferred;
  }
  return fromDbType(p, dbType, tv, isNull, output);
}

const TYPE_NAME_DBTYPE = {
  varchar: DbType.AnsiString, nvarchar: DbType.String, char: DbType.AnsiStringFixedLength, nchar: DbType.StringFixedLength,
  int: DbType.Int32, bigint: DbType.Int64, smallint: DbType.Int16, tinyint: DbType.Byte, bit: DbType.Boolean,
  decimal: DbType.Decimal, numeric: DbType.Decimal, money: DbType.Currency, float: DbType.Double, real: DbType.Single,
  date: DbType.Date, datetime: DbType.DateTime, datetime2: DbType.DateTime2, time: DbType.Time,
  datetimeoffset: DbType.DateTimeOffset, uniqueidentifier: DbType.Guid, varbinary: DbType.Binary, binary: DbType.Binary,
  xml: DbType.Xml, sql_variant: DbType.Object,
};

function stringDecl(kind, p, max) {
  const len = p.value && p.value.t === Tag.String ? p.value.v.length : 0;
  if (p.size > 0) return p.size > max ? `${kind}(max)` : `${kind}(${p.size})`;
  if (p.size < 0) return `${kind}(max)`;
  return len > max ? `${kind}(max)` : `${kind}(${max})`;
}

function fixedDecl(kind, p) {
  const len = p.value && p.value.t === Tag.String ? p.value.v.length : 0;
  return `${kind}(${p.size > 0 ? p.size : Math.max(len, 1)})`;
}

function inferFromValue(p, tv) {
  switch (tv.t) {
    case Tag.True:
    case Tag.False:
      return { decl: 'bit', type: TYPES.Bit, value: tv.t === Tag.True };
    case Tag.Byte:
      return { decl: 'tinyint', type: TYPES.TinyInt, value: tv.v };
    case Tag.Int16:
      return { decl: 'smallint', type: TYPES.SmallInt, value: tv.v };
    case Tag.Int32:
      return { decl: 'int', type: TYPES.Int, value: tv.v };
    case Tag.Int64:
      return { decl: 'bigint', type: TYPES.BigInt, value: tv.v };
    case Tag.Single:
      return { decl: 'real', type: TYPES.Real, value: tv.v };
    case Tag.Double:
      return { decl: 'float', type: TYPES.Float, value: tv.v };
    case Tag.Decimal: {
      const f = decimalFacets(tv);
      return { decl: `decimal(${p.precision || f.precision},${p.scale || f.scale})`, type: TYPES.NVarChar, value: formatDecimal(tv.v, tv.scale) };
    }
    case Tag.String:
      return { decl: stringDecl('nvarchar', p, 4000), type: TYPES.NVarChar, value: p.size > 0 ? tv.v.slice(0, p.size) : tv.v };
    case Tag.Char:
      return { decl: stringDecl('nvarchar', { ...p, value: V.string('x') }, 4000), type: TYPES.NVarChar, value: String.fromCharCode(tv.v) };
    case Tag.Guid:
      return { decl: 'uniqueidentifier', type: TYPES.UniqueIdentifier, value: guidText(tv) };
    case Tag.Binary: {
      const len = tv.v.length;
      const decl = p.size > 0 ? (p.size > 8000 ? 'varbinary(max)' : `varbinary(${p.size})`) : len > 8000 ? 'varbinary(max)' : 'varbinary(8000)';
      return { decl, type: TYPES.VarBinary, value: p.size > 0 ? tv.v.subarray(0, p.size) : tv.v, length: undefined };
    }
    case Tag.DateTime:
      return { decl: 'datetime', type: TYPES.NVarChar, value: datetimeText(clockTicks(tv)) };
    case Tag.DateTimeOffset:
      return { decl: 'datetimeoffset(7)', type: TYPES.NVarChar, value: dtoText(tv) };
    case Tag.TimeSpan:
      return { decl: 'time(7)', type: TYPES.NVarChar, value: timeText(tv.v) };
    case Tag.DateOnly:
      return { decl: 'date', type: TYPES.NVarChar, value: formatTicks(BigInt(tv.v) * TICKS_PER_DAY, { digits: 0 }).slice(0, 10) };
    case Tag.TimeOnly:
      return { decl: 'time(7)', type: TYPES.NVarChar, value: timeText(tv.v) };
    default:
      throw noMapping(tv);
  }
}

const guidText = (tv) => {
  const h = tv.v.toString('hex');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
};

function timeText(ticks) {
  ticks = BigInt(ticks);
  if (ticks < 0n || ticks >= TICKS_PER_DAY) {
    throw argumentOutOfRange(`SqlDbType.Time overflow.  Value '${ticks}' is out of range.  Must be between 00:00:00.0000000 and 23:59:59.9999999.`);
  }
  return formatTicks(ticks, { digits: 7 }).slice(11);
}

function dtoText(tv) {
  return formatTicks(BigInt(tv.v), { digits: 7 }) + ' ' + formatOffset(tv.offset);
}

function numericValue(tv) {
  switch (tv.t) {
    case Tag.True:
      return 1;
    case Tag.False:
      return 0;
    case Tag.Int64:
    case Tag.UInt64:
      return tv.v;
    case Tag.Decimal:
      return Number(formatDecimal(tv.v, tv.scale));
    default:
      return typeof tv.v === 'number' ? tv.v : Number(tv.v);
  }
}

function fromDbType(p, dbType, tv, isNull, output) {
  const omit = tv === undefined;
  const str = () => (isNull ? null : tv.t === Tag.String ? tv.v : tv.t === Tag.Char ? String.fromCharCode(tv.v) : tv.t === Tag.Guid ? guidText(tv) : String(tv.v));
  switch (dbType) {
    case DbType.AnsiString:
      return { decl: stringDecl('varchar', p, 8000), type: TYPES.VarChar, value: str(), omit, length: p.size || undefined };
    case DbType.String:
      return { decl: stringDecl('nvarchar', p, 4000), type: TYPES.NVarChar, value: str(), omit, length: p.size || undefined };
    case DbType.AnsiStringFixedLength:
      return { decl: fixedDecl('char', p), type: TYPES.VarChar, value: str(), omit };
    case DbType.StringFixedLength:
      return { decl: fixedDecl('nchar', p), type: TYPES.NVarChar, value: str(), omit };
    case DbType.Int32:
      return { decl: 'int', type: TYPES.Int, value: isNull ? null : Number(numericValue(tv)), omit };
    case DbType.Int64:
      return { decl: 'bigint', type: TYPES.BigInt, value: isNull ? null : BigInt(numericValue(tv)), omit };
    case DbType.Int16:
      return { decl: 'smallint', type: TYPES.SmallInt, value: isNull ? null : Number(numericValue(tv)), omit };
    case DbType.Byte:
      return { decl: 'tinyint', type: TYPES.TinyInt, value: isNull ? null : Number(numericValue(tv)), omit };
    case DbType.Boolean:
      return { decl: 'bit', type: TYPES.Bit, value: isNull ? null : !!numericValue(tv), omit };
    case DbType.Decimal:
    case DbType.VarNumeric: {
      const f = !isNull && tv.t === Tag.Decimal ? decimalFacets(tv) : { precision: 29, scale: 0 };
      const decl = `decimal(${p.precision || f.precision},${p.scale || f.scale})`;
      if (output) return { decl, type: TYPES.Decimal, value: isNull ? null : numericValue(tv), omit, precision: p.precision || f.precision, scale: p.scale || f.scale };
      return { decl, type: TYPES.NVarChar, value: isNull ? null : tv.t === Tag.Decimal ? formatDecimal(tv.v, tv.scale) : String(numericValue(tv)), omit };
    }
    case DbType.Currency:
      return { decl: 'money', type: TYPES.NVarChar, value: isNull ? null : tv.t === Tag.Decimal ? formatDecimal(tv.v, tv.scale) : String(numericValue(tv)), omit };
    case DbType.Double:
      return { decl: 'float', type: TYPES.Float, value: isNull ? null : Number(numericValue(tv)), omit };
    case DbType.Single:
      return { decl: 'real', type: TYPES.Real, value: isNull ? null : Number(numericValue(tv)), omit };
    case DbType.Date:
      return { decl: 'date', type: TYPES.NVarChar, value: isNull ? null : dateText(tv), omit };
    case DbType.DateTime:
      return { decl: 'datetime', type: TYPES.NVarChar, value: isNull ? null : datetimeText(ticksOf(tv)), omit };
    case DbType.DateTime2:
      return { decl: `datetime2(${p.scale || 7})`, type: TYPES.NVarChar, value: isNull ? null : formatTicks(ticksOf(tv), { digits: 7 }), omit };
    case DbType.Time:
      return { decl: `time(${p.scale || 7})`, type: TYPES.NVarChar, value: isNull ? null : timeText(tv.t === Tag.DateTime ? BigInt(tv.v) % TICKS_PER_DAY : tv.v), omit };
    case DbType.DateTimeOffset:
      return {
        decl: `datetimeoffset(${p.scale || 7})`, type: TYPES.NVarChar,
        value: isNull ? null : tv.t === Tag.DateTimeOffset ? dtoText(tv) : formatTicks(ticksOf(tv), { digits: 7 }) + ' +00:00', omit,
      };
    case DbType.Guid:
      return { decl: 'uniqueidentifier', type: TYPES.UniqueIdentifier, value: isNull ? null : tv.t === Tag.Guid ? guidText(tv) : String(tv.v), omit };
    case DbType.Binary: {
      const len = !isNull && tv.t === Tag.Binary ? tv.v.length : 0;
      const decl = p.size > 0 ? (p.size > 8000 ? 'varbinary(max)' : `varbinary(${p.size})`) : len > 8000 ? 'varbinary(max)' : 'varbinary(8000)';
      return { decl, type: TYPES.VarBinary, value: isNull ? null : tv.v, omit, length: p.size || undefined };
    }
    case DbType.Xml:
      return { decl: 'xml', type: TYPES.NVarChar, value: str(), omit };
    default:
      throw argumentOutOfRange(`The DbType ${Object.keys(DbType).find((k) => DbType[k] === dbType) ?? dbType} is invalid for this constructor.`);
  }
}

function ticksOf(tv) {
  if (tv.t === Tag.DateTime) return clockTicks(tv);
  if (tv.t === Tag.DateOnly) return BigInt(tv.v) * TICKS_PER_DAY;
  if (tv.t === Tag.DateTimeOffset) return BigInt(tv.v);
  return BigInt(tv.v);
}

function dateText(tv) {
  const t = ticksOf(tv);
  return formatTicks((t / TICKS_PER_DAY) * TICKS_PER_DAY, { digits: 0 }).slice(0, 10);
}

/** Parameter name as SqlClient sends it ('@' added when missing). */
function rpcName(name) {
  return name.startsWith('@') ? name.slice(1) : name;
}

// ------------------------------------------------------------------------------------------------ connection

export async function open(target, settings) {
  const c = new SqlServerConnection(target, settings);
  await c.connect();
  return c;
}

function parseBool(v) {
  return ['true', 'yes', '1', 'on'].includes(String(v).trim().toLowerCase());
}

class SqlServerConnection extends NoticeSink {
  constructor(target, settings) {
    super();
    this.provider = 'sqlserver';
    this.target = target;
    this.settings = settings;
    this.inTransaction = false;
    this.dialect = {
      quotePrefix: '[',
      quoteSuffix: ']',
      parameterMarker: '@',
      supportsNamedParameters: true,
      supportsSavepoints: true,
      canCreateBatch: true,
    };
    this.active = null;
    this.current = null; // the request whose messages are being collected
  }

  async connect() {
    const c = this.target.connection;
    const options = {
      port: c.port ?? 1433,
      database: c.database,
      instanceName: c.instanceName,
      encrypt: c.encrypt ?? true,
      trustServerCertificate: c.trustServerCertificate ?? false,
      appName: c.applicationName ?? 'Core Microsoft SqlClient Data Provider',
      connectTimeout: (this.settings.connectTimeout > 0 ? this.settings.connectTimeout : 15) * 1000,
      requestTimeout: 0,
      cancelTimeout: 5000,
      useUTC: true,
      rowCollectionOnRequestCompletion: false,
      rowCollectionOnDone: false,
      useColumnNames: false,
      // SqlClient's session settings (@@OPTIONS 5432, ARITHABORT OFF, TEXTSIZE -1)
      enableArithAbort: false,
      textsize: -1,
      datefirst: 7,
      dateFormat: 'mdy',
      language: 'us_english',
    };
    if (options.instanceName) delete options.port;
    for (const { key, value } of this.settings.options ?? []) {
      switch (key) {
        case 'Application Name':
          options.appName = value;
          break;
        case 'Workstation ID':
          options.workstationId = value;
          break;
        case 'Current Language':
          options.language = value;
          break;
        case 'Packet Size':
          options.packetSize = parseInt(value, 10);
          break;
        case 'Encrypt':
          options.encrypt = parseBool(value) || String(value).toLowerCase() === 'mandatory' || String(value).toLowerCase() === 'strict';
          break;
        case 'Trust Server Certificate':
          options.trustServerCertificate = parseBool(value);
          break;
        case 'Initial Catalog':
          options.database = value;
          break;
        case 'Application Intent':
          options.readOnlyIntent = String(value).toLowerCase() === 'readonly';
          break;
        default:
          break;
      }
    }
    const connection = new tedious.Connection({
      server: c.host ?? c.server,
      authentication: { type: 'default', options: { userName: this.settings.user ?? '', password: this.settings.password ?? '' } },
      options,
    });
    connection.config.options[DBPROXY] = true;
    this.tds = connection;
    const loginErrors = [];
    const onLoginError = (t) => loginErrors.push(t);
    connection.on('errorMessage', onLoginError);
    connection.on('error', () => {
      this.broken = true;
    });
    connection.on('end', () => {
      this.broken = true;
      this.active?.push({ type: 'fatal' });
    });
    connection.on('databaseChange', (db) => {
      this.database = db;
    });
    try {
      await new Promise((resolve, reject) => connection.connect((err) => (err ? reject(err) : resolve())));
    } catch (e) {
      connection.removeListener('errorMessage', onLoginError);
      try {
        connection.close();
      } catch {
        // ignore
      }
      if (loginErrors.length) throw sqlException(loginErrors.filter((t) => t.class > 10).length ? loginErrors.filter((t) => t.class > 10) : loginErrors);
      throw syntheticException('', [
        0, 20,
        'A network-related or instance-specific error occurred while establishing a connection to SQL Server. The server was not found or was not accessible. Verify that the instance name is correct and that SQL Server is configured to allow remote connections.',
      ]);
    }
    connection.removeListener('errorMessage', onLoginError);
    connection.on('errorMessage', (t) => this.current?.push({ type: 'error', token: t }));
    connection.on('infoMessage', (t) => {
      if (this.current) this.current.push({ type: 'info', token: t });
    });
    this.serverName = c.host ?? c.server;
    this.dataSource = `${c.host ?? c.server},${c.port ?? 1433}`;
    const rows = await this.simple("SELECT CAST(SERVERPROPERTY('ProductVersion') AS nvarchar(128)), DB_NAME(), @@SERVERNAME");
    const pv = String(rows[0][0].value ?? '').split('.');
    this.serverVersion = `${pv[0].padStart(2, '0')}.${(pv[1] ?? '0').padStart(2, '0')}.${(pv[2] ?? '0').padStart(4, '0')}`;
    this.database = rows[0][1].value;
    this.serverName = rows[0][2].value ?? this.serverName;
  }

  async close() {
    const tds = this.tds;
    this.tds = null;
    if (!tds) return;
    if (this.active) this.active.finished = true;
    try {
      tds.close();
    } catch {
      // ignore
    }
  }

  /** Runs a batch and returns its rows (tedious column objects); raises a SqlException for errors. */
  async simple(sql) {
    const reader = new TdsReader(this, { text: sql, parameters: [], timeout: 0, mode: ExecuteMode.Reader, behavior: 0, type: 1 });
    reader.start();
    const rows = [];
    try {
      while (await reader.nextResult()) {
        for (;;) {
          const ev = await reader.readEvent();
          if (!ev) break;
          rows.push(ev.raw);
        }
      }
    } finally {
      await reader.close(false);
    }
    return rows;
  }

  checkCommand(cmd, method) {
    if (this.broken || !this.tds) throw invalidOperation(`${method} requires an open and available Connection. The connection's current state is closed.`);
    if (this.active) throw invalidOperation('There is already an open DataReader associated with this Connection which must be closed first.');
    if (this.inTransaction && !cmd.inTransaction) {
      throw invalidOperation(`${method} requires the command to have a transaction when the connection assigned to the command is in a pending local transaction.  The Transaction property of the command has not been initialized.`);
    }
  }

  async execute(cmd) {
    const method = cmd.mode === ExecuteMode.NonQuery ? 'ExecuteNonQuery' : cmd.mode === ExecuteMode.Scalar ? 'ExecuteScalar' : 'ExecuteReader';
    this.checkCommand(cmd, method);
    const reader = new TdsReader(this, cmd);
    reader.prepare();
    this.active = reader;
    try {
      reader.start();
      await reader.nextResult();
    } catch (e) {
      await reader.close(false).catch(() => {});
      if (this.active === reader) this.active = null;
      if (this.current === reader) this.current = null;
      clearTimeout(reader.timer);
      throw e;
    }
    if (cmd.mode === ExecuteMode.Reader) return { reader };
    try {
      if (cmd.mode === ExecuteMode.Scalar) {
        const row = reader.fields.length ? await reader.read() : null;
        await reader.close(false);
        return { scalar: row ? row[0] : undefined };
      }
      await reader.close(true);
      return { recordsAffected: reader.recordsAffected };
    } finally {
      if (this.active === reader) this.active = null;
    }
  }

  /** Runs a transaction-manager request (begin/commit/rollback/save) and raises its errors. */
  tm(fn) {
    if (this.active) throw invalidOperation('There is already an open DataReader associated with this Connection which must be closed first.');
    const sink = { push: (ev) => sink.events.push(ev), events: [] };
    this.current = sink;
    return new Promise((resolve, reject) => {
      fn((err) => {
        this.current = null;
        const errors = sink.events.filter((e) => e.type === 'error').map((e) => e.token);
        const infos = sink.events.filter((e) => e.type === 'info').map((e) => e.token);
        if (errors.length) reject(sqlException(errors, infos));
        else {
          for (const t of infos) this.addNotice(msgInfo(t));
          if (err) reject(syntheticException(this.serverName, [0, 16, err.message]));
          else resolve();
        }
      });
    });
  }

  async begin(level) {
    if (this.inTransaction) throw invalidOperation('SqlConnection does not support parallel transactions.');
    const map = {
      [IsolationLevel.Unspecified]: [ISOLATION_LEVEL.NO_CHANGE, IsolationLevel.ReadCommitted],
      [IsolationLevel.ReadUncommitted]: [ISOLATION_LEVEL.READ_UNCOMMITTED, level],
      [IsolationLevel.ReadCommitted]: [ISOLATION_LEVEL.READ_COMMITTED, level],
      [IsolationLevel.RepeatableRead]: [ISOLATION_LEVEL.REPEATABLE_READ, level],
      [IsolationLevel.Serializable]: [ISOLATION_LEVEL.SERIALIZABLE, level],
      [IsolationLevel.Snapshot]: [ISOLATION_LEVEL.SNAPSHOT, level],
    };
    if (!(level in map)) {
      throw argumentOutOfRange(`The IsolationLevel enumeration value, ${level}, is not supported by the .Net Framework SqlClient Data Provider.`);
    }
    const [tdsLevel, reported] = map[level];
    await this.tm((cb) => this.tds.beginTransaction(cb, '', tdsLevel));
    this.inTransaction = true;
    return { isolationLevel: reported, supportsSavepoints: false };
  }

  async commit() {
    try {
      await this.tm((cb) => this.tds.commitTransaction(cb));
    } finally {
      this.inTransaction = false;
    }
  }

  async rollback() {
    try {
      await this.tm((cb) => this.tds.rollbackTransaction(cb));
    } finally {
      this.inTransaction = false;
    }
  }

  async rollbackTo(name) {
    await this.tm((cb) => this.tds.rollbackTransaction(cb, name));
  }

  async save(name) {
    await this.tm((cb) => this.tds.saveTransaction(cb, name));
  }

  async release() {
    // SqlTransaction does not override DbTransaction.Release, which does nothing.
  }

  async changeDatabase(name) {
    if (this.active) throw invalidOperation('There is already an open DataReader associated with this Connection which must be closed first.');
    await this.simple(`use [${name.replaceAll(']', ']]')}]`);
  }

  async getSchema(collection, restrictions) {
    if (this.active) throw invalidOperation('There is already an open DataReader associated with this Connection which must be closed first.');
    return sqlServerGetSchema(this, collection, restrictions);
  }

  /** Cancel() and cancellation tokens both send an attention; SqlClient reports the same SqlException. */
  cancel() {
    const r = this.active;
    if (!r || r.finished || r.ended) return;
    r.cancelled = true;
    try {
      this.tds.cancel();
    } catch {
      // nothing to cancel
    }
  }
}

// ------------------------------------------------------------------------------------------------ reader

class TdsReader {
  constructor(conn, cmd) {
    this.conn = conn;
    this.cmd = cmd;
    this.queue = [];
    this.waiter = null;
    this.fields = [];
    this.hasRows = false;
    this.recordsAffected = -1;
    this.finished = false; // all events consumed
    this.ended = false; // request completed
    this.resultDone = true;
    this.peeked = null;
    this.messages = [];
    this.returnValues = [];
    this.singleRow = (cmd.behavior & CommandBehavior.SingleRow) !== 0;
    this.rowsRead = 0;
  }

  prepare() {
    const cmd = this.cmd;
    this.params = cmd.parameters.map((p) => {
      if (p.direction === Direction.ReturnValue) return null;
      return sqlParameter(p);
    });
    if (cmd.mode === ExecuteMode.Reader) {
      // SqlClient clears output parameters when the reader starts; final values come with the end of the results
      for (const p of cmd.parameters) if (p.direction !== Direction.Input) p.outValue = undefined;
    }
  }

  push(ev) {
    if (this.waiter) {
      const w = this.waiter;
      this.waiter = null;
      w(ev);
      return;
    }
    this.queue.push(ev);
    if (this.queue.length > HIGH_WATER && this.request && !this.paused && !this.ended) {
      this.paused = true;
      this.request.pause();
    }
  }

  next() {
    if (this.queue.length) {
      const ev = this.queue.shift();
      if (this.paused && this.queue.length < HIGH_WATER / 4) {
        this.paused = false;
        this.request.resume();
      }
      return ev;
    }
    if (this.paused) {
      this.paused = false;
      this.request.resume();
    }
    return new Promise((resolve) => {
      this.waiter = resolve;
    });
  }

  start() {
    const cmd = this.cmd;
    let text = cmd.text;
    if (cmd.behavior & CommandBehavior.SchemaOnly) text = `SET FMTONLY ON;${text};SET FMTONLY OFF;`;
    if (cmd.behavior & CommandBehavior.KeyInfo) text = `SET NO_BROWSETABLE ON;${text};SET NO_BROWSETABLE OFF;`;
    const request = new tedious.Request(cmd.type === 4 ? cmd.text : text, (err) => {
      this.ended = true;
      this.push({ type: 'end', err });
    });
    this.request = request;
    const safe = (fn) => (...args) => {
      try {
        fn(...args);
      } catch (e) {
        this.push({ type: 'fatal', error: e });
      }
    };
    request.on('columnMetadata', safe((columns) => this.push({ type: 'meta', columns })));
    request.on('row', safe((columns) => this.push({ type: 'row', columns })));
    request.on('dbproxyDone', safe((kind, token, returnStatus) => this.push({ type: 'done', kind, token, returnStatus })));
    request.on('returnValue', safe((name, value, metadata) => this.push({ type: 'retval', name, value, metadata })));
    request.on('colInfo', safe((columns) => this.push({ type: 'colinfo', columns })));
    request.on('tabName', safe((names) => this.push({ type: 'tabname', names })));
    this.conn.current = this;
    const tds = this.conn.tds;
    if (cmd.timeout > 0) {
      this.timer = setTimeout(() => {
        if (this.ended) return;
        this.timedOut = true;
        try {
          tds.cancel();
        } catch {
          // ignore
        }
      }, cmd.timeout * 1000);
      this.timer.unref?.();
    }
    const parameters = cmd.parameters;
    if (cmd.type === 4) {
      // stored procedure: RPC by name; ReturnValue parameters are not sent
      parameters.forEach((p, i) => {
        const s = this.params[i];
        if (!s || s.omit) return;
        const opts = { length: s.length, precision: s.precision, scale: s.scale };
        if (p.direction === Direction.Output || p.direction === Direction.InputOutput) request.addOutputParameter(rpcName(p.name), s.type, s.value, opts);
        else request.addParameter(rpcName(p.name), s.type, s.value, opts);
      });
      tds.callProcedure(request);
      this.sent = true;
      return;
    }
    if (parameters.length === 0) {
      tds.execSqlBatch(request);
      this.sent = true;
      return;
    }
    // sp_executesql with SqlClient's declaration list
    const decl = [];
    const rpc = [
      tds.resolveRequestParameter({ type: TYPES.NVarChar, name: 'statement', value: text, output: false }),
      null,
    ];
    parameters.forEach((p, i) => {
      const s = this.params[i];
      if (!s) return;
      const output = p.direction === Direction.Output || p.direction === Direction.InputOutput;
      const name = p.name.startsWith('@') ? p.name : '@' + p.name;
      decl.push(`${name} ${s.decl}${output ? ' output' : ''}`);
      if (s.omit) return;
      rpc.push(tds.resolveRequestParameter({
        type: s.type, name: rpcName(p.name), value: s.value, output, length: s.length, precision: s.precision, scale: s.scale,
      }));
    });
    rpc[1] = tds.resolveRequestParameter({ type: TYPES.NVarChar, name: 'params', value: decl.join(','), output: false });
    tds.makeRequest(request, PACKET_TYPE.RPC_REQUEST, new RpcRequestPayload(SpecialStoredProcedure.Sp_ExecuteSql, rpc, tds.currentTransactionDescriptor(), tds.config.options));
    this.sent = true;
  }

  /** Processes the end of a statement: records affected; its messages become an exception or notices. */
  onDone(ev) {
    const t = ev.token;
    if (ev.kind !== 'onDoneProc' && t.rowCount !== undefined && t.curCmd !== DONE_SELECT) {
      this.recordsAffected = this.recordsAffected === -1 ? t.rowCount : this.recordsAffected + t.rowCount;
    }
    if (ev.kind === 'onDoneProc' && ev.returnStatus !== undefined) this.returnStatus = ev.returnStatus;
    this.flushMessages();
  }

  flushMessages() {
    const msgs = this.messages;
    this.messages = [];
    const errors = msgs.filter((m) => m.type === 'error').map((m) => m.token);
    const infos = msgs.filter((m) => m.type === 'info').map((m) => m.token);
    if (errors.length) throw sqlException(errors, infos);
    for (const t of infos) this.conn.addNotice(msgInfo(t));
  }

  /** Request completion: cancellation and timeouts become SqlClient's exceptions. */
  onEnd(ev) {
    this.finished = true;
    this.resultDone = true;
    clearTimeout(this.timer);
    if (this.conn.current === this) this.conn.current = null;
    if (this.conn.active === this) this.conn.active = null;
    this.applyOutputs();
    if (this.timedOut) throw syntheticException(this.conn.serverName, TIMEOUT_MESSAGE);
    if (this.cancelled || (ev.err && ev.err.code === 'ECANCEL')) throw syntheticException(this.conn.serverName, ...CANCEL_MESSAGES);
    this.flushMessages();
    if (ev.err && !(ev.err.code === 'EREQUEST' || ev.err instanceof AggregateError)) {
      this.conn.broken = ev.err.code === 'ESOCKET' || ev.err.code === 'ECLOSE' || this.conn.broken;
      throw syntheticException(this.conn.serverName, [0, 20, 'A transport-level error has occurred when receiving results from the server.']);
    }
  }

  applyOutputs() {
    const params = this.cmd.parameters;
    for (const rv of this.returnValues) {
      const name = String(rv.name).replace(/^@/, '').toLowerCase();
      const p = params.find((x) => x.direction !== Direction.Input && x.direction !== Direction.ReturnValue && rpcName(x.name).toLowerCase() === name);
      if (p) p.outValue = rv.value === null || rv.value === undefined ? NULL : cellOf(describeColumn(rv.metadata), rv.value);
    }
    const ret = params.find((p) => p.direction === Direction.ReturnValue);
    if (ret && this.returnStatus !== undefined) ret.outValue = V.int32(this.returnStatus);
    else if (ret && this.cmd.mode !== ExecuteMode.Reader) ret.outValue = ret.value;
  }

  async event() {
    let ev = this.next();
    if (ev instanceof Promise) ev = await ev;
    return ev;
  }

  /** Moves to the next result set (statements without one are skipped, as SqlClient does). */
  async nextResult() {
    while (!this.resultDone) await this.readEvent();
    this.peeked = null;
    this.fields = [];
    this.hasRows = false;
    this.rowsRead = 0;
    while (!this.finished) {
      const ev = await this.event();
      switch (ev.type) {
        case 'meta': {
          this.columns = ev.columns;
          this.fields = ev.columns.map(describeColumn);
          this.colInfo = null;
          this.tabNames = null;
          this.resultDone = false;
          // HasRows peeks at the next token
          for (;;) {
            const nx = await this.event();
            if (nx.type === 'tabname') {
              this.tabNames = nx.names;
              continue;
            }
            if (nx.type === 'colinfo') {
              this.colInfo = nx.columns;
              continue;
            }
            this.hasRows = nx.type === 'row';
            this.queue.unshift(nx);
            break;
          }
          if (this.colInfo) {
            const hidden = this.colInfo.filter((c) => c.hidden).length;
            this.visibleFieldCount = this.fields.length - hidden;
          }
          return true;
        }
        case 'done':
          this.onDone(ev);
          break;
        case 'error':
        case 'info':
          this.messages.push(ev);
          break;
        case 'retval':
          this.returnValues.push(ev);
          break;
        case 'end':
          this.onEnd(ev);
          break;
        case 'fatal':
          this.finished = true;
          this.conn.broken = true;
          throw syntheticException(this.conn.serverName, [0, 20, 'A transport-level error has occurred when receiving results from the server.']);
        default:
          break;
      }
    }
    this.fields = [];
    return false;
  }

  /** Next row of the current result ({ raw, values }) or null at its end. */
  async readEvent() {
    if (this.resultDone) return null;
    for (;;) {
      const ev = await this.event();
      switch (ev.type) {
        case 'row':
          return { raw: ev.columns };
        case 'done':
          this.resultDone = true;
          this.onDone(ev);
          return null;
        case 'error':
        case 'info':
          this.messages.push(ev);
          break;
        case 'retval':
          this.returnValues.push(ev);
          break;
        case 'end':
          this.resultDone = true;
          this.onEnd(ev);
          return null;
        case 'meta':
          // a new result set without DONE in between (should not happen): keep it for nextResult
          this.queue.unshift(ev);
          this.resultDone = true;
          return null;
        case 'fatal':
          this.resultDone = true;
          this.finished = true;
          throw syntheticException(this.conn.serverName, [0, 20, 'A transport-level error has occurred when receiving results from the server.']);
        default:
          break;
      }
    }
  }

  async read() {
    if (this.singleRow && this.rowsRead >= 1) return null;
    const ev = await this.readEvent();
    if (!ev) return null;
    this.rowsRead++;
    const f = this.fields;
    const out = new Array(f.length);
    for (let i = 0; i < f.length; i++) out[i] = cellOf(f[i], ev.raw[i].value);
    return out;
  }

  /** Consumes the rest of the results. raise: report errors (ExecuteNonQuery) or drop them (reader Close). */
  async close(raise = false) {
    let error = null;
    if (!this.sent) this.finished = true;
    while (!this.finished) {
      try {
        await this.nextResult();
      } catch (e) {
        if (!(e instanceof ClientError)) throw e;
        error ??= e;
      }
    }
    if (this.conn.active === this) this.conn.active = null;
    if (error && raise) throw error;
  }

  schemaTable() {
    return sqlServerSchemaTable(this.conn, this);
  }

  columnSchema() {
    return sqlServerColumnSchema(this.conn, this);
  }
}

export { SqlServerConnection, TdsReader, E_FAIL, SqlBatchPayload };
