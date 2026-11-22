// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Schema information for MySQL / MariaDB, as MySqlConnector 3 produces it:
// - GetColumnSchema / GetSchemaTable: from the column definitions of the result (flags, lengths, decimals);
// - GetSchema: the collections of MySqlConnector's SchemaProvider (SELECTs over INFORMATION_SCHEMA with fixed
//   column definitions) and its static tables, captured from MySqlConnector 3 in data/mysqlconnector-schema.json.

import fs from 'node:fs';
import { argumentError } from '../errors.js';
import { V, NULL, parseDecimal, dayNumber, TICKS_PER_DAY } from '../protocol/values.js';

let defs = null;
const definitions = () => (defs ??= JSON.parse(fs.readFileSync(new URL('./data/mysqlconnector-schema.json', import.meta.url), 'utf8')));

const NOT_NULL = 0x1;
const PRI_KEY = 0x2;
const UNIQUE_KEY = 0x4;
const BLOB_FLAG = 0x10;
const UNSIGNED = 0x20;
const AUTO_INCREMENT = 0x200;

/** MySqlDbType values. */
const DB = {
  Decimal: 0, Byte: 1, Int16: 2, Int32: 3, Float: 4, Double: 5, Null: 6, Timestamp: 7, Int64: 8, Int24: 9, Date: 10,
  Time: 11, DateTime: 12, Year: 13, Newdate: 14, VarString: 15, Bit: 16, JSON: 245, NewDecimal: 246, Enum: 247,
  Set: 248, TinyBlob: 249, MediumBlob: 250, LongBlob: 251, Blob: 252, VarChar: 253, String: 254, Geometry: 255,
  UByte: 501, UInt16: 502, UInt32: 503, UInt64: 508, UInt24: 509, Binary: 600, VarBinary: 601, TinyText: 749,
  MediumText: 750, LongText: 751, Text: 752, Guid: 800, Bool: -1,
};

function mySqlDbType(col, field, maxBytes) {
  const unsigned = (col.flags & UNSIGNED) !== 0;
  const binary = col.charset === 63;
  switch (col.type) {
    case 1:
      return unsigned ? DB.UByte : field.dataTypeName === 'BOOL' ? DB.Bool : DB.Byte;
    case 2:
      return unsigned ? DB.UInt16 : DB.Int16;
    case 9:
      return unsigned ? DB.UInt24 : DB.Int24;
    case 3:
      return unsigned ? DB.UInt32 : DB.Int32;
    case 8:
      return unsigned ? DB.UInt64 : DB.Int64;
    case 16:
      return DB.Bit;
    case 4:
      return DB.Float;
    case 5:
      return DB.Double;
    case 0:
      return DB.Decimal;
    case 246:
      return DB.NewDecimal;
    case 6:
      return DB.Null;
    case 10:
    case 14:
      return DB.Date;
    case 12:
      return DB.DateTime;
    case 7:
      return DB.Timestamp;
    case 11:
      return DB.Time;
    case 13:
      return DB.Year;
    case 245:
      return DB.JSON;
    case 255:
      return DB.Geometry;
    case 247:
      return DB.Enum;
    case 248:
      return DB.Set;
    case 254:
      if (field.dataTypeName === 'ENUM') return DB.Enum;
      if (field.dataTypeName === 'SET') return DB.Set;
      if (field.fieldType === 'System.Guid') return DB.Guid;
      return binary ? DB.Binary : DB.String;
    case 15:
    case 253:
      return binary ? DB.VarBinary : DB.VarChar;
    case 249:
    case 250:
    case 251:
    case 252: {
      const len = binary ? col.length : col.length / (maxBytes(col.charset) || 1);
      if (len <= 255) return binary ? DB.TinyBlob : DB.TinyText;
      if (len <= 65535) return binary ? DB.Blob : DB.Text;
      if (len <= 16777215) return binary ? DB.MediumBlob : DB.MediumText;
      return binary ? DB.LongBlob : DB.LongText;
    }
    default:
      return DB.VarChar;
  }
}

