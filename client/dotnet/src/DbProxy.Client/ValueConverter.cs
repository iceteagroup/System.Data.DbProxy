// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.DbProxy.Protocol;
using System.Data.SqlTypes;
using System.Globalization;
using System.Numerics;
using System.Text;

namespace System.Data.DbProxy
{
    /// <summary>
    /// Typed-getter semantics (GetInt32, GetFieldValue&lt;T&gt;…) of each reference driver, applied to wire
    /// values on the client (PROTOCOL.md 10.7). The rules were measured with the conformance suite's
    /// TypeMatrix test against Microsoft.Data.SqlClient, Npgsql, MySqlConnector and Microsoft.Data.Sqlite.
    /// </summary>
    internal static partial class ValueConverter
    {
        public const string Sqlite = "sqlite";
        public const string PostgreSql = "postgresql";
        public const string SqlServer = "sqlserver";
        public const string MySql = "mysql";
        public const string Oracle = "oracle";

        private static readonly long s_pgEpochTicks = new DateTime(2000, 1, 1).Ticks;
        private static readonly int s_pgEpochDay = new DateOnly(2000, 1, 1).DayNumber;

        /// <summary>The value GetValue/ExecuteScalar return for a decoded wire value; throws for error values.</summary>
        public static object? Materialize(object? value, string provider)
        {
            switch (value)
            {
                case WireValueError e:
                    throw e.ToException();
                case WireBigDecimal big:
                    if (provider == MySql) return MySqlDecimal(big);
                    if (provider == Oracle) throw OracleOverflow();
                    throw new OverflowException(provider == PostgreSql ? "Numeric value does not fit in a System.Decimal" : "Conversion overflows.");
                case WireDecimalSpecialValue s:
                    throw new InvalidCastException($"Numeric {s} value cannot be read as System.Decimal.");
                default:
                    return value;
            }
        }

        /// <summary>The exception a typed getter throws for a NULL value.</summary>
        public static Exception NullValue(string provider, int ordinal, string columnName) => provider switch
        {
            SqlServer => new SqlNullValueException("Data is Null. This method or property cannot be called on Null values."),
            Sqlite => new InvalidOperationException(
                $"The data is NULL at ordinal {ordinal}. This method can't be called on NULL values. Check using IsDBNull before calling."),
            MySql => new InvalidCastException($"Column '{columnName}' is null."),
            Oracle => new InvalidCastException("ORA-50032: Column contains NULL data"),
            _ => new InvalidCastException($"Column '{columnName}' is null."),
        };

        /// <summary>Whether GetFieldValue&lt;Nullable&lt;T&gt;&gt; returns null for NULL (else NullValue is thrown).</summary>
        public static bool NullableReturnsNull(string provider) => provider is PostgreSql or "";

        public static InvalidCastException CastError(object value, Type target)
            => new($"Unable to cast object of type '{value.GetType().FullName}' to type '{target.FullName}'.");

        /// <summary>
        /// Converts a decoded, non-NULL value to <paramref name="target"/>. <paramref name="fieldValue"/> is true
        /// for GetFieldValue&lt;T&gt; (some drivers apply cast rather than conversion semantics there), and
        /// <paramref name="nullable"/> when T was Nullable&lt;target&gt;.
        /// </summary>
        public static object Convert(string provider, object value, Type target, bool fieldValue, bool nullable, Type fieldType, string dataTypeName,
            int precision = -1, int scale = -1)
        {
            if (value is WireValueError error)
            {
                // SqlClient fails while reading the value; Npgsql first checks that the getter suits the column type;
                // MySqlConnector checks only for date/time and Guid getters.
                if (provider == PostgreSql && Sample(fieldType) is { } sample)
                    Convert(provider, sample, target, fieldValue, nullable, fieldType, dataTypeName);
                if (provider == MySql && (target == typeof(DateTime) || target == typeof(DateTimeOffset) || target == typeof(DateOnly) || target == typeof(Guid)))
                    throw CastError(error, target);
                throw error.ToException();
            }
            return provider switch
            {
                SqlServer => SqlServerConvert(value, target, dataTypeName),
                PostgreSql => PostgresConvert(value, target, dataTypeName),
                MySql => MySqlConvert(value, target, fieldValue, nullable),
                Sqlite => SqliteConvert(value, target),
                Oracle => OracleConvert(value, target, fieldValue, dataTypeName, precision, scale),
                _ => target.IsInstanceOfType(value) ? value : throw CastError(value, target),
            };
        }

