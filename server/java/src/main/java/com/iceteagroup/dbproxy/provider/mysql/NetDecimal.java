// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * System.Buffers.Text.Utf8Parser.TryParse(out decimal) of .NET: the number is read into a 30-digit buffer and
 * converted by Number.TryNumberToDecimal, which keeps at most 29 significant digits and a scale of at most 28,
 * rounding half to even, and fails beyond the range of System.Decimal. MySqlConnector reads DECIMAL columns with it.
 */
final class NetDecimal {
    private NetDecimal() {
    }

    private static final int DECIMAL_PRECISION = 29;
    private static final int MAX_DIGITS = 30; // DecimalNumberBufferLength (31) - 1
    private static final BigInteger LIMIT = new BigInteger("199999999999999999999999", 16); // (2^96 - 1) / 10
    private static final BigInteger TWO_96 = BigInteger.ONE.shiftLeft(96);
    private static final BigInteger OVERFLOW_VALUE = new BigInteger("19999999999999999999999A", 16);
    private static final long ULONG_MAX_DIV_10 = 1844674407370955161L;

    /** Returns the parsed value, or null where .NET fails (bad format, value out of range, trailing characters). */
    static BigDecimal parse(byte[] src, int off, int len) {
        byte[] digits = new byte[MAX_DIGITS + 1];
        int digitsCount;
        int scale = 0;
        boolean negative = false;
        boolean hasNonZeroTail = false;
        if (len == 0) return null;
        int end = off + len;
        int i = off;
        byte c = src[i];
        if (c == '-' || c == '+') {
            negative = c == '-';
            i++;
            if (i == end) return null;
            c = src[i];
        }
        int startBefore = i;
        int digitCount = 0;
        while (i != end && src[i] == '0') i++;
        if (i == end) return convert(digits, 0, 0, negative, false);
        int startNonLeading = i;
        int tail = 0;
        while (i != end) {
            int v = src[i] - '0';
            if (v < 0 || v > 9) break;
            i++;
            digitCount++;
            if (digitCount >= MAX_DIGITS) tail |= v;
        }
        hasNonZeroTail = tail != 0;
        int numBefore = i - startBefore;
        int numNonLeadingBefore = i - startNonLeading;
        int copy = Math.min(numNonLeadingBefore, MAX_DIGITS);
        System.arraycopy(src, startNonLeading, digits, 0, copy);
        int dst = copy;
        scale = numNonLeadingBefore;
        if (i == end) return convert(digits, dst, scale, negative, hasNonZeroTail);
        c = src[i];
        int numAfter = 0;
        if (c == '.') {
            i++;
            int startAfter = i;
            while (i != end) {
                int v = src[i] - '0';
                if (v < 0 || v > 9) break;
                i++;
                digitCount++;
                if (digitCount >= MAX_DIGITS) tail |= v;
            }
            hasNonZeroTail = tail != 0;
            numAfter = i - startAfter;
            int startCopy = startAfter;
            if (dst == 0) {
                while (startCopy < i && src[startCopy] == '0') {
                    scale--;
                    startCopy++;
                }
            }
            int n = Math.min(i - startCopy, MAX_DIGITS - dst);
            System.arraycopy(src, startCopy, digits, dst, n);
            dst += n;
            if (i == end) {
                if (numBefore == 0 && numAfter == 0) return null;
                return convert(digits, dst, scale, negative, hasNonZeroTail);
            }
            c = src[i];
        }
        if (numBefore == 0 && numAfter == 0) return null;
        if ((c & ~0x20) != 'E') return null; // trailing characters: bytesConsumed != length
        i++;
        if (i == end) return null;
        boolean expNegative = false;
        c = src[i];
        if (c == '-' || c == '+') {
            expNegative = c == '-';
            i++;
            if (i == end) return null;
            c = src[i];
        }
        if (c < '0' || c > '9') return null;
        long exp = 0;
        while (i != end && src[i] >= '0' && src[i] <= '9') {
            if (exp < 10_000_000_000L) exp = exp * 10 + (src[i] - '0');
            i++;
        }
        if (i != end) return null;
        long s = expNegative ? (long) scale - exp : (long) scale + exp;
        s = Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, s));
        return convert(digits, dst, (int) s, negative, hasNonZeroTail);
    }

    /** Number.TryNumberToDecimal. */
    private static BigDecimal convert(byte[] digits, int count, int e, boolean negative, boolean hasNonZeroTail) {
        int p = 0;
        int c = p < count ? digits[p] : 0;
        if (c == 0) {
            return signed(BigInteger.ZERO, Math.max(0, Math.min(28, -e)), false);
        }
        if (e > DECIMAL_PRECISION) return null;
        long low64 = 0;
        while (e > -28) {
            e--;
            low64 *= 10;
            low64 += c - '0';
            p++;
            c = p < count ? digits[p] : 0;
            if (Long.compareUnsigned(low64, ULONG_MAX_DIV_10) >= 0) break;
            if (c == 0) {
                while (e > 0) {
                    e--;
                    low64 *= 10;
                    if (Long.compareUnsigned(low64, ULONG_MAX_DIV_10) >= 0) break;
                }
                break;
            }
        }
        BigInteger value = new BigInteger(Long.toUnsignedString(low64));
        while ((e > 0 || (c != 0 && e > -28)) && (value.compareTo(LIMIT) < 0 || (value.equals(LIMIT) && c <= '5'))) {
            value = value.multiply(BigInteger.TEN);
            if (c != 0) {
                value = value.add(BigInteger.valueOf(c - '0'));
                p++;
                c = p < count ? digits[p] : 0;
            }
            e--;
        }
        if (c >= '5') {
            boolean round = true;
            if (c == '5' && !value.testBit(0)) {
                p++;
                c = p < count ? digits[p] : 0;
                boolean zeroTail = !hasNonZeroTail;
                while (c != 0 && zeroTail) {
                    zeroTail = c == '0';
                    p++;
                    c = p < count ? digits[p] : 0;
                }
                if (zeroTail) round = false;
            }
            if (round) {
                value = value.add(BigInteger.ONE);
                if (value.equals(TWO_96)) {
                    value = OVERFLOW_VALUE;
                    e++;
                }
            }
        }
        if (e > 0) return null;
        if (e <= -DECIMAL_PRECISION) return signed(BigInteger.ZERO, DECIMAL_PRECISION - 1, negative);
        return signed(value, -e, negative);
    }

    private static BigDecimal signed(BigInteger unscaled, int scale, boolean negative) {
        BigDecimal d = new BigDecimal(unscaled, scale);
        return negative ? d.negate() : d;
    }
}
