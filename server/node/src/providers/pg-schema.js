// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Schema information for PostgreSQL, as Npgsql 11 produces it:
// - GetColumnSchema/GetSchemaTable (DbColumnSchemaGenerator): facets from the RowDescription, plus, with
//   CommandBehavior.KeyInfo, a catalog query that Npgsql runs on a second connection (the first one is busy with
//   the reader);
// - GetSchema: the collections of NpgsqlSchema (the same SQL); DataTypes from the database's types as Npgsql loads
//   them (pg-datatypes.js); the static ReservedWords / DataSourceInformation tables (captured from Npgsql 11 in data/).

import fs from 'node:fs';
import pg from 'pg';
import { argumentOutOfRange, argumentError, dbError } from '../errors.js';
import { V, NULL, Tag } from '../protocol/values.js';
import { CommandBehavior } from '../protocol/constants.js';
import { describeColumn } from './pg-types.js';
import { npgsqlDataTypes } from './pg-datatypes.js';

const dataFile = (name) => JSON.parse(fs.readFileSync(new URL(`./data/${name}`, import.meta.url), 'utf8'));
let staticTables = null;
function statics() {
  staticTables ??= {
    ReservedWords: dataFile('npgsql-reservedwords.json'),
    DataSourceInformation: dataFile('npgsql-datasourceinformation.json'),
  };
  return staticTables;
}

/** NpgsqlDbType values (Npgsql's ProviderType), by PostgreSQL type name. */
const NPGSQL_DB_TYPE = {
  int8: 1, bool: 2, box: 3, bytea: 4, circle: 5, bpchar: 6, date: 7, float8: 8, int4: 9, line: 10, lseg: 11,
  money: 12, numeric: 13, path: 14, point: 15, polygon: 16, float4: 17, int2: 18, text: 19, time: 20, timestamp: 21,
  varchar: 22, refcursor: 23, inet: 24, bit: 25, timestamptz: 26, uuid: 27, xml: 28, oidvector: 29, interval: 30,
  timetz: 31, name: 32, macaddr: 34, json: 35, jsonb: 36, hstore: 37, char: 38, varbit: 39, unknown: 40, oid: 41,
  xid: 42, cid: 43, cidr: 44, tsvector: 45, tsquery: 46, regtype: 49, citext: 51, int2vector: 52, tid: 53,
  macaddr8: 54, regconfig: 56, jsonpath: 57, pg_lsn: 59, xid8: 64,
};
const NPGSQL_ARRAY = -2147483648;

function providerType(catalog, oid) {
  const t = catalog.get(oid);
  if (!t) return 40;
  if (t.elementOid) {
    const e = catalog.get(t.elementOid);
    const v = e ? NPGSQL_DB_TYPE[e.name] : undefined;
    return v === undefined ? 40 : (NPGSQL_ARRAY | v);
  }
  return NPGSQL_DB_TYPE[t.name] ?? 40;
}

/** PostgresType.GetFacets(typeModifier). */
function facets(catalog, oid, typmod) {
  const t = catalog.get(oid);
  if (!t || typmod === -1) return {};
  switch (t.name) {
    case 'bpchar':
    case 'varchar':
      return { size: typmod - 4 };
    case 'numeric':
      return { precision: ((typmod - 4) >> 16) & 0xffff, scale: (typmod - 4) & 0xffff };
    case 'timestamp':
    case 'timestamptz':
    case 'time':
    case 'timetz':
      return { precision: typmod };
    case 'interval':
      return (typmod & 0xffff) === 0xffff ? {} : { precision: typmod & 0xffff };
    case 'bit':
    case 'varbit':
      return { size: typmod };
    default:
      return {};
  }
}

function postConfig(conn, col, oid, typmod) {
  const catalog = conn.catalog;
  const field = describeColumn(catalog, { name: col.ColumnName ?? '', typeOid: oid, typmod: -1 });
  col.ProviderType = providerType(catalog, oid);
  if (catalog.get(oid)) {
    col.DataType = field.fieldType === 'System.Object' ? null : field.fieldType;
    col.IsLong = catalog.get(oid).name === 'bytea';
  }
  const f = facets(catalog, oid, typmod);
  if (f.size != null) col.ColumnSize = f.size;
  if (f.precision != null) col.NumericPrecision = f.precision;
  if (f.scale != null) col.NumericScale = f.scale;
}