        /// <summary>Npgsql: GetFieldValue&lt;Nullable&lt;T&gt;&gt; on NULL returns null only when T suits the column type.</summary>
        public static bool NullableSuits(string provider, Type target, Type fieldType, string dataTypeName)
        {
            if (Sample(fieldType) is not { } sample) return true;
            try
            {
                Convert(provider, sample, target, true, true, fieldType, dataTypeName);
                return true;
            }
            catch (InvalidCastException)
            {
                return false;
            }
            catch (Exception)
            {
                return true;
            }
        }

        private static object? Sample(Type t)
        {
            if (t == typeof(decimal)) return 0m;
            if (t == typeof(double)) return 0d;
            if (t == typeof(float)) return 0f;
            if (t == typeof(long)) return 0L;
            if (t == typeof(int)) return 0;
            if (t == typeof(short)) return (short)0;
            if (t == typeof(string)) return "0";
            if (t == typeof(DateTime)) return DateTime.MinValue;
            if (t == typeof(DateOnly)) return DateOnly.MinValue;
            if (t == typeof(TimeSpan)) return TimeSpan.Zero;
            if (t == typeof(TimeOnly)) return TimeOnly.MinValue;
            if (t == typeof(bool)) return false;
            if (t == typeof(char)) return 'a';
            if (t == typeof(byte[])) return Array.Empty<byte>();
            if (t == typeof(Guid)) return Guid.Empty;
            if (t == typeof(DateTimeOffset)) return DateTimeOffset.MinValue;
            if (t == typeof(uint)) return 0u;
            if (t == typeof(Array)) return Array.Empty<int>();
            return null;
        }

        // ------------------------------------------------------------------ SQL Server (Microsoft.Data.SqlClient)

        private static object SqlServerConvert(object value, Type target, string dtn)
        {
            if (value is WireBigDecimal or WireDecimalSpecialValue) throw new OverflowException("Conversion overflows.");
            if (target.IsInstanceOfType(value)) return value;
            if (target == typeof(DateOnly) && value is DateTime dt && dtn == "date") return DateOnly.FromDateTime(dt);
            if (target == typeof(TimeOnly) && value is TimeSpan ts && dtn == "time") return TimeOnly.FromTimeSpan(ts);
            throw CastError(value, target);
        }

        // ------------------------------------------------------------------ PostgreSQL (Npgsql)

        private static bool IsNumericTarget(Type t)
            => t == typeof(byte) || t == typeof(sbyte) || t == typeof(short) || t == typeof(ushort) || t == typeof(int) || t == typeof(uint)
               || t == typeof(long) || t == typeof(ulong) || t == typeof(float) || t == typeof(double) || t == typeof(decimal);

