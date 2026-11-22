// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.postgres.PgConnectionHandle.Collector;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.postgresql.core.Field;
import org.postgresql.core.Tuple;

/** Npgsql's GetSchemaTable / GetColumnSchema (DbColumnSchemaGenerator) and GetSchema collections (NpgsqlSchema). */
final class PgSchema {
    private PgSchema() {
    }

    // ------------------------------------------------------------------ query helper

    /** Runs a catalog query; values as text (null = NULL). */
    static List<String[]> query(PgConnectionHandle conn, String sql) throws Exception {
        Collector c = conn.catalog(sql);
        var rows = new ArrayList<String[]>();
        for (Collector.Res r : c.results) {
            if (r.error != null) throw r.error;
            if (r.fields == null) continue;
            for (Tuple t : r.tuples) {
                String[] row = new String[r.fields.length];
                for (int i = 0; i < row.length; i++) row[i] = t.get(i) == null ? null : new String(t.get(i), StandardCharsets.UTF_8);
                rows.add(row);
            }
        }
        return rows;
    }

    static String literal(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    // ------------------------------------------------------------------ DbColumnSchemaGenerator

    /** NpgsqlDbType value of a type (ProviderType). */
    static int npgsqlDbType(PgTypes types, int oid) {
        PgTypes.PgType t = types.get(oid);
        if (t == null) return 40;
        if (t.isArray()) return Integer.MIN_VALUE | npgsqlDbType(types, t.elemOid());
        if (!t.schema().equals("pg_catalog")) return t.typtype() == 'e' ? 40 : 40;
        return switch (t.name()) {
            case "int8" -> 1;
            case "bool" -> 2;
            case "box" -> 3;
            case "bytea" -> 4;
            case "circle" -> 5;
            case "bpchar" -> 6;
            case "date" -> 7;
            case "float8" -> 8;
            case "int4" -> 9;
            case "line" -> 10;
            case "lseg" -> 11;
            case "money" -> 12;
            case "numeric" -> 13;
            case "path" -> 14;
            case "point" -> 15;
            case "polygon" -> 16;
            case "float4" -> 17;
            case "int2" -> 18;
            case "text" -> 19;
            case "time" -> 20;
            case "timestamp" -> 21;
            case "varchar" -> 22;
            case "refcursor" -> 23;
            case "inet" -> 24;
            case "bit" -> 25;
            case "timestamptz" -> 26;
            case "uuid" -> 27;
            case "xml" -> 28;
            case "oidvector" -> 29;
            case "interval" -> 30;
            case "timetz" -> 31;
            case "name" -> 32;
            case "macaddr" -> 34;
            case "json" -> 35;
            case "jsonb" -> 36;
            case "char" -> 38;
            case "varbit" -> 39;
            case "unknown" -> 40;
            case "oid" -> 41;
            case "xid" -> 42;
            case "cid" -> 43;
            case "cidr" -> 44;
            case "tsvector" -> 45;
            case "tsquery" -> 46;
            case "regtype" -> 49;
            case "int2vector" -> 52;
            case "tid" -> 53;
            case "macaddr8" -> 54;
            case "regconfig" -> 56;
            case "jsonpath" -> 57;
            case "pg_lsn" -> 59;
            case "xid8" -> 64;
            default -> 40;
        };
    }

    /** DataType of a column: the CLR type Npgsql reads it as by default (arrays: T[]). */
    static String dataType(PgTypes types, int oid, int typmod) {
        PgTypes.PgType t = types.get(oid);
        if (t == null) return null;
        if (t.isArray()) {
            String e = dataType(types, t.elemOid(), typmod);
            return e == null ? null : e + "[]";
        }
        return types.clrType(oid, typmod);
    }

    private static Integer[] facets(PgTypes types, int oid, int typmod) {
        // {size, precision, scale}
        PgTypes.PgType t = types.get(oid);
        if (t == null || typmod == -1) return new Integer[3];
        if (t.isArray()) return facets(types, t.elemOid(), typmod);
        return switch (t.name()) {
            case "bpchar", "varchar" -> new Integer[] {typmod - 4, null, null};
            case "numeric" -> new Integer[] {null, ((typmod - 4) >> 16) & 0xFFFF, (typmod - 4) & 0xFFFF};
            case "bit", "varbit" -> new Integer[] {typmod, null, null};
            case "time", "timetz", "timestamp", "timestamptz" -> new Integer[] {null, typmod, null};
            default -> new Integer[3];
        };
    }

    private static final class Col {
        ColumnInfo info = new ColumnInfo();
        int providerType;
    }

    private static List<Col> columns(PgConnectionHandle conn, Field[] pgFields, List<FieldInfo> fields, boolean keyInfo) throws Exception {
        PgTypes types = conn.types;
        var result = new ArrayList<Col>();
        for (int i = 0; i < pgFields.length; i++) result.add(null);
        if (keyInfo) {
            var filter = new StringBuilder();
            for (Field f : pgFields) {
                if (f.getTableOid() == 0) continue;
                if (filter.length() > 0) filter.append(" OR ");
                filter.append("(attr.attrelid=").append(f.getTableOid() & 0xFFFFFFFFL).append(" AND attr.attnum=").append(f.getPositionInTable()).append(')');
            }
            if (filter.length() > 0) {
                String sql = "SELECT typ.oid AS typoid, nspname, relname, attname, attrelid, attnum, attnotnull, attidentity != '' AS isidentity, "
                        + "CASE WHEN typ.typtype = 'd' THEN typ.typtypmod ELSE atttypmod END AS typmod, "
                        + "CASE WHEN atthasdef THEN (SELECT pg_get_expr(adbin, cls.oid) FROM pg_attrdef WHERE adrelid = cls.oid AND adnum = attr.attnum) ELSE NULL END AS default, "
                        + "CASE WHEN col.is_updatable = 'YES' THEN true ELSE false END AS is_updatable, "
                        + "EXISTS (SELECT * FROM pg_index WHERE pg_index.indrelid = cls.oid AND pg_index.indisprimary AND attnum = ANY (indkey)) AS isprimarykey, "
                        + "EXISTS (SELECT * FROM pg_index WHERE pg_index.indrelid = cls.oid AND pg_index.indisunique AND pg_index.indnkeyatts = 1 AND attnum = pg_index.indkey[0]) AS isunique "
                        + "FROM pg_attribute AS attr JOIN pg_type AS typ ON attr.atttypid = typ.oid JOIN pg_class AS cls ON cls.oid = attr.attrelid "
                        + "JOIN pg_namespace AS ns ON ns.oid = cls.relnamespace "
                        + "LEFT OUTER JOIN information_schema.columns AS col ON col.table_schema = nspname AND col.table_name = relname AND col.column_name = attname "
                        + "WHERE atttypid <> 0 AND relkind IN ('r', 'v', 'm', 'f', 'p') AND nspname NOT IN ('pg_catalog', 'information_schema') AND attnum > 0 AND ("
                        + filter + ") ORDER BY attnum";
                for (String[] r : query(conn, sql)) {
                    int typoid = (int) Long.parseLong(r[0]);
                    long relid = Long.parseLong(r[4]);
                    int attnum = Integer.parseInt(r[5]);
                    int typmod = Integer.parseInt(r[8]);
                    for (int ordinal = 0; ordinal < pgFields.length; ordinal++) {
                        Field f = pgFields[ordinal];
                        if ((f.getTableOid() & 0xFFFFFFFFL) != relid || f.getPositionInTable() != attnum) continue;
                        var col = new Col();
                        ColumnInfo c = col.info;
                        c.allowDBNull = !"t".equals(r[6]);
                        c.baseCatalogName = conn.database();
                        c.baseSchemaName = r[1];
                        c.baseServerName = host(conn);
                        c.baseTableName = r[2];
                        c.baseColumnName = r[3];
                        c.isKey = "t".equals(r[11]);
                        c.isReadOnly = !"t".equals(r[10]);
                        c.isUnique = "t".equals(r[12]);
                        PgTypes.PgType t = types.get(typoid);
                        c.dataTypeName = t == null ? "-.-" : PgTypes.displayName(t);
                        c.isIdentity = "t".equals(r[7]);
                        c.isAutoIncrement = c.isIdentity || (r[9] != null && r[9].startsWith("nextval("));
                        postConfig(col, types, typoid, typmod);
                        c.columnOrdinal = ordinal;
                        result.set(ordinal, col);
                    }
                }
            }
        }
        for (int i = 0; i < pgFields.length; i++) {
            Col col = result.get(i);
            Field f = pgFields[i];
            if (col == null) {
                col = new Col();
                ColumnInfo c = col.info;
                c.baseCatalogName = conn.database();
                c.baseServerName = host(conn);
                c.isReadOnly = true;
                PgTypes.PgType t = types.get(f.getOID());
                c.dataTypeName = t == null ? "-.-" : PgTypes.displayName(t);
                postConfig(col, types, f.getOID(), f.getMod());
                c.columnOrdinal = i;
                result.set(i, col);
            }
            col.info.columnName = fields.get(i).name;
            col.info.isAliased = col.info.baseColumnName == null ? null : !col.info.baseColumnName.equals(col.info.columnName);
        }
        return result;
    }

    private static void postConfig(Col col, PgTypes types, int oid, int typmod) {
        ColumnInfo c = col.info;
        col.providerType = npgsqlDbType(types, oid);
        String dt = dataType(types, oid, typmod);
        if (dt != null) {
            c.dataType = dt;
            c.isLong = "bytea".equals(c.dataTypeName);
        }
        c.isExpression = false;
        c.isHidden = false;
        if (c.isIdentity == null) c.isIdentity = false;
        if (c.isLong == null) c.isLong = false;
        Integer[] f = facets(types, oid, typmod);
        if (f[0] != null) c.columnSize = f[0];
        if (f[1] != null) c.numericPrecision = f[1];
        if (f[2] != null) c.numericScale = f[2];
    }

    private static String host(PgConnectionHandle conn) {
        String ds = conn.dataSource();
        String h = ds.startsWith("tcp://") ? ds.substring(6) : ds;
        int colon = h.lastIndexOf(':');
        return colon > 0 ? h.substring(0, colon) : h;
    }

    static List<ColumnInfo> columnSchema(PgConnectionHandle conn, Field[] pgFields, List<FieldInfo> fields, boolean keyInfo) throws Exception {
        var list = new ArrayList<ColumnInfo>();
        for (Col c : columns(conn, pgFields, fields, keyInfo)) list.add(c.info);
        return list;
    }

    static WireTable schemaTable(PgConnectionHandle conn, Field[] pgFields, List<FieldInfo> fields, boolean keyInfo) throws Exception {
        var t = new WireTable("SchemaTable");
        t.column("ColumnName", "System.String").column("ColumnOrdinal", "System.Int32").column("ColumnSize", "System.Int32")
                .column("NumericPrecision", "System.Int32").column("NumericScale", "System.Int32").column("IsUnique", "System.Boolean")
                .column("IsKey", "System.Boolean").column("BaseServerName", "System.String").column("BaseCatalogName", "System.String")
                .column("BaseColumnName", "System.String").column("BaseSchemaName", "System.String").column("BaseTableName", "System.String")
                .column("DataType", "System.Type").column("AllowDBNull", "System.Boolean").column("ProviderType", "System.Int32")
                .column("IsAliased", "System.Boolean").column("IsExpression", "System.Boolean").column("IsIdentity", "System.Boolean")
                .column("IsAutoIncrement", "System.Boolean").column("IsRowVersion", "System.Boolean").column("IsHidden", "System.Boolean")
                .column("IsLong", "System.Boolean").column("IsReadOnly", "System.Boolean").column("ProviderSpecificDataType", "System.Type")
                .column("DataTypeName", "System.String");
        for (Col col : columns(conn, pgFields, fields, keyInfo)) {
            ColumnInfo c = col.info;
            t.addRow(c.columnName, c.columnOrdinal == null ? -1 : c.columnOrdinal, c.columnSize == null ? -1 : c.columnSize,
                    c.numericPrecision == null ? 0 : c.numericPrecision, c.numericScale == null ? 0 : c.numericScale, Boolean.TRUE.equals(c.isUnique),
                    Boolean.TRUE.equals(c.isKey), "", c.baseCatalogName, c.baseColumnName, c.baseSchemaName, c.baseTableName,
                    c.dataType == null ? null : new TypeRef(c.dataType), c.allowDBNull, col.providerType, Boolean.TRUE.equals(c.isAliased),
                    Boolean.TRUE.equals(c.isExpression), Boolean.TRUE.equals(c.isIdentity), Boolean.TRUE.equals(c.isAutoIncrement), false,
                    Boolean.TRUE.equals(c.isHidden), Boolean.TRUE.equals(c.isLong), Boolean.TRUE.equals(c.isReadOnly), null, c.dataTypeName);
        }
        return t;
    }

    // ------------------------------------------------------------------ GetSchema (NpgsqlSchema)

    static WireTable getSchema(PgConnectionHandle conn, String collection, List<String> restrictions) throws Exception {
        String name = collection == null ? "MetaDataCollections" : collection;
        List<String> r = restrictions == null ? List.of() : restrictions;
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "METADATACOLLECTIONS" -> metaDataCollections();
            case "RESTRICTIONS" -> restrictionsTable();
            case "DATASOURCEINFORMATION" -> dataSourceInformation(conn);
            case "DATATYPES" -> dataTypes(conn);
            case "DATABASES" -> fromQuery(conn, "Databases", "SELECT d.datname AS database_name, u.usename AS owner, "
                    + "pg_catalog.pg_encoding_to_char(d.encoding) AS encoding FROM pg_catalog.pg_database d LEFT JOIN pg_catalog.pg_user u ON d.datdba = u.usesysid",
                    r, new String[] {"datname"}, "");
            case "TABLES" -> fromQuery(conn, "Tables", "SELECT table_catalog, table_schema, table_name, table_type FROM information_schema.tables "
                    + "WHERE table_type IN ('BASE TABLE', 'FOREIGN') AND table_schema NOT IN ('pg_catalog', 'information_schema')",
                    r, new String[] {"table_catalog", "table_schema", "table_name", "table_type"}, " ORDER BY table_type, table_schema, table_name");
            case "COLUMNS" -> fromQuery(conn, "Columns", "SELECT table_catalog, table_schema, table_name, column_name, ordinal_position, column_default, "
                    + "is_nullable, data_type, character_maximum_length, character_octet_length, numeric_precision, numeric_precision_radix, "
                    + "numeric_scale, datetime_precision, character_set_catalog, character_set_schema, character_set_name, collation_catalog "
                    + "FROM information_schema.columns WHERE TRUE", r, new String[] {"table_catalog", "table_schema", "table_name", "column_name"},
                    " ORDER BY table_catalog, table_schema, table_name, ordinal_position");
            case "VIEWS" -> fromQuery(conn, "Views", "SELECT table_catalog, table_schema, table_name, check_option, is_updatable FROM information_schema.views "
                    + "WHERE table_schema NOT IN ('pg_catalog', 'information_schema')", r,
                    new String[] {"table_catalog", "table_schema", "table_name"}, " ORDER BY table_schema, table_name");
            case "USERS" -> fromQuery(conn, "Users", "SELECT usename as user_name, usesysid as user_sysid FROM pg_catalog.pg_user WHERE TRUE", r,
                    new String[] {"usename"}, " ORDER BY usename");
            case "INDEXES" -> fromQuery(conn, "Indexes", "SELECT current_database() AS table_catalog, n.nspname AS table_schema, t.relname AS table_name, "
                    + "i.relname AS index_name, ix.indisunique AS is_unique, ix.indisprimary AS is_primary FROM pg_catalog.pg_class i "
                    + "JOIN pg_catalog.pg_index ix ON ix.indexrelid = i.oid JOIN pg_catalog.pg_class t ON ix.indrelid = t.oid "
                    + "LEFT JOIN pg_catalog.pg_namespace n ON n.oid = i.relnamespace WHERE i.relkind = 'i' AND n.nspname NOT IN ('pg_catalog', 'pg_toast')",
                    r, new String[] {"current_database()", "n.nspname", "t.relname", "i.relname"}, " ORDER BY n.nspname, t.relname, i.relname");
            case "INDEXCOLUMNS" -> fromQuery(conn, "IndexColumns", "SELECT current_database() AS constraint_catalog, t_ns.nspname AS constraint_schema, "
                    + "ix_cls.relname AS constraint_name, current_database() AS table_catalog, ix_ns.nspname AS table_schema, t.relname AS table_name, "
                    + "a.attname AS column_name, ix_cls.relname AS index_name FROM pg_class t JOIN pg_index ix ON t.oid = ix.indrelid "
                    + "JOIN pg_class ix_cls ON ix.indexrelid = ix_cls.oid JOIN pg_attribute a ON t.oid = a.attrelid "
                    + "LEFT JOIN pg_namespace t_ns ON t.relnamespace = t_ns.oid LEFT JOIN pg_namespace ix_ns ON ix_cls.relnamespace = ix_ns.oid "
                    + "WHERE a.attnum = ANY(ix.indkey) AND t.relkind = 'r' AND t_ns.nspname NOT IN ('pg_catalog', 'pg_toast')", r,
                    new String[] {"current_database()", "t_ns.nspname", "t.relname", "ix_cls.relname", "a.attname"}, " ORDER BY t.relname, ix_cls.relname");
            default -> throw ProxyException.clr("System.ArgumentOutOfRangeException", "The requested collection (" + name + ") is not defined.");
        };
    }

