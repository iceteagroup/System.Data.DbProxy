// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Data.SqlTypes;
using System.Globalization;
using System.Linq;
using System.Reflection;

namespace DbProxy.Server
{
    /// <summary>Provider-family specific behaviour of the ASP.NET Core server.</summary>
    internal sealed class ProviderAdapter
    {
        public const string Sqlite = "sqlite";
        public const string PostgreSql = "postgresql";
        public const string SqlServer = "sqlserver";
        public const string MySql = "mysql";
        public const string Oracle = "oracle";

        /// <summary>Keywords that choose where or as whom the server connects. Never accepted from clients by default.</summary>
        private static readonly HashSet<string> s_unsafeOptions = new(StringComparer.OrdinalIgnoreCase)
        {
            "server", "host", "data source", "datasource", "address", "addr", "network address", "port", "file", "filename",
            "attachdbfilename", "initial file name", "extended properties", "pipe", "pipename", "unix socket", "socket",
            "integrated security", "trusted_connection", "kerberos", "gss", "kerberos service name", "include realm",
            "sslkey", "ssl key", "sslcert", "ssl cert", "ssl certificate", "sslrootcert", "root certificate",
            "ssl ca", "sslca", "certificate file", "certificatefile", "certificate password", "passfile",
            "user id", "userid", "uid", "user", "username", "user name", "password", "pwd", "authentication",
            "credential", "keytab", "load balance hosts", "target session attributes", "failover partner",
            "multi subnet failover", "multisubnetfailover", "plugin", "allowloadlocalinfile", "allow load local infile",
            "allow load local infile", "allowloadlocalinfile", "server rsa public key file", "serverrsapublickeyfile",
            "host recheck seconds", "mode", "vfs",
            "dba privilege", "proxy user id", "proxy password", "tns_admin", "wallet_location", "wallet location",
            "token authentication", "token location", "use tcp keepalive",
        };

        private ProviderAdapter(string name, DbProviderFactory factory)
        {
            Name = name;
            Factory = factory;
        }

        public string Name { get; }
        public DbProviderFactory Factory { get; }

        public static ProviderAdapter Create(string provider, DbProviderFactory factory)
        {
            var name = provider.ToLowerInvariant() switch
            {
                "sqlite" => Sqlite,
                "postgresql" or "postgres" or "npgsql" => PostgreSql,
                "sqlserver" or "mssql" => SqlServer,
                "mysql" or "mariadb" => MySql,
                "oracle" => Oracle,
                _ => throw new InvalidOperationException($"Unknown DbProxy provider family '{provider}'. Use sqlite, postgresql, sqlserver, mysql or oracle."),
            };
            return new ProviderAdapter(name, factory);
        }

        public static bool IsUnsafeOption(string key) => s_unsafeOptions.Contains(key.Trim());

        // ------------------------------------------------------------------ connection string

        public string BuildConnectionString(DbProxyTarget target, string? user, string? password, List<KeyValuePair<string, string>> options, int connectTimeout)
        {
            var builder = Factory.CreateConnectionStringBuilder() ?? new DbConnectionStringBuilder();
            builder.ConnectionString = target.ConnectionString;
            foreach (var (key, value) in options)
            {
                if (!IsAllowed(target, key))
                    throw new TargetNotAllowedException($"Connection string keyword '{key}' is not allowed for this target.");
                builder[key] = value;
            }
            switch (Name)
            {
                case SqlServer:
                    if (user is not null) builder["User ID"] = user;
                    if (password is not null) builder["Password"] = password;
                    if (connectTimeout > 0) builder["Connect Timeout"] = Math.Min(connectTimeout, target.MaxConnectTimeoutSeconds);
                    break;
                case PostgreSql:
                    if (user is not null) builder["Username"] = user;
                    if (password is not null) builder["Password"] = password;
                    if (connectTimeout > 0) builder["Timeout"] = Math.Min(connectTimeout, target.MaxConnectTimeoutSeconds);
                    break;
                case MySql:
                    if (user is not null) builder["User ID"] = user;
                    if (password is not null) builder["Password"] = password;
                    if (connectTimeout > 0) builder["Connection Timeout"] = Math.Min(connectTimeout, target.MaxConnectTimeoutSeconds);
                    break;
                case Oracle:
                    if (user is not null) builder["User Id"] = user;
                    if (password is not null) builder["Password"] = password;
                    if (connectTimeout > 0) builder["Connection Timeout"] = Math.Min(connectTimeout, target.MaxConnectTimeoutSeconds);
                    break;
                case Sqlite:
                    // SQLite has no logins: credentials, if any, are ignored (see SECURITY.md).
                    break;
            }
            return builder.ConnectionString;
        }

