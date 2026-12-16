// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.oracle;

import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import oracle.jdbc.OracleResultSet;

/**
 * A described result column: the Oracle type as ojdbc describes it, the OracleDbType name and CLR type ODP.NET
 * reports for it, and the conversion of its values as ODP.NET's GetValue does.
 */
final class OraColumn {
    static final long TICKS_PER_MINUTE = 600_000_000L;

    /** OracleDbType values (ProviderType). */
    static final Map<String, Integer> PROVIDER_TYPE = Map.ofEntries(Map.entry("BFile", 101), Map.entry("Blob", 102), Map.entry("Byte", 103),
            Map.entry("Char", 104), Map.entry("Clob", 105), Map.entry("Date", 106), Map.entry("Decimal", 107), Map.entry("Double", 108),
            Map.entry("Long", 109), Map.entry("LongRaw", 110), Map.entry("Int16", 111), Map.entry("Int32", 112), Map.entry("Int64", 113),
            Map.entry("IntervalDS", 114), Map.entry("IntervalYM", 115), Map.entry("NClob", 116), Map.entry("NChar", 117),
            Map.entry("NVarchar2", 119), Map.entry("Raw", 120), Map.entry("RefCursor", 121), Map.entry("Single", 122),
            Map.entry("TimeStamp", 123), Map.entry("TimeStampLTZ", 124), Map.entry("TimeStampTZ", 125), Map.entry("Varchar2", 126),
            Map.entry("XmlType", 127), Map.entry("BinaryDouble", 132), Map.entry("BinaryFloat", 133), Map.entry("Boolean", 134),
            Map.entry("Json", 135), Map.entry("Vector", 138));

    static final Map<String, String> CLR = Map.ofEntries(Map.entry("Int16", "System.Int16"), Map.entry("Int32", "System.Int32"),
            Map.entry("Int64", "System.Int64"), Map.entry("Decimal", "System.Decimal"), Map.entry("Single", "System.Single"),
            Map.entry("Double", "System.Double"), Map.entry("BinaryFloat", "System.Single"), Map.entry("BinaryDouble", "System.Double"),
            Map.entry("Char", "System.String"), Map.entry("NChar", "System.String"), Map.entry("Varchar2", "System.String"),
            Map.entry("NVarchar2", "System.String"), Map.entry("Long", "System.String"), Map.entry("Clob", "System.String"),
            Map.entry("NClob", "System.String"), Map.entry("Raw", "System.Byte[]"), Map.entry("LongRaw", "System.Byte[]"),
            Map.entry("Blob", "System.Byte[]"), Map.entry("BFile", "System.Byte[]"), Map.entry("Date", "System.DateTime"),
            Map.entry("TimeStamp", "System.DateTime"), Map.entry("TimeStampTZ", "System.DateTimeOffset"),
            Map.entry("TimeStampLTZ", "System.DateTime"), Map.entry("IntervalYM", "System.Int64"), Map.entry("IntervalDS", "System.TimeSpan"),
            Map.entry("Boolean", "System.Boolean"), Map.entry("Json", "System.String"), Map.entry("XmlType", "System.String"),
            Map.entry("Vector", "System.Object"), Map.entry("RefCursor", "System.Object"), Map.entry("Object", "System.Object"));

    /** Oracle type name as ojdbc describes it (NUMBER, VARCHAR2, TIMESTAMP WITH TIME ZONE, ...). */
    final String oracleType;
    final String name;
    final int precision;
    final int scale;
    final boolean nullable;
    final String dataTypeName;
    final FieldInfo field;

    OraColumn(String name, String oracleType, int precision, int scale, boolean nullable) {
        this.name = name;
        this.oracleType = oracleType;
        this.precision = precision;
        this.scale = scale;
        this.nullable = nullable;
        this.dataTypeName = typeName(oracleType, precision, scale);
        this.field = new FieldInfo(name, dataTypeName, CLR.getOrDefault(dataTypeName, "System.Object"));
        if (dataTypeName.equals("IntervalDS") || dataTypeName.equals("IntervalYM")) {
            field.precision = precision;
            field.scale = scale;
        }
    }

    static List<OraColumn> of(ResultSetMetaData md) throws SQLException {
        var list = new ArrayList<OraColumn>();
        int n = md.getColumnCount();
        for (int i = 1; i <= n; i++) {
            String type = md.getColumnTypeName(i);
            int p = md.getPrecision(i);
            int s = md.getScale(i);
            list.add(new OraColumn(md.getColumnName(i), type == null ? "" : type.toUpperCase(java.util.Locale.ROOT), p, s,
                    md.isNullable(i) != ResultSetMetaData.columnNoNulls));
        }
        return list;
    }

