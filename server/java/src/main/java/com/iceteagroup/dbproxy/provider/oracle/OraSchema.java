// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.oracle;

import com.iceteagroup.dbproxy.config.Json;
import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import oracle.jdbc.OraclePreparedStatement;
import oracle.jdbc.OracleResultSet;

/**
 * Schema information as ODP.NET (Oracle.ManagedDataAccess.Core 23) produces it:
 * <ul>
 * <li>GetSchemaTable / GetColumnSchema: from the statement's describe information, base table and column names from
 * the SELECT text (single-table queries, as ODP.NET reports them) and, from the data dictionary, the character
 * semantics and identity of base columns (ojdbc does not report them) and, for KeyInfo and GetColumnSchema, the
 * table's primary key and unique constraints;</li>
 * <li>GetSchema: ODP.NET's collections as observed with ODP.NET 23.26 (odpnet-schema.json): the static ones are
 * returned as they are, the others run their population SELECT with the restrictions bound by name.</li>
 * </ul>
 */
final class OraSchema {
    private OraSchema() {
    }

    private static final int INT_MAX = Integer.MAX_VALUE;

    /** What the data dictionary says about the columns of a table. */
    static final class Dictionary {
        final Map<String, Boolean> byteSemantic = new HashMap<>();
        /** Identity columns: 0 Always, 1 ByDefaultOnNull, 2 ByDefault (OracleIdentityType). */
        final Map<String, Integer> identity = new HashMap<>();
        final Set<String> key = new HashSet<>();
        final Set<String> unique = new HashSet<>();
    }