/** MySqlDbColumn for each result column. */
function columns(conn, reader) {
  return (reader.columns ?? []).map((col, i) => {
    const field = reader.fields[i];
    const type = field.fieldType;
    const columnSize = type === 'System.String' || type === 'System.Guid' ? Math.floor(col.length / (conn.maxBytes(col.charset) || 1)) : col.length;
    let precision = null;
    if (col.type === 0 || col.type === 246) {
      precision = col.length;
      if ((col.flags & UNSIGNED) === 0) precision--;
      if (col.decimals > 0) precision--;
    }
    const providerType = mySqlDbType(col, field, conn.maxBytes);
    return {
      AllowDBNull: (col.flags & NOT_NULL) === 0,
      BaseCatalogName: null,
      BaseColumnName: col.orgName,
      BaseSchemaName: col.schema,
      BaseTableName: col.orgTable,
      ColumnName: col.name,
      ColumnOrdinal: i,
      ColumnSize: Math.min(columnSize, 0x7fffffff),
      DataType: type === 'System.Object' ? 'System.Object' : type,
      DataTypeName: field.dataTypeName,
      IsAliased: col.orgName !== col.name,
      IsAutoIncrement: (col.flags & AUTO_INCREMENT) !== 0,
      IsExpression: false,
      IsHidden: false,
      IsKey: (col.flags & PRI_KEY) !== 0,
      IsLong: col.length > 255 && ((col.flags & BLOB_FLAG) !== 0 || (col.type >= 249 && col.type <= 252)),
      IsReadOnly: false,
      IsUnique: (col.flags & UNIQUE_KEY) !== 0,
      NumericPrecision: precision,
      NumericScale: col.decimals,
      ProviderType: providerType,
    };
  });
}

export async function mysqlColumnSchema(conn, reader) {
  return columns(conn, reader).map((c) => {
    const { ProviderType, ...rest } = c;
    return rest;
  });
}

const SCHEMA_COLUMNS = [
  ['ColumnName', 'System.String'], ['ColumnOrdinal', 'System.Int32'], ['ColumnSize', 'System.Int32'],
  ['NumericPrecision', 'System.Int32'], ['NumericScale', 'System.Int32'], ['IsUnique', 'System.Boolean'],
  ['IsKey', 'System.Boolean'], ['BaseCatalogName', 'System.String'], ['BaseColumnName', 'System.String'],
  ['BaseSchemaName', 'System.String'], ['BaseTableName', 'System.String'], ['DataType', 'System.Type'],
  ['AllowDBNull', 'System.Boolean'], ['ProviderType', 'System.Int32'], ['IsAliased', 'System.Boolean'],
  ['IsExpression', 'System.Boolean'], ['IsIdentity', 'System.Boolean'], ['IsAutoIncrement', 'System.Boolean'],
  ['IsRowVersion', 'System.Boolean'], ['IsHidden', 'System.Boolean'], ['IsLong', 'System.Boolean'],
  ['IsReadOnly', 'System.Boolean'],
];

const str = (s) => (s == null ? NULL : V.string(s));

export async function mysqlSchemaTable(conn, reader) {
  if (!reader.columns || reader.fields.length === 0) return null;
  return {
    name: 'SchemaTable',
    columns: SCHEMA_COLUMNS.map(([name, type]) => ({ name, type })),
    rows: columns(conn, reader).map((c) => [
      V.string(c.ColumnName),
      V.int32(c.ColumnOrdinal),
      V.int32(c.ColumnSize),
      V.int32(c.NumericPrecision ?? 0),
      V.int32(c.NumericScale),
      V.bool(false),
      V.bool(c.IsKey),
      str(c.BaseCatalogName),
      str(c.BaseColumnName),
      str(c.BaseSchemaName),
      str(c.BaseTableName),
      V.typeRef(c.DataType),
      V.bool(c.AllowDBNull),
      V.int32(c.ProviderType),
      NULL,
      NULL,
      NULL,
      V.bool(c.IsAutoIncrement),
      V.bool(false),
      NULL,
      V.bool(c.IsLong),
      V.bool(c.IsReadOnly),
    ]),
  };
}

