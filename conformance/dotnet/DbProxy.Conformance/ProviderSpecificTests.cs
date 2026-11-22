// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using Xunit;

namespace DbProxy.Conformance;

/// <summary>Behaviour that exists for one database family only.</summary>
public sealed class ProviderSpecificTests : ConformanceTest
{
    [Theory]
    [InlineData("sqlite")]
    public Task SqliteDynamicTypeNames(string db) => Compare(db, async ctx =>
    {
        // Columns without a declared type report the storage class of the current value.
        using var cmd = ctx.Cmd("SELECT x, y FROM (SELECT 1 AS x, 1.5 AS y UNION ALL SELECT 'a', NULL UNION ALL SELECT NULL, x'00' UNION ALL SELECT 2.5, 7)");
        using var r = await cmd.ExecuteReaderAsync();
        ctx.T.Add($"before {r.GetDataTypeName(0)}/{r.GetDataTypeName(1)} {r.GetFieldType(0)}/{r.GetFieldType(1)}");
        while (r.Read()) ctx.T.Add($"row {r.GetDataTypeName(0)}/{r.GetDataTypeName(1)} {r.GetFieldType(0)}/{r.GetFieldType(1)}");
        ctx.T.Add($"after {r.GetDataTypeName(0)}/{r.GetDataTypeName(1)}");
        ctx.ExecQuiet(ctx.DropTable("conf_decl"));
        ctx.Exec("CREATE TABLE conf_decl (a INTEGER, b TEXT, c BLOB)");
        ctx.Exec("INSERT INTO conf_decl VALUES ('text in integer', 5, NULL)");
        using var cmd2 = ctx.Cmd("SELECT a, b, c, a || '' AS e FROM conf_decl");
        using var r2 = await cmd2.ExecuteReaderAsync();
        while (r2.Read()) ctx.T.Add($"declared {r2.GetDataTypeName(0)}/{r2.GetDataTypeName(1)}/{r2.GetDataTypeName(2)}/{r2.GetDataTypeName(3)}");
    });
}
