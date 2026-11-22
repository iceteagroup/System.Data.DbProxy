// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Shared between the DbProxy client and the ASP.NET Core server (linked source).

using System.Buffers.Binary;
using System.Collections.Generic;
using System.Data.SqlTypes;
using System.Numerics;
using System.Text;

namespace System.Data.DbProxy.Protocol
{
    /// <summary>Encodes values and envelopes (PROTOCOL.md section 4) into a growable buffer.</summary>
    internal sealed class WireWriter
    {
        private static readonly UTF8Encoding s_utf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: false);

        private byte[] _buffer;
        private int _position;

        public WireWriter(int initialCapacity = 512)
        {
            _buffer = new byte[Math.Max(16, initialCapacity)];
        }

        public int Length => _position;
        public byte[] Buffer => _buffer;
        public ReadOnlyMemory<byte> WrittenMemory => new(_buffer, 0, _position);
        public ReadOnlySpan<byte> WrittenSpan => new(_buffer, 0, _position);

        public byte[] ToArray() => WrittenSpan.ToArray();

        public void Reset() => _position = 0;

        public void WriteRawBytes(ReadOnlySpan<byte> bytes) => bytes.CopyTo(Reserve(bytes.Length));

        /// <summary>Discards everything written after <paramref name="length"/> bytes.</summary>
        public void Truncate(int length) => _position = Math.Min(_position, Math.Max(0, length));

        private Span<byte> Reserve(int count)
        {
            if (_position + count > _buffer.Length)
            {
                var size = Math.Max(_buffer.Length * 2, _position + count);
                Array.Resize(ref _buffer, size);
            }
            var span = new Span<byte>(_buffer, _position, count);
            _position += count;
            return span;
        }

        // ---------------------------------------------------------------- primitives

        public void WriteRawByte(byte value)
        {
            if (_position == _buffer.Length) Array.Resize(ref _buffer, _buffer.Length * 2);
            _buffer[_position++] = value;
        }

        public void WriteTag(WireTag tag) => WriteRawByte((byte)tag);

        public void WriteVarint(ulong value)
        {
            while (value >= 0x80)
            {
                WriteRawByte((byte)(value | 0x80));
                value >>= 7;
            }
            WriteRawByte((byte)value);
        }

        public void WriteZigZag(long value) => WriteVarint((ulong)((value << 1) ^ (value >> 63)));

        public void WriteRawInt16(short v) => BinaryPrimitives.WriteInt16LittleEndian(Reserve(2), v);
        public void WriteRawUInt16(ushort v) => BinaryPrimitives.WriteUInt16LittleEndian(Reserve(2), v);
        public void WriteRawInt32(int v) => BinaryPrimitives.WriteInt32LittleEndian(Reserve(4), v);
        public void WriteRawUInt32(uint v) => BinaryPrimitives.WriteUInt32LittleEndian(Reserve(4), v);
        public void WriteRawInt64(long v) => BinaryPrimitives.WriteInt64LittleEndian(Reserve(8), v);
        public void WriteRawUInt64(ulong v) => BinaryPrimitives.WriteUInt64LittleEndian(Reserve(8), v);
        public void WriteRawSingle(float v) => BinaryPrimitives.WriteSingleLittleEndian(Reserve(4), v);
        public void WriteRawDouble(double v) => BinaryPrimitives.WriteDoubleLittleEndian(Reserve(8), v);

        public void WriteBytesPayload(ReadOnlySpan<byte> bytes)
        {
            WriteVarint((ulong)bytes.Length);
            bytes.CopyTo(Reserve(bytes.Length));
        }

        public void WriteUtf8Payload(string value)
        {
            var max = s_utf8.GetMaxByteCount(value.Length);
            if (max <= 256)
            {
                // Small strings: encode into scratch space after a 2-byte provisional length.
                Span<byte> tmp = stackalloc byte[max];
                var n = s_utf8.GetBytes(value, tmp);
                WriteVarint((ulong)n);
                tmp.Slice(0, n).CopyTo(Reserve(n));
            }
            else
            {
                var n = s_utf8.GetByteCount(value);
                WriteVarint((ulong)n);
                s_utf8.GetBytes(value, Reserve(n));
            }
        }

