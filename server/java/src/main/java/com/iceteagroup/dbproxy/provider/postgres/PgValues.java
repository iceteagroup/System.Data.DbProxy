// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import com.iceteagroup.dbproxy.wire.WireTag;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.ArrayValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.DecimalSpecial;
import com.iceteagroup.dbproxy.wire.WireValues.TimeOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.UInt32;
import com.iceteagroup.dbproxy.wire.WireValues.UInt64;
import com.iceteagroup.dbproxy.wire.WireValues.ValueError;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** PostgreSQL text-format values to the .NET values Npgsql produces (PROTOCOL.md 11.1). */
final class PgValues {
    private PgValues() {
    }

    static final String MONTHS_MESSAGE = "Cannot read interval values with non-zero months as TimeSpan, since that type doesn't support months. "
            + "Consider using NodaTime Period which better corresponds to PostgreSQL interval, or read the value as NpgsqlInterval, or "
            + "transform the interval to not contain months or years in PostgreSQL before reading it.";

    /** Decodes a non-NULL value of a column. */
    static Object decode(PgTypes types, int oid, int typmod, byte[] raw) {
        String s = new String(raw, StandardCharsets.UTF_8);
        try {
            PgTypes.PgType t = types.get(oid);
            if (t != null && t.isArray()) return decodeArray(types, t.elemOid(), s);
            return decodeScalar(oid, typmod, s);
        } catch (RuntimeException ex) {
            return new ValueError(WireValues.VE_INVALID_CAST, ex.getMessage() == null ? "Invalid value" : ex.getMessage());
        }
    }

    static Object decodeScalar(int oid, int typmod, String s) {
        return switch (oid) {
            case PgTypes.BOOL -> s.equals("t") || s.equals("true");
            case PgTypes.INT2 -> Short.parseShort(s);
            case PgTypes.INT4 -> Integer.parseInt(s);
            case PgTypes.INT8 -> Long.parseLong(s);
            case PgTypes.OID, PgTypes.XID, PgTypes.CID -> new UInt32(Long.parseLong(s));
            case PgTypes.XID8 -> new UInt64(Long.parseUnsignedLong(s));
            case PgTypes.FLOAT4 -> switch (s) {
                case "NaN" -> Float.NaN;
                case "Infinity" -> Float.POSITIVE_INFINITY;
                case "-Infinity" -> Float.NEGATIVE_INFINITY;
                default -> Float.parseFloat(s);
            };
            case PgTypes.FLOAT8 -> switch (s) {
                case "NaN" -> Double.NaN;
                case "Infinity" -> Double.POSITIVE_INFINITY;
                case "-Infinity" -> Double.NEGATIVE_INFINITY;
                default -> Double.parseDouble(s);
            };
            case PgTypes.NUMERIC -> switch (s) {
                case "NaN" -> DecimalSpecial.NAN;
                case "Infinity" -> DecimalSpecial.POSITIVE_INFINITY;
                case "-Infinity" -> DecimalSpecial.NEGATIVE_INFINITY;
                default -> new BigDecimal(s);
            };
            case PgTypes.MONEY -> parseMoney(s);
            case PgTypes.CHAR -> s.isEmpty() ? '\0' : s.charAt(0);
            case PgTypes.BYTEA -> parseBytea(s);
            case PgTypes.DATE -> parseDate(s);
            case PgTypes.TIME -> new TimeOnlyValue(parseTimeTicks(s));
            case PgTypes.TIMETZ -> parseTimeTz(s);
            case PgTypes.TIMESTAMP -> parseTimestamp(s, false);
            case PgTypes.TIMESTAMPTZ -> parseTimestamp(s, true);
            case PgTypes.INTERVAL -> parseInterval(s);
            case PgTypes.UUID -> java.util.UUID.fromString(s);
            case PgTypes.BIT -> typmod == 1 ? (Object) s.equals("1") : s;
            case PgTypes.VOID -> DbNull.INSTANCE;
            default -> s;
        };
    }