function nonColumnField(conn, field) {
  const col = {
    BaseCatalogName: conn.database,
    BaseServerName: conn.target.connection.host,
    IsReadOnly: true,
    DataTypeName: conn.catalog.get(field.typeOid)?.display ?? '-.-',
    IsIdentity: false,
    IsExpression: false,
    IsHidden: false,
    IsLong: false,
  };
  postConfig(conn, col, field.typeOid, field.typmod);
  return col;
}

function columnsQuery(serverVersionNum, filter) {
  const v = serverVersionNum;
  return `SELECT
    typ.oid AS typoid, nspname, relname, attname, attrelid, attnum, attnotnull,
    ${v >= 100000 ? "attidentity != ''" : 'FALSE'} AS isidentity,
    CASE WHEN typ.typtype = 'd' THEN typ.typtypmod ELSE atttypmod END AS typmod,
    CASE WHEN atthasdef THEN (SELECT pg_get_expr(adbin, cls.oid) FROM pg_attrdef WHERE adrelid = cls.oid AND adnum = attr.attnum) ELSE NULL END AS default,
    ((cls.relkind = ANY (ARRAY['r'::"char", 'p'::"char"]))
        OR ((cls.relkind = ANY (ARRAY['v'::"char", 'f'::"char"]))
        AND pg_column_is_updatable((cls.oid)::regclass, attr.attnum, false)))
        ${v >= 100000 ? "AND attr.attidentity NOT IN ('a')" : ''}
        AS is_updatable,
    EXISTS (
        SELECT * FROM pg_index
        WHERE pg_index.indrelid = cls.oid AND
            pg_index.indisprimary AND
            attnum = ANY (indkey)
    ) AS isprimarykey,
    EXISTS (
        SELECT * FROM pg_index
        WHERE pg_index.indrelid = cls.oid AND
            pg_index.indisunique AND
            pg_index.${v >= 110000 ? 'indnkeyatts' : 'indnatts'} = 1 AND
            attnum = pg_index.indkey[0]
    ) AS isunique
FROM pg_attribute AS attr
JOIN pg_type AS typ ON attr.atttypid = typ.oid
JOIN pg_class AS cls ON cls.oid = attr.attrelid
JOIN pg_namespace AS ns ON ns.oid = cls.relnamespace
WHERE
    atttypid <> 0 AND
    relkind IN ('r', 'v', 'm', 'p') AND
    NOT attisdropped AND
    nspname NOT IN ('pg_catalog', 'information_schema') AND
    attnum > 0 AND
    (${filter})
ORDER BY attnum`;
}

/** Runs a query on a separate connection (as Npgsql does for KeyInfo metadata); values as text. */
async function queryOnSecondConnection(conn, sql) {
  const client = new pg.Client(conn.clientConfig(conn.database));
  client.on('error', () => {});
  await client.connect();
  try {
    const res = await client.query({ text: sql, rowMode: 'array', types: { getTypeParser: () => (v) => v } });
    return res.rows;
  } finally {
    await client.end().catch(() => {});
  }
}

