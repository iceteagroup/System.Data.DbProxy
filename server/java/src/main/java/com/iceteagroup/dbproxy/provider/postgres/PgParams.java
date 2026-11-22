// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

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
import java.util.UUID;

/** How Npgsql sends a parameter: the PostgreSQL type (from DbType, DataTypeName or the .NET value) and its value. */
final class PgParams {
    private PgParams() {
    }

    /** A bound value: type OID and text (null = NULL), or binary bytea. */
    record Bound(int oid, String text, byte[] bytes) {
    }

    private static ProxyException cast(String message) {
        return ProxyException.clr("System.InvalidCastException", message);
    }

    private static String clrName(Object v) {
        return switch (v) {
            case UInt8 x -> "System.Byte";
            case Int8 x -> "System.SByte";
            case Short x -> "System.Int16";
            case UInt16 x -> "System.UInt16";
            case Integer x -> "System.Int32";
            case UInt32 x -> "System.UInt32";
            case Long x -> "System.Int64";
            case UInt64 x -> "System.UInt64";
            case Float x -> "System.Single";
            case Double x -> "System.Double";
            case BigDecimal x -> "System.Decimal";
            case String x -> "System.String";
            case Character x -> "System.Char";
            case Boolean x -> "System.Boolean";
            case UUID x -> "System.Guid";
            case byte[] x -> "System.Byte[]";
            case DateTimeValue x -> "System.DateTime";
            case DateTimeOffsetValue x -> "System.DateTimeOffset";
            case TimeSpanValue x -> "System.TimeSpan";
            case DateOnlyValue x -> "System.DateOnly";
            case TimeOnlyValue x -> "System.TimeOnly";
            case ArrayValue a -> (WireTag.clrName(a.elementTag()) == null ? "System.Object" : WireTag.clrName(a.elementTag())) + "[]";
            default -> v.getClass().getName();
        };
    }

    /** NpgsqlDbType implied by a DbType (as an OID), null for Object (inferred). */
    static Integer oidOfDbType(int dbType) throws ProxyException {
        return switch (dbType) {
            case ParamSpec.DB_ANSI_STRING, ParamSpec.DB_STRING, ParamSpec.DB_ANSI_STRING_FIXED_LENGTH, ParamSpec.DB_STRING_FIXED_LENGTH -> PgTypes.TEXT;
            case ParamSpec.DB_BINARY -> PgTypes.BYTEA;
            case ParamSpec.DB_BYTE, ParamSpec.DB_SBYTE, ParamSpec.DB_INT16 -> PgTypes.INT2;
            case ParamSpec.DB_INT32 -> PgTypes.INT4;
            case ParamSpec.DB_INT64 -> PgTypes.INT8;
            case ParamSpec.DB_BOOLEAN -> PgTypes.BOOL;
            case ParamSpec.DB_CURRENCY -> PgTypes.MONEY;
            case ParamSpec.DB_DECIMAL, ParamSpec.DB_VARNUMERIC -> PgTypes.NUMERIC;
            case ParamSpec.DB_DOUBLE -> PgTypes.FLOAT8;
            case ParamSpec.DB_SINGLE -> PgTypes.FLOAT4;
            case ParamSpec.DB_DATE -> PgTypes.DATE;
            case ParamSpec.DB_DATETIME, ParamSpec.DB_DATETIMEOFFSET -> PgTypes.TIMESTAMPTZ;
            case ParamSpec.DB_DATETIME2 -> PgTypes.TIMESTAMP;
            case ParamSpec.DB_TIME -> PgTypes.TIME;
            case ParamSpec.DB_GUID -> PgTypes.UUID;
            case ParamSpec.DB_XML -> PgTypes.XML;
            case ParamSpec.DB_OBJECT -> null;
            default -> throw ProxyException.clr("System.NotSupportedException", "The parameter type DbType." + dbType + " isn't supported by PostgreSQL or Npgsql");
        };
    }

