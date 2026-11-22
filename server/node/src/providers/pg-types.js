// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// PostgreSQL types as Npgsql 11 reports them: display names (GetDataTypeName), CLR field types, exact conversion of
// text-format values, and the type Npgsql infers for a parameter from its .NET value or DbType.

import {
  V, NULL, Tag, ValueErrors, DecimalSpecial, dayNumber, parseDecimal, formatDecimal, guidFromString, guidToString,
  TICKS_PER_DAY, MAX_DATETIME_TICKS, MAX_DAY_NUMBER, splitTicks, daysInMonth, formatTicks, formatDate,
} from '../protocol/values.js';
import { DbType } from '../protocol/constants.js';
import { invalidCast, invalidOperation, notSupported } from '../errors.js';

// ---------------------------------------------------------------------------------------------- built-in types

/** oid → [typname, display name, field type, kind] for the types Npgsql maps to BCL types. */
const BUILTIN = {
  16: ['bool', 'boolean', 'System.Boolean', 'bool'],
  17: ['bytea', 'bytea', 'System.Byte[]', 'bytea'],
  18: ['char', 'char', 'System.Char', 'qchar'],
  19: ['name', 'name', 'System.String', 'text'],
  20: ['int8', 'bigint', 'System.Int64', 'int8'],
  21: ['int2', 'smallint', 'System.Int16', 'int2'],
  23: ['int4', 'integer', 'System.Int32', 'int4'],
  25: ['text', 'text', 'System.String', 'text'],
  26: ['oid', 'oid', 'System.UInt32', 'uint'],
  28: ['xid', 'xid', 'System.UInt32', 'uint'],
  29: ['cid', 'cid', 'System.UInt32', 'uint'],
  114: ['json', 'json', 'System.String', 'text'],
  142: ['xml', 'xml', 'System.String', 'text'],
  700: ['float4', 'real', 'System.Single', 'float4'],
  701: ['float8', 'double precision', 'System.Double', 'float8'],
  705: ['unknown', 'unknown', 'System.String', 'text'],
  790: ['money', 'money', 'System.Decimal', 'money'],
  1042: ['bpchar', 'character', 'System.String', 'text'],
  1043: ['varchar', 'character varying', 'System.String', 'text'],
  1082: ['date', 'date', 'System.DateOnly', 'date'],
  1083: ['time', 'time without time zone', 'System.TimeOnly', 'time'],
  1114: ['timestamp', 'timestamp without time zone', 'System.DateTime', 'timestamp'],
  1184: ['timestamptz', 'timestamp with time zone', 'System.DateTime', 'timestamptz'],
  1186: ['interval', 'interval', 'System.TimeSpan', 'interval'],
  1266: ['timetz', 'time with time zone', 'System.DateTimeOffset', 'timetz'],
  1560: ['bit', 'bit', 'System.Collections.BitArray', 'string'],
  1562: ['varbit', 'bit varying', 'System.Collections.BitArray', 'string'],
  1700: ['numeric', 'numeric', 'System.Decimal', 'numeric'],
  2950: ['uuid', 'uuid', 'System.Guid', 'uuid'],
  3802: ['jsonb', 'jsonb', 'System.String', 'text'],
  4072: ['jsonpath', 'jsonpath', 'System.String', 'text'],
  2249: ['record', 'record', 'System.Object[]', 'string'],
  2278: ['void', 'void', 'System.DBNull', 'void'],
};

/** Array oid → element oid for the built-in arrays. */
const ARRAYS = {
  1000: 16, 1001: 17, 1002: 18, 1003: 19, 1016: 20, 1005: 21, 1007: 23, 1009: 25, 1028: 26, 1011: 28, 1012: 29,
  199: 114, 143: 142, 1021: 700, 1022: 701, 791: 790, 1014: 1042, 1015: 1043, 1182: 1082, 1183: 1083, 1115: 1114,
  1185: 1184, 1187: 1186, 1270: 1266, 1561: 1560, 1563: 1562, 1231: 1700, 2951: 2950, 3807: 3802, 4073: 4072,
};

/** Element tag of the .NET array Npgsql returns, per element kind. */
const ELEMENT_TAG = {
  bool: Tag.True, int2: Tag.Int16, int4: Tag.Int32, int8: Tag.Int64, float4: Tag.Single, float8: Tag.Double,
  numeric: Tag.Decimal, money: Tag.Decimal, text: Tag.String, bytea: Tag.Binary, qchar: Tag.Char, uint: Tag.UInt32,
  date: Tag.DateOnly, time: Tag.TimeOnly, timetz: Tag.DateTimeOffset, timestamp: Tag.DateTime,
  timestamptz: Tag.DateTime, interval: Tag.TimeSpan, uuid: Tag.Guid, string: Tag.String,
};
const REFERENCE_ELEMENT = new Set([Tag.String, Tag.Binary]);

