// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Shared between the DbProxy client and the ASP.NET Core server (linked source).

using System.Buffers.Binary;
using System.Collections.Generic;
using System.Numerics;
using System.Text;

namespace System.Data.DbProxy.Protocol
{
    /// <summary>Decodes values and envelopes (PROTOCOL.md section 4).</summary>
    internal sealed class WireReader
    {
        private static readonly UTF8Encoding s_utf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: false);
        private static readonly Int128 s_maxDecimalMagnitude = (Int128.One << 96) - 1;

        private readonly byte[] _buffer;
        private readonly int _end;
        private int _position;

        public WireReader(byte[] buffer) : this(buffer, 0, buffer.Length) { }

        public WireReader(byte[] buffer, int offset, int count)
        {
            _buffer = buffer;
            _position = offset;
            _end = offset + count;
        }

        public int Position
        {
            get => _position;
            set => _position = value;
        }

        public bool AtEnd => _position >= _end;

        // ---------------------------------------------------------------- primitives

        private void Need(int count)
        {
            if (count < 0 || _position + count > _end) throw new WireFormatException("Unexpected end of DbProxy message.");
        }

        public byte ReadRawByte()
        {
            Need(1);
            return _buffer[_position++];
        }

        public ulong ReadVarint()
        {
            ulong result = 0;
            var shift = 0;
            while (true)
            {
                var b = ReadRawByte();
                if (shift == 63 && b > 1) throw new WireFormatException("Varint overflow.");
                result |= (ulong)(b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
                shift += 7;
                if (shift > 63) throw new WireFormatException("Varint too long.");
            }
        }

        public int ReadLength()
        {
            var v = ReadVarint();
            if (v > int.MaxValue) throw new WireFormatException("Length too large.");
            return (int)v;
        }

        public long ReadZigZag()
        {
            var v = ReadVarint();
            return (long)(v >> 1) ^ -(long)(v & 1);
        }

        private ReadOnlySpan<byte> Take(int count)
        {
            Need(count);
            var span = new ReadOnlySpan<byte>(_buffer, _position, count);
            _position += count;
            return span;
        }

        public short ReadRawInt16() => BinaryPrimitives.ReadInt16LittleEndian(Take(2));
        public ushort ReadRawUInt16() => BinaryPrimitives.ReadUInt16LittleEndian(Take(2));
        public int ReadRawInt32() => BinaryPrimitives.ReadInt32LittleEndian(Take(4));
        public uint ReadRawUInt32() => BinaryPrimitives.ReadUInt32LittleEndian(Take(4));
        public long ReadRawInt64() => BinaryPrimitives.ReadInt64LittleEndian(Take(8));
        public ulong ReadRawUInt64() => BinaryPrimitives.ReadUInt64LittleEndian(Take(8));
        public float ReadRawSingle() => BinaryPrimitives.ReadSingleLittleEndian(Take(4));
        public double ReadRawDouble() => BinaryPrimitives.ReadDoubleLittleEndian(Take(8));

        public string ReadUtf8Payload()
        {
            var n = ReadLength();
            return n == 0 ? string.Empty : s_utf8.GetString(Take(n));
        }

        public byte[] ReadBytesPayload()
        {
            var n = ReadLength();
            return n == 0 ? Array.Empty<byte>() : Take(n).ToArray();
        }

        public WireTag ReadTag() => (WireTag)ReadRawByte();

        public WireTag PeekTag()
        {
            Need(1);
            return (WireTag)_buffer[_position];
        }

        // ---------------------------------------------------------------- values

        /// <summary>Reads any tagged value. Null becomes DBNull.Value.</summary>
        public object? ReadValue() => ReadValueAfterTag(ReadTag());

        public object? ReadValueAfterTag(WireTag tag)
        {
            switch (tag)
            {
                case WireTag.Null: return DBNull.Value;
                case WireTag.False: return false;
                case WireTag.True: return true;
                case WireTag.Byte: return ReadRawByte();
                case WireTag.SByte: return (sbyte)ReadRawByte();
                case WireTag.Int16: return ReadRawInt16();
                case WireTag.UInt16: return ReadRawUInt16();
                case WireTag.Int32: return ReadRawInt32();
                case WireTag.UInt32: return ReadRawUInt32();
                case WireTag.Int64: return ReadRawInt64();
                case WireTag.UInt64: return ReadRawUInt64();
                case WireTag.Single: return ReadRawSingle();
                case WireTag.Double: return ReadRawDouble();
                case WireTag.Decimal: return ReadDecimalPayload();
                case WireTag.DecimalSpecial: return WireDecimalSpecialValue.From((WireDecimalSpecial)ReadRawByte());
                case WireTag.String: return ReadUtf8Payload();
                case WireTag.Char: return (char)ReadRawUInt16();
                case WireTag.Guid: return new Guid(Take(16), bigEndian: true);
                case WireTag.Binary: return ReadBytesPayload();
                case WireTag.DateTime: return ReadDateTimePayload();
                case WireTag.DateTimeOffset:
                {
                    var ticks = ReadRawInt64();
                    var offset = ReadRawInt16();
                    return new DateTimeOffset(ticks, TimeSpan.FromMinutes(offset));
                }
                case WireTag.TimeSpan: return new TimeSpan(ReadRawInt64());
                case WireTag.DateOnly: return DateOnly.FromDayNumber(ReadRawInt32());
                case WireTag.TimeOnly: return new TimeOnly(ReadRawInt64());
                case WireTag.Array: return ReadArrayPayload();
                case WireTag.ValueError:
                {
                    var kind = (ValueErrorKind)ReadRawByte();
                    return new WireValueError(kind, ReadUtf8Payload());
                }
                case WireTag.TypeRef: return new WireTypeRef(ReadUtf8Payload());
                case WireTag.List:
                {
                    var count = ReadLength();
                    var list = new List<object?>(Math.Min(count, 1024));
                    for (var i = 0; i < count; i++) list.Add(ReadValue());
                    return list;
                }
                case WireTag.Struct: return ReadStructPayload();
                case WireTag.RowBlock: return ReadRowBlockPayload();
                case WireTag.Table: return ReadTablePayload();
                default:
                    throw new WireFormatException($"Unknown DbProxy value tag 0x{(byte)tag:X2}.");
            }
        }

        public DateTime ReadDateTimePayload()
        {
            var ticks = ReadRawInt64();
            var kind = ReadRawByte();
            return kind switch
            {
                0 => new DateTime(ticks, DateTimeKind.Unspecified),
                1 => new DateTime(ticks, DateTimeKind.Utc),
                2 => new DateTime(ticks, DateTimeKind.Utc).ToLocalTime(),
                _ => throw new WireFormatException("Invalid DateTime kind " + kind),
            };
        }

        /// <summary>Decimal payload → decimal when it fits exactly, otherwise WireBigDecimal.</summary>
        public object ReadDecimalPayload()
        {
            var scale = ReadZigZag();
            var n = ReadLength();
            var bytes = Take(n);
            if (scale < int.MinValue || scale > int.MaxValue) throw new WireFormatException("Decimal scale out of range.");
            return DecodeDecimal(bytes, (int)scale);
        }

        internal static object DecodeDecimal(ReadOnlySpan<byte> unscaledBigEndian, int scale)
        {
            if (unscaledBigEndian.Length == 0) return 0m;
            if (unscaledBigEndian.Length <= 16)
            {
                Int128 v = (sbyte)unscaledBigEndian[0]; // sign-extend first byte
                for (var i = 1; i < unscaledBigEndian.Length; i++) v = (v << 8) | unscaledBigEndian[i];
                if (TryMakeDecimal(v, scale, out var d)) return d;
            }
            var big = new BigInteger(unscaledBigEndian, isUnsigned: false, isBigEndian: true);
            return new WireBigDecimal(big, scale);
        }

        private static bool TryMakeDecimal(Int128 unscaled, int scale, out decimal result)
        {
            result = 0m;
            var negative = unscaled < 0;
            // Int128.MinValue cannot be negated, but it never fits a decimal anyway.
            if (unscaled == Int128.MinValue) return false;
            var magnitude = negative ? -unscaled : unscaled;
            while (scale < 0)
            {
                if (magnitude > s_maxDecimalMagnitude / 10) return false;
                magnitude *= 10;
                scale++;
            }
            while (scale > 28 && magnitude % 10 == 0 && magnitude != 0)
            {
                magnitude /= 10;
                scale--;
            }
            if (scale > 28)
            {
                if (magnitude == 0)
                {
                    scale = 28;
                }
                else
                {
                    return false;
                }
            }
            if (magnitude > s_maxDecimalMagnitude) return false;
            var lo = (int)(uint)(magnitude & 0xFFFFFFFF);
            var mid = (int)(uint)((magnitude >> 32) & 0xFFFFFFFF);
            var hi = (int)(uint)((magnitude >> 64) & 0xFFFFFFFF);
            result = new decimal(lo, mid, hi, negative, (byte)scale);
            return true;
        }

        private object ReadArrayPayload()
        {
            var elementTag = (WireTag)ReadRawByte();
            var flags = ReadRawByte();
            var nullable = (flags & 1) != 0;
            var rank = ReadRawByte();
            if (rank == 0 || rank > 3) throw new WireFormatException("Unsupported array rank " + rank);
            var lengths = new int[rank];
            long total = 1;
            for (var d = 0; d < rank; d++)
            {
                lengths[d] = ReadLength();
                total *= lengths[d];
            }
            if (total > _end - _position) throw new WireFormatException("Array longer than message.");
            return elementTag switch
            {
                WireTag.Null => ReadArrayOf<object>(rank, lengths, keepDbNull: true),
                WireTag.True or WireTag.False => nullable ? ReadArrayOf<bool?>(rank, lengths) : ReadArrayOf<bool>(rank, lengths),
                WireTag.Byte => nullable ? ReadArrayOf<byte?>(rank, lengths) : ReadArrayOf<byte>(rank, lengths),
                WireTag.SByte => nullable ? ReadArrayOf<sbyte?>(rank, lengths) : ReadArrayOf<sbyte>(rank, lengths),
                WireTag.Int16 => nullable ? ReadArrayOf<short?>(rank, lengths) : ReadArrayOf<short>(rank, lengths),
                WireTag.UInt16 => nullable ? ReadArrayOf<ushort?>(rank, lengths) : ReadArrayOf<ushort>(rank, lengths),
                WireTag.Int32 => nullable ? ReadArrayOf<int?>(rank, lengths) : ReadArrayOf<int>(rank, lengths),
                WireTag.UInt32 => nullable ? ReadArrayOf<uint?>(rank, lengths) : ReadArrayOf<uint>(rank, lengths),
                WireTag.Int64 => nullable ? ReadArrayOf<long?>(rank, lengths) : ReadArrayOf<long>(rank, lengths),
                WireTag.UInt64 => nullable ? ReadArrayOf<ulong?>(rank, lengths) : ReadArrayOf<ulong>(rank, lengths),
                WireTag.Single => nullable ? ReadArrayOf<float?>(rank, lengths) : ReadArrayOf<float>(rank, lengths),
                WireTag.Double => nullable ? ReadArrayOf<double?>(rank, lengths) : ReadArrayOf<double>(rank, lengths),
                WireTag.Decimal => nullable ? ReadArrayOf<decimal?>(rank, lengths) : ReadArrayOf<decimal>(rank, lengths),
                WireTag.String => ReadArrayOf<string>(rank, lengths),
                WireTag.Char => nullable ? ReadArrayOf<char?>(rank, lengths) : ReadArrayOf<char>(rank, lengths),
                WireTag.Guid => nullable ? ReadArrayOf<Guid?>(rank, lengths) : ReadArrayOf<Guid>(rank, lengths),
                WireTag.Binary => ReadArrayOf<byte[]>(rank, lengths),
                WireTag.DateTime => nullable ? ReadArrayOf<DateTime?>(rank, lengths) : ReadArrayOf<DateTime>(rank, lengths),
                WireTag.DateTimeOffset => nullable ? ReadArrayOf<DateTimeOffset?>(rank, lengths) : ReadArrayOf<DateTimeOffset>(rank, lengths),
                WireTag.TimeSpan => nullable ? ReadArrayOf<TimeSpan?>(rank, lengths) : ReadArrayOf<TimeSpan>(rank, lengths),
                WireTag.DateOnly => nullable ? ReadArrayOf<DateOnly?>(rank, lengths) : ReadArrayOf<DateOnly>(rank, lengths),
                WireTag.TimeOnly => nullable ? ReadArrayOf<TimeOnly?>(rank, lengths) : ReadArrayOf<TimeOnly>(rank, lengths),
                _ => throw new WireFormatException($"Unsupported array element tag 0x{(byte)elementTag:X2}."),
            };
        }

        private object ReadArrayOf<T>(int rank, int[] lengths, bool keepDbNull = false)
        {
            Array array = rank switch
            {
                1 => new T[lengths[0]],
                2 => new T[lengths[0], lengths[1]],
                _ => new T[lengths[0], lengths[1], lengths[2]],
            };
            var index = new int[rank];
            var total = array.Length;
            WireValueError? error = null;
            for (var i = 0; i < total; i++)
            {
                var value = ReadValue();
                if (value is DBNull)
                {
                    if (keepDbNull)
                    {
                        // heterogeneous object[] keeps DBNull, like the reference drivers' record arrays
                    }
                    else if (default(T) is null)
                    {
                        value = null;
                    }
                    else
                    {
                        error ??= new WireValueError(ValueErrorKind.InvalidCast,
                            $"Cannot read a null array element into an array of {typeof(T).Name}.");
                        value = null;
                    }
                }
                if (error is null)
                {
                    if (rank == 1) ((T[])array)[i] = (T)value!;
                    else array.SetValue(value, index);
                }
                for (var d = rank - 1; d >= 0; d--)
                {
                    if (++index[d] < lengths[d]) break;
                    index[d] = 0;
                }
            }
            return error ?? (object)array;
        }

        /// <summary>Skips one tagged value (used to index RowBlocks without decoding).</summary>
        public void SkipValue()
        {
            var tag = ReadTag();
            switch (tag)
            {
                case WireTag.Null:
                case WireTag.False:
                case WireTag.True:
                    return;
                case WireTag.Byte:
                case WireTag.SByte:
                case WireTag.DecimalSpecial:
                    Take(1); return;
                case WireTag.Int16:
                case WireTag.UInt16:
                case WireTag.Char:
                    Take(2); return;
                case WireTag.Int32:
                case WireTag.UInt32:
                case WireTag.Single:
                case WireTag.DateOnly:
                    Take(4); return;
                case WireTag.Int64:
                case WireTag.UInt64:
                case WireTag.Double:
                case WireTag.TimeSpan:
                case WireTag.TimeOnly:
                    Take(8); return;
                case WireTag.DateTime: Take(9); return;
                case WireTag.DateTimeOffset: Take(10); return;
                case WireTag.Guid: Take(16); return;
                case WireTag.Decimal: ReadVarint(); Take(ReadLength()); return;
                case WireTag.String:
                case WireTag.Binary:
                case WireTag.TypeRef:
                    Take(ReadLength()); return;
                case WireTag.ValueError: Take(1); Take(ReadLength()); return;
                case WireTag.Array:
                {
                    Take(2);
                    var rank = ReadRawByte();
                    long total = 1;
                    for (var d = 0; d < rank; d++) total *= ReadLength();
                    for (long i = 0; i < total; i++) SkipValue();
                    return;
                }
                default:
                    _position--;
                    ReadValue(); // structural values: decode and drop
                    return;
            }
        }

        public RowBlock ReadRowBlockPayload()
        {
            var columns = ReadLength();
            var rows = (int)ReadRawUInt32();
            var cells = (long)columns * rows;
            if (cells > _end - _position) throw new WireFormatException("RowBlock longer than message.");
            var offsets = new int[cells + 1];
            for (var i = 0; i < cells; i++)
            {
                offsets[i] = _position;
                SkipValue();
            }
            offsets[cells] = _position;
            return new RowBlock(_buffer, columns, rows, offsets);
        }

        public WireStruct ReadStruct()
        {
            var tag = ReadTag();
            if (tag != WireTag.Struct) throw new WireFormatException("Expected a DbProxy Struct.");
            return ReadStructPayload();
        }

        private WireStruct ReadStructPayload()
        {
            var s = new WireStruct();
            while (true)
            {
                var id = ReadVarint();
                if (id == 0) return s;
                if (id > int.MaxValue) throw new WireFormatException("Field id too large.");
                s.Add((int)id, ReadValue());
            }
        }

        private DataTable ReadTablePayload()
        {
            var table = new DataTable(ReadUtf8Payload());
            table.Locale = Globalization.CultureInfo.InvariantCulture;
            var columns = ReadLength();
            for (var c = 0; c < columns; c++)
            {
                var name = ReadUtf8Payload();
                var typeName = ReadUtf8Payload();
                table.Columns.Add(name, ClrTypeMap.FindOrObject(typeName));
            }
            var rows = ReadLength();
            var values = new object?[columns];
            table.BeginLoadData();
            for (var r = 0; r < rows; r++)
            {
                for (var c = 0; c < columns; c++)
                {
                    var v = ReadValue();
                    if (v is WireTypeRef tr) v = (object?)ClrTypeMap.Find(tr.Name) ?? tr.Name;
                    if (v is WireValueError or WireBigDecimal or WireDecimalSpecialValue) v = v.ToString();
                    var col = table.Columns[c];
                    if (v is string s && col.DataType == typeof(Type)) v = (object?)ClrTypeMap.Find(s) ?? typeof(object);
                    values[c] = v;
                }
                table.Rows.Add(values);
            }
            table.EndLoadData();
            table.AcceptChanges();
            return table;
        }

        // ---------------------------------------------------------------- cell access

        /// <summary>Decodes the cell at an absolute offset of a buffer.</summary>
        public static object? DecodeAt(byte[] buffer, int offset, int end)
        {
            var r = new WireReader(buffer, offset, end - offset);
            return r.ReadValue();
        }
    }
}
