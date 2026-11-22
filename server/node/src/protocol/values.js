// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Typed data values as they travel on the wire, plus .NET date/time and decimal arithmetic.
//
// A data value is a plain object { t: <tag>, v: <payload> } (array values carry more fields). The tag decides the
// .NET type the client surfaces (PROTOCOL.md 4.2), so providers build these values explicitly from what the
// reference .NET driver would return.

import { Tag, ValueErrorKind, DecimalSpecial } from './constants.js';

export const TICKS_PER_MS = 10000n;
export const TICKS_PER_SECOND = 10000000n;
export const TICKS_PER_DAY = 864000000000n;
/** Ticks of 1970-01-01T00:00:00 (Unix epoch) counted from 0001-01-01. */
export const UNIX_EPOCH_TICKS = 621355968000000000n;
/** DateTime.MaxValue.Ticks */
export const MAX_DATETIME_TICKS = 3155378975999999999n;
/** Day number of 9999-12-31. */
export const MAX_DAY_NUMBER = 3652058;

export const NULL = Object.freeze({ t: Tag.Null });
export const TRUE = Object.freeze({ t: Tag.True });
export const FALSE = Object.freeze({ t: Tag.False });

export const V = {
  null: () => NULL,
  bool: (b) => (b ? TRUE : FALSE),
  byte: (n) => ({ t: Tag.Byte, v: n }),
  sbyte: (n) => ({ t: Tag.SByte, v: n }),
  int16: (n) => ({ t: Tag.Int16, v: n }),
  uint16: (n) => ({ t: Tag.UInt16, v: n }),
  int32: (n) => ({ t: Tag.Int32, v: n }),
  uint32: (n) => ({ t: Tag.UInt32, v: n }),
  /** @param {bigint} n */
  int64: (n) => ({ t: Tag.Int64, v: BigInt(n) }),
  /** @param {bigint} n */
  uint64: (n) => ({ t: Tag.UInt64, v: BigInt(n) }),
  single: (n) => ({ t: Tag.Single, v: n }),
  double: (n) => ({ t: Tag.Double, v: n }),
  /** @param {bigint} unscaled @param {number} scale */
  decimal: (unscaled, scale) => ({ t: Tag.Decimal, v: BigInt(unscaled), scale }),
  decimalSpecial: (kind) => ({ t: Tag.DecimalSpecial, v: kind }),
  string: (s) => ({ t: Tag.String, v: s }),
  /** @param {number} code UTF-16 code unit */
  char: (code) => ({ t: Tag.Char, v: code }),
  /** @param {Buffer} bytes 16 bytes in RFC 4122 (text) order */
  guid: (bytes) => ({ t: Tag.Guid, v: bytes }),
  binary: (buf) => ({ t: Tag.Binary, v: buf }),
  /** @param {bigint} ticks @param {number} kind 0 Unspecified, 1 Utc, 2 Local (ticks are UTC) */
  dateTime: (ticks, kind = 0) => ({ t: Tag.DateTime, v: BigInt(ticks), kind }),
  /** @param {bigint} ticks clock ticks @param {number} offsetMinutes */
  dateTimeOffset: (ticks, offsetMinutes) => ({ t: Tag.DateTimeOffset, v: BigInt(ticks), offset: offsetMinutes }),
  timeSpan: (ticks) => ({ t: Tag.TimeSpan, v: BigInt(ticks) }),
  dateOnly: (dayNumber) => ({ t: Tag.DateOnly, v: dayNumber }),
  timeOnly: (ticks) => ({ t: Tag.TimeOnly, v: BigInt(ticks) }),
  /**
   * @param {number} elementTag tag naming the .NET element type (Tag.True for bool, Tag.Null for object[])
   * @param {number[]} lengths one length per dimension (rank 1..3)
   * @param {Array<object>} elements row-major tagged values
   * @param {boolean} nullable element type is Nullable<T>
   */
  array: (elementTag, lengths, elements, nullable = false) => ({ t: Tag.Array, v: elements, elementTag, lengths, nullable }),
  valueError: (kind, message) => ({ t: Tag.ValueError, v: message, kind }),
  typeRef: (name) => ({ t: Tag.TypeRef, v: name }),
};

export const ValueErrors = {
  invalidCast: (m) => V.valueError(ValueErrorKind.InvalidCast, m),
  overflow: (m) => V.valueError(ValueErrorKind.Overflow, m),
  notSupported: (m) => V.valueError(ValueErrorKind.NotSupported, m),
  format: (m) => V.valueError(ValueErrorKind.Format, m),
};