/** pg_catalog internal names → Npgsql display names, for catalog-loaded types. */
const DISPLAY = {
  bool: 'boolean', int2: 'smallint', int4: 'integer', int8: 'bigint', float4: 'real', float8: 'double precision',
  bpchar: 'character', varchar: 'character varying', timestamp: 'timestamp without time zone',
  timestamptz: 'timestamp with time zone', time: 'time without time zone', timetz: 'time with time zone',
  varbit: 'bit varying',
};

/**
 * The PostgreSQL types known to a target, loaded once per target like Npgsql's per-data-source type catalog:
 * types created later are unknown (Npgsql reports them as "-.-" and cannot read them until ReloadTypes()).
 */
export class PgTypeCatalog {
  constructor() {
    this.types = new Map(); // oid → { name, namespace, display, kind, elementOid, typtype, baseOid }
    this.byName = new Map();
    for (const [oid, [name, display]] of Object.entries(BUILTIN)) this.add(Number(oid), { name, namespace: 'pg_catalog', display, typtype: 'b' });
    for (const [oid, elem] of Object.entries(ARRAYS)) {
      const e = this.types.get(elem);
      this.add(Number(oid), { name: '_' + e.name, namespace: 'pg_catalog', display: e.display + '[]', typtype: 'b', elementOid: elem });
    }
  }

  add(oid, t) {
    this.types.set(oid, t);
    this.byName.set(t.name, oid);
    this.byName.set(t.display, oid);
    if (t.namespace !== 'pg_catalog') this.byName.set(`${t.namespace}.${t.name}`, oid);
  }

  /** Loads pg_type rows: [{oid, nspname, typname, typtype, typelem, typbasetype, typcategory}]. */
  load(rows) {
    for (const r of rows) {
      const oid = Number(r.oid);
      if (this.types.has(oid) && BUILTIN[oid]) continue;
      const ns = r.nspname;
      let display;
      if (ns === 'pg_catalog') display = DISPLAY[r.typname] ?? r.typname;
      else display = ns === 'public' ? r.typname : `${ns}.${r.typname}`;
      const t = { name: r.typname, namespace: ns, display, typtype: r.typtype, baseOid: Number(r.typbasetype) || 0 };
      if (r.typcategory === 'A' && Number(r.typelem)) t.elementOid = Number(r.typelem);
      this.add(oid, t);
    }
    // array display names from their elements
    for (const t of this.types.values()) {
      if (t.elementOid && !t.arrayResolved) {
        const e = this.types.get(t.elementOid);
        if (e) t.display = e.display + '[]';
        t.arrayResolved = true;
      }
    }
  }

  get(oid) {
    return this.types.get(oid);
  }

  oidByName(name) {
    const n = String(name).trim().toLowerCase();
    if (this.byName.has(n)) return this.byName.get(n);
    if (n.endsWith('[]')) {
      const e = this.oidByName(n.slice(0, -2));
      if (e) for (const [oid, t] of this.types) if (t.elementOid === e) return oid;
    }
    const bare = n.replace(/\(.*\)/, '').trim();
    if (bare !== n) return this.oidByName(bare);
    return undefined;
  }
}

/** GetDataTypeName with Npgsql's facets (character varying(20), numeric(10, 2), timestamp(3) with time zone...). */
export function displayName(catalog, oid, typmod) {
  const t = catalog.get(oid);
  if (!t) return '-.-';
  if (t.elementOid) {
    return displayName(catalog, t.elementOid, typmod) + '[]';
  }
  if (typmod === -1) return t.display;
  switch (t.name) {
    case 'bpchar':
      return `character(${typmod - 4})`;
    case 'varchar':
      return `character varying(${typmod - 4})`;
    case 'numeric': {
      const p = ((typmod - 4) >> 16) & 0xffff;
      const s = (typmod - 4) & 0xffff;
      return `numeric(${p}, ${s})`;
    }
    case 'timestamp':
      return `timestamp(${typmod}) without time zone`;
    case 'timestamptz':
      return `timestamp(${typmod}) with time zone`;
    case 'time':
      return `time(${typmod}) without time zone`;
    case 'timetz':
      return `time(${typmod}) with time zone`;
    case 'bit':
      return `bit(${typmod})`;
    case 'varbit':
      return `bit varying(${typmod})`;
    case 'interval': {
      const precision = typmod & 0xffff;
      return precision === 0xffff ? 'interval' : `interval(${precision})`;
    }
    default:
      return t.display;
  }
}

/** Kind of conversion for a type (follows domains to their base type). */
export function kindOf(catalog, oid) {
  const b = BUILTIN[oid];
  if (b) return b[3];
  const t = catalog.get(oid);
  if (!t) return 'unknown';
  if (t.elementOid) return 'array';
  if (t.typtype === 'e') return 'text';
  if (t.typtype === 'd' && t.baseOid) return kindOf(catalog, t.baseOid);
  if (t.name === 'citext') return 'text';
  return 'string';
}

