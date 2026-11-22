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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Decodes values and envelopes (PROTOCOL.md 4). Malformed input raises {@link WireFormatException}. */
public final class WireReader {
    private static final int MAX_DEPTH = 64;

    private final byte[] buffer;
    private final int end;
    private int position;
    private int depth;

    public WireReader(byte[] buffer) {
        this(buffer, 0, buffer.length);
    }

    public WireReader(byte[] buffer, int offset, int count) {
        this.buffer = buffer;
        this.position = offset;
        this.end = offset + count;
    }

    public int position() {
        return position;
    }

    public boolean atEnd() {
        return position >= end;
    }

    // ---------------------------------------------------------------- primitives

    private void need(long count) {
        if (count < 0 || position + count > end) throw new WireFormatException("Unexpected end of DbProxy message.");
    }

    public int readRawByte() {
        need(1);
        return buffer[position++] & 0xFF;
    }

    public long readVarint() {
        long result = 0;
        int shift = 0;
        while (true) {
            int b = readRawByte();
            if (shift == 63 && b > 1) throw new WireFormatException("Varint overflow.");
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
            if (shift > 63) throw new WireFormatException("Varint too long.");
        }
    }

    public int readLength() {
        long v = readVarint();
        if (v < 0 || v > Integer.MAX_VALUE) throw new WireFormatException("Length too large.");
        return (int) v;
    }

    public long readZigZag() {
        long v = readVarint();
        return (v >>> 1) ^ -(v & 1);
    }

    public short readRawInt16() {
        need(2);
        int v = (buffer[position] & 0xFF) | (buffer[position + 1] & 0xFF) << 8;
        position += 2;
        return (short) v;
    }

    public int readRawInt32() {
        need(4);
        int v = (buffer[position] & 0xFF) | (buffer[position + 1] & 0xFF) << 8 | (buffer[position + 2] & 0xFF) << 16
                | (buffer[position + 3] & 0xFF) << 24;
        position += 4;
        return v;
    }

    public long readRawInt64() {
        need(8);
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (buffer[position + i] & 0xFF);
        position += 8;
        return v;
    }

    private byte[] take(int count) {
        need(count);
        byte[] b = new byte[count];
        System.arraycopy(buffer, position, b, 0, count);
        position += count;
        return b;
    }

    public String readUtf8Payload() {
        int n = readLength();
        need(n);
        String s = new String(buffer, position, n, StandardCharsets.UTF_8);
        position += n;
        return s;
    }

    public byte[] readBytesPayload() {
        return take(readLength());
    }

    // ---------------------------------------------------------------- values

    /** Reads any tagged value. Null becomes {@link DbNull#INSTANCE}. */
    public Object readValue() {
        return readValueAfterTag(readRawByte());
    }

    public Object readValueAfterTag(int tag) {
        switch (tag) {
            case WireTag.NULL:
                return DbNull.INSTANCE;
            case WireTag.FALSE:
                return Boolean.FALSE;
            case WireTag.TRUE:
                return Boolean.TRUE;
            case WireTag.BYTE:
                return new UInt8(readRawByte());
            case WireTag.SBYTE:
                return new Int8((byte) readRawByte());
            case WireTag.INT16:
                return readRawInt16();
            case WireTag.UINT16:
                return new UInt16(readRawInt16() & 0xFFFF);
            case WireTag.INT32:
                return readRawInt32();
            case WireTag.UINT32:
                return new UInt32(readRawInt32() & 0xFFFFFFFFL);
            case WireTag.INT64:
                return readRawInt64();
            case WireTag.UINT64:
                return new UInt64(readRawInt64());
            case WireTag.SINGLE:
                return Float.intBitsToFloat(readRawInt32());
            case WireTag.DOUBLE:
                return Double.longBitsToDouble(readRawInt64());
            case WireTag.DECIMAL: {
                long scale = readZigZag();
                if (scale < Integer.MIN_VALUE || scale > Integer.MAX_VALUE) throw new WireFormatException("Decimal scale out of range.");
                byte[] unscaled = readBytesPayload();
                BigInteger u = unscaled.length == 0 ? BigInteger.ZERO : new BigInteger(unscaled);
                return new BigDecimal(u, (int) scale);
            }
            case WireTag.DECIMAL_SPECIAL:
                return DecimalSpecial.of(readRawByte());
            case WireTag.STRING:
                return readUtf8Payload();
            case WireTag.CHAR:
                return (char) readRawInt16();
            case WireTag.GUID: {
                need(16);
                long msb = 0;
                long lsb = 0;
                for (int i = 0; i < 8; i++) msb = (msb << 8) | (buffer[position + i] & 0xFF);
                for (int i = 8; i < 16; i++) lsb = (lsb << 8) | (buffer[position + i] & 0xFF);
                position += 16;
                return new UUID(msb, lsb);
            }
            case WireTag.BINARY:
                return readBytesPayload();
            case WireTag.DATETIME: {
                long ticks = readRawInt64();
                int kind = readRawByte();
                if (kind > 2) throw new WireFormatException("Invalid DateTime kind " + kind);
                return new DateTimeValue(ticks, kind);
            }
            case WireTag.DATETIMEOFFSET: {
                long ticks = readRawInt64();
                int offset = readRawInt16();
                return new DateTimeOffsetValue(ticks, offset);
            }
            case WireTag.TIMESPAN:
                return new TimeSpanValue(readRawInt64());
            case WireTag.DATEONLY:
                return new DateOnlyValue(readRawInt32());
            case WireTag.TIMEONLY:
                return new TimeOnlyValue(readRawInt64());
            case WireTag.ARRAY:
                return readArrayPayload();
            case WireTag.VALUE_ERROR: {
                int kind = readRawByte();
                return new ValueError(kind, readUtf8Payload());
            }
            case WireTag.TYPE_REF:
                return new TypeRef(readUtf8Payload());
            case WireTag.LIST: {
                int count = readLength();
                need(count); // every value takes at least one byte
                enter();
                List<Object> list = new ArrayList<>(Math.min(count, 1024));
                for (int i = 0; i < count; i++) list.add(readValue());
                depth--;
                return list;
            }
            case WireTag.STRUCT:
                return readStructPayload();
            case WireTag.ROW_BLOCK:
                return readRowBlockPayload();
            case WireTag.TABLE:
                return readTablePayload();
            default:
                throw new WireFormatException(String.format("Unknown DbProxy value tag 0x%02X.", tag));
        }
    }