        private bool IsAllowed(DbProxyTarget target, string key)
        {
            var k = key.Trim();
            if (IsUnsafeOption(k) && !target.AllowUnsafeOptions) return false;
            if ((k.Equals("database", StringComparison.OrdinalIgnoreCase) || k.Equals("initial catalog", StringComparison.OrdinalIgnoreCase))
                && !target.AllowChangeDatabase) return false;
            foreach (var allowed in target.AllowedOptions)
            {
                if (string.Equals(allowed.Trim(), k, StringComparison.OrdinalIgnoreCase)) return true;
                if (string.Equals(Canonical(allowed), Canonical(k), StringComparison.OrdinalIgnoreCase)) return true;
            }
            return false;
        }

        /// <summary>The driver's own name for a keyword (resolves synonyms such as "App" → "Application Name").</summary>
        private string Canonical(string key)
        {
            try
            {
                var b = Factory.CreateConnectionStringBuilder();
                if (b is null) return key;
                b[key] = b.ContainsKey(key) && b[key] is bool ? (object)true : "x";
                foreach (string k in b.Keys)
                {
                    if (b.ShouldSerialize(k)) return k;
                }
            }
            catch (Exception)
            {
                // A value of the wrong type for this keyword; fall back to the literal.
            }
            return key;
        }

        /// <summary>Validates a target's allow-list at startup.</summary>
        public static void ValidateTarget(string name, DbProxyTarget target)
        {
            if (target.AllowUnsafeOptions) return;
            foreach (var option in target.AllowedOptions)
            {
                if (IsUnsafeOption(option))
                    throw new InvalidOperationException(
                        $"DbProxy target '{name}' allow-lists the connection-string keyword '{option}', which would let clients choose " +
                        "the host, file or credentials. Remove it or set AllowUnsafeOptions=true for this target.");
            }
        }

        // ------------------------------------------------------------------ dialect

        public void WriteDialect(WireWriter w)
        {
            var (prefix, suffix) = Name switch
            {
                SqlServer => ("[", "]"),
                MySql => ("`", "`"),
                _ => ("\"", "\""),
            };
            w.BeginStruct();
            w.FieldString(F.DialectQuotePrefix, prefix);
            w.FieldString(F.DialectQuoteSuffix, suffix);
            w.FieldString(F.DialectParameterMarker, Name == Oracle ? ":" : "@");
            w.FieldBool(F.DialectSupportsNamedParameters, true);
            w.FieldBool(F.DialectSupportsSavepoints, true);
            w.FieldBool(F.DialectCanCreateBatch, Factory.CanCreateBatch);
            w.FieldString(F.DialectCatalogSeparator, ".");
            w.FieldString(F.DialectSchemaSeparator, ".");
            w.EndStruct();
        }

        // ------------------------------------------------------------------ fields and values

        /// <summary>Types the wire can carry as they are.</summary>
        public static bool IsWireType(Type t)
        {
            if (t == typeof(object) || t == typeof(Array)) return true;
            if (t.IsArray)
            {
                var e = t.GetElementType()!;
                e = Nullable.GetUnderlyingType(e) ?? e;
                return e != typeof(object) && !e.IsArray && IsWireScalar(e) || e == typeof(byte[]) || e == typeof(object);
            }
            return IsWireScalar(t);
        }