/** Describes a result column (RowDescription entry) for the client. */
export function describeColumn(catalog, col) {
  const dataTypeName = displayName(catalog, col.typeOid, col.typmod);
  const kind = kindOf(catalog, col.typeOid);
  const field = { name: col.name, dataTypeName, kind, oid: col.typeOid, typmod: col.typmod, tableOid: col.tableOid, columnAttr: col.columnAttr };
  if (kind === 'unknown') {
    field.fieldType = 'System.Object';
    field.fieldTypeError = `Reading as 'System.Object' is not supported for fields having DataTypeName '${dataTypeName}'`;
    field.parse = () => V.valueError(1, field.fieldTypeError);
    return field;
  }
  if (kind === 'array') {
    const t = catalog.get(col.typeOid);
    const ek = kindOf(catalog, t.elementOid);
    field.fieldType = ek === 'unknown' ? 'System.Object' : 'System.Array';
    field.parse = arrayParser(ek);
    return field;
  }
  const b = BUILTIN[col.typeOid];
  field.fieldType = b ? (b[2] === 'System.Collections.BitArray' || b[2] === 'System.Object[]' ? 'System.String' : b[2] === 'System.DBNull' ? 'System.String' : b[2]) : 'System.String';
  if (!b && kind !== 'string' && kind !== 'text') field.fieldType = FIELD_TYPE_OF_KIND[kind] ?? 'System.String';
  field.parse = PARSERS[kind] ?? PARSERS.string;
  return field;
}

const FIELD_TYPE_OF_KIND = {
  bool: 'System.Boolean', int2: 'System.Int16', int4: 'System.Int32', int8: 'System.Int64', float4: 'System.Single',
  float8: 'System.Double', numeric: 'System.Decimal', money: 'System.Decimal', text: 'System.String', bytea: 'System.Byte[]',
  qchar: 'System.Char', uint: 'System.UInt32', date: 'System.DateOnly', time: 'System.TimeOnly', timetz: 'System.DateTimeOffset',
  timestamp: 'System.DateTime', timestamptz: 'System.DateTime', interval: 'System.TimeSpan', uuid: 'System.Guid',
};

// ---------------------------------------------------------------------------------------------- value parsers

const utf8 = (b) => (typeof b === 'string' ? b : b.toString('utf8'));

function parseNumericText(s) {
  if (s === 'NaN') return V.decimalSpecial(DecimalSpecial.NaN);
  if (s === 'Infinity') return V.decimalSpecial(DecimalSpecial.PositiveInfinity);
  if (s === '-Infinity') return V.decimalSpecial(DecimalSpecial.NegativeInfinity);
  const d = parseDecimal(s);
  return d ? V.decimal(d.unscaled, d.scale) : V.valueError(1, `Invalid numeric value '${s}'.`);
}

function parseFloatText(s) {
  if (s === 'NaN') return NaN;
  if (s === 'Infinity') return Infinity;
  if (s === '-Infinity') return -Infinity;
  return Number(s);
}

const DATE_RE = /^(\d{4,})-(\d\d)-(\d\d)( BC)?$/;
const TIME_RE = /^(\d\d):(\d\d):(\d\d)(?:\.(\d{1,6}))?/;

function fractionTicks(frac) {
  if (!frac) return 0n;
  return BigInt(frac.padEnd(7, '0').slice(0, 7));
}

function parseDateText(s) {
  if (s === 'infinity') return MAX_DAY_NUMBER;
  if (s === '-infinity') return 0;
  const m = DATE_RE.exec(s);
  if (!m || m[4]) return null; // BC dates are outside DateOnly
  const y = parseInt(m[1], 10);
  if (y < 1 || y > 9999) return null;
  return dayNumber(y, parseInt(m[2], 10), parseInt(m[3], 10));
}

/** Parses "[+-]HH[:MM[:SS]]" → offset in seconds east of UTC. */
function parseOffset(s) {
  const m = /^([+-])(\d\d)(?::?(\d\d))?(?::?(\d\d))?$/.exec(s);
  if (!m) return null;
  const secs = parseInt(m[2], 10) * 3600 + parseInt(m[3] ?? '0', 10) * 60 + parseInt(m[4] ?? '0', 10);
  return m[1] === '-' ? -secs : secs;
}

/** "YYYY-MM-DD HH:MM:SS[.ffffff][+-HH[:MM[:SS]]][ BC]" → { ticks, offsetSeconds } or null. */
function parseTimestampText(s, withZone) {
  let bc = false;
  if (s.endsWith(' BC')) {
    bc = true;
    s = s.slice(0, -3);
  }
  const m = /^(\d{4,})-(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)(?:\.(\d{1,6}))?(.*)$/.exec(s);
  if (!m || bc) return null;
  const y = parseInt(m[1], 10);
  if (y < 1 || y > 9999) return null;
  const day = dayNumber(y, parseInt(m[2], 10), parseInt(m[3], 10));
  let ticks = BigInt(day) * TICKS_PER_DAY + BigInt(parseInt(m[4], 10) * 3600 + parseInt(m[5], 10) * 60 + parseInt(m[6], 10)) * 10000000n + fractionTicks(m[7]);
  let offset = 0;
  if (withZone) {
    offset = parseOffset(m[8]);
    if (offset == null) return null;
    ticks -= BigInt(offset) * 10000000n;
  }
  if (ticks < 0n || ticks > MAX_DATETIME_TICKS) return null;
  return { ticks, offset };
}

