// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections;
using System.Data;
using System.Data.Common;
using System.Globalization;
using System.Numerics;
using System.Text;

namespace DbProxy.Conformance;

/// <summary>
/// A canonical record of everything a scenario observed through ADO.NET. Two traces — one from the
/// native reference driver, one through DbProxy — must be identical line by line.
/// </summary>
public sealed class Trace
{
    public Trace(string provider = "") => Provider = provider;

    /// <summary>Provider family of the database the trace belongs to (selects KnownDeviations).</summary>
    public string Provider { get; }

    public List<string> Lines { get; } = new();

    public void Add(string line) => Lines.Add(line);

    public void Value(string label, object? value) => Add(label + " = " + Canon(value));

    /// <summary>Runs an action and records "ok" or the canonical exception.</summary>
    public void Do(string label, Action action)
    {
        try
        {
            action();
            Add(label + " -> ok");
        }
        catch (Exception ex)
        {
            Add(label + " -> " + CanonException(ex));
        }
    }

    public async Task DoAsync(string label, Func<Task> action)
    {
        try
        {
            await action();
            Add(label + " -> ok");
        }
        catch (Exception ex)
        {
            Add(label + " -> " + CanonException(ex));
        }
    }

    /// <summary>Evaluates and records a value or the exception.</summary>
    public void Try(string label, Func<object?> f)
    {
        try
        {
            Add(label + " = " + Canon(f()));
        }
        catch (Exception ex)
        {
            Add(label + " -> " + CanonException(ex));
        }
    }

    public async Task TryAsync(string label, Func<Task<object?>> f)
    {
        try
        {
            Add(label + " = " + Canon(await f()));
        }
        catch (Exception ex)
        {
            Add(label + " -> " + CanonException(ex));
        }
    }

    // ------------------------------------------------------------------ readers

    public static readonly (string Name, Func<DbDataReader, int, object?> Get)[] Getters =
    {
        ("GetBoolean", (r, i) => r.GetBoolean(i)),
        ("GetByte", (r, i) => r.GetByte(i)),
        ("GetInt16", (r, i) => r.GetInt16(i)),
        ("GetInt32", (r, i) => r.GetInt32(i)),
        ("GetInt64", (r, i) => r.GetInt64(i)),
        ("GetFloat", (r, i) => r.GetFloat(i)),
        ("GetDouble", (r, i) => r.GetDouble(i)),
        ("GetDecimal", (r, i) => r.GetDecimal(i)),
        ("GetString", (r, i) => r.GetString(i)),
        ("GetChar", (r, i) => r.GetChar(i)),
        ("GetDateTime", (r, i) => r.GetDateTime(i)),
        ("GetGuid", (r, i) => r.GetGuid(i)),
        ("GFV<object>", (r, i) => r.GetFieldValue<object>(i)),
        ("GFV<int?>", (r, i) => r.GetFieldValue<int?>(i)),
        ("GFV<long>", (r, i) => r.GetFieldValue<long>(i)),
        ("GFV<string>", (r, i) => r.GetFieldValue<string>(i)),
        ("GFV<decimal>", (r, i) => r.GetFieldValue<decimal>(i)),
        ("GFV<double>", (r, i) => r.GetFieldValue<double>(i)),
        ("GFV<DateTime>", (r, i) => r.GetFieldValue<DateTime>(i)),
        ("GFV<DateTimeOffset>", (r, i) => r.GetFieldValue<DateTimeOffset>(i)),
        ("GFV<DateOnly>", (r, i) => r.GetFieldValue<DateOnly>(i)),
        ("GFV<TimeOnly>", (r, i) => r.GetFieldValue<TimeOnly>(i)),
        ("GFV<TimeSpan>", (r, i) => r.GetFieldValue<TimeSpan>(i)),
        ("GFV<byte[]>", (r, i) => r.GetFieldValue<byte[]>(i)),
        ("GFV<Guid>", (r, i) => r.GetFieldValue<Guid>(i)),
        ("GFV<BigInteger>", (r, i) => r.GetFieldValue<BigInteger>(i)),
    };