        private static bool IsWireScalar(Type t)
            => t == typeof(bool) || t == typeof(byte) || t == typeof(sbyte) || t == typeof(short) || t == typeof(ushort)
               || t == typeof(int) || t == typeof(uint) || t == typeof(long) || t == typeof(ulong) || t == typeof(float)
               || t == typeof(double) || t == typeof(decimal) || t == typeof(string) || t == typeof(char) || t == typeof(Guid)
               || t == typeof(byte[]) || t == typeof(DateTime) || t == typeof(DateTimeOffset) || t == typeof(TimeSpan)
               || t == typeof(DateOnly) || t == typeof(TimeOnly);

        /// <summary>Describes a result column for the client. Unsupported CLR types travel as strings.</summary>
        public FieldInfo DescribeField(DbDataReader reader, int ordinal)
        {
            var name = reader.GetName(ordinal);
            string dataTypeName;
            try { dataTypeName = reader.GetDataTypeName(ordinal); } catch (Exception) { dataTypeName = string.Empty; }
            Type type;
            string? typeError = null;
            try
            {
                type = reader.GetFieldType(ordinal);
            }
            catch (Exception ex) when (IsValueException(ex))
            {
                // Npgsql cannot name a CLR type for unmapped types (enums…): GetFieldType throws, and so must the client's.
                type = typeof(object);
                typeError = ex.Message;
            }
            var stringify = !IsWireType(type);
            return new FieldInfo(name, dataTypeName, stringify ? typeof(string) : type, stringify, Name == Sqlite, typeError);
        }

        private static readonly HashSet<string> s_sqliteStorageClasses = new(StringComparer.Ordinal) { "INTEGER", "REAL", "TEXT", "BLOB" };

        /// <summary>
        /// SQLite only: marks the columns without a declared type (expressions), whose DataTypeName Microsoft.Data.Sqlite
        /// derives from the current value. Only names that are also storage-class names are ambiguous and need the check.
        /// </summary>
        public async System.Threading.Tasks.Task MarkSqliteValueTypedAsync(DbDataReader reader, FieldInfo[] fields, System.Threading.CancellationToken token)
        {
            if (Name != Sqlite) return;
            var ambiguous = false;
            foreach (var f in fields) ambiguous |= s_sqliteStorageClasses.Contains(f.DataTypeName);
            if (!ambiguous) return;
            DataTable? schema;
            try { schema = await reader.GetSchemaTableAsync(token).ConfigureAwait(false); }
            catch (Exception) { return; }
            if (schema is null || !schema.Columns.Contains("BaseColumnName") || !schema.Columns.Contains("ColumnOrdinal")) return;
            foreach (DataRow row in schema.Rows)
            {
                if (row["ColumnOrdinal"] is int o && (uint)o < (uint)fields.Length && row["BaseColumnName"] is DBNull
                    && s_sqliteStorageClasses.Contains(fields[o].DataTypeName))
                {
                    fields[o].DataTypeFromValue = true;
                }
            }
        }

