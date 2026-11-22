// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Schema information for SQL Server, as Microsoft.Data.SqlClient 7 produces it:
// - GetSchemaTable (SqlDataReader.BuildSchemaTable) and GetColumnSchema (SqlDbColumn) from the COLMETADATA of the
//   result plus, with CommandBehavior.KeyInfo, the browse-mode TABNAME/COLINFO tokens;
// - GetSchema: SqlClient's metadata collections (its embedded SqlMetaData.xml, copied into data/, provides the SQL of
//   each collection) and the DataTypes table SqlClient builds in code (captured from SqlClient 7 in data/).

import fs from 'node:fs';
import { argumentError } from '../errors.js';
import { V, NULL, Tag } from '../protocol/values.js';
import { ExecuteMode } from '../protocol/constants.js';

const SQL_DB_TYPE = {
  bigint: 0, binary: 1, bit: 2, char: 3, datetime: 4, decimal: 5, float: 6, image: 7, int: 8, money: 9, nchar: 10,
  ntext: 11, nvarchar: 12, real: 13, uniqueidentifier: 14, smalldatetime: 15, smallint: 16, smallmoney: 17, text: 18,
  timestamp: 19, tinyint: 20, varbinary: 21, varchar: 22, sql_variant: 23, xml: 25, udt: 29, date: 31, time: 32,
  datetime2: 33, datetimeoffset: 34,
};

/** MetaType precision/scale (used when TDS does not carry them). */
const META = {
  bigint: [19, 255], datetime: [23, 3], float: [15, 255], int: [10, 255], money: [19, 255], real: [7, 255],
  smalldatetime: [16, 0], smallint: [5, 255], smallmoney: [10, 255], tinyint: [3, 255], decimal: [38, 4],
};

const PROVIDER_SPECIFIC = {
  bigint: 'System.Data.SqlTypes.SqlInt64', binary: 'System.Data.SqlTypes.SqlBinary', bit: 'System.Data.SqlTypes.SqlBoolean',
  char: 'System.Data.SqlTypes.SqlString', datetime: 'System.Data.SqlTypes.SqlDateTime', decimal: 'System.Data.SqlTypes.SqlDecimal',
  float: 'System.Data.SqlTypes.SqlDouble', image: 'System.Data.SqlTypes.SqlBinary', int: 'System.Data.SqlTypes.SqlInt32',
  money: 'System.Data.SqlTypes.SqlMoney', nchar: 'System.Data.SqlTypes.SqlString', ntext: 'System.Data.SqlTypes.SqlString',
  nvarchar: 'System.Data.SqlTypes.SqlString', real: 'System.Data.SqlTypes.SqlSingle', uniqueidentifier: 'System.Data.SqlTypes.SqlGuid',
  smalldatetime: 'System.Data.SqlTypes.SqlDateTime', smallint: 'System.Data.SqlTypes.SqlInt16', smallmoney: 'System.Data.SqlTypes.SqlMoney',
  text: 'System.Data.SqlTypes.SqlString', timestamp: 'System.Data.SqlTypes.SqlBinary', tinyint: 'System.Data.SqlTypes.SqlByte',
  varbinary: 'System.Data.SqlTypes.SqlBinary', varchar: 'System.Data.SqlTypes.SqlString', sql_variant: 'System.Object',
  xml: 'System.Data.SqlTypes.SqlXml', date: 'System.DateTime', time: 'System.TimeSpan', datetime2: 'System.DateTime',
  datetimeoffset: 'System.DateTimeOffset',
};

const FIXED_SIZE = {
  bigint: 8, bit: 1, datetime: 8, float: 8, int: 4, money: 8, real: 4, smalldatetime: 4, smallint: 2, smallmoney: 4,
  tinyint: 1, uniqueidentifier: 16, date: 3, sql_variant: 8016,
};

const timeBytes = (scale) => (scale <= 2 ? 3 : scale <= 4 ? 4 : 5);

