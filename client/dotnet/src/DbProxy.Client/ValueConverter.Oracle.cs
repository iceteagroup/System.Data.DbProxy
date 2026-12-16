// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.DbProxy.Protocol;
using System.Globalization;
using System.Numerics;
using System.Text;

namespace System.Data.DbProxy
{
    /// <summary>
    /// Typed-getter semantics of ODP.NET (Oracle.ManagedDataAccess.Core), measured with TypeTests against Oracle
    /// Database 23ai. GetDataTypeName is ODP.NET's OracleDbType name ("Int32", "Decimal", "Varchar2", "TimeStampTZ"…).
    /// </summary>
    internal static partial class ValueConverter
    {
        private static readonly string[] s_oracleMonths = { "JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC" };

        private static OverflowException OracleOverflow() => new("Arithmetic operation resulted in an overflow.");

        private static InvalidCastException OracleCastError() => new("Specified cast is not valid.");

        /// <summary>ODP.NET's NUMBER-based columns (GetDataTypeName names the CLR type ODP.NET chose for the column).</summary>
        private static bool IsOracleNumber(string dtn) => dtn is "Int16" or "Int32" or "Int64" or "Decimal" or "Double" or "Single" or "Byte";

        private static object OracleConvert(object value, Type target, bool fieldValue, string dtn, int precision, int scale)
        {
            if (fieldValue)
            {
                // GetFieldValue<T> is a cast of the value GetValue returns.
                if (value is WireBigDecimal) throw OracleOverflow();
                if (target.IsInstanceOfType(value)) return value;
                throw OracleCastError();
            }
            if (value is WireBigDecimal big) return OracleBigNumber(big, target);
            if (IsOracleNumber(dtn) && value is short or int or long or decimal or double or float or byte)
                return OracleNumber(value, target);
            switch (value)
            {
                case float f when dtn == "BinaryFloat":
                    if (target == typeof(bool)) return f != 0;
                    if (target == typeof(float)) return f;
                    if (target == typeof(string)) return f.ToString(CultureInfo.InvariantCulture);
                    break;
                case double d when dtn == "BinaryDouble":
                    if (target == typeof(bool)) return d != 0;
                    if (target == typeof(double)) return d;
                    if (target == typeof(string)) return d.ToString(CultureInfo.InvariantCulture);
                    break;
                case string s:
                    if (target == typeof(string)) return s;
                    if (target == typeof(bool)) return OracleStringToBoolean(s);
                    break;
                case byte[] bytes:
                    if (target == typeof(byte[])) return bytes;
                    if (target == typeof(Guid)) return new Guid(bytes);
                    break;
                case DateTime dt:
                    if (target == typeof(DateTime)) return dt;
                    if (target == typeof(string)) return dtn == "Date" ? OracleDateText(dt) : OracleTimestampText(dt);
                    break;
                case DateTimeOffset dto:
                    if (target == typeof(DateTimeOffset)) return dto;
                    if (target == typeof(DateTime)) return dto.DateTime;
                    if (target == typeof(string)) return OracleTimestampText(dto.DateTime) + " " + OracleOffsetText(dto.Offset);
                    break;
                case long months when dtn == "IntervalYM":
                    if (target == typeof(long)) return months;
                    if (target == typeof(string)) return OracleIntervalYearToMonthText(months, precision < 0 ? 2 : precision);
                    break;
                case TimeSpan ts when dtn == "IntervalDS":
                    if (target == typeof(TimeSpan)) return ts;
                    if (target == typeof(string)) return OracleIntervalDayToSecondText(ts, precision < 0 ? 2 : precision, scale < 0 ? 6 : scale);
                    break;
                case bool b:
                    if (target == typeof(bool)) return b;
                    if (target == typeof(byte)) return (byte)(b ? 1 : 0);
                    if (target == typeof(short)) return (short)(b ? 1 : 0);
                    if (target == typeof(int)) return b ? 1 : 0;
                    if (target == typeof(long)) return b ? 1L : 0L;
                    if (target == typeof(decimal)) return b ? 1m : 0m;
                    if (target == typeof(string)) return b ? "TRUE" : "FALSE";
                    break;
                default:
                    if (target.IsInstanceOfType(value)) return value;
                    break;
            }
            throw OracleCastError();
        }

