// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Schema information for Oracle, as ODP.NET (Oracle.ManagedDataAccess.Core 23) produces it:
// - GetSchemaTable / GetColumnSchema: from the statement's describe information (types, sizes, nullability, identity
//   flags), base table and column names from the SELECT text (single-table queries, as ODP.NET reports them) and,
//   for KeyInfo and GetColumnSchema, the table's primary key and unique constraints from the data dictionary;
// - GetSchema: ODP.NET's collections, observed with ODP.NET 23.26 and kept in data/odpnet-schema.json — the static
//   ones are returned as they are, the others run their population SELECT with the restrictions bound by name.

import fs from 'node:fs';
import { argumentError, invalidOperation } from '../errors.js';
import { V, NULL } from '../protocol/values.js';
import { CommandBehavior } from '../protocol/constants.js';
import { PRECISION, SCALE, DESCRIBE } from './oracle-patch.js';

let defs = null;
const definitions = () => (defs ??= JSON.parse(fs.readFileSync(new URL('./data/odpnet-schema.json', import.meta.url), 'utf8')));

const INT_MAX = 2147483647;

// ---------------------------------------------------------------------------------------------- SELECT analysis

/** Tokens of SQL text: identifiers, quoted identifiers, strings, numbers, punctuation (comments dropped). */
function tokenize(sql) {
  const tokens = [];
  const re = /\s+|--[^\n]*|\/\*[\s\S]*?\*\/|"((?:[^"]|"")*)"|[nNqQ]?'(?:[^']|'')*'|(\d+(?:\.\d*)?|\.\d+)|([A-Za-z_][A-Za-z0-9_$#]*)|(\S)/g;
  let m;
  while ((m = re.exec(sql))) {
    if (m[1] !== undefined) tokens.push({ kind: 'id', text: m[1].replaceAll('""', '"'), quoted: true });
    else if (m[0].endsWith("'") && /^[nNqQ]?'/.test(m[0])) tokens.push({ kind: 'str', text: m[0] });
    else if (m[2] !== undefined) tokens.push({ kind: 'num', text: m[2] });
    else if (m[3] !== undefined) tokens.push({ kind: 'id', text: m[3].toUpperCase(), word: m[3].toUpperCase() });
    else if (m[4] !== undefined) tokens.push({ kind: 'p', text: m[4] });
  }
  return tokens;
}

/** Splits tokens on top-level commas. */
function splitTop(tokens) {
  const parts = [];
  let cur = [];
  let depth = 0;
  for (const t of tokens) {
    if (t.kind === 'p' && t.text === '(') depth++;
    if (t.kind === 'p' && t.text === ')') depth--;
    if (depth === 0 && t.kind === 'p' && t.text === ',') {
      parts.push(cur);
      cur = [];
    } else cur.push(t);
  }
  parts.push(cur);
  return parts;
}

/**
 * The select list and single base table of a query: { items: [{ base, alias, expression, star }], schema, table }.
 * Joins, subqueries in FROM and set operations give no base table.
 */