/** IntervalStyle 'postgres': "1 year 2 mons -3 days +04:05:06.5" → { months, days, micros } */
export function parseIntervalText(s) {
  let months = 0;
  let days = 0;
  let micros = 0n;
  const re = /([+-]?\d+) (years?|mons?|days?)|([+-])?(\d+):(\d\d):(\d\d)(?:\.(\d{1,6}))?/g;
  let m;
  let any = false;
  while ((m = re.exec(s))) {
    any = true;
    if (m[2]) {
      const n = parseInt(m[1], 10);
      if (m[2].startsWith('year')) months += n * 12;
      else if (m[2].startsWith('mon')) months += n;
      else days += n;
    } else {
      const neg = m[3] === '-';
      let t = BigInt(parseInt(m[4], 10) * 3600 + parseInt(m[5], 10) * 60 + parseInt(m[6], 10)) * 1000000n;
      if (m[7]) t += BigInt(m[7].padEnd(6, '0'));
      micros += neg ? -t : t;
    }
  }
  if (!any) return null;
  return { months, days, micros };
}

function parseByteaText(s) {
  if (s.startsWith('\\x')) return Buffer.from(s.slice(2), 'hex');
  // escape format
  const out = [];
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c === 92) {
      if (s[i + 1] === '\\') {
        out.push(92);
        i++;
      } else {
        out.push(parseInt(s.slice(i + 1, i + 4), 8));
        i += 3;
      }
    } else out.push(c);
  }
  return Buffer.from(out);
}

const OUT_OF_RANGE = 'Out of the range of DateTime (year must be between 1 and 9999)';

export const PARSERS = {
  bool: (b) => V.bool(b[0] === 0x74),
  int2: (b) => V.int16(parseInt(utf8(b), 10)),
  int4: (b) => V.int32(parseInt(utf8(b), 10)),
  int8: (b) => V.int64(BigInt(utf8(b))),
  uint: (b) => {
    const n = Number(utf8(b));
    return Number.isInteger(n) ? V.uint32(n) : V.string(utf8(b));
  },
  float4: (b) => V.single(Math.fround(parseFloatText(utf8(b)))),
  float8: (b) => V.double(parseFloatText(utf8(b))),
  numeric: (b) => parseNumericText(utf8(b)),
  money: (b) => {
    const s = utf8(b);
    const digits = s.replace(/[^0-9]/g, '');
    const neg = s.includes('-') || s.includes('(');
    const u = BigInt(digits || '0');
    return V.decimal(neg ? -u : u, 2);
  },
  text: (b) => V.string(utf8(b)),
  string: (b) => V.string(utf8(b)),
  bytea: (b) => V.binary(parseByteaText(utf8(b))),
  qchar: (b) => {
    const s = utf8(b);
    if (s.length === 0) return V.char(0);
    if (s === '\\\\') return V.char(92);
    if (/^\\[0-3][0-7]{2}$/.test(s)) return V.char(parseInt(s.slice(1), 8));
    return V.char(s.charCodeAt(0));
  },
  uuid: (b) => V.guid(guidFromString(utf8(b))),
  date: (b) => {
    const d = parseDateText(utf8(b));
    return d == null ? ValueErrors.invalidCast('Out of the range of DateOnly (year must be between 1 and 9999)') : V.dateOnly(d);
  },
  time: (b) => {
    const m = TIME_RE.exec(utf8(b));
    const ticks = BigInt(parseInt(m[1], 10) * 3600 + parseInt(m[2], 10) * 60 + parseInt(m[3], 10)) * 10000000n + fractionTicks(m[4]);
    if (ticks >= TICKS_PER_DAY) return ValueErrors.invalidCast('Ticks must be between 0 and and TimeOnly.MaxValue.Ticks.');
    return V.timeOnly(ticks);
  },
  timetz: (b) => {
    const s = utf8(b);
    const m = TIME_RE.exec(s);
    const ticks = BigInt(parseInt(m[1], 10) * 3600 + parseInt(m[2], 10) * 60 + parseInt(m[3], 10)) * 10000000n + fractionTicks(m[4]);
    const off = parseOffset(s.slice(m[0].length));
    if (off == null || off % 60 !== 0) return V.valueError(5, 'Offset must be specified in whole minutes.');
    // Npgsql places the time on 0001-01-02 so that any offset stays within DateTimeOffset's range
    return V.dateTimeOffset(TICKS_PER_DAY + ticks, off / 60);
  },
  timestamp: (b) => {
    const s = utf8(b);
    if (s === 'infinity') return V.dateTime(MAX_DATETIME_TICKS, 0);
    if (s === '-infinity') return V.dateTime(0n, 0);
    const t = parseTimestampText(s, false);
    return t ? V.dateTime(t.ticks, 0) : ValueErrors.invalidCast(OUT_OF_RANGE);
  },
  timestamptz: (b) => {
    const s = utf8(b);
    if (s === 'infinity') return V.dateTime(MAX_DATETIME_TICKS, 0);
    if (s === '-infinity') return V.dateTime(0n, 0);
    const t = parseTimestampText(s, true);
    return t ? V.dateTime(t.ticks, 1) : ValueErrors.invalidCast(OUT_OF_RANGE);
  },
  interval: (b) => {
    const i = parseIntervalText(utf8(b));
    if (!i) return V.string(utf8(b));
    if (i.months !== 0) {
      return ValueErrors.invalidCast(
        'Cannot read interval values with non-zero months as TimeSpan, since that type doesn\'t support months. Consider using NodaTime Period which better corresponds to PostgreSQL interval, or read the value as NpgsqlInterval, or transform the interval to not contain months or years in PostgreSQL before reading it.');
    }
    return V.timeSpan(BigInt(i.days) * TICKS_PER_DAY + i.micros * 10n);
  },
};