        /// <summary>
        /// Oracle only: the leading (day/year) and fractional-second precision of INTERVAL columns, which ODP.NET uses
        /// when it formats them as strings (GetString). Read from the schema table, which ODP.NET builds from the
        /// statement's describe information without a round trip.
        /// </summary>
        public async System.Threading.Tasks.Task AddOracleIntervalPrecisionAsync(DbDataReader reader, FieldInfo[] fields, System.Threading.CancellationToken token)
        {
            if (Name != Oracle) return;
            var any = false;
            foreach (var f in fields) any |= f.DataTypeName is "IntervalDS" or "IntervalYM";
            if (!any) return;
            DataTable? schema;
            try { schema = await reader.GetSchemaTableAsync(token).ConfigureAwait(false); }
            catch (Exception) { return; }
            if (schema is null || !schema.Columns.Contains("NumericPrecision") || !schema.Columns.Contains("NumericScale")) return;
            for (var i = 0; i < fields.Length && i < schema.Rows.Count; i++)
            {
                if (fields[i].DataTypeName is not ("IntervalDS" or "IntervalYM")) continue;
                var row = schema.Rows[i];
                if (row["NumericPrecision"] is not DBNull) fields[i].Precision = System.Convert.ToInt32(row["NumericPrecision"], CultureInfo.InvariantCulture);
                if (row["NumericScale"] is not DBNull) fields[i].Scale = System.Convert.ToInt32(row["NumericScale"], CultureInfo.InvariantCulture);
            }
        }

        /// <summary>
        /// Oracle NUMBER values that System.Decimal cannot hold: ODP.NET throws OverflowException from GetValue, its
        /// OracleDecimal holds the exact value, which travels as a wire Decimal (the client raises the overflow).
        /// </summary>
        private static bool TryGetOracleDecimal(DbDataReader reader, int ordinal, out object value)
        {
            value = DBNull.Value;
            try
            {
                var ps = reader.GetProviderSpecificValue(ordinal);
                if (ps?.GetType().Name != "OracleDecimal") return false;
                var text = ps.ToString();
                if (string.IsNullOrEmpty(text)) return false;
                value = ParseExactDecimal(text);
                return true;
            }
            catch (Exception)
            {
                return false;
            }
        }