        /// <summary>A NUMBER that fits System.Decimal (the column's CLR type may be Int16/32/64, Decimal or Double).</summary>
        private static object OracleNumber(object value, Type target)
        {
            if (value is double d)
            {
                if (target == typeof(double)) return d;
                if (target == typeof(float)) return (float)d;
                if (target == typeof(bool)) return d != 0;
                // NUMBER(p,s) with p <= 15 arrives as double; its decimal digits are exact.
                if (double.IsNaN(d) || double.IsInfinity(d)) throw OracleCastError();
                value = (decimal)d;
            }
            if (value is float f)
            {
                if (target == typeof(float)) return f;
                if (target == typeof(double)) return (double)f;
                if (target == typeof(bool)) return f != 0;
                value = (decimal)f;
            }
            var m = System.Convert.ToDecimal(value, CultureInfo.InvariantCulture);
            if (target == typeof(bool)) return m != 0;
            if (target == typeof(decimal)) return m;
            if (target == typeof(double)) return (double)m;
            if (target == typeof(float)) return (float)m;
            if (target == typeof(string)) return value is decimal ? OracleNumberText(m) : System.Convert.ToString(value, CultureInfo.InvariantCulture)!;
            if (target == typeof(long))
            {
                if (m != 0 && Math.Abs(m) < 1) throw OracleCastError();
                if (m > long.MaxValue || m < long.MinValue) throw OracleCastError();
                return (long)decimal.Truncate(m);
            }
            var t = decimal.Truncate(m);
            if (target == typeof(int)) return t >= int.MinValue && t <= int.MaxValue ? (int)t : throw OracleCastError();
            if (target == typeof(short)) return t >= short.MinValue && t <= short.MaxValue ? (short)t : throw OracleCastError();
            if (target == typeof(byte)) return t >= byte.MinValue && t <= byte.MaxValue ? (byte)t : throw OracleCastError();
            throw OracleCastError();
        }

        /// <summary>A NUMBER beyond System.Decimal (ODP.NET's GetValue throws OverflowException for it).</summary>
        private static object OracleBigNumber(WireBigDecimal big, Type target)
        {
            if (target == typeof(bool) || target == typeof(decimal) || target == typeof(Guid)) throw OracleOverflow();
            if (target == typeof(double)) return big.ToDouble();
            if (target == typeof(float)) return (float)big.ToDouble();
            if (target == typeof(string)) return OracleNumberText(big);
            if (target == typeof(byte) || target == typeof(short) || target == typeof(int) || target == typeof(long))
            {
                var truncated = big.Scale <= 0 ? big.Unscaled * BigInteger.Pow(10, -big.Scale) : BigInteger.Divide(big.Unscaled, BigInteger.Pow(10, big.Scale));
                var lessThanOne = truncated.IsZero && !big.Unscaled.IsZero;
                if (target == typeof(long))
                {
                    if (lessThanOne) throw OracleCastError();
                    // The untruncated value is compared with the range.
                    var fraction = !IsInteger(big);
                    if (truncated > long.MaxValue || (truncated == long.MaxValue && fraction && big.Unscaled.Sign > 0)) throw OracleCastError();
                    if (truncated < long.MinValue || (truncated == long.MinValue && fraction && big.Unscaled.Sign < 0)) throw OracleCastError();
                    return (long)truncated;
                }
                var (min, max) = target == typeof(byte) ? (0L, (long)byte.MaxValue) : target == typeof(short) ? (short.MinValue, short.MaxValue) : ((long)int.MinValue, (long)int.MaxValue);
                if (truncated < min || truncated > max) throw OracleCastError();
                var l = (long)truncated;
                if (target == typeof(byte)) return (byte)l;
                if (target == typeof(short)) return (short)l;
                return (int)l;
            }
            throw OracleCastError();
        }

        private static bool IsInteger(WireBigDecimal big) => big.TryToBigInteger(out _);

        /// <summary>Oracle's text of a NUMBER: plain notation, no trailing fractional zeros.</summary>
        internal static string OracleNumberText(decimal m) => TrimFraction(m.ToString(CultureInfo.InvariantCulture));

        internal static string OracleNumberText(WireBigDecimal big) => TrimFraction(big.ToString());

        private static string TrimFraction(string s)
        {
            if (s.IndexOf('.') < 0) return s;
            s = s.TrimEnd('0');
            if (s.EndsWith('.')) s = s.Substring(0, s.Length - 1);
            return s is "-0" or "" ? "0" : s;
        }

