// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.oracle;

import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTag;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.ArrayValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.Set;
import oracle.jdbc.OracleCallableStatement;
import oracle.jdbc.OraclePreparedStatement;
import oracle.jdbc.OracleTypes;

/**
 * Parameter binding as ODP.NET does it: by position (BindByName = false), with the OracleDbType inferred from the
 * value or mapped from an explicit DbType, numbers bound exactly (doubles with 15 significant digits) and output
 * numbers returned as text so that no digit is lost.
 */
final class OraParams {
    private OraParams() {
    }

    static final Set<String> NUMERIC = Set.of("Int16", "Int32", "Int64", "Byte", "Decimal", "Double", "Single");

    /** A parameter with the OracleDbType it is bound as. */
    record Bound(ParamSpec param, String type) {
    }

    static ProxyException invalidCast(String message) {
        return ProxyException.clr("System.InvalidCastException", message);
    }

    static ProxyException argument(String message) {
        return ProxyException.clr("System.ArgumentException", message);
    }

    static boolean isNull(Object v) {
        return v == null || v instanceof DbNull;
    }

    /** The OracleDbType ODP.NET infers from a parameter's value (no DbType set). */
    static String inferredType(Object v) throws ProxyException {
        if (isNull(v)) return "Varchar2";
        return switch (v) {
            case Integer i -> "Decimal";
            case Long l -> "Decimal";
            case Short s -> "Decimal";
            case WireValues.UInt8 b -> "Decimal";
            case BigDecimal d -> "Decimal";
            case Double d -> "Decimal";
            case Float f -> "Decimal";
            case Boolean b -> "Boolean";
            case String s -> "Varchar2";
            case Character c -> "Varchar2";
            case byte[] b -> "Raw";
            case DateTimeValue d -> "TimeStamp";
            case DateTimeOffsetValue d -> "TimeStampTZ";
            case TimeSpanValue t -> "IntervalDS";
            case ArrayValue a -> {
                if (a.elementTag() == WireTag.STRING) yield "Varchar2";
                throw invalidCast("Unable to cast object of type 'System.Int32[]' to type 'System.IConvertible'.");
            }
            default -> throw argument("Value does not fall within the expected range.");
        };
    }

    /** The OracleDbType ODP.NET uses for an explicit DbType. */
    static String explicitType(int dbType) throws ProxyException {
        return switch (dbType) {
            case ParamSpec.DB_ANSI_STRING, ParamSpec.DB_STRING -> "Varchar2";
            case ParamSpec.DB_ANSI_STRING_FIXED_LENGTH, ParamSpec.DB_STRING_FIXED_LENGTH -> "Char";
            case ParamSpec.DB_INT16 -> "Int16";
            case ParamSpec.DB_INT32 -> "Int32";
            case ParamSpec.DB_INT64 -> "Int64";
            case ParamSpec.DB_BYTE -> "Byte";
            case ParamSpec.DB_DECIMAL -> "Decimal";
            case ParamSpec.DB_DOUBLE -> "Double";
            case ParamSpec.DB_SINGLE -> "Single";
            case ParamSpec.DB_BOOLEAN -> "Boolean";
            case ParamSpec.DB_DATE -> "Date";
            case ParamSpec.DB_DATETIME -> "TimeStamp";
            case ParamSpec.DB_DATETIMEOFFSET -> "TimeStampTZ";
            case ParamSpec.DB_BINARY -> "Raw";
            case ParamSpec.DB_TIME -> throw argument("ORA-50028: Invalid parameter binding (Parameter 'ParameterName')");
            default -> throw argument("ORA-50028: Invalid parameter binding");
        };
    }

    static String typeOf(ParamSpec p) throws ProxyException {
        return p.dbType != null ? explicitType(p.dbType) : inferredType(p.value);
    }

    // ------------------------------------------------------------------ text forms

    /** Plain decimal text without trailing zeros. */
    static String plain(BigDecimal d) {
        if (d.signum() == 0) return "0";
        return d.stripTrailingZeros().toPlainString();
    }