        /// <summary>Parses plain or exponent notation into an exact wire decimal.</summary>
        internal static WireBigDecimal ParseExactDecimal(string text)
        {
            var s = text.Trim();
            var exponent = 0;
            var e = s.IndexOfAny(new[] { 'e', 'E' });
            if (e >= 0)
            {
                exponent = int.Parse(s.AsSpan(e + 1), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
                s = s.Substring(0, e);
            }
            var negative = s.StartsWith('-');
            if (negative || s.StartsWith('+')) s = s.Substring(1);
            var dot = s.IndexOf('.');
            var scale = 0;
            if (dot >= 0)
            {
                scale = s.Length - dot - 1;
                s = s.Remove(dot, 1);
            }
            var unscaled = System.Numerics.BigInteger.Parse(s.Length == 0 ? "0" : s, NumberStyles.None, CultureInfo.InvariantCulture);
            if (negative) unscaled = -unscaled;
            return new WireBigDecimal(unscaled, scale - exponent);
        }

        /// <summary>Writes the value of one cell; value-level failures become ValueError (PROTOCOL.md 10.6).</summary>
        public void WriteCell(WireWriter w, DbDataReader reader, int ordinal, FieldInfo field)
        {
            object value;
            try
            {
                if (reader.IsDBNull(ordinal))
                {
                    w.WriteNull();
                    return;
                }
                value = reader.GetValue(ordinal);
            }
            catch (OverflowException) when (TryGetProviderSpecific(reader, ordinal, out var ps))
            {
                value = ps;
            }
            catch (OverflowException) when (Name == Oracle && TryGetOracleDecimal(reader, ordinal, out var exactNumber))
            {
                value = exactNumber;
            }
            catch (Exception ex) when (IsValueException(ex))
            {
                // Npgsql cannot return numerics outside System.Decimal (or NaN/Infinity); the protocol carries them exactly.
                if (Name == PostgreSql && field.DataTypeName.StartsWith("numeric", StringComparison.Ordinal) && TryReadPgNumeric(reader, ordinal, out var exact))
                {
                    w.TryWriteValue(exact);
                    return;
                }
                w.WriteValueError(WireValueError.KindOf(ex), ex.Message);
                return;
            }
            if (field.Stringify && value is not DBNull)
            {
                w.WriteString(Convert.ToString(value, CultureInfo.InvariantCulture) ?? string.Empty);
                return;
            }
            if (!w.TryWriteValue(value))
            {
                w.WriteString(Convert.ToString(value, CultureInfo.InvariantCulture) ?? string.Empty);
            }
        }

        /// <summary>Decodes PostgreSQL's binary numeric (ndigits, weight, sign, dscale, base-10000 digits).</summary>
        private static bool TryReadPgNumeric(DbDataReader reader, int ordinal, out object value)
        {
            value = DBNull.Value;
            try
            {
                using var stream = reader.GetStream(ordinal);
                using var ms = new System.IO.MemoryStream();
                stream.CopyTo(ms);
                var b = ms.ToArray();
                if (b.Length < 8) return false;
                int I16(int at) => (short)((b[at] << 8) | b[at + 1]);
                var ndigits = I16(0);
                var weight = I16(2);
                var sign = (ushort)I16(4);
                var dscale = I16(6);
                switch (sign)
                {
                    case 0xC000: value = WireDecimalSpecialValue.NaN; return true;
                    case 0xD000: value = WireDecimalSpecialValue.PositiveInfinity; return true;
                    case 0xF000: value = WireDecimalSpecialValue.NegativeInfinity; return true;
                }
                var acc = System.Numerics.BigInteger.Zero;
                for (var i = 0; i < ndigits; i++) acc = acc * 10000 + (ushort)I16(8 + 2 * i);
                var exp10 = 4 * (weight - (ndigits - 1)) + dscale;
                var unscaled = exp10 >= 0 ? acc * System.Numerics.BigInteger.Pow(10, exp10) : acc / System.Numerics.BigInteger.Pow(10, -exp10);
                if (sign == 0x4000) unscaled = -unscaled;
                value = new WireBigDecimal(unscaled, dscale);
                return true;
            }
            catch (Exception)
            {
                return false;
            }
        }

        public static bool IsValueException(Exception ex)
            => ex is InvalidCastException or OverflowException or NotSupportedException or FormatException or ArgumentException;

        private static bool TryGetProviderSpecific(DbDataReader reader, int ordinal, out object value)
        {
            try
            {
                value = reader.GetProviderSpecificValue(ordinal);
                return value is SqlDecimal;
            }
            catch (Exception)
            {
                value = DBNull.Value;
                return false;
            }
        }

        /// <summary>Writes an arbitrary object (scalar results, output parameters).</summary>
        public static void WriteObject(WireWriter w, object? value)
        {
            if (!w.TryWriteValue(value))
                w.WriteString(Convert.ToString(value, CultureInfo.InvariantCulture) ?? string.Empty);
        }

        // ------------------------------------------------------------------ parameters

        public void ApplyDataTypeName(DbParameter parameter, string dataTypeName)
        {
            try
            {
                switch (Name)
                {
                    case PostgreSql:
                        SetProperty(parameter, "DataTypeName", dataTypeName);
                        break;
                    case SqlServer:
                    {
                        var bare = dataTypeName.Split('(')[0].Trim();
                        if (Enum.TryParse<SqlDbType>(bare, ignoreCase: true, out var t)) SetProperty(parameter, "SqlDbType", t);
                        break;
                    }
                    case Oracle:
                    {
                        var prop = parameter.GetType().GetProperty("OracleDbType");
                        if (prop?.PropertyType.IsEnum == true && OracleDbTypeName(dataTypeName) is { } name
                            && Enum.TryParse(prop.PropertyType, name, ignoreCase: true, out var v))
                            prop.SetValue(parameter, v);
                        break;
                    }
                    case MySql:
                    {
                        var prop = parameter.GetType().GetProperty("MySqlDbType");
                        if (prop?.PropertyType.IsEnum == true)
                        {
                            var bare = dataTypeName.Split('(')[0].Replace(" ", string.Empty).Trim();
                            if (Enum.TryParse(prop.PropertyType, bare, ignoreCase: true, out var v)) prop.SetValue(parameter, v);
                        }
                        break;
                    }
                }
            }
            catch (Exception)
            {
                // The type name is a hint; the driver's inference remains in place when it cannot be applied.
            }
        }

        /// <summary>The OracleDbType member for an Oracle type name such as "NUMBER(10,2)" or "TIMESTAMP(6) WITH TIME ZONE".</summary>
        internal static string? OracleDbTypeName(string dataTypeName)
        {
            var bare = System.Text.RegularExpressions.Regex.Replace(dataTypeName.ToUpperInvariant(), @"\(.*?\)", string.Empty).Trim();
            bare = System.Text.RegularExpressions.Regex.Replace(bare, @"\s+", " ");
            return bare switch
            {
                "NUMBER" or "FLOAT" or "DECIMAL" or "NUMERIC" or "INTEGER" or "INT" or "SMALLINT" => "Decimal",
                "BINARY_FLOAT" => "BinaryFloat",
                "BINARY_DOUBLE" => "BinaryDouble",
                "VARCHAR2" or "VARCHAR" => "Varchar2",
                "NVARCHAR2" => "NVarchar2",
                "CHAR" => "Char",
                "NCHAR" => "NChar",
                "CLOB" => "Clob",
                "NCLOB" => "NClob",
                "BLOB" => "Blob",
                "RAW" => "Raw",
                "LONG" => "Long",
                "LONG RAW" => "LongRaw",
                "DATE" => "Date",
                "TIMESTAMP" => "TimeStamp",
                "TIMESTAMP WITH TIME ZONE" => "TimeStampTZ",
                "TIMESTAMP WITH LOCAL TIME ZONE" => "TimeStampLTZ",
                "INTERVAL DAY TO SECOND" => "IntervalDS",
                "INTERVAL YEAR TO MONTH" => "IntervalYM",
                "BOOLEAN" => "Boolean",
                "JSON" => "Json",
                "XMLTYPE" => "XmlType",
                "ROWID" or "UROWID" => "Varchar2",
                _ => null,
            };
        }

        private static void SetProperty(object target, string name, object value)
        {
            var p = target.GetType().GetProperty(name, BindingFlags.Public | BindingFlags.Instance);
            if (p is not null && p.CanWrite) p.SetValue(target, value);
        }
    }

