// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Java representations of the data values of PROTOCOL.md 4.2 that have no unambiguous Java box. The plain boxes
 * map as follows: Boolean = Bool, Short = Int16, Integer = Int32, Long = Int64, Float = Single, Double = Double,
 * BigDecimal = Decimal, String = String, Character = Char, UUID = Guid, byte[] = Binary.
 */
public final class WireValues {
    private WireValues() {
    }

    /** .NET ticks per second, millisecond, day. */
    public static final long TICKS_PER_SECOND = 10_000_000L;
    public static final long TICKS_PER_MILLISECOND = 10_000L;
    public static final long TICKS_PER_DAY = 864_000_000_000L;
    /** Seconds from 0001-01-01 to 1970-01-01 (proleptic Gregorian). */
    public static final long EPOCH_OFFSET_SECONDS = 62_135_596_800L;
    /** Days from 0001-01-01 to 1970-01-01. */
    public static final int EPOCH_OFFSET_DAYS = 719_162;
    /** DateTime.MaxValue.Ticks. */
    public static final long MAX_TICKS = 3_155_378_975_999_999_999L;

    /** DBNull.Value (tag Null). */
    public enum DbNull {
        INSTANCE;

        @Override
        public String toString() {
            return "DBNull";
        }
    }

    /** System.Byte. */
    public record UInt8(int value) {
        public UInt8 {
            if (value < 0 || value > 255) throw new IllegalArgumentException("byte out of range: " + value);
        }
    }

    /** System.SByte. */
    public record Int8(byte value) {
    }

    /** System.UInt16. */
    public record UInt16(int value) {
        public UInt16 {
            if (value < 0 || value > 0xFFFF) throw new IllegalArgumentException("ushort out of range: " + value);
        }
    }

    /** System.UInt32. */
    public record UInt32(long value) {
        public UInt32 {
            if (value < 0 || value > 0xFFFFFFFFL) throw new IllegalArgumentException("uint out of range: " + value);
        }
    }

    /** System.UInt64, held as the raw 64 bits. */
    public record UInt64(long bits) {
        public java.math.BigInteger toBigInteger() {
            var v = java.math.BigInteger.valueOf(bits & Long.MAX_VALUE);
            return bits < 0 ? v.setBit(63) : v;
        }

        @Override
        public String toString() {
            return Long.toUnsignedString(bits);
        }
    }

    /** NaN / +Infinity / -Infinity of a PostgreSQL numeric (tag DecimalSpecial). */
    public enum DecimalSpecial {
        NAN(0), POSITIVE_INFINITY(1), NEGATIVE_INFINITY(2);

        public final int code;

        DecimalSpecial(int code) {
            this.code = code;
        }

        public static DecimalSpecial of(int code) {
            return switch (code) {
                case 0 -> NAN;
                case 1 -> POSITIVE_INFINITY;
                case 2 -> NEGATIVE_INFINITY;
                default -> throw new WireFormatException("Invalid DecimalSpecial kind " + code);
            };
        }
    }

    /** System.DateTime: ticks and kind (0 Unspecified, 1 Utc, 2 Local with UTC ticks). */
    public record DateTimeValue(long ticks, int kind) {
        public static final int UNSPECIFIED = 0;
        public static final int UTC = 1;
        public static final int LOCAL = 2;

        public static DateTimeValue of(LocalDateTime t, int kind) {
            return new DateTimeValue(ticksOf(t), kind);
        }

        public LocalDateTime toLocalDateTime() {
            return localDateTimeOf(ticks);
        }
    }

    /** System.DateTimeOffset: ticks of the local clock time and the offset in minutes. */
    public record DateTimeOffsetValue(long ticks, int offsetMinutes) {
        public LocalDateTime localDateTime() {
            return localDateTimeOf(ticks);
        }

        public Instant toInstant() {
            return localDateTime().toInstant(ZoneOffset.ofTotalSeconds(offsetMinutes * 60));
        }
    }

