// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Shared between the DbProxy client and the ASP.NET Core server (linked source).

using System.Collections.Generic;
using System.Globalization;
using System.Numerics;
using System.Text;

namespace System.Data.DbProxy.Protocol
{
    /// <summary>
    /// A decimal value that does not fit System.Decimal (more than 96 bits of unscaled value, or a
    /// scale outside 0..28 that cannot be normalised). Kept exact so that conversions can behave like
    /// the reference driver (OverflowException on GetDecimal, BigInteger/double conversions allowed).
    /// </summary>
    internal sealed class WireBigDecimal : IEquatable<WireBigDecimal>
    {
        public WireBigDecimal(BigInteger unscaled, int scale)
        {
            Unscaled = unscaled;
            Scale = scale;
        }

        public BigInteger Unscaled { get; }
        public int Scale { get; }

        public double ToDouble()
            => double.Parse(ToString(), NumberStyles.Float, CultureInfo.InvariantCulture);

        public bool TryToBigInteger(out BigInteger value)
        {
            if (Scale <= 0)
            {
                value = Unscaled * BigInteger.Pow(10, -Scale);
                return true;
            }
            var divisor = BigInteger.Pow(10, Scale);
            var q = BigInteger.DivRem(Unscaled, divisor, out var rem);
            value = q;
            return rem.IsZero;
        }

        public override string ToString()
        {
            var digits = BigInteger.Abs(Unscaled).ToString(CultureInfo.InvariantCulture);
            var sb = new StringBuilder();
            if (Unscaled.Sign < 0) sb.Append('-');
            if (Scale <= 0)
            {
                sb.Append(digits);
                if (!Unscaled.IsZero) sb.Append('0', -Scale);
            }
            else if (digits.Length > Scale)
            {
                sb.Append(digits, 0, digits.Length - Scale).Append('.').Append(digits, digits.Length - Scale, Scale);
            }
            else
            {
                sb.Append("0.").Append('0', Scale - digits.Length).Append(digits);
            }
            return sb.ToString();
        }

        public bool Equals(WireBigDecimal? other) => other is not null && other.Unscaled == Unscaled && other.Scale == Scale;
        public override bool Equals(object? obj) => Equals(obj as WireBigDecimal);
        public override int GetHashCode() => HashCode.Combine(Unscaled, Scale);
    }

    /// <summary>NaN / +Infinity / -Infinity of a PostgreSQL numeric.</summary>
    internal enum WireDecimalSpecial : byte
    {
        NaN = 0,
        PositiveInfinity = 1,
        NegativeInfinity = 2,
    }

    /// <summary>Boxed marker for a special decimal value.</summary>
    internal sealed class WireDecimalSpecialValue
    {
        public static readonly WireDecimalSpecialValue NaN = new(WireDecimalSpecial.NaN);
        public static readonly WireDecimalSpecialValue PositiveInfinity = new(WireDecimalSpecial.PositiveInfinity);
        public static readonly WireDecimalSpecialValue NegativeInfinity = new(WireDecimalSpecial.NegativeInfinity);

        private WireDecimalSpecialValue(WireDecimalSpecial kind) => Kind = kind;
        public WireDecimalSpecial Kind { get; }

        public static WireDecimalSpecialValue From(WireDecimalSpecial kind) => kind switch
        {
            WireDecimalSpecial.NaN => NaN,
            WireDecimalSpecial.PositiveInfinity => PositiveInfinity,
            WireDecimalSpecial.NegativeInfinity => NegativeInfinity,
            _ => throw new WireFormatException("Invalid DecimalSpecial kind " + (int)kind),
        };

        public double ToDouble() => Kind switch
        {
            WireDecimalSpecial.NaN => double.NaN,
            WireDecimalSpecial.PositiveInfinity => double.PositiveInfinity,
            _ => double.NegativeInfinity,
        };

        public override string ToString() => Kind switch
        {
            WireDecimalSpecial.NaN => "NaN",
            WireDecimalSpecial.PositiveInfinity => "Infinity",
            _ => "-Infinity",
        };
    }

    /// <summary>A value that the server could not read; accessing it throws (PROTOCOL.md 10.6).</summary>
    internal sealed class WireValueError
    {
        public WireValueError(ValueErrorKind kind, string message)
        {
            Kind = kind;
            Message = message;
        }

        public ValueErrorKind Kind { get; }
        public string Message { get; }