        /// <summary>Reserves a little-endian u32 and returns its position, to be patched later.</summary>
        public int ReserveUInt32()
        {
            var pos = _position;
            Reserve(4);
            return pos;
        }

        public void PatchUInt32(int position, uint value)
            => BinaryPrimitives.WriteUInt32LittleEndian(new Span<byte>(_buffer, position, 4), value);

        // ---------------------------------------------------------------- tagged scalars

        public void WriteNull() => WriteTag(WireTag.Null);
        public void WriteBool(bool v) => WriteTag(v ? WireTag.True : WireTag.False);
        public void WriteInt32(int v) { WriteTag(WireTag.Int32); WriteRawInt32(v); }
        public void WriteInt64(long v) { WriteTag(WireTag.Int64); WriteRawInt64(v); }
        public void WriteString(string v) { WriteTag(WireTag.String); WriteUtf8Payload(v); }
        public void WriteBinary(ReadOnlySpan<byte> v) { WriteTag(WireTag.Binary); WriteBytesPayload(v); }

        public void WriteStringOrNull(string? v)
        {
            if (v is null) WriteNull();
            else WriteString(v);
        }

        public void WriteDecimal(decimal value)
        {
            Span<int> bits = stackalloc int[4];
            decimal.GetBits(value, bits);
            var scale = (bits[3] >> 16) & 0xFF;
            var negative = bits[3] < 0;
            var magnitude = ((Int128)(uint)bits[2] << 64) | ((Int128)(uint)bits[1] << 32) | (uint)bits[0];
            WriteTag(WireTag.Decimal);
            WriteZigZag(scale);
            WriteInt128TwosComplement(negative ? -magnitude : magnitude);
        }

        public void WriteBigDecimal(BigInteger unscaled, int scale)
        {
            WriteTag(WireTag.Decimal);
            WriteZigZag(scale);
            var bytes = unscaled.ToByteArray(isUnsigned: false, isBigEndian: true);
            WriteBytesPayload(bytes);
        }

        private void WriteInt128TwosComplement(Int128 value)
        {
            // Minimal number of bytes n such that -(2^(8n-1)) <= value < 2^(8n-1).
            var n = 1;
            while (n < 16)
            {
                var limit = Int128.One << (8 * n - 1);
                if (value >= -limit && value < limit) break;
                n++;
            }
            WriteVarint((ulong)n);
            var span = Reserve(n);
            for (var i = n - 1; i >= 0; i--)
            {
                span[i] = (byte)(value & 0xFF);
                value >>= 8;
            }
        }

        public void WriteDateTime(DateTime value)
        {
            WriteTag(WireTag.DateTime);
            if (value.Kind == DateTimeKind.Local)
            {
                WriteRawInt64(value.ToUniversalTime().Ticks);
                WriteRawByte(2);
            }
            else
            {
                WriteRawInt64(value.Ticks);
                WriteRawByte(value.Kind == DateTimeKind.Utc ? (byte)1 : (byte)0);
            }
        }

        public void WriteDateTimeOffset(DateTimeOffset value)
        {
            WriteTag(WireTag.DateTimeOffset);
            WriteRawInt64(value.Ticks);
            WriteRawInt16((short)(value.Offset.Ticks / TimeSpan.TicksPerMinute));
        }

        public void WriteGuid(Guid value)
        {
            WriteTag(WireTag.Guid);
            value.TryWriteBytes(Reserve(16), bigEndian: true, out _);
        }

        public void WriteValueError(ValueErrorKind kind, string message)
        {
            WriteTag(WireTag.ValueError);
            WriteRawByte((byte)kind);
            WriteUtf8Payload(message);
        }