    /** money text in any lc_monetary: digits, optional sign or parentheses, the last '.'/',' before two digits is the decimal mark. */
    static BigDecimal parseMoney(String s) {
        boolean negative = s.contains("-") || s.contains("(");
        var digits = new StringBuilder();
        int decimals = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) {
                digits.append(c);
                if (decimals >= 0) decimals++;
            } else if ((c == '.' || c == ',') && isDecimalMark(s, i)) {
                decimals = 0;
            }
        }
        BigDecimal v = new BigDecimal(new java.math.BigInteger(digits.length() == 0 ? "0" : digits.toString()), Math.max(decimals, 0));
        if (decimals < 0) v = v.setScale(2);
        return negative ? v.negate() : v;
    }

    private static boolean isDecimalMark(String s, int i) {
        int n = 0;
        int j = i + 1;
        while (j < s.length() && Character.isDigit(s.charAt(j))) {
            n++;
            j++;
        }
        for (int k = j; k < s.length(); k++) if (s.charAt(k) == '.' || s.charAt(k) == ',') return false;
        return n > 0 && n != 3;
    }

    static byte[] parseBytea(String s) {
        if (s.startsWith("\\x")) {
            int n = (s.length() - 2) / 2;
            byte[] b = new byte[n];
            for (int i = 0; i < n; i++) b[i] = (byte) Integer.parseInt(s.substring(2 + 2 * i, 4 + 2 * i), 16);
            return b;
        }
        var out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '\\') {
                out.write('\\');
                i++;
            } else if (c == '\\' && i + 3 < s.length()) {
                out.write(Integer.parseInt(s.substring(i + 1, i + 4), 8));
                i += 3;
            } else {
                out.write(c);
            }
        }
        return out.toByteArray();
    }

    static Object parseDate(String s) {
        if (s.equals("infinity")) return new DateOnlyValue(3652058);
        if (s.equals("-infinity")) return new DateOnlyValue(0);
        if (s.endsWith(" BC")) throw new IllegalArgumentException("Out of the range of DateOnly (year must be between 1 and 9999)");
        return DateOnlyValue.of(LocalDate.parse(s));
    }

    /** "HH:MM:SS[.ffffff]" to ticks. */
    static long parseTimeTicks(String s) {
        int h = Integer.parseInt(s.substring(0, 2));
        int m = Integer.parseInt(s.substring(3, 5));
        int sec = Integer.parseInt(s.substring(6, 8));
        long ticks = (h * 3600L + m * 60L + sec) * WireValues.TICKS_PER_SECOND;
        if (s.length() > 8 && s.charAt(8) == '.') {
            int end = 9;
            while (end < s.length() && Character.isDigit(s.charAt(end))) end++;
            String frac = (s.substring(9, end) + "0000000").substring(0, 7);
            ticks += Long.parseLong(frac);
        }
        return ticks;
    }

    static int timeLength(String s) {
        int end = 8;
        if (s.length() > 8 && s.charAt(8) == '.') {
            end = 9;
            while (end < s.length() && Character.isDigit(s.charAt(end))) end++;
        }
        return end;
    }

    /** "+HH[:MM[:SS]]" to minutes (seconds rounded away as Npgsql does). */
    static int parseOffsetMinutes(String s) {
        int sign = s.charAt(0) == '-' ? -1 : 1;
        String[] parts = s.substring(1).split(":");
        int h = Integer.parseInt(parts[0]);
        int m = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        int sec = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
        int total = h * 3600 + m * 60 + sec;
        return sign * (int) Math.round(total / 60.0);
    }

    static DateTimeOffsetValue parseTimeTz(String s) {
        int end = timeLength(s);
        long ticks = parseTimeTicks(s.substring(0, end));
        int offset = parseOffsetMinutes(s.substring(end));
        return new DateTimeOffsetValue(WireValues.TICKS_PER_DAY + ticks, offset);
    }

    static Object parseTimestamp(String s, boolean tz) {
        if (s.equals("infinity")) return new DateTimeValue(WireValues.MAX_TICKS, DateTimeValue.UNSPECIFIED);
        if (s.equals("-infinity")) return new DateTimeValue(0, DateTimeValue.UNSPECIFIED);
        if (s.endsWith(" BC")) throw new IllegalArgumentException("Out of the range of DateTime (year must be between 1 and 9999)");
        int space = s.indexOf(' ');
        LocalDate date = LocalDate.parse(s.substring(0, space));
        String rest = s.substring(space + 1);
        int end = timeLength(rest);
        long timeTicks = parseTimeTicks(rest.substring(0, end));
        long ticks = WireValues.ticksOf(date.atStartOfDay()) + timeTicks;
        if (!tz) return new DateTimeValue(ticks, DateTimeValue.UNSPECIFIED);
        int offset = parseOffsetMinutesExact(rest.substring(end));
        long utc = ticks - offset * WireValues.TICKS_PER_SECOND;
        if (utc < 0 || utc > WireValues.MAX_TICKS) throw new IllegalArgumentException("Out of the range of DateTime");
        return new DateTimeValue(utc, DateTimeValue.UTC);
    }

    /** Offset in seconds. */
    private static int parseOffsetMinutesExact(String s) {
        int sign = s.charAt(0) == '-' ? -1 : 1;
        String[] parts = s.substring(1).split(":");
        int total = Integer.parseInt(parts[0]) * 3600 + (parts.length > 1 ? Integer.parseInt(parts[1]) * 60 : 0)
                + (parts.length > 2 ? Integer.parseInt(parts[2]) : 0);
        return sign * total;
    }

    /** IntervalStyle postgres: "1 year 2 mons 3 days 04:05:06.5", "-1 days +02:00:00". */
    static Object parseInterval(String s) {
        long months = 0;
        long days = 0;
        long timeTicks = 0;
        String[] tok = s.trim().split("\\s+");
        for (int i = 0; i < tok.length; i++) {
            String t = tok[i];
            if (t.contains(":")) {
                int sign = 1;
                if (t.startsWith("-")) {
                    sign = -1;
                    t = t.substring(1);
                } else if (t.startsWith("+")) {
                    t = t.substring(1);
                }
                String[] hms = t.split(":");
                long h = Long.parseLong(hms[0]);
                long m = Long.parseLong(hms[1]);
                String secPart = hms.length > 2 ? hms[2] : "0";
                long sec;
                long frac = 0;
                int dot = secPart.indexOf('.');
                if (dot >= 0) {
                    sec = Long.parseLong(secPart.substring(0, dot));
                    frac = Long.parseLong((secPart.substring(dot + 1) + "0000000").substring(0, 7));
                } else {
                    sec = Long.parseLong(secPart);
                }
                timeTicks += sign * ((h * 3600 + m * 60 + sec) * WireValues.TICKS_PER_SECOND + frac);
            } else if (i + 1 < tok.length) {
                long v = Long.parseLong(t);
                String unit = tok[++i];
                if (unit.startsWith("year")) months += 12 * v;
                else if (unit.startsWith("mon")) months += v;
                else if (unit.startsWith("day")) days += v;
                else throw new IllegalArgumentException("Unsupported interval " + s);
            }
        }
        if (months != 0) return new ValueError(WireValues.VE_INVALID_CAST, MONTHS_MESSAGE);
        return new TimeSpanValue(days * WireValues.TICKS_PER_DAY + timeTicks);
    }

    // ------------------------------------------------------------------ arrays

    static int elementTag(int elemOid) {
        return switch (elemOid) {
            case PgTypes.BOOL -> WireTag.TRUE;
            case PgTypes.INT2 -> WireTag.INT16;
            case PgTypes.INT4 -> WireTag.INT32;
            case PgTypes.INT8 -> WireTag.INT64;
            case PgTypes.FLOAT4 -> WireTag.SINGLE;
            case PgTypes.FLOAT8 -> WireTag.DOUBLE;
            case PgTypes.NUMERIC, PgTypes.MONEY -> WireTag.DECIMAL;
            case PgTypes.CHAR -> WireTag.CHAR;
            case PgTypes.BYTEA -> WireTag.BINARY;
            case PgTypes.DATE -> WireTag.DATEONLY;
            case PgTypes.TIME -> WireTag.TIMEONLY;
            case PgTypes.TIMESTAMP, PgTypes.TIMESTAMPTZ -> WireTag.DATETIME;
            case PgTypes.TIMETZ -> WireTag.DATETIMEOFFSET;
            case PgTypes.INTERVAL -> WireTag.TIMESPAN;
            case PgTypes.UUID -> WireTag.GUID;
            case PgTypes.OID, PgTypes.XID, PgTypes.CID -> WireTag.UINT32;
            default -> WireTag.STRING;
        };
    }

    static boolean isReferenceTag(int tag) {
        return tag == WireTag.STRING || tag == WireTag.BINARY;
    }

    static Object decodeArray(PgTypes types, int elemOid, String s) {
        int i = 0;
        if (s.startsWith("[")) {
            int eq = s.indexOf('=');
            i = eq + 1;
        }
        char delim = types.delimiter(elemOid);
        var parser = new ArrayParser(s, i, delim);
        List<Object> root = parser.parse();
        int tag = elementTag(elemOid);
        List<Integer> lengths = new ArrayList<>();
        Object level = root;
        while (level instanceof List<?> l) {
            lengths.add(l.size());
            level = l.isEmpty() ? null : l.get(0);
        }
        if (lengths.size() > 3) throw new IllegalArgumentException("Arrays of more than 3 dimensions are not supported");
        var flat = new ArrayList<Object>();
        flatten(root, flat);
        var elements = new ArrayList<Object>(flat.size());
        for (Object e : flat) {
            if (e == null) {
                if (!isReferenceTag(tag)) {
                    return new ValueError(WireValues.VE_INVALID_CAST,
                            "Cannot read a null array element into an array of a non-nullable element type " + WireTag.clrName(tag) + ".");
                }
                elements.add(DbNull.INSTANCE);
                continue;
            }
            Object v = decodeScalar(elemOid, -1, (String) e);
            if (v instanceof ValueError ve) return ve;
            if (v instanceof DecimalSpecial ds) {
                return new ValueError(WireValues.VE_INVALID_CAST, "Numeric " + ds + " value cannot be read as System.Decimal.");
            }
            if (tag == WireTag.STRING && !(v instanceof String)) v = e;
            elements.add(v);
        }
        int[] lens = lengths.isEmpty() ? new int[] {0} : lengths.stream().mapToInt(Integer::intValue).toArray();
        if (lens.length == 0) lens = new int[] {0};
        return new ArrayValue(tag, false, lens, elements);
    }

    @SuppressWarnings("unchecked")
    private static void flatten(Object node, List<Object> out) {
        if (node instanceof List<?> l) {
            for (Object o : l) flatten(o, out);
        } else {
            out.add(node);
        }
    }

    /** Parses PostgreSQL's array text output into nested lists of String (null = NULL). */
    private static final class ArrayParser {
        private final String s;
        private int pos;
        private final char delim;

        ArrayParser(String s, int pos, char delim) {
            this.s = s;
            this.pos = pos;
            this.delim = delim;
        }

        List<Object> parse() {
            skipWs();
            if (s.charAt(pos) != '{') throw new IllegalArgumentException("Invalid array literal");
            return list();
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private List<Object> list() {
            pos++; // '{'
            var items = new ArrayList<Object>();
            skipWs();
            if (s.charAt(pos) == '}') {
                pos++;
                return items;
            }
            while (true) {
                skipWs();
                char c = s.charAt(pos);
                if (c == '{') {
                    items.add(list());
                } else if (c == '"') {
                    pos++;
                    var sb = new StringBuilder();
                    while (s.charAt(pos) != '"') {
                        if (s.charAt(pos) == '\\') pos++;
                        sb.append(s.charAt(pos++));
                    }
                    pos++;
                    items.add(sb.toString());
                } else {
                    int start = pos;
                    while (s.charAt(pos) != delim && s.charAt(pos) != '}') pos++;
                    String v = s.substring(start, pos).trim();
                    items.add(v.equalsIgnoreCase("NULL") ? null : v);
                }
                skipWs();
                char d = s.charAt(pos++);
                if (d == '}') return items;
                if (d != delim) throw new IllegalArgumentException("Invalid array literal");
            }
        }
    }

    // ------------------------------------------------------------------ parameter text

    static String timestampText(long ticks) {
        LocalDateTime t = WireValues.localDateTimeOf(ticks);
        long micros = Math.floorMod(ticks, WireValues.TICKS_PER_SECOND) / 10;
        return String.format("%04d-%02d-%02d %02d:%02d:%02d.%06d", t.getYear(), t.getMonthValue(), t.getDayOfMonth(), t.getHour(),
                t.getMinute(), t.getSecond(), micros);
    }

    static String timeText(long ticks) {
        long s = ticks / WireValues.TICKS_PER_SECOND;
        long micros = (ticks % WireValues.TICKS_PER_SECOND) / 10;
        return String.format("%02d:%02d:%02d.%06d", s / 3600, (s / 60) % 60, s % 60, micros);
    }

    /** TimeSpan as Npgsql writes it: whole days and the rest as time (months 0). */
    static String intervalText(long ticks) {
        long days = ticks / WireValues.TICKS_PER_DAY;
        long rest = ticks % WireValues.TICKS_PER_DAY;
        long micros = rest / 10;
        String sign = micros < 0 ? "-" : "+";
        micros = Math.abs(micros);
        long secs = micros / 1_000_000;
        return days + " days " + sign + String.format("%02d:%02d:%02d.%06d", secs / 3600, (secs / 60) % 60, secs % 60, micros % 1_000_000);
    }
}
