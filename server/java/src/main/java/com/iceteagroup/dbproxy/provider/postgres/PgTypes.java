// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The PostgreSQL type catalog as Npgsql sees it. Npgsql loads the catalog once per data source (connection string)
 * and keeps it: a type created later is unknown to it ("-.-", and reading it fails). This class reproduces that
 * with one snapshot per target, user and database.
 */
final class PgTypes {
    record PgType(int oid, String name, String schema, char typtype, int elemOid, int arrayOid, char category, char delimiter, boolean isArray, int baseOid) {
    }

    // Built-in OIDs
    static final int BOOL = 16;
    static final int BYTEA = 17;
    static final int CHAR = 18;
    static final int NAME = 19;
    static final int INT8 = 20;
    static final int INT2 = 21;
    static final int INT4 = 23;
    static final int TEXT = 25;
    static final int OID = 26;
    static final int XID = 28;
    static final int CID = 29;
    static final int JSON = 114;
    static final int XML = 142;
    static final int FLOAT4 = 700;
    static final int FLOAT8 = 701;
    static final int UNKNOWN = 705;
    static final int MONEY = 790;
    static final int BPCHAR = 1042;
    static final int VARCHAR = 1043;
    static final int DATE = 1082;
    static final int TIME = 1083;
    static final int TIMESTAMP = 1114;
    static final int TIMESTAMPTZ = 1184;
    static final int INTERVAL = 1186;
    static final int TIMETZ = 1266;
    static final int BIT = 1560;
    static final int VARBIT = 1562;
    static final int NUMERIC = 1700;
    static final int UUID = 2950;
    static final int VOID = 2278;
    static final int RECORD = 2249;
    static final int JSONB = 3802;
    static final int XID8 = 5069;

    private static final Map<String, PgTypes> SNAPSHOTS = new ConcurrentHashMap<>();

    final Map<Integer, PgType> byOid;
    private final Map<String, PgType> byName = new HashMap<>();

    private PgTypes(Map<Integer, PgType> byOid) {
        this.byOid = byOid;
        for (PgType t : byOid.values()) {
            if (t.schema.equals("pg_catalog")) {
                byName.put(t.name, t);
                byName.putIfAbsent(displayName(t), t);
            }
        }
        for (PgType t : byOid.values()) {
            byName.putIfAbsent(t.name, t);
            byName.putIfAbsent(t.schema + "." + t.name, t);
        }
    }

    /** The catalog snapshot of a data source, loaded on its first connection. */
    static PgTypes of(String key, Connection c) throws SQLException {
        PgTypes t = SNAPSHOTS.get(key);
        if (t != null) return t;
        t = load(c);
        PgTypes existing = SNAPSHOTS.putIfAbsent(key, t);
        return existing != null ? existing : t;
    }