export function isNullValue(tv) {
  return tv == null || tv.t === Tag.Null;
}

// ---------------------------------------------------------------- calendar

/** Day number (0 = 0001-01-01) of a proleptic Gregorian date. Month is 1-12. Works for years 1..9999 (and beyond). */
export function dayNumber(year, month, day) {
  // Same algorithm as DateTime.DateToTicks.
  const leap = isLeapYear(year);
  const cum = leap ? CUM_DAYS_LEAP : CUM_DAYS;
  const y = year - 1;
  return y * 365 + Math.floor(y / 4) - Math.floor(y / 100) + Math.floor(y / 400) + cum[month - 1] + day - 1;
}

export function isLeapYear(year) {
  return (year % 4 === 0 && year % 100 !== 0) || year % 400 === 0;
}

const CUM_DAYS = [0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334, 365];
const CUM_DAYS_LEAP = [0, 31, 60, 91, 121, 152, 182, 213, 244, 274, 305, 335, 366];

export function daysInMonth(year, month) {
  const cum = isLeapYear(year) ? CUM_DAYS_LEAP : CUM_DAYS;
  return cum[month] - cum[month - 1];
}

/** Inverse of dayNumber: { year, month, day } for a day number >= 0. */
export function fromDayNumber(n) {
  // DateTime.GetDatePart algorithm.
  let n400 = Math.floor(n / 146097);
  n -= n400 * 146097;
  let n100 = Math.floor(n / 36524);
  if (n100 === 4) n100 = 3;
  n -= n100 * 36524;
  const n4 = Math.floor(n / 1461);
  n -= n4 * 1461;
  let n1 = Math.floor(n / 365);
  if (n1 === 4) n1 = 3;
  const year = n400 * 400 + n100 * 100 + n4 * 4 + n1 + 1;
  n -= n1 * 365;
  const cum = n1 === 3 && (n4 !== 24 || n100 === 3) ? CUM_DAYS_LEAP : CUM_DAYS;
  let month = 1;
  while (n >= cum[month]) month++;
  return { year, month, day: n - cum[month - 1] + 1 };
}

/** Ticks of a date at midnight. */
export function dateTicks(year, month, day) {
  return BigInt(dayNumber(year, month, day)) * TICKS_PER_DAY;
}

/** Ticks of a time of day. fraction is in ticks (100 ns units). */
export function timeTicks(hour, minute, second, fractionTicks = 0n) {
  return BigInt(hour * 3600 + minute * 60 + second) * TICKS_PER_SECOND + BigInt(fractionTicks);
}

/** Splits ticks into date and time parts. */
export function splitTicks(ticks) {
  ticks = BigInt(ticks);
  let days = ticks / TICKS_PER_DAY;
  let rem = ticks % TICKS_PER_DAY;
  if (rem < 0n) {
    rem += TICKS_PER_DAY;
    days -= 1n;
  }
  const date = fromDayNumber(Number(days));
  const totalSeconds = Number(rem / TICKS_PER_SECOND);
  const fraction = rem % TICKS_PER_SECOND;
  return {
    ...date,
    hour: Math.floor(totalSeconds / 3600),
    minute: Math.floor(totalSeconds / 60) % 60,
    second: totalSeconds % 60,
    fraction, // ticks within the second (0..9999999)
    dayNumber: Number(days),
    timeTicks: rem,
  };
}

const pad = (n, w = 2) => String(n).padStart(w, '0');

/** "yyyy-MM-dd HH:mm:ss" plus a fraction of `digits` digits (trailing zeros kept) for ticks. */
export function formatTicks(ticks, { digits = 7, trimFraction = false, separator = ' ' } = {}) {
  const p = splitTicks(ticks);
  let s = `${pad(p.year, 4)}-${pad(p.month)}-${pad(p.day)}${separator}${pad(p.hour)}:${pad(p.minute)}:${pad(p.second)}`;
  if (digits > 0) {
    let f = pad(Number(p.fraction), 7).slice(0, digits);
    if (trimFraction) f = f.replace(/0+$/, '');
    if (f.length) s += '.' + f;
  }
  return s;
}

export function formatDate(dayNum) {
  const d = fromDayNumber(dayNum);
  return `${pad(d.year, 4)}-${pad(d.month)}-${pad(d.day)}`;
}