/** Parses a text-format array literal ({1,2}, {{1,2},{3,4}}, [0:1]={...}) into nested string/null items. */
export function parseArrayLiteral(s) {
  let i = 0;
  if (s[0] === '[') {
    i = s.indexOf('=') + 1;
  }
  const parse = () => {
    // s[i] === '{'
    i++;
    const items = [];
    if (s[i] === '}') {
      i++;
      return items;
    }
    for (;;) {
      if (s[i] === '{') items.push(parse());
      else if (s[i] === '"') {
        i++;
        let v = '';
        while (s[i] !== '"') {
          if (s[i] === '\\') i++;
          v += s[i++];
        }
        i++;
        items.push(v);
      } else {
        let start = i;
        while (s[i] !== ',' && s[i] !== '}') i++;
        const raw = s.slice(start, i).trim();
        items.push(raw === 'NULL' ? null : raw);
      }
      if (s[i] === ',') {
        i++;
        continue;
      }
      if (s[i] === '}') {
        i++;
        return items;
      }
      throw new Error('malformed array literal');
    }
  };
  return parse();
}

function arrayParser(elementKind) {
  const parseElem = PARSERS[elementKind] ?? PARSERS.string;
  const tag = ELEMENT_TAG[elementKind] ?? Tag.String;
  return (b) => {
    const text = utf8(b);
    let tree;
    try {
      tree = parseArrayLiteral(text);
    } catch {
      return V.string(text);
    }
    const lengths = [];
    let level = tree;
    while (Array.isArray(level)) {
      lengths.push(level.length);
      level = level[0];
    }
    if (lengths.length === 0) lengths.push(0);
    const flat = [];
    const walk = (x, depth) => {
      if (depth < lengths.length && Array.isArray(x)) for (const y of x) walk(y, depth + 1);
      else flat.push(x);
    };
    walk(tree, 0);
    if (lengths.includes(0)) lengths.fill(0);
    if (lengths.length > 3) return ValueErrors.notSupported('Arrays of more than 3 dimensions are not supported.');
    const elements = [];
    for (const e of lengths.includes(0) ? [] : flat) {
      if (e === null) {
        if (!REFERENCE_ELEMENT.has(tag)) {
          return ValueErrors.invalidCast(`Cannot read a null array element into an array of non-nullable type '${tag}'.`);
        }
        elements.push(NULL);
      } else {
        const v = parseElem(Buffer.from(e, 'utf8'));
        if (v.t === Tag.ValueError || v.t === Tag.DecimalSpecial) return v.t === Tag.ValueError ? v : ValueErrors.invalidCast('Numeric NaN/Infinity cannot be read as System.Decimal.');
        elements.push(v);
      }
    }
    return V.array(tag, lengths, elements);
  };
}

// ---------------------------------------------------------------------------------------------- parameters

/** OIDs of the types Npgsql infers from .NET values. */
export const OID = {
  bool: 16, bytea: 17, int8: 20, int2: 21, int4: 23, text: 25, oid: 26, json: 114, xml: 142, float4: 700, float8: 701,
  money: 790, varchar: 1043, date: 1082, time: 1083, timestamp: 1114, timestamptz: 1184, interval: 1186, numeric: 1700,
  uuid: 2950, jsonb: 3802, unknown: 0,
};
const ARRAY_OF = Object.fromEntries(Object.entries(ARRAYS).map(([a, e]) => [e, Number(a)]));

const CLR_NAME = {
  [Tag.Byte]: 'System.Byte', [Tag.SByte]: 'System.SByte', [Tag.UInt16]: 'System.UInt16', [Tag.UInt32]: 'System.UInt32',
  [Tag.UInt64]: 'System.UInt64', [Tag.Char]: 'System.Char', [Tag.DateTimeOffset]: 'System.DateTimeOffset',
};

const EPOCH_2000_TICKS = 630822816000000000n;

/** Microseconds since 2000-01-01 as Npgsql computes them (integer division truncating toward zero). */
const microsSince2000 = (ticks) => (BigInt(ticks) - EPOCH_2000_TICKS) / 10n;