/** _SqlMetaData-like description of each column. */
function columns(reader) {
  const tabNames = reader.tabNames ?? [];
  const browse = !!reader.colInfo;
  return reader.fields.map((f, i) => {
    const m = f.meta;
    const dtn = f.dataTypeName;
    const ci = browse ? reader.colInfo[i] : null;
    const isMax = m.dataLength === 0xffff && ['varchar', 'nvarchar', 'varbinary'].includes(dtn);
    let length;
    if (isMax || dtn === 'xml') length = 0x7fffffff;
    else if (FIXED_SIZE[dtn] !== undefined && !(dtn === 'sql_variant' && m.dataLength)) length = FIXED_SIZE[dtn];
    else if (dtn === 'time') length = timeBytes(m.scale ?? 7);
    else if (dtn === 'datetime2') length = timeBytes(m.scale ?? 7) + 3;
    else if (dtn === 'datetimeoffset') length = timeBytes(m.scale ?? 7) + 5;
    else length = m.dataLength ?? 0;
    const inChars = ['nchar', 'nvarchar', 'ntext'].includes(dtn);
    const size = inChars && length !== 0x7fffffff ? Math.floor(length / 2) : length;
    let precision;
    let scale;
    if (dtn === 'decimal') {
      precision = m.precision;
      scale = m.scale;
    } else if (['time', 'datetime2', 'datetimeoffset'].includes(dtn)) {
      precision = 255;
      scale = m.scale;
    } else {
      [precision, scale] = META[dtn] ?? [255, 255];
    }
    let table = null;
    let parts = [];
    if (ci && ci.tableNum > 0 && tabNames[ci.tableNum - 1]) parts = tabNames[ci.tableNum - 1];
    if (parts.length) table = parts[parts.length - 1];
    const flags = m.flags ?? 0;
    const isLong = isMax || ['text', 'ntext', 'image', 'xml'].includes(dtn) || (dtn.startsWith('udt') && length === 0x7fffffff);
    return {
      name: f.name,
      ordinal: i,
      size,
      precision,
      scale,
      dataType: f.fieldType,
      providerSpecific: PROVIDER_SPECIFIC[dtn] ?? 'System.Object',
      providerType: SQL_DB_TYPE[dtn] ?? 29,
      dataTypeName: dtn,
      isLong,
      allowDBNull: (flags & 0x1) !== 0,
      isIdentity: (flags & 0x10) !== 0,
      isReadOnly: ((flags >> 2) & 3) === 0,
      isColumnSet: (flags & 0x400) !== 0,
      browse,
      isAliased: ci ? ci.colName !== undefined : null,
      isKey: ci ? ci.key : null,
      isHidden: ci ? ci.hidden : null,
      isExpression: ci ? ci.expression : null,
      baseColumn: ci && ci.colName !== undefined ? ci.colName : null,
      server: parts.length >= 4 ? parts[parts.length - 4] : null,
      catalog: parts.length >= 3 ? parts[parts.length - 3] : null,
      schema: parts.length >= 2 ? parts[parts.length - 2] : null,
      table,
    };
  });
}

const SCHEMA_COLUMNS = [
  ['ColumnName', 'System.String'], ['ColumnOrdinal', 'System.Int32'], ['ColumnSize', 'System.Int32'],
  ['NumericPrecision', 'System.Int16'], ['NumericScale', 'System.Int16'], ['IsUnique', 'System.Boolean'],
  ['IsKey', 'System.Boolean'], ['BaseServerName', 'System.String'], ['BaseCatalogName', 'System.String'],
  ['BaseColumnName', 'System.String'], ['BaseSchemaName', 'System.String'], ['BaseTableName', 'System.String'],
  ['DataType', 'System.Type'], ['AllowDBNull', 'System.Boolean'], ['ProviderType', 'System.Int32'],
  ['IsAliased', 'System.Boolean'], ['IsExpression', 'System.Boolean'], ['IsIdentity', 'System.Boolean'],
  ['IsAutoIncrement', 'System.Boolean'], ['IsRowVersion', 'System.Boolean'], ['IsHidden', 'System.Boolean'],
  ['IsLong', 'System.Boolean'], ['IsReadOnly', 'System.Boolean'], ['ProviderSpecificDataType', 'System.Type'],
  ['DataTypeName', 'System.String'], ['XmlSchemaCollectionDatabase', 'System.String'],
  ['XmlSchemaCollectionOwningSchema', 'System.String'], ['XmlSchemaCollectionName', 'System.String'],
  ['UdtAssemblyQualifiedName', 'System.String'], ['NonVersionedProviderType', 'System.Int32'], ['IsColumnSet', 'System.Boolean'],
];