    /** Decimal digits of FLOAT(binary precision). */
    static int floatDigits(int b) {
        return (int) Math.ceil(b * 0.30103);
    }

    /** The OracleDbType ODP.NET reports for a NUMBER column of the given precision and scale. */
    static String numberType(int p, int s) {
        if (s == -127) {
            if (p == 0) return "Decimal";
            return floatDigits(p) <= 15 ? "Double" : "Decimal";
        }
        if (p == 0) return "Decimal";
        if (s <= 0) {
            int digits = p - s;
            if (digits < 5) return "Int16";
            if (digits < 10) return "Int32";
            if (digits < 19) return "Int64";
            return "Decimal";
        }
        if (p <= 7) return "Single";
        if (p <= 15) return "Double";
        return "Decimal";
    }

    static String typeName(String t, int p, int s) {
        return switch (t) {
            case "NUMBER", "FLOAT" -> numberType(p, s);
            case "BINARY_INTEGER", "PLS_INTEGER" -> "Int32";
            case "BINARY_FLOAT" -> "BinaryFloat";
            case "BINARY_DOUBLE" -> "BinaryDouble";
            case "CHAR" -> "Char";
            case "NCHAR" -> "NChar";
            case "VARCHAR2", "VARCHAR", "ROWID", "UROWID" -> "Varchar2";
            case "NVARCHAR2" -> "NVarchar2";
            case "LONG" -> "Long";
            case "CLOB" -> "Clob";
            case "NCLOB" -> "NClob";
            case "RAW" -> "Raw";
            case "LONG RAW" -> "LongRaw";
            case "BLOB" -> "Blob";
            case "BFILE" -> "BFile";
            case "DATE" -> "Date";
            case "TIMESTAMP" -> "TimeStamp";
            case "TIMESTAMP WITH TIME ZONE" -> "TimeStampTZ";
            case "TIMESTAMP WITH LOCAL TIME ZONE" -> "TimeStampLTZ";
            case "INTERVALYM", "INTERVAL YEAR TO MONTH" -> "IntervalYM";
            case "INTERVALDS", "INTERVAL DAY TO SECOND" -> "IntervalDS";
            case "BOOLEAN" -> "Boolean";
            case "JSON" -> "Json";
            case "XMLTYPE", "SYS.XMLTYPE" -> "XmlType";
            case "VECTOR" -> "Vector";
            case "REF CURSOR", "REFCURSOR" -> "RefCursor";
            default -> "Object";
        };
    }

    // ------------------------------------------------------------------ values

    /** Ticks of the date/time in the bytes of an Oracle DATE/TIMESTAMP (7 or 11 bytes). */
    static long ticks(byte[] b, boolean withFraction) {
        int year = ((b[0] & 0xFF) - 100) * 100 + ((b[1] & 0xFF) - 100);
        var t = LocalDateTime.of(year, b[2], b[3], (b[4] & 0xFF) - 1, (b[5] & 0xFF) - 1, (b[6] & 0xFF) - 1);
        long ticks = WireValues.ticksOf(t);
        if (withFraction && b.length >= 11) {
            long nanos = ((b[7] & 0xFFL) << 24) | ((b[8] & 0xFFL) << 16) | ((b[9] & 0xFFL) << 8) | (b[10] & 0xFFL);
            ticks += nanos / 100;
        }
        return ticks;
    }