        public Exception ToException() => Kind switch
        {
            ValueErrorKind.InvalidCast => new InvalidCastException(Message),
            ValueErrorKind.Overflow => new OverflowException(Message),
            ValueErrorKind.NotSupported => new NotSupportedException(Message),
            ValueErrorKind.Format => new FormatException(Message),
            ValueErrorKind.Argument => new ArgumentException(Message),
            ValueErrorKind.InvalidOperation => new InvalidOperationException(Message),
            _ => new InvalidCastException(Message),
        };

        public static ValueErrorKind KindOf(Exception ex) => ex switch
        {
            OverflowException => ValueErrorKind.Overflow,
            InvalidCastException => ValueErrorKind.InvalidCast,
            NotSupportedException => ValueErrorKind.NotSupported,
            FormatException => ValueErrorKind.Format,
            ArgumentException => ValueErrorKind.Argument,
            InvalidOperationException => ValueErrorKind.InvalidOperation,
            _ => ValueErrorKind.InvalidCast,
        };
    }

    /// <summary>A System.Type travelling by name (schema tables).</summary>
    internal sealed class WireTypeRef
    {
        public WireTypeRef(string name) => Name = name;
        public string Name { get; }
        public override string ToString() => Name;
    }

    /// <summary>Thrown when a body violates the wire format.</summary>
    internal sealed class WireFormatException : Exception
    {
        public WireFormatException(string message) : base(message) { }
    }

    /// <summary>
    /// A decoded RowBlock. Values stay encoded in <see cref="Buffer"/>; <see cref="Offsets"/> holds the
    /// start of every cell (row-major) plus one final end offset, so typed getters can decode a cell
    /// directly without boxing.
    /// </summary>
    internal sealed class RowBlock
    {
        public static readonly RowBlock Empty = new(Array.Empty<byte>(), 0, 0, new[] { 0 });

        public RowBlock(byte[] buffer, int columns, int rows, int[] offsets)
        {
            Buffer = buffer;
            Columns = columns;
            Rows = rows;
            Offsets = offsets;
        }

        public byte[] Buffer { get; }
        public int Columns { get; }
        public int Rows { get; }
        public int[] Offsets { get; }

        public int CellOffset(int row, int column) => Offsets[row * Columns + column];
        public WireTag TagAt(int row, int column) => (WireTag)Buffer[Offsets[row * Columns + column]];
    }

    /// <summary>A decoded Struct: field id → decoded value.</summary>
    internal sealed class WireStruct
    {
        private int[] _ids;
        private object?[] _values;
        private int _count;

        public WireStruct(int capacity = 8)
        {
            _ids = new int[capacity];
            _values = new object?[capacity];
        }

        public int Count => _count;

        public void Add(int id, object? value)
        {
            if (_count == _ids.Length)
            {
                Array.Resize(ref _ids, _count * 2);
                Array.Resize(ref _values, _count * 2);
            }
            _ids[_count] = id;
            _values[_count] = value;
            _count++;
        }

        public bool Has(int id)
        {
            for (var i = 0; i < _count; i++) if (_ids[i] == id) return true;
            return false;
        }

        public bool TryGet(int id, out object? value)
        {
            for (var i = 0; i < _count; i++)
            {
                if (_ids[i] == id)
                {
                    value = _values[i];
                    return true;
                }
            }
            value = null;
            return false;
        }

        public object? Get(int id) => TryGet(id, out var v) ? v : null;

        public int GetInt32(int id, int defaultValue = 0)
            => TryGet(id, out var v) && v is int i ? i : defaultValue;

        public long GetInt64(int id, long defaultValue = 0) => TryGet(id, out var v) ? v switch
        {
            long l => l,
            int i => i,
            _ => defaultValue,
        } : defaultValue;

        public bool GetBool(int id, bool defaultValue = false)
            => TryGet(id, out var v) && v is bool b ? b : defaultValue;

        public string? GetString(int id)
            => TryGet(id, out var v) ? v as string : null;

        public byte[]? GetBinary(int id)
            => TryGet(id, out var v) ? v as byte[] : null;

        public WireStruct? GetStruct(int id)
            => TryGet(id, out var v) ? v as WireStruct : null;

        public List<object?>? GetList(int id)
            => TryGet(id, out var v) ? v as List<object?> : null;

        public RowBlock? GetRowBlock(int id)
            => TryGet(id, out var v) ? v as RowBlock : null;

        public DataTable? GetTable(int id)
            => TryGet(id, out var v) ? v as DataTable : null;
    }
}
