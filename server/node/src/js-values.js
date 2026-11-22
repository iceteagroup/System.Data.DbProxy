// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Conversions between wire values ({ t, v, ... }, see protocol/values.js) and plain JavaScript values, for hooks.
//
// Hooks see JavaScript values (numbers, bigints, strings, Buffers, Dates) and may answer with them; a value that is
// already a wire value (made with the exported `values` helpers) is passed through unchanged, which is how a hook
// chooses an exact .NET type (for example values.decimal('1.50') or values.int64(7n)).

import {
  V, NULL, Tag, UNIX_EPOCH_TICKS, TICKS_PER_MS, TICKS_PER_DAY, parseDecimal, formatDecimal, guidFromString,
  guidToString, formatTimeSpan, formatDate, formatTimeOfDay,
} from './protocol/values.js';

const INT32_MIN = -2147483648;
const INT32_MAX = 2147483647;
const INT64_MAX = (1n << 63n) - 1n;

/** True for a wire value object ({ t: <tag>, ... }). */
export function isWireValue(x) {
  return x !== null && typeof x === 'object' && typeof x.t === 'number' && !Buffer.isBuffer(x) && !(x instanceof Date) && !Array.isArray(x);
}

const ticksOfDate = (d) => BigInt(d.getTime()) * TICKS_PER_MS + UNIX_EPOCH_TICKS;
const dateOfTicks = (ticks) => new Date(Number((BigInt(ticks) - UNIX_EPOCH_TICKS) / TICKS_PER_MS));

/**
 * The JavaScript form of a wire value: null for DBNull, boolean, number (8- to 32-bit integers, floating point),
 * bigint (64-bit integers), string (strings, chars, decimals — exact text —, GUIDs, TimeSpan/DateOnly/TimeOnly in
 * their invariant text form), Buffer (binary), Date (DateTime, DateTimeOffset; millisecond precision), Array.
 * Value errors (a cell the driver could not convert) are returned as an Error object.
 */
export function toJs(tv) {
  if (tv === undefined) return undefined;
  if (!isWireValue(tv)) return tv;
  switch (tv.t) {
    case Tag.Null:
      return null;
    case Tag.True:
      return true;
    case Tag.False:
      return false;
    case Tag.Byte:
    case Tag.SByte:
    case Tag.Int16:
    case Tag.UInt16:
    case Tag.Int32:
    case Tag.UInt32:
    case Tag.Single:
    case Tag.Double:
      return tv.v;
    case Tag.Int64:
    case Tag.UInt64:
      return BigInt(tv.v);
    case Tag.Decimal:
      return formatDecimal(tv.v, tv.scale);
    case Tag.DecimalSpecial:
      return String(tv.v);
    case Tag.String:
      return tv.v;
    case Tag.Char:
      return String.fromCharCode(tv.v);
    case Tag.Guid:
      return guidToString(tv.v);
    case Tag.Binary:
      return tv.v;
    case Tag.DateTime:
      return dateOfTicks(tv.v);
    case Tag.DateTimeOffset:
      return dateOfTicks(BigInt(tv.v) - BigInt(tv.offset) * 600000000n);
    case Tag.TimeSpan:
      return formatTimeSpan(tv.v);
    case Tag.DateOnly:
      return formatDate(tv.v);
    case Tag.TimeOnly:
      return formatTimeOfDay(tv.v);
    case Tag.Array:
      return tv.v.map(toJs);
    case Tag.ValueError:
      return Object.assign(new Error(tv.v), { valueErrorKind: tv.kind });
    case Tag.TypeRef:
      return tv.v;
    default:
      return tv.v;
  }
}

/**
 * The wire value of a JavaScript value, by its JavaScript type: null/undefined → DBNull, boolean → Boolean,
 * integer number → Int32 (Int64 beyond 32 bits), other number → Double, bigint → Int64 (UInt64 above Int64.MaxValue),
 * string → String, Buffer/Uint8Array → Byte[], Date → DateTime (UTC). Wire values pass through.
 */
export function fromJs(value) {
  if (value === undefined || value === null) return NULL;
  if (isWireValue(value)) return value;
  switch (typeof value) {
    case 'boolean':
      return V.bool(value);
    case 'number':
      if (Number.isInteger(value)) {
        if (value >= INT32_MIN && value <= INT32_MAX) return V.int32(value);
        if (Number.isSafeInteger(value)) return V.int64(BigInt(value));
      }
      return V.double(value);
    case 'bigint':
      return value > INT64_MAX ? V.uint64(value) : V.int64(value);
    case 'string':
      return V.string(value);
    default:
      break;
  }
  if (Buffer.isBuffer(value)) return V.binary(value);
  if (value instanceof Uint8Array) return V.binary(Buffer.from(value));
  if (value instanceof Date) return V.dateTime(ticksOfDate(value), 1);
  throw new TypeError(`A value of type ${value?.constructor?.name ?? typeof value} cannot be sent to a DbProxy client.`);
}