        private static object PostgresConvert(object value, Type target, string dtn)
        {
            switch (value)
            {
                case WireDecimalSpecialValue s:
                    throw new InvalidCastException($"Numeric {s} value cannot be converted to {target.Name}.");
                case WireBigDecimal big:
                    if (target == typeof(BigInteger))
                        return big.TryToBigInteger(out var bi) ? bi : throw new InvalidCastException("Numeric value with non-zero fractional digits not supported by BigInteger");
                    if (IsNumericTarget(target)) throw new OverflowException("Numeric value does not fit in a System.Decimal");
                    throw CastError(big, target);
            }
            if (target.IsInstanceOfType(value)) return value;
            switch (value)
            {
                case short or int or long:
                {
                    var l = System.Convert.ToInt64(value, CultureInfo.InvariantCulture);
                    if (target == typeof(byte)) return checked((byte)l);
                    if (target == typeof(short)) return checked((short)l);
                    if (target == typeof(int)) return checked((int)l);
                    if (target == typeof(long)) return l;
                    if (target == typeof(float)) return (float)l;
                    if (target == typeof(double)) return (double)l;
                    if (target == typeof(decimal)) return (decimal)l;
                    break;
                }
                case float f:
                    if (target == typeof(double)) return (double)f;
                    break;
                case double d:
                    if (target == typeof(float)) return (float)d;
                    break;
                case decimal m when dtn != "money":
                    checked
                    {
                        if (target == typeof(byte)) return (byte)m;
                        if (target == typeof(short)) return (short)m;
                        if (target == typeof(int)) return (int)m;
                        if (target == typeof(long)) return (long)m;
                    }
                    if (target == typeof(float)) return (float)m;
                    if (target == typeof(double)) return (double)m;
                    if (target == typeof(BigInteger) && decimal.Truncate(m) == m && m.Scale == 0) return new BigInteger(m);
                    break;
                case string s:
                    if (target == typeof(char))
                        return s.Length > 0 ? s[0] : throw new DbProxyException("Could not read char - string was empty", "exception");
                    if (target == typeof(byte[])) return Encoding.UTF8.GetBytes(s);
                    break;
                case char c:
                    if (target == typeof(byte)) return checked((byte)c);
                    break;
                case DateOnly date:
                    // Npgsql maps 'infinity'/'-infinity' to the extreme values of each CLR type.
                    if (target == typeof(DateTime))
                        return date == DateOnly.MaxValue ? DateTime.MaxValue : date == DateOnly.MinValue ? DateTime.MinValue : date.ToDateTime(TimeOnly.MinValue);
                    if (target == typeof(int))
                        return date == DateOnly.MaxValue ? int.MaxValue : date == DateOnly.MinValue ? int.MinValue : date.DayNumber - s_pgEpochDay;
                    break;
                case TimeOnly time:
                    if (target == typeof(TimeSpan)) return time.ToTimeSpan();
                    if (target == typeof(long)) return time.Ticks / 10;
                    break;
                case DateTime ts:
                    if (target == typeof(long))
                        return ts == DateTime.MaxValue ? long.MaxValue : ts == DateTime.MinValue ? long.MinValue : (ts.Ticks - s_pgEpochTicks) / 10;
                    if (target == typeof(DateTimeOffset) && dtn == "timestamp with time zone")
                        return ts == DateTime.MaxValue ? DateTimeOffset.MaxValue : ts == DateTime.MinValue ? DateTimeOffset.MinValue : new DateTimeOffset(ts.Ticks, TimeSpan.Zero);
                    break;
            }
            throw CastError(value, target);
        }

        // ------------------------------------------------------------------ MySQL (MySqlConnector)

        private static bool IsInteger(object v) => v is byte or sbyte or short or ushort or int or uint or long or ulong;

        private static object MySqlDecimal(WireBigDecimal big)
        {
            try
            {
                return decimal.Parse(big.ToString(), NumberStyles.Number, CultureInfo.InvariantCulture);
            }
            catch (OverflowException ex)
            {
                throw new FormatException("The value could not be parsed as a System.Decimal.", ex);
            }
        }

        private static object MySqlConvert(object value, Type target, bool fieldValue, bool nullable)
        {
            if (value is WireBigDecimal big)
            {
                if (target == typeof(bool) || IsNumericTarget(target)) value = MySqlDecimal(big);
                else throw CastError(big, target);
            }
            if (target.IsInstanceOfType(value)) return value;
            // GetFieldValue<T> for types MySqlConnector does not special-case (Nullable<T>, BigInteger…) is a plain cast.
            if (fieldValue && (nullable || target == typeof(BigInteger))) throw CastError(value, target);
            if (IsInteger(value) || value is bool)
            {
                if (target == typeof(float) || target == typeof(double) || target == typeof(decimal)) throw CastError(value, target);
                if (value is bool b)
                {
                    if (target == typeof(byte)) return b ? (byte)1 : (byte)0;
                    if (target == typeof(short)) return b ? (short)1 : (short)0;
                    if (target == typeof(int)) return b ? 1 : 0;
                    if (target == typeof(long)) return b ? 1L : 0L;
                    throw CastError(value, target);
                }
                if (target == typeof(bool)) return value is ulong u ? u != 0 : System.Convert.ToInt64(value, CultureInfo.InvariantCulture) != 0;
                if (value is ulong ul)
                {
                    checked
                    {
                        if (target == typeof(byte)) return (byte)ul;
                        if (target == typeof(short)) return (short)ul;
                        if (target == typeof(int)) return (int)ul;
                        if (target == typeof(long)) return (long)ul;
                    }
                }
                else
                {
                    var l = System.Convert.ToInt64(value, CultureInfo.InvariantCulture);
                    checked
                    {
                        if (target == typeof(byte)) return (byte)l;
                        if (target == typeof(short)) return (short)l;
                        if (target == typeof(int)) return (int)l;
                        if (target == typeof(long)) return l;
                    }
                }
                throw CastError(value, target);
            }
            switch (value)
            {
                case float f:
                    if (target == typeof(double)) return (double)f;
                    if (target == typeof(decimal)) return checked((decimal)f);
                    break;
                case double d:
                    if (target == typeof(float))
                    {
                        var single = (float)d;
                        return float.IsInfinity(single) && !double.IsInfinity(d) ? throw CastError(value, target) : single;
                    }
                    if (target == typeof(decimal)) return checked((decimal)d);
                    break;
                case decimal m:
                    if (target == typeof(bool)) return m != 0;
                    checked
                    {
                        if (target == typeof(byte)) return (byte)m;
                        if (target == typeof(short)) return (short)m;
                        if (target == typeof(int)) return (int)m;
                        if (target == typeof(long)) return (long)m;
                    }
                    if (target == typeof(float)) return (float)m;
                    if (target == typeof(double)) return (double)m;
                    break;
                case string s:
                    if (target == typeof(char)) return s.Length > 0 ? s[0] : throw CastError(value, target);
                    if (target == typeof(DateTime)) return DateTime.Parse(s, CultureInfo.InvariantCulture);
                    if (target == typeof(DateTimeOffset)) return new DateTimeOffset(DateTime.Parse(s, CultureInfo.InvariantCulture), TimeSpan.Zero);
                    if (target == typeof(DateOnly)) return DateOnly.FromDateTime(DateTime.Parse(s, CultureInfo.InvariantCulture));
                    break;
                case byte[] bytes:
                    if (target == typeof(Guid)) return bytes.Length == 16 ? new Guid(bytes) : throw CastError(value, target);
                    break;
                case DateTime dt:
                    if (target == typeof(DateTimeOffset)) return new DateTimeOffset(dt.Ticks, TimeSpan.Zero);
                    if (target == typeof(DateOnly)) return DateOnly.FromDateTime(dt);
                    break;
                case TimeSpan ts:
                    if (target == typeof(TimeOnly)) return TimeOnly.FromTimeSpan(ts);
                    break;
            }
            throw CastError(value, target);
        }