        public void WriteTypeRef(Type? type)
        {
            if (type is null)
            {
                WriteNull();
                return;
            }
            WriteTag(WireTag.TypeRef);
            WriteUtf8Payload(type.FullName ?? type.Name);
        }

        /// <summary>
        /// Writes any supported .NET value as a data value. Returns false (and writes nothing) when the
        /// value's type has no wire representation.
        /// </summary>
        public bool TryWriteValue(object? value)
        {
            switch (value)
            {
                case null:
                case DBNull:
                    WriteNull();
                    return true;
                case bool b: WriteBool(b); return true;
                case byte v: WriteTag(WireTag.Byte); WriteRawByte(v); return true;
                case sbyte v: WriteTag(WireTag.SByte); WriteRawByte((byte)v); return true;
                case short v: WriteTag(WireTag.Int16); WriteRawInt16(v); return true;
                case ushort v: WriteTag(WireTag.UInt16); WriteRawUInt16(v); return true;
                case int v: WriteInt32(v); return true;
                case uint v: WriteTag(WireTag.UInt32); WriteRawUInt32(v); return true;
                case long v: WriteInt64(v); return true;
                case ulong v: WriteTag(WireTag.UInt64); WriteRawUInt64(v); return true;
                case float v: WriteTag(WireTag.Single); WriteRawSingle(v); return true;
                case double v: WriteTag(WireTag.Double); WriteRawDouble(v); return true;
                case decimal v: WriteDecimal(v); return true;
                case string v: WriteString(v); return true;
                case char v: WriteTag(WireTag.Char); WriteRawUInt16(v); return true;
                case Guid v: WriteGuid(v); return true;
                case byte[] v: WriteBinary(v); return true;
                case DateTime v: WriteDateTime(v); return true;
                case DateTimeOffset v: WriteDateTimeOffset(v); return true;
                case TimeSpan v: WriteTag(WireTag.TimeSpan); WriteRawInt64(v.Ticks); return true;
                case DateOnly v: WriteTag(WireTag.DateOnly); WriteRawInt32(v.DayNumber); return true;
                case TimeOnly v: WriteTag(WireTag.TimeOnly); WriteRawInt64(v.Ticks); return true;
                case BigInteger v: WriteBigDecimal(v, 0); return true;
                case WireBigDecimal v: WriteBigDecimal(v.Unscaled, v.Scale); return true;
                case WireDecimalSpecialValue v: WriteTag(WireTag.DecimalSpecial); WriteRawByte((byte)v.Kind); return true;
                case WireValueError v: WriteValueError(v.Kind, v.Message); return true;
                case WireTypeRef v: WriteTag(WireTag.TypeRef); WriteUtf8Payload(v.Name); return true;
                case Type v: WriteTypeRef(v); return true;
                case SqlDecimal v: WriteSqlDecimal(v); return true;
                case char[] v: WriteString(new string(v)); return true;
                case Array v: return TryWriteArray(v);
                default: return false;
            }
        }

        public void WriteSqlDecimal(SqlDecimal v)
        {
            if (v.IsNull)
            {
                WriteNull();
                return;
            }
            var data = v.Data; // 4 x uint, little-endian order of 32-bit words
            var mag = new BigInteger((uint)data[3]);
            mag = (mag << 32) | (uint)data[2];
            mag = (mag << 32) | (uint)data[1];
            mag = (mag << 32) | (uint)data[0];
            WriteBigDecimal(v.IsPositive ? mag : -mag, v.Scale);
        }