function timestampText(ticks) {
  const micros = microsSince2000(ticks);
  const t = EPOCH_2000_TICKS + micros * 10n;
  return formatTicks(t, { digits: 6 });
}

function intervalText(ticks) {
  ticks = BigInt(ticks);
  const days = ticks / TICKS_PER_DAY; // truncates toward zero, as TimeSpan.Days
  const rest = (ticks - days * TICKS_PER_DAY) / 10n; // microseconds
  const neg = rest < 0n;
  let r = neg ? -rest : rest;
  const us = r % 1000000n;
  r /= 1000000n;
  const ss = r % 60n;
  r /= 60n;
  const mm = r % 60n;
  const hh = r / 60n;
  const p = (n, w = 2) => String(n).padStart(w, '0');
  return `${days} days ${neg ? '-' : '+'}${p(hh)}:${p(mm)}:${p(ss)}.${p(us, 6)}`;
}

function textOf(tv, kind) {
  switch (tv.t) {
    case Tag.True:
      return 't';
    case Tag.False:
      return 'f';
    case Tag.Byte:
    case Tag.SByte:
    case Tag.Int16:
    case Tag.UInt16:
    case Tag.Int32:
    case Tag.UInt32:
    case Tag.Int64:
    case Tag.UInt64:
      return String(tv.v);
    case Tag.Single:
    case Tag.Double:
      if (Number.isNaN(tv.v)) return 'NaN';
      if (tv.v === Infinity) return 'Infinity';
      if (tv.v === -Infinity) return '-Infinity';
      if (Object.is(tv.v, -0)) return '-0';
      return String(tv.v);
    case Tag.Decimal:
      return formatDecimal(tv.v, tv.scale);
    case Tag.String:
      return tv.v;
    case Tag.Char:
      return String.fromCharCode(tv.v);
    case Tag.Guid:
      return guidToString(tv.v);
    case Tag.DateOnly:
      if (tv.v === MAX_DAY_NUMBER) return 'infinity';
      if (tv.v === 0) return '-infinity';
      return formatDate(tv.v);
    case Tag.TimeOnly:
      return formatTicks(BigInt(tv.v) / 10n * 10n, { digits: 6 }).slice(11);
    case Tag.TimeSpan:
      if (kind === 'time') return formatTicks(BigInt(tv.v) / 10n * 10n, { digits: 6 }).slice(11);
      return intervalText(tv.v);
    default:
      return null;
  }
}

/**
 * Determines the PostgreSQL type and wire encoding of a parameter as Npgsql does.
 * Returns { oid, value: Buffer|null, format: 0|1 }. Throws the exception Npgsql throws for unsupported values.
 */
export function encodeParameter(p, catalog) {
  const tv = p.value;
  const label = p.name ? (p.name.startsWith('@') || p.name.startsWith(':') ? p.name : '@' + p.name) : '';
  let oid;
  if (p.dataTypeName && p.dbType === undefined) oid = catalog.oidByName(p.dataTypeName);
  if (oid === undefined && p.dbType !== undefined) oid = oidOfDbType(p.dbType, tv);
  if (tv === undefined) {
    if (oid !== undefined) return { oid, value: null, format: 0 };
    throw invalidOperation(`Parameter '${label}' must have either its NpgsqlDbType or its DataTypeName or its Value set.`);
  }
  if (tv.t === Tag.Null) return { oid: oid ?? OID.unknown, value: null, format: 0 };
  if (oid === undefined) oid = inferOid(tv);
  return { oid, ...encodeValue(tv, oid, catalog, p) };
}

function unsupportedClr(tv) {
  const name = tv.t === Tag.Array ? arrayClrName(tv) : CLR_NAME[tv.t] ?? 'System.Object';
  return invalidCast(`Writing values of '${name}' is not supported for parameters having no NpgsqlDbType or DataTypeName. Try setting one of these values to the expected database type.`);
}

function arrayClrName(tv) {
  const elem = { [Tag.UInt16]: 'System.UInt16', [Tag.UInt32]: 'System.UInt32', [Tag.UInt64]: 'System.UInt64', [Tag.SByte]: 'System.SByte', [Tag.DateTimeOffset]: 'System.DateTimeOffset' }[tv.elementTag] ?? 'System.Object';
  return elem + '[]';
}

function scalarOid(tag, tv) {
  switch (tag) {
    case Tag.True:
    case Tag.False:
      return OID.bool;
    case Tag.Byte:
    case Tag.SByte:
    case Tag.Int16:
      return OID.int2;
    case Tag.Int32:
      return OID.int4;
    case Tag.Int64:
      return OID.int8;
    case Tag.Single:
      return OID.float4;
    case Tag.Double:
      return OID.float8;
    case Tag.Decimal:
      return OID.numeric;
    case Tag.String:
    case Tag.Char:
      return OID.text;
    case Tag.Guid:
      return OID.uuid;
    case Tag.Binary:
      return OID.bytea;
    case Tag.DateTime:
      return tv && tv.kind === 1 ? OID.timestamptz : OID.timestamp;
    case Tag.DateTimeOffset:
      return OID.timestamptz;
    case Tag.TimeSpan:
      return OID.interval;
    case Tag.DateOnly:
      return OID.date;
    case Tag.TimeOnly:
      return OID.time;
    default:
      return undefined;
  }
}

