// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlserver;

import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTag;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.ArrayValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.Int8;
import com.iceteagroup.dbproxy.wire.WireValues.TimeOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.UInt16;
import com.iceteagroup.dbproxy.wire.WireValues.UInt32;
import com.iceteagroup.dbproxy.wire.WireValues.UInt64;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;

/**
 * SqlClient's parameter metadata: the SqlDbType of a parameter (explicit DbType or inferred from the .NET value) and
 * the declaration SqlCommand.BuildParamList writes into the sp_executesql parameter list.
 */
final class MsParams {
    private MsParams() {
    }

    enum SqlType {
        BIGINT("bigint", true), BINARY("binary", false), BIT("bit", true), CHAR("char", false), DATETIME("datetime", true),
        DECIMAL("decimal", false), FLOAT("float", true), IMAGE("image", true), INT("int", true), MONEY("money", true),
        NCHAR("nchar", false), NTEXT("ntext", true), NVARCHAR("nvarchar", false), REAL("real", true), UNIQUEIDENTIFIER("uniqueidentifier", true),
        SMALLDATETIME("smalldatetime", true), SMALLINT("smallint", true), SMALLMONEY("smallmoney", true), TEXT("text", true),
        TIMESTAMP("timestamp", false), TINYINT("tinyint", true), VARBINARY("varbinary", false), VARCHAR("varchar", false),
        VARIANT("sql_variant", true), XML("xml", true), DATE("date", true), TIME("time", false), DATETIME2("datetime2", false),
        DATETIMEOFFSET("datetimeoffset", false);

        final String typeName;
        final boolean fixed;

        SqlType(String typeName, boolean fixed) {
            this.typeName = typeName;
            this.fixed = fixed;
        }

        boolean isVarTime() {
            return this == TIME || this == DATETIME2 || this == DATETIMEOFFSET;
        }

        boolean isAnsi() {
            return this == CHAR || this == VARCHAR || this == TEXT;
        }

        boolean sizeInCharacters() {
            return this == NCHAR || this == NVARCHAR || this == NTEXT;
        }
    }

    static String clrName(Object v) {
        return switch (v) {
            case UInt8 x -> "System.Byte";
            case Int8 x -> "System.SByte";
            case UInt16 x -> "System.UInt16";
            case UInt32 x -> "System.UInt32";
            case UInt64 x -> "System.UInt64";
            case ArrayValue a -> (WireTag.clrName(a.elementTag()) == null ? "System.Object" : WireTag.clrName(a.elementTag())) + "[]";
            default -> v.getClass().getName();
        };
    }

    private static ProxyException noMapping(Object v) {
        return ProxyException.clr("System.ArgumentException", "No mapping exists from object type " + clrName(v) + " to a known managed provider native type.");
    }

    /** SqlDbType of a parameter (MetaType.GetMetaTypeFromDbType / GetMetaTypeFromValue). */
    static SqlType typeOf(ParamSpec p) throws ProxyException {
        if (p.dataTypeName != null && p.dbType == null) {
            String bare = p.dataTypeName.split("\\(")[0].trim().toUpperCase(Locale.ROOT);
            for (SqlType t : SqlType.values()) if (t.typeName.equalsIgnoreCase(bare) || t.name().equals(bare)) return t;
        }
        if (p.dbType != null) {
            return switch (p.dbType) {
                case ParamSpec.DB_ANSI_STRING -> SqlType.VARCHAR;
                case ParamSpec.DB_ANSI_STRING_FIXED_LENGTH -> SqlType.CHAR;
                case ParamSpec.DB_BINARY -> SqlType.VARBINARY;
                case ParamSpec.DB_BOOLEAN -> SqlType.BIT;
                case ParamSpec.DB_BYTE -> SqlType.TINYINT;
                case ParamSpec.DB_CURRENCY -> SqlType.MONEY;
                case ParamSpec.DB_DATE -> SqlType.DATE;
                case ParamSpec.DB_DATETIME -> SqlType.DATETIME;
                case ParamSpec.DB_DATETIME2 -> SqlType.DATETIME2;
                case ParamSpec.DB_DATETIMEOFFSET -> SqlType.DATETIMEOFFSET;
                case ParamSpec.DB_DECIMAL -> SqlType.DECIMAL;
                case ParamSpec.DB_DOUBLE -> SqlType.FLOAT;
                case ParamSpec.DB_GUID -> SqlType.UNIQUEIDENTIFIER;
                case ParamSpec.DB_INT16 -> SqlType.SMALLINT;
                case ParamSpec.DB_INT32 -> SqlType.INT;
                case ParamSpec.DB_INT64 -> SqlType.BIGINT;
                case ParamSpec.DB_OBJECT -> SqlType.VARIANT;
                case ParamSpec.DB_SINGLE -> SqlType.REAL;
                case ParamSpec.DB_STRING -> SqlType.NVARCHAR;
                case ParamSpec.DB_STRING_FIXED_LENGTH -> SqlType.NCHAR;
                case ParamSpec.DB_TIME -> SqlType.TIME;
                case ParamSpec.DB_XML -> SqlType.XML;
                default -> throw ProxyException.clr("System.ArgumentException", "The DbType " + dbTypeName(p.dbType) + " is invalid for SqlParameter.");
            };
        }
        Object v = p.value;
        if (v == null || v instanceof DbNull) return SqlType.NVARCHAR;
        return switch (v) {
            case Boolean b -> SqlType.BIT;
            case UInt8 b -> SqlType.TINYINT;
            case Short s -> SqlType.SMALLINT;
            case Integer i -> SqlType.INT;
            case Long l -> SqlType.BIGINT;
            case Float f -> SqlType.REAL;
            case Double d -> SqlType.FLOAT;
            case BigDecimal d -> SqlType.DECIMAL;
            case String s -> SqlType.NVARCHAR;
            case Character c -> SqlType.NVARCHAR;
            case UUID g -> SqlType.UNIQUEIDENTIFIER;
            case byte[] b -> SqlType.VARBINARY;
            case DateTimeValue dt -> SqlType.DATETIME;
            case DateTimeOffsetValue dto -> SqlType.DATETIMEOFFSET;
            case TimeSpanValue ts -> SqlType.TIME;
            case DateOnlyValue d -> SqlType.DATE;
            case TimeOnlyValue t -> SqlType.TIME;
            default -> throw noMapping(v);
        };
    }

