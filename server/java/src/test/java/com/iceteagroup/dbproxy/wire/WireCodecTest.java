// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WireCodecTest {
    private static String hex(WireWriter w) {
        return HexFormat.of().formatHex(w.toByteArray()).toUpperCase();
    }

    private static Object roundTrip(Object value) {
        var w = new WireWriter();
        w.writeValue(value);
        var r = new WireReader(w.toByteArray());
        Object back = r.readValue();
        assertTrue(r.atEnd(), "reader consumed everything");
        return back;
    }

    @Test
    void varintUsesShortestLittleEndianGroups() {
        var w = new WireWriter();
        w.writeVarint(0);
        w.writeVarint(127);
        w.writeVarint(128);
        w.writeVarint(300);
        assertEquals("007F8001AC02", hex(w));
        var r = new WireReader(w.toByteArray());
        assertEquals(0, r.readVarint());
        assertEquals(127, r.readVarint());
        assertEquals(128, r.readVarint());
        assertEquals(300, r.readVarint());
    }

    @Test
    void varintCoversTheFull64BitRange() {
        var w = new WireWriter();
        w.writeVarint(-1L); // 2^64-1
        assertEquals("FFFFFFFFFFFFFFFFFF01", hex(w));
        assertEquals(-1L, new WireReader(w.toByteArray()).readVarint());
        // an 11th byte or a 10th byte > 1 is an overflow
        assertThrows(WireFormatException.class, () -> new WireReader(HexFormat.of().parseHex("FFFFFFFFFFFFFFFFFF02")).readVarint());
    }

    @Test
    void zigzagMapsSignedValues() {
        var w = new WireWriter();
        w.writeZigZag(0);
        w.writeZigZag(-1);
        w.writeZigZag(1);
        w.writeZigZag(-2);
        w.writeZigZag(Long.MIN_VALUE);
        var r = new WireReader(w.toByteArray());
        assertEquals(0, r.readZigZag());
        assertEquals(-1, r.readZigZag());
        assertEquals(1, r.readZigZag());
        assertEquals(-2, r.readZigZag());
        assertEquals(Long.MIN_VALUE, r.readZigZag());
        assertEquals("00010203", hex(w).substring(0, 8));
    }

    @Test
    void decimalIsTwosComplementBigEndianWithZigzagScale() {
        var w = new WireWriter();
        w.writeValue(new BigDecimal("1.50"));
        // tag 0D, scale 2 -> zigzag 4, length 1, unscaled 150 needs two bytes (0x0096) because 0x96 is negative
        assertEquals("0D04020096", hex(w));
        w.reset();
        w.writeValue(new BigDecimal("-1"));
        assertEquals("0D0001FF", hex(w));
        w.reset();
        w.writeValue(BigDecimal.ZERO);
        assertEquals("0D000100", hex(w));
        w.reset();
        w.writeValue(new BigDecimal(new BigInteger("5"), -3)); // negative scale
        assertEquals("0D050105", hex(w));
    }

    @Test
    void decimalRoundTripKeepsScaleAndPrecision() {
        for (String s : new String[] {"1.50", "-0.01", "12345678901234567890123456789012345678",
                "123456789012345678.12345678901234567890", "1E-30", "99999999999999999999999999999", "-128", "128", "0.000"}) {
            var v = new BigDecimal(s);
            Object back = roundTrip(v);
            assertEquals(v, back, s);
            assertEquals(v.scale(), ((BigDecimal) back).scale(), s);
        }
    }

    @Test
    void guidIsWrittenInRfc4122Order() {
        var g = UUID.fromString("6f9619ff-8b86-d011-b42d-00c04fc964ff");
        var w = new WireWriter();
        w.writeValue(g);
        assertEquals("116F9619FF8B86D011B42D00C04FC964FF", hex(w));
        assertEquals(g, roundTrip(g));
    }

    @Test
    void stringsAreUtf8AndUnpairedSurrogatesBecomeReplacementCharacters() {
        var w = new WireWriter();
        w.writeValue("wörld 😀");
        assertEquals("0F0B77C3B6726C6420F09F9880", hex(w));
        w.reset();
        w.writeValue("a\uD800b");
        assertEquals("0F0561EFBFBD62", hex(w));
        assertEquals("a�b", new WireReader(w.toByteArray()).readValue());
    }

    @Test
    void scalarsRoundTrip() {
        Object[] values = {
            DbNull.INSTANCE, true, false, new UInt8(255), new Int8((byte) -5), (short) -32768, new UInt16(65535),
            Integer.MIN_VALUE, new UInt32(4294967295L), Long.MAX_VALUE, new UInt64(-1L), 1.5f, -0.0d, Double.NaN,
            "", "x", 'x', new byte[] {0, 1, (byte) 255}, new byte[0],
            new DateTimeValue(638448092551234567L, 0), new DateTimeValue(0, 1), new DateTimeValue(WireValues.MAX_TICKS, 2),
            new DateTimeOffsetValue(638448092551234567L, 120), new DateTimeOffsetValue(1, -840),
            new TimeSpanValue(-937845000000L), new DateOnlyValue(738944), new TimeOnlyValue(863999999999L),
            DecimalSpecial.NAN, DecimalSpecial.NEGATIVE_INFINITY, new ValueError(1, "bad"), new TypeRef("System.Int32"),
        };
        for (Object v : values) assertTrue(WireEquality.valueEquals(v, roundTrip(v)), String.valueOf(v));
    }

    @Test
    void fixedWidthNumbersAreLittleEndian() {
        var w = new WireWriter();
        w.writeValue(0x01020304);
        assertEquals("0704030201", hex(w));
        w.reset();
        w.writeValue(new DateTimeValue(1, 1));
        assertEquals("13010000000000000001", hex(w));
    }

    @Test
    void ticksMatchDotNet() {
        // DateTime(2024, 2, 29, 13, 14, 15).AddTicks(1234567).Ticks == 638448092551234567
        assertEquals(638448092551234567L, WireValues.ticksOf(LocalDateTime.of(2024, 2, 29, 13, 14, 15, 123456700)));
        assertEquals(0L, WireValues.ticksOf(LocalDateTime.of(1, 1, 1, 0, 0)));
        assertEquals(LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999999900), WireValues.localDateTimeOf(WireValues.MAX_TICKS));
        // DateOnly(2024, 2, 29).DayNumber == 738944
        assertEquals(738944, DateOnlyValue.of(LocalDate.of(2024, 2, 29)).dayNumber());
        assertEquals(0, DateOnlyValue.of(LocalDate.of(1, 1, 1)).dayNumber());
    }

    @Test
    void arraysCarryElementTagFlagsRankAndLengths() {
        var a = new ArrayValue(WireTag.INT32, false, new int[] {2, 2}, List.of(1, 2, 3, 4));
        var w = new WireWriter();
        w.writeValue(a);
        assertEquals("1807000202020701000000070200000007030000000704000000", hex(w));
        assertEquals(a, roundTrip(a));
        var strings = new ArrayValue(WireTag.STRING, false, new int[] {2}, List.of("a", DbNull.INSTANCE));
        assertEquals(strings, roundTrip(strings));
    }

    @Test
    void structsSkipNothingAndRejectDuplicates() {
        var w = new WireWriter();
        w.beginStruct();
        w.fieldInt32(3, 42);
        w.fieldString(4, "x");
        w.fieldString(5, null);
        w.field(200);
        w.beginList(2);
        w.writeValue(1L);
        w.beginStruct();
        w.endStruct();
        w.endStruct();
        WireStruct s = WireReader.decodeBody(w.toByteArray());
        assertEquals(42, s.getInt32(3));
        assertEquals("x", s.getString(4));
        assertTrue(!s.has(5));
        assertEquals(2, s.getList(200).size());

        var dup = new WireWriter();
        dup.beginStruct();
        dup.fieldInt32(3, 1);
        dup.fieldInt32(3, 2);
        dup.endStruct();
        assertThrows(WireFormatException.class, () -> WireReader.decodeBody(dup.toByteArray()));
        assertThrows(WireFormatException.class, () -> WireReader.decodeBody(new byte[] {0x7F}));
        assertThrows(WireFormatException.class, () -> WireReader.decodeBody(new byte[] {0x21, 0x03}));
    }

    @Test
    void rowBlockCountIsAPatchedU32() {
        var w = new WireWriter();
        w.writeTag(WireTag.ROW_BLOCK);
        w.writeVarint(2);
        int countAt = w.reserveUInt32();
        for (int r = 0; r < 3; r++) {
            w.writeValue(r);
            w.writeValue(DbNull.INSTANCE);
        }
        w.patchUInt32(countAt, 3);
        assertEquals("22020300000007000000000007010000000007020000000", hex(w).substring(0, 47));
        var block = (RowBlock) new WireReader(w.toByteArray()).readValue();
        assertEquals(2, block.columns());
        assertEquals(3, block.rows());
        assertEquals(2, block.cell(2, 0));
        assertEquals(DbNull.INSTANCE, block.cell(2, 1));
    }

    @Test
    void tablesRoundTrip() {
        var t = new WireTable("SchemaTable").column("ColumnName", "System.String").column("DataType", "System.Type");
        t.addRow("id", new TypeRef("System.Int32"));
        t.addRow("x", null);
        var w = new WireWriter();
        w.writeTable(t);
        var back = (WireTable) new WireReader(w.toByteArray()).readValue();
        assertEquals("SchemaTable", back.name());
        assertEquals(2, back.columns().size());
        assertEquals("System.Type", back.columns().get(1).clrType());
        assertArrayEquals(new Object[] {"id", new TypeRef("System.Int32")}, back.rows().get(0));
        assertEquals(DbNull.INSTANCE, back.rows().get(1)[1]);
    }

    @Test
    void truncatedInputIsAFormatError() {
        var w = new WireWriter();
        w.writeValue("hello");
        byte[] b = w.toByteArray();
        byte[] cut = java.util.Arrays.copyOf(b, b.length - 1);
        assertThrows(WireFormatException.class, () -> new WireReader(cut).readValue());
        assertThrows(WireFormatException.class, () -> new WireReader(new byte[] {0x40}).readValue());
    }
}