// ---------------------------------------------------------------------------------------------- GetSchema

/** Collections backed by an INFORMATION_SCHEMA table: [table, restriction columns]. */
const INFORMATION_SCHEMA = {
  CharacterSets: ['CHARACTER_SETS', []],
  Collations: ['COLLATIONS', []],
  CollationCharacterSetApplicability: ['COLLATION_CHARACTER_SET_APPLICABILITY', []],
  Columns: ['COLUMNS', ['TABLE_CATALOG', 'TABLE_SCHEMA', 'TABLE_NAME', 'COLUMN_NAME']],
  Databases: ['SCHEMATA', []],
  Engines: ['ENGINES', []],
  KeyColumnUsage: ['KEY_COLUMN_USAGE', []],
  Parameters: ['PARAMETERS', []],
  Partitions: ['PARTITIONS', []],
  Plugins: ['PLUGINS', []],
  Procedures: ['ROUTINES', []],
  ProcessList: ['PROCESSLIST', []],
  Profiling: ['PROFILING', []],
  ReferentialConstraints: ['REFERENTIAL_CONSTRAINTS', []],
  ResourceGroups: ['RESOURCE_GROUPS', []],
  SchemaPrivileges: ['SCHEMA_PRIVILEGES', []],
  Tables: ['TABLES', ['TABLE_CATALOG', 'TABLE_SCHEMA', 'TABLE_NAME', 'TABLE_TYPE']],
  TableConstraints: ['TABLE_CONSTRAINTS', []],
  TablePrivileges: ['TABLE_PRIVILEGES', []],
  Triggers: ['TRIGGERS', []],
  UserPrivileges: ['USER_PRIVILEGES', []],
  Views: ['VIEWS', []],
};
const ROUTINE_COLUMNS = {
  Procedures: { SPECIFIC_NAME: 'SPECIFIC_NAME' },
};

