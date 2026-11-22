// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// SQLite SQL text helpers: statement splitting (as sqlite3_prepare's tail would) and parameter discovery
// (as sqlite3_bind_parameter_name would report). better-sqlite3 prepares exactly one statement and does not
// expose parameter names, so the server tokenizes the text with SQLite's own lexical rules.

const isIdStart = (c) => (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c >= 0x80;
const isIdChar = (c) => isIdStart(c) || (c >= 48 && c <= 57) || c === 36;
const isSpace = (c) => c === 32 || c === 9 || c === 10 || c === 12 || c === 13;

/**
 * Tokenizes SQLite SQL. Yields { kind, start, end, text? } with kind:
 * 'ws' (whitespace or comment), 'semi', 'word' (identifier/keyword, text upper-cased), 'quoted' (string or
 * quoted identifier), 'var' (parameter, text = name as written, '' for '?'), 'other'.
 */
export function* tokenize(sql) {
  const n = sql.length;
  let i = 0;
  while (i < n) {
    const start = i;
    const c = sql.charCodeAt(i);
    if (isSpace(c)) {
      while (i < n && isSpace(sql.charCodeAt(i))) i++;
      yield { kind: 'ws', start, end: i };
    } else if (c === 45 && sql.charCodeAt(i + 1) === 45) {
      while (i < n && sql.charCodeAt(i) !== 10) i++;
      yield { kind: 'ws', start, end: i };
    } else if (c === 47 && sql.charCodeAt(i + 1) === 42) {
      const e = sql.indexOf('*/', i + 2);
      i = e < 0 ? n : e + 2;
      yield { kind: 'ws', start, end: i };
    } else if (c === 59) {
      i++;
      yield { kind: 'semi', start, end: i };
    } else if (c === 39 || c === 34 || c === 96) {
      // '...', "...", `...` with doubled delimiter as escape
      i++;
      for (;;) {
        if (i >= n) break;
        if (sql.charCodeAt(i) === c) {
          if (sql.charCodeAt(i + 1) === c) {
            i += 2;
            continue;
          }
          i++;
          break;
        }
        i++;
      }
      yield { kind: 'quoted', start, end: i };
    } else if (c === 91) {
      const e = sql.indexOf(']', i + 1);
      i = e < 0 ? n : e + 1;
      yield { kind: 'quoted', start, end: i };
    } else if (c === 63) {
      // ?NNN or ?
      i++;
      while (i < n && sql.charCodeAt(i) >= 48 && sql.charCodeAt(i) <= 57) i++;
      yield { kind: 'var', start, end: i, text: sql.slice(start, i) };
    } else if (c === 58 || c === 64 || c === 36 || c === 35) {
      // :name @name $name (#name is internal)
      i++;
      let any = false;
      for (;;) {
        if (i >= n) break;
        const d = sql.charCodeAt(i);
        if (isIdChar(d)) {
          i++;
          any = true;
        } else if (c === 36 && d === 58 && sql.charCodeAt(i + 1) === 58) {
          i += 2; // TCL namespace
          any = true;
        } else if (c === 36 && d === 40 && any) {
          // TCL array index $a(...)
          const e = sql.indexOf(')', i);
          i = e < 0 ? n : e + 1;
          break;
        } else break;
      }
      if (any && c !== 35) yield { kind: 'var', start, end: i, text: sql.slice(start, i) };
      else yield { kind: 'other', start, end: i };
    } else if (isIdStart(c)) {
      // x'..' blob literal is a word followed by a quoted token; harmless here
      while (i < n && isIdChar(sql.charCodeAt(i))) i++;
      yield { kind: 'word', start, end: i, text: sql.slice(start, i).toUpperCase() };
    } else {
      i++;
      yield { kind: 'other', start, end: i };
    }
  }
}

// sqlite3_complete() state machine: tokens SEMI WS OTHER EXPLAIN CREATE TEMP TRIGGER END
const T = { SEMI: 0, WS: 1, OTHER: 2, EXPLAIN: 3, CREATE: 4, TEMP: 5, TRIGGER: 6, END: 7 };
const TRANS = [
  [1, 0, 2, 3, 4, 2, 2, 2], // 0 INVALID
  [1, 1, 2, 3, 4, 2, 2, 2], // 1 START
  [1, 2, 2, 2, 2, 2, 2, 2], // 2 NORMAL
  [1, 3, 3, 2, 4, 2, 2, 2], // 3 EXPLAIN
  [1, 4, 2, 2, 2, 4, 5, 2], // 4 CREATE
  [6, 5, 5, 5, 5, 5, 5, 5], // 5 TRIGGER
  [6, 6, 5, 5, 5, 5, 5, 7], // 6 SEMI
  [1, 7, 5, 5, 5, 5, 5, 5], // 7 END
];

function tokenClass(tok) {
  switch (tok.kind) {
    case 'ws':
      return T.WS;
    case 'semi':
      return T.SEMI;
    case 'word':
      switch (tok.text) {
        case 'EXPLAIN':
          return T.EXPLAIN;
        case 'CREATE':
          return T.CREATE;
        case 'TEMP':
        case 'TEMPORARY':
          return T.TEMP;
        case 'TRIGGER':
          return T.TRIGGER;
        case 'END':
          return T.END;
        default:
          return T.OTHER;
      }
    default:
      return T.OTHER;
  }
}

/**
 * Splits SQL into statements the way successive sqlite3_prepare calls consume it. Each entry is
 * { sql, params } where params lists the distinct parameter names in index order (null for anonymous '?').
 * Chunks with nothing but whitespace/comments are dropped (sqlite3_prepare returns no statement for them).
 */
export function splitStatements(sql) {
  const out = [];
  let state = 0;
  let stmtStart = 0;
  let hasContent = false;
  let params = [];
  const seen = new Map();
  const flush = (end) => {
    if (hasContent) out.push({ sql: sql.slice(stmtStart, end), params });
    stmtStart = end;
    hasContent = false;
    params = [];
    seen.clear();
  };
  for (const tok of tokenize(sql)) {
    const cls = tokenClass(tok);
    if (tok.kind === 'var') {
      const name = tok.text === '?' ? null : tok.text;
      if (name === null) params.push(null);
      else if (/^\?\d+$/.test(name)) {
        const idx = parseInt(name.slice(1), 10);
        while (params.length < idx) params.push(undefined);
        if (params[idx - 1] === undefined) params[idx - 1] = name;
      } else if (!seen.has(name)) {
        seen.set(name, params.length);
        params.push(name);
      }
    }
    if (cls !== T.WS && cls !== T.SEMI) hasContent = true;
    state = TRANS[state][cls];
    if (cls === T.SEMI && state === 1) flush(tok.end);
  }
  flush(sql.length);
  return out.map((s) => ({ sql: s.sql, params: s.params.map((p) => (p === undefined ? null : p)) }));
}