    /** The type Npgsql infers from a .NET value. */
    static int inferOid(Object v) throws ProxyException {
        return switch (v) {
            case Boolean b -> PgTypes.BOOL;
            case UInt8 b -> PgTypes.INT2;
            case Int8 b -> PgTypes.INT2;
            case Short s -> PgTypes.INT2;
            case Integer i -> PgTypes.INT4;
            case Long l -> PgTypes.INT8;
            case Float f -> PgTypes.FLOAT4;
            case Double d -> PgTypes.FLOAT8;
            case BigDecimal d -> PgTypes.NUMERIC;
            case String s -> PgTypes.TEXT;
            case Character c -> PgTypes.TEXT;
            case UUID g -> PgTypes.UUID;
            case byte[] b -> PgTypes.BYTEA;
            case DateTimeValue dt -> dt.kind() == DateTimeValue.UNSPECIFIED ? PgTypes.TIMESTAMP : PgTypes.TIMESTAMPTZ;
            case DateTimeOffsetValue dto -> PgTypes.TIMESTAMPTZ;
            case TimeSpanValue ts -> PgTypes.INTERVAL;
            case DateOnlyValue d -> PgTypes.DATE;
            case TimeOnlyValue t -> PgTypes.TIME;
            case ArrayValue a -> arrayOid(a);
            default -> throw cast("Writing values of '" + clrName(v) + "' is not supported for parameters having no NpgsqlDbType or DataTypeName. "
                    + "Try setting one of these values to the expected database type..");
        };
    }

    static int arrayOid(ArrayValue a) throws ProxyException {
        return switch (a.elementTag()) {
            case WireTag.TRUE -> 1000;
            case WireTag.INT16, WireTag.BYTE, WireTag.SBYTE -> 1005;
            case WireTag.INT32 -> 1007;
            case WireTag.INT64 -> 1016;
            case WireTag.SINGLE -> 1021;
            case WireTag.DOUBLE -> 1022;
            case WireTag.DECIMAL -> 1231;
            case WireTag.STRING, WireTag.CHAR -> 1009;
            case WireTag.BINARY -> 1001;
            case WireTag.GUID -> 2951;
            case WireTag.DATEONLY -> 1182;
            case WireTag.TIMEONLY -> 1183;
            case WireTag.TIMESPAN -> 1187;
            case WireTag.DATETIME -> {
                boolean unspecified = true;
                for (Object e : a.elements()) if (e instanceof DateTimeValue d && d.kind() != DateTimeValue.UNSPECIFIED) unspecified = false;
                yield unspecified ? 1115 : 1185;
            }
            case WireTag.DATETIMEOFFSET -> 1185;
            default -> throw cast("Writing values of '" + clrName(a) + "' is not supported for parameters having no NpgsqlDbType or DataTypeName. "
                    + "Try setting one of these values to the expected database type..");
        };
    }

    static String typeName(int oid) {
        return switch (oid) {
            case PgTypes.TIMESTAMPTZ -> "timestamp with time zone";
            case PgTypes.TIMESTAMP -> "timestamp without time zone";
            case PgTypes.DATE -> "date";
            case PgTypes.TIME -> "time without time zone";
            default -> "oid " + oid;
        };
    }

    /** Builds the value of a parameter for its type, with Npgsql's conversion rules and errors. */
    static Bound bind(ParamSpec p, PgTypes types) throws ProxyException {
        Integer oid = null;
        if (p.dbType != null) {
            oid = oidOfDbType(p.dbType);
        } else if (p.dataTypeName != null) {
            oid = types.oidOf(p.dataTypeName);
        }
        if (!p.hasValue) {
            if (oid == null) {
                throw ProxyException.invalidOperation("Parameter '" + p.name + "' must have either its NpgsqlDbType or its DataTypeName or its Value set.");
            }
            return new Bound(oid, null, null);
        }
        Object v = p.value;
        if (v instanceof DbNull) return new Bound(oid == null ? 0 : oid, null, null);
        if (oid == null) oid = inferOid(v);
        return valueOf(oid, text(oid, v, types));
    }

    private static Bound valueOf(int oid, Object encoded) {
        if (encoded instanceof byte[] b) return new Bound(oid, null, b);
        return new Bound(oid, (String) encoded, null);
    }