function inferOid(tv) {
  if (tv.t === Tag.Array) {
    if (tv.elementTag === Tag.Binary || tv.elementTag === Tag.Null) {
      if (tv.elementTag === Tag.Binary) return 1001;
      throw unsupportedClr(tv);
    }
    const first = tv.v.find((e) => e.t !== Tag.Null);
    const e = scalarOid(tv.elementTag === Tag.True ? Tag.True : tv.elementTag, first);
    if (e === undefined || tv.elementTag === Tag.SByte) throw unsupportedClr(tv);
    return ARRAY_OF[e];
  }
  const oid = scalarOid(tv.t, tv);
  if (oid === undefined) throw unsupportedClr(tv);
  return oid;
}

function oidOfDbType(dbType, tv) {
  switch (dbType) {
    case DbType.AnsiString:
    case DbType.String:
    case DbType.AnsiStringFixedLength:
    case DbType.StringFixedLength:
      return OID.text;
    case DbType.Binary:
      return OID.bytea;
    case DbType.Byte:
    case DbType.SByte:
    case DbType.Int16:
      return OID.int2;
    case DbType.Boolean:
      return OID.bool;
    case DbType.Currency:
      return OID.money;
    case DbType.Date:
      return OID.date;
    case DbType.DateTime:
    case DbType.DateTimeOffset:
      return OID.timestamptz;
    case DbType.DateTime2:
      return OID.timestamp;
    case DbType.Decimal:
    case DbType.VarNumeric:
      return OID.numeric;
    case DbType.Double:
      return OID.float8;
    case DbType.Guid:
      return OID.uuid;
    case DbType.Int32:
      return OID.int4;
    case DbType.Int64:
      return OID.int8;
    case DbType.Single:
      return OID.float4;
    case DbType.Time:
      return OID.time;
    case DbType.Xml:
      return OID.xml;
    case DbType.Object:
      return undefined; // inferred from the value
    default:
      throw notSupported(`The parameter type DbType.${Object.keys(DbType).find((k) => DbType[k] === dbType) ?? dbType} isn't supported by PostgreSQL or Npgsql`);
  }
}

const enc = (s) => Buffer.from(s, 'utf8');

function cantWrite(tv, typeDisplay) {
  return invalidCast(`Writing values of '${clrNameOf(tv)}' is not supported for parameters having DataTypeName '${typeDisplay}'.`);
}

function clrNameOf(tv) {
  return {
    [Tag.True]: 'System.Boolean', [Tag.False]: 'System.Boolean', [Tag.Byte]: 'System.Byte', [Tag.SByte]: 'System.SByte',
    [Tag.Int16]: 'System.Int16', [Tag.UInt16]: 'System.UInt16', [Tag.Int32]: 'System.Int32', [Tag.UInt32]: 'System.UInt32',
    [Tag.Int64]: 'System.Int64', [Tag.UInt64]: 'System.UInt64', [Tag.Single]: 'System.Single', [Tag.Double]: 'System.Double',
    [Tag.Decimal]: 'System.Decimal', [Tag.String]: 'System.String', [Tag.Char]: 'System.Char', [Tag.Guid]: 'System.Guid',
    [Tag.Binary]: 'System.Byte[]', [Tag.DateTime]: 'System.DateTime', [Tag.DateTimeOffset]: 'System.DateTimeOffset',
    [Tag.TimeSpan]: 'System.TimeSpan', [Tag.DateOnly]: 'System.DateOnly', [Tag.TimeOnly]: 'System.TimeOnly',
  }[tv.t] ?? 'System.Object';
}

const NUMERIC_TAGS = new Set([Tag.Byte, Tag.SByte, Tag.Int16, Tag.UInt16, Tag.Int32, Tag.UInt32, Tag.Int64, Tag.UInt64, Tag.Single, Tag.Double, Tag.Decimal]);