/** NpgsqlDbColumn list for the reader's current result (DbColumnSchemaGenerator.GetColumnSchema). */
async function columnSchema(conn, reader) {
  const rd = reader.columns ?? [];
  const result = new Array(rd.length).fill(null);
  if (reader.cmd.behavior & CommandBehavior.KeyInfo) {
    const filter = rd.filter((f) => f.tableOid !== 0).map((f) => `(attr.attrelid=${f.tableOid} AND attr.attnum=${f.columnAttr})`).join(' OR ');
    if (filter) {
      const versionNum = parseInt(conn.params.server_version_num ?? '0', 10) || versionNumber(conn.serverVersion);
      let rows;
      try {
        rows = await queryOnSecondConnection(conn, columnsQuery(versionNum, filter));
      } catch (e) {
        throw dbError({ message: e.message, exceptionType: 'Npgsql.NpgsqlException' });
      }
      for (const r of rows) {
        const [typoid, nspname, relname, attname, attrelid, attnum, attnotnull, isidentity, typmod, def, isUpdatable, isPk, isUnique] = r;
        const col = {
          AllowDBNull: attnotnull !== 't',
          BaseCatalogName: conn.database,
          BaseSchemaName: nspname,
          BaseServerName: conn.target.connection.host,
          BaseTableName: relname,
          BaseColumnName: attname,
          IsKey: isPk === 't',
          IsReadOnly: isUpdatable !== 't',
          IsUnique: isUnique === 't',
          IsIdentity: isidentity === 't',
          IsExpression: false,
          IsHidden: false,
          IsLong: false,
        };
        const oid = Number(typoid);
        col.DataTypeName = conn.catalog.get(oid)?.display ?? '-.-';
        col.IsAutoIncrement = isidentity === 't' || (def != null && def.startsWith('nextval('));
        postConfig(conn, col, oid, Number(typmod));
        // every result column reading this table column gets the definition (e.g. "code" and "code AS alias")
        rd.forEach((f, ordinal) => {
          if (f.tableOid === Number(attrelid) && f.columnAttr === Number(attnum) && !result[ordinal]) {
            result[ordinal] = { ...col, ColumnOrdinal: ordinal };
          }
        });
      }
    }
  }
  for (let i = 0; i < rd.length; i++) {
    let col = result[i];
    if (!col) {
      col = nonColumnField(conn, rd[i]);
      col.ColumnOrdinal = i;
      result[i] = col;
    }
    col.ColumnName = rd[i].name;
    col.IsAliased = col.BaseColumnName == null ? null : col.BaseColumnName !== col.ColumnName;
  }
  return result;
}

function versionNumber(v) {
  const m = /^(\d+)(?:\.(\d+))?/.exec(v ?? '');
  if (!m) return 0;
  return parseInt(m[1], 10) * 10000 + (parseInt(m[2] ?? '0', 10));
}

export async function pgColumnSchema(conn, reader) {
  return columnSchema(conn, reader);
}

const SCHEMA_COLUMNS = [
  ['ColumnName', 'System.String'], ['ColumnOrdinal', 'System.Int32'], ['ColumnSize', 'System.Int32'],
  ['NumericPrecision', 'System.Int32'], ['NumericScale', 'System.Int32'], ['IsUnique', 'System.Boolean'],
  ['IsKey', 'System.Boolean'], ['BaseServerName', 'System.String'], ['BaseCatalogName', 'System.String'],
  ['BaseColumnName', 'System.String'], ['BaseSchemaName', 'System.String'], ['BaseTableName', 'System.String'],
  ['DataType', 'System.Type'], ['AllowDBNull', 'System.Boolean'], ['ProviderType', 'System.Int32'],
  ['IsAliased', 'System.Boolean'], ['IsExpression', 'System.Boolean'], ['IsIdentity', 'System.Boolean'],
  ['IsAutoIncrement', 'System.Boolean'], ['IsRowVersion', 'System.Boolean'], ['IsHidden', 'System.Boolean'],
  ['IsLong', 'System.Boolean'], ['IsReadOnly', 'System.Boolean'], ['ProviderSpecificDataType', 'System.Type'],
  ['DataTypeName', 'System.String'],
];

const str = (s) => (s == null ? NULL : V.string(s));