    private static PgTypes load(Connection c) throws SQLException {
        var map = new HashMap<Integer, PgType>();
        try (Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT t.oid, t.typname, n.nspname, t.typtype, t.typelem, t.typarray, t.typcategory, t.typdelim, "
                        + "t.typreceive = 'array_recv'::regproc AS isarray, t.typbasetype FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace")) {
            while (rs.next()) {
                int oid = (int) rs.getLong(1);
                map.put(oid, new PgType(oid, rs.getString(2), rs.getString(3), first(rs.getString(4)), (int) rs.getLong(5), (int) rs.getLong(6),
                        first(rs.getString(7)), first(rs.getString(8)), rs.getBoolean(9), (int) rs.getLong(10)));
            }
        }
        return new PgTypes(map);
    }

    private static char first(String s) {
        return s == null || s.isEmpty() ? '\0' : s.charAt(0);
    }

    PgType get(int oid) {
        return byOid.get(oid);
    }

    /** Resolves a type name as Npgsql's DataTypeName accepts it ("jsonb", "integer", "character varying(20)", "integer[]"). */
    Integer oidOf(String name) {
        String n = name.trim().toLowerCase(Locale.ROOT);
        boolean array = n.endsWith("[]");
        if (array) n = n.substring(0, n.length() - 2).trim();
        int paren = n.indexOf('(');
        if (paren >= 0) {
            int close = n.indexOf(')', paren);
            n = (n.substring(0, paren) + (close >= 0 ? n.substring(close + 1) : "")).trim();
        }
        n = switch (n) {
            case "int", "int4" -> "integer";
            case "int2" -> "smallint";
            case "int8" -> "bigint";
            case "float4" -> "real";
            case "float8", "double" -> "double precision";
            case "bool" -> "boolean";
            case "varchar" -> "character varying";
            case "char", "bpchar" -> n.equals("char") ? "character" : "character";
            case "decimal" -> "numeric";
            case "timestamptz" -> "timestamp with time zone";
            case "timestamp" -> "timestamp without time zone";
            case "timetz" -> "time with time zone";
            case "time" -> "time without time zone";
            default -> n;
        };
        PgType t = byName.get(n);
        if (t == null) return null;
        return array ? (t.arrayOid == 0 ? null : t.arrayOid) : t.oid;
    }

    /** Npgsql's display name of a pg_catalog type (without facets). */
    static String displayName(PgType t) {
        if (!t.schema.equals("pg_catalog")) return t.schema.equals("public") ? t.name : t.schema + "." + t.name;
        return switch (t.name) {
            case "bool" -> "boolean";
            case "int2" -> "smallint";
            case "int4" -> "integer";
            case "int8" -> "bigint";
            case "float4" -> "real";
            case "float8" -> "double precision";
            case "varchar" -> "character varying";
            case "bpchar" -> "character";
            case "time" -> "time without time zone";
            case "timetz" -> "time with time zone";
            case "timestamp" -> "timestamp without time zone";
            case "timestamptz" -> "timestamp with time zone";
            case "varbit" -> "bit varying";
            default -> t.name;
        };
    }

    /** GetDataTypeName of a result column (type OID and modifier) as Npgsql spells it. */
    String dataTypeName(int oid, int typmod) {
        PgType t = byOid.get(oid);
        if (t == null) return "-.-";
        if (t.isArray) return dataTypeName(t.elemOid, typmod) + "[]";
        String display = displayName(t);
        if (typmod == -1 || !t.schema.equals("pg_catalog")) return display;
        return switch (t.name) {
            case "bpchar" -> "character(" + (typmod - 4) + ")";
            case "varchar" -> "character varying(" + (typmod - 4) + ")";
            case "numeric" -> "numeric(" + (((typmod - 4) >> 16) & 0xFFFF) + ", " + ((typmod - 4) & 0xFFFF) + ")";
            case "timestamp" -> "timestamp(" + typmod + ") without time zone";
            case "timestamptz" -> "timestamp(" + typmod + ") with time zone";
            case "time" -> "time(" + typmod + ") without time zone";
            case "timetz" -> "time(" + typmod + ") with time zone";
            case "bit" -> "bit(" + typmod + ")";
            case "varbit" -> "bit varying(" + typmod + ")";
            default -> display;
        };
    }

    /** The CLR type Npgsql reads a type as, or null when it cannot (unknown type). Non-BCL types travel as strings. */
    String clrType(int oid, int typmod) {
        PgType t = byOid.get(oid);
        if (t == null) return null;
        if (t.isArray) return "System.Array";
        return switch (oid) {
            case BOOL -> "System.Boolean";
            case BYTEA -> "System.Byte[]";
            case CHAR -> "System.Char";
            case INT8 -> "System.Int64";
            case INT2 -> "System.Int16";
            case INT4 -> "System.Int32";
            case OID, XID, CID -> "System.UInt32";
            case XID8 -> "System.UInt64";
            case FLOAT4 -> "System.Single";
            case FLOAT8 -> "System.Double";
            case MONEY, NUMERIC -> "System.Decimal";
            case DATE -> "System.DateOnly";
            case TIME -> "System.TimeOnly";
            case TIMESTAMP, TIMESTAMPTZ -> "System.DateTime";
            case INTERVAL -> "System.TimeSpan";
            case TIMETZ -> "System.DateTimeOffset";
            case UUID -> "System.Guid";
            case BIT -> typmod == 1 ? "System.Boolean" : "System.String";
            case RECORD -> "System.Object[]";
            case VOID -> "System.DBNull";
            default -> "System.String";
        };
    }

    /** Element wire tag of an array type. */
    int elementOid(int arrayOid) {
        PgType t = byOid.get(arrayOid);
        return t == null ? 0 : t.elemOid;
    }

    char delimiter(int elemOid) {
        PgType t = byOid.get(elemOid);
        return t == null || t.delimiter == '\0' ? ',' : t.delimiter;
    }
}