    /** A double rounded to the given significant digits, as plain decimal text. */
    static String significant(double d, int digits) throws ProxyException {
        if (Double.isNaN(d) || Double.isInfinite(d)) throw argument("Value does not fall within the expected range.");
        if (d == 0) return "0";
        BigDecimal exact = new BigDecimal(Math.abs(d)).round(new MathContext(digits, RoundingMode.HALF_UP));
        return (d < 0 ? "-" : "") + plain(exact);
    }

    /** Exact decimal text of a number value (ODP.NET binds doubles with 15 significant digits). */
    static String numberText(Object v) throws ProxyException {
        return switch (v) {
            case BigDecimal d -> plain(d);
            case BigInteger i -> i.toString();
            case Double d -> significant(d, 15);
            case Float f -> significant(f, 7);
            case Boolean b -> b ? "1" : "0";
            case Integer i -> i.toString();
            case Long l -> l.toString();
            case Short s -> s.toString();
            case WireValues.UInt8 b -> Integer.toString(b.value());
            case String s -> {
                try {
                    yield plain(new BigDecimal(s.trim()));
                } catch (NumberFormatException ex) {
                    throw invalidCast("Specified cast is not valid.");
                }
            }
            default -> throw invalidCast("Specified cast is not valid.");
        };
    }

    /** The text ODP.NET binds for a value given to a string parameter (Convert.ToString). */
    static String stringOf(Object v) throws ProxyException {
        return switch (v) {
            case String s -> s;
            case Character c -> c.toString();
            case Boolean b -> b ? "True" : "False";
            case BigDecimal d -> numberText(d);
            case Double d -> numberText(d);
            case Float f -> numberText(f);
            case ArrayValue a -> "System." + elementName(a.elementTag()) + "[]";
            case WireValues.UInt8 b -> Integer.toString(b.value());
            default -> String.valueOf(v);
        };
    }

    private static String elementName(int tag) {
        return switch (tag) {
            case WireTag.STRING -> "String";
            case WireTag.INT32 -> "Int32";
            case WireTag.INT64 -> "Int64";
            case WireTag.INT16 -> "Int16";
            case WireTag.BYTE -> "Byte";
            case WireTag.DOUBLE -> "Double";
            case WireTag.SINGLE -> "Single";
            case WireTag.DECIMAL -> "Decimal";
            case WireTag.TRUE, WireTag.FALSE -> "Boolean";
            default -> "Object";
        };
    }

    // ------------------------------------------------------------------ binary forms

    /** Oracle DATE (7 bytes) or TIMESTAMP (7 bytes without fraction, else 11) bytes of .NET ticks. */
    static byte[] dateBytes(long ticks, boolean withFraction) {
        LocalDateTime t = WireValues.localDateTimeOf(ticks);
        int nanos = (int) (Math.floorMod(ticks, WireValues.TICKS_PER_SECOND) * 100);
        boolean fraction = withFraction && nanos != 0;
        byte[] b = new byte[fraction ? 11 : 7];
        b[0] = (byte) (t.getYear() / 100 + 100);
        b[1] = (byte) (t.getYear() % 100 + 100);
        b[2] = (byte) t.getMonthValue();
        b[3] = (byte) t.getDayOfMonth();
        b[4] = (byte) (t.getHour() + 1);
        b[5] = (byte) (t.getMinute() + 1);
        b[6] = (byte) (t.getSecond() + 1);
        if (fraction) {
            b[7] = (byte) (nanos >>> 24);
            b[8] = (byte) (nanos >>> 16);
            b[9] = (byte) (nanos >>> 8);
            b[10] = (byte) nanos;
        }
        return b;
    }

    /** TIMESTAMP WITH TIME ZONE bytes: the UTC date/time and the offset. */
    static byte[] timestampTzBytes(long localTicks, int offsetMinutes) {
        long utc = localTicks - offsetMinutes * OraColumn.TICKS_PER_MINUTE;
        byte[] d = dateBytes(utc, true);
        byte[] b = new byte[13];
        System.arraycopy(d, 0, b, 0, d.length);
        // hours and minutes carry the sign of the offset
        int sign = offsetMinutes < 0 ? -1 : 1;
        int a = Math.abs(offsetMinutes);
        b[11] = (byte) (sign * (a / 60) + 20);
        b[12] = (byte) (sign * (a % 60) + 60);
        return b;
    }

