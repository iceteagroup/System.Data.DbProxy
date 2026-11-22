// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Text.RegularExpressions;

namespace DbProxy.Conformance;

/// <summary>
/// Documented, intentional differences between a reference driver and DbProxy. Each entry is listed in
/// docs/PROTOCOL.md section 11 with its reason. A trace records "deviation:<id>" instead of the outcome, for
/// the native and the proxy run alike, so the rest of the comparison stays exact.
/// </summary>
public static class KnownDeviations
{
    public sealed record Deviation(string Id, string Provider, Regex DataTypeName, string Getter, string Reason);

    public static readonly Deviation[] All =
    {
        new("pg-array-bytes", "postgresql", new Regex(@"\[\]$"), "GFV<byte[]>",
            "Npgsql returns the raw PostgreSQL binary encoding of an array when it is read as byte[]; DbProxy carries arrays as typed values, so this read throws InvalidCastException."),
        new("pg-date-raw-int", "postgresql", new Regex("^date$"), "GetInt32",
            "Npgsql reads a date as its raw day number since 2000-01-01 with GetInt32. DbProxy computes it from the DateOnly value, which is the same except at DateOnly.MinValue, where a real 0001-01-01 and -infinity cannot be told apart (both arrive as MinValue; DbProxy answers int.MinValue as for -infinity)."),
        new("pg-date-raw-int-fv", "postgresql", new Regex("^date$"), "GFV<int?>", "See pg-date-raw-int."),
        new("pg-timestamp-raw-long", "postgresql", new Regex("^timestamp with"), "GetInt64",
            "As pg-date-raw-int for timestamp/timestamptz read with GetInt64 (raw microseconds since 2000-01-01): 0001-01-01 00:00 and -infinity both arrive as DateTime.MinValue."),
        new("pg-timestamp-raw-long-fv", "postgresql", new Regex("^timestamp with"), "GFV<long>", "See pg-timestamp-raw-long."),
    };

    public static Deviation? Find(string provider, string dataTypeName, string getter)
    {
        foreach (var d in All)
        {
            if (d.Provider == provider && d.Getter == getter && d.DataTypeName.IsMatch(dataTypeName)) return d;
        }
        return null;
    }
}
