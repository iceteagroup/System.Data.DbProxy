// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.Common;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>
/// Readers that span many blocks of rows, with the client requesting blocks ahead (Prefetch) — errors part-way through,
/// results left early, readers closed early. Small blocks (10 rows) make every scenario cross many block boundaries.
/// </summary>
public sealed class StreamingTests : ConformanceTest
{
    private const string SmallBlocks = "Fetch Size=10;Max Fetch Size=10";

    private static string Numbers(Ctx ctx, int count) => ctx.Sql(
        sqlite: $"WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < {count}) SELECT i FROM n",
        postgresql: $"SELECT g AS i FROM generate_series(1, {count}) g",
        sqlserver: $"SELECT TOP ({count}) CAST(ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) AS int) AS i FROM sys.all_objects a CROSS JOIN sys.all_objects b",
        mysql: $"WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < {count}) SELECT i FROM n",
        oracle: $"SELECT level AS i FROM DUAL CONNECT BY level <= {count}");

    /// <summary>Rows 1..100 whose second column fails at row 50.</summary>
    private static string FailingAt50(Ctx ctx) => ctx.Sql(
        sqlite: "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 100) " +
                "SELECT i, CASE WHEN i = 50 THEN abs(-9223372036854775807 - 1) ELSE i END FROM n",
        postgresql: "SELECT g, 10 / (50 - g) FROM generate_series(1, 100) g",
        sqlserver: "SELECT n, 10 / (50 - n) FROM (SELECT TOP (100) CAST(ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) AS int) AS n FROM sys.all_objects a CROSS JOIN sys.all_objects b) t",
        mysql: "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 100) " +
               "SELECT i, (SELECT 1 FROM (SELECT 1 AS x UNION ALL SELECT 2) y WHERE n.i = 50) FROM n",
        oracle: "SELECT level AS i, TRUNC(10 / (50 - level)) FROM DUAL CONNECT BY level <= 100");

    private static async Task ReadUntilErrorAsync(Ctx ctx, DbConnection conn, string label, bool async)
    {
        await using var cmd = conn.CreateCommand();
        cmd.CommandText = FailingAt50(ctx);
        var rows = 0;
        long sum = 0;
        try
        {
            await using var reader = async ? await cmd.ExecuteReaderAsync() : cmd.ExecuteReader();
            try
            {
                while (async ? await reader.ReadAsync() : reader.Read())
                {
                    rows++;
                    sum += Convert.ToInt64(reader.GetValue(0));
                    _ = reader.GetValue(1);
                }
                ctx.T.Add($"{label}: completed after {rows} rows, sum {sum}");
            }
            catch (Exception ex)
            {
                ctx.T.Add($"{label}: after {rows} rows, sum {sum}: {Trace.CanonException(ex)}");
                ctx.T.Try($"{label}: Read after the error", () => reader.Read());
            }
        }
        catch (Exception ex)
        {
            ctx.T.Add($"{label}: execute -> {Trace.CanonException(ex)} (after {rows} rows)");
        }
        await using var check = conn.CreateCommand();
        check.CommandText = "SELECT 7";
        ctx.T.Try($"{label}: connection usable", () => Convert.ToInt32(check.ExecuteScalar()));
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ErrorPartWayThroughManyBlocks(string db) => Compare(db, async ctx =>
    {
        await using var conn = ctx.NewConnection(SmallBlocks);
        await conn.OpenAsync();
        await ReadUntilErrorAsync(ctx, conn, "sync", async: false);
        await ReadUntilErrorAsync(ctx, conn, "async", async: true);
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ResultsLeftPartWayThrough(string db) => Compare(db, async ctx =>
    {
        await using var conn = ctx.NewConnection(SmallBlocks);
        await conn.OpenAsync();
        foreach (var async in new[] { false, true })
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = ctx.Script(Numbers(ctx, 200), ctx.Sql(
                sqlite: "SELECT 'a' UNION ALL SELECT 'b' UNION ALL SELECT 'c'",
                postgresql: "SELECT unnest(ARRAY['a','b','c'])",
                sqlserver: "SELECT v FROM (VALUES ('a'), ('b'), ('c')) t(v)",
                mysql: "SELECT 'a' UNION ALL SELECT 'b' UNION ALL SELECT 'c'",
                oracle: "SELECT 'a' FROM DUAL UNION ALL SELECT 'b' FROM DUAL UNION ALL SELECT 'c' FROM DUAL"), Numbers(ctx, 150));
            await using var reader = async ? await cmd.ExecuteReaderAsync() : cmd.ExecuteReader();
            var label = async ? "async" : "sync";
            var read = new List<string>();
            for (var i = 0; i < 37 && (async ? await reader.ReadAsync() : reader.Read()); i++) read.Add(Convert.ToString(reader.GetValue(0))!);
            ctx.T.Add($"{label}: first result, read {read.Count}: {read.First()}..{read.Last()}");
            ctx.T.Value($"{label}: NextResult", async ? await reader.NextResultAsync() : reader.NextResult());
            read.Clear();
            while (async ? await reader.ReadAsync() : reader.Read()) read.Add(Convert.ToString(reader.GetValue(0))!);
            ctx.T.Add($"{label}: second result: {string.Join(",", read)}");
            ctx.T.Value($"{label}: NextResult", async ? await reader.NextResultAsync() : reader.NextResult());
            read.Clear();
            for (var i = 0; i < 95 && (async ? await reader.ReadAsync() : reader.Read()); i++) read.Add(Convert.ToString(reader.GetValue(0))!);
            ctx.T.Add($"{label}: third result, read {read.Count}: {read.First()}..{read.Last()}");
            ctx.T.Value($"{label}: NextResult", async ? await reader.NextResultAsync() : reader.NextResult());
            ctx.T.Value($"{label}: RecordsAffected", reader.RecordsAffected);
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ReadersClosedEarlyAndErrorsInSkippedRows(string db) => Compare(db, async ctx =>
    {
        await using var conn = ctx.NewConnection(SmallBlocks);
        await conn.OpenAsync();
        foreach (var async in new[] { false, true })
        {
            var label = async ? "async" : "sync";
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = Numbers(ctx, 500);
                var reader = async ? await cmd.ExecuteReaderAsync() : cmd.ExecuteReader();
                var n = 0;
                while (n < 23 && (async ? await reader.ReadAsync() : reader.Read())) n++;
                await ctx.T.DoAsync($"{label}: close after {n} of 500", async () => { if (async) await reader.DisposeAsync(); else reader.Dispose(); });
                ctx.T.Value($"{label}: RecordsAffected", reader.RecordsAffected);
            }
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = "SELECT 8";
                ctx.T.Try($"{label}: connection usable", () => Convert.ToInt32(cmd.ExecuteScalar()));
            }
            // The error lies in rows the application skips with NextResult: beyond the rows the client holds (30), in
            // a block requested ahead (38: rows 41-50 are on their way), in the block being read (45).
            foreach (var stopAt in new[] { 30, 38, 45 })
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = ctx.Script(FailingAt50(ctx), "SELECT 9");
                await ctx.T.DoAsync($"{label}: skip rows containing an error", async () =>
                {
                    await using var reader = async ? await cmd.ExecuteReaderAsync() : cmd.ExecuteReader();
                    var read = 0;
                    while (read < stopAt && (async ? await reader.ReadAsync() : reader.Read())) read++;
                    ctx.T.Add($"{label}: read {read}");
                    await ctx.T.TryAsync($"{label}: NextResult", async () => async ? await reader.NextResultAsync() : reader.NextResult());
                    await ctx.T.TryAsync($"{label}: Read", async () => async ? await reader.ReadAsync() : reader.Read());
                    await ctx.T.TryAsync($"{label}: NextResult again", async () => async ? await reader.NextResultAsync() : reader.NextResult());
                    await ctx.T.TryAsync($"{label}: Read again", async () => async ? await reader.ReadAsync() : reader.Read());
                });
            }
            // ... and in rows a closed reader leaves unread.
            foreach (var stopAt in new[] { 30, 38, 45 })
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = FailingAt50(ctx);
                var reader = async ? await cmd.ExecuteReaderAsync() : cmd.ExecuteReader();
                var read = 0;
                try
                {
                    while (read < stopAt && (async ? await reader.ReadAsync() : reader.Read())) read++;
                }
                catch (Exception ex)
                {
                    // Oracle returns rows in batches and reports the error with the batch before it.
                    ctx.T.Add($"{label}: Read failed after {read} rows: {Trace.CanonException(ex)}");
                }
                await ctx.T.DoAsync($"{label}: close after {read} rows, error at 50", async () => { if (async) await reader.DisposeAsync(); else reader.Dispose(); });
            }
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = "SELECT 10";
                ctx.T.Try($"{label}: connection usable after", () => Convert.ToInt32(cmd.ExecuteScalar()));
            }
        }
    });