    static byte[] intervalDsBytes(long ticks) {
        boolean neg = ticks < 0;
        long a = Math.abs(ticks);
        long sgn = neg ? -1 : 1;
        long totalSeconds = a / WireValues.TICKS_PER_SECOND;
        long days = sgn * (totalSeconds / 86400);
        long hours = sgn * ((totalSeconds / 3600) % 24);
        long minutes = sgn * ((totalSeconds / 60) % 60);
        long seconds = sgn * (totalSeconds % 60);
        long nanos = sgn * (a % WireValues.TICKS_PER_SECOND) * 100;
        long d = days + 0x80000000L;
        long n = nanos + 0x80000000L;
        return new byte[] {(byte) (d >>> 24), (byte) (d >>> 16), (byte) (d >>> 8), (byte) d, (byte) (hours + 60), (byte) (minutes + 60),
                (byte) (seconds + 60), (byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
    }

    // ------------------------------------------------------------------ binding

    /** Binds a parameter at a position (1-based); registers outputs on a callable statement. */
    static Bound bind(PreparedStatement ps, int index, ParamSpec p) throws SQLException, ProxyException {
        String type = typeOf(p);
        Object v = p.value;
        boolean input = p.direction == ParamSpec.INPUT || p.direction == ParamSpec.INPUT_OUTPUT;
        boolean output = p.isOutput();
        boolean nul = !input || isNull(v);
        var ops = ps.unwrap(OraclePreparedStatement.class);
        if (NUMERIC.contains(type)) {
            if (output) {
                // output numbers come back as text, so that no digit is lost
                ((CallableStatement) ps).registerOutParameter(index, Types.VARCHAR);
                if (input) {
                    if (nul) ps.setNull(index, Types.VARCHAR);
                    else ps.setString(index, numberText(v));
                }
            } else if (nul) {
                ps.setNull(index, Types.NUMERIC);
            } else {
                ps.setBigDecimal(index, new BigDecimal(numberText(v)));
            }
            return new Bound(p, type);
        }
        switch (type) {
            case "Varchar2", "Char" -> {
                boolean fixed = type.equals("Char");
                if (output) ((CallableStatement) ps).registerOutParameter(index, fixed ? Types.CHAR : Types.VARCHAR);
                if (input || !output) {
                    if (nul) ps.setNull(index, fixed ? Types.CHAR : Types.VARCHAR);
                    else if (fixed) ops.setFixedCHAR(index, stringOf(v));
                    else ps.setString(index, stringOf(v));
                }
            }
            case "Boolean" -> {
                if (output) ((CallableStatement) ps).registerOutParameter(index, Types.BOOLEAN);
                if (input || !output) {
                    if (nul) ps.setNull(index, Types.BOOLEAN);
                    else ps.setBoolean(index, booleanOf(v));
                }
            }
            case "Raw" -> {
                if (output) ((CallableStatement) ps).registerOutParameter(index, Types.VARBINARY);
                if (input || !output) {
                    if (nul) ps.setNull(index, Types.VARBINARY);
                    else if (v instanceof byte[] b) ps.setBytes(index, b);
                    else throw invalidCast("Specified cast is not valid.");
                }
            }
            case "Date", "TimeStamp", "TimeStampTZ" -> {
                int sqlType = type.equals("Date") ? OracleTypes.DATE : type.equals("TimeStamp") ? OracleTypes.TIMESTAMP : OracleTypes.TIMESTAMPTZ;
                if (output) ((CallableStatement) ps).registerOutParameter(index, sqlType);
                if (input || !output) {
                    if (nul) {
                        ps.setNull(index, sqlType);
                    } else {
                        long ticks;
                        int offset;
                        if (v instanceof DateTimeOffsetValue o) {
                            ticks = o.ticks();
                            offset = o.offsetMinutes();
                        } else if (v instanceof DateTimeValue d) {
                            ticks = d.ticks();
                            offset = OraColumn.localOffsetAt(d.ticks());
                        } else {
                            throw invalidCast("Specified cast is not valid.");
                        }
                        switch (type) {
                            case "Date" -> ops.setDATE(index, new oracle.sql.DATE(dateBytes(ticks, false)));
                            case "TimeStamp" -> ops.setTIMESTAMP(index, new oracle.sql.TIMESTAMP(dateBytes(ticks, true)));
                            default -> ops.setTIMESTAMPTZ(index, new oracle.sql.TIMESTAMPTZ(timestampTzBytes(ticks, offset)));
                        }
                    }
                }
            }
            case "IntervalDS" -> {
                if (output) ((CallableStatement) ps).registerOutParameter(index, OracleTypes.INTERVALDS);
                if (input || !output) {
                    if (nul) ps.setNull(index, OracleTypes.INTERVALDS);
                    else if (v instanceof TimeSpanValue t) ops.setINTERVALDS(index, new oracle.sql.INTERVALDS(intervalDsBytes(t.ticks())));
                    else throw invalidCast("Specified cast is not valid.");
                }
            }
            default -> throw argument("Value does not fall within the expected range.");
        }
        return new Bound(p, type);
    }

    private static boolean booleanOf(Object v) throws ProxyException {
        return switch (v) {
            case Boolean b -> b;
            case Number n -> n.doubleValue() != 0;
            case WireValues.UInt8 b -> b.value() != 0;
            case String s -> {
                try {
                    yield !s.isBlank() && Double.parseDouble(s.trim()) != 0;
                } catch (NumberFormatException ex) {
                    yield true;
                }
            }
            default -> throw invalidCast("Specified cast is not valid.");
        };
    }

    /** The output value of a parameter as ODP.NET reports it for its OracleDbType. */
    static Object outValue(CallableStatement cs, int index, String type) throws SQLException {
        var ocs = cs.unwrap(OracleCallableStatement.class);
        if (NUMERIC.contains(type)) {
            String s = cs.getString(index);
            if (s == null) return DbNull.INSTANCE;
            BigDecimal d;
            try {
                d = new BigDecimal(s.trim());
            } catch (NumberFormatException ex) {
                return s;
            }
            return OraColumn.number(type, d);
        }
        switch (type) {
            case "Boolean" -> {
                boolean b = cs.getBoolean(index);
                return cs.wasNull() ? DbNull.INSTANCE : (Object) b;
            }
            case "Raw" -> {
                byte[] b = cs.getBytes(index);
                return b == null ? DbNull.INSTANCE : b;
            }
            case "Date" -> {
                var d = ocs.getDATE(index);
                return d == null ? DbNull.INSTANCE : new DateTimeValue(OraColumn.ticks(d.toBytes(), false), DateTimeValue.UNSPECIFIED);
            }
            case "TimeStamp" -> {
                var t = ocs.getTIMESTAMP(index);
                return t == null ? DbNull.INSTANCE : new DateTimeValue(OraColumn.ticks(t.toBytes(), true), DateTimeValue.UNSPECIFIED);
            }
            case "TimeStampTZ" -> {
                var t = ocs.getTIMESTAMPTZ(index);
                if (t == null) return DbNull.INSTANCE;
                byte[] b = t.toBytes();
                int offset = b.length >= 13 && (b[11] & 0x80) == 0 ? ((b[11] & 0xFF) - 20) * 60 + ((b[12] & 0xFF) - 60)
                        : t.offsetDateTimeValue(cs.getConnection()).getOffset().getTotalSeconds() / 60;
                return new DateTimeOffsetValue(OraColumn.ticks(b, true) + offset * OraColumn.TICKS_PER_MINUTE, offset);
            }
            case "IntervalDS" -> {
                var v = ocs.getINTERVALDS(index);
                return v == null ? DbNull.INSTANCE : new TimeSpanValue(OraColumn.intervalDsTicks(v.toBytes()));
            }
            default -> {
                String s = cs.getString(index);
                return s == null ? DbNull.INSTANCE : s;
            }
        }
    }
}
