// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.provider.mysql.MySchemaCollections.Collection;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.Int8;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.UInt16;
import com.iceteagroup.dbproxy.wire.WireValues.UInt32;
import com.iceteagroup.dbproxy.wire.WireValues.UInt64;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import com.iceteagroup.dbproxy.wire.WireValues.ValueError;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** MySqlConnection.GetSchema (MySqlConnector's SchemaProvider). */
final class MySchema {
    private MySchema() {
    }

    static WireTable getSchema(MyConnectionHandle conn, String collectionName, List<String> restrictions) throws Exception {
        String name = collectionName == null ? "MetaDataCollections" : collectionName;
        Collection collection = null;
        for (Collection c : MySchemaCollections.ALL) {
            if (c.name().equalsIgnoreCase(name)) {
                collection = c;
                break;
            }
        }
        if (collection == null) {
            throw ProxyException.clr("System.ArgumentException", "Invalid collection name: '" + name + "'. (Parameter 'collectionName')");
        }
        List<String> r = restrictions == null ? List.of() : restrictions;
        if (collection.maxRestrictions() == 0 && !r.isEmpty()) {
            throw ProxyException.clr("System.ArgumentException", "restrictionValues is not supported for schema '" + collection.name()
                    + "'. (Parameter 'restrictionValues')");
        }
        if (collection.maxRestrictions() > 0 && r.size() > collection.maxRestrictions()) {
            throw ProxyException.clr("System.ArgumentException", "More than " + collection.maxRestrictions() + " restrictionValues are not supported for schema '"
                    + collection.name() + "'. (Parameter 'restrictionValues')");
        }
        var columns = new ArrayList<String[]>(List.of(collection.columns()));
        if (collection.name().equals("Columns")) {
            for (String optional : new String[] {"GENERATION_EXPRESSION", "SRS_ID"}) {
                var q = "SELECT 1 FROM INFORMATION_SCHEMA.COLUMNS WHERE table_schema = 'information_schema' AND table_name = 'COLUMNS' AND column_name = '"
                        + optional + "';";
                if (conn.query(q).isEmpty()) columns.removeIf(c -> c[0].equals(optional));
            }
        }
        var t = new WireTable(collection.name());
        for (String[] c : columns) t.column(c[0], c[1]);
        switch (collection.fill()) {
            case STATIC -> {
                for (Object[] row : collection.rows()) t.addRow(row.clone());
            }
            case TABLE -> {
                var sql = new StringBuilder("SELECT ");
                for (int i = 0; i < columns.size(); i++) sql.append(i == 0 ? "" : ", ").append(columns.get(i)[0]);
                sql.append(" FROM INFORMATION_SCHEMA.").append(collection.source());
                var where = new ArrayList<String>();
                String[] rc = collection.restrictionColumns();
                for (int i = 0; i < rc.length && i < r.size(); i++) {
                    String v = r.get(i);
                    if (v == null || v.isEmpty()) continue;
                    var cond = new StringBuilder(rc[i]).append(" = ");
                    MySqlText.appendString(cond, v, conn.noBackslashEscapes());
                    where.add(cond.toString());
                }
                if (!where.isEmpty()) sql.append(" WHERE ").append(String.join(" AND ", where));
                fill(conn, t, sql.toString());
            }
            case CUSTOM -> custom(conn, collection.source(), t, r);
        }
        return t;
    }

    private static void fill(MyConnectionHandle conn, WireTable t, String sql) throws Exception {
        for (Object[] row : conn.query(sql)) {
            var values = new Object[t.columns().size()];
            for (int i = 0; i < values.length && i < row.length; i++) values[i] = convert(row[i], t.columns().get(i).clrType());
            t.addRow(values);
        }
    }

    private static String like(MyConnectionHandle conn, List<String> r, int index, String column) {
        if (r.size() <= index || r.get(index) == null || r.get(index).isEmpty()) return "";
        var sb = new StringBuilder(" AND ").append(column).append(" LIKE ");
        MySqlText.appendString(sb, r.get(index), conn.noBackslashEscapes());
        return sb.toString();
    }

    private static void custom(MyConnectionHandle conn, String which, WireTable t, List<String> r) throws Exception {
        switch (which) {
            case "DoFillDataSourceInformation" -> {
                int[] v = conn.version;
                String normalized = String.format(Locale.ROOT, "%02d.%02d.%04d", v[0], v[1], v[2]);
                t.addRow("\\.", "MySQL", conn.serverVersion, normalized, 2,
                        "(^\\[\\p{Lo}\\p{Lu}\\p{Ll}_@#][\\p{Lo}\\p{Lu}\\p{Ll}\\p{Nd}@$#_]*$)|(^\\[[^\\]\\0]|\\]\\]+\\]$)|(^\\\"[^\\\"\\0]|\\\"\\\"+\\\"$)", 1,
                        false, "{0}", "(@[A-Za-z0-9_$#]*)", 128, "(([^\\`]|\\`\\`)*)", 2,
                        "^[\\p{Lo}\\p{Lu}\\p{Ll}\\p{Lm}_@#][\\p{Lo}\\p{Lu}\\p{Ll}\\p{Lm}\\p{Nd}\\uff3f_@#\\$]*(?=\\s+|$)", ";", "'(([^']|'')*)'", 15);
            }
            case "DoFillDataTypes" -> dataTypes(t);
            case "DoFillReservedWords" -> {
                for (String w : MySchemaCollections.RESERVED_WORDS) t.addRow(w);
            }
            case "DoFillProcessList" -> fill(conn, t, conn.mariaDb || conn.version[0] < 8
                    ? "SELECT ID, USER, HOST, DB, COMMAND, TIME, STATE, INFO FROM INFORMATION_SCHEMA.PROCESSLIST;"
                    : "SELECT ID, USER, HOST, DB, COMMAND, TIME, STATE, INFO FROM performance_schema.processlist;");
            case "DoFillForeignKeys" -> fill(conn, t, """
                    SELECT rc.constraint_catalog, rc.constraint_schema, rc.constraint_name,
                    	kcu.table_catalog, kcu.table_schema,
                    	rc.table_name, rc.match_option, rc.update_rule, rc.delete_rule,
                    	NULL as referenced_table_catalog, kcu.referenced_table_schema, rc.referenced_table_name
                    FROM INFORMATION_SCHEMA.REFERENTIAL_CONSTRAINTS rc
                    LEFT JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE kcu
                    	ON kcu.constraint_catalog = rc.constraint_catalog
                    	AND kcu.constraint_schema = rc.constraint_schema
                    	AND kcu.table_name = rc.table_name
                    	AND kcu.constraint_name = rc.constraint_name
                    WHERE kcu.ORDINAL_POSITION = 1""" + like(conn, r, 1, "rc.constraint_schema") + like(conn, r, 2, "rc.table_name")
                    + like(conn, r, 3, "rc.constraint_name"));
            case "DoFillIndexes" -> fill(conn, t, """
                    SELECT null AS INDEX_CATALOG, INDEX_SCHEMA,
                    	INDEX_NAME, TABLE_NAME,
                    	!NON_UNIQUE as `UNIQUE`,
                    	INDEX_NAME='PRIMARY' as `PRIMARY`,
                    	INDEX_TYPE as TYPE, COMMENT
                    FROM INFORMATION_SCHEMA.STATISTICS
                    WHERE SEQ_IN_INDEX=1""" + like(conn, r, 1, "INDEX_SCHEMA") + like(conn, r, 2, "TABLE_NAME") + like(conn, r, 3, "INDEX_NAME"));
            case "DoFillIndexColumns" -> fill(conn, t, """
                    SELECT null AS INDEX_CATALOG, INDEX_SCHEMA,
                    	INDEX_NAME, TABLE_NAME,
                    	COLUMN_NAME,
                    	SEQ_IN_INDEX as `ORDINAL_POSITION`,
                    	COLLATION as SORT_ORDER
                    FROM INFORMATION_SCHEMA.STATISTICS
                    WHERE 1=1""" + like(conn, r, 1, "INDEX_SCHEMA") + like(conn, r, 2, "TABLE_NAME") + like(conn, r, 3, "INDEX_NAME")
                    + like(conn, r, 4, "COLUMN_NAME"));
            default -> throw new IllegalStateException("Unknown schema collection filler " + which);
        }
    }

    /** SchemaProvider.DoFillDataTypes. */
    private static void dataTypes(WireTable t) {
        var clrTypes = new HashSet<String>();
        for (MyTypes.Meta m : MyTypes.METADATA) {
            int db = m.dbType();
            if (db == MyTypes.DECIMAL || db == MyTypes.NEWDATE || db == MyTypes.NULL || db == MyTypes.VARSTRING) continue;
            if (db == MyTypes.BOOL && m.unsigned()) continue;
            String clr = m.clrType();
            String name = db == MyTypes.GUID ? "GUID" : db == MyTypes.BOOL ? "BOOL" : m.dataTypeName();
            boolean autoIncrementable = db == MyTypes.BYTE || db == MyTypes.INT16 || db == MyTypes.INT24 || db == MyTypes.INT32 || db == MyTypes.INT64
                    || db == MyTypes.UBYTE || db == MyTypes.UINT16 || db == MyTypes.UINT24 || db == MyTypes.UINT32 || db == MyTypes.UINT64;
            boolean bestMatch = clrTypes.add(clr);
            boolean fixedLength = autoIncrementable || db == MyTypes.DATE || db == MyTypes.DATETIME || db == MyTypes.TIME || db == MyTypes.TIMESTAMP
                    || db == MyTypes.DOUBLE || db == MyTypes.FLOAT || db == MyTypes.YEAR || db == MyTypes.GUID || db == MyTypes.BOOL;
            boolean fixedPrecisionScale = fixedLength || db == MyTypes.BIT || db == MyTypes.NEWDECIMAL;
            boolean isLong = db == MyTypes.BLOB || db == MyTypes.MEDIUMBLOB || db == MyTypes.LONGBLOB;
            String[] create = m.create().split(";", -1);
            t.addRow(name, db, m.columnSize(), create[0], create.length == 1 ? null : create[1], clr, autoIncrementable, bestMatch, false, fixedLength,
                    fixedPrecisionScale, isLong, true, !clr.equals("System.Byte[]"), clr.equals("System.String"), m.unsigned(), null, null, null, true,
                    null, null, null);
        }
    }

    /** DataTable's conversion of a GetValues value into a column of the given type (IConvertible, invariant culture). */
    static Object convert(Object v, String clrType) {
        if (v == null || v instanceof DbNull) return DbNull.INSTANCE;
        if (v instanceof ValueError) return DbNull.INSTANCE;
        try {
            return switch (clrType) {
                case "System.String" -> v instanceof String ? v : v instanceof byte[] b ? new String(b, java.nio.charset.StandardCharsets.UTF_8) : text(v);
                case "System.Int32" -> (int) integer(v).longValue();
                case "System.UInt32" -> new UInt32(integer(v).longValue());
                case "System.Int64" -> integer(v).longValue();
                case "System.UInt64" -> new UInt64(integer(v).longValue());
                case "System.Int16" -> (short) integer(v).longValue();
                case "System.Boolean" -> v instanceof Boolean b ? b : integer(v).signum() != 0;
                case "System.Decimal" -> v instanceof BigDecimal d ? d : new BigDecimal(integer(v));
                case "System.DateTime" -> v instanceof DateTimeValue ? v : DbNull.INSTANCE;
                default -> v;
            };
        } catch (RuntimeException ex) {
            return DbNull.INSTANCE;
        }
    }

    private static String text(Object v) {
        return switch (v) {
            case UInt8 b -> Integer.toString(b.value());
            case Int8 b -> Integer.toString(b.value());
            case UInt16 s -> Integer.toString(s.value());
            case UInt32 i -> Long.toString(i.value());
            case UInt64 l -> Long.toUnsignedString(l.bits());
            case BigDecimal d -> d.toPlainString();
            case Boolean b -> b ? "True" : "False";
            case TimeSpanValue ts -> NetFormat.timeSpan(ts.ticks());
            default -> String.valueOf(v);
        };
    }

    private static BigInteger integer(Object v) {
        return switch (v) {
            case Long l -> BigInteger.valueOf(l);
            case Integer i -> BigInteger.valueOf(i);
            case Short s -> BigInteger.valueOf(s);
            case Int8 b -> BigInteger.valueOf(b.value());
            case UInt8 b -> BigInteger.valueOf(b.value());
            case UInt16 s -> BigInteger.valueOf(s.value());
            case UInt32 i -> BigInteger.valueOf(i.value());
            case UInt64 l -> new BigInteger(Long.toUnsignedString(l.bits()));
            case Boolean b -> b ? BigInteger.ONE : BigInteger.ZERO;
            case BigDecimal d -> d.setScale(0, java.math.RoundingMode.HALF_EVEN).toBigInteger();
            case String s -> new BigInteger(s.trim());
            default -> throw new IllegalArgumentException("not convertible");
        };
    }
}
