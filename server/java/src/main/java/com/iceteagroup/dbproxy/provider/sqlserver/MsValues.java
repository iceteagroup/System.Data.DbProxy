// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlserver;

import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import com.iceteagroup.dbproxy.wire.WireValues.ValueError;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** SQL Server column values as Microsoft.Data.SqlClient returns them from GetValue. */
final class MsValues {
    private MsValues() {
    }

    /** GetFieldType of a column by its type name (GetDataTypeName). */
    static String clrType(String typeName) {
        return switch (typeName) {
            case "int" -> "System.Int32";
            case "tinyint" -> "System.Byte";
            case "smallint" -> "System.Int16";
            case "bigint" -> "System.Int64";
            case "bit" -> "System.Boolean";
            case "real" -> "System.Single";
            case "float" -> "System.Double";
            case "decimal", "numeric", "money", "smallmoney" -> "System.Decimal";
            case "binary", "varbinary", "image", "timestamp" -> "System.Byte[]";
            case "uniqueidentifier" -> "System.Guid";
            case "date", "datetime", "datetime2", "smalldatetime" -> "System.DateTime";
            case "time" -> "System.TimeSpan";
            case "datetimeoffset" -> "System.DateTimeOffset";
            case "sql_variant" -> "System.Object";
            default -> "System.String";
        };
    }

    /** "HH:mm:ss[.fffffff]" to ticks. */
    static long parseTimeTicks(String s) {
        int h = Integer.parseInt(s.substring(0, 2));
        int m = Integer.parseInt(s.substring(3, 5));
        int sec = Integer.parseInt(s.substring(6, 8));
        long ticks = (h * 3600L + m * 60L + sec) * WireValues.TICKS_PER_SECOND;
        if (s.length() > 9 && s.charAt(8) == '.') ticks += Long.parseLong((s.substring(9) + "0000000").substring(0, 7));
        return ticks;
    }

    static DateTimeOffsetValue offset(OffsetDateTime o) {
        return new DateTimeOffsetValue(WireValues.ticksOf(o.toLocalDateTime()), o.getOffset().getTotalSeconds() / 60);
    }

    static Object dateTime(LocalDateTime t) {
        return DateTimeValue.of(t, DateTimeValue.UNSPECIFIED);
    }

    /** The value of a sql_variant by its base type. */
    static Object variant(Object o) {
        return switch (o) {
            case null -> DbNull.INSTANCE;
            case Integer i -> i;
            case Short s -> s;
            case Long l -> l;
            case Boolean b -> b;
            case Float f -> f;
            case Double d -> d;
            case BigDecimal d -> d;
            case String s -> s;
            case byte[] b -> b;
            case java.sql.Timestamp t -> DateTimeValue.of(t.toLocalDateTime(), DateTimeValue.UNSPECIFIED);
            case java.sql.Date d -> DateTimeValue.of(d.toLocalDate().atStartOfDay(), DateTimeValue.UNSPECIFIED);
            case java.sql.Time t -> new TimeSpanValue(t.toLocalTime().toNanoOfDay() / 100);
            case microsoft.sql.DateTimeOffset d -> offset(d.getOffsetDateTime());
            default -> o.toString();
        };
    }

    /** GetValue of a column of the current row. */
    static Object read(ResultSet rs, int col, String typeName) {
        try {
            Object v = switch (typeName) {
                case "int" -> {
                    int i = rs.getInt(col);
                    yield rs.wasNull() ? null : (Object) i;
                }
                case "tinyint" -> {
                    short s = rs.getShort(col);
                    yield rs.wasNull() ? null : new UInt8(s & 0xFF);
                }
                case "smallint" -> {
                    short s = rs.getShort(col);
                    yield rs.wasNull() ? null : (Object) s;
                }
                case "bigint" -> {
                    long l = rs.getLong(col);
                    yield rs.wasNull() ? null : (Object) l;
                }
                case "bit" -> {
                    boolean b = rs.getBoolean(col);
                    yield rs.wasNull() ? null : (Object) b;
                }
                case "real" -> {
                    float f = rs.getFloat(col);
                    yield rs.wasNull() ? null : (Object) f;
                }
                case "float" -> {
                    double d = rs.getDouble(col);
                    yield rs.wasNull() ? null : (Object) d;
                }
                case "decimal", "numeric", "money", "smallmoney" -> rs.getBigDecimal(col);
                case "binary", "varbinary", "image", "timestamp" -> rs.getBytes(col);
                case "uniqueidentifier" -> {
                    String s = rs.getString(col);
                    yield s == null ? null : UUID.fromString(s);
                }
                case "date" -> {
                    LocalDate d = rs.getObject(col, LocalDate.class);
                    yield d == null ? null : dateTime(d.atStartOfDay());
                }
                case "datetime", "datetime2", "smalldatetime" -> {
                    LocalDateTime t = rs.getObject(col, LocalDateTime.class);
                    yield t == null ? null : dateTime(t);
                }
                case "time" -> {
                    String s = rs.getString(col);
                    yield s == null ? null : new TimeSpanValue(parseTimeTicks(s));
                }
                case "datetimeoffset" -> {
                    OffsetDateTime o = rs.getObject(col, OffsetDateTime.class);
                    yield o == null ? null : offset(o);
                }
                case "sql_variant" -> {
                    Object o = rs.getObject(col);
                    yield o == null ? null : variant(o);
                }
                case "xml" -> {
                    String x = rs.getString(col);
                    yield x == null ? null : xmlAsSqlClient(x);
                }
                default -> rs.getString(col);
            };
            return v == null ? DbNull.INSTANCE : v;
        } catch (SQLException | RuntimeException ex) {
            return new ValueError(WireValues.VE_INVALID_CAST, ex.getMessage());
        }
    }

    /**
     * SqlClient reads xml through an XmlWriter, which writes empty elements as "<x />"; SQL Server's own conversion
     * writes "<x/>". Inserts the space in empty-element tags (outside comments, CDATA and attribute values).
     */
    static String xmlAsSqlClient(String x) {
        var sb = new StringBuilder(x.length() + 8);
        int n = x.length();
        int i = 0;
        while (i < n) {
            char c = x.charAt(i);
            if (c == '<' && x.startsWith("<!--", i)) {
                int e = x.indexOf("-->", i);
                e = e < 0 ? n : e + 3;
                sb.append(x, i, e);
                i = e;
            } else if (c == '<' && x.startsWith("<![CDATA[", i)) {
                int e = x.indexOf("]]>", i);
                e = e < 0 ? n : e + 3;
                sb.append(x, i, e);
                i = e;
            } else if (c == '<') {
                int j = i + 1;
                char quote = 0;
                while (j < n) {
                    char d = x.charAt(j);
                    if (quote != 0) {
                        if (d == quote) quote = 0;
                    } else if (d == '"' || d == '\'') {
                        quote = d;
                    } else if (d == '>') {
                        break;
                    }
                    j++;
                }
                if (j < n && j > i + 1 && x.charAt(j - 1) == '/' && x.charAt(j - 2) != ' ') {
                    sb.append(x, i, j - 1).append(" />");
                } else {
                    sb.append(x, i, Math.min(j + 1, n));
                }
                i = j + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    static OffsetDateTime utc(LocalDateTime t) {
        return t.atOffset(ZoneOffset.UTC);
    }
}