    /// <summary>Records every result set of a reader: metadata, every value, optionally every typed getter.</summary>
    public void Reader(string label, DbDataReader reader, bool getters = false, bool schemaTable = false)
    {
        var rs = 0;
        do
        {
            int fieldCount;
            try
            {
                fieldCount = reader.FieldCount;
            }
            catch (Exception ex)
            {
                Add($"{label} result {rs}: FieldCount -> {CanonException(ex)}");
                break;
            }
            Add($"{label} result {rs}: fields={fieldCount} visible={reader.VisibleFieldCount} hasRows={reader.HasRows}");
            for (var i = 0; i < fieldCount; i++)
            {
                var c = i;
                Try($"{label} result {rs} col {i} name", () => reader.GetName(c));
                Try($"{label} result {rs} col {i} type", () => reader.GetFieldType(c));
                Try($"{label} result {rs} col {i} dtn", () => reader.GetDataTypeName(c));
            }
            if (schemaTable) Try($"{label} result {rs} schema", () => reader.GetSchemaTable());
            var row = 0;
            while (reader.Read())
            {
                for (var i = 0; i < fieldCount; i++)
                {
                    var c = i;
                    Try($"{label} r{rs}.{row}.{i}", () => reader.GetValue(c));
                    Try($"{label} r{rs}.{row}.{i} isnull", () => reader.IsDBNull(c));
                    Try($"{label} r{rs}.{row}.{i} type", () => reader.GetFieldType(c));
                    if (getters)
                    {
                        string dtn;
                        try { dtn = reader.GetDataTypeName(c); } catch (Exception) { dtn = string.Empty; }
                        foreach (var (name, get) in Getters)
                        {
                            if (KnownDeviations.Find(Provider, dtn, name) is { } deviation)
                            {
                                Add($"{label} r{rs}.{row}.{i} {name} : deviation:{deviation.Id}");
                                continue;
                            }
                            Try($"{label} r{rs}.{row}.{i} {name}", () => get(reader, c));
                        }
                    }
                }
                row++;
            }
            Add($"{label} result {rs}: rows={row}");
            rs++;
        } while (reader.NextResult());
        Add($"{label} results={rs}");
    }

    public async Task ReaderAsync(string label, DbDataReader reader)
    {
        var rs = 0;
        do
        {
            Add($"{label} result {rs}: fields={reader.FieldCount} hasRows={reader.HasRows}");
            var row = 0;
            while (await reader.ReadAsync())
            {
                for (var i = 0; i < reader.FieldCount; i++)
                {
                    var c = i;
                    Try($"{label} r{rs}.{row}.{i}", () => reader.GetValue(c));
                }
                row++;
            }
            Add($"{label} result {rs}: rows={row}");
            rs++;
        } while (await reader.NextResultAsync());
        Add($"{label} results={rs}");
    }

    // ------------------------------------------------------------------ canonical forms

    private static readonly bool s_printStacks = System.Environment.GetEnvironmentVariable("DBPROXY_TRACE_STACKS") == "1";

    public static string CanonException(Exception ex)
    {
        if (s_printStacks) Console.Error.WriteLine("TRACE EXCEPTION: " + ex);
        while (ex is AggregateException { InnerException: not null } ae) ex = ae.InnerException!;
        if (ex is DbException db)
        {
            var number = NumberOf(db);
            return $"DbException code={db.ErrorCode} sqlstate={db.SqlState ?? "-"} number={number} transient={db.IsTransient} msg={Escape(db.Message)}";
        }
        if (ex is OperationCanceledException) return "OperationCanceledException";
        return ex.GetType().FullName ?? ex.GetType().Name;
    }

    private static string NumberOf(DbException ex)
    {
        foreach (var name in new[] { "Number", "SqliteErrorCode" })
        {
            var p = ex.GetType().GetProperty(name);
            if (p?.GetValue(ex) is int n) return n.ToString(CultureInfo.InvariantCulture);
        }
        return "0";
    }