/** Time of day "HH:mm:ss[.fffffff]" from ticks since midnight. */
export function formatTimeOfDay(ticks, { digits = 7, trimFraction = false } = {}) {
  ticks = BigInt(ticks);
  const totalSeconds = Number(ticks / TICKS_PER_SECOND);
  const fraction = ticks % TICKS_PER_SECOND;
  let s = `${pad(Math.floor(totalSeconds / 3600))}:${pad(Math.floor(totalSeconds / 60) % 60)}:${pad(totalSeconds % 60)}`;
  if (digits > 0) {
    let f = pad(Number(fraction), 7).slice(0, digits);
    if (trimFraction) f = f.replace(/0+$/, '');
    if (f.length) s += '.' + f;
  }
  return s;
}

/** TimeSpan.ToString() ("c" format): [-][d.]hh:mm:ss[.fffffff] */
export function formatTimeSpan(ticks) {
  ticks = BigInt(ticks);
  const neg = ticks < 0n;
  if (neg) ticks = -ticks;
  const days = ticks / TICKS_PER_DAY;
  const rem = ticks % TICKS_PER_DAY;
  const totalSeconds = Number(rem / TICKS_PER_SECOND);
  const fraction = rem % TICKS_PER_SECOND;
  let s = (neg ? '-' : '') + (days > 0n ? `${days}.` : '');
  s += `${pad(Math.floor(totalSeconds / 3600))}:${pad(Math.floor(totalSeconds / 60) % 60)}:${pad(totalSeconds % 60)}`;
  if (fraction > 0n) s += '.' + pad(Number(fraction), 7);
  return s;
}

/** Offset "+hh:mm" from minutes. */
export function formatOffset(minutes) {
  const sign = minutes < 0 ? '-' : '+';
  const m = Math.abs(minutes);
  return `${sign}${pad(Math.floor(m / 60))}:${pad(m % 60)}`;
}

/**
 * Clock ticks of a DateTime parameter. Kind Local travels as the UTC instant (PROTOCOL.md 4.2); drivers that use
 * the clock value of a Local DateTime see the server's local clock (documented deviation).
 */
export function clockTicks(tv) {
  if (tv.kind !== 2) return BigInt(tv.v);
  const ms = Number((BigInt(tv.v) - UNIX_EPOCH_TICKS) / TICKS_PER_MS);
  const offsetMin = -new Date(ms).getTimezoneOffset();
  return BigInt(tv.v) + BigInt(offsetMin) * 600000000n;
}

// ---------------------------------------------------------------- decimals

/** Parses a decimal literal ("-12.340", "1e5", "1.5E-3") into { unscaled, scale } keeping trailing zeros. */
export function parseDecimal(text) {
  const m = /^\s*([+-]?)(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d+))?\s*$/.exec(text);
  if (!m || (m[2] === '' && (m[3] === undefined || m[3] === ''))) return null;
  const sign = m[1] === '-' ? -1n : 1n;
  const intPart = m[2] || '';
  const frac = m[3] || '';
  let scale = frac.length;
  if (m[4]) scale -= parseInt(m[4], 10);
  const digits = (intPart + frac).replace(/^0+(?=\d)/, '') || '0';
  return { unscaled: sign * BigInt(digits), scale };
}

/** Decimal text of unscaled × 10^-scale (invariant, no exponent). */
export function formatDecimal(unscaled, scale) {
  unscaled = BigInt(unscaled);
  const neg = unscaled < 0n;
  let digits = (neg ? -unscaled : unscaled).toString();
  let s;
  if (scale <= 0) {
    s = digits + (unscaled === 0n ? '' : '0'.repeat(-scale));
  } else if (digits.length > scale) {
    s = digits.slice(0, digits.length - scale) + '.' + digits.slice(digits.length - scale);
  } else {
    s = '0.' + '0'.repeat(scale - digits.length) + digits;
  }
  return (neg ? '-' : '') + s;
}

/** Maximum magnitude of a System.Decimal unscaled value (2^96 - 1). */
export const DECIMAL_MAX_UNSCALED = (1n << 96n) - 1n;

/**
 * Normalises a decimal to what System.Decimal can hold, as decimal.Parse would (round half away from zero to
 * at most 28 fractional digits). Returns null when it does not fit.
 */
