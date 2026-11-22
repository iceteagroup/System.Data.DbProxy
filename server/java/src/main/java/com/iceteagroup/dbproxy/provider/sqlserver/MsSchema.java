// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlserver;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.WireStruct;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import com.iceteagroup.dbproxy.wire.WireWriter;
import com.iceteagroup.dbproxy.wire.WireReader;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * SqlClient's GetSchemaTable / GetColumnSchema (from the TDS column metadata, with browse-mode information when
 * KeyInfo was requested) and the GetSchema collections of its SqlMetaData.xml.
 */
final class MsSchema {
    private MsSchema() {
    }

    // ------------------------------------------------------------------ column metadata

    /** What SqlClient's _SqlMetaData holds for a column. */
    static final class ColMeta {
        String name;
        String typeName;
        int ordinal;
        int precision;
        int scale;
        boolean nullable;
        boolean identity;
        int updatability = 2;
        boolean browse;
        boolean hidden;
        boolean key;
        boolean expression;
        boolean differentName;
        String baseColumn;
        String server;
        String catalog;
        String schema;
        String table;
    }

    private static Object call(Object target, String method) {
        try {
            Method m = findMethod(target.getClass(), method);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (ReflectiveOperationException | RuntimeException ex) {
            return null;
        }
    }

    private static Method findMethod(Class<?> c, String name) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) if (m.getName().equals(name) && m.getParameterCount() == 0) return m;
        }
        throw new NoSuchMethodException(name);
    }

    private static Object[] driverColumns(ResultSet rs) {
        try {
            Object target = rs.unwrap(com.microsoft.sqlserver.jdbc.SQLServerResultSet.class);
            Field f = target.getClass().getDeclaredField("columns");
            f.setAccessible(true);
            return (Object[]) f.get(target);
        } catch (ReflectiveOperationException | RuntimeException | java.sql.SQLException ex) {
            return null;
        }
    }

    private static String emptyToNull(Object s) {
        return s instanceof String str && !str.isEmpty() ? str : null;
    }

    /** Captures the metadata of the current result set (at its start, as SqlClient keeps it). */
    static List<ColMeta> capture(ResultSet rs, String[] typeNames, boolean browse) {
        var list = new ArrayList<ColMeta>();
        try {
            ResultSetMetaData md = rs.getMetaData();
            Object[] cols = driverColumns(rs);
            for (int i = 0; i < typeNames.length; i++) {
                var c = new ColMeta();
                c.ordinal = i;
                c.name = md.getColumnLabel(i + 1);
                c.typeName = typeNames[i];
                c.precision = md.getPrecision(i + 1);
                c.scale = md.getScale(i + 1);
                c.nullable = md.isNullable(i + 1) != ResultSetMetaData.columnNoNulls;
                c.identity = md.isAutoIncrement(i + 1);
                c.browse = browse;
                if (cols != null && i < cols.length) {
                    Object col = cols[i];
                    Object ti = call(col, "getTypeInfo");
                    if (ti != null && call(ti, "getUpdatability") instanceof Integer u) c.updatability = u;
                    if (browse) {
                        c.hidden = Boolean.TRUE.equals(call(col, "isHidden"));
                        c.key = Boolean.TRUE.equals(call(col, "isKey"));
                        c.expression = Boolean.TRUE.equals(call(col, "isExpression"));
                        c.differentName = Boolean.TRUE.equals(call(col, "hasDifferentName"));
                        if (c.differentName) c.baseColumn = emptyToNull(call(col, "getBaseColumnName"));
                        Object id = call(col, "getTableName");
                        if (id != null) {
                            c.server = emptyToNull(call(id, "getServerName"));
                            c.catalog = emptyToNull(call(id, "getDatabaseName"));
                            c.schema = emptyToNull(call(id, "getSchemaName"));
                            c.table = emptyToNull(call(id, "getObjectName"));
                        }
                    }
                }
                list.add(c);
            }
        } catch (java.sql.SQLException ignored) {
            // no metadata
        }
        return list;
    }

    static int sqlDbType(String t) {
        return switch (t) {
            case "bigint" -> 0;
            case "binary" -> 1;
            case "bit" -> 2;
            case "char" -> 3;
            case "datetime" -> 4;
            case "decimal", "numeric" -> 5;
            case "float" -> 6;
            case "image" -> 7;
            case "int" -> 8;
            case "money" -> 9;
            case "nchar" -> 10;
            case "ntext" -> 11;
            case "nvarchar" -> 12;
            case "real" -> 13;
            case "uniqueidentifier" -> 14;
            case "smalldatetime" -> 15;
            case "smallint" -> 16;
            case "smallmoney" -> 17;
            case "text" -> 18;
            case "timestamp" -> 19;
            case "tinyint" -> 20;
            case "varbinary" -> 21;
            case "varchar" -> 22;
            case "sql_variant" -> 23;
            case "xml" -> 25;
            case "date" -> 31;
            case "time" -> 32;
            case "datetime2" -> 33;
            case "datetimeoffset" -> 34;
            default -> 29;
        };
    }

    static String providerSpecificType(String t) {
        return switch (t) {
            case "bigint" -> "System.Data.SqlTypes.SqlInt64";
            case "binary", "varbinary", "image", "timestamp" -> "System.Data.SqlTypes.SqlBinary";
            case "bit" -> "System.Data.SqlTypes.SqlBoolean";
            case "char", "varchar", "text", "nchar", "nvarchar", "ntext" -> "System.Data.SqlTypes.SqlString";
            case "datetime", "smalldatetime" -> "System.Data.SqlTypes.SqlDateTime";
            case "decimal", "numeric" -> "System.Data.SqlTypes.SqlDecimal";
            case "float" -> "System.Data.SqlTypes.SqlDouble";
            case "int" -> "System.Data.SqlTypes.SqlInt32";
            case "money", "smallmoney" -> "System.Data.SqlTypes.SqlMoney";
            case "real" -> "System.Data.SqlTypes.SqlSingle";
            case "uniqueidentifier" -> "System.Data.SqlTypes.SqlGuid";
            case "smallint" -> "System.Data.SqlTypes.SqlInt16";
            case "tinyint" -> "System.Data.SqlTypes.SqlByte";
            case "xml" -> "System.Data.SqlTypes.SqlXml";
            case "sql_variant" -> "System.Object";
            case "date", "datetime2" -> "System.DateTime";
            case "time" -> "System.TimeSpan";
            case "datetimeoffset" -> "System.DateTimeOffset";
            default -> "System.Object";
        };
    }

    private static boolean isMax(ColMeta c) {
        int limit = c.typeName.equals("nvarchar") || c.typeName.equals("nchar") ? 4000 : 8000;
        return c.precision > limit || c.precision <= 0;
    }

    static boolean isLong(ColMeta c) {
        return switch (c.typeName) {
            case "text", "ntext", "image", "xml" -> true;
            case "varchar", "nvarchar", "varbinary" -> isMax(c);
            default -> false;
        };
    }

    private static int timeLength(int scale) {
        return scale <= 2 ? 3 : scale <= 4 ? 4 : 5;
    }

    /** ColumnSize as SqlClient reports it. */
    static int columnSize(ColMeta c) {
        return switch (c.typeName) {
            case "int", "real", "smallmoney", "smalldatetime" -> 4;
            case "bigint", "float", "money", "datetime", "timestamp" -> 8;
            case "smallint" -> 2;
            case "tinyint", "bit" -> 1;
            case "decimal", "numeric" -> 17;
            case "uniqueidentifier" -> 16;
            case "date" -> 3;
            case "time" -> timeLength(c.scale);
            case "datetime2" -> timeLength(c.scale) + 3;
            case "datetimeoffset" -> timeLength(c.scale) + 5;
            case "sql_variant" -> 8016;
            case "text", "image", "xml" -> Integer.MAX_VALUE;
            case "ntext" -> 1073741823;
            default -> isMax(c) ? Integer.MAX_VALUE : c.precision;
        };
    }

    static int[] precisionScale(ColMeta c) {
        return switch (c.typeName) {
            case "int" -> new int[] {10, 255};
            case "bigint" -> new int[] {19, 255};
            case "smallint" -> new int[] {5, 255};
            case "tinyint" -> new int[] {3, 255};
            case "real" -> new int[] {7, 255};
            case "float" -> new int[] {15, 255};
            case "money" -> new int[] {19, 255};
            case "smallmoney" -> new int[] {10, 255};
            case "decimal", "numeric" -> new int[] {c.precision, c.scale};
            case "datetime" -> new int[] {23, 3};
            case "smalldatetime" -> new int[] {16, 0};
            case "date" -> new int[] {10, 255};
            case "time" -> new int[] {c.scale == 0 ? 8 : 9 + c.scale, c.scale};
            case "datetime2" -> new int[] {c.scale == 0 ? 19 : 20 + c.scale, c.scale};
            case "datetimeoffset" -> new int[] {c.scale == 0 ? 26 : 27 + c.scale, c.scale};
            default -> new int[] {255, 255};
        };
    }

    static WireTable schemaTable(List<ColMeta> cols, List<FieldInfo> fields) {
        var t = new WireTable("SchemaTable");
        t.column("ColumnName", "System.String").column("ColumnOrdinal", "System.Int32").column("ColumnSize", "System.Int32")
                .column("NumericPrecision", "System.Int16").column("NumericScale", "System.Int16").column("IsUnique", "System.Boolean")
                .column("IsKey", "System.Boolean").column("BaseServerName", "System.String").column("BaseCatalogName", "System.String")
                .column("BaseColumnName", "System.String").column("BaseSchemaName", "System.String").column("BaseTableName", "System.String")
                .column("DataType", "System.Type").column("AllowDBNull", "System.Boolean").column("ProviderType", "System.Int32")
                .column("IsAliased", "System.Boolean").column("IsExpression", "System.Boolean").column("IsIdentity", "System.Boolean")
                .column("IsAutoIncrement", "System.Boolean").column("IsRowVersion", "System.Boolean").column("IsHidden", "System.Boolean")
                .column("IsLong", "System.Boolean").column("IsReadOnly", "System.Boolean").column("ProviderSpecificDataType", "System.Type")
                .column("DataTypeName", "System.String").column("XmlSchemaCollectionDatabase", "System.String")
                .column("XmlSchemaCollectionOwningSchema", "System.String").column("XmlSchemaCollectionName", "System.String")
                .column("UdtAssemblyQualifiedName", "System.String").column("NonVersionedProviderType", "System.Int32")
                .column("IsColumnSet", "System.Boolean");
        for (ColMeta c : cols) {
            int[] ps = precisionScale(c);
            int pt = sqlDbType(c.typeName);
            boolean rowVersion = c.typeName.equals("timestamp");
            Object[] row = t.newRow();
            t.set(row, "ColumnName", c.name);
            t.set(row, "ColumnOrdinal", c.ordinal);
            t.set(row, "ColumnSize", columnSize(c));
            t.set(row, "NumericPrecision", (short) ps[0]);
            t.set(row, "NumericScale", (short) ps[1]);
            t.set(row, "IsUnique", rowVersion);
            t.set(row, "IsKey", c.browse ? c.key : null);
            t.set(row, "BaseServerName", c.server);
            t.set(row, "BaseCatalogName", c.catalog);
            t.set(row, "BaseColumnName", c.baseColumn != null ? c.baseColumn : c.name);
            t.set(row, "BaseSchemaName", c.schema);
            t.set(row, "BaseTableName", c.table);
            t.set(row, "DataType", new TypeRef(fields.get(c.ordinal).fieldType));
            t.set(row, "AllowDBNull", c.nullable);
            t.set(row, "ProviderType", pt);
            t.set(row, "IsAliased", c.browse ? c.differentName : null);
            t.set(row, "IsExpression", c.browse ? c.expression : null);
            t.set(row, "IsIdentity", c.identity);
            t.set(row, "IsAutoIncrement", c.identity);
            t.set(row, "IsRowVersion", rowVersion);
            t.set(row, "IsHidden", c.browse ? c.hidden : null);
            t.set(row, "IsLong", isLong(c));
            t.set(row, "IsReadOnly", c.updatability == 0);
            t.set(row, "ProviderSpecificDataType", new TypeRef(providerSpecificType(c.typeName)));
            t.set(row, "DataTypeName", c.typeName);
            t.set(row, "NonVersionedProviderType", pt);
            t.set(row, "IsColumnSet", false);
        }
        return t;
    }

    static List<ColumnInfo> columnSchema(List<ColMeta> cols, List<FieldInfo> fields) {
        var list = new ArrayList<ColumnInfo>();
        for (ColMeta c : cols) {
            var d = new ColumnInfo();
            int[] ps = precisionScale(c);
            d.allowDBNull = c.nullable;
            d.baseCatalogName = c.catalog;
            d.baseColumnName = c.baseColumn;
            d.baseSchemaName = c.schema;
            d.baseServerName = c.server;
            d.baseTableName = c.table;
            d.columnName = c.name;
            d.columnOrdinal = c.ordinal;
            d.columnSize = columnSize(c);
            d.isAutoIncrement = c.identity;
            d.isIdentity = c.identity;
            d.isLong = isLong(c);
            d.isUnique = c.typeName.equals("timestamp");
            d.isAliased = c.differentName;
            d.isExpression = c.expression;
            d.isHidden = c.hidden;
            d.isKey = c.key;
            d.isReadOnly = c.updatability == 0;
            d.numericPrecision = ps[0];
            d.numericScale = ps[1];
            d.dataType = fields.get(c.ordinal).fieldType;
            d.dataTypeName = c.typeName;
            list.add(d);
        }
        return list;
    }

    // ------------------------------------------------------------------ GetSchema (SqlMetaData.xml)

    private static Document metadata;

    private static synchronized Document metadata() throws Exception {
        if (metadata == null) {
            try (InputStream in = MsSchema.class.getResourceAsStream("SqlClientMetaData.xml")) {
                var f = DocumentBuilderFactory.newInstance();
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                f.setExpandEntityReferences(false);
                metadata = f.newDocumentBuilder().parse(in);
            }
        }
        return metadata;
    }

    private static List<Map<String, String>> rows(String tableElement) throws Exception {
        var list = new ArrayList<Map<String, String>>();
        Node table = metadata().getElementsByTagName(tableElement).item(0);
        if (table == null) return list;
        for (Node n = table.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element row)) continue;
            var map = new LinkedHashMap<String, String>();
            for (Node c = row.getFirstChild(); c != null; c = c.getNextSibling()) {
                if (c instanceof Element e) map.put(e.getTagName(), e.getTextContent());
            }
            list.add(map);
        }
        return list;
    }

    /** DbMetaDataFactory.SupportedByCurrentVersion: string comparison with the normalized server version. */
    private static boolean supported(Map<String, String> row, String version) {
        String min = row.get("MinimumVersion");
        if (min != null && version.compareToIgnoreCase(min) < 0) return false;
        String max = row.get("MaximumVersion");
        return max == null || version.compareToIgnoreCase(max) <= 0;
    }

    static WireTable getSchema(MsConnectionHandle conn, String collection, List<String> restrictions) throws Exception {
        String version = conn.serverVersion();
        String requested = collection == null ? "MetaDataCollections" : collection;
        Map<String, String> found = null;
        String exact = null;
        for (Map<String, String> row : rows("MetaDataCollectionsTable")) {
            String name = row.get("CollectionName");
            if (!name.equalsIgnoreCase(requested) || !supported(row, version)) continue;
            if (found == null || name.equals(requested)) {
                found = row;
                exact = name;
            }
        }
        if (found == null) throw ProxyException.clr("System.ArgumentException", "The requested collection (" + requested + ") is not defined.");
        int numberOfRestrictions = Integer.parseInt(found.get("NumberOfRestrictions"));
        if (restrictions != null && restrictions.size() > numberOfRestrictions) {
            throw ProxyException.clr("System.ArgumentException", "More restrictions were provided than the requested schema ('" + exact + "') supports.");
        }
        String mechanism = found.get("PopulationMechanism");
        if (exact.equals("DataTypes")) return dataTypes(conn);
        if ("DataTable".equals(mechanism)) return staticTable(found.get("PopulationString"), version, conn);
        return sqlCommand(conn, exact, found.get("PopulationString"), restrictions == null ? List.of() : restrictions, version);
    }

    private static WireTable staticTable(String name, String version, MsConnectionHandle conn) throws Exception {
        switch (name) {
            case "MetaDataCollections" -> {
                var t = new WireTable("MetaDataCollections").column("CollectionName", "System.String").column("NumberOfRestrictions", "System.Int32")
                        .column("NumberOfIdentifierParts", "System.Int32");
                for (Map<String, String> r : rows("MetaDataCollectionsTable")) {
                    if (!supported(r, version)) continue;
                    t.addRow(r.get("CollectionName"), Integer.parseInt(r.get("NumberOfRestrictions")), Integer.parseInt(r.get("NumberOfIdentifierParts")));
                }
                return t;
            }
            case "Restrictions" -> {
                var t = new WireTable("Restrictions").column("CollectionName", "System.String").column("RestrictionName", "System.String")
                        .column("ParameterName", "System.String").column("RestrictionDefault", "System.String").column("RestrictionNumber", "System.Int32");
                for (Map<String, String> r : rows("RestrictionsTable")) {
                    if (!supported(r, version)) continue;
                    t.addRow(r.get("CollectionName"), r.get("RestrictionName"), r.get("ParameterName"), r.get("RestrictionDefault"),
                            Integer.parseInt(r.get("RestrictionNumber")));
                }
                return t;
            }
            case "ReservedWords" -> {
                var t = new WireTable("ReservedWords").column("ReservedWord", "System.String");
                for (Map<String, String> r : rows("ReservedWordsTable")) t.addRow(r.get("ReservedWord"));
                return t;
            }
            default -> {
                var t = new WireTable("DataSourceInformation");
                Map<String, String> r = rows("DataSourceInformationTable").get(0);
                String[] cols = {"CompositeIdentifierSeparatorPattern", "DataSourceProductName", "DataSourceProductVersion",
                    "DataSourceProductVersionNormalized", "GroupByBehavior", "IdentifierPattern", "IdentifierCase", "OrderByColumnsInSelect",
                    "ParameterMarkerFormat", "ParameterMarkerPattern", "ParameterNameMaxLength", "ParameterNamePattern", "QuotedIdentifierPattern",
                    "QuotedIdentifierCase", "StatementSeparatorPattern", "StringLiteralPattern", "SupportedJoinOperators"};
                Object[] values = new Object[cols.length];
                for (int i = 0; i < cols.length; i++) {
                    String c = cols[i];
                    String type = switch (c) {
                        case "GroupByBehavior", "IdentifierCase", "QuotedIdentifierCase", "SupportedJoinOperators" -> "System.Object";
                        case "OrderByColumnsInSelect" -> "System.Boolean";
                        case "ParameterNameMaxLength" -> "System.Int32";
                        default -> "System.String";
                    };
                    t.column(c, type);
                    String v = c.equals("DataSourceProductVersion") || c.equals("DataSourceProductVersionNormalized") ? conn.serverVersion() : r.get(c);
                    values[i] = v == null ? null : switch (type) {
                        case "System.Boolean" -> Boolean.parseBoolean(v);
                        case "System.Int32", "System.Object" -> Integer.parseInt(v);
                        default -> v;
                    };
                }
                t.addRow(values);
                return t;
            }
        }
    }

    private static WireTable dataTypes(MsConnectionHandle conn) throws Exception {
        var t = new WireTable("DataTypes").column("TypeName", "System.String").column("ProviderDbType", "System.Int32")
                .column("ColumnSize", "System.Int64").column("CreateFormat", "System.String").column("CreateParameters", "System.String")
                .column("DataType", "System.String").column("IsAutoIncrementable", "System.Boolean").column("IsBestMatch", "System.Boolean")
                .column("IsCaseSensitive", "System.Boolean").column("IsFixedLength", "System.Boolean").column("IsFixedPrecisionScale", "System.Boolean")
                .column("IsLong", "System.Boolean").column("IsNullable", "System.Boolean").column("IsSearchable", "System.Boolean")
                .column("IsSearchableWithLike", "System.Boolean").column("IsUnsigned", "System.Boolean").column("MaximumScale", "System.Int16")
                .column("MinimumScale", "System.Int16").column("IsConcurrencyType", "System.Boolean").column("IsLiteralSupported", "System.Boolean")
                .column("LiteralPrefix", "System.String").column("LiteralSuffix", "System.String");
        String[][] types = {{"tinyint", "System.Byte"}, {"smallint", "System.Int16"}, {"int", "System.Int32"}, {"bigint", "System.Int64"},
            {"real", "System.Single"}, {"money", "System.Decimal"}, {"smallmoney", "System.Decimal"}, {"bit", "System.Boolean"},
            {"float", "System.Double"}, {"decimal", "System.Decimal"}, {"numeric", "System.Decimal"}, {"datetime", "System.DateTime"},
            {"smalldatetime", "System.DateTime"}, {"date", "System.DateTime"}, {"time", "System.TimeSpan"}, {"datetime2", "System.DateTime"},
            {"datetimeoffset", "System.DateTimeOffset"}, {"xml", "System.String"}, {"text", "System.String"}, {"ntext", "System.String"},
            {"image", "System.Byte[]"}, {"char", "System.String"}, {"nchar", "System.String"}, {"binary", "System.Byte[]"},
            {"varchar", "System.String"}, {"nvarchar", "System.String"}, {"varbinary", "System.Byte[]"}, {"uniqueidentifier", "System.Guid"},
            {"sql_variant", "System.Object"}, {"timestamp", "System.Byte[]"}};
        for (String[] ty : types) {
            Object[] row = t.newRow();
            t.set(row, "TypeName", ty[0]);
            t.set(row, "ProviderDbType", sqlDbType(ty[0]));
            t.set(row, "DataType", ty[1]);
            t.set(row, "IsNullable", true);
        }
        // CLR types of the server (geometry, geography, hierarchyid...) and table types, as SqlClient adds them.
        for (Object[] r : query(conn, "select assemblies.name, types.assembly_class, types.is_nullable from sys.assemblies as assemblies "
                + "join sys.assembly_types as types on assemblies.assembly_id = types.assembly_id", List.of()).rows()) {
            Object[] row = t.newRow();
            t.set(row, "TypeName", r[1] + ", " + r[0]);
            t.set(row, "ProviderDbType", 29);
        }
        for (Object[] r : query(conn, "select name, is_nullable, max_length from sys.types where is_table_type = 1", List.of()).rows()) {
            Object[] row = t.newRow();
            t.set(row, "TypeName", r[0]);
            t.set(row, "ProviderDbType", 30);
        }
        return t;
    }

    private static WireTable sqlCommand(MsConnectionHandle conn, String collection, String sql, List<String> restrictions, String version)
            throws Exception {
        var params = new ArrayList<String[]>();
        var restrictionRows = new ArrayList<Map<String, String>>();
        for (Map<String, String> r : rows("RestrictionsTable")) {
            if (r.get("CollectionName").equals(collection) && supported(r, version)) restrictionRows.add(r);
        }
        restrictionRows.sort((a, b) -> Integer.compare(Integer.parseInt(a.get("RestrictionNumber")), Integer.parseInt(b.get("RestrictionNumber"))));
        for (int i = 0; i < restrictionRows.size(); i++) {
            params.add(new String[] {restrictionRows.get(i).get("ParameterName"), i < restrictions.size() ? restrictions.get(i) : null});
        }
        WireTable t = query(conn, sql, params);
        return rename(t, collection);
    }

    private static WireTable rename(WireTable t, String name) {
        var r = new WireTable(name);
        for (var c : t.columns()) r.column(c.name(), c.clrType());
        r.rows().addAll(t.rows());
        return r;
    }

    /** Runs a query through the SqlClient emulation (sp_executesql with string parameters) into a table. */
    static WireTable query(MsConnectionHandle conn, String sql, List<String[]> params) throws Exception {
        var specs = new ArrayList<ParamSpec>();
        for (String[] p : params) {
            var s = new WireStruct();
            s.add(F.PARAM_NAME, p[0]);
            s.add(F.PARAM_VALUE, p[1] == null ? DbNull.INSTANCE : p[1]);
            specs.add(new ParamSpec(specs.size(), s));
        }
        var command = new CommandSpec(sql, CommandSpec.TEXT, 30, specs, CommandSpec.MODE_READER, 0, false, false);
        ProxyReader reader = conn.execute(command);
        var t = new WireTable("");
        try {
            for (FieldInfo f : reader.fields()) t.column(f.name, f.fieldType);
            var w = new WireWriter(256);
            while (reader.read()) {
                Object[] row = new Object[reader.fields().size()];
                for (int i = 0; i < row.length; i++) {
                    w.reset();
                    reader.writeCell(w, i);
                    row[i] = new WireReader(w.toByteArray()).readValue();
                }
                t.rows().add(row);
            }
        } finally {
            reader.close();
        }
        return t;
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