/** The .NET type name a JavaScript value maps to (fromJs). */
export function typeOfJs(value) {
  if (value === null || value === undefined) return null;
  if (isWireValue(value)) return WIRE_TYPE_NAMES[value.t] ?? null;
  switch (typeof value) {
    case 'boolean':
      return 'System.Boolean';
    case 'number':
      if (Number.isInteger(value)) return value >= INT32_MIN && value <= INT32_MAX ? 'System.Int32' : 'System.Int64';
      return 'System.Double';
    case 'bigint':
      return 'System.Int64';
    case 'string':
      return 'System.String';
    default:
      break;
  }
  if (value instanceof Uint8Array) return 'System.Byte[]';
  if (value instanceof Date) return 'System.DateTime';
  return 'System.String';
}

const WIRE_TYPE_NAMES = {
  [Tag.True]: 'System.Boolean', [Tag.False]: 'System.Boolean', [Tag.Byte]: 'System.Byte', [Tag.SByte]: 'System.SByte',
  [Tag.Int16]: 'System.Int16', [Tag.UInt16]: 'System.UInt16', [Tag.Int32]: 'System.Int32', [Tag.UInt32]: 'System.UInt32',
  [Tag.Int64]: 'System.Int64', [Tag.UInt64]: 'System.UInt64', [Tag.Single]: 'System.Single', [Tag.Double]: 'System.Double',
  [Tag.Decimal]: 'System.Decimal', [Tag.String]: 'System.String', [Tag.Char]: 'System.Char', [Tag.Guid]: 'System.Guid',
  [Tag.Binary]: 'System.Byte[]', [Tag.DateTime]: 'System.DateTime', [Tag.DateTimeOffset]: 'System.DateTimeOffset',
  [Tag.TimeSpan]: 'System.TimeSpan', [Tag.DateOnly]: 'System.DateOnly', [Tag.TimeOnly]: 'System.TimeOnly',
};

function asDate(value) {
  if (value instanceof Date) return value;
  const d = new Date(typeof value === 'number' ? value : String(value));
  if (Number.isNaN(d.getTime())) throw new TypeError(`'${value}' is not a valid date.`);
  return d;
}

function asTicks(value) {
  if (typeof value === 'bigint') return value;
  if (typeof value === 'number') return BigInt(Math.round(value * 10000)); // milliseconds
  throw new TypeError(`'${value}' is not a valid duration (milliseconds or bigint ticks).`);
}

/**
 * The wire value of a JavaScript value for a column or parameter of the given .NET type (for example
 * 'System.Int32', 'System.Decimal', 'System.Guid'). Wire values pass through; unknown types use fromJs.
 */
export function toWire(value, type) {
  if (value === undefined || value === null) return NULL;
  if (isWireValue(value)) return value;
  switch (type) {
    case 'System.Boolean':
      return V.bool(!!value);
    case 'System.Byte':
      return V.byte(Number(value));
    case 'System.SByte':
      return V.sbyte(Number(value));
    case 'System.Int16':
      return V.int16(Number(value));
    case 'System.UInt16':
      return V.uint16(Number(value));
    case 'System.Int32':
      return V.int32(Number(value));
    case 'System.UInt32':
      return V.uint32(Number(value));
    case 'System.Int64':
      return V.int64(BigInt(value));
    case 'System.UInt64':
      return V.uint64(BigInt(value));
    case 'System.Single':
      return V.single(Math.fround(Number(value)));
    case 'System.Double':
      return V.double(Number(value));
    case 'System.Decimal': {
      const d = parseDecimal(String(value));
      if (!d) throw new TypeError(`'${value}' is not a valid decimal.`);
      return V.decimal(d.unscaled, d.scale);
    }
    case 'System.String':
      return V.string(String(value));
    case 'System.Char':
      return V.char(String(value).charCodeAt(0));
    case 'System.Guid': {
      const g = guidFromString(String(value));
      if (!g) throw new TypeError(`'${value}' is not a valid GUID.`);
      return V.guid(g);
    }
    case 'System.Byte[]':
      return V.binary(Buffer.isBuffer(value) ? value : Buffer.from(value));
    case 'System.DateTime':
      return V.dateTime(ticksOfDate(asDate(value)), 1);
    case 'System.DateTimeOffset':
      return V.dateTimeOffset(ticksOfDate(asDate(value)), 0);
    case 'System.TimeSpan':
      return V.timeSpan(asTicks(value));
    case 'System.DateOnly':
      return V.dateOnly(Number(ticksOfDate(asDate(value)) / TICKS_PER_DAY));
    case 'System.TimeOnly':
      return V.timeOnly(asTicks(value));
    default:
      return fromJs(value);
  }
}