    private static WireTable metaDataCollections() {
        var t = new WireTable("MetaDataCollections").column("CollectionName", "System.String").column("NumberOfRestrictions", "System.Int32")
                .column("NumberOfIdentifierParts", "System.Int32");
        Object[][] rows = {{"MetaDataCollections", 0, 0}, {"DataSourceInformation", 0, 0}, {"Restrictions", 0, 0}, {"DataTypes", 0, 0},
            {"Databases", 1, 1}, {"Tables", 4, 3}, {"Columns", 4, 4}, {"Views", 3, 3}, {"Users", 1, 1}, {"Indexes", 4, 4}, {"IndexColumns", 5, 5}};
        for (Object[] r : rows) t.addRow(r);
        return t;
    }

    private static WireTable restrictionsTable() {
        var t = new WireTable("Restrictions").column("CollectionName", "System.String").column("RestrictionName", "System.String")
                .column("RestrictionDefault", "System.String").column("RestrictionNumber", "System.Int32");
        Object[][] rows = {{"Database", "Name", "Name", 1}, {"Tables", "Catalog", "table_catalog", 1}, {"Tables", "Schema", "schema_catalog", 2},
            {"Tables", "Table", "table_name", 3}, {"Tables", "TableType", "table_type", 4}, {"Columns", "Catalog", "table_catalog", 1},
            {"Columns", "Schema", "table_schema", 2}, {"Columns", "TableName", "table_name", 3}, {"Columns", "Column", "column_name", 4},
            {"Views", "Catalog", "table_catalog", 1}, {"Views", "Schema", "table_schema", 2}, {"Views", "Table", "table_name", 3},
            {"Users", "User", "user_name", 1}, {"Indexes", "Catalog", "table_catalog", 1}, {"Indexes", "Schema", "table_schema", 2},
            {"Indexes", "Table", "table_name", 3}, {"Indexes", "Index", "index_name", 4}, {"IndexColumns", "Catalog", "table_catalog", 1},
            {"IndexColumns", "Schema", "table_schema", 2}, {"IndexColumns", "Table", "table_name", 3}, {"IndexColumns", "Index", "index_name", 4},
            {"IndexColumns", "Column", "column_name", 5}};
        for (Object[] r : rows) t.addRow(r);
        return t;
    }

