// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.DbProxy.Protocol;
using System.Numerics;
using Xunit;

namespace DbProxy.Client.Tests;

public class CodecTests
{
    private static object? RoundTrip(object? value)
    {
        var w = new WireWriter();
        Assert.True(w.TryWriteValue(value));
        var r = new WireReader(w.ToArray());
        var decoded = r.ReadValue();
        Assert.True(r.AtEnd);
        return decoded;
    }

    public static TheoryData<object> Values => new()
    {
        true, false, (byte)200, (sbyte)-5, (short)-12345, (ushort)65535, int.MinValue, uint.MaxValue, long.MinValue, ulong.MaxValue,
        1.5f, double.Epsilon, double.NaN, -0.0, 12.340m, decimal.MaxValue, decimal.MinValue, 0.0000000000000000000000000001m,
        "", "héllo 😀", 'x', Guid.Parse("6f9619ff-8b86-d011-b42d-00c04fc964ff"), new byte[] { 0, 255, 128 },
        new DateTime(2024, 2, 29, 13, 14, 15, DateTimeKind.Utc).AddTicks(1234567), new DateTime(1, 1, 1), DateTime.MaxValue,
        new DateTimeOffset(2024, 2, 29, 13, 14, 15, TimeSpan.FromMinutes(-570)), TimeSpan.FromTicks(-1), new DateOnly(2024, 2, 29),
        new TimeOnly(23, 59, 59, 999), new[] { 1, 2, 3 }, new[] { "a", null, "c" }, new int?[] { 1, null }, new[,] { { 1, 2 }, { 3, 4 } },
        new object[] { 1, "x", DBNull.Value },
    };

    [Theory]
    [MemberData(nameof(Values))]
    public void ValuesRoundTripWithTheirType(object value)
    {
        var decoded = RoundTrip(value);
        Assert.Equal(value.GetType(), decoded!.GetType());
        if (value is decimal d) Assert.Equal(d.ToString(System.Globalization.CultureInfo.InvariantCulture), ((decimal)decoded).ToString(System.Globalization.CultureInfo.InvariantCulture));
        else if (value is double x && double.IsNaN(x)) Assert.True(double.IsNaN((double)decoded));
        else Assert.Equal(value, decoded);
    }

    [Fact]
    public void NullBecomesDbNull() => Assert.Same(DBNull.Value, RoundTrip(null));

    [Fact]
    public void LocalDateTimeTravelsAsAnInstant()
    {
        var local = new DateTime(2024, 6, 1, 12, 0, 0, DateTimeKind.Local);
        var decoded = (DateTime)RoundTrip(local)!;
        Assert.Equal(DateTimeKind.Local, decoded.Kind);
        Assert.Equal(local.ToUniversalTime(), decoded.ToUniversalTime());
    }

    [Theory]
    [InlineData(0UL, new byte[] { 0x00 })]
    [InlineData(127UL, new byte[] { 0x7F })]
    [InlineData(128UL, new byte[] { 0x80, 0x01 })]
    [InlineData(300UL, new byte[] { 0xAC, 0x02 })]
    [InlineData(ulong.MaxValue, new byte[] { 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01 })]
    public void VarintIsLeb128(ulong value, byte[] expected)
    {
        var w = new WireWriter();
        w.WriteVarint(value);
        Assert.Equal(expected, w.ToArray());
        Assert.Equal(value, new WireReader(expected).ReadVarint());
    }

    [Fact]
    public void GuidUsesRfc4122ByteOrder()
    {
        var w = new WireWriter();
        w.TryWriteValue(Guid.Parse("00112233-4455-6677-8899-aabbccddeeff"));
        Assert.Equal("1100112233445566778899AABBCCDDEEFF", Convert.ToHexString(w.ToArray()));
    }

    [Theory]
    [InlineData("1.50", 2, new byte[] { 0x00, 0x96 })]          // 150, scale 2: 0x0096 needs a sign byte
    [InlineData("-1", 0, new byte[] { 0xFF })]
    [InlineData("0", 0, new byte[] { 0x00 })]
    [InlineData("127", 0, new byte[] { 0x7F })]
    [InlineData("128", 0, new byte[] { 0x00, 0x80 })]
    public void DecimalIsMinimalTwosComplementBigEndian(string value, int scale, byte[] unscaled)
    {
        var w = new WireWriter();
        w.TryWriteValue(decimal.Parse(value, System.Globalization.CultureInfo.InvariantCulture));
        var bytes = w.ToArray();
        Assert.Equal((byte)WireTag.Decimal, bytes[0]);
        Assert.Equal((byte)(scale * 2), bytes[1]);              // zigzag
        Assert.Equal(unscaled.Length, bytes[2]);
        Assert.Equal(unscaled, bytes[3..]);
    }

    [Fact]
    public void DecimalsBeyondSystemDecimalStayExact()
    {
        var big = BigInteger.Parse("12345678901234567890123456789012345678");
        var w = new WireWriter();
        w.WriteBigDecimal(big, 3);
        var v = new WireReader(w.ToArray()).ReadValue();
        var b = Assert.IsType<WireBigDecimal>(v);
        Assert.Equal("12345678901234567890123456789012345.678", b.ToString());
    }

    [Fact]
    public void ScaleAboveTwentyEightIsNormalisedWhenExact()
    {
        var w = new WireWriter();
        w.WriteBigDecimal(new BigInteger(15) * BigInteger.Pow(10, 30), 31); // 1.5 with scale 31
        Assert.Equal("1.5000000000000000000000000000", ((decimal)new WireReader(w.ToArray()).ReadValue()!).ToString(System.Globalization.CultureInfo.InvariantCulture));
    }

    [Fact]
    public void StructsSkipUnknownFields()
    {
        var w = new WireWriter();
        w.BeginStruct();
        w.FieldInt32(1, 7);
        w.Field(99);
        w.TryWriteValue(new[] { 1, 2 });
        w.FieldString(3, "x");
        w.EndStruct();
        var s = new WireReader(w.ToArray()).ReadStruct();
        Assert.Equal(7, s.GetInt32(1));
        Assert.Equal("x", s.GetString(3));
    }

    [Fact]
    public void RowBlockIndexesCellsAndPatchesTheRowCount()
    {
        var w = new WireWriter();
        w.WriteTag(WireTag.RowBlock);
        w.WriteVarint(2);
        var pos = w.ReserveUInt32();
        for (var i = 0; i < 3; i++)
        {
            w.WriteInt32(i);
            w.WriteString("r" + i);
        }
        w.PatchUInt32(pos, 3);
        var block = (RowBlock)new WireReader(w.ToArray()).ReadValue()!;
        Assert.Equal(3, block.Rows);
        Assert.Equal(2, block.Columns);
        Assert.Equal(WireTag.String, block.TagAt(2, 1));
        Assert.Equal("r2", WireReader.DecodeAt(block.Buffer, block.CellOffset(2, 1), block.Buffer.Length));
    }

    [Fact]
    public void TruncatedMessagesAreRejected()
    {
        var w = new WireWriter();
        w.WriteString("hello");
        var bytes = w.ToArray()[..4];
        Assert.Throws<WireFormatException>(() => new WireReader(bytes).ReadValue());
    }

    [Fact]
    public void UnpairedSurrogatesBecomeReplacementCharacters()
        => Assert.Equal("a�b", RoundTrip("a\uD800b"));
}
