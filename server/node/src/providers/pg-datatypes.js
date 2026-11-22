// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// GetSchema("DataTypes") for PostgreSQL, as Npgsql 11 builds it (NpgsqlSchema.GetDataTypes):
//
// 1. When a data source first connects, Npgsql loads the database's types with the query below
//    (PostgresDatabaseInfo.GenerateLoadTypesQuery) and keeps them in query order: base types, enums, pseudo-types,
//    composites, ranges, multiranges, domains over non-arrays, arrays, domains over arrays (within each group in the
//    order the server returns them). Types whose element/subtype/base type comes later are retried afterwards.
// 2. GetDataTypes lists base types + enums + composites, then arrays, ranges, multiranges and domains, each only when
//    Npgsql has a default type info for it, and fills the row from the type (PopulateDefaultDataTypeInfo) and a few
//    hard-coded facts (PopulateHardcodedDataTypeInfo).
//
// What Npgsql hard-codes per type is reproduced: the CLR type of its default type info (data/npgsql-type-mappings.json:
// built-in types by OID, extension types by name) and the NpgsqlDbType by type name (NpgsqlDbTypeExtensions,
// npgsqlDbType below). Everything else comes from the live catalogue, so user-defined enums, domains and extension
// types appear exactly as Npgsql shows them.

import fs from 'node:fs';
import { V, NULL } from '../protocol/values.js';

let mappings = null;
function typeMappings() {
  mappings ??= JSON.parse(fs.readFileSync(new URL('./data/npgsql-type-mappings.json', import.meta.url), 'utf8'));
  return mappings;
}

/** Npgsql's type-loading query (range and type-category support; multiranges from PostgreSQL 14). */
export function npgsqlTypesQuery(serverMajorVersion = 14) {
  const multirange = serverMajorVersion >= 14
    ? "WHEN typ.typtype='m' THEN (SELECT rngtypid FROM pg_range WHERE rngmultitypid = typ.oid)"
    : '';
  return `
SELECT ns.nspname, t.oid, t.typname, t.typtype, t.typnotnull, t.elemtypoid
FROM (
    -- Arrays have typtype=b - this subquery identifies them by their typreceive and converts their typtype to a
    -- We first do this for the type (innerest-most subquery), and then for its element type
    -- This also returns the array element, range subtype and domain base type as elemtypoid
    SELECT
        typ.oid, typ.typnamespace, typ.typname, typ.typtype, typ.typrelid, typ.typnotnull, typ.relkind,
        elemtyp.oid AS elemtypoid, elemtyp.typname AS elemtypname, elemcls.relkind AS elemrelkind,
        CASE WHEN elemproc.proname='array_recv' THEN 'a' ELSE elemtyp.typtype END AS elemtyptype
        , typ.typcategory
    FROM (
        SELECT typ.oid, typnamespace, typname, typrelid, typnotnull, relkind, typelem AS elemoid,
            CASE WHEN proc.proname='array_recv' THEN 'a' ELSE typ.typtype END AS typtype,
            CASE
                WHEN proc.proname='array_recv' THEN typ.typelem
                WHEN typ.typtype='r' THEN rngsubtype
                ${multirange}
                WHEN typ.typtype='d' THEN typ.typbasetype
            END AS elemtypoid
            , typ.typcategory
        FROM pg_type AS typ
        LEFT JOIN pg_class AS cls ON (cls.oid = typ.typrelid)
        LEFT JOIN pg_proc AS proc ON proc.oid = typ.typreceive
        LEFT JOIN pg_range ON (pg_range.rngtypid = typ.oid)
    ) AS typ
    LEFT JOIN pg_type AS elemtyp ON elemtyp.oid = elemtypoid
    LEFT JOIN pg_class AS elemcls ON (elemcls.oid = elemtyp.typrelid)
    LEFT JOIN pg_proc AS elemproc ON elemproc.oid = elemtyp.typreceive
) AS t
JOIN pg_namespace AS ns ON (ns.oid = typnamespace)
WHERE

    (typtype IN ('b', 'r', 'm', 'e', 'd') OR -- Base, range, multirange, enum, domain
    (typtype = 'c' AND relkind='c') OR -- User-defined free-standing composites (not table composites) by default
    (typtype = 'p' AND typname IN ('record', 'void', 'unknown')) OR -- Some special supported pseudo-types
    (typtype = 'a' AND (  -- Array of...
        elemtyptype IN ('b', 'r', 'm', 'e', 'd') OR -- Array of base, range, multirange, enum, domain
        (elemtyptype = 'p' AND elemtypname IN ('record', 'void')) OR -- Arrays of special supported pseudo-types
        (elemtyptype = 'c' AND elemrelkind='c') -- Array of user-defined free-standing composites (not table composites) by default
    )))
ORDER BY CASE
       WHEN typtype IN ('b', 'e', 'p') THEN 0           -- First base types, enums, pseudo-types
       WHEN typtype = 'c' THEN 1                        -- Composites after (fields loaded later in 2nd pass)
       WHEN typtype = 'r' THEN 2                        -- Ranges after
       WHEN typtype = 'm' THEN 3                        -- Multiranges after
       WHEN typtype = 'd' AND elemtyptype <> 'a' THEN 4 -- Domains over non-arrays after
       WHEN typtype = 'a' THEN 5                        -- Arrays after
       WHEN typtype = 'd' AND elemtyptype = 'a' THEN 6  -- Domains over arrays last
END;`;
}