export function analyzeSelect(sql) {
  const tokens = tokenize(sql);
  if (!tokens.length || tokens[0].word !== 'SELECT') return null;
  let i = 1;
  if (tokens[i]?.word === 'DISTINCT' || tokens[i]?.word === 'UNIQUE' || tokens[i]?.word === 'ALL') i++;
  let depth = 0;
  let from = -1;
  for (let k = i; k < tokens.length; k++) {
    const t = tokens[k];
    if (t.kind === 'p' && t.text === '(') depth++;
    else if (t.kind === 'p' && t.text === ')') depth--;
    else if (depth === 0 && t.word === 'FROM') {
      from = k;
      break;
    }
  }
  const listTokens = tokens.slice(i, from < 0 ? tokens.length : from);
  const items = splitTop(listTokens).map((part) => {
    if (part.length === 1 && part[0].kind === 'p' && part[0].text === '*') return { star: true };
    if (part.length === 3 && part[0].kind === 'id' && part[1].text === '.' && part[2].text === '*') return { star: true };
    let alias = null;
    let body = part;
    const n = part.length;
    if (n >= 3 && part[n - 2].word === 'AS' && part[n - 1].kind === 'id') {
      alias = part[n - 1].text;
      body = part.slice(0, n - 2);
    } else if (n >= 2 && part[n - 1].kind === 'id' && (part[n - 2].kind === 'id' || part[n - 2].kind === 'str' || part[n - 2].kind === 'num' || part[n - 2].text === ')')) {
      alias = part[n - 1].text;
      body = part.slice(0, n - 1);
    }
    // a column reference: name or qualifier.name
    const isRef = (body.length === 1 && body[0].kind === 'id')
      || (body.length === 3 && body[0].kind === 'id' && body[1].text === '.' && body[2].kind === 'id')
      || (body.length === 5 && body[0].kind === 'id' && body[1].text === '.' && body[2].kind === 'id' && body[3].text === '.' && body[4].kind === 'id');
    if (isRef) {
      const base = body[body.length - 1].text;
      if (base === 'ROWID') return { base, alias, expression: true, rowid: true };
      if (base === 'ROWNUM' || base === 'LEVEL' || base === 'SYSDATE' || base === 'SYSTIMESTAMP' || base === 'USER' || base === 'NULL') {
        return { base: null, alias, expression: true };
      }
      return { base, alias, expression: false };
    }
    return { base: null, alias, expression: true };
  });
  let schema = null;
  let table = null;
  if (from >= 0) {
    // the FROM clause up to WHERE/GROUP/ORDER/...
    const rest = [];
    depth = 0;
    for (let k = from + 1; k < tokens.length; k++) {
      const t = tokens[k];
      if (t.kind === 'p' && t.text === '(') depth++;
      if (t.kind === 'p' && t.text === ')') depth--;
      if (depth === 0 && ['WHERE', 'GROUP', 'ORDER', 'HAVING', 'CONNECT', 'START', 'UNION', 'INTERSECT', 'MINUS', 'FETCH', 'OFFSET', 'FOR'].includes(t.word)) break;
      rest.push(t);
    }
    const simple = rest.length > 0 && rest.every((t) => t.kind === 'id' || t.text === '.')
      && !rest.some((t) => ['JOIN', 'ON', 'USING'].includes(t.word));
    if (simple) {
      // ODP.NET reports the last name of the clause ("FROM t alias" gives ALIAS)
      const ids = rest.filter((t) => t.kind === 'id');
      table = ids[ids.length - 1].text;
      const dot = rest.findIndex((t) => t.text === '.');
      if (dot > 0 && ids.length === 2 && rest.length === 3) schema = rest[0].text;
    }
  }
  return { items, schema, table };
}

// ---------------------------------------------------------------------------------------------- columns

const PROVIDER_TYPE = {
  BFile: 101, Blob: 102, Byte: 103, Char: 104, Clob: 105, Date: 106, Decimal: 107, Double: 108, Long: 109, LongRaw: 110,
  Int16: 111, Int32: 112, Int64: 113, IntervalDS: 114, IntervalYM: 115, NClob: 116, NChar: 117, NVarchar2: 119, Raw: 120,
  RefCursor: 121, Single: 122, TimeStamp: 123, TimeStampLTZ: 124, TimeStampTZ: 125, Varchar2: 126, XmlType: 127,
  BinaryDouble: 132, BinaryFloat: 133, Boolean: 134, Json: 135, Vector: 138,
};

const floatDigits = (b) => Math.ceil(b * 0.30103);

