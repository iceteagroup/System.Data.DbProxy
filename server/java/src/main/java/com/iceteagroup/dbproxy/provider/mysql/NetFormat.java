// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import java.math.BigDecimal;

/** .NET's invariant-culture formatting of the values MySqlConnector writes into SQL text. */
final class NetFormat {
    private NetFormat() {
    }

    private static final long TICKS_PER_DAY = 864_000_000_000L;
    private static final long TICKS_PER_HOUR = 36_000_000_000L;
    private static final long TICKS_PER_MINUTE = 600_000_000L;
    private static final long TICKS_PER_SECOND = 10_000_000L;

    /** double.ToString("R", InvariantCulture) on .NET Core 3.0+: the shortest round-trippable digits. */
    static String roundTrip(double d) {
        if (Double.isNaN(d)) return "NaN";
        if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
        if (d == 0) return (Double.doubleToRawLongBits(d) < 0) ? "-0" : "0";
        return general(new BigDecimal(Double.toString(Math.abs(d))), d < 0, 15);
    }

    /** float.ToString("R", InvariantCulture). */
    static String roundTrip(float f) {
        if (Float.isNaN(f)) return "NaN";
        if (Float.isInfinite(f)) return f > 0 ? "Infinity" : "-Infinity";
        if (f == 0) return (Float.floatToRawIntBits(f) < 0) ? "-0" : "0";
        return general(new BigDecimal(Float.toString(Math.abs(f))), f < 0, 7);
    }

    /** Number.FormatGeneral with nMaxDigits = max(digit count, precision), exponent as E+dd. */
    private static String general(BigDecimal v, boolean negative, int precision) {
        BigDecimal s = v.stripTrailingZeros();
        String digits = s.unscaledValue().toString();
        int scale = digits.length() - s.scale(); // position of the decimal point
        int maxDigits = Math.max(digits.length(), precision);
        var sb = new StringBuilder();
        if (negative) sb.append('-');
        if (scale > maxDigits || scale < -3) {
            sb.append(digits.charAt(0));
            if (digits.length() > 1) sb.append('.').append(digits, 1, digits.length());
            int exp = scale - 1;
            sb.append('E').append(exp < 0 ? '-' : '+');
            String e = Integer.toString(Math.abs(exp));
            if (e.length() < 2) sb.append('0');
            sb.append(e);
        } else if (scale <= 0) {
            sb.append("0.");
            for (int i = 0; i < -scale; i++) sb.append('0');
            sb.append(digits);
        } else if (scale >= digits.length()) {
            sb.append(digits);
            for (int i = digits.length(); i < scale; i++) sb.append('0');
        } else {
            sb.append(digits, 0, scale).append('.').append(digits, scale, digits.length());
        }
        return sb.toString();
    }

    private static String two(long v) {
        return v < 10 ? "0" + v : Long.toString(v);
    }

    /** "yyyy-MM-dd HH:mm:ss.ffffff" of DateTime ticks. */
    static String dateTime(long ticks) {
        long days = Math.floorDiv(ticks, TICKS_PER_DAY);
        long time = Math.floorMod(ticks, TICKS_PER_DAY);
        var date = java.time.LocalDate.of(1, 1, 1).plusDays(days);
        return date + " " + timeOfDay(time);
    }

    /** "HH:mm:ss.ffffff" of a time of day in ticks. */
    static String timeOfDay(long ticks) {
        long h = ticks / TICKS_PER_HOUR;
        long m = ticks / TICKS_PER_MINUTE % 60;
        long s = ticks / TICKS_PER_SECOND % 60;
        long f = ticks % TICKS_PER_SECOND / 10;
        return two(h) + ":" + two(m) + ":" + two(s) + "." + String.format("%06d", f);
    }

    /** TimeSpan as MySqlConnector writes it: [-]{Days*24+Hours}:mm:ss.ffffff. */
    static String timeSpan(long ticks) {
        var sb = new StringBuilder();
        long t = ticks;
        if (t < 0) {
            sb.append('-');
            t = -t;
        }
        long hours = t / TICKS_PER_HOUR;
        long m = t / TICKS_PER_MINUTE % 60;
        long s = t / TICKS_PER_SECOND % 60;
        long f = t % TICKS_PER_SECOND / 10;
        sb.append(hours).append(':').append(two(m)).append(':').append(two(s)).append('.').append(String.format("%06d", f));
        return sb.toString();
    }
}
