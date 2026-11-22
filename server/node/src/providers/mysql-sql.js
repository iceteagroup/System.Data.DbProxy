// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Client-side parameter substitution as MySqlConnector 3 does it (StatementPreparer / MySqlParameter.AppendSqlString):
// @name and ?name are named parameters, a lone ? is positional; quoted strings ('..', ".." with backslash
// escapes), `identifiers` and comments (-- , #, /* */) are left alone; @@system_variables are not parameters.
// A @name that matches no parameter is an error unless Allow User Variables is set.

import { Tag, formatDecimal, guidToString, formatTicks, MAX_DATETIME_TICKS, TICKS_PER_DAY, clockTicks } from '../protocol/values.js';
import { dbError, notSupported } from '../errors.js';
import { DbType } from '../protocol/constants.js';

const isNameChar = (c) => c !== undefined && /[A-Za-z0-9_$.\u0080-￿]/.test(c);

/** MySqlParameter.NormalizedParameterName: without '@' or '?' prefix (and quotes), case-insensitive. */
export function normalizeName(name) {
  let n = name ?? '';
  if (n.startsWith('@') || n.startsWith('?')) n = n.slice(1);
  if (n.length >= 2 && (n[0] === '`' || n[0] === '"' || n[0] === "'") && n[n.length - 1] === n[0]) n = n.slice(1, -1);
  return n.toLowerCase();
}

/**
 * Substitutes parameter values into SQL.
 * @param {string} sql
 * @param {Array} parameters decoded parameters
 * @param {{allowUserVariables: boolean, noBackslashEscapes: boolean}} options
 */