    public static string Canon(object? value)
    {
        switch (value)
        {
            case null: return "null";
            case DBNull: return "DBNull";
            case string s: return "String:" + Escape(s);
            case bool b: return "Boolean:" + b;
            case decimal d: return "Decimal:" + d.ToString(CultureInfo.InvariantCulture);
            case double d: return "Double:" + d.ToString("R", CultureInfo.InvariantCulture) + "/" + BitConverter.DoubleToInt64Bits(d).ToString("X16");
            case float f: return "Single:" + f.ToString("R", CultureInfo.InvariantCulture) + "/" + BitConverter.SingleToInt32Bits(f).ToString("X8");
            case DateTime dt: return "DateTime:" + dt.Ticks + "/" + dt.Kind;
            case DateTimeOffset dto: return "DateTimeOffset:" + dto.Ticks + "/" + dto.Offset;
            case TimeSpan ts: return "TimeSpan:" + ts.Ticks;
            case DateOnly d: return "DateOnly:" + d.DayNumber;
            case TimeOnly t: return "TimeOnly:" + t.Ticks;
            case byte[] bytes: return "Byte[]:" + Convert.ToHexString(bytes);
            case Guid g: return "Guid:" + g;
            case char c: return "Char:" + (int)c;
            case Type t: return "Type:" + t.FullName;
            case BigInteger bi: return "BigInteger:" + bi.ToString(CultureInfo.InvariantCulture);
            case DataTable table: return CanonTable(table);
            case Array a:
            {
                var sb = new StringBuilder();
                sb.Append(a.GetType().FullName).Append('{');
                var first = true;
                foreach (var e in a)
                {
                    if (!first) sb.Append(',');
                    sb.Append(Canon(e));
                    first = false;
                }
                return sb.Append('}').ToString();
            }
            case IFormattable f: return value.GetType().FullName + ":" + f.ToString(null, CultureInfo.InvariantCulture);
            default: return value.GetType().FullName + ":" + Escape(Convert.ToString(value, CultureInfo.InvariantCulture) ?? string.Empty);
        }
    }

    /// <summary>
    /// Schema tables can hold values of driver-specific CLR types (Npgsql's PostgresType…); DbProxy carries those
    /// as their string form in object-typed columns (deviation "schema-provider-types"). Such columns are
    /// compared by their string form.
    /// </summary>
    private static bool IsOpaque(Type t) => t == typeof(object) || !(t.FullName ?? "").StartsWith("System.", StringComparison.Ordinal);

    public static string CanonTable(DataTable table)
    {
        var sb = new StringBuilder();
        sb.Append("Table '").Append(table.TableName).Append("' columns=[");
        foreach (DataColumn c in table.Columns) sb.Append(c.ColumnName).Append(':').Append(IsOpaque(c.DataType) ? "opaque" : c.DataType.FullName).Append(';');
        sb.Append("] rows=").Append(table.Rows.Count);
        foreach (DataRow row in table.Rows)
        {
            sb.Append("\n    {");
            for (var i = 0; i < table.Columns.Count; i++)
            {
                if (i > 0) sb.Append(" | ");
                var v = row[i];
                var canon = IsOpaque(table.Columns[i].DataType) && v is not DBNull and not Type
                    ? "Opaque:" + Escape(Convert.ToString(v, CultureInfo.InvariantCulture) ?? string.Empty)
                    : Canon(v);
                sb.Append(table.Columns[i].ColumnName).Append('=').Append(canon);
            }
            sb.Append('}');
        }
        return sb.ToString();
    }

    public static string Escape(string s)
    {
        var sb = new StringBuilder(s.Length + 2);
        sb.Append('"');
        foreach (var ch in s)
        {
            switch (ch)
            {
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                default:
                    if (ch < 0x20 || char.IsSurrogate(ch)) sb.Append("\\u").Append(((int)ch).ToString("X4"));
                    else sb.Append(ch);
                    break;
            }
        }
        return sb.Append('"').ToString();
    }
}
