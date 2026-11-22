// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// SQL processing as Npgsql's SqlQueryParser does it: the command text is split into statements at semicolons and
// named placeholders (@name, :name) are rewritten to $n, numbered per statement in order of first appearance.
// String literals ('...', E'...'), quoted identifiers, dollar-quoted strings and comments (-- and nested /* */)
// are left alone. Placeholders that match no parameter stay as they are (PostgreSQL then reports the error).

const isLetter = (c) => /[\p{L}_]/u.test(c);
const isNameChar = (c) => c !== undefined && /[\p{L}\p{N}_.]/u.test(c);
const isIdentChar = (c) => c !== undefined && /[\p{L}\p{N}_$]/u.test(c);

/**
 * @param {string} sql
 * @param {Array<{name: string}>} parameters the command's parameters
 * @returns {Array<{sql: string, params: number[]}>} statements with the indexes (into parameters) bound to $1..$n
 */
export function parseSql(sql, parameters) {
  const named = parameters.some((p) => p.name && p.name.length > 0);
  const lookup = new Map();
  const lookupCi = new Map();
  if (named) {
    parameters.forEach((p, i) => {
      const t = trimmedName(p.name);
      if (!lookup.has(t)) lookup.set(t, i);
      if (!lookupCi.has(t.toLowerCase())) lookupCi.set(t.toLowerCase(), i);
    });
  }
  const statements = [];
  let out = '';
  let params = [];
  const n = sql.length;
  let i = 0;
  let prevSignificant = '';
  const finish = () => {
    // Npgsql starts each statement at its first non-whitespace character (error positions count from there)
    if (out.trim().length > 0 || statements.length === 0) statements.push({ sql: out.replace(/^\s+/, ''), params });
    out = '';
    params = [];
  };
  while (i < n) {
    const c = sql[i];
    const d = sql[i + 1];
    if (c === "'" || ((c === 'e' || c === 'E') && d === "'" && !isIdentChar(sql[i - 1]))) {
      const escape = c !== "'";
      let j = escape ? i + 2 : i + 1;
      while (j < n) {
        if (escape && sql[j] === '\\') {
          j += 2;
          continue;
        }
        if (sql[j] === "'") {
          if (sql[j + 1] === "'") {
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
      prevSignificant = "'";
      continue;
    }
    if (c === '"') {
      let j = i + 1;
      while (j < n) {
        if (sql[j] === '"') {
          if (sql[j + 1] === '"') {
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
      prevSignificant = '"';
      continue;
    }
    if (c === '-' && d === '-') {
      let j = sql.indexOf('\n', i);
      j = j < 0 ? n : j;
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if (c === '/' && d === '*') {
      let depth = 1;
      let j = i + 2;
      while (j < n && depth > 0) {
        if (sql[j] === '/' && sql[j + 1] === '*') {
          depth++;
          j += 2;
        } else if (sql[j] === '*' && sql[j + 1] === '/') {
          depth--;
          j += 2;
        } else j++;
      }
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if (c === '$' && !isIdentChar(sql[i - 1]) && (d === '$' || (d !== undefined && /[\p{L}_]/u.test(d)))) {
      // dollar quote $tag$ ... $tag$
      const m = /^\$([\p{L}_][\p{L}\p{N}_]*)?\$/u.exec(sql.slice(i));
      if (m) {
        const tag = m[0];
        const end = sql.indexOf(tag, i + tag.length);
        const j = end < 0 ? n : end + tag.length;
        out += sql.slice(i, j);
        i = j;
        prevSignificant = '$';
        continue;
      }
    }
    if (named && (c === '@' || c === ':') && isLetter(d ?? '') && !(c === ':' && sql[i - 1] === ':') && !(c === '@' && sql[i - 1] === '@')) {
      let j = i + 1;
      while (j < n && isNameChar(sql[j])) j++;
      // a trailing '.' is not part of the name
      while (j > i + 1 && sql[j - 1] === '.') j--;
      const name = sql.slice(i + 1, j);
      const index = lookup.has(name) ? lookup.get(name) : lookupCi.get(name.toLowerCase());
      if (index !== undefined) {
        let pos = params.indexOf(index);
        if (pos < 0) {
          params.push(index);
          pos = params.length - 1;
        }
        out += '$' + (pos + 1);
        i = j;
        prevSignificant = '$';
        continue;
      }
      out += sql.slice(i, j);
      i = j;
      continue;
    }
    if (c === ';') {
      finish();
      i++;
      prevSignificant = ';';
      continue;
    }
    out += c;
    if (!/\s/.test(c)) prevSignificant = c;
    i++;
  }
  finish();
  if (!named && parameters.length > 0) {
    const all = parameters.map((_, k) => k);
    for (const s of statements) s.params = all;
  }
  return statements;
}

/** NpgsqlParameter.TrimmedName: the name without a leading '@' or ':'. */
export function trimmedName(name) {
  if (!name) return '';
  return name[0] === '@' || name[0] === ':' ? name.slice(1) : name;
}