    private static Dictionary dictionary(OraConnectionHandle conn, String schema, String table) {
        var d = new Dictionary();
        if (table == null) return d;
        var c = conn.connection();
        try (PreparedStatement ps = c.prepareStatement("SELECT c.COLUMN_NAME, c.CHAR_USED, c.DEFAULT_ON_NULL, i.GENERATION_TYPE "
                + "FROM ALL_TAB_COLUMNS c LEFT JOIN ALL_TAB_IDENTITY_COLS i ON i.OWNER = c.OWNER AND i.TABLE_NAME = c.TABLE_NAME "
                + "AND i.COLUMN_NAME = c.COLUMN_NAME WHERE c.TABLE_NAME = ? AND c.OWNER = NVL(?, SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA'))")) {
            ps.setString(1, table);
            ps.setString(2, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String column = rs.getString(1);
                    String charUsed = rs.getString(2);
                    if (charUsed != null) d.byteSemantic.put(column, !charUsed.equals("C"));
                    String generation = rs.getString(4);
                    if (generation != null) {
                        boolean onNull = "YES".equals(rs.getString(3));
                        d.identity.put(column, generation.equals("ALWAYS") ? 0 : onNull ? 1 : 2);
                    }
                }
            }
        } catch (SQLException ignored) {
            // no dictionary information
        }
        return d;
    }

    /** The primary-key and unique columns of the table ODP.NET names as base table. */
    private static void keys(OraConnectionHandle conn, String schema, String table, Dictionary d) {
        var c = conn.connection();
        try (PreparedStatement ps = c.prepareStatement("SELECT c.CONSTRAINT_TYPE, cc.COLUMN_NAME, "
                + "(SELECT COUNT(*) FROM ALL_CONS_COLUMNS x WHERE x.OWNER = c.OWNER AND x.CONSTRAINT_NAME = c.CONSTRAINT_NAME) AS N "
                + "FROM ALL_CONSTRAINTS c JOIN ALL_CONS_COLUMNS cc ON cc.OWNER = c.OWNER AND cc.CONSTRAINT_NAME = c.CONSTRAINT_NAME "
                + "WHERE c.CONSTRAINT_TYPE IN ('P', 'U') AND c.TABLE_NAME = ? AND c.OWNER = NVL(?, SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA'))")) {
            ps.setString(1, table);
            ps.setString(2, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString(1);
                    String column = rs.getString(2);
                    if ("P".equals(type)) d.key.add(column);
                    if (rs.getInt(3) == 1) d.unique.add(column);
                }
            }
        } catch (SQLException ignored) {
            // no key information
        }
    }

    // ------------------------------------------------------------------ columns

    static int columnSize(OraColumn c) {
        return switch (c.oracleType) {
            case "NUMBER", "FLOAT" -> 22;
            case "BINARY_FLOAT" -> 4;
            case "BINARY_DOUBLE" -> 8;
            case "VARCHAR2", "VARCHAR", "CHAR", "NVARCHAR2", "NCHAR", "RAW" -> c.precision;
            case "DATE" -> 7;
            case "TIMESTAMP", "TIMESTAMP WITH LOCAL TIME ZONE", "INTERVALDS", "INTERVAL DAY TO SECOND" -> 11;
            case "TIMESTAMP WITH TIME ZONE" -> 13;
            case "INTERVALYM", "INTERVAL YEAR TO MONTH" -> 5;
            case "BOOLEAN" -> 1;
            case "ROWID", "UROWID" -> 18;
            case "JSON" -> 33554432;
            default -> INT_MAX;
        };
    }

    static boolean isLong(OraColumn c) {
        return switch (c.oracleType) {
            case "CLOB", "NCLOB", "BLOB", "BFILE", "LONG", "LONG RAW", "JSON", "XMLTYPE", "SYS.XMLTYPE" -> true;
            default -> false;
        };
    }

    private static boolean isNumber(OraColumn c) {
        return c.oracleType.equals("NUMBER") || c.oracleType.equals("FLOAT");
    }

    /** NumericPrecision / NumericScale of the schema table. */
    static Short[] numeric(OraColumn c) {
        int p = c.precision;
        int s = c.scale;
        if (isNumber(c)) {
            if (s == -127) return new Short[] {(short) (p == 0 ? 38 : OraColumn.floatDigits(p)), 127};
            if (p == 0) return new Short[] {38, 127};
            return new Short[] {(short) p, (short) s};
        }
        return switch (c.oracleType) {
            case "TIMESTAMP", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITH LOCAL TIME ZONE" -> new Short[] {null, (short) s};
            case "INTERVALYM", "INTERVAL YEAR TO MONTH" -> new Short[] {(short) p, null};
            case "INTERVALDS", "INTERVAL DAY TO SECOND" -> new Short[] {(short) p, (short) s};
            default -> new Short[] {null, null};
        };
    }

    /** DatabaseColumnDefinition: the column's Oracle type as JSON. */
    static String columnDefinition(OraColumn c, boolean byteSemantic) {
        int p = c.precision;
        int s = c.scale;
        var sb = new StringBuilder("{\"columnName\":").append(Json.quote(c.name));
        String def;
        switch (c.oracleType) {
            case "NUMBER", "FLOAT" -> {
                if (s == -127 && p > 0) {
                    sb.append(",\"type\":\"FLOAT\",\"precision\":").append(p).append(",\"scale\":").append(s);
                    def = "FLOAT(" + p + ")";
                } else {
                    sb.append(",\"type\":\"NUMBER\",\"precision\":").append(p).append(",\"scale\":").append(s);
                    def = p == 0 ? "NUMBER" : s == 0 ? "NUMBER(" + p + ")" : "NUMBER(" + p + "," + s + ")";
                }
            }
            case "VARCHAR2", "VARCHAR", "CHAR" -> {
                String t = c.oracleType.equals("CHAR") ? "CHAR" : "VARCHAR2";
                sb.append(",\"type\":\"").append(t).append("\",\"size\":").append(p).append(",\"isByteSemantic\":").append(byteSemantic);
                def = t + "(" + p + (byteSemantic ? "" : " CHAR") + ")";
            }
            case "NVARCHAR2", "NCHAR" -> {
                sb.append(",\"type\":\"").append(c.oracleType).append("\",\"size\":").append(p);
                def = c.oracleType + "(" + p + ")";
            }
            case "RAW" -> {
                sb.append(",\"type\":\"RAW\",\"size\":").append(p);
                def = "RAW(" + p + ")";
            }
            case "TIMESTAMP" -> {
                sb.append(",\"type\":\"TIMESTAMP\",\"scale\":").append(s);
                def = "TIMESTAMP(" + s + ")";
            }
            case "TIMESTAMP WITH TIME ZONE" -> {
                sb.append(",\"type\":\"TIMESTAMP WITH TIME ZONE\",\"scale\":").append(s);
                def = "TIMESTAMP(" + s + ") WITH TIME ZONE";
            }
            case "TIMESTAMP WITH LOCAL TIME ZONE" -> {
                sb.append(",\"type\":\"TIMESTAMP WITH LOCAL TIME ZONE\",\"scale\":").append(s);
                def = "TIMESTAMP(" + s + ") WITH LOCAL TIME ZONE";
            }
            case "INTERVALYM", "INTERVAL YEAR TO MONTH" -> {
                sb.append(",\"type\":\"INTERVAL YEAR TO MONTH\",\"precision\":").append(p);
                def = "INTERVAL YEAR(" + p + ") TO MONTH";
            }
            case "INTERVALDS", "INTERVAL DAY TO SECOND" -> {
                sb.append(",\"type\":\"INTERVAL DAY TO SECOND\",\"precision\":").append(p).append(",\"scale\":").append(s);
                def = "INTERVAL DAY(" + p + ") TO SECOND(" + s + ")";
            }
            default -> {
                String t = c.oracleType.equals("SYS.XMLTYPE") ? "XMLTYPE" : c.oracleType.isEmpty() ? "UNDEFINED" : c.oracleType;
                sb.append(",\"type\":").append(Json.quote(t));
                def = t;
            }
        }
        return sb.append(",\"columnDefinition\":").append(Json.quote(def)).append('}').toString();
    }

    /** One row of the schema table. */
    record Row(String columnName, int ordinal, int size, Short precision, Short scale, boolean isUnique, boolean isKey, String baseColumn,
            String baseSchema, String baseTable, String dataType, int providerType, boolean allowDbNull, boolean isAliased, boolean isByteSemantic,
            boolean isExpression, boolean isReadOnly, boolean isLong, boolean isIdentity, Integer identityType, boolean isFloatingPoint,
            String definition) {
    }

    static List<Row> rows(OraConnectionHandle conn, OraReader reader, boolean withKeys) {
        OraSql.Analysis analysis = OraSql.analyzeSelect(reader.sql);
        if (analysis == null) analysis = new OraSql.Analysis(List.of(), null, null, null, null);
        List<OraColumn> columns = reader.columns;
        // expand * items against the described columns
        var items = new ArrayList<OraSql.Item>();
        int k = 0;
        for (OraSql.Item item : analysis.items()) {
            if (item.star()) {
                int others = analysis.items().size() - 1;
                int count = Math.max(columns.size() - others, 0);
                for (int j = 0; j < count; j++) {
                    String name = k + j < columns.size() ? columns.get(k + j).name : null;
                    items.add(new OraSql.Item(name, null, false, false, false));
                }
                k += count;
            } else {
                items.add(item);
                k++;
            }
        }
        Dictionary dict = dictionary(conn, analysis.realSchema(), analysis.realTable());
        boolean keys = withKeys && analysis.table() != null;
        if (keys) keys(conn, analysis.schema(), analysis.table(), dict);
        var rows = new ArrayList<Row>();
        for (int i = 0; i < columns.size(); i++) {
            OraColumn c = columns.get(i);
            OraSql.Item item = items.size() == columns.size() ? items.get(i) : new OraSql.Item(null, null, true, false, false);
            Short[] numeric = numeric(c);
            String base = item.base();
            boolean fromTable = base != null && !item.rowid();
            Integer identityType = fromTable ? dict.identity.get(base) : null;
            boolean identity = identityType != null;
            boolean charType = c.oracleType.equals("VARCHAR2") || c.oracleType.equals("VARCHAR") || c.oracleType.equals("CHAR");
            boolean byteSemantic = fromTable ? dict.byteSemantic.getOrDefault(base, true) : true;
            boolean floating = (isNumber(c) && c.scale == -127) || c.oracleType.equals("BINARY_FLOAT") || c.oracleType.equals("BINARY_DOUBLE");
            boolean isKey = keys && fromTable && dict.key.contains(base);
            boolean isUnique = keys && (fromTable && dict.unique.contains(base) || fromTable && dict.key.contains(base) && dict.key.size() == 1);
            rows.add(new Row(c.name, i, columnSize(c), numeric[0], numeric[1], isUnique, isKey, base, fromTable ? analysis.schema() : null,
                    fromTable ? analysis.table() : null, c.field.fieldType, OraColumn.PROVIDER_TYPE.getOrDefault(c.dataTypeName, 126), c.nullable,
                    item.alias() != null, charType && byteSemantic, item.expression(), item.expression(), isLong(c), identity, identityType, floating,
                    columnDefinition(c, byteSemantic)));
        }
        return rows;
    }

    static WireTable schemaTable(OraConnectionHandle conn, OraReader reader, boolean withKeys) {
        var t = new WireTable("SchemaTable");
        t.column("ColumnName", "System.String").column("ColumnOrdinal", "System.Int32").column("ColumnSize", "System.Int32")
                .column("NumericPrecision", "System.Int16").column("NumericScale", "System.Int16").column("IsUnique", "System.Boolean")
                .column("IsKey", "System.Boolean").column("IsRowID", "System.Boolean").column("BaseColumnName", "System.String")
                .column("BaseSchemaName", "System.String").column("BaseTableName", "System.String").column("DataType", "System.Type")
                .column("ProviderType", "Oracle.ManagedDataAccess.Client.OracleDbType").column("AllowDBNull", "System.Boolean")
                .column("IsAliased", "System.Boolean").column("IsByteSemantic", "System.Boolean").column("IsExpression", "System.Boolean")
                .column("IsHidden", "System.Boolean").column("IsReadOnly", "System.Boolean").column("IsLong", "System.Boolean")
                .column("UdtTypeName", "System.String").column("IsAutoIncrement", "System.Boolean").column("IsIdentity", "System.Boolean")
                .column("IdentityType", "Oracle.ManagedDataAccess.Types.OracleIdentityType").column("IsValueLob", "System.Boolean")
                .column("DomainSchema", "System.String").column("DomainName", "System.String").column("Annotations", "System.String")
                .column("VectorDimensions", "System.Int32").column("IsFloatingPointNumber", "System.Boolean")
                .column("VectorType", "Oracle.ManagedDataAccess.Client.OracleVectorType").column("DatabaseColumnDefinition", "System.String");
        for (Row r : rows(conn, reader, withKeys)) {
            t.addRow(r.columnName(), r.ordinal(), r.size(), r.precision(), r.scale(), r.isUnique(), r.isKey(), false, r.baseColumn(), r.baseSchema(),
                    r.baseTable(), new TypeRef(r.dataType()), r.providerType(), r.allowDbNull(), r.isAliased(), r.isByteSemantic(), r.isExpression(),
                    false, r.isReadOnly(), r.isLong(), null, r.isIdentity(), r.isIdentity(), r.identityType(), false, null, null, null, null,
                    r.isFloatingPoint(), null, r.definition());
        }
        return t;
    }

    /** GetColumnSchema: DbColumns built from the schema table (with key information, as ODP.NET does). */
    static List<ColumnInfo> columnSchema(OraConnectionHandle conn, OraReader reader) {
        var list = new ArrayList<ColumnInfo>();
        for (Row r : rows(conn, reader, true)) {
            var c = new ColumnInfo();
            c.allowDBNull = r.allowDbNull();
            c.baseColumnName = r.baseColumn();
            c.baseSchemaName = r.baseSchema();
            c.baseTableName = r.baseTable();
            c.columnName = r.columnName();
            c.columnOrdinal = r.ordinal();
            c.columnSize = r.size();
            c.dataType = r.dataType();
            c.isAliased = r.isAliased();
            c.isAutoIncrement = r.isIdentity();
            c.isExpression = r.isExpression();
            c.isHidden = false;
            c.isIdentity = r.isIdentity();
            c.isKey = r.isKey();
            c.isLong = r.isLong();
            c.isReadOnly = r.isReadOnly();
            c.isUnique = r.isUnique();
            list.add(c);
        }
        return list;
    }

    // ------------------------------------------------------------------ GetSchema

    private static volatile Map<String, Object> definitions;

    @SuppressWarnings("unchecked")
    static Map<String, Object> definitions() {
        Map<String, Object> d = definitions;
        if (d == null) {
            try (InputStream in = OraSchema.class.getResourceAsStream("odpnet-schema.json")) {
                if (in == null) throw new IllegalStateException("odpnet-schema.json is missing from the class path");
                d = (Map<String, Object>) Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ex) {
                throw new IllegalStateException("Cannot read odpnet-schema.json", ex);
            }
            definitions = d;
        }
        return d;
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> rowsOf(Map<String, Object> def) {
        return (List<List<Object>>) def.get("rows");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> def(String key) {
        return (Map<String, Object>) definitions().get(key);
    }

    private static Object staticCell(Object v, String type) {
        if (v == null) return DbNull.INSTANCE;
        String s = v.toString();
        return switch (type) {
            case "System.Boolean" -> s.equalsIgnoreCase("true");
            case "System.Int16" -> Short.parseShort(s);
            case "System.Int32" -> Integer.parseInt(s);
            case "System.Int64" -> Long.parseLong(s);
            default -> s;
        };
    }

    @SuppressWarnings("unchecked")
    private static WireTable staticTable(Map<String, Object> def, Map<String, String> overrides) {
        var t = new WireTable((String) def.get("table"));
        var columns = (List<List<Object>>) def.get("columns");
        for (List<Object> c : columns) t.column((String) c.get(0), (String) c.get(1));
        for (List<Object> r : rowsOf(def)) {
            var row = new Object[columns.size()];
            for (int i = 0; i < row.length; i++) {
                String name = (String) columns.get(i).get(0);
                Object v = overrides.containsKey(name) ? overrides.get(name) : r.get(i);
                row[i] = staticCell(v, (String) columns.get(i).get(1));
            }
            t.addRow(row);
        }
        return t;
    }

    static String normalizedVersion(String v) {
        var parts = new ArrayList<String>();
        for (String p : v.split("\\.")) parts.add(p.length() < 2 ? "0".repeat(2 - p.length()) + p : p);
        return String.join(".", parts);
    }

    private static final Pattern BIND_NAME = Pattern.compile(":([A-Za-z_][A-Za-z0-9_]*)");

    static WireTable getSchema(OraConnectionHandle conn, String collection, List<String> restrictions) throws Exception {
        String name = collection == null ? "MetaDataCollections" : collection;
        List<Object> entry = null;
        for (List<Object> r : rowsOf(def("MetaDataCollections"))) {
            if (((String) r.get(0)).equalsIgnoreCase(name)) {
                entry = r;
                break;
            }
        }
        if (entry == null) throw OraParams.argument("ORA-50017: The requested collection '" + name + "' is not defined");
        String key = (String) entry.get(0);
        int numberOfRestrictions = Integer.parseInt(entry.get(1).toString());
        String mechanism = (String) entry.get(3);
        String population = (String) entry.get(4);
        if (mechanism.equals("DataTable")) {
            if (key.equals("DataSourceInformation")) {
                return staticTable(def(key), Map.of("DataSourceProductVersion", conn.serverVersion, "DataSourceProductVersionNormalized",
                        normalizedVersion(conn.serverVersion)));
            }
            return staticTable(def(key), Map.of());
        }
        List<String> given = restrictions == null ? List.of() : restrictions;
        if (given.size() > numberOfRestrictions) {
            throw ProxyException.invalidOperation("ORA-50019: The Schema '" + key + "' does not support more than '" + numberOfRestrictions
                    + "' restrictions");
        }
        var used = new HashSet<String>();
        Matcher m = BIND_NAME.matcher(population);
        while (m.find()) used.add(m.group(1).toUpperCase(Locale.ROOT));
        var binds = new java.util.LinkedHashMap<String, String>();
        for (List<Object> r : rowsOf(def("Restrictions"))) {
            if (!key.equals(r.get(0))) continue;
            String parameter = (String) r.get(2);
            int index = Integer.parseInt(r.get(4).toString()) - 1;
            if (!used.contains(parameter.toUpperCase(Locale.ROOT))) continue;
            binds.put(parameter, index < given.size() ? given.get(index) : null);
        }
        var c = conn.connection();
        try (PreparedStatement ps = c.prepareStatement(population)) {
            ps.setEscapeProcessing(false);
            var ops = ps.unwrap(OraclePreparedStatement.class);
            for (var b : binds.entrySet()) {
                if (b.getValue() == null) ops.setNullAtName(b.getKey(), Types.VARCHAR);
                else ops.setStringAtName(b.getKey(), b.getValue());
            }
            try (ResultSet rs = ps.executeQuery()) {
                var ors = rs.unwrap(OracleResultSet.class);
                List<OraColumn> columns = OraColumn.of(rs.getMetaData());
                var t = new WireTable(key);
                for (OraColumn col : columns) t.column(col.name, col.field.fieldType);
                while (rs.next()) {
                    var row = new Object[columns.size()];
                    for (int i = 0; i < row.length; i++) row[i] = columns.get(i).read(ors, i + 1, conn);
                    t.addRow(row);
                }
                return t;
            }
        }
    }
}