    /** The text (or bytea bytes) of a non-null value for a type. */
    static Object text(int oid, Object v, PgTypes types) throws ProxyException {
        PgTypes.PgType t = types.get(oid);
        if (t != null && t.isArray() && v instanceof ArrayValue a) return arrayText(t.elemOid(), a, types);
        switch (oid) {
            case PgTypes.TEXT, PgTypes.VARCHAR, PgTypes.BPCHAR, PgTypes.NAME, PgTypes.JSON, PgTypes.JSONB, PgTypes.XML -> {
                if (v instanceof String s) return s;
                if (v instanceof Character c) return String.valueOf(c);
                if (oid == PgTypes.JSON || oid == PgTypes.JSONB) return String.valueOf(v);
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.BYTEA -> {
                if (v instanceof byte[] b) return b;
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.BOOL -> {
                if (v instanceof Boolean b) return b ? "true" : "false";
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.INT2, PgTypes.INT4, PgTypes.INT8 -> {
                BigInteger i = integral(v);
                if (i == null) throw cannotWrite(v, oid, types);
                long min = oid == PgTypes.INT2 ? Short.MIN_VALUE : oid == PgTypes.INT4 ? Integer.MIN_VALUE : Long.MIN_VALUE;
                long max = oid == PgTypes.INT2 ? Short.MAX_VALUE : oid == PgTypes.INT4 ? Integer.MAX_VALUE : Long.MAX_VALUE;
                if (i.compareTo(BigInteger.valueOf(min)) < 0 || i.compareTo(BigInteger.valueOf(max)) > 0) {
                    throw ProxyException.clr("System.OverflowException", "Value was either too large or too small for the target type.");
                }
                return i.toString();
            }
            case PgTypes.FLOAT4, PgTypes.FLOAT8 -> {
                if (v instanceof Float f) return oid == PgTypes.FLOAT4 ? floatText(f) : floatText((double) f);
                if (v instanceof Double d) return oid == PgTypes.FLOAT4 ? floatText((float) (double) d) : floatText(d);
                BigInteger i = integral(v);
                if (i != null) return i.toString();
                if (v instanceof BigDecimal d) return d.toPlainString();
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.NUMERIC, PgTypes.MONEY -> {
                if (v instanceof BigDecimal d) return d.toPlainString();
                BigInteger i = integral(v);
                if (i != null) return i.toString();
                if (v instanceof Double d) return BigDecimal.valueOf(d).toPlainString();
                if (v instanceof Float f) return BigDecimal.valueOf(f).toPlainString();
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.UUID -> {
                if (v instanceof UUID g) return g.toString();
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.DATE -> {
                if (v instanceof DateOnlyValue d) {
                    if (d.dayNumber() == 0) return "-infinity";
                    if (d.dayNumber() == 3652058) return "infinity";
                    return d.toLocalDate().toString();
                }
                if (v instanceof DateTimeValue dt) {
                    if (dt.ticks() == 0) return "-infinity";
                    if (dt.ticks() == WireValues.MAX_TICKS) return "infinity";
                    return WireValues.localDateTimeOf(dt.ticks()).toLocalDate().toString();
                }
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.TIME -> {
                if (v instanceof TimeOnlyValue t2) return PgValues.timeText(t2.ticks());
                if (v instanceof TimeSpanValue ts) return PgValues.timeText(ts.ticks());
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.INTERVAL -> {
                if (v instanceof TimeSpanValue ts) return PgValues.intervalText(ts.ticks());
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.TIMESTAMP -> {
                if (v instanceof DateTimeValue dt) {
                    if (dt.kind() == DateTimeValue.UTC || dt.kind() == DateTimeValue.LOCAL) {
                        throw cast("Cannot write DateTime with Kind=" + (dt.kind() == DateTimeValue.UTC ? "UTC" : "Local")
                                + " to PostgreSQL type 'timestamp without time zone', consider using 'timestamp with time zone'. "
                                + "Note that it's not possible to mix DateTimes with different Kinds in an array, range, or multirange.");
                    }
                    if (dt.ticks() == 0) return "-infinity";
                    if (dt.ticks() == WireValues.MAX_TICKS) return "infinity";
                    return PgValues.timestampText(dt.ticks());
                }
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.TIMESTAMPTZ -> {
                if (v instanceof DateTimeValue dt) {
                    if (dt.kind() == DateTimeValue.UNSPECIFIED) {
                        if (dt.ticks() == 0) return "-infinity";
                        if (dt.ticks() == WireValues.MAX_TICKS) return "infinity";
                        throw cast("Cannot write DateTime with Kind=Unspecified to PostgreSQL type 'timestamp with time zone', only UTC is supported. "
                                + "Note that it's not possible to mix DateTimes with different Kinds in an array, range, or multirange.");
                    }
                    if (dt.ticks() == 0) return "-infinity";
                    if (dt.ticks() == WireValues.MAX_TICKS) return "infinity";
                    return PgValues.timestampText(dt.ticks()) + "+00";
                }
                if (v instanceof DateTimeOffsetValue dto) {
                    if (dto.offsetMinutes() != 0) {
                        throw cast("Cannot write DateTimeOffset with Offset=" + offsetText(dto.offsetMinutes())
                                + " to PostgreSQL type 'timestamp with time zone', only offset 0 (UTC) is supported. ");
                    }
                    return PgValues.timestampText(dto.ticks()) + "+00";
                }
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.CHAR -> {
                if (v instanceof Character c) return String.valueOf(c);
                if (v instanceof String s) return s;
                throw cannotWrite(v, oid, types);
            }
            case PgTypes.OID, PgTypes.XID, PgTypes.CID -> {
                BigInteger i = integral(v);
                if (i == null) throw cannotWrite(v, oid, types);
                return i.toString();
            }
            default -> {
                if (v instanceof byte[]) throw cannotWrite(v, oid, types);
                if (v instanceof String s) return s;
                return String.valueOf(v);
            }
        }
    }

    private static String offsetText(int minutes) {
        int a = Math.abs(minutes);
        return (minutes < 0 ? "-" : "") + String.format("%02d:%02d:00", a / 60, a % 60);
    }

    private static ProxyException cannotWrite(Object v, int oid, PgTypes types) {
        PgTypes.PgType t = types.get(oid);
        String name = t == null ? Integer.toString(oid) : types.dataTypeName(oid, -1);
        return cast("Writing values of '" + clrName(v) + "' is not supported for parameters having DataTypeName '" + name + "'.");
    }

    static BigInteger integral(Object v) {
        return switch (v) {
            case UInt8 x -> BigInteger.valueOf(x.value());
            case Int8 x -> BigInteger.valueOf(x.value());
            case Short x -> BigInteger.valueOf(x);
            case UInt16 x -> BigInteger.valueOf(x.value());
            case Integer x -> BigInteger.valueOf(x);
            case UInt32 x -> BigInteger.valueOf(x.value());
            case Long x -> BigInteger.valueOf(x);
            case UInt64 x -> x.toBigInteger();
            default -> null;
        };
    }

    static String floatText(float f) {
        if (Float.isNaN(f)) return "NaN";
        if (Float.isInfinite(f)) return f > 0 ? "Infinity" : "-Infinity";
        return Float.toString(f);
    }

    static String floatText(double d) {
        if (Double.isNaN(d)) return "NaN";
        if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
        return Double.toString(d);
    }

    private static String arrayText(int elemOid, ArrayValue a, PgTypes types) throws ProxyException {
        var sb = new StringBuilder();
        int[] lengths = a.lengths();
        int[] index = {0};
        appendLevel(sb, a, lengths, 0, index, elemOid, types);
        return sb.toString();
    }

    private static void appendLevel(StringBuilder sb, ArrayValue a, int[] lengths, int dim, int[] index, int elemOid, PgTypes types)
            throws ProxyException {
        sb.append('{');
        for (int i = 0; i < lengths[dim]; i++) {
            if (i > 0) sb.append(',');
            if (dim + 1 < lengths.length) {
                appendLevel(sb, a, lengths, dim + 1, index, elemOid, types);
            } else {
                Object e = a.elements().get(index[0]++);
                if (e == null || e instanceof DbNull) {
                    sb.append("NULL");
                } else {
                    Object t = text(elemOid, e, types);
                    String s = t instanceof byte[] b ? "\\x" + java.util.HexFormat.of().formatHex(b) : (String) t;
                    sb.append('"').append(s.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
                }
            }
        }
        sb.append('}');
    }
}
