// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.Common;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>DbBatch (.NET 6+): supported by SqlClient, Npgsql and MySqlConnector, not by Microsoft.Data.Sqlite.</summary>
public sealed class BatchTests : ConformanceTest
{
    private static DbBatchCommand Command(DbBatch batch, string sql, params (string Name, object Value)[] parameters)
    {
        var c = batch.CreateBatchCommand();
        c.CommandText = sql;
        foreach (var (name, value) in parameters)
        {
            var p = c.CreateParameter();
            p.ParameterName = name;
            p.Value = value;
            c.Parameters.Add(p);
        }
        batch.BatchCommands.Add(c);
        return c;
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public async Task Batches(string db)
    {
        // 'batch' is an optional protocol capability: a server that does not offer it is skipped, not failed.
        var d = await RequireAsync(db);
        await using (var native = d.CreateNative())
        await using (var proxy = d.CreateProxy())
        {
            await native.OpenAsync();
            await proxy.OpenAsync();
            if (native.CanCreateBatch && !proxy.CanCreateBatch)
                Assert.Skip($"{db}: the server under test does not offer the optional 'batch' capability (PROTOCOL.md §6.15).");
        }
        await BatchScenario(db);
    }

    private static Task BatchScenario(string db) => Compare(db, async ctx =>
    {
        ctx.T.Value("CanCreateBatch", ctx.Conn.CanCreateBatch);
        if (!ctx.Conn.CanCreateBatch) return;
        ctx.ExecQuiet(ctx.DropTable("conf_batch"));
        ctx.Exec(ctx.Db.IsSqlServer || ctx.Db.IsOracle
            ? "CREATE TABLE conf_batch (id int CONSTRAINT pk_conf_batch PRIMARY KEY, v varchar(20))"
            : "CREATE TABLE conf_batch (id int PRIMARY KEY, v varchar(20))");

        await using (var batch = ctx.Conn.CreateBatch())
        {
            var a = Command(batch, "INSERT INTO conf_batch (id, v) VALUES (@id, @v)", ("@id", 1), ("@v", "one"));
            var b = Command(batch, "INSERT INTO conf_batch (id, v) VALUES (@id, @v)", ("@id", 2), ("@v", "two"));
            var c = Command(batch, "UPDATE conf_batch SET v = 'x' WHERE id <= 2");
            var d = Command(batch, "DELETE FROM conf_batch WHERE id = 99");
            await ctx.T.TryAsync("nonquery", async () => await batch.ExecuteNonQueryAsync());
            ctx.T.Add($"records {a.RecordsAffected} {b.RecordsAffected} {c.RecordsAffected} {d.RecordsAffected}");
        }

        await using (var batch = ctx.Conn.CreateBatch())
        {
            var a = Command(batch, "SELECT id, v FROM conf_batch ORDER BY id");
            var b = Command(batch, "INSERT INTO conf_batch (id, v) VALUES (3, 'three')");
            var c = Command(batch, "SELECT count(*) AS n FROM conf_batch");
            await ctx.T.DoAsync("reader", async () =>
            {
                await using var r = await batch.ExecuteReaderAsync();
                ctx.T.Reader("batch reader", r);
            });
            ctx.T.Add($"records after reader {a.RecordsAffected} {b.RecordsAffected} {c.RecordsAffected}");
        }

        await using (var batch = ctx.Conn.CreateBatch())
        {
            Command(batch, "SELECT count(*) FROM conf_batch");
            Command(batch, "SELECT 42");
            await ctx.T.TryAsync("scalar", () => batch.ExecuteScalarAsync());
        }

        await using (var batch = ctx.Conn.CreateBatch())
        {
            var a = Command(batch, "INSERT INTO conf_batch (id, v) VALUES (10, 'ten')");
            var b = Command(batch, "INSERT INTO conf_batch (id, v) VALUES (10, 'again')");
            var c = Command(batch, "INSERT INTO conf_batch (id, v) VALUES (11, 'eleven')");
            await ctx.T.TryAsync("failing batch", async () => await batch.ExecuteNonQueryAsync());
            ctx.T.Add($"records after failure {a.RecordsAffected} {b.RecordsAffected} {c.RecordsAffected}");
        }
        using (var count = ctx.Cmd("SELECT count(*) FROM conf_batch")) ctx.T.Try("rows", () => count.ExecuteScalar());

        await using (var tx = await ctx.Conn.BeginTransactionAsync())
        await using (var batch = ctx.Conn.CreateBatch())
        {
            batch.Transaction = tx;
            Command(batch, "DELETE FROM conf_batch");
            await ctx.T.TryAsync("batch in transaction", async () => await batch.ExecuteNonQueryAsync());
            await tx.RollbackAsync();
        }
        using (var count = ctx.Cmd("SELECT count(*) FROM conf_batch")) ctx.T.Try("rows after rollback", () => count.ExecuteScalar());
    }, "Batches");
}