export async function pgSchemaTable(conn, reader) {
  if (!reader.columns || reader.fields.length === 0) return null;
  const cols = await columnSchema(conn, reader);
  return {
    name: 'SchemaTable',
    columns: SCHEMA_COLUMNS.map(([name, type]) => ({ name, type })),
    rows: cols.map((c) => [
      V.string(c.ColumnName),
      V.int32(c.ColumnOrdinal ?? -1),
      V.int32(c.ColumnSize ?? -1),
      V.int32(c.NumericPrecision ?? 0),
      V.int32(c.NumericScale ?? 0),
      V.bool(c.IsUnique === true),
      V.bool(c.IsKey === true),
      V.string(''),
      str(c.BaseCatalogName),
      str(c.BaseColumnName),
      str(c.BaseSchemaName),
      str(c.BaseTableName),
      c.DataType ? V.typeRef(c.DataType) : NULL,
      c.AllowDBNull == null ? NULL : V.bool(c.AllowDBNull),
      V.int32(c.ProviderType ?? 40),
      V.bool(c.IsAliased === true),
      V.bool(c.IsExpression === true),
      V.bool(c.IsIdentity === true),
      V.bool(c.IsAutoIncrement === true),
      V.bool(false),
      V.bool(c.IsHidden === true),
      V.bool(c.IsLong === true),
      V.bool(c.IsReadOnly === true),
      NULL,
      str(c.DataTypeName),
    ]),
  };
}

// ---------------------------------------------------------------------------------------------- GetSchema

const COLLECTIONS = [
  ['MetaDataCollections', 0, 0], ['DataSourceInformation', 0, 0], ['Restrictions', 0, 0], ['DataTypes', 0, 0],
  ['Databases', 1, 1], ['Tables', 4, 3], ['Columns', 4, 4], ['Views', 3, 3], ['Users', 1, 1], ['Indexes', 4, 4],
  ['IndexColumns', 5, 5],
];

const RESTRICTIONS = [
  ['Database', 'Name', 'Name', 1],
  ['Tables', 'Catalog', 'table_catalog', 1], ['Tables', 'Schema', 'schema_catalog', 2], ['Tables', 'Table', 'table_name', 3], ['Tables', 'TableType', 'table_type', 4],
  ['Columns', 'Catalog', 'table_catalog', 1], ['Columns', 'Schema', 'table_schema', 2], ['Columns', 'TableName', 'table_name', 3], ['Columns', 'Column', 'column_name', 4],
  ['Views', 'Catalog', 'table_catalog', 1], ['Views', 'Schema', 'table_schema', 2], ['Views', 'Table', 'table_name', 3],
  ['Users', 'User', 'user_name', 1],
  ['Indexes', 'Catalog', 'table_catalog', 1], ['Indexes', 'Schema', 'table_schema', 2], ['Indexes', 'Table', 'table_name', 3], ['Indexes', 'Index', 'index_name', 4],
  ['IndexColumns', 'Catalog', 'table_catalog', 1], ['IndexColumns', 'Schema', 'table_schema', 2], ['IndexColumns', 'Table', 'table_name', 3], ['IndexColumns', 'Index', 'index_name', 4], ['IndexColumns', 'Column', 'column_name', 5],
];