/** Oracle type name, describe JSON fields and column definition of a described column. */
function columnDefinition(field) {
  const m = field.meta;
  const p = m[PRECISION] ?? 0;
  const s = m[SCALE] ?? 0;
  const d = m[DESCRIBE] ?? {};
  const name = m.name;
  const out = { columnName: name };
  const byteSemantic = d.maxSize === d.size;
  switch (field.dataTypeName === 'Varchar2' && m.dbType?.name === 'DB_TYPE_ROWID' ? 'ROWID' : m.dbType?.name) {
    case 'DB_TYPE_NUMBER':
      if (s === -127 && p > 0) return { ...out, type: 'FLOAT', precision: p, scale: s, columnDefinition: `FLOAT(${p})` };
      return {
        ...out, type: 'NUMBER', precision: p, scale: s,
        columnDefinition: p === 0 ? 'NUMBER' : s === 0 ? `NUMBER(${p})` : `NUMBER(${p},${s})`,
      };
    case 'DB_TYPE_VARCHAR':
      return { ...out, type: 'VARCHAR2', size: d.size, isByteSemantic: byteSemantic, columnDefinition: `VARCHAR2(${d.size}${byteSemantic ? '' : ' CHAR'})` };
    case 'DB_TYPE_CHAR':
      return { ...out, type: 'CHAR', size: d.size, isByteSemantic: byteSemantic, columnDefinition: `CHAR(${d.size}${byteSemantic ? '' : ' CHAR'})` };
    case 'DB_TYPE_NVARCHAR':
      return { ...out, type: 'NVARCHAR2', size: d.size, columnDefinition: `NVARCHAR2(${d.size})` };
    case 'DB_TYPE_NCHAR':
      return { ...out, type: 'NCHAR', size: d.size, columnDefinition: `NCHAR(${d.size})` };
    case 'DB_TYPE_RAW':
      return { ...out, type: 'RAW', size: d.maxSize, columnDefinition: `RAW(${d.maxSize})` };
    case 'DB_TYPE_TIMESTAMP':
      return { ...out, type: 'TIMESTAMP', scale: s, columnDefinition: `TIMESTAMP(${s})` };
    case 'DB_TYPE_TIMESTAMP_TZ':
      return { ...out, type: 'TIMESTAMP WITH TIME ZONE', scale: s, columnDefinition: `TIMESTAMP(${s}) WITH TIME ZONE` };
    case 'DB_TYPE_TIMESTAMP_LTZ':
      return { ...out, type: 'TIMESTAMP WITH LOCAL TIME ZONE', scale: s, columnDefinition: `TIMESTAMP(${s}) WITH LOCAL TIME ZONE` };
    case 'DB_TYPE_INTERVAL_YM':
      return { ...out, type: 'INTERVAL YEAR TO MONTH', precision: p, columnDefinition: `INTERVAL YEAR(${p}) TO MONTH` };
    case 'DB_TYPE_INTERVAL_DS':
      return { ...out, type: 'INTERVAL DAY TO SECOND', precision: p, scale: s, columnDefinition: `INTERVAL DAY(${p}) TO SECOND(${s})` };
    default: {
      const t = {
        DB_TYPE_DATE: 'DATE', DB_TYPE_CLOB: 'CLOB', DB_TYPE_NCLOB: 'NCLOB', DB_TYPE_BLOB: 'BLOB', DB_TYPE_BFILE: 'BFILE',
        DB_TYPE_BINARY_FLOAT: 'BINARY_FLOAT', DB_TYPE_BINARY_DOUBLE: 'BINARY_DOUBLE', DB_TYPE_BOOLEAN: 'BOOLEAN',
        DB_TYPE_JSON: 'JSON', DB_TYPE_LONG: 'LONG', DB_TYPE_LONG_RAW: 'LONG RAW', DB_TYPE_ROWID: 'ROWID',
        DB_TYPE_UROWID: 'UROWID', DB_TYPE_XMLTYPE: 'XMLTYPE', DB_TYPE_VECTOR: 'VECTOR',
      }[m.dbType?.name] ?? (m.dbTypeName ?? 'UNDEFINED');
      return { ...out, type: t, columnDefinition: t };
    }
  }
}

function columnSize(field) {
  const m = field.meta;
  const d = m[DESCRIBE] ?? {};
  switch (m.dbType?.name) {
    case 'DB_TYPE_NUMBER':
      return 22;
    case 'DB_TYPE_BINARY_FLOAT':
      return 4;
    case 'DB_TYPE_BINARY_DOUBLE':
      return 8;
    case 'DB_TYPE_VARCHAR':
    case 'DB_TYPE_CHAR':
    case 'DB_TYPE_NVARCHAR':
    case 'DB_TYPE_NCHAR':
      return d.size;
    case 'DB_TYPE_RAW':
      return d.maxSize;
    case 'DB_TYPE_DATE':
      return 7;
    case 'DB_TYPE_TIMESTAMP':
    case 'DB_TYPE_TIMESTAMP_LTZ':
    case 'DB_TYPE_INTERVAL_DS':
      return 11;
    case 'DB_TYPE_TIMESTAMP_TZ':
      return 13;
    case 'DB_TYPE_INTERVAL_YM':
      return 5;
    case 'DB_TYPE_BOOLEAN':
      return 1;
    case 'DB_TYPE_ROWID':
    case 'DB_TYPE_UROWID':
      return 18;
    case 'DB_TYPE_JSON':
      return 33554432;
    default:
      return INT_MAX;
  }
}