    /** System.TimeSpan. */
    public record TimeSpanValue(long ticks) {
    }

    /** System.DateOnly: day number, 0 = 0001-01-01. */
    public record DateOnlyValue(int dayNumber) {
        public static DateOnlyValue of(LocalDate d) {
            return new DateOnlyValue((int) (d.toEpochDay() + EPOCH_OFFSET_DAYS));
        }

        public LocalDate toLocalDate() {
            return LocalDate.ofEpochDay((long) dayNumber - EPOCH_OFFSET_DAYS);
        }
    }

    /** System.TimeOnly: ticks since midnight. */
    public record TimeOnlyValue(long ticks) {
        public static TimeOnlyValue of(LocalTime t) {
            return new TimeOnlyValue(t.toNanoOfDay() / 100);
        }

        public LocalTime toLocalTime() {
            return LocalTime.ofNanoOfDay(ticks * 100);
        }
    }

    /**
     * T[] (rank 1..3). {@code elementTag} names the .NET element type (TRUE for bool, NULL for object[]);
     * elements are full tagged values in row-major order, DbNull allowed.
     */
    public record ArrayValue(int elementTag, boolean nullableElements, int[] lengths, List<Object> elements) {
        public ArrayValue {
            Objects.requireNonNull(lengths);
            Objects.requireNonNull(elements);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ArrayValue a && a.elementTag == elementTag && a.nullableElements == nullableElements
                    && Arrays.equals(a.lengths, lengths) && WireEquality.listEquals(a.elements, elements);
        }

        @Override
        public int hashCode() {
            return Objects.hash(elementTag, nullableElements, Arrays.hashCode(lengths), elements.size());
        }

        @Override
        public String toString() {
            return "ArrayValue[tag=" + elementTag + ", lengths=" + Arrays.toString(lengths) + ", " + elements + "]";
        }
    }

    /** Error kinds of a ValueError (PROTOCOL.md 10.6). */
    public static final int VE_INVALID_CAST = 1;
    public static final int VE_OVERFLOW = 2;
    public static final int VE_NOT_SUPPORTED = 3;
    public static final int VE_FORMAT = 4;
    public static final int VE_ARGUMENT = 5;
    public static final int VE_INVALID_OPERATION = 6;

    /** A value that could not be read; accessing it throws on the client (tag ValueError). */
    public record ValueError(int kind, String message) {
    }

    /** A System.Type by full name (tag TypeRef). */
    public record TypeRef(String name) {
    }

    // ------------------------------------------------------------------ ticks helpers

    /** .NET ticks of a local date-time (no zone). */
    public static long ticksOf(LocalDateTime t) {
        long seconds = t.toEpochSecond(ZoneOffset.UTC) + EPOCH_OFFSET_SECONDS;
        return seconds * TICKS_PER_SECOND + t.getNano() / 100;
    }

    /** .NET ticks (UTC) of an instant. */
    public static long ticksOf(Instant i) {
        return (i.getEpochSecond() + EPOCH_OFFSET_SECONDS) * TICKS_PER_SECOND + i.getNano() / 100;
    }

    public static LocalDateTime localDateTimeOf(long ticks) {
        long seconds = Math.floorDiv(ticks, TICKS_PER_SECOND) - EPOCH_OFFSET_SECONDS;
        int nanos = (int) Math.floorMod(ticks, TICKS_PER_SECOND) * 100;
        return LocalDateTime.ofEpochSecond(seconds, nanos, ZoneOffset.UTC);
    }

    public static Instant instantOf(long ticks) {
        long seconds = Math.floorDiv(ticks, TICKS_PER_SECOND) - EPOCH_OFFSET_SECONDS;
        int nanos = (int) Math.floorMod(ticks, TICKS_PER_SECOND) * 100;
        return Instant.ofEpochSecond(seconds, nanos);
    }
}