    private void enter() {
        if (++depth > MAX_DEPTH) throw new WireFormatException("DbProxy message nested too deeply.");
    }

    private ArrayValue readArrayPayload() {
        int elementTag = readRawByte();
        int flags = readRawByte();
        int rank = readRawByte();
        if (rank == 0 || rank > 3) throw new WireFormatException("Unsupported array rank " + rank);
        int[] lengths = new int[rank];
        long total = 1;
        for (int d = 0; d < rank; d++) {
            lengths[d] = readLength();
            total *= lengths[d];
            if (total > end - position) throw new WireFormatException("Array longer than message.");
        }
        enter();
        List<Object> elements = new ArrayList<>((int) total);
        for (long i = 0; i < total; i++) elements.add(readValue());
        depth--;
        return new ArrayValue(elementTag, (flags & 1) != 0, lengths, elements);
    }

    public WireStruct readStruct() {
        int tag = readRawByte();
        if (tag != WireTag.STRUCT) throw new WireFormatException("Expected a DbProxy Struct.");
        return readStructPayload();
    }

    private WireStruct readStructPayload() {
        enter();
        var s = new WireStruct();
        while (true) {
            long id = readVarint();
            if (id == 0) {
                depth--;
                return s;
            }
            if (id < 0 || id > Integer.MAX_VALUE) throw new WireFormatException("Field id too large.");
            if (s.has((int) id)) throw new WireFormatException("Duplicate field id " + id + ".");
            s.add((int) id, readValue());
        }
    }

    private RowBlock readRowBlockPayload() {
        int columns = readLength();
        long rows = readRawInt32() & 0xFFFFFFFFL;
        long cells = columns * rows;
        if (cells > end - position) throw new WireFormatException("RowBlock longer than message.");
        enter();
        List<Object> values = new ArrayList<>((int) cells);
        for (long i = 0; i < cells; i++) values.add(readValue());
        depth--;
        return new RowBlock(columns, (int) rows, values);
    }

    private WireTable readTablePayload() {
        var table = new WireTable(readUtf8Payload());
        int columns = readLength();
        for (int c = 0; c < columns; c++) {
            String name = readUtf8Payload();
            String type = readUtf8Payload();
            table.column(name, type);
        }
        int rows = readLength();
        enter();
        for (int r = 0; r < rows; r++) {
            Object[] row = new Object[columns];
            for (int c = 0; c < columns; c++) row[c] = readValue();
            table.rows().add(row);
        }
        depth--;
        return table;
    }

    /** Decodes a whole request/response body: exactly one Struct and nothing after it. */
    public static WireStruct decodeBody(byte[] body) {
        var r = new WireReader(body);
        WireStruct s = r.readStruct();
        if (!r.atEnd()) throw new WireFormatException("Trailing bytes after the DbProxy Struct.");
        return s;
    }
}