/** Npgsql's display names of pg_catalog types (DataTypeName.UnqualifiedDisplayName). */
const DISPLAY = {
  bool: 'boolean', int2: 'smallint', int4: 'integer', int8: 'bigint', float4: 'real', float8: 'double precision',
  bpchar: 'character', varchar: 'character varying', timestamp: 'timestamp without time zone',
  timestamptz: 'timestamp with time zone', time: 'time without time zone', timetz: 'time with time zone',
  varbit: 'bit varying',
};

/**
 * The types Npgsql's DatabaseInfo holds, from the rows of npgsqlTypesQuery
 * ([nspname, oid, typname, typtype, typnotnull, elemtypoid] as text), in Npgsql's order (PostgresDatabaseInfo.LoadBackendTypes).
 */
export function loadNpgsqlTypes(rows) {
  const byOid = new Map();
  const tryAdd = ([ns, oidText, typname, typtype, , elemText]) => {
    const oid = Number(oidText);
    const elem = elemText == null ? 0 : Number(elemText);
    const t = { oid, ns, typname, kind: typtype };
    switch (typtype) {
      case 'b':
      case 'p':
      case 'e':
      case 'c':
        break;
      case 'a':
      case 'r':
      case 'd': {
        const e = byOid.get(elem);
        if (!e) return false;
        t.element = e;
        break;
      }
      case 'm': {
        const r = byOid.get(elem);
        if (!r) return false;
        if (r.kind !== 'r') return true; // skipped (not a range), as Npgsql logs and skips it
        t.element = r;
        break;
      }
      default:
        return true; // unknown typtype: Npgsql throws; nothing sensible to list
    }
    t.name = unqualifiedName(t);
    t.display = t.ns === 'pg_catalog' ? t.name : `${t.ns}.${t.name}`;
    byOid.set(oid, t);
    return true;
  };
  const unknown = [];
  for (const r of rows) if (!tryAdd(r)) unknown.push(r);
  while (unknown.length > 0) {
    let progress = false;
    for (let i = unknown.length - 1; i >= 0; i--) {
      if (tryAdd(unknown[i])) {
        unknown.splice(i, 1);
        progress = true;
      }
    }
    if (!progress) break;
  }
  return [...byOid.values()];
}

/** PostgresType.Name: the unqualified display name (integer, character varying, mood, integer[] ...). */
function unqualifiedName(t) {
  if (t.kind === 'a') return t.element.name + '[]';
  return t.ns === 'pg_catalog' ? DISPLAY[t.typname] ?? t.typname : t.typname;
}

/** NpgsqlDbType values by unqualified PostgreSQL type name (NpgsqlDbTypeExtensions.ToNpgsqlDbType). */
const NPGSQL_DB_TYPES = {
  int2: 18, int4: 9, int8: 1, float4: 17, float8: 8, numeric: 13, money: 12, text: 19, xml: 28, varchar: 22, bpchar: 6,
  name: 32, refcursor: 23, jsonb: 36, json: 35, jsonpath: 57, timestamp: 21, timestamptz: 26, date: 7, time: 20,
  timetz: 31, interval: 30, cidr: 44, inet: 24, macaddr: 34, macaddr8: 54, tsquery: 46, tsvector: 45, box: 3,
  circle: 5, line: 10, lseg: 11, path: 14, point: 15, polygon: 16, oid: 41, xid: 42, xid8: 64, cid: 43, regtype: 49,
  regconfig: 56, bool: 2, bytea: 4, uuid: 27, varbit: 39, bit: 25, int4range: 1073741833, int8range: 1073741825,
  numrange: 1073741837, tsrange: 1073741845, tstzrange: 1073741850, daterange: 1073741831, int4multirange: 536870921,
  int8multirange: 536870913, nummultirange: 536870925, tsmultirange: 536870933, tstzmultirange: 536870938,
  datemultirange: 536870919, int2vector: 52, oidvector: 29, pg_lsn: 59, tid: 53, char: 38, citext: 51, cube: 63,
  lquery: 61, ltree: 60, ltxtquery: 62, hstore: 37, geometry: 50, geography: 55,
};
const NPGSQL_ARRAY = -2147483648;
const NPGSQL_UNKNOWN = 40;

