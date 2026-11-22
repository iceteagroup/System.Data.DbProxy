// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.wire.WireValues;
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
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Text-protocol values decoded as MySqlConnector's column readers decode them (GetValue): the same CLR types, the same
 * parsers (Utf8Parser, including System.Decimal's rounding and range) and the same failures.
 */
final class MyValues {
    private MyValues() {
    }

    static final String FORMAT_DEFAULT = "One of the identified items was in an invalid format.";

    /** Thrown for a value MySqlConnector cannot read: becomes a ValueError of the given kind. */
    static final class ReadFailure extends Exception {
        private static final long serialVersionUID = 1L;
        final int kind;

        ReadFailure(int kind, String message) {
            super(message, null, false, false);
            this.kind = kind;
        }
    }

    /** Offsets and lengths (-1 = NULL) of the values of a text-protocol row. */
    static int[] split(byte[] row, int columns) {
        int[] spans = new int[columns * 2];
        int p = 0;
        for (int i = 0; i < columns; i++) {
            int first = row[p] & 0xFF;
            long len;
            if (first < 0xFB) {
                len = first;
                p += 1;
            } else if (first == 0xFB) {
                spans[i * 2] = -1;
                spans[i * 2 + 1] = -1;
                p += 1;
                continue;
            } else if (first == 0xFC) {
                len = (row[p + 1] & 0xFF) | (row[p + 2] & 0xFF) << 8;
                p += 3;
            } else if (first == 0xFD) {
                len = (row[p + 1] & 0xFF) | (row[p + 2] & 0xFF) << 8 | (row[p + 3] & 0xFF) << 16;
                p += 4;
            } else {
                len = 0;
                for (int k = 8; k >= 1; k--) len = (len << 8) | (row[p + k] & 0xFF);
                p += 9;
            }
            spans[i * 2] = p;
            spans[i * 2 + 1] = (int) len;
            p += (int) len;
        }
        return spans;
    }

    /** GetValue: the value, DbNull, or a ValueError. */
    static Object value(byte[] row, int[] spans, int ordinal, MyColumn c, boolean treatTinyAsBoolean, boolean convertZeroDateTime) {
        int off = spans[ordinal * 2];
        if (off < 0) return DbNull.INSTANCE;
        int len = spans[ordinal * 2 + 1];
        try {
            return read(row, off, len, c, treatTinyAsBoolean, convertZeroDateTime);
        } catch (ReadFailure f) {
            return new ValueError(f.kind, f.getMessage());
        }
    }

    static String text(byte[] b, int off, int len) {
        return new String(b, off, len, StandardCharsets.UTF_8);
    }

    static Object read(byte[] b, int off, int len, MyColumn c, boolean treatTinyAsBoolean, boolean convertZeroDateTime) throws ReadFailure {
        boolean unsigned = c.unsigned();
        switch (c.type) {
            case MyTypes.T_TINY:
                if (treatTinyAsBoolean && c.length == 1 && !unsigned) return len > 0 && b[off] != '0';
                return unsigned ? new UInt8((int) parseUnsigned(b, off, len, 0xFFL)) : new Int8((byte) parseSigned(b, off, len, Byte.MIN_VALUE, Byte.MAX_VALUE));
            case MyTypes.T_INT24, MyTypes.T_LONG:
                return unsigned ? new UInt32(parseUnsigned(b, off, len, 0xFFFFFFFFL)) : (Object) (int) parseSigned(b, off, len, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case MyTypes.T_LONGLONG:
                return unsigned ? new UInt64(parseUInt64(b, off, len)) : (Object) parseSigned(b, off, len, Long.MIN_VALUE, Long.MAX_VALUE);
            case MyTypes.T_SHORT:
                return unsigned ? new UInt16((int) parseUnsigned(b, off, len, 0xFFFFL)) : (Object) (short) parseSigned(b, off, len, Short.MIN_VALUE, Short.MAX_VALUE);
            case MyTypes.T_YEAR:
                return (int) parseSigned(b, off, len, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case MyTypes.T_BIT:
                return new UInt64(bit(b, off, len, c));
            case MyTypes.T_STRING:
                if (c.charset != MyTypes.BINARY_CHARSET) {
                    if (MyTypes.charLength(c.length, c.charset) == 36) return guid(b, off, len);
                    return text(b, off, len);
                }
                return bytes(b, off, len);
            case MyTypes.T_VAR_STRING, MyTypes.T_VARCHAR, MyTypes.T_TINY_BLOB, MyTypes.T_BLOB, MyTypes.T_MEDIUM_BLOB, MyTypes.T_LONG_BLOB, MyTypes.T_ENUM,
                    MyTypes.T_SET:
                return c.charset != MyTypes.BINARY_CHARSET ? text(b, off, len) : bytes(b, off, len);
            case MyTypes.T_JSON:
                return text(b, off, len);
            case MyTypes.T_DATE, MyTypes.T_DATETIME, MyTypes.T_NEWDATE, MyTypes.T_TIMESTAMP:
                return dateTime(b, off, len, convertZeroDateTime);
            case MyTypes.T_TIME:
                return new TimeSpanValue(timeSpan(b, off, len));
            case MyTypes.T_FLOAT:
                return parseFloat(b, off, len);
            case MyTypes.T_DOUBLE:
                return parseDouble(b, off, len);
            case MyTypes.T_DECIMAL, MyTypes.T_NEWDECIMAL: {
                BigDecimal d = NetDecimal.parse(b, off, len);
                if (d == null) throw new ReadFailure(WireValues.VE_FORMAT, FORMAT_DEFAULT);
                return d;
            }
            case MyTypes.T_GEOMETRY:
                return bytes(b, off, len);
            case MyTypes.T_NULL:
                return DbNull.INSTANCE;
            default:
                throw new ReadFailure(WireValues.VE_NOT_SUPPORTED, "Reading " + c.type + " not implemented");
        }
    }

    static byte[] bytes(byte[] b, int off, int len) {
        byte[] r = new byte[len];
        System.arraycopy(b, off, r, 0, len);
        return r;
    }

    /** Utf8Parser.TryParse for a signed integer type: optional sign, digits only, in range. */
    static long parseSigned(byte[] b, int off, int len, long min, long max) throws ReadFailure {
        BigInteger v = integer(b, off, len, true);
        if (v == null || v.compareTo(BigInteger.valueOf(min)) < 0 || v.compareTo(BigInteger.valueOf(max)) > 0) {
            throw new ReadFailure(WireValues.VE_FORMAT, FORMAT_DEFAULT);
        }
        return v.longValue();
    }

    static long parseUnsigned(byte[] b, int off, int len, long max) throws ReadFailure {
        BigInteger v = integer(b, off, len, false);
        if (v == null || v.signum() < 0 || v.compareTo(BigInteger.valueOf(max)) > 0) throw new ReadFailure(WireValues.VE_FORMAT, FORMAT_DEFAULT);
        return v.longValue();
    }

    private static final BigInteger MAX_UINT64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    static long parseUInt64(byte[] b, int off, int len) throws ReadFailure {
        BigInteger v = integer(b, off, len, false);
        if (v == null || v.signum() < 0 || v.compareTo(MAX_UINT64) > 0) throw new ReadFailure(WireValues.VE_FORMAT, FORMAT_DEFAULT);
        return v.longValue();
    }

    private static BigInteger integer(byte[] b, int off, int len, boolean allowMinus) {
        if (len == 0) return null;
        int p = off;
        int end = off + len;
        boolean negative = false;
        if (b[p] == '-' && allowMinus) {
            negative = true;
            p++;
        } else if (b[p] == '+') {
            p++;
        }
        if (p == end || end - p > 40) return null;
        for (int i = p; i < end; i++) if (b[i] < '0' || b[i] > '9') return null;
        BigInteger v = new BigInteger(new String(b, p, end - p, StandardCharsets.US_ASCII));
        return negative ? v.negate() : v;
    }

    /** BitColumnReader. */
    static long bit(byte[] b, int off, int len, MyColumn c) throws ReadFailure {
        if ((c.flags & MyTypes.F_BINARY) == 0) {
            long v = 0;
            for (int i = 0; i < len; i++) v = v * 256 + (b[off + i] & 0xFF);
            return v;
        }
        if (c.length <= 5 && len == 1 && (b[off] & 0xFF) < (1 << (int) c.length)) return b[off] & 0xFF;
        return parseUInt64(b, off, len);
    }

    static UUID guid(byte[] b, int off, int len) throws ReadFailure {
        String s = text(b, off, len);
        if (len == 36 && s.matches("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")) return UUID.fromString(s);
        throw new ReadFailure(WireValues.VE_FORMAT, "Could not parse CHAR(36) value as Guid: " + s);
    }

    private static final Pattern FLOAT = Pattern.compile("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?");

    static float parseFloat(byte[] b, int off, int len) throws ReadFailure {
        String s = text(b, off, len);
        if (FLOAT.matcher(s).matches()) return Float.parseFloat(s);
        switch (s) {
            case "-inf":
                return Float.NEGATIVE_INFINITY;
            case "inf":
                return Float.POSITIVE_INFINITY;
            case "nan":
                return Float.NaN;
            default:
                throw new ReadFailure(WireValues.VE_FORMAT, "Couldn't parse value as float: " + s);
        }
    }

    static double parseDouble(byte[] b, int off, int len) throws ReadFailure {
        String s = text(b, off, len);
        if (FLOAT.matcher(s).matches()) return Double.parseDouble(s);
        switch (s) {
            case "-inf":
                return Double.NEGATIVE_INFINITY;
            case "inf":
                return Double.POSITIVE_INFINITY;
            case "nan":
                return Double.NaN;
            default:
                throw new ReadFailure(WireValues.VE_FORMAT, "Couldn't parse value as double: " + s);
        }
    }

    private static int digits(byte[] b, int off, int n) {
        int v = 0;
        for (int i = 0; i < n; i++) {
            int d = b[off + i] - '0';
            if (d < 0 || d > 9) return -1;
            v = v * 10 + d;
        }
        return v;
    }

    /** TextDateTimeColumnReader.ParseDateTime (DateTimeKind.Unspecified, AllowZeroDateTime=false). */
    static Object dateTime(byte[] b, int off, int len, boolean convertZeroDateTime) throws ReadFailure {
        String invalid = "Couldn't interpret value as a valid DateTime: " + text(b, off, len);
        if (len < 10 || b[off + 4] != '-' || b[off + 7] != '-') throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        int year = digits(b, off, 4);
        int month = digits(b, off + 5, 2);
        int day = digits(b, off + 8, 2);
        if (year < 0 || month < 0 || day < 0) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        if (year == 0 && month == 0 && day == 0) {
            if (convertZeroDateTime) return new DateTimeValue(0, DateTimeValue.UNSPECIFIED);
            throw new ReadFailure(WireValues.VE_INVALID_CAST, "Unable to convert MySQL date/time to System.DateTime, set AllowZeroDateTime=True or "
                    + "ConvertZeroDateTime=True in the connection string. See https://mysqlconnector.net/connection-options/");
        }
        int hour = 0;
        int minute = 0;
        int second = 0;
        long ticks = 0;
        if (len != 10) {
            if (len < 19 || b[off + 10] != ' ' || b[off + 13] != ':' || b[off + 16] != ':') throw new ReadFailure(WireValues.VE_FORMAT, invalid);
            hour = digits(b, off + 11, 2);
            minute = digits(b, off + 14, 2);
            second = digits(b, off + 17, 2);
            if (hour < 0 || minute < 0 || second < 0) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
            if (len != 19) {
                if (b[off + 19] != '.' || len < 21 || len > 27) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
                int f = digits(b, off + 20, len - 20);
                if (f < 0) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
                ticks = f;
                for (int d = len - 20; d < 7; d++) ticks *= 10;
            }
        }
        try {
            LocalDateTime t = LocalDateTime.of(year, month, day, hour, minute, second);
            return new DateTimeValue(WireValues.ticksOf(t) + ticks, DateTimeValue.UNSPECIFIED);
        } catch (DateTimeException ex) {
            throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        }
    }

    /** Utility.ParseTimeSpan: [-]h(0-838):mm:ss[.ffffff]. */
    static long timeSpan(byte[] b, int off, int len) throws ReadFailure {
        String s = text(b, off, len);
        String invalid = "Couldn't interpret value as a valid TimeSpan: " + s;
        int p = 0;
        boolean negative = false;
        if (s.startsWith("-")) {
            negative = true;
            p = 1;
        }
        int colon = s.indexOf(':', p);
        if (colon <= p) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        String hs = s.substring(p, colon);
        if (!hs.matches("[+-]?\\d+") || hs.length() > 10) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        long hours = Long.parseLong(hs);
        if (hours < 0 || hours > 838) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        String rest = s.substring(colon + 1);
        if (rest.length() < 5 || rest.charAt(2) != ':' || !rest.substring(0, 2).matches("\\d\\d") || !rest.substring(3, 5).matches("\\d\\d")) {
            throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        }
        int minutes = Integer.parseInt(rest.substring(0, 2));
        int seconds = Integer.parseInt(rest.substring(3, 5));
        if (minutes > 59 || seconds > 59) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
        long micros = 0;
        if (rest.length() > 5) {
            if (rest.charAt(5) != '.') throw new ReadFailure(WireValues.VE_FORMAT, invalid);
            String fs = rest.substring(6);
            if (!fs.matches("\\d+") || fs.length() > 6) throw new ReadFailure(WireValues.VE_FORMAT, invalid);
            micros = Long.parseLong(fs);
            for (int d = fs.length(); d < 6; d++) micros *= 10;
        }
        long ticks = (hours * 3600 + minutes * 60L + seconds) * WireValues.TICKS_PER_SECOND + micros * 10;
        return negative ? -ticks : ticks;
    }

    static String bytesToText(Object v) {
        return v instanceof byte[] a ? new String(a, StandardCharsets.UTF_8) : String.valueOf(v);
    }
}