        // ------------------------------------------------------------------ SQLite (Microsoft.Data.Sqlite)

        /// <summary>
        /// Microsoft.Data.Sqlite builds every getter on SQLite's sqlite3_column_int64/double/text/blob, which
        /// convert between storage classes; this reproduces those conversions.
        /// </summary>
        private static object SqliteConvert(object value, Type target)
        {
            if (target == typeof(BigInteger)) throw CastError(value, target);
            if (target == typeof(long)) return SqliteInt64(value);
            if (target == typeof(int)) return checked((int)SqliteInt64(value));
            if (target == typeof(short)) return checked((short)SqliteInt64(value));
            if (target == typeof(byte)) return checked((byte)SqliteInt64(value));
            if (target == typeof(sbyte)) return checked((sbyte)SqliteInt64(value));
            if (target == typeof(ushort)) return checked((ushort)SqliteInt64(value));
            if (target == typeof(uint)) return checked((uint)SqliteInt64(value));
            if (target == typeof(ulong)) return checked((ulong)SqliteInt64(value));
            if (target == typeof(bool)) return SqliteInt64(value) != 0;
            if (target == typeof(double)) return SqliteDouble(value);
            if (target == typeof(float)) return (float)SqliteDouble(value);
            if (target == typeof(string)) return SqliteText(value);
            if (target == typeof(byte[])) return value is byte[] b ? b : Encoding.UTF8.GetBytes(SqliteText(value));
            if (target == typeof(char))
            {
                return value switch
                {
                    byte[] bytes => bytes.Length > 0 ? (char)bytes[0] : '\0',
                    string s when s.Length == 1 => s[0],
                    _ => checked((char)SqliteInt64(value)),
                };
            }
            if (target == typeof(decimal))
            {
                // Microsoft.Data.Sqlite parses the value's text (so REAL 3.0 becomes 3.0m, not 3m).
                return value is long l ? (decimal)l
                    : decimal.Parse(SqliteText(value), NumberStyles.Number | NumberStyles.AllowExponent, CultureInfo.InvariantCulture);
            }
            if (target == typeof(DateTime))
            {
                return value switch
                {
                    long or double => FromJulianDay(SqliteDouble(value)),
                    _ => DateTime.Parse(SqliteText(value), CultureInfo.InvariantCulture),
                };
            }
            if (target == typeof(DateTimeOffset))
            {
                return value switch
                {
                    long or double => new DateTimeOffset(FromJulianDay(SqliteDouble(value)), TimeSpan.Zero),
                    _ => DateTimeOffset.Parse(SqliteText(value), CultureInfo.InvariantCulture),
                };
            }
            if (target == typeof(DateOnly))
            {
                return value switch
                {
                    long or double => DateOnly.FromDateTime(FromJulianDay(SqliteDouble(value))),
                    _ => DateOnly.Parse(SqliteText(value), CultureInfo.InvariantCulture),
                };
            }
            if (target == typeof(TimeOnly)) return TimeOnly.Parse(SqliteText(value), CultureInfo.InvariantCulture);
            if (target == typeof(TimeSpan))
            {
                return value switch
                {
                    long or double => TimeSpan.FromDays(SqliteDouble(value)),
                    _ => TimeSpan.Parse(SqliteText(value), CultureInfo.InvariantCulture),
                };
            }
            if (target == typeof(Guid))
            {
                return value switch
                {
                    byte[] bytes => new Guid(Encoding.UTF8.GetString(bytes)),
                    _ => new Guid(SqliteText(value)),
                };
            }
            if (target.IsInstanceOfType(value)) return value;
            throw CastError(value, target);
        }

