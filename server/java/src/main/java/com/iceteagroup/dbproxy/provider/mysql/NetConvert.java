// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.Int8;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.UInt16;
import com.iceteagroup.dbproxy.wire.WireValues.UInt32;
import com.iceteagroup.dbproxy.wire.WireValues.UInt64;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.UUID;

/**
 * System.Convert.ChangeType/ToXxx(value, InvariantCulture) for the values of a stored procedure's output parameters
 * (DbTypeMapping.DoConversion of MySqlConnector).
 */
final class NetConvert {
    private NetConvert() {
    }

    static Object convert(Object v, int dbType) throws ProxyException {
        return switch (dbType) {
            case ParamSpec.DB_BOOLEAN -> toBoolean(v);
            case ParamSpec.DB_SBYTE -> new Int8((byte) integral(v, Byte.MIN_VALUE, Byte.MAX_VALUE, "SByte"));
            case ParamSpec.DB_BYTE -> new UInt8((int) integral(v, 0, 255, "Byte"));
            case ParamSpec.DB_INT16 -> (short) integral(v, Short.MIN_VALUE, Short.MAX_VALUE, "Int16");
            case ParamSpec.DB_UINT16 -> new UInt16((int) integral(v, 0, 65535, "UInt16"));
            case ParamSpec.DB_INT32 -> (int) integral(v, Integer.MIN_VALUE, Integer.MAX_VALUE, "Int32");
            case ParamSpec.DB_UINT32 -> new UInt32(integral(v, 0, 0xFFFFFFFFL, "UInt32"));
            case ParamSpec.DB_INT64 -> integral(v, Long.MIN_VALUE, Long.MAX_VALUE, "Int64");
            case ParamSpec.DB_UINT64 -> new UInt64(unsigned64(v));
            case ParamSpec.DB_DECIMAL, ParamSpec.DB_CURRENCY, ParamSpec.DB_VARNUMERIC -> toDecimal(v);
            case ParamSpec.DB_DOUBLE -> toDecimalOrDouble(v).doubleValue();
            case ParamSpec.DB_SINGLE -> toDecimalOrDouble(v).floatValue();
            case ParamSpec.DB_STRING, ParamSpec.DB_ANSI_STRING, ParamSpec.DB_XML, ParamSpec.DB_STRING_FIXED_LENGTH,
                    ParamSpec.DB_ANSI_STRING_FIXED_LENGTH -> toStringValue(v);
            case ParamSpec.DB_GUID -> toGuid(v);
            case ParamSpec.DB_TIME -> v instanceof TimeSpanValue ? v : timeSpan(v);
            case ParamSpec.DB_DATE, ParamSpec.DB_DATETIME, ParamSpec.DB_DATETIME2 -> v instanceof DateTimeValue ? v : invalidCast(v, "DateTime");
            case ParamSpec.DB_DATETIMEOFFSET -> invalidCast(v, "DateTimeOffset");
            case ParamSpec.DB_BINARY -> v instanceof byte[] ? v : invalidCast(v, "Byte[]");
            default -> v;
        };
    }

    private static Object invalidCast(Object v, String target) throws ProxyException {
        throw ProxyException.clr("System.InvalidCastException", "Invalid cast from '" + clrName(v) + "' to '" + target + "'.");
    }

    static String clrName(Object v) {
        return switch (v) {
            case String s -> "String";
            case Long l -> "Int64";
            case Integer i -> "Int32";
            case Short s -> "Int16";
            case BigDecimal d -> "Decimal";
            case Double d -> "Double";
            case Float f -> "Single";
            case byte[] b -> "Byte[]";
            case DateTimeValue d -> "DateTime";
            case TimeSpanValue t -> "TimeSpan";
            case Boolean b -> "Boolean";
            default -> v.getClass().getSimpleName();
        };
    }