const QUERIES = {
  Databases: {
    sql: `SELECT d.datname, u.usename, pg_catalog.pg_encoding_to_char(d.encoding)
FROM pg_catalog.pg_database d
LEFT JOIN pg_catalog.pg_user u ON d.datdba = u.usesysid`,
    where: true,
    restrict: ['datname'],
    columns: [['database_name', 'System.String'], ['owner', 'System.String'], ['encoding', 'System.String']],
  },
  Tables: {
    sql: `SELECT table_catalog, table_schema, table_name, table_type
FROM information_schema.tables
WHERE
    table_type IN ('BASE TABLE', 'FOREIGN', 'FOREIGN TABLE') AND
    table_schema NOT IN ('pg_catalog', 'information_schema')`,
    restrict: ['table_catalog', 'table_schema', 'table_name', 'table_type'],
    columns: [['table_catalog', 'System.String'], ['table_schema', 'System.String'], ['table_name', 'System.String'], ['table_type', 'System.String']],
  },
  Columns: {
    sql: `SELECT
    table_catalog,
    table_schema,
    table_name,
    column_name,
    ordinal_position,
    column_default,
    is_nullable,
    CASE WHEN udt_schema is NULL THEN udt_name ELSE format_type(typ.oid, NULL) END AS data_type,
    character_maximum_length,
    character_octet_length,
    numeric_precision,
    numeric_precision_radix,
    numeric_scale,
    datetime_precision,
    character_set_catalog,
    character_set_schema,
    character_set_name,
    collation_catalog
FROM information_schema.columns
JOIN pg_namespace AS ns ON ns.nspname = udt_schema
JOIN pg_type AS typ ON typnamespace = ns.oid AND typname = udt_name`,
    where: true,
    restrict: ['table_catalog', 'table_schema', 'table_name', 'column_name'],
    columns: [
      ['table_catalog', 'System.String'], ['table_schema', 'System.String'], ['table_name', 'System.String'], ['column_name', 'System.String'],
      ['ordinal_position', 'System.Int32'], ['column_default', 'System.String'], ['is_nullable', 'System.String'], ['data_type', 'System.String'],
      ['character_maximum_length', 'System.Int32'], ['character_octet_length', 'System.Int32'], ['numeric_precision', 'System.Int32'],
      ['numeric_precision_radix', 'System.Int32'], ['numeric_scale', 'System.Int32'], ['datetime_precision', 'System.Int32'],
      ['character_set_catalog', 'System.String'], ['character_set_schema', 'System.String'], ['character_set_name', 'System.String'],
      ['collation_catalog', 'System.String'],
    ],
  },
  Views: {
    sql: `SELECT table_catalog, table_schema, table_name, check_option, is_updatable
FROM information_schema.views
WHERE table_schema NOT IN ('pg_catalog', 'information_schema')`,
    restrict: ['table_catalog', 'table_schema', 'table_name'],
    columns: [['table_catalog', 'System.String'], ['table_schema', 'System.String'], ['table_name', 'System.String'], ['check_option', 'System.String'], ['is_updatable', 'System.String']],
  },
  Users: {
    sql: 'SELECT usename, usesysid FROM pg_catalog.pg_user',
    where: true,
    restrict: ['usename'],
    columns: [['user_name', 'System.String'], ['user_sysid', 'System.UInt32']],
  },
  Indexes: {
    sql: `SELECT current_database(),
    n.nspname,
    t.relname,
    i.relname,
    ''
FROM
    pg_catalog.pg_class i
    JOIN pg_catalog.pg_index ix ON ix.indexrelid = i.oid
    JOIN pg_catalog.pg_class t ON ix.indrelid = t.oid
    LEFT JOIN pg_catalog.pg_user u ON u.usesysid = i.relowner
    LEFT JOIN pg_catalog.pg_namespace n ON n.oid = i.relnamespace
WHERE
    i.relkind = 'i' AND
    n.nspname NOT IN ('pg_catalog', 'pg_toast') AND
    t.relkind = 'r'`,
    restrict: ['current_database()', 'n.nspname', 't.relname', 'i.relname'],
    columns: [['table_catalog', 'System.String'], ['table_schema', 'System.String'], ['table_name', 'System.String'], ['index_name', 'System.String'], ['type_desc', 'System.String']],
  },
  IndexColumns: {
    sql: `SELECT
    current_database(),
    t_ns.nspname,
    ix_cls.relname,
    current_database(),
    ix_ns.nspname,
    t.relname,
    a.attname,
    ix_cls.relname
FROM
    pg_class t
    JOIN pg_index ix ON t.oid = ix.indrelid
    JOIN pg_class ix_cls ON ix.indexrelid = ix_cls.oid
    JOIN pg_attribute a ON t.oid = a.attrelid
    LEFT JOIN pg_namespace t_ns ON t.relnamespace = t_ns.oid
    LEFT JOIN pg_namespace ix_ns ON ix_cls.relnamespace = ix_ns.oid
WHERE
    ix_cls.relkind = 'i' AND
    t_ns.nspname NOT IN ('pg_catalog', 'pg_toast') AND
    a.attnum = ANY(ix.indkey) AND
    t.relkind = 'r'`,
    restrict: ['current_database()', 't_ns.nspname', 't.relname', 'ix_cls.relname', 'a.attname'],
    columns: [
      ['constraint_catalog', 'System.String'], ['constraint_schema', 'System.String'], ['constraint_name', 'System.String'],
      ['table_catalog', 'System.String'], ['table_schema', 'System.String'], ['table_name', 'System.String'],
      ['column_name', 'System.String'], ['index_name', 'System.String'],
    ],
  },
};

