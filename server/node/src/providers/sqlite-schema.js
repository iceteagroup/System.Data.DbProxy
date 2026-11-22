// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Schema information for SQLite, as Microsoft.Data.Sqlite 11 computes it:
// GetSchemaTable (SqliteDataReader), GetColumnSchema (built from the schema table) and GetSchema
// (MetaDataCollections and ReservedWords only).

import { argumentError } from '../errors.js';
import { V, NULL } from '../protocol/values.js';
import { affinityOf, mapSqliteError } from './sqlite.js';

const FIELD_TYPE = { INTEGER: 'System.Int64', REAL: 'System.Double', TEXT: 'System.String', BLOB: 'System.Byte[]' };
const TYPEOF_FIELD = { integer: 'System.Int64', real: 'System.Double', text: 'System.String', blob: 'System.Byte[]' };

const COLUMNS = [
  ['ColumnName', 'System.String'],
  ['ColumnOrdinal', 'System.Int32'],
  ['ColumnSize', 'System.Int32'],
  ['NumericPrecision', 'System.Int16'],
  ['NumericScale', 'System.Int16'],
  ['IsUnique', 'System.Boolean'],
  ['IsKey', 'System.Boolean'],
  ['BaseServerName', 'System.String'],
  ['BaseCatalogName', 'System.String'],
  ['BaseColumnName', 'System.String'],
  ['BaseSchemaName', 'System.String'],
  ['BaseTableName', 'System.String'],
  ['DataType', 'System.Type'],
  ['DataTypeName', 'System.String'],
  ['AllowDBNull', 'System.Boolean'],
  ['IsAliased', 'System.Boolean'],
  ['IsExpression', 'System.Boolean'],
  ['IsAutoIncrement', 'System.Boolean'],
  ['IsLong', 'System.Boolean'],
];

const quoteId = (s) => '"' + String(s).replaceAll('"', '""') + '"';
const str = (s) => (s == null ? NULL : V.string(s));
const bool = (b) => (b == null ? NULL : V.bool(b));

function describeColumns(conn, reader) {
  const db = conn.db;
  return reader.fields.map((f, i) => {
    const c = f.column;
    const name = f.name;
    const columnName = c.column ?? null;
    const tableName = c.table ?? null;
    const databaseName = c.database ?? null;
    const d = {
      ColumnName: name,
      ColumnOrdinal: i,
      BaseServerName: conn.dataSource,
      BaseCatalogName: databaseName,
      BaseColumnName: columnName,
      BaseTableName: tableName,
      DataType: f.fieldType,
      DataTypeName: f.dataTypeName,
      IsAliased: columnName !== name,
      IsExpression: columnName == null,
      IsUnique: null,
      IsKey: null,
      AllowDBNull: null,
      IsAutoIncrement: null,
    };
    if (tableName != null && columnName != null) {
      try {
        const unique = db
          .prepare(
            'SELECT COUNT(*) FROM pragma_index_list(?) i, pragma_index_info(i.name) c WHERE "unique" = 1 AND c.name = ? AND ' +
              'NOT EXISTS (SELECT * FROM pragma_index_info(i.name) c2 WHERE c2.name != c.name);',
          )
          .pluck()
          .get(tableName, name);
        d.IsUnique = Number(unique) !== 0;
        const typeExpr = `typeof(${quoteId(columnName)})`;
        const type = db
          .prepare(`SELECT ${typeExpr} FROM ${quoteId(tableName)} WHERE ${typeExpr} != 'null' GROUP BY ${typeExpr} ORDER BY count() DESC LIMIT 1;`)
          .pluck()
          .get();
        d.DataType = type != null ? TYPEOF_FIELD[type] ?? 'System.Byte[]' : FIELD_TYPE[affinityOf(f.dataTypeName)];
        const listed = db.prepare(`SELECT COUNT(*) FROM ${quoteId(databaseName ?? 'main')}.sqlite_master WHERE name = ?`).pluck().get(tableName);
        if (Number(listed) !== 0) {
          // sqlite3_table_column_metadata(database, table, GetName(i)): defaults when the name is not a column
          const info = db.prepare(`PRAGMA ${quoteId(databaseName ?? 'main')}.table_info(${quoteId(tableName)})`).all();
          const col = info.find((r) => String(r.name).toLowerCase() === name.toLowerCase());
          const sql = db.prepare(`SELECT sql FROM ${quoteId(databaseName ?? 'main')}.sqlite_master WHERE name = ?`).pluck().get(tableName) ?? '';
          const pkCount = info.filter((r) => Number(r.pk) > 0).length;
          d.IsKey = !!col && Number(col.pk) > 0;
          d.AllowDBNull = !col || Number(col.notnull) === 0;
          d.IsAutoIncrement = !!col && Number(col.pk) > 0 && pkCount === 1 && String(col.type).toUpperCase() === 'INTEGER' && /\bAUTOINCREMENT\b/i.test(sql);
        }
      } catch (e) {
        throw mapSqliteError(e);
      }
    }
    return d;
  });
}