        private static DateTime FromJulianDay(double julianDay)
        {
            // As Microsoft.Data.Sqlite: milliseconds since the julian epoch, then DateTime arithmetic.
            var ms = (long)(julianDay * 86400000.0 + 0.5);
            return new DateTime(1, 1, 1).AddMilliseconds(ms - 148731163200000L);
        }

        internal static long SqliteInt64(object value) => value switch
        {
            long l => l,
            double d => double.IsNaN(d) ? 0 : d <= long.MinValue ? long.MinValue : d >= long.MaxValue ? long.MaxValue : (long)d,
            string s => SqliteTextToInt64(s),
            byte[] b => SqliteTextToInt64(Encoding.UTF8.GetString(b)),
            _ => throw CastError(value, typeof(long)),
        };

        private static double SqliteDouble(object value) => value switch
        {
            long l => l,
            double d => d,
            string s => SqliteTextToDouble(s),
            byte[] b => SqliteTextToDouble(Encoding.UTF8.GetString(b)),
            _ => throw CastError(value, typeof(double)),
        };

        internal static string SqliteText(object value) => value switch
        {
            string s => s,
            long l => l.ToString(CultureInfo.InvariantCulture),
            double d => SqliteDoubleToText(d),
            byte[] b => Encoding.UTF8.GetString(b),
            _ => throw CastError(value, typeof(string)),
        };

        private static long SqliteTextToInt64(string s)
        {
            // sqlite3_column_int64 on TEXT: the longest numeric prefix; a real prefix is truncated; 0 when none.
            var span = s.AsSpan().TrimStart();
            var i = 0;
            if (i < span.Length && (span[i] == '+' || span[i] == '-')) i++;
            var digitsStart = i;
            while (i < span.Length && char.IsAsciiDigit(span[i])) i++;
            if (i < span.Length && (span[i] == '.' || span[i] == 'e' || span[i] == 'E'))
            {
                var d = SqliteTextToDouble(s);
                return double.IsNaN(d) ? 0 : d <= long.MinValue ? long.MinValue : d >= long.MaxValue ? long.MaxValue : (long)d;
            }
            if (i == digitsStart) return 0;
            return long.TryParse(span.Slice(0, i), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var v)
                ? v
                : span[0] == '-' ? long.MinValue : long.MaxValue;
        }

        private static double SqliteTextToDouble(string s)
        {
            var span = s.AsSpan().Trim();
            for (var len = span.Length; len > 0; len--)
            {
                if (double.TryParse(span.Slice(0, len), NumberStyles.Float, CultureInfo.InvariantCulture, out var d)) return d;
            }
            return 0;
        }

        private static string SqliteDoubleToText(double d)
        {
            // SQLite renders REAL with "%!.15g", keeping a ".0" on integral values.
            if (double.IsPositiveInfinity(d)) return "Inf";
            if (double.IsNegativeInfinity(d)) return "-Inf";
            var s = d.ToString("G15", CultureInfo.InvariantCulture);
            if (s.Contains('E'))
            {
                var parts = s.Split('E');
                var mantissa = parts[0].Contains('.') ? parts[0] : parts[0] + ".0";
                var exp = int.Parse(parts[1], CultureInfo.InvariantCulture);
                return mantissa + "e" + (exp < 0 ? "-" : "+") + Math.Abs(exp).ToString("00", CultureInfo.InvariantCulture);
            }
            if (!s.Contains('.')) s += ".0";
            return s;
        }
    }
}