    /** Offset in minutes of this machine's time zone (the session time zone ODP.NET sets) at the given UTC ticks. */
    static int localOffsetAt(long utcTicks) {
        try {
            var instant = WireValues.instantOf(utcTicks);
            return ZoneId.systemDefault().getRules().getOffset(instant).getTotalSeconds() / 60;
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private static long be32(byte[] b, int at) {
        return ((b[at] & 0xFFL) << 24) | ((b[at + 1] & 0xFFL) << 16) | ((b[at + 2] & 0xFFL) << 8) | (b[at + 3] & 0xFFL);
    }

    /** INTERVAL DAY TO SECOND bytes as TimeSpan ticks. */
    static long intervalDsTicks(byte[] b) {
        long days = be32(b, 0) - 0x80000000L;
        long hours = (b[4] & 0xFF) - 60;
        long minutes = (b[5] & 0xFF) - 60;
        long seconds = (b[6] & 0xFF) - 60;
        long nanos = be32(b, 7) - 0x80000000L;
        return (days * 86400 + hours * 3600 + minutes * 60 + seconds) * WireValues.TICKS_PER_SECOND + nanos / 100;
    }

    /** INTERVAL YEAR TO MONTH bytes as total months. */
    static long intervalYmMonths(byte[] b) {
        long years = be32(b, 0) - 0x80000000L;
        long months = (b[4] & 0xFF) - 60;
        return years * 12 + months;
    }

    /** NUMBER as System.Decimal would hold it (no negative scale for integers). */
    static BigDecimal decimal(BigDecimal d) {
        if (d.scale() < 0 && d.precision() - d.scale() <= 40) return d.setScale(0);
        return d;
    }

    /** Reads and converts the value of a column of the current row (1-based ordinal) as ODP.NET's GetValue does. */
    Object read(OracleResultSet rs, int i, OraConnectionHandle conn) throws SQLException {
        switch (dataTypeName) {
            case "Decimal", "Int16", "Int32", "Int64", "Single", "Double" -> {
                BigDecimal d = rs.getBigDecimal(i);
                if (d == null) return DbNull.INSTANCE;
                return number(dataTypeName, d);
            }
            case "BinaryFloat" -> {
                float f = rs.getFloat(i);
                return rs.wasNull() ? DbNull.INSTANCE : (Object) f;
            }
            case "BinaryDouble" -> {
                double d = rs.getDouble(i);
                return rs.wasNull() ? DbNull.INSTANCE : (Object) d;
            }
            case "Raw", "LongRaw", "Blob" -> {
                byte[] b = rs.getBytes(i);
                return b == null ? DbNull.INSTANCE : b;
            }
            case "BFile" -> {
                var f = rs.getBFILE(i);
                if (f == null) return DbNull.INSTANCE;
                f.openFile();
                try {
                    long len = f.length();
                    return len == 0 ? new byte[0] : f.getBytes(1, (int) len);
                } finally {
                    f.closeFile();
                }
            }
            case "Date" -> {
                var d = rs.getDATE(i);
                return d == null ? DbNull.INSTANCE : new DateTimeValue(ticks(d.toBytes(), false), DateTimeValue.UNSPECIFIED);
            }
            case "TimeStamp" -> {
                var t = rs.getTIMESTAMP(i);
                return t == null ? DbNull.INSTANCE : new DateTimeValue(ticks(t.toBytes(), true), DateTimeValue.UNSPECIFIED);
            }
            case "TimeStampTZ" -> {
                var t = rs.getTIMESTAMPTZ(i);
                if (t == null) return DbNull.INSTANCE;
                byte[] b = t.toBytes();
                int offset;
                if (b.length >= 13 && (b[11] & 0x80) == 0) {
                    offset = ((b[11] & 0xFF) - 20) * 60 + ((b[12] & 0xFF) - 60);
                } else {
                    offset = t.offsetDateTimeValue(conn.connection()).getOffset().getTotalSeconds() / 60;
                }
                return new DateTimeOffsetValue(ticks(b, true) + offset * TICKS_PER_MINUTE, offset);
            }
            case "TimeStampLTZ" -> {
                var t = rs.getTIMESTAMPLTZ(i);
                if (t == null) return DbNull.INSTANCE;
                // stored in the database time zone; ODP.NET shows it in the session time zone (the machine's)
                long utc = ticks(t.toBytes(), true) - conn.dbTzOffset * TICKS_PER_MINUTE;
                return new DateTimeValue(utc + localOffsetAt(utc) * TICKS_PER_MINUTE, DateTimeValue.UNSPECIFIED);
            }
            case "IntervalYM" -> {
                var v = rs.getINTERVALYM(i);
                return v == null ? DbNull.INSTANCE : (Object) intervalYmMonths(v.toBytes());
            }
            case "IntervalDS" -> {
                var v = rs.getINTERVALDS(i);
                return v == null ? DbNull.INSTANCE : new TimeSpanValue(intervalDsTicks(v.toBytes()));
            }
            case "Boolean" -> {
                boolean b = rs.getBoolean(i);
                return rs.wasNull() ? DbNull.INSTANCE : (Object) b;
            }
            default -> {
                String s = rs.getString(i);
                return s == null ? DbNull.INSTANCE : s;
            }
        }
    }

    /** A NUMBER value converted to the CLR type of an OracleDbType. */
    static Object number(String type, BigDecimal d) {
        return switch (type) {
            case "Int16" -> (short) d.longValue();
            case "Int32" -> d.intValue();
            case "Int64" -> d.longValue();
            case "Single" -> (float) Double.parseDouble(d.toString());
            case "Double" -> Double.parseDouble(d.toString());
            case "Byte" -> new WireValues.UInt8(d.intValue() & 0xFF);
            default -> decimal(d);
        };
    }
}