function literal(s) {
  return "'" + String(s).replaceAll("'", "''") + "'";
}

function convertCell(text, type) {
  if (text == null) return NULL;
  switch (type) {
    case 'System.Int32':
      return V.int32(parseInt(text, 10));
    case 'System.UInt32':
      return V.uint32(Number(text));
    default:
      return V.string(text);
  }
}

function staticTable(name, data, overrides = {}) {
  return {
    name,
    columns: data.columns.map(([n, t]) => ({ name: n, type: t })),
    rows: data.rows.map((r) => r.map((v, i) => staticCell(v, data.columns[i][1], overrides[data.columns[i][0]]))),
  };
}

function staticCell(v, type, override) {
  if (override !== undefined) v = override;
  if (v == null) return NULL;
  switch (type) {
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
    case 'System.String':
      return V.string(String(v));
    default:
      return typeof v === 'number' ? V.int32(v) : V.string(String(v));
  }
}

export async function pgGetSchema(conn, collection, restrictions) {
  const name = collection ?? 'MetaDataCollections';
  const key = Object.keys(QUERIES).concat(['MetaDataCollections', 'Restrictions', 'DataTypes', 'ReservedWords', 'DataSourceInformation'])
    .find((k) => k.toLowerCase() === name.toLowerCase());
  if (!key) throw argumentOutOfRange(`Unknown collection name: ${name}`);
  switch (key) {
    case 'MetaDataCollections':
      return {
        name: 'MetaDataCollections',
        columns: [{ name: 'CollectionName', type: 'System.String' }, { name: 'NumberOfRestrictions', type: 'System.Int32' }, { name: 'NumberOfIdentifierParts', type: 'System.Int32' }],
        rows: COLLECTIONS.map(([n, r, p]) => [V.string(n), V.int32(r), V.int32(p)]),
      };
    case 'Restrictions':
      return {
        name: 'Restrictions',
        columns: [{ name: 'CollectionName', type: 'System.String' }, { name: 'RestrictionName', type: 'System.String' }, { name: 'RestrictionDefault', type: 'System.String' }, { name: 'RestrictionNumber', type: 'System.Int32' }],
        rows: RESTRICTIONS.map(([c, n, d, num]) => [V.string(c), V.string(n), V.string(d), V.int32(num)]),
      };
    case 'DataTypes':
      return npgsqlDataTypes(conn.catalog.npgsqlTypes ?? []);
    case 'ReservedWords':
      return staticTable('ReservedWords', statics().ReservedWords);
    case 'DataSourceInformation': {
      const version = /^\d+(\.\d+)*/.exec(conn.serverVersion)?.[0] ?? conn.serverVersion;
      return staticTable('DataSourceInformation', statics().DataSourceInformation, {
        DataSourceProductVersion: version,
        DataSourceProductVersionNormalized: version,
      });
    }
    default: {
      const q = QUERIES[key];
      let sql = q.sql;
      let first = !!q.where;
      (restrictions ?? []).forEach((r, i) => {
        if (r == null || i >= q.restrict.length) return;
        sql += (first ? ' WHERE ' : ' AND ') + `${q.restrict[i]} = ${literal(r)}`;
        first = false;
      });
      if (restrictions && restrictions.length > q.restrict.length) {
        throw argumentError(`More restrictions were provided than the requested schema ('${key}') supports.`);
      }
      const rows = await conn.simpleQuery(sql);
      return {
        name: key,
        columns: q.columns.map(([n, t]) => ({ name: n, type: t })),
        rows: rows.map((r) => q.columns.map(([, t], i) => convertCell(r[i], t))),
      };
    }
  }
}

export { Tag };