    private static WireTable dataSourceInformation(PgConnectionHandle conn) {
        var t = new WireTable("DataSourceInformation");
        String[] cols = {"CompositeIdentifierSeparatorPattern", "DataSourceProductName", "DataSourceProductVersion",
            "DataSourceProductVersionNormalized", "GroupByBehavior", "IdentifierPattern", "IdentifierCase", "OrderByColumnsInSelect",
            "ParameterMarkerFormat", "ParameterMarkerPattern", "ParameterNameMaxLength", "QuotedIdentifierPattern", "QuotedIdentifierCase",
            "ParameterNamePattern", "StatementSeparatorPattern", "StringLiteralPattern", "SupportedJoinOperators"};
        String[] types = {"System.String", "System.String", "System.String", "System.String", "System.Data.Common.GroupByBehavior",
            "System.String", "System.Data.Common.IdentifierCase", "System.Boolean", "System.String", "System.String", "System.Int32",
            "System.String", "System.Data.Common.IdentifierCase", "System.String", "System.String", "System.String",
            "System.Data.Common.SupportedJoinOperators"};
        for (int i = 0; i < cols.length; i++) t.column(cols[i], types[i]);
        String version = conn.serverVersion();
        String numeric = version.split(" ")[0];
        t.addRow("\\.", "Npgsql", version, normalize(numeric), 2, "(^\\[\\p{Lo}\\p{Lu}\\p{Ll}_@#][\\p{Lo}\\p{Lu}\\p{Ll}\\p{Nd}@$#_]*$)|(^\\[[^\\]\\0]|\\]\\]+\\]$)|(^\\\"[^\\\"\\0]|\\\"\\\"+\\\"$)",
                1, true, "{0}", "@[A-Za-z0-9_$#]*", 63, "(([^\\\"]|\\\"\\\")*)", 2, "^[\\p{Lo}\\p{Lu}\\p{Ll}\\p{Lm}_@#][\\p{Lo}\\p{Lu}\\p{Ll}\\p{Lm}\\p{Nd}\\uff3f_@#\\$]*(?=\\s+|$)",
                ";", "'(([^']|'')*)'", 15);
        return t;
    }