function encodeValue(tv, oid, catalog, p) {
  const kind = kindOf(catalog, oid);
  const display = catalog.get(oid)?.display ?? String(oid);
  switch (kind) {
    case 'bytea':
      if (tv.t !== Tag.Binary) throw cantWrite(tv, display);
      return { value: p.size > 0 && tv.v.length > p.size ? tv.v.subarray(0, p.size) : tv.v, format: 1 };
    case 'bool':
      if (tv.t !== Tag.True && tv.t !== Tag.False) throw cantWrite(tv, display);
      return { value: enc(textOf(tv)), format: 0 };
    case 'int2':
    case 'int4':
    case 'int8':
    case 'float4':
    case 'float8':
    case 'numeric':
    case 'money':
    case 'uint':
      if (!NUMERIC_TAGS.has(tv.t)) throw cantWrite(tv, display);
      return { value: enc(textOf(tv)), format: 0 };
    case 'uuid':
      if (tv.t !== Tag.Guid) throw cantWrite(tv, display);
      return { value: enc(textOf(tv)), format: 0 };
    case 'timestamp': {
      if (tv.t !== Tag.DateTime) throw cantWrite(tv, display);
      if (tv.kind === 1) {
        throw invalidCast("Cannot write DateTime with Kind=UTC to PostgreSQL type 'timestamp without time zone', consider using 'timestamp with time zone'. Note that it's not possible to mix DateTimes with different Kinds in an array, range, or multirange.");
      }
      if (tv.v === MAX_DATETIME_TICKS) return { value: enc('infinity'), format: 0 };
      if (tv.v === 0n) return { value: enc('-infinity'), format: 0 };
      return { value: enc(timestampText(tv.v)), format: 0 };
    }
    case 'timestamptz': {
      if (tv.t === Tag.DateTimeOffset) {
        if (tv.offset !== 0) {
          throw invalidCast(`Cannot write DateTimeOffset with Offset=${formatOffsetSpan(tv.offset)} to PostgreSQL type 'timestamp with time zone', only offset 0 (UTC) is supported.`);
        }
        return { value: enc(timestampText(tv.v) + '+00'), format: 0 };
      }
      if (tv.t !== Tag.DateTime) throw cantWrite(tv, display);
      if (tv.kind === 0 && tv.v !== MAX_DATETIME_TICKS && tv.v !== 0n) {
        throw invalidCast("Cannot write DateTime with Kind=Unspecified to PostgreSQL type 'timestamp with time zone', only UTC is supported. Note that it's not possible to mix DateTimes with different Kinds in an array, range, or multirange.");
      }
      if (tv.kind === 2) {
        throw invalidCast("Cannot write DateTime with Kind=Local to PostgreSQL type 'timestamp with time zone', only UTC is supported. Note that it's not possible to mix DateTimes with different Kinds in an array, range, or multirange.");
      }
      if (tv.v === MAX_DATETIME_TICKS) return { value: enc('infinity'), format: 0 };
      if (tv.v === 0n) return { value: enc('-infinity'), format: 0 };
      return { value: enc(timestampText(tv.v) + '+00'), format: 0 };
    }
    case 'date':
      if (tv.t === Tag.DateOnly) return { value: enc(textOf(tv)), format: 0 };
      if (tv.t === Tag.DateTime) {
        if (tv.v === MAX_DATETIME_TICKS) return { value: enc('infinity'), format: 0 };
        if (tv.v === 0n) return { value: enc('-infinity'), format: 0 };
        return { value: enc(formatDate(Number(BigInt(tv.v) / TICKS_PER_DAY))), format: 0 };
      }
      throw cantWrite(tv, display);
    case 'time':
      if (tv.t === Tag.TimeOnly || tv.t === Tag.TimeSpan) return { value: enc(textOf(tv, 'time')), format: 0 };
      if (tv.t === Tag.DateTime) return { value: enc(timestampText(tv.v).slice(11)), format: 0 };
      throw cantWrite(tv, display);
    case 'interval':
      if (tv.t !== Tag.TimeSpan) throw cantWrite(tv, display);
      return { value: enc(textOf(tv)), format: 0 };
    case 'array':
      if (tv.t !== Tag.Array) throw cantWrite(tv, display);
      return { value: enc(arrayText(tv, kindOf(catalog, catalog.get(oid).elementOid))), format: 0 };
    default: {
      // text-like and other types: the text form
      let s = textOf(tv);
      if (s == null) {
        if (tv.t === Tag.Binary) return { value: tv.v, format: 1 };
        throw cantWrite(tv, display);
      }
      if (p.size > 0 && tv.t === Tag.String && s.length > p.size) s = s.slice(0, p.size);
      return { value: enc(s), format: 0 };
    }
  }
}

function formatOffsetSpan(minutes) {
  const neg = minutes < 0;
  const m = Math.abs(minutes);
  return `${neg ? '-' : ''}${String(Math.floor(m / 60)).padStart(2, '0')}:${String(m % 60).padStart(2, '0')}:00`;
}

function arrayText(tv, elementKind) {
  const quote = (s) => '"' + s.replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"';
  const elem = (e) => {
    if (e.t === Tag.Null) return 'NULL';
    if (e.t === Tag.Binary) return quote('\\x' + e.v.toString('hex'));
    if (e.t === Tag.DateTime) return quote(elementKind === 'timestamptz' ? timestampText(e.v) + '+00' : timestampText(e.v));
    const s = textOf(e, elementKind);
    return quote(s ?? '');
  };
  const dims = tv.lengths;
  let idx = 0;
  const build = (d) => {
    const parts = [];
    for (let i = 0; i < dims[d]; i++) parts.push(d === dims.length - 1 ? elem(tv.v[idx++]) : build(d + 1));
    return '{' + parts.join(',') + '}';
  };
  return dims.length === 0 || dims.includes(0) ? '{}' : build(0);
}

export { splitTicks, daysInMonth };