    static String dbTypeName(int dbType) {
        return switch (dbType) {
            case ParamSpec.DB_SBYTE -> "SByte";
            case ParamSpec.DB_UINT16 -> "UInt16";
            case ParamSpec.DB_UINT32 -> "UInt32";
            case ParamSpec.DB_UINT64 -> "UInt64";
            case ParamSpec.DB_VARNUMERIC -> "VarNumeric";
            default -> Integer.toString(dbType);
        };
    }

    /** SqlParameter.Size: the set size, else the size of the value. */
    private static int size(ParamSpec p, SqlType t) {
        if (p.size != 0) return p.size;
        Object v = p.value;
        if (v == null || v instanceof DbNull) return 0;
        if (v instanceof String s) return s.length();
        if (v instanceof Character) return 1;
        if (v instanceof byte[] b) return b.length;
        return 0;
    }

    /** Precision and scale of a decimal value (SqlParameter.GetActualPrecision/GetActualScale). */
    private static int[] decimalPrecisionScale(ParamSpec p) {
        int precision = p.precision;
        int scale = p.scale;
        if (p.value instanceof BigDecimal d) {
            int s = Math.max(d.scale(), 0);
            BigInteger unscaled = d.unscaledValue().abs();
            int digits = unscaled.signum() == 0 ? 1 : unscaled.toString().length();
            int valuePrecision = Math.max(digits, s);
            if (scale == 0) scale = s;
            if (precision == 0) precision = Math.max(valuePrecision, 1);
        }
        if (precision == 0) precision = 29;
        return new int[] {precision, scale};
    }

    /** The declaration of a parameter in the sp_executesql parameter list. */
    static String declaration(ParamSpec p, SqlType t) {
        var sb = new StringBuilder();
        sb.append(p.name.startsWith("@") ? p.name : "@" + p.name).append(' ').append(t.typeName);
        if (t == SqlType.DECIMAL) {
            int[] ps = decimalPrecisionScale(p);
            sb.append('(').append(ps[0]).append(',').append(ps[1]).append(')');
        } else if (t.isVarTime()) {
            sb.append('(').append(p.scale != 0 ? p.scale : 7).append(')');
        } else if (!t.fixed && t != SqlType.TIMESTAMP) {
            int size = size(p, t);
            if (t.isAnsi() && p.value instanceof String s) {
                int bytes = s.getBytes(StandardCharsets.UTF_8).length;
                if (bytes > size) size = bytes;
            }
            int max = t.sizeInCharacters() ? 4000 : 8000;
            if (size == 0) size = max;
            if (size > max || size == -1) sb.append("(max)");
            else sb.append('(').append(size).append(')');
        }
        if (p.direction != ParamSpec.INPUT) sb.append(" output");
        return sb.toString();
    }