/** ToNpgsqlDbType of an unqualified type name (schema is ignored, as in Npgsql); null when there is none. */
export function npgsqlDbType(typname) {
  const known = NPGSQL_DB_TYPES[typname];
  if (known !== undefined) return known;
  if (typname.includes('unknown')) return typname.startsWith('_') ? null : NPGSQL_UNKNOWN;
  if (typname.startsWith('_')) {
    const element = npgsqlDbType(typname.slice(1));
    return element == null ? null : element | NPGSQL_ARRAY;
  }
  return null;
}

/**
 * The CLR type of the default type info Npgsql has for a type (Type.FullName), or null when it has none
 * (composites and user-defined ranges without mappings, arrays of domains, domains of domains, unknown base types).
 */
function clrType(t) {
  const m = typeMappings();
  switch (t.kind) {
    case 'b':
    case 'p':
      return (t.ns === 'pg_catalog' ? m.pg_catalog[String(t.oid)] : m.extensions[t.typname]) ?? null;
    case 'e':
      return 'System.String';
    case 'a': {
      if (t.ns === 'pg_catalog') return m.pg_catalog[String(t.oid)] ?? null;
      if (t.element.kind === 'd') return null;
      const e = clrType(t.element);
      return e == null ? null : e + '[]';
    }
    case 'r':
    case 'm':
      return t.ns === 'pg_catalog' ? m.pg_catalog[String(t.oid)] ?? null : null;
    case 'd':
      // GetRepresentationalType: the domain's base type (one level; a domain of a domain is not resolved)
      return t.element.kind === 'd' ? null : clrType(t.element);
    default:
      return null; // composites
  }
}

/** { dataType, providerDbType } of a row, or null when Npgsql lists no row for the type. */
function mapping(t) {
  const dataType = clrType(t);
  if (dataType == null) return null;
  // ProviderDbType: of the representational type for a domain, else of the type itself
  return { dataType, providerDbType: npgsqlDbType(t.kind === 'd' ? t.element.typname : t.typname) };
}

const COLUMNS = [
  ['TypeName', 'System.String'], ['ColumnSize', 'System.Int64'], ['CreateFormat', 'System.String'],
  ['CreateParameters', 'System.String'], ['DataType', 'System.String'], ['IsAutoIncrementable', 'System.Boolean'],
  ['IsBestMatch', 'System.Boolean'], ['IsCaseSensitive', 'System.Boolean'], ['IsConcurrencyType', 'System.Boolean'],
  ['IsFixedLength', 'System.Boolean'], ['IsFixedPrecisionAndScale', 'System.Boolean'], ['IsLiteralSupported', 'System.Boolean'],
  ['IsLong', 'System.Boolean'], ['IsNullable', 'System.Boolean'], ['IsSearchable', 'System.Boolean'],
  ['IsSearchableWithLike', 'System.Boolean'], ['IsUnsigned', 'System.Boolean'], ['LiteralPrefix', 'System.String'],
  ['LiteralSuffix', 'System.String'], ['MaximumScale', 'System.Int16'], ['MinimumScale', 'System.Int16'],
  ['NativeDataType', 'System.String'], ['ProviderDbType', 'System.Int32'], ['OID', 'System.UInt32'],
];

/** PopulateDefaultDataTypeInfo. */
function defaultRow(t) {
  return {
    TypeName: t.display,
    ColumnSize: null,
    CreateFormat: t.display.toUpperCase(),
    CreateParameters: '',
    DataType: null,
    IsAutoIncrementable: false,
    IsBestMatch: true,
    IsCaseSensitive: true,
    IsConcurrencyType: false,
    IsFixedLength: false,
    IsFixedPrecisionAndScale: false,
    IsLiteralSupported: false,
    IsLong: false,
    IsNullable: true,
    IsSearchable: true,
    IsSearchableWithLike: false,
    IsUnsigned: null,
    LiteralPrefix: null,
    LiteralSuffix: null,
    MaximumScale: null,
    MinimumScale: null,
    NativeDataType: null,
    ProviderDbType: null,
    OID: t.oid,
  };
}