    /// <summary>
    /// A command whose later statement writes, left with its first result half read: what does closing the reader, or
    /// the whole connection, do to the statements that have not run yet? (The drivers differ.)
    /// </summary>
    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ConnectionClosedWithAReaderOpen(string db) => Compare(db, async ctx =>
    {
        ctx.ExecQuiet(ctx.DropTable("conf_close_open"));
        ctx.Exec("CREATE TABLE conf_close_open (id int)");
        long Count()
        {
            using var c = ctx.Cmd("SELECT COUNT(*) FROM conf_close_open");
            return Convert.ToInt64(c.ExecuteScalar());
        }
        var variants = new List<(string Name, string Sql, bool CloseConnection)>
        {
            ("connection closed", ctx.Script(Numbers(ctx, 20000), "INSERT INTO conf_close_open (id) VALUES (1)"), true),
            ("reader disposed", ctx.Script(Numbers(ctx, 20000), "INSERT INTO conf_close_open (id) VALUES (1)"), false),
        };
        if (ctx.Db.IsPostgres)
        {
            variants.Add(("connection closed, INSERT RETURNING", "INSERT INTO conf_close_open (id) SELECT g FROM generate_series(1, 20000) g RETURNING id", true));
            variants.Add(("reader disposed, INSERT RETURNING", "INSERT INTO conf_close_open (id) SELECT g FROM generate_series(1, 20000) g RETURNING id", false));
        }
        foreach (var (name, sql, closeConnection) in variants)
        {
            ctx.Exec("DELETE FROM conf_close_open");
            await using var conn = ctx.NewConnection(SmallBlocks);
            await conn.OpenAsync();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = sql;
            var reader = await cmd.ExecuteReaderAsync();
            var n = 0;
            while (n < 10 && await reader.ReadAsync()) n++;
            await ctx.T.DoAsync($"{name} after {n} rows", async () =>
            {
                if (closeConnection) await conn.CloseAsync();
                else await reader.DisposeAsync();
            });
            if (!closeConnection) await conn.CloseAsync();
            ctx.T.Try($"{name}: rows in the table afterwards", () => Count());
        }
    });
}