function literal(s) {
  return "'" + String(s).replace(/\\/g, '\\\\').replace(/'/g, "''") + "'";
}

function cell(text, type) {
  if (text == null) return NULL;
  switch (type) {
    case 'System.Int32':
      return V.int32(parseInt(text, 10));
    case 'System.UInt32':
      return V.uint32(Number(text));
    case 'System.Int64':
      return V.int64(BigInt(text));
    case 'System.UInt64':
      return V.uint64(BigInt(text));
    case 'System.Int16':
      return V.int16(parseInt(text, 10));
    case 'System.Boolean':
      return V.bool(text === '1' || text.toLowerCase() === 'true');
    case 'System.Decimal': {
      const d = parseDecimal(text);
      return d ? V.decimal(d.unscaled, d.scale) : V.string(text);
    }
    case 'System.DateTime': {
      const m = /^(\d{4})-(\d\d)-(\d\d)(?: (\d\d):(\d\d):(\d\d))?/.exec(text);
      if (!m || m[1] === '0000') return NULL;
      let t = BigInt(dayNumber(+m[1], +m[2], +m[3])) * TICKS_PER_DAY;
      if (m[4]) t += BigInt(+m[4] * 3600 + +m[5] * 60 + +m[6]) * 10000000n;
      return V.dateTime(t, 0);
    }
    default:
      return V.string(text);
  }
}

function staticCell(v, type) {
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
    case 'System.String':
      return V.string(String(v));
    default:
      return typeof v === 'number' ? V.int32(v) : V.string(String(v));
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
  const m = /(?:5\.5\.5-)?(\d+)\.(\d+)\.(\d+)/.exec(v.startsWith('5.5.5-') ? v.slice(6) : v);
  if (!m) return v;
  return `${m[1].padStart(2, '0')}.${m[2].padStart(2, '0')}.${m[3].padStart(4, '0')}`;
}

const CUSTOM = {
  'Foreign Keys': {
    sql: `SELECT rc.constraint_catalog, rc.constraint_schema, rc.constraint_name,
	kcu.table_catalog, kcu.table_schema,
	rc.table_name, rc.match_option, rc.update_rule, rc.delete_rule,
	NULL as referenced_table_catalog, kcu.referenced_table_schema, rc.referenced_table_name
FROM INFORMATION_SCHEMA.REFERENTIAL_CONSTRAINTS rc
LEFT JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE kcu
	ON kcu.constraint_catalog = rc.constraint_catalog
	AND kcu.constraint_schema = rc.constraint_schema
	AND kcu.table_name = rc.table_name
	AND kcu.constraint_name = rc.constraint_name
WHERE kcu.ORDINAL_POSITION = 1`,
    restrict: [null, 'rc.constraint_schema', 'rc.table_name', 'rc.constraint_name'],
  },
  Indexes: {
    sql: `SELECT null AS INDEX_CATALOG, INDEX_SCHEMA,
	INDEX_NAME, TABLE_NAME,
	!NON_UNIQUE as \`UNIQUE\`,
	INDEX_NAME='PRIMARY' as \`PRIMARY\`,
	INDEX_TYPE as TYPE, COMMENT
FROM INFORMATION_SCHEMA.STATISTICS
WHERE SEQ_IN_INDEX=1`,
    restrict: [null, 'INDEX_SCHEMA', 'TABLE_NAME', 'INDEX_NAME'],
  },
  IndexColumns: {
    sql: `SELECT null AS INDEX_CATALOG, INDEX_SCHEMA,
	INDEX_NAME, TABLE_NAME,
	COLUMN_NAME,
	SEQ_IN_INDEX as \`ORDINAL_POSITION\`,
	COLLATION as SORT_ORDER
FROM INFORMATION_SCHEMA.STATISTICS
WHERE 1=1`,
    restrict: [null, 'INDEX_SCHEMA', 'TABLE_NAME', 'INDEX_NAME', 'COLUMN_NAME'],
  },
};

export async function mysqlGetSchema(conn, collection, restrictions) {
  const d = definitions();
  const name = collection ?? 'MetaDataCollections';
  const key = Object.keys(d).find((k) => k.toLowerCase() === name.toLowerCase());
  if (!key) throw argumentError(`Invalid collection name: '${name}'.`);
  const def = d[key];
  switch (key) {
    case 'MetaDataCollections':
    case 'DataTypes':
    case 'ReservedWords':
    case 'Restrictions':
      return staticTable(def);
    case 'DataSourceInformation':
      return staticTable(def, { DataSourceProductVersion: conn.serverVersion, DataSourceProductVersionNormalized: normalizedVersion(conn.serverVersion) });
    default:
      break;
  }
  const cols = def.columns;
  let sql;
  if (CUSTOM[key]) {
    const c = CUSTOM[key];
    sql = c.sql;
    (restrictions ?? []).forEach((r, i) => {
      if (r != null && c.restrict[i]) sql += `\n AND ${c.restrict[i]} LIKE ${literal(r)}`;
    });
  } else if (key === 'ProcessList') {
    sql = 'SELECT ID, USER, HOST, DB, COMMAND, TIME, STATE, INFO FROM INFORMATION_SCHEMA.PROCESSLIST;';
  } else {
    const [table, restrictCols] = INFORMATION_SCHEMA[key] ?? [key.toUpperCase(), []];
    if (restrictions && restrictions.length > restrictCols.length) {
      if (restrictCols.length === 0) throw argumentError(`restrictionValues is not supported for schema '${key}'.`);
      throw argumentError(`More than ${restrictCols.length} restrictionValues are not supported for schema '${key}'.`);
    }
    const colNames = cols.map(([n]) => ROUTINE_COLUMNS[key]?.[n] ?? n);
    sql = `SELECT ${colNames.join(', ')} FROM INFORMATION_SCHEMA.${table}`;
    const where = [];
    (restrictions ?? []).forEach((r, i) => {
      if (r != null) where.push(`${restrictCols[i]} = ${literal(r)}`);
    });
    if (where.length) sql += ' WHERE ' + where.join(' AND ');
    sql += ';';
  }
  const rows = await conn.query(sql);
  return {
    name: def.table,
    columns: cols.map(([n, t]) => ({ name: n, type: t })),
    rows: rows.map((r) => cols.map(([, t], i) => cell(r[i], t))),
  };
}
