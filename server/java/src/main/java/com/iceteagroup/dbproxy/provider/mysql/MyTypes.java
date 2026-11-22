// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MySqlConnector's type tables (TypeMapper, MySqlDbType, ProtocolUtility.GetBytesPerCharacter; MySqlConnector is
 * Copyright (c) 2016 Bradley Grainger, MIT License): how a result column's protocol type, flags, length and character
 * set map to a MySqlDbType, its GetDataTypeName and its GetFieldType.
 */
final class MyTypes {
    private MyTypes() {
    }

    // MySQL protocol column types
    static final int T_DECIMAL = 0;
    static final int T_TINY = 1;
    static final int T_SHORT = 2;
    static final int T_LONG = 3;
    static final int T_FLOAT = 4;
    static final int T_DOUBLE = 5;
    static final int T_NULL = 6;
    static final int T_TIMESTAMP = 7;
    static final int T_LONGLONG = 8;
    static final int T_INT24 = 9;
    static final int T_DATE = 10;
    static final int T_TIME = 11;
    static final int T_DATETIME = 12;
    static final int T_YEAR = 13;
    static final int T_NEWDATE = 14;
    static final int T_VARCHAR = 15;
    static final int T_BIT = 16;
    static final int T_VECTOR = 242;
    static final int T_JSON = 245;
    static final int T_NEWDECIMAL = 246;
    static final int T_ENUM = 247;
    static final int T_SET = 248;
    static final int T_TINY_BLOB = 249;
    static final int T_MEDIUM_BLOB = 250;
    static final int T_LONG_BLOB = 251;
    static final int T_BLOB = 252;
    static final int T_VAR_STRING = 253;
    static final int T_STRING = 254;
    static final int T_GEOMETRY = 255;

    // column flags
    static final int F_NOT_NULL = 1;
    static final int F_PRIMARY_KEY = 2;
    static final int F_UNIQUE_KEY = 4;
    static final int F_BLOB = 16;
    static final int F_UNSIGNED = 32;
    static final int F_BINARY = 128;
    static final int F_ENUM = 256;
    static final int F_AUTO_INCREMENT = 512;
    static final int F_SET = 2048;

    static final int BINARY_CHARSET = 63;

    // MySqlDbType values
    static final int BOOL = -1;
    static final int DECIMAL = 0;
    static final int BYTE = 1;
    static final int INT16 = 2;
    static final int INT32 = 3;
    static final int FLOAT = 4;
    static final int DOUBLE = 5;
    static final int NULL = 6;
    static final int TIMESTAMP = 7;
    static final int INT64 = 8;
    static final int INT24 = 9;
    static final int DATE = 10;
    static final int TIME = 11;
    static final int DATETIME = 12;
    static final int YEAR = 13;
    static final int NEWDATE = 14;
    static final int VARSTRING = 15;
    static final int BIT = 16;
    static final int VECTOR = 242;
    static final int JSON = 245;
    static final int NEWDECIMAL = 246;
    static final int ENUM = 247;
    static final int SET = 248;
    static final int TINYBLOB = 249;
    static final int MEDIUMBLOB = 250;
    static final int LONGBLOB = 251;
    static final int BLOB = 252;
    static final int VARCHAR = 253;
    static final int STRING = 254;
    static final int GEOMETRY = 255;
    static final int UBYTE = 501;
    static final int UINT16 = 502;
    static final int UINT32 = 503;
    static final int UINT64 = 508;
    static final int UINT24 = 509;
    static final int BINARY = 600;
    static final int VARBINARY = 601;
    static final int TINYTEXT = 749;
    static final int MEDIUMTEXT = 750;
    static final int LONGTEXT = 751;
    static final int TEXT = 752;
    static final int GUID = 800;

    /** One ColumnTypeMetadata of TypeMapper, in registration order. */
    record Meta(String dataTypeName, String clrType, int dbType, boolean unsigned, boolean binary, int length, String simpleName,
            String createFormat, long columnSize, String guidFormat) {
        String simple() {
            return simpleName == null ? dataTypeName : simpleName;
        }

        String create() {
            return createFormat == null ? dataTypeName + (unsigned ? " UNSIGNED" : "") : createFormat;
        }
    }