        /// <summary>Oracle's string-to-BOOLEAN rules, which ODP.NET applies in GetBoolean.</summary>
        private static bool OracleStringToBoolean(string s)
        {
            switch (s.Trim().ToLowerInvariant())
            {
                case "true": case "yes": case "on": case "1": case "t": case "y": return true;
                case "false": case "no": case "off": case "0": case "f": case "n": return false;
                default: throw OracleCastError();
            }
        }

        // ODP.NET formats dates with the thread's OracleGlobalization defaults (NLS_DATE_FORMAT DD-MON-RR,
        // NLS_TIMESTAMP_FORMAT DD-MON-RR HH.MI.SSXFF AM, NLS_TIMESTAMP_TZ_FORMAT ... TZR, language AMERICAN).

        internal static string OracleDateText(DateTime dt)
            => string.Create(CultureInfo.InvariantCulture, $"{dt.Day:00}-{s_oracleMonths[dt.Month - 1]}-{dt.Year % 100:00}");

        internal static string OracleTimestampText(DateTime dt)
        {
            var h = dt.Hour % 12;
            if (h == 0) h = 12;
            var fraction = (dt.Ticks % TimeSpan.TicksPerSecond) * 100;
            return string.Create(CultureInfo.InvariantCulture,
                $"{OracleDateText(dt)} {h:00}.{dt.Minute:00}.{dt.Second:00}.{fraction:000000000} {(dt.Hour < 12 ? "AM" : "PM")}");
        }

        internal static string OracleOffsetText(TimeSpan offset)
            => string.Create(CultureInfo.InvariantCulture, $"{(offset < TimeSpan.Zero ? "-" : "+")}{Math.Abs(offset.Hours):00}:{Math.Abs(offset.Minutes):00}");

        internal static string OracleIntervalYearToMonthText(long months, int yearPrecision)
        {
            var sign = months < 0 ? "-" : "+";
            var abs = Math.Abs(months);
            return sign + (abs / 12).ToString(CultureInfo.InvariantCulture).PadLeft(yearPrecision, '0') + "-" + (abs % 12).ToString("00", CultureInfo.InvariantCulture);
        }

        internal static string OracleIntervalDayToSecondText(TimeSpan ts, int dayPrecision, int fractionPrecision)
        {
            var sign = ts < TimeSpan.Zero ? "-" : "+";
            var ticks = ts.Ticks == long.MinValue ? long.MaxValue : Math.Abs(ts.Ticks);
            var a = new TimeSpan(ticks);
            var sb = new StringBuilder();
            sb.Append(sign).Append(a.Days.ToString(CultureInfo.InvariantCulture).PadLeft(dayPrecision, '0')).Append(' ');
            sb.Append(a.Hours.ToString("00", CultureInfo.InvariantCulture)).Append(':')
              .Append(a.Minutes.ToString("00", CultureInfo.InvariantCulture)).Append(':')
              .Append(a.Seconds.ToString("00", CultureInfo.InvariantCulture));
            if (fractionPrecision > 0)
            {
                var nanos = (ticks % TimeSpan.TicksPerSecond) * 100;
                sb.Append('.').Append(nanos.ToString("000000000", CultureInfo.InvariantCulture), 0, Math.Min(fractionPrecision, 9));
            }
            return sb.ToString();
        }
    }
}

namespace System.Data.DbProxy
{
    /// <summary>Errors that ODP.NET raises on the client side without asking the database.</summary>
    internal static class OracleClientErrors
    {
        /// <summary>An Error Struct as the server would send it for an OracleException with one error.</summary>
        public static WireStruct Error(int number, string text)
        {
            var code = number.ToString("00000", Globalization.CultureInfo.InvariantCulture);
            var message = $"ORA-{code}: {text}\nhttps://docs.oracle.com/error-help/db/ora-{code}/";
            var item = new WireStruct();
            item.Add(F.ErrMessage, message);
            item.Add(F.ErrNumber, number);
            var s = new WireStruct();
            s.Add(F.ErrKind, ErrorKinds.Database);
            s.Add(F.ErrMessage, message);
            s.Add(F.ErrExceptionType, "Oracle.ManagedDataAccess.Client.OracleException");
            s.Add(F.ErrErrorCode, -2147467259);
            s.Add(F.ErrNumber, number);
            s.Add(F.ErrErrors, new System.Collections.Generic.List<object?> { item });
            return s;
        }

        /// <summary>Read() again after a row error: the cursor is gone on the server (ORA-01002).</summary>
        public static WireStruct FetchOutOfSequence() => Error(1002, "fetch out of sequence");
    }
}