const isLongType = (m) => ['DB_TYPE_CLOB', 'DB_TYPE_NCLOB', 'DB_TYPE_BLOB', 'DB_TYPE_BFILE', 'DB_TYPE_LONG', 'DB_TYPE_LONG_RAW', 'DB_TYPE_JSON', 'DB_TYPE_XMLTYPE'].includes(m.dbType?.name);

/** NumericPrecision / NumericScale of the schema table. */
function numeric(field) {
  const m = field.meta;
  const p = m[PRECISION] ?? 0;
  const s = m[SCALE] ?? 0;
  switch (m.dbType?.name) {
    case 'DB_TYPE_NUMBER':
      if (s === -127) return [p === 0 ? 38 : floatDigits(p), 127];
      if (p === 0) return [38, 127];
      return [p, s];
    case 'DB_TYPE_TIMESTAMP':
    case 'DB_TYPE_TIMESTAMP_TZ':
    case 'DB_TYPE_TIMESTAMP_LTZ':
      return [null, s];
    case 'DB_TYPE_INTERVAL_YM':
      return [p, null];
    case 'DB_TYPE_INTERVAL_DS':
      return [p, s];
    default:
      return [null, null];
  }
}

/** Primary-key and unique columns of a table: { key: Set, unique: Set }. */
async function keysOf(conn, schema, table) {
  conn.keyCache ??= new Map();
  const cacheKey = `${schema ?? ''}.${table}`;
  if (conn.keyCache.has(cacheKey)) return conn.keyCache.get(cacheKey);
  const result = { key: new Set(), unique: new Set(), found: false };
  try {
    const r = await conn.ora.execute(
      `SELECT c.CONSTRAINT_TYPE, c.CONSTRAINT_NAME, cc.COLUMN_NAME,
              (SELECT COUNT(*) FROM ALL_CONS_COLUMNS x WHERE x.OWNER = c.OWNER AND x.CONSTRAINT_NAME = c.CONSTRAINT_NAME) AS N
         FROM ALL_CONSTRAINTS c JOIN ALL_CONS_COLUMNS cc ON cc.OWNER = c.OWNER AND cc.CONSTRAINT_NAME = c.CONSTRAINT_NAME
        WHERE c.CONSTRAINT_TYPE IN ('P', 'U') AND c.TABLE_NAME = :t AND c.OWNER = NVL(:s, SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA'))`,
      { t: table, s: schema },
      { outFormat: 4001 },
    );
    for (const [type, , column, n] of r.rows ?? []) {
      result.found = true;
      if (type === 'P') result.key.add(column);
      if (Number(n) === 1) result.unique.add(column);
    }
  } catch {
    // no key information
  }
  conn.keyCache.set(cacheKey, result);
  return result;
}

/** Schema rows of the reader's current result. */
async function schemaRows(conn, reader, withKeys) {
  const analysis = analyzeSelect(reader.sql ?? '') ?? { items: [], schema: null, table: null };
  // expand * items against the described columns
  const items = [];
  let k = 0;
  for (const item of analysis.items) {
    if (item.star) {
      // a star stands for all columns not covered by the other items
      const others = analysis.items.length - 1;
      const count = Math.max(reader.fields.length - others, 0);
      for (let j = 0; j < count; j++) items.push({ base: reader.fields[k + j]?.name ?? null, alias: null, expression: false });
      k += count;
    } else {
      items.push(item);
      k++;
    }
  }
  const keys = withKeys && analysis.table ? await keysOf(conn, analysis.schema, analysis.table) : null;
  return reader.fields.map((field, i) => {
    const m = field.meta;
    const item = items.length === reader.fields.length ? items[i] : { base: null, alias: null, expression: true };
    const d = m[DESCRIBE] ?? {};
    const [precision, scale] = numeric(field);
    const base = item.base;
    const fromTable = base != null && !item.rowid;
    const identity = (d.udsFlags & 0x10) !== 0;
    const identityType = identity ? ((d.udsFlags & 0x20) !== 0 ? 0 : (d.udsFlags & 0x40) !== 0 ? 1 : 2) : null;
    const charType = ['DB_TYPE_VARCHAR', 'DB_TYPE_CHAR'].includes(m.dbType?.name);
    const scaleRaw = m[SCALE] ?? 0;
    return {
      ColumnName: field.name,
      ColumnOrdinal: i,
      ColumnSize: columnSize(field),
      NumericPrecision: precision,
      NumericScale: scale,
      IsUnique: keys ? fromTable && keys.unique.has(base) || fromTable && keys.key.has(base) && keys.key.size === 1 : false,
      IsKey: keys ? fromTable && keys.key.has(base) : false,
      IsRowID: false,
      BaseColumnName: base,
      BaseSchemaName: fromTable ? analysis.schema : null,
      BaseTableName: fromTable ? analysis.table : null,
      DataType: field.fieldType,
      ProviderType: PROVIDER_TYPE[field.dataTypeName] ?? 126,
      AllowDBNull: m.nullable !== false,
      IsAliased: item.alias != null,
      IsByteSemantic: charType && d.maxSize === d.size,
      IsExpression: !!item.expression,
      IsHidden: false,
      IsReadOnly: !!item.expression,
      IsLong: isLongType(m),
      IsAutoIncrement: identity,
      IsIdentity: identity,
      IdentityType: identityType,
      IsFloatingPointNumber: (m.dbType?.name === 'DB_TYPE_NUMBER' && scaleRaw === -127) || m.dbType?.name === 'DB_TYPE_BINARY_FLOAT' || m.dbType?.name === 'DB_TYPE_BINARY_DOUBLE',
      DatabaseColumnDefinition: JSON.stringify(columnDefinition(field)),
      DataTypeName: field.dataTypeName,
    };
  });
}