export function sqliteSchemaTable(conn, reader) {
  if (reader.fields.length === 0 && !reader.stmt) return null;
  const cols = describeColumns(conn, reader);
  return {
    name: 'SchemaTable',
    columns: COLUMNS.map(([name, type]) => ({ name, type })),
    rows: cols.map((d) => [
      V.string(d.ColumnName),
      V.int32(d.ColumnOrdinal),
      V.int32(-1),
      NULL,
      NULL,
      bool(d.IsUnique),
      bool(d.IsKey),
      str(d.BaseServerName),
      str(d.BaseCatalogName),
      str(d.BaseColumnName),
      NULL,
      str(d.BaseTableName),
      V.typeRef(d.DataType),
      str(d.DataTypeName),
      bool(d.AllowDBNull),
      bool(d.IsAliased),
      bool(d.IsExpression),
      bool(d.IsAutoIncrement),
      NULL,
    ]),
  };
}

/** DbColumn objects as DbDataReaderExtensions builds them from the schema table. */
export function sqliteColumnSchema(conn, reader) {
  return describeColumns(conn, reader).map((d) => ({
    ColumnName: d.ColumnName,
    ColumnOrdinal: d.ColumnOrdinal,
    ColumnSize: -1,
    DataType: d.DataType,
    DataTypeName: d.DataTypeName,
    AllowDBNull: d.AllowDBNull,
    BaseCatalogName: d.BaseCatalogName,
    BaseColumnName: d.BaseColumnName,
    BaseServerName: d.BaseServerName,
    BaseTableName: d.BaseTableName,
    IsAliased: d.IsAliased,
    IsAutoIncrement: d.IsAutoIncrement,
    IsExpression: d.IsExpression,
    IsKey: d.IsKey,
    IsUnique: d.IsUnique,
  }));
}

/** sqlite3_keyword_name order of SQLite 3.53 (what Microsoft.Data.Sqlite's ReservedWords collection lists). */
const RESERVED_WORDS = (
  'REINDEX,INDEXED,INDEX,DESC,ESCAPE,EACH,CHECK,KEY,BEFORE,FOREIGN,FOR,IGNORE,REGEXP,EXPLAIN,INSTEAD,ADD,DATABASE,AS,' +
  'SELECT,TABLE,LEFT,THEN,END,DEFERRABLE,ELSE,EXCLUDE,DELETE,TEMPORARY,TEMP,OR,ISNULL,NULLS,SAVEPOINT,INTERSECT,TIES,' +
  'NOTNULL,NOT,NO,NULL,LIKE,EXCEPT,TRANSACTION,ACTION,ON,NATURAL,ALTER,RAISE,EXCLUSIVE,EXISTS,CONSTRAINT,INTO,OFFSET,' +
  'OF,SET,TRIGGER,RANGE,GENERATED,DETACH,HAVING,GLOB,BEGIN,INNER,REFERENCES,UNIQUE,QUERY,WITHOUT,WITH,OUTER,RELEASE,' +
  'ATTACH,BETWEEN,NOTHING,GROUPS,GROUP,CASCADE,ASC,DEFAULT,CASE,COLLATE,CREATE,CURRENT_DATE,IMMEDIATE,JOIN,INSERT,' +
  'MATCH,PLAN,ANALYZE,PRAGMA,MATERIALIZED,DEFERRED,DISTINCT,IS,UPDATE,VALUES,VIRTUAL,ALWAYS,WHEN,WHERE,RECURSIVE,ABORT,' +
  'AFTER,RENAME,AND,DROP,PARTITION,AUTOINCREMENT,TO,IN,CAST,COLUMN,COMMIT,CONFLICT,CROSS,CURRENT_TIMESTAMP,' +
  'CURRENT_TIME,CURRENT,PRECEDING,FAIL,LAST,FILTER,REPLACE,FIRST,FOLLOWING,FROM,FULL,LIMIT,IF,ORDER,RESTRICT,OTHERS,' +
  'OVER,RETURNING,RIGHT,ROLLBACK,ROWS,ROW,UNBOUNDED,UNION,USING,VACUUM,VIEW,WINDOW,DO,BY,INITIALLY,ALL,PRIMARY'
).split(',');

export function sqliteGetSchema(conn, collection, restrictions) {
  const name = collection ?? 'MetaDataCollections';
  const lc = name.toLowerCase();
  let canonical;
  if (lc === 'metadatacollections') canonical = 'MetaDataCollections';
  else if (lc === 'reservedwords') canonical = 'ReservedWords';
  else throw argumentError(`The requested collection '${name}' is not defined.`);
  if (restrictions && restrictions.length > 0) {
    throw argumentError(`More restrictions were provided than the collection '${canonical}' supports.`);
  }
  if (canonical === 'ReservedWords') {
    return {
      name: 'ReservedWords',
      columns: [{ name: 'ReservedWord', type: 'System.String' }],
      rows: RESERVED_WORDS.map((w) => [V.string(w)]),
    };
  }
  return {
    name: 'MetaDataCollections',
    columns: [
      { name: 'CollectionName', type: 'System.String' },
      { name: 'NumberOfRestrictions', type: 'System.Int32' },
      { name: 'NumberOfIdentifierParts', type: 'System.Int32' },
    ],
    rows: [
      [V.string('MetaDataCollections'), V.int32(0), V.int32(0)],
      [V.string('ReservedWords'), V.int32(0), V.int32(0)],
    ],
  };
}