export function toSystemDecimal(unscaled, scale) {
  unscaled = BigInt(unscaled);
  const neg = unscaled < 0n;
  let mag = neg ? -unscaled : unscaled;
  while (scale < 0) {
    mag *= 10n;
    scale++;
  }
  // strip trailing zeros beyond 28 (exact)
  while (scale > 28 && mag % 10n === 0n && mag !== 0n) {
    mag /= 10n;
    scale--;
  }
  if (scale > 28) {
    const drop = BigInt(scale - 28);
    const div = 10n ** drop;
    const q = mag / div;
    const r = mag % div;
    mag = r * 2n >= div ? q + 1n : q;
    scale = 28;
  }
  // decimal can hold 29 significant digits only when < 2^96; reduce scale while too large
  while (mag > DECIMAL_MAX_UNSCALED && scale > 0) {
    const q = mag / 10n;
    const r = mag % 10n;
    mag = r >= 5n ? q + 1n : q;
    scale--;
  }
  if (mag > DECIMAL_MAX_UNSCALED) return null;
  return { unscaled: neg ? -mag : mag, scale };
}

/** Two's-complement big-endian bytes of a BigInt in the minimum number of bytes (0 → [0x00]). */
export function bigIntToBytes(n) {
  n = BigInt(n);
  if (n === 0n) return Buffer.from([0]);
  let hex = (n < 0n ? -n : n).toString(16);
  let len = Math.ceil(hex.length / 2);
  // ensure the sign bit fits
  const limit = 1n << BigInt(8 * len - 1);
  if (n >= 0n ? n >= limit : -n > limit) len++;
  let v = n < 0n ? (1n << BigInt(8 * len)) + n : n;
  hex = v.toString(16).padStart(len * 2, '0');
  return Buffer.from(hex, 'hex');
}

/** Inverse of bigIntToBytes. */
export function bytesToBigInt(buf) {
  if (buf.length === 0) return 0n;
  let v = BigInt('0x' + buf.toString('hex'));
  if (buf[0] & 0x80) v -= 1n << BigInt(8 * buf.length);
  return v;
}

// ---------------------------------------------------------------- guid

/** RFC 4122 (text order) bytes from a GUID string with or without dashes/braces. */
export function guidFromString(s) {
  const hex = s.replace(/[{}-]/g, '');
  if (!/^[0-9a-fA-F]{32}$/.test(hex)) return null;
  return Buffer.from(hex, 'hex');
}

export function guidToString(bytes) {
  const h = bytes.toString('hex');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

/** Guid.ToByteArray() order (first three groups little-endian) from RFC order. */
export function guidToDotnetBytes(rfc) {
  const b = Buffer.from(rfc);
  b.writeUInt32LE(rfc.readUInt32BE(0), 0);
  b.writeUInt16LE(rfc.readUInt16BE(4), 4);
  b.writeUInt16LE(rfc.readUInt16BE(6), 6);
  return b;
}

/** RFC order from Guid.ToByteArray() order. */
export function guidFromDotnetBytes(net) {
  const b = Buffer.from(net);
  b.writeUInt32BE(net.readUInt32LE(0), 0);
  b.writeUInt16BE(net.readUInt16LE(4), 4);
  b.writeUInt16BE(net.readUInt16LE(6), 6);
  return b;
}

// ---------------------------------------------------------------- float formatting

/** Shortest round-trip text of a double, as .NET "R"/ToString() prints it ("1E-300", "1.5", "-0"). */
export function formatDouble(d) {
  if (Number.isNaN(d)) return 'NaN';
  if (d === Infinity) return '∞';
  if (d === -Infinity) return '-∞';
  if (Object.is(d, -0)) return '-0';
  let s = String(d); // shortest round-trip
  // JS uses 'e+21' style; .NET uses 'E+21' and switches to exponent at 1E+15 for R? .NET Core 3+: shortest, E notation when exponent >= 15
  const m = /^(-?)(\d+)(?:\.(\d+))?(?:e([+-]\d+))?$/.exec(s);
  if (!m) return s;
  const sign = m[1];
  const digits = (m[2] + (m[3] || '')).replace(/^0+/, '');
  let exp = (m[4] ? parseInt(m[4], 10) : 0) + m[2].length - 1;
  if (m[2] === '0') {
    // 0.000ddd
    const lead = (m[3] || '').match(/^0*/)[0].length;
    exp = -lead - 1;
  }
  const sig = digits.replace(/0+$/, '') || '0';
  if (exp >= 15 || exp < -5) {
    const mant = sig.length > 1 ? sig[0] + '.' + sig.slice(1) : sig;
    return `${sign}${mant}E${exp < 0 ? '-' : '+'}${String(Math.abs(exp)).padStart(2, '0')}`;
  }
  return s;
}

export { Tag, ValueErrorKind, DecimalSpecial };