    private static String normalize(String v) {
        String[] parts = v.split("\\.");
        var sb = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            if (i > 0) sb.append('.');
            int n = 0;
            if (i < parts.length) {
                try {
                    n = Integer.parseInt(parts[i].replaceAll("[^0-9].*$", ""));
                } catch (NumberFormatException ignored) {
                    n = 0;
                }
            }
            sb.append(String.format("%0" + (i == 0 ? 2 : i == 1 ? 2 : 4) + "d", n));
        }
        return sb.toString();
    }

    /** pg_catalog base and pseudo types Npgsql's default resolvers can read (AdoTypeInfoResolverFactory and friends). */
    private static final java.util.Set<String> MAPPED = java.util.Set.of("bool", "int2", "int4", "int8", "float4", "float8", "numeric", "money",
            "text", "varchar", "bpchar", "json", "xml", "name", "refcursor", "jsonb", "jsonpath", "bytea", "varbit", "bit", "timestamp",
            "timestamptz", "date", "interval", "time", "timetz", "uuid", "unknown", "void", "oid", "xid", "cid", "regclass", "regcollation",
            "regconfig", "regdictionary", "regnamespace", "regoper", "regoperator", "regproc", "regprocedure", "regrole", "regtype", "char",
            "xid8", "oidvector", "int2vector", "tid", "pg_lsn", "inet", "cidr", "macaddr", "macaddr8", "point", "lseg", "path", "polygon",
            "line", "box", "circle", "tsvector", "tsquery", "record", "citext", "hstore", "ltree", "lquery", "ltxtquery", "cube");

    /** Whether Npgsql (in introspection mode) can read a type: the types its DatabaseInfo loads and a resolver handles. */
    private static boolean supported(PgTypes types, PgTypes.PgType t, int depth) {
        if (t == null || depth > 5) return false;
        if (t.isArray()) {
            PgTypes.PgType e = types.get(t.elemOid());
            // no array mappings for tid and pg_lsn; arrays of domains are not resolved
            return e != null && !e.isArray() && e.typtype() != 'd' && !e.name().equals("tid") && !e.name().equals("pg_lsn")
                    && supported(types, e, depth + 1) && !(e.typtype() == 'p' && !e.name().equals("record"));
        }
        return switch (t.typtype()) {
            case 'b' -> MAPPED.contains(t.name());
            case 'p' -> t.name().equals("record") || t.name().equals("void") || t.name().equals("unknown");
            case 'e', 'r', 'm' -> true;
            case 'd' -> supported(types, types.get(t.baseOid()), depth + 1);
            default -> false;
        };
    }

    private static WireTable dataTypes(PgConnectionHandle conn) {
        var t = new WireTable("DataTypes");
        t.column("TypeName", "System.String").column("ColumnSize", "System.Int64").column("CreateFormat", "System.String")
                .column("CreateParameters", "System.String").column("DataType", "System.String").column("IsAutoIncrementable", "System.Boolean")
                .column("IsBestMatch", "System.Boolean").column("IsCaseSensitive", "System.Boolean").column("IsConcurrencyType", "System.Boolean")
                .column("IsFixedLength", "System.Boolean").column("IsFixedPrecisionAndScale", "System.Boolean").column("IsLiteralSupported", "System.Boolean")
                .column("IsLong", "System.Boolean").column("IsNullable", "System.Boolean").column("IsSearchable", "System.Boolean")
                .column("IsSearchableWithLike", "System.Boolean").column("IsUnsigned", "System.Boolean").column("LiteralPrefix", "System.String")
                .column("LiteralSuffix", "System.String").column("MaximumScale", "System.Int16").column("MinimumScale", "System.Int16")
                .column("NativeDataType", "System.String").column("ProviderDbType", "System.Int32").column("OID", "System.UInt32");
        PgTypes types = conn.types;
        var all = new ArrayList<>(types.byOid.values());
        all.sort((a, b) -> Integer.compare(a.oid(), b.oid()));
        // DatabaseInfo order: base types, enums, arrays, ranges, multiranges, domains
        for (char kind : new char[] {'b', 'e', 'A', 'r', 'm', 'd'}) {
            for (PgTypes.PgType pt : all) {
                boolean match = switch (kind) {
                    case 'b' -> !pt.isArray() && (pt.typtype() == 'b' || pt.typtype() == 'p');
                    case 'A' -> pt.isArray();
                    default -> !pt.isArray() && pt.typtype() == kind;
                };
                if (match && supported(types, pt, 0)) addDataType(t, types, pt);
            }
        }
        return t;
    }

    private static void addDataType(WireTable t, PgTypes types, PgTypes.PgType pt) {
        String name = types.dataTypeName(pt.oid(), -1);
        String clr = dataType(types, pt.oid(), -1);
        Object[] row = t.newRow();
        t.set(row, "TypeName", name);
        t.set(row, "DataType", clr == null ? "System.Object" : clr);
        t.set(row, "OID", new com.iceteagroup.dbproxy.wire.WireValues.UInt32(pt.oid() & 0xFFFFFFFFL));
        t.set(row, "ProviderDbType", npgsqlDbType(types, pt.oid()));
        t.set(row, "NativeDataType", name);
        t.set(row, "IsNullable", true);
        t.set(row, "IsBestMatch", false);
    }

    /** Runs a collection query with positional restrictions (null = no filter); result column types from the PostgreSQL types. */
    private static WireTable fromQuery(PgConnectionHandle conn, String tableName, String sql, List<String> restrictions, String[] restrictionColumns,
            String orderBy) throws Exception {
        var where = new StringBuilder(sql);
        boolean hasWhere = sql.toUpperCase(Locale.ROOT).contains(" WHERE ");
        for (int i = 0; i < restrictionColumns.length && i < restrictions.size(); i++) {
            String v = restrictions.get(i);
            if (v == null) continue;
            where.append(hasWhere ? " AND " : " WHERE ").append(restrictionColumns[i]).append(" = ").append(literal(v));
            hasWhere = true;
        }
        where.append(orderBy);
        Collector c = conn.catalog(where.toString());
        var t = new WireTable(tableName);
        Field[] fields = null;
        List<Tuple> tuples = List.of();
        for (Collector.Res r : c.results) {
            if (r.error != null) throw r.error;
            if (r.fields != null) {
                fields = r.fields;
                tuples = r.tuples;
            }
        }
        if (fields == null) return t;
        Map<Integer, String> clr = new HashMap<>();
        for (int i = 0; i < fields.length; i++) {
            String type = conn.types.clrType(baseOid(conn, fields[i].getOID()), fields[i].getMod());
            clr.put(i, type == null ? "System.String" : type);
            t.column(fields[i].getColumnLabel(), clr.get(i));
        }
        for (Tuple tu : tuples) {
            Object[] row = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                byte[] raw = tu.get(i);
                row[i] = raw == null ? DbNull.INSTANCE : PgValues.decode(conn.types, baseOid(conn, fields[i].getOID()), fields[i].getMod(), raw);
            }
            t.rows().add(row);
        }
        return t;
    }

    private static int baseOid(PgConnectionHandle conn, int oid) {
        return oid;
    }
}