        private static WireTag ElementTag(Type elementType, out bool nullable)
        {
            nullable = false;
            var underlying = Nullable.GetUnderlyingType(elementType);
            if (underlying is not null)
            {
                nullable = true;
                elementType = underlying;
            }
            if (elementType == typeof(bool)) return WireTag.True;
            if (elementType == typeof(byte)) return WireTag.Byte;
            if (elementType == typeof(sbyte)) return WireTag.SByte;
            if (elementType == typeof(short)) return WireTag.Int16;
            if (elementType == typeof(ushort)) return WireTag.UInt16;
            if (elementType == typeof(int)) return WireTag.Int32;
            if (elementType == typeof(uint)) return WireTag.UInt32;
            if (elementType == typeof(long)) return WireTag.Int64;
            if (elementType == typeof(ulong)) return WireTag.UInt64;
            if (elementType == typeof(float)) return WireTag.Single;
            if (elementType == typeof(double)) return WireTag.Double;
            if (elementType == typeof(decimal)) return WireTag.Decimal;
            if (elementType == typeof(string)) return WireTag.String;
            if (elementType == typeof(char)) return WireTag.Char;
            if (elementType == typeof(Guid)) return WireTag.Guid;
            if (elementType == typeof(byte[])) return WireTag.Binary;
            if (elementType == typeof(DateTime)) return WireTag.DateTime;
            if (elementType == typeof(DateTimeOffset)) return WireTag.DateTimeOffset;
            if (elementType == typeof(TimeSpan)) return WireTag.TimeSpan;
            if (elementType == typeof(DateOnly)) return WireTag.DateOnly;
            if (elementType == typeof(TimeOnly)) return WireTag.TimeOnly;
            if (elementType == typeof(object)) return WireTag.Null; // heterogeneous
            return (WireTag)0xFF;
        }

        private bool TryWriteArray(Array array)
        {
            var elementType = array.GetType().GetElementType()!;
            var tag = ElementTag(elementType, out var nullable);
            if ((byte)tag == 0xFF) return false;
            var start = _position;
            WriteTag(WireTag.Array);
            WriteRawByte((byte)tag);
            WriteRawByte(nullable ? (byte)1 : (byte)0);
            WriteRawByte((byte)array.Rank);
            for (var d = 0; d < array.Rank; d++) WriteVarint((ulong)array.GetLength(d));
            foreach (var element in array)
            {
                if (element is Array && tag != WireTag.Binary)
                {
                    _position = start;
                    return false; // jagged arrays other than byte[][] are not representable
                }
                if (!TryWriteValue(element))
                {
                    _position = start;
                    return false;
                }
            }
            return true;
        }

        // ---------------------------------------------------------------- envelopes

        public void BeginStruct() => WriteTag(WireTag.Struct);
        public void EndStruct() => WriteRawByte(0);
        public void Field(int id) => WriteVarint((ulong)id);

        public void BeginList(int count)
        {
            WriteTag(WireTag.List);
            WriteVarint((ulong)count);
        }

        public void FieldInt32(int id, int value) { Field(id); WriteInt32(value); }
        public void FieldInt64(int id, long value) { Field(id); WriteInt64(value); }
        public void FieldBool(int id, bool value) { Field(id); WriteBool(value); }
        public void FieldBinary(int id, ReadOnlySpan<byte> value) { Field(id); WriteBinary(value); }

        public void FieldString(int id, string? value)
        {
            if (value is null) return;
            Field(id);
            WriteString(value);
        }

        public void FieldStringList(int id, IReadOnlyCollection<string> values)
        {
            Field(id);
            BeginList(values.Count);
            foreach (var v in values) WriteString(v);
        }

        /// <summary>Writes a DataTable (PROTOCOL.md 4.5). Values that cannot be encoded are sent as their string form.</summary>
        public void WriteTable(DataTable table)
        {
            WriteTag(WireTag.Table);
            WriteUtf8Payload(table.TableName ?? string.Empty);
            WriteVarint((ulong)table.Columns.Count);
            foreach (DataColumn column in table.Columns)
            {
                WriteUtf8Payload(column.ColumnName);
                WriteUtf8Payload(column.DataType.FullName ?? "System.Object");
            }
            WriteVarint((ulong)table.Rows.Count);
            foreach (DataRow row in table.Rows)
            {
                for (var c = 0; c < table.Columns.Count; c++)
                {
                    var v = row[c];
                    if (!TryWriteValue(v)) WriteString(Convert.ToString(v, Globalization.CultureInfo.InvariantCulture) ?? string.Empty);
                }
            }
        }
    }
}