const SCHEMA_COLUMNS = [
  ['ColumnName', 'System.String'], ['ColumnOrdinal', 'System.Int32'], ['ColumnSize', 'System.Int32'],
  ['NumericPrecision', 'System.Int16'], ['NumericScale', 'System.Int16'], ['IsUnique', 'System.Boolean'],
  ['IsKey', 'System.Boolean'], ['IsRowID', 'System.Boolean'], ['BaseColumnName', 'System.String'],
  ['BaseSchemaName', 'System.String'], ['BaseTableName', 'System.String'], ['DataType', 'System.Type'],
  ['ProviderType', 'Oracle.ManagedDataAccess.Client.OracleDbType'], ['AllowDBNull', 'System.Boolean'],
  ['IsAliased', 'System.Boolean'], ['IsByteSemantic', 'System.Boolean'], ['IsExpression', 'System.Boolean'],
  ['IsHidden', 'System.Boolean'], ['IsReadOnly', 'System.Boolean'], ['IsLong', 'System.Boolean'],
  ['UdtTypeName', 'System.String'], ['IsAutoIncrement', 'System.Boolean'], ['IsIdentity', 'System.Boolean'],
  ['IdentityType', 'Oracle.ManagedDataAccess.Types.OracleIdentityType'], ['IsValueLob', 'System.Boolean'],
  ['DomainSchema', 'System.String'], ['DomainName', 'System.String'], ['Annotations', 'System.String'],
  ['VectorDimensions', 'System.Int32'], ['IsFloatingPointNumber', 'System.Boolean'],
  ['VectorType', 'Oracle.ManagedDataAccess.Client.OracleVectorType'], ['DatabaseColumnDefinition', 'System.String'],
];

const str = (s) => (s == null ? NULL : V.string(s));
const i16 = (n) => (n == null ? NULL : V.int16(n));

export async function oracleSchemaTable(conn, reader) {
  if (reader.fields.length === 0) return null;
  const withKeys = (reader.cmd.behavior & CommandBehavior.KeyInfo) !== 0;
  const rows = await schemaRows(conn, reader, withKeys);
  return {
    name: 'SchemaTable',
    columns: SCHEMA_COLUMNS.map(([name, type]) => ({ name, type })),
    rows: rows.map((c) => [
      V.string(c.ColumnName), V.int32(c.ColumnOrdinal), V.int32(c.ColumnSize), i16(c.NumericPrecision), i16(c.NumericScale),
      V.bool(c.IsUnique), V.bool(c.IsKey), V.bool(c.IsRowID), str(c.BaseColumnName), str(c.BaseSchemaName),
      str(c.BaseTableName), V.typeRef(c.DataType), V.int32(c.ProviderType), V.bool(c.AllowDBNull), V.bool(c.IsAliased),
      V.bool(c.IsByteSemantic), V.bool(c.IsExpression), V.bool(c.IsHidden), V.bool(c.IsReadOnly), V.bool(c.IsLong), NULL,
      V.bool(c.IsAutoIncrement), V.bool(c.IsIdentity), c.IdentityType == null ? NULL : V.int32(c.IdentityType), V.bool(false),
      NULL, NULL, NULL, NULL, V.bool(c.IsFloatingPointNumber), NULL, V.string(c.DatabaseColumnDefinition),
    ]),
  };
}