    /// <summary>Description of a result column as sent to the client.</summary>
    internal sealed record FieldInfo(string Name, string DataTypeName, Type FieldType, bool Stringify, bool Dynamic, string? FieldTypeError)
    {
        /// <summary>SQLite: the column has no declared type, so DataTypeName follows each value's storage class.</summary>
        public bool DataTypeFromValue { get; set; }

        /// <summary>Oracle INTERVAL columns: leading-field precision (days or years), for the client's string form.</summary>
        public int? Precision { get; set; }

        /// <summary>Oracle INTERVAL DAY TO SECOND columns: fractional-second precision.</summary>
        public int? Scale { get; set; }
    }

    /// <summary>A request that the target configuration does not allow (kind = target).</summary>
    internal sealed class TargetNotAllowedException : Exception
    {
        public TargetNotAllowedException(string message) : base(message) { }
    }

    /// <summary>A server limit was exceeded (kind = limit).</summary>
    internal sealed class LimitException : Exception
    {
        public LimitException(string message, int httpStatus = 200) : base(message) => HttpStatus = httpStatus;
        public int HttpStatus { get; }
    }

    /// <summary>The session is unknown, expired or the token does not match (kind = session).</summary>
    internal sealed class SessionException : Exception
    {
        public SessionException() : base("The DbProxy session does not exist or has expired.") { }
    }

    /// <summary>A malformed request (kind = protocol).</summary>
    internal sealed class ProtocolException : Exception
    {
        public ProtocolException(string message) : base(message) { }
    }
}