export function substitute(sql, parameters, options) {
  const byName = new Map();
  for (const p of parameters) {
    if (p.name) {
      const k = normalizeName(p.name);
      if (!byName.has(k)) byName.set(k, p);
    }
  }
  const positional = parameters.filter((p) => !p.name);
  let posIndex = 0;
  const bs = !options.noBackslashEscapes;
  let out = '';
  const chunks = [];
  const emit = (lit) => {
    if (Buffer.isBuffer(lit)) {
      chunks.push(Buffer.from(out, 'utf8'), lit);
      out = '';
    } else out += lit;
  };
  let i = 0;
  const n = sql.length;
  while (i < n) {
    const c = sql[i];
    if (c === "'" || c === '"') {
      let j = i + 1;
      while (j < n) {
        if (bs && sql[j] === '\\') {
          j += 2;
          continue;
        }
        if (sql[j] === c) {
          if (sql[j + 1] === c) {
            j += 2;
            continue;
          }
          j++;
          break;
        }
        j++;
      }
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if (c === '`') {
      let j = sql.indexOf('`', i + 1);
      while (j >= 0 && sql[j + 1] === '`') j = sql.indexOf('`', j + 2);
      j = j < 0 ? n : j + 1;
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if ((c === '-' && sql[i + 1] === '-' && (i + 2 >= n || /\s/.test(sql[i + 2]))) || c === '#') {
      let j = sql.indexOf('\n', i);
      j = j < 0 ? n : j;
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if (c === '/' && sql[i + 1] === '*') {
      let j = sql.indexOf('*/', i + 2);
      j = j < 0 ? n : j + 2;
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if (c === '@' && sql[i + 1] === '@') {
      // system variable
      let j = i + 2;
      while (j < n && isNameChar(sql[j])) j++;
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if (c === '@' || (c === '?' && isNameChar(sql[i + 1]))) {
      let j = i + 1;
      let name;
      const q = sql[j];
      if (c === '@' && (q === '`' || q === '"' || q === "'")) {
        const e = sql.indexOf(q, j + 1);
        j = e < 0 ? n : e + 1;
        name = sql.slice(i + 2, j - 1);
      } else {
        while (j < n && isNameChar(sql[j])) j++;
        name = sql.slice(i + 1, j);
      }
      if (name.length === 0) {
        out += c;
        i++;
        continue;
      }
      const p = byName.get(name.toLowerCase());
      if (p) {
        emit(literal(p, options));
      } else if (options.allowUserVariables || c === '?') {
        out += sql.slice(i, j);
      } else {
        throw dbError({
          message: `Parameter '${sql.slice(i, j)}' must be defined. To use this as a variable, set 'Allow User Variables=true' in the connection string.`,
          exceptionType: 'MySqlConnector.MySqlException',
          number: 0,
        });
      }
      i = j;
      continue;
    }
    if (c === '?') {
      const p = positional[posIndex++];
      if (!p) {
        throw dbError({
          message: 'Parameter index was outside the bounds of the parameter collection.',
          exceptionType: 'MySqlConnector.MySqlException',
          number: 0,
        });
      }
      emit(literal(p, options));
      i++;
      continue;
    }
    out += c;
    i++;
  }
  chunks.push(Buffer.from(out, 'utf8'));
  return chunks.length === 1 ? chunks[0] : Buffer.concat(chunks);
}

function quoteString(s, options) {
  let body = s.replace(/'/g, "''");
  if (!options.noBackslashEscapes) body = body.replace(/\\/g, '\\\\');
  return "'" + body + "'";
}

/** Shortest decimal text that round-trips a float32 (as float.ToString("R")), in .NET notation. */
export function float32Text(f) {
  if (Number.isNaN(f) || !Number.isFinite(f)) return String(f);
  if (f === 0) return Object.is(f, -0) ? '-0' : '0';
  for (let p = 1; p <= 9; p++) {
    const s = f.toPrecision(p);
    if (Math.fround(Number(s)) === f) return dotnetNumber(Number(s));
  }
  return dotnetNumber(f);
}

/** .NET "R" text of a double: shortest round-trip, scientific notation when exponent >= 15 or < -5. */
export function dotnetNumber(d) {
  if (Object.is(d, -0)) return '-0';
  let s = String(d);
  const m = /^(-?)(\d+)(?:\.(\d+))?(?:e([+-]\d+))?$/.exec(s);
  if (!m) return s;
  const sign = m[1];
  let digits = m[2] + (m[3] ?? '');
  let exp = (m[4] ? parseInt(m[4], 10) : 0) + m[2].length - 1;
  const lead = digits.match(/^0*/)[0].length;
  digits = digits.slice(lead);
  exp -= lead;
  digits = digits.replace(/0+$/, '') || '0';
  if (exp >= 15 || exp < -5) {
    const mant = digits.length > 1 ? digits[0] + '.' + digits.slice(1) : digits;
    return `${sign}${mant}E${exp < 0 ? '-' : '+'}${String(Math.abs(exp)).padStart(2, '0')}`;
  }
  if (exp < 0) return `${sign}0.${'0'.repeat(-exp - 1)}${digits}`;
  if (digits.length <= exp + 1) return sign + digits + '0'.repeat(exp + 1 - digits.length);
  return `${sign}${digits.slice(0, exp + 1)}.${digits.slice(exp + 1)}`;
}

const timestamp = (ticks) => `timestamp('${formatTicks(ticks, { digits: 6 })}')`;

function timeLiteral(ticks) {
  ticks = BigInt(ticks);
  let s = "time '";
  if (ticks < 0n) {
    s += '-';
    ticks = -ticks;
  }
  const totalSeconds = ticks / 10000000n;
  const hours = totalSeconds / 3600n;
  const mm = String((totalSeconds / 60n) % 60n).padStart(2, '0');
  const ss = String(totalSeconds % 60n).padStart(2, '0');
  const frac = String((ticks % 10000000n) / 10n).padStart(6, '0');
  return s + `${hours}:${mm}:${ss}.${frac}'`;
}

/** SQL literal of a parameter value (MySqlParameter.AppendSqlString). */
export function literal(p, options) {
  const tv = p.value;
  if (tv === undefined || tv.t === Tag.Null) return 'NULL';
  switch (tv.t) {
    case Tag.String: {
      let s = tv.v;
      if (p.size > 0 && s.length > p.size) s = s.slice(0, p.size);
      return quoteString(s, options);
    }
    case Tag.Char:
      return quoteString(String.fromCharCode(tv.v), options);
    case Tag.True:
      return 'true';
    case Tag.False:
      return 'false';
    case Tag.Byte:
    case Tag.SByte:
    case Tag.Int16:
    case Tag.UInt16:
    case Tag.Int32:
    case Tag.UInt32:
    case Tag.Int64:
    case Tag.UInt64:
      return String(tv.v);
    case Tag.Decimal:
      return formatDecimal(tv.v, tv.scale);
    case Tag.Double:
      return dotnetNumber(tv.v);
    case Tag.Single:
      return float32Text(tv.v);
    case Tag.Binary: {
      let b = tv.v;
      if (p.size > 0 && b.length > p.size) b = b.subarray(0, p.size);
      if (options.noBackslashEscapes) return `X'${b.toString('hex')}'`;
      // _binary'...' with the raw bytes; quote and backslash escaped with a backslash (MySqlConnector)
      const out = [0x5f, 0x62, 0x69, 0x6e, 0x61, 0x72, 0x79, 0x27];
      for (const x of b) {
        if (x === 0x27 || x === 0x5c) out.push(0x5c);
        out.push(x);
      }
      out.push(0x27);
      return Buffer.from(out);
    }
    case Tag.Guid:
      return quoteString(guidToString(tv.v), options);
    case Tag.DateTime:
      if (p.dbType === DbType.Time) return timeLiteral(clockTicks(tv) % TICKS_PER_DAY);
      return timestamp(clockTicks(tv));
    case Tag.DateTimeOffset:
      return timestamp(BigInt(tv.v) - BigInt(tv.offset) * 600000000n);
    case Tag.DateOnly:
      return `timestamp('${formatTicks(BigInt(tv.v) * TICKS_PER_DAY, { digits: 0 }).slice(0, 10)}')`;
    case Tag.TimeOnly:
    case Tag.TimeSpan:
      return timeLiteral(tv.v);
    case Tag.Array:
      throw notSupported(`Parameter type ${arrayName(tv)} is not supported; see https://fl.vu/mysql-param-type. Value: ${arrayName(tv)}`);
    default:
      throw notSupported('Parameter type is not supported; see https://fl.vu/mysql-param-type.');
  }
}

function arrayName(tv) {
  const names = { [Tag.Int32]: 'System.Int32', [Tag.String]: 'System.String', [Tag.Int64]: 'System.Int64', [Tag.Double]: 'System.Double' };
  return (names[tv.elementTag] ?? 'System.Object') + '[]';
}

export { MAX_DATETIME_TICKS };