const str = (s) => (s == null || s === '' ? NULL : V.string(s));
const optBool = (b) => (b == null ? NULL : V.bool(b));

export async function sqlServerSchemaTable(conn, reader) {
  if (!reader.columns || reader.fields.length === 0) return null;
  const cols = columns(reader);
  return {
    name: 'SchemaTable',
    columns: SCHEMA_COLUMNS.map(([name, type]) => ({ name, type })),
    rows: cols.map((c) => {
      const timestamp = c.dataTypeName === 'timestamp';
      const xml = c.dataTypeName === 'xml' ? c : null;
      return [
        V.string(c.name),
        V.int32(c.ordinal),
        V.int32(c.size),
        V.int16(c.precision),
        V.int16(c.scale),
        V.bool(timestamp),
        optBool(c.isKey),
        str(c.server),
        str(c.catalog),
        str(c.baseColumn ?? c.name),
        str(c.schema),
        str(c.table),
        V.typeRef(c.dataType),
        V.bool(c.allowDBNull),
        V.int32(c.providerType),
        optBool(c.isAliased),
        optBool(c.isExpression),
        V.bool(c.isIdentity),
        V.bool(c.isIdentity),
        V.bool(timestamp),
        optBool(c.isHidden),
        V.bool(c.isLong),
        V.bool(c.isReadOnly),
        V.typeRef(c.providerSpecific),
        V.string(c.dataTypeName),
        xml ? NULL : NULL,
        NULL,
        NULL,
        NULL,
        V.int32(c.providerType),
        V.bool(c.isColumnSet),
      ];
    }),
  };
}

/** SqlDbColumn values (GetColumnSchema). */
export async function sqlServerColumnSchema(conn, reader) {
  return columns(reader).map((c) => ({
    AllowDBNull: c.allowDBNull,
    BaseCatalogName: c.catalog,
    BaseColumnName: c.baseColumn,
    BaseSchemaName: c.schema,
    BaseServerName: c.server,
    BaseTableName: c.table,
    ColumnName: c.name,
    ColumnOrdinal: c.ordinal,
    ColumnSize: c.size,
    IsAliased: c.isAliased,
    IsAutoIncrement: c.isIdentity,
    IsExpression: c.isExpression,
    IsHidden: c.isHidden,
    IsIdentity: c.isIdentity,
    IsKey: c.isKey,
    IsLong: c.isLong,
    IsReadOnly: c.isReadOnly,
    IsUnique: c.dataTypeName === 'timestamp',
    NumericPrecision: c.precision,
    NumericScale: c.scale,
    DataType: c.dataType,
    DataTypeName: c.dataTypeName,
  }));
}

// ---------------------------------------------------------------------------------------------- GetSchema

let metadata = null;