    private static Meta m(String name, String clr, int dbType) {
        return new Meta(name, clr, dbType, false, false, 0, null, null, 0, null);
    }

    private static Meta m(String name, String clr, int dbType, boolean unsigned, boolean binary, int length, String simple, String create,
            long size, String guid) {
        return new Meta(name, clr, dbType, unsigned, binary, length, simple, create, size, guid);
    }

    static final String S = "System.String";
    static final String BYTES = "System.Byte[]";
    static final String DT = "System.DateTime";

    static final List<Meta> METADATA = List.of(
            m("TINYINT", "System.Boolean", BOOL, false, false, 1, "BOOL", "BOOL", 1, null),
            m("TINYINT", "System.SByte", BYTE),
            m("TINYINT", "System.Byte", UBYTE, true, false, 1, null, null, 0, null),
            m("TINYINT", "System.Byte", UBYTE, true, false, 0, null, null, 0, null),
            m("SMALLINT", "System.Int16", INT16),
            m("SMALLINT", "System.UInt16", UINT16, true, false, 0, null, null, 0, null),
            m("INT", "System.Int32", INT32),
            m("INT", "System.UInt32", UINT32, true, false, 0, null, null, 0, null),
            m("MEDIUMINT", "System.Int32", INT24),
            m("MEDIUMINT", "System.UInt32", UINT24, true, false, 0, null, null, 0, null),
            m("BIGINT", "System.Int64", INT64),
            m("BIGINT", "System.UInt64", UINT64, true, false, 0, null, null, 0, null),
            m("BIT", "System.UInt64", BIT),
            m("DECIMAL", "System.Decimal", NEWDECIMAL, false, false, 0, null, "DECIMAL({0},{1});precision,scale", 0, null),
            m("DECIMAL", "System.Decimal", NEWDECIMAL, true, false, 0, null, "DECIMAL({0},{1}) UNSIGNED;precision,scale", 0, null),
            m("DECIMAL", "System.Decimal", DECIMAL),
            m("DOUBLE", "System.Double", DOUBLE),
            m("FLOAT", "System.Single", FLOAT),
            m("VECTOR", "System.ReadOnlyMemory`1[System.Single]", VECTOR, false, true, 0, "VECTOR", "VECTOR({0})", 0, null),
            m("VARCHAR", S, VARCHAR, false, false, 0, null, "VARCHAR({0});size", 0, null),
            m("VARCHAR", S, VARSTRING),
            m("CHAR", S, STRING, false, false, 0, null, "CHAR({0});size", 0, null),
            m("TINYTEXT", S, TINYTEXT, false, false, 0, "VARCHAR", null, 255, null),
            m("TEXT", S, TEXT, false, false, 0, "VARCHAR", null, 65535, null),
            m("MEDIUMTEXT", S, MEDIUMTEXT, false, false, 0, "VARCHAR", null, 16777215, null),
            m("LONGTEXT", S, LONGTEXT, false, false, 0, "VARCHAR", null, 4294967295L, null),
            m("ENUM", S, ENUM),
            m("SET", S, SET),
            m("JSON", S, JSON),
            m("BLOB", BYTES, BLOB, false, true, 0, "BLOB", null, 65535, null),
            m("BINARY", BYTES, BINARY, false, true, 0, "BLOB", "BINARY({0});length", 0, null),
            m("VARBINARY", BYTES, VARBINARY, false, true, 0, "BLOB", "VARBINARY({0});length", 0, null),
            m("TINYBLOB", BYTES, TINYBLOB, false, true, 0, "BLOB", null, 255, null),
            m("MEDIUMBLOB", BYTES, MEDIUMBLOB, false, true, 0, "BLOB", null, 16777215, null),
            m("LONGBLOB", BYTES, LONGBLOB, false, true, 0, "BLOB", null, 4294967295L, null),
            m("GEOMETRY", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("POINT", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("LINESTRING", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("POLYGON", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("MULTIPOINT", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("MULTILINESTRING", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("MULTIPOLYGON", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("GEOMETRYCOLLECTION", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("GEOMCOLLECTION", BYTES, GEOMETRY, false, true, 0, null, null, 0, null),
            m("DATETIME", DT, DATETIME),
            m("DATE", DT, DATE),
            m("DATE", DT, NEWDATE),
            m("TIME", "System.TimeSpan", TIME),
            m("TIMESTAMP", DT, TIMESTAMP),
            m("YEAR", "System.Int32", YEAR),
            m("CHAR", "System.Guid", GUID, false, false, 36, "CHAR(36)", "CHAR(36)", 0, null),
            m("CHAR", "System.Guid", GUID, false, false, 32, null, null, 0, "Char32"),
            m("CHAR", "System.Guid", GUID, false, false, 36, null, null, 0, "Char36"),
            m("BINARY", "System.Guid", GUID, false, true, 16, null, null, 0, "Binary16"),
            m("NULL", "System.Object", NULL));

    private static final Map<Integer, Meta> BY_DB_TYPE = new HashMap<>();

    static {
        for (Meta meta : METADATA) BY_DB_TYPE.putIfAbsent(meta.dbType, meta);
    }

    static Meta meta(int dbType) {
        return BY_DB_TYPE.get(dbType);
    }

    // ------------------------------------------------------------------ character sets

    private static final Set<Integer> ONE = ids(2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 14, 15, 16, 18, 20, 21, 22, 23, 25, 26, 27, 29, 30, 31, 32, 34, 36,
            37, 38, 39, 40, 41, 42, 43, 44, 47, 48, 49, 50, 51, 52, 53, 57, 58, 59, 63, 64, 65, 66, 67, 68, 69, 70, 71, 72, 73, 74, 75, 77, 78, 79,
            80, 81, 82, 89, 92, 93, 94, 99, 1027, 1028, 1030, 1031, 1032, 1033, 1034, 1035, 1040, 1042, 1046, 1049, 1050, 1054, 1056, 1060, 1061,
            1062, 1063, 1064, 1065, 1067, 1071, 1074, 1075, 1077, 1081, 1082, 1083, 1088, 1089, 1090, 1091, 1092, 1093, 1094, 1095, 1096, 1097,
            1098, 1099, 1101, 1102, 1103, 1104, 1105, 1106, 1113, 1116, 1117);
    private static final Set<Integer> TWO = ids(1, 13, 19, 24, 28, 35, 84, 85, 86, 87, 88, 90, 95, 96, 128, 129, 130, 131, 132, 133, 134, 135,
            136, 137, 138, 139, 140, 141, 142, 143, 144, 145, 146, 147, 148, 149, 150, 151, 159, 640, 641, 642, 1025, 1037, 1043, 1048, 1052,
            1059, 1108, 1109, 1110, 1111, 1112, 1114, 1119, 1120, 1152, 1174);
    private static final Set<Integer> THREE = ids(12, 33, 76, 83, 91, 97, 98, 192, 193, 194, 195, 196, 197, 198, 199, 200, 201, 202, 203, 204,
            205, 206, 207, 208, 209, 210, 211, 212, 213, 214, 215, 223, 576, 577, 578, 579, 1036, 1057, 1107, 1115, 1121, 1122, 1216, 1238);

    private static final Set<Integer> FOUR = ids(45, 46, 54, 55, 56, 60, 61, 62, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110, 111, 112,
            113, 114, 115, 116, 117, 118, 119, 120, 121, 122, 123, 124, 160, 161, 162, 163, 164, 165, 166, 167, 168, 169, 170, 171, 172, 173,
            174, 175, 176, 177, 178, 179, 180, 181, 182, 183, 224, 225, 226, 227, 228, 229, 230, 231, 232, 233, 234, 235, 236, 237, 238, 239,
            240, 241, 242, 243, 244, 245, 246, 247, 248, 249, 250, 255, 256, 257, 258, 259, 260, 261, 262, 263, 264, 265, 266, 267, 268, 269,
            270, 271, 273, 274, 275, 277, 278, 279, 280, 281, 282, 283, 284, 285, 286, 287, 288, 289, 290, 291, 292, 293, 294, 296, 297, 298,
            300, 303, 304, 305, 306, 307, 308, 309, 310, 311, 312, 313, 314, 315, 316, 317, 318, 319, 320, 321, 322, 323, 608, 609, 610, 611,
            672, 673, 674, 736, 737, 738, 1069, 1070, 1078, 1079, 1080, 1084, 1085, 1086, 1125, 1147, 1184, 1206, 1248, 1270);

    private static Set<Integer> ids(int... values) {
        var s = new HashSet<Integer>();
        for (int v : values) s.add(v);
        return s;
    }

    /** ProtocolUtility.GetBytesPerCharacter; -1 for a collation MySqlConnector does not know (it throws NotSupportedException). */
    static int bytesPerCharacter(int charset) {
        if (ONE.contains(charset)) return 1;
        if (TWO.contains(charset)) return 2;
        if (THREE.contains(charset)) return 3;
        if (FOUR.contains(charset)) return 4;
        return -1;
    }

    static long charLength(long columnLength, int charset) {
        int bpc = bytesPerCharacter(charset);
        return bpc <= 0 ? columnLength : columnLength / bpc;
    }

    /** TypeMapper.ConvertToMySqlDbType. */
    static int dbTypeOf(int type, int flags, long length, int charset, boolean treatTinyAsBoolean) {
        boolean unsigned = (flags & F_UNSIGNED) != 0;
        switch (type) {
            case T_TINY:
                return treatTinyAsBoolean && length == 1 && !unsigned ? BOOL : unsigned ? UBYTE : BYTE;
            case T_INT24:
                return unsigned ? UINT24 : INT24;
            case T_LONG:
                return unsigned ? UINT32 : INT32;
            case T_LONGLONG:
                return unsigned ? UINT64 : INT64;
            case T_BIT:
                return BIT;
            case T_STRING:
                if (charset != BINARY_CHARSET && charLength(length, charset) == 36) return GUID;
                if ((flags & F_ENUM) != 0) return ENUM;
                if ((flags & F_SET) != 0) return SET;
                return stringOrBlob(type, charset);
            case T_VARCHAR, T_VAR_STRING, T_TINY_BLOB, T_BLOB, T_MEDIUM_BLOB, T_LONG_BLOB:
                return stringOrBlob(type, charset);
            case T_JSON:
                return JSON;
            case T_SHORT:
                return unsigned ? UINT16 : INT16;
            case T_DATE, T_NEWDATE:
                return DATE;
            case T_DATETIME:
                return DATETIME;
            case T_TIMESTAMP:
                return TIMESTAMP;
            case T_TIME:
                return TIME;
            case T_YEAR:
                return YEAR;
            case T_FLOAT:
                return FLOAT;
            case T_DOUBLE:
                return DOUBLE;
            case T_DECIMAL:
                return DECIMAL;
            case T_NEWDECIMAL:
                return NEWDECIMAL;
            case T_GEOMETRY:
                return GEOMETRY;
            case T_NULL:
                return NULL;
            case T_ENUM:
                return ENUM;
            case T_SET:
                return SET;
            case T_VECTOR:
                return VECTOR;
            default:
                return VARCHAR;
        }
    }

    private static int stringOrBlob(int type, int charset) {
        if (charset == BINARY_CHARSET) {
            return switch (type) {
                case T_STRING -> BINARY;
                case T_VAR_STRING -> VARBINARY;
                case T_TINY_BLOB -> TINYBLOB;
                case T_BLOB -> BLOB;
                case T_MEDIUM_BLOB -> MEDIUMBLOB;
                default -> LONGBLOB;
            };
        }
        return switch (type) {
            case T_STRING -> STRING;
            case T_VAR_STRING -> VARCHAR;
            case T_TINY_BLOB -> TINYTEXT;
            case T_BLOB -> TEXT;
            case T_MEDIUM_BLOB -> MEDIUMTEXT;
            default -> LONGTEXT;
        };
    }
}