    /** java.sql.Types used for an output parameter of a type. */
    static int jdbcType(SqlType t) {
        return switch (t) {
            case BIGINT -> Types.BIGINT;
            case BINARY, VARBINARY, IMAGE, TIMESTAMP -> Types.VARBINARY;
            case BIT -> Types.BIT;
            case CHAR, VARCHAR, TEXT -> Types.VARCHAR;
            case NCHAR, NVARCHAR, NTEXT, XML -> Types.NVARCHAR;
            case DATETIME, SMALLDATETIME, DATETIME2 -> Types.TIMESTAMP;
            case DECIMAL, MONEY, SMALLMONEY -> Types.DECIMAL;
            case FLOAT -> Types.DOUBLE;
            case REAL -> Types.REAL;
            case INT -> Types.INTEGER;
            case SMALLINT -> Types.SMALLINT;
            case TINYINT -> Types.TINYINT;
            case UNIQUEIDENTIFIER -> Types.CHAR;
            case VARIANT -> microsoft.sql.Types.SQL_VARIANT;
            case DATE -> Types.DATE;
            case TIME -> Types.TIME;
            case DATETIMEOFFSET -> microsoft.sql.Types.DATETIMEOFFSET;
        };
    }

    /** The clock value of a DateTime parameter (Local: the server's local time, a documented deviation). */
    static LocalDateTime clock(DateTimeValue dt) {
        if (dt.kind() == DateTimeValue.LOCAL) return LocalDateTime.ofInstant(WireValues.instantOf(dt.ticks()), ZoneId.systemDefault());
        return dt.toLocalDateTime();
    }

    static String timeText(long ticks) {
        long s = ticks / WireValues.TICKS_PER_SECOND;
        return String.format("%02d:%02d:%02d.%07d", s / 3600, (s / 60) % 60, s % 60, ticks % WireValues.TICKS_PER_SECOND);
    }

    /** Binds a value; SQL Server converts it to the declared type, as for SqlClient's typed value. */
    static void bind(CallableStatement cs, int index, ParamSpec p, SqlType t) throws SQLException, ProxyException {
        Object v = p.value;
        if (v == null || v instanceof DbNull) {
            cs.setNull(index, jdbcType(t));
            return;
        }
        switch (v) {
            case Boolean b -> cs.setBoolean(index, b);
            case UInt8 b -> cs.setShort(index, (short) b.value());
            case Int8 b -> cs.setShort(index, b.value());
            case Short s -> cs.setShort(index, s);
            case UInt16 s -> cs.setInt(index, s.value());
            case Integer i -> cs.setInt(index, i);
            case UInt32 i -> cs.setLong(index, i.value());
            case Long l -> cs.setLong(index, l);
            case UInt64 l -> cs.setBigDecimal(index, new BigDecimal(l.toBigInteger()));
            case Float f -> cs.setFloat(index, f);
            case Double d -> cs.setDouble(index, d);
            case BigDecimal d -> cs.setBigDecimal(index, d);
            case String s -> {
                String value = p.size > 0 && s.length() > p.size && t != SqlType.VARIANT ? s.substring(0, p.size) : s;
                if (t.isAnsi()) cs.setString(index, value);
                else cs.setNString(index, value);
            }
            case Character c -> cs.setNString(index, String.valueOf(c));
            case UUID g -> {
                if (t == SqlType.UNIQUEIDENTIFIER || t == SqlType.VARIANT) cs.setObject(index, g.toString(), microsoft.sql.Types.GUID);
                else cs.setNString(index, g.toString());
            }
            case byte[] b -> cs.setBytes(index, p.size > 0 && b.length > p.size ? java.util.Arrays.copyOf(b, p.size) : b);
            case DateTimeValue dt -> {
                LocalDateTime l = clock(dt);
                if (t == SqlType.DATE) cs.setObject(index, l.toLocalDate());
                else if (t == SqlType.DATETIMEOFFSET) cs.setObject(index, l.atOffset(ZoneOffset.UTC));
                else cs.setObject(index, l);
            }
            case DateTimeOffsetValue dto -> {
                if (t == SqlType.DATETIMEOFFSET || t == SqlType.VARIANT) {
                    cs.setObject(index, dto.localDateTime().atOffset(ZoneOffset.ofTotalSeconds(dto.offsetMinutes() * 60)));
                } else {
                    cs.setObject(index, dto.localDateTime());
                }
            }
            case TimeSpanValue ts -> {
                if (ts.ticks() < 0 || ts.ticks() >= WireValues.TICKS_PER_DAY) {
                    throw ProxyException.clr("System.OverflowException", "SqlDbType.Time overflow.  Value '" + ts.ticks()
                            + "' is out of range.  Must be between 00:00:00.0000000 and 23:59:59.9999999.");
                }
                cs.setString(index, timeText(ts.ticks()));
            }
            case DateOnlyValue d -> cs.setObject(index, d.toLocalDate());
            case TimeOnlyValue to -> cs.setString(index, timeText(to.ticks()));
            default -> throw noMapping(v);
        }
    }
}