function loadMetadata() {
  if (metadata) return metadata;
  const xml = fs.readFileSync(new URL('./data/sqlclient-metadata.xml', import.meta.url), 'utf8');
  const unescape = (s) => s.replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&amp;/g, '&');
  const tag = (blk, name) => {
    const m = new RegExp(`<${name}>([\\s\\S]*?)</${name}>`).exec(blk);
    return m ? unescape(m[1]) : null;
  };
  const collections = [];
  for (const m of xml.matchAll(/<MetaDataCollections>([\s\S]*?)<\/MetaDataCollections>/g)) {
    const b = m[1];
    collections.push({
      name: tag(b, 'CollectionName'),
      restrictions: parseInt(tag(b, 'NumberOfRestrictions'), 10),
      parts: parseInt(tag(b, 'NumberOfIdentifierParts'), 10),
      mechanism: tag(b, 'PopulationMechanism'),
      sql: tag(b, 'PopulationString'),
      min: tag(b, 'MinimumVersion'),
      max: tag(b, 'MaximumVersion'),
    });
  }
  const restrictions = [];
  for (const m of xml.matchAll(/<Restrictions>([\s\S]*?)<\/Restrictions>/g)) {
    const b = m[1];
    restrictions.push({
      collection: tag(b, 'CollectionName'),
      name: tag(b, 'RestrictionName'),
      parameter: tag(b, 'ParameterName'),
      default: tag(b, 'RestrictionDefault'),
      number: parseInt(tag(b, 'RestrictionNumber'), 10),
    });
  }
  const dump = JSON.parse(fs.readFileSync(new URL('./data/sqlclient-schema.json', import.meta.url), 'utf8'));
  metadata = { collections, restrictions, dump };
  return metadata;
}

function versionKey(v) {
  const [a = 0, b = 0, c = 0] = String(v).split('.').map((x) => parseInt(x, 10) || 0);
  return a * 1e8 + b * 1e5 + c;
}

function supported(c, serverVersion) {
  const v = versionKey(serverVersion);
  if (c.min && v < versionKey(c.min)) return false;
  if (c.max && v > versionKey(c.max)) return false;
  return true;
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

function fromDump(name, overrides = {}) {
  const d = loadMetadata().dump[name];
  return {
    name: d.table,
    columns: d.columns.map(([n, t]) => ({ name: n, type: t })),
    rows: d.rows.map((r) => r.map((v, i) => staticCell(d.columns[i][0] in overrides ? overrides[d.columns[i][0]] : v, d.columns[i][1]))),
  };
}

export async function sqlServerGetSchema(conn, collection, restrictions) {
  const md = loadMetadata();
  const name = collection ?? 'MetaDataCollections';
  const candidates = md.collections.filter((c) => c.name.toLowerCase() === name.toLowerCase());
  const c = candidates.find((x) => supported(x, conn.serverVersion));
  if (!c) throw argumentError(`The requested collection (${name}) is not defined.`);
  if (restrictions && restrictions.length > c.restrictions) {
    throw argumentError(`More restrictions were provided than the requested schema ('${c.name}') supports.`);
  }
  switch (c.name) {
    case 'MetaDataCollections':
    case 'DataTypes':
    case 'ReservedWords':
    case 'Restrictions':
      return fromDump(c.name);
    case 'DataSourceInformation':
      return fromDump(c.name, { DataSourceProductVersion: conn.serverVersion, DataSourceProductVersionNormalized: conn.serverVersion });
    default:
      break;
  }
  const defs = md.restrictions.filter((r) => r.collection === c.name).sort((a, b) => a.number - b.number);
  const parameters = defs.map((r, i) => ({
    index: i,
    name: r.parameter,
    direction: 1,
    dbType: undefined,
    size: 0,
    precision: 0,
    scale: 0,
    isNullable: false,
    value: restrictions && restrictions[i] != null ? V.string(restrictions[i]) : NULL,
    dataTypeName: null,
  }));
  const result = await conn.execute({ text: c.sql, type: 1, timeout: 30, parameters, mode: ExecuteMode.Reader, behavior: 0, inTransaction: conn.inTransaction, prepare: false });
  const reader = result.reader;
  const table = { name: c.name, columns: reader.fields.map((f) => ({ name: f.name, type: f.fieldType })), rows: [] };
  try {
    for (;;) {
      const row = await reader.read();
      if (!row) break;
      table.rows.push(row.map((v) => (v.t === Tag.ValueError ? NULL : v)));
    }
  } finally {
    await reader.close();
  }
  return table;
}