/** GetColumnSchema: DbColumns built from the schema table (with key information, as ODP.NET does). */
export async function oracleColumnSchema(conn, reader) {
  const rows = await schemaRows(conn, reader, true);
  return rows.map((c) => ({
    AllowDBNull: c.AllowDBNull,
    BaseCatalogName: null,
    BaseColumnName: c.BaseColumnName,
    BaseSchemaName: c.BaseSchemaName,
    BaseServerName: null,
    BaseTableName: c.BaseTableName,
    ColumnName: c.ColumnName,
    ColumnOrdinal: c.ColumnOrdinal,
    ColumnSize: c.ColumnSize,
    DataType: c.DataType,
    DataTypeName: null,
    IsAliased: c.IsAliased,
    IsAutoIncrement: c.IsAutoIncrement,
    IsExpression: c.IsExpression,
    IsHidden: c.IsHidden,
    IsIdentity: c.IsIdentity,
    IsKey: c.IsKey,
    IsLong: c.IsLong,
    IsReadOnly: c.IsReadOnly,
    IsUnique: c.IsUnique,
    NumericPrecision: null,
    NumericScale: null,
  }));
}

// ---------------------------------------------------------------------------------------------- GetSchema

function staticCell(v, type) {
  if (v == null) return NULL;
  switch (type) {
    case 'System.Boolean':
      return V.bool(v === true || String(v).toLowerCase() === 'true');
    case 'System.Int16':
      return V.int16(parseInt(v, 10));
    case 'System.Int32':
      return V.int32(parseInt(v, 10));
    case 'System.Int64':
      return V.int64(BigInt(v));
    default:
      return V.string(String(v));
  }
}

function staticTable(def, overrides = {}) {
  return {
    name: def.table,
    columns: def.columns.map(([n, t]) => ({ name: n, type: t })),
    rows: def.rows.map((r) => r.map((v, i) => staticCell(def.columns[i][0] in overrides ? overrides[def.columns[i][0]] : v, def.columns[i][1]))),
  };
}

function normalizedVersion(v) {
  return String(v).split('.').map((p) => p.padStart(2, '0')).join('.');
}

export async function oracleGetSchema(conn, collection, restrictions) {
  const d = definitions();
  const name = collection ?? 'MetaDataCollections';
  const collections = d.MetaDataCollections.rows;
  const entry = collections.find((r) => r[0].toLowerCase() === name.toLowerCase());
  if (!entry) throw argumentError(`ORA-50017: The requested collection '${name}' is not defined`);
  const [key, numberOfRestrictions, , mechanism, population] = entry;
  if (mechanism === 'DataTable') {
    if (key === 'DataSourceInformation') {
      return staticTable(d[key], { DataSourceProductVersion: conn.serverVersion, DataSourceProductVersionNormalized: normalizedVersion(conn.serverVersion) });
    }
    return staticTable(d[key]);
  }
  const given = restrictions ?? [];
  if (given.length > Number(numberOfRestrictions)) {
    throw invalidOperation(`ORA-50019: The Schema '${key}' does not support more than '${numberOfRestrictions}' restrictions`);
  }
  const binds = {};
  for (const r of d.Restrictions.rows.filter((x) => x[0] === key)) {
    const index = Number(r[4]) - 1;
    binds[r[2]] = given[index] ?? null;
  }
  // only the names the statement uses
  const used = new Set([...population.matchAll(/:([A-Za-z_][A-Za-z0-9_]*)/g)].map((m) => m[1].toUpperCase()));
  for (const k of Object.keys(binds)) if (!used.has(k)) delete binds[k];
  const { describeColumn, convert } = await import('./oracle.js');
  let result;
  try {
    result = await conn.ora.execute(population, binds, { outFormat: 4001, fetchTypeHandler: conn.fetchTypeHandler });
  } catch (e) {
    throw conn.mapError(e);
  }
  const fields = (result.metaData ?? []).map(describeColumn);
  return {
    name: key,
    columns: fields.map((f) => ({ name: f.name, type: f.fieldType })),
    rows: (result.rows ?? []).map((row) => fields.map((f, i) => convert(f, row[i], conn))),
  };
}
