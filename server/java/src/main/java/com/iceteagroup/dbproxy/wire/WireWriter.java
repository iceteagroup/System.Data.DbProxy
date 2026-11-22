// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

import com.iceteagroup.dbproxy.wire.WireValues.ArrayValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.DecimalSpecial;
import com.iceteagroup.dbproxy.wire.WireValues.Int8;
import com.iceteagroup.dbproxy.wire.WireValues.TimeOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import com.iceteagroup.dbproxy.wire.WireValues.UInt16;
import com.iceteagroup.dbproxy.wire.WireValues.UInt32;
import com.iceteagroup.dbproxy.wire.WireValues.UInt64;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import com.iceteagroup.dbproxy.wire.WireValues.ValueError;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collection;
import java.util.UUID;

/** Encodes values and envelopes (PROTOCOL.md 4) into a growable little-endian buffer. */
public final class WireWriter {
    private byte[] buffer;
    private int position;

    public WireWriter() {
        this(512);
    }

    public WireWriter(int initialCapacity) {
        buffer = new byte[Math.max(16, initialCapacity)];
    }

    public int length() {
        return position;
    }

    public byte[] toByteArray() {
        return Arrays.copyOf(buffer, position);
    }

    /** The internal buffer; valid bytes are [0, length()). */
    public byte[] buffer() {
        return buffer;
    }

    public void reset() {
        position = 0;
    }

    /** Discards everything written after {@code length} bytes. */
    public void truncate(int length) {
        position = Math.min(position, Math.max(0, length));
    }

    private void ensure(int count) {
        if (position + count > buffer.length) {
            int size = Math.max(buffer.length * 2, position + count);
            buffer = Arrays.copyOf(buffer, size);
        }
    }

    // ---------------------------------------------------------------- primitives

    public void writeRawByte(int value) {
        ensure(1);
        buffer[position++] = (byte) value;
    }

    public void writeTag(int tag) {
        writeRawByte(tag);
    }