    private static BigInteger bigInteger(Object v, String target) throws ProxyException {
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
            case BigDecimal d -> d.setScale(0, RoundingMode.HALF_EVEN).toBigInteger();
            case Double d -> {
                if (d.isNaN() || d.isInfinite()) throw overflow(target);
                yield new BigDecimal(d).setScale(0, RoundingMode.HALF_EVEN).toBigInteger();
            }
            case Float f -> new BigDecimal(f).setScale(0, RoundingMode.HALF_EVEN).toBigInteger();
            case String s -> {
                try {
                    yield new BigInteger(s.trim());
                } catch (NumberFormatException ex) {
                    throw ProxyException.clr("System.FormatException", "The input string '" + s + "' was not in a correct format.");
                }
            }
            case byte[] b -> throw ProxyException.clr("System.InvalidCastException", "Unable to cast object of type 'System.Byte[]' to type 'System.IConvertible'.");
            default -> throw ProxyException.clr("System.InvalidCastException", "Invalid cast from '" + clrName(v) + "' to '" + target + "'.");
        };
    }

    private static ProxyException overflow(String target) {
        return ProxyException.clr("System.OverflowException", "Value was either too large or too small for " + (target.startsWith("U") || target.equals("Int32")
                || target.equals("Int64") || target.equals("Int16") ? "an " : "a ") + target + ".");
    }

    private static long integral(Object v, long min, long max, String target) throws ProxyException {
        BigInteger b = bigInteger(v, target);
        if (b.compareTo(BigInteger.valueOf(min)) < 0 || b.compareTo(BigInteger.valueOf(max)) > 0) throw overflow(target);
        return b.longValue();
    }

    private static long unsigned64(Object v) throws ProxyException {
        BigInteger b = bigInteger(v, "UInt64");
        if (b.signum() < 0 || b.bitLength() > 64) throw overflow("UInt64");
        return b.longValue();
    }

    private static Object toBoolean(Object v) throws ProxyException {
        return switch (v) {
            case Boolean b -> b;
            case String s -> {
                String t = s.trim();
                if (t.equalsIgnoreCase("True")) yield true;
                if (t.equalsIgnoreCase("False")) yield false;
                throw ProxyException.clr("System.FormatException", "String '" + s + "' was not recognized as a valid Boolean.");
            }
            case Double d -> d != 0;
            case Float f -> f != 0;
            default -> bigInteger(v, "Boolean").signum() != 0;
        };
    }

    private static BigDecimal toDecimal(Object v) throws ProxyException {
        return switch (v) {
            case BigDecimal d -> d;
            case Double d -> new BigDecimal(d).round(new java.math.MathContext(15)).stripTrailingZeros();
            case Float f -> new BigDecimal(f).round(new java.math.MathContext(7)).stripTrailingZeros();
            case String s -> {
                BigDecimal d = NetDecimal.parse(s.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, s.trim().length());
                if (d == null) throw ProxyException.clr("System.FormatException", "The input string '" + s + "' was not in a correct format.");
                yield d;
            }
            default -> new BigDecimal(bigInteger(v, "Decimal"));
        };
    }

    private static BigDecimal toDecimalOrDouble(Object v) throws ProxyException {
        return switch (v) {
            case Double d -> new BigDecimal(d);
            case Float f -> new BigDecimal(f);
            case String s -> {
                try {
                    yield new BigDecimal(s.trim());
                } catch (NumberFormatException ex) {
                    throw ProxyException.clr("System.FormatException", "The input string '" + s + "' was not in a correct format.");
                }
            }
            default -> toDecimal(v);
        };
    }

    private static String toStringValue(Object v) {
        return switch (v) {
            case String s -> s;
            case BigDecimal d -> d.toPlainString();
            case Double d -> NetFormat.roundTrip(d);
            case Float f -> NetFormat.roundTrip(f);
            case Boolean b -> b ? "True" : "False";
            case UInt8 b -> Integer.toString(b.value());
            case Int8 b -> Integer.toString(b.value());
            case UInt16 s -> Integer.toString(s.value());
            case UInt32 i -> Long.toString(i.value());
            case UInt64 l -> Long.toUnsignedString(l.bits());
            case byte[] b -> "System.Byte[]";
            case UUID g -> g.toString();
            case TimeSpanValue t -> NetFormat.timeSpan(t.ticks());
            default -> String.valueOf(v);
        };
    }

    static Object toGuid(Object v) throws ProxyException {
        if (v instanceof UUID) return v;
        String s = v instanceof byte[] b ? null : toStringValue(v);
        if (s != null) {
            String t = s.trim();
            if (t.length() == 32 && t.matches("[0-9A-Fa-f]{32}")) {
                t = t.substring(0, 8) + "-" + t.substring(8, 12) + "-" + t.substring(12, 16) + "-" + t.substring(16, 20) + "-" + t.substring(20);
            }
            if (t.matches("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")) return UUID.fromString(t);
            throw ProxyException.clr("System.FormatException", "Unrecognized Guid format.");
        }
        byte[] b = (byte[]) v;
        if (b.length != 16) throw ProxyException.clr("System.InvalidCastException", "Unable to cast to Guid.");
        long hi = 0;
        long lo = 0;
        for (int i = 0; i < 8; i++) hi = (hi << 8) | (b[i] & 0xFF);
        for (int i = 8; i < 16; i++) lo = (lo << 8) | (b[i] & 0xFF);
        return new UUID(hi, lo);
    }

    private static Object timeSpan(Object v) throws ProxyException {
        if (v instanceof String s) {
            byte[] bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try {
                return new TimeSpanValue(MyValues.timeSpan(bytes, 0, bytes.length));
            } catch (MyValues.ReadFailure f) {
                throw ProxyException.clr("System.FormatException", f.getMessage());
            }
        }
        return invalidCast(v, "TimeSpan");
    }
}