/** PopulateHardcodedDataTypeInfo (by PostgresType.Name). */
function hardcoded(row, t) {
  const text = () => {
    row.CreateFormat += '({0})';
    row.CreateParameters = 'size';
    row.IsSearchableWithLike = true;
    row.IsLiteralSupported = true;
    row.LiteralPrefix = "'";
    row.LiteralSuffix = "'";
  };
  switch (t.name) {
    case 'numeric':
      row.CreateFormat += '({0},{1})';
      row.CreateParameters = 'precision, scale';
      row.MaximumScale = 16383;
      row.MinimumScale = 16383;
      row.IsUnsigned = false;
      return;
    case 'integer':
    case 'real':
    case 'money':
    case 'bigint':
    case 'smallint':
    case 'double precision':
      row.IsUnsigned = false;
      return;
    case 'regtype':
    case 'oid':
    case 'cid':
    case 'regconfig':
      row.IsUnsigned = true;
      return;
    case 'xid':
      row.IsUnsigned = true;
      row.IsConcurrencyType = true;
      return;
    case 'varchar':
    case 'char':
      row.DataType = 'String';
      row.IsBestMatch = false;
      text();
      return;
    case 'text':
      text();
      return;
    case 'bytea':
      row.IsLong = true;
      return;
    case 'citext':
      row.IsCaseSensitive = false;
      return;
    default:
      return;
  }
}

/** The DataTypes table (NpgsqlSchema.GetDataTypes) of the types loaded by loadNpgsqlTypes. */
export function npgsqlDataTypes(types) {
  const rows = [];
  const add = (row, m) => {
    row.DataType = m.dataType;
    row.ProviderDbType = m.providerDbType;
    rows.push(row);
  };
  const of = (...kinds) => types.filter((t) => kinds.includes(t.kind));

  // base types (with the special pseudo-types), enums, composites
  for (const t of [...of('b', 'p'), ...of('e'), ...of('c')]) {
    const m = mapping(t);
    if (!m) continue;
    const row = defaultRow(t);
    hardcoded(row, t);
    add(row, m);
  }
  for (const t of of('a')) {
    const m = mapping(t);
    if (!m) continue;
    const row = defaultRow(t.element);
    hardcoded(row, t.element);
    row.TypeName = t.display;
    row.OID = t.oid;
    row.CreateFormat += '[]';
    add(row, m);
  }
  for (const t of of('r')) {
    const m = mapping(t);
    if (!m) continue;
    const row = defaultRow(t.element);
    hardcoded(row, t.element);
    row.TypeName = t.display;
    row.OID = t.oid;
    row.CreateFormat = t.display.toUpperCase();
    add(row, m);
  }
  for (const t of of('m')) {
    const m = mapping(t);
    if (!m) continue;
    const subtype = t.element.element;
    const row = defaultRow(subtype);
    hardcoded(row, subtype);
    row.TypeName = t.display;
    row.OID = t.oid;
    row.CreateFormat = t.display.toUpperCase();
    add(row, m);
  }
  for (const t of of('d')) {
    const m = mapping(t);
    if (!m) continue;
    const representational = t.element;
    const row = defaultRow(representational);
    hardcoded(row, representational);
    row.TypeName = t.display;
    row.OID = t.oid;
    row.IsBestMatch = false;
    add(row, m);
  }

  const cell = (v, type) => {
    if (v === null || v === undefined) return NULL;
    switch (type) {
      case 'System.String':
        return V.string(v);
      case 'System.Boolean':
        return V.bool(v);
      case 'System.Int16':
        return V.int16(v);
      case 'System.Int32':
        return V.int32(v);
      case 'System.Int64':
        return V.int64(BigInt(v));
      case 'System.UInt32':
        return V.uint32(v);
      default:
        return V.string(String(v));
    }
  };
  return {
    name: 'DataTypes',
    columns: COLUMNS.map(([name, type]) => ({ name, type })),
    rows: rows.map((r) => COLUMNS.map(([name, type]) => cell(r[name], type))),
  };
}