    /** Unsigned LEB128 of the 64 bits of {@code value} (shortest form). */
    public void writeVarint(long value) {
        ensure(10);
        while ((value & ~0x7FL) != 0) {
            buffer[position++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        buffer[position++] = (byte) value;
    }

    public void writeZigZag(long value) {
        writeVarint((value << 1) ^ (value >> 63));
    }

    public void writeRawInt16(int v) {
        ensure(2);
        buffer[position++] = (byte) v;
        buffer[position++] = (byte) (v >>> 8);
    }

    public void writeRawInt32(int v) {
        ensure(4);
        buffer[position++] = (byte) v;
        buffer[position++] = (byte) (v >>> 8);
        buffer[position++] = (byte) (v >>> 16);
        buffer[position++] = (byte) (v >>> 24);
    }

    public void writeRawInt64(long v) {
        ensure(8);
        for (int i = 0; i < 8; i++) {
            buffer[position++] = (byte) v;
            v >>>= 8;
        }
    }

    public void writeRawSingle(float v) {
        writeRawInt32(Float.floatToRawIntBits(v));
    }

    public void writeRawDouble(double v) {
        writeRawInt64(Double.doubleToRawLongBits(v));
    }

    public void writeRawBytes(byte[] bytes, int offset, int count) {
        ensure(count);
        System.arraycopy(bytes, offset, buffer, position, count);
        position += count;
    }

    public void writeBytesPayload(byte[] bytes) {
        writeVarint(bytes.length);
        writeRawBytes(bytes, 0, bytes.length);
    }

    /** UTF-8 of a Java (UTF-16) string; unpaired surrogates become U+FFFD (PROTOCOL.md 4.1). */
    public void writeUtf8Payload(String value) {
        int n = utf8Length(value);
        writeVarint(n);
        ensure(n);
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                buffer[position++] = (byte) c;
            } else if (c < 0x800) {
                buffer[position++] = (byte) (0xC0 | (c >> 6));
                buffer[position++] = (byte) (0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(value.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                buffer[position++] = (byte) (0xF0 | (cp >> 18));
                buffer[position++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                buffer[position++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                buffer[position++] = (byte) (0x80 | (cp & 0x3F));
            } else {
                if (Character.isSurrogate(c)) c = '�';
                buffer[position++] = (byte) (0xE0 | (c >> 12));
                buffer[position++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                buffer[position++] = (byte) (0x80 | (c & 0x3F));
            }
        }
    }

    static int utf8Length(String value) {
        int len = value.length();
        int n = 0;
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                n += 1;
            } else if (c < 0x800) {
                n += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(value.charAt(i + 1))) {
                n += 4;
                i++;
            } else {
                n += 3;
            }
        }
        return n;
    }

    /** Reserves a little-endian u32 and returns its position, to be patched later. */
    public int reserveUInt32() {
        int pos = position;
        writeRawInt32(0);
        return pos;
    }

    public void patchUInt32(int pos, long value) {
        buffer[pos] = (byte) value;
        buffer[pos + 1] = (byte) (value >>> 8);
        buffer[pos + 2] = (byte) (value >>> 16);
        buffer[pos + 3] = (byte) (value >>> 24);
    }

    // ---------------------------------------------------------------- tagged scalars

    public void writeNull() {
        writeTag(WireTag.NULL);
    }

    public void writeBool(boolean v) {
        writeTag(v ? WireTag.TRUE : WireTag.FALSE);
    }

    public void writeByte(int v) {
        writeTag(WireTag.BYTE);
        writeRawByte(v);
    }

    public void writeSByte(int v) {
        writeTag(WireTag.SBYTE);
        writeRawByte(v);
    }

    public void writeInt16(int v) {
        writeTag(WireTag.INT16);
        writeRawInt16(v);
    }

    public void writeUInt16(int v) {
        writeTag(WireTag.UINT16);
        writeRawInt16(v);
    }

    public void writeInt32(int v) {
        writeTag(WireTag.INT32);
        writeRawInt32(v);
    }

    public void writeUInt32(long v) {
        writeTag(WireTag.UINT32);
        writeRawInt32((int) v);
    }

    public void writeInt64(long v) {
        writeTag(WireTag.INT64);
        writeRawInt64(v);
    }

    public void writeUInt64(long bits) {
        writeTag(WireTag.UINT64);
        writeRawInt64(bits);
    }

    public void writeSingle(float v) {
        writeTag(WireTag.SINGLE);
        writeRawSingle(v);
    }

    public void writeDouble(double v) {
        writeTag(WireTag.DOUBLE);
        writeRawDouble(v);
    }

    public void writeString(String v) {
        writeTag(WireTag.STRING);
        writeUtf8Payload(v);
    }

    public void writeChar(char v) {
        writeTag(WireTag.CHAR);
        writeRawInt16(v);
    }

    public void writeBinary(byte[] v) {
        writeTag(WireTag.BINARY);
        writeBytesPayload(v);
    }

    /** Decimal: zigzag scale, two's-complement big-endian unscaled value in the minimum number of bytes. */
    public void writeDecimal(BigDecimal value) {
        writeDecimal(value.unscaledValue(), value.scale());
    }

    public void writeDecimal(BigInteger unscaled, int scale) {
        writeTag(WireTag.DECIMAL);
        writeZigZag(scale);
        writeBytesPayload(unscaled.toByteArray());
    }

    public void writeDecimalSpecial(DecimalSpecial v) {
        writeTag(WireTag.DECIMAL_SPECIAL);
        writeRawByte(v.code);
    }

    public void writeGuid(UUID value) {
        writeTag(WireTag.GUID);
        long msb = value.getMostSignificantBits();
        long lsb = value.getLeastSignificantBits();
        ensure(16);
        for (int i = 7; i >= 0; i--) buffer[position++] = (byte) (msb >>> (8 * i));
        for (int i = 7; i >= 0; i--) buffer[position++] = (byte) (lsb >>> (8 * i));
    }

    public void writeDateTime(long ticks, int kind) {
        writeTag(WireTag.DATETIME);
        writeRawInt64(ticks);
        writeRawByte(kind);
    }

    public void writeDateTimeOffset(long ticks, int offsetMinutes) {
        writeTag(WireTag.DATETIMEOFFSET);
        writeRawInt64(ticks);
        writeRawInt16(offsetMinutes);
    }

    public void writeTimeSpan(long ticks) {
        writeTag(WireTag.TIMESPAN);
        writeRawInt64(ticks);
    }

    public void writeDateOnly(int dayNumber) {
        writeTag(WireTag.DATEONLY);
        writeRawInt32(dayNumber);
    }

    public void writeTimeOnly(long ticks) {
        writeTag(WireTag.TIMEONLY);
        writeRawInt64(ticks);
    }

    public void writeValueError(int kind, String message) {
        writeTag(WireTag.VALUE_ERROR);
        writeRawByte(kind);
        writeUtf8Payload(message == null ? "" : message);
    }

    public void writeTypeRef(String clrName) {
        if (clrName == null) {
            writeNull();
            return;
        }
        writeTag(WireTag.TYPE_REF);
        writeUtf8Payload(clrName);
    }

    /**
     * Writes any supported value as a data value. Java null and DbNull are Null.
     *
     * @throws IllegalArgumentException for a value without wire representation
     */
    public void writeValue(Object value) {
        switch (value) {
            case null -> writeNull();
            case DbNull n -> writeNull();
            case Boolean b -> writeBool(b);
            case UInt8 v -> writeByte(v.value());
            case Int8 v -> writeSByte(v.value());
            case Short v -> writeInt16(v);
            case UInt16 v -> writeUInt16(v.value());
            case Integer v -> writeInt32(v);
            case UInt32 v -> writeUInt32(v.value());
            case Long v -> writeInt64(v);
            case UInt64 v -> writeUInt64(v.bits());
            case Float v -> writeSingle(v);
            case Double v -> writeDouble(v);
            case BigDecimal v -> writeDecimal(v);
            case BigInteger v -> writeDecimal(v, 0);
            case DecimalSpecial v -> writeDecimalSpecial(v);
            case String v -> writeString(v);
            case Character v -> writeChar(v);
            case UUID v -> writeGuid(v);
            case byte[] v -> writeBinary(v);
            case DateTimeValue v -> writeDateTime(v.ticks(), v.kind());
            case DateTimeOffsetValue v -> writeDateTimeOffset(v.ticks(), v.offsetMinutes());
            case TimeSpanValue v -> writeTimeSpan(v.ticks());
            case DateOnlyValue v -> writeDateOnly(v.dayNumber());
            case TimeOnlyValue v -> writeTimeOnly(v.ticks());
            case ArrayValue v -> writeArray(v);
            case ValueError v -> writeValueError(v.kind(), v.message());
            case TypeRef v -> writeTypeRef(v.name());
            default -> throw new IllegalArgumentException("No wire representation for " + value.getClass().getName());
        }
    }

    public void writeArray(ArrayValue a) {
        writeTag(WireTag.ARRAY);
        writeRawByte(a.elementTag());
        writeRawByte(a.nullableElements() ? 1 : 0);
        writeRawByte(a.lengths().length);
        for (int len : a.lengths()) writeVarint(len);
        for (Object e : a.elements()) writeValue(e);
    }

    // ---------------------------------------------------------------- envelopes

    public void beginStruct() {
        writeTag(WireTag.STRUCT);
    }

    public void endStruct() {
        writeRawByte(0);
    }

    public void field(int id) {
        writeVarint(id);
    }

    public void beginList(int count) {
        writeTag(WireTag.LIST);
        writeVarint(count);
    }

    public void fieldInt32(int id, int value) {
        field(id);
        writeInt32(value);
    }

    public void fieldBool(int id, boolean value) {
        field(id);
        writeBool(value);
    }

    public void fieldBinary(int id, byte[] value) {
        field(id);
        writeBinary(value);
    }

    /** Writes a String field; a null value writes nothing (absent field). */
    public void fieldString(int id, String value) {
        if (value == null) return;
        field(id);
        writeString(value);
    }

    public void fieldStringList(int id, Collection<String> values) {
        field(id);
        beginList(values.size());
        for (String v : values) writeString(v);
    }

    public void fieldValue(int id, Object value) {
        field(id);
        writeValue(value);
    }

    /** Writes a Table value (PROTOCOL.md 4.5). */
    public void writeTable(WireTable table) {
        writeTag(WireTag.TABLE);
        writeUtf8Payload(table.name());
        writeVarint(table.columns().size());
        for (var c : table.columns()) {
            writeUtf8Payload(c.name());
            writeUtf8Payload(c.clrType());
        }
        writeVarint(table.rows().size());
        for (Object[] row : table.rows()) {
            for (Object v : row) writeValue(v);
        }
    }
}
