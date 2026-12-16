// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using System.Data.DbProxy;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>
/// Numbered requests (optional capability 'replay', PROTOCOL.md §5.4): a request lost in the network is resent and
/// runs exactly once. There is nothing to compare with a native driver here; the tests check DbProxy's own guarantee.
/// </summary>
public sealed class ResilienceTests : ConformanceTest
{
    private static async Task<(Db Db, DbProxyConnection Conn)> OpenAsync(string name, string? extra = null)
    {
        var db = await RequireAsync(name);
        var conn = (DbProxyConnection)db.CreateProxy(extra);
        await conn.OpenAsync();
        if (!conn.ServerCapabilities.Contains("replay"))
        {
            await conn.DisposeAsync();
            Assert.Skip($"{name}: the server under test does not offer the optional 'replay' capability (PROTOCOL.md §5.4).");
        }
        return (db, conn);
    }

    private static DbCommand Cmd(DbConnection c, string sql)
    {
        var cmd = c.CreateCommand();
        cmd.CommandText = sql;
        return cmd;
    }

    private static string Drop(Db db, string table) => Ctx.DropTableSql(db, table);

    private static async Task<long> CountAsync(DbConnection c, string table)
    {
        await using var cmd = Cmd(c, $"SELECT COUNT(*) FROM {table}");
        return Convert.ToInt64(await cmd.ExecuteScalarAsync());
    }

    private static async Task ResetTableAsync(Db db, DbConnection c, string table)
    {
        await using (var d = Cmd(c, Drop(db, table))) await d.ExecuteNonQueryAsync();
        // No primary key: a statement that ran twice would leave two rows instead of failing.
        await using var cr = Cmd(c, $"CREATE TABLE {table} (id int)");
        await cr.ExecuteNonQueryAsync();
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public async Task LostRequestsAndResponsesRunExactlyOnce(string name)
    {
        var (db, conn) = await OpenAsync(name);
        await using var _ = conn;
        const string table = "conf_replay";
        await ResetTableAsync(db, conn, table);

        foreach (var fault in new[] { Fault.DropRequest, Fault.DropResponse, Fault.BadGateway })
        {
            // asynchronous API
            using (var plan = FaultPlan.Inject("execute", fault))
            {
                await using var cmd = Cmd(conn, $"INSERT INTO {table} (id) VALUES (1)");
                Assert.Equal(1, await cmd.ExecuteNonQueryAsync());
                Assert.Equal(1, plan.Applied);
                Assert.Equal(2, plan.Seen);
            }
            // synchronous API
            using (var plan = FaultPlan.Inject("execute", fault))
            {
                using var cmd = Cmd(conn, $"INSERT INTO {table} (id) VALUES (2)");
                Assert.Equal(1, cmd.ExecuteNonQuery());
                Assert.Equal(2, plan.Seen);
            }
        }
        Assert.Equal(6, await CountAsync(conn, table));

        // Scalars and readers are answered from the replay cache with the same result.
        using (FaultPlan.Inject("execute", Fault.DropResponse))
        {
            await using var cmd = Cmd(conn, $"SELECT COUNT(*) FROM {table} WHERE id = 2");
            Assert.Equal(3L, Convert.ToInt64(await cmd.ExecuteScalarAsync()));
        }
        await using (var d = Cmd(conn, Drop(db, table))) await d.ExecuteNonQueryAsync();
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public async Task AResendWaitsForTheOriginalStillRunning(string name)
    {
        var (db, conn) = await OpenAsync(name);
        await using var _ = conn;
        if (db.IsSqlite) Assert.Skip("sqlite: no sleep function to keep a statement running.");
        const string table = "conf_replay_slow";
        await ResetTableAsync(db, conn, table);

        var slowInsert = db.Provider switch
        {
            "postgresql" => $"INSERT INTO {table} (id) SELECT 1 FROM pg_sleep(1)",
            "sqlserver" => $"WAITFOR DELAY '00:00:01'; INSERT INTO {table} (id) VALUES (1)",
            "oracle" => $"INSERT /*+ WITH_PLSQL */ INTO {table} (id) WITH FUNCTION conf_wait RETURN NUMBER IS BEGIN DBMS_SESSION.SLEEP(1); RETURN 1; END; SELECT conf_wait() FROM DUAL",
            _ => $"INSERT INTO {table} (id) SELECT 1 + SLEEP(1)",
        };
        using (var plan = FaultPlan.Inject("execute", Fault.AbandonAfterDelay, delayMs: 150))
        {
            await using var cmd = Cmd(conn, slowInsert);
            Assert.Equal(1, await cmd.ExecuteNonQueryAsync());
            Assert.Equal(2, plan.Seen);
        }
        Assert.Equal(1, await CountAsync(conn, table));
        await using (var d = Cmd(conn, Drop(db, table))) await d.ExecuteNonQueryAsync();
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public async Task ReadersSurviveLostFetches(string name)
    {
        var (db, conn) = await OpenAsync(name, "Fetch Size=7;Max Fetch Size=7");
        await using var _ = conn;
        var sql = db.Provider switch
        {
            "postgresql" => "SELECT g FROM generate_series(1, 200) g ORDER BY g",
            "sqlserver" => "SELECT TOP (200) ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) FROM sys.all_objects a CROSS JOIN sys.all_objects b",
            "oracle" => "SELECT level FROM DUAL CONNECT BY level <= 200 ORDER BY 1",
            _ => "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 200) SELECT i FROM n ORDER BY i",
        };
        foreach (var fault in new[] { Fault.DropRequest, Fault.DropResponse })
        {
            using var plan = FaultPlan.Inject("fetch", fault, count: 3);
            await using var cmd = Cmd(conn, sql);
            await using var reader = await cmd.ExecuteReaderAsync();
            var expected = 1L;
            while (await reader.ReadAsync()) Assert.Equal(expected++, Convert.ToInt64(reader.GetValue(0)));
            Assert.Equal(201L, expected);
            Assert.Equal(3, plan.Applied);
        }
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public async Task TransactionsAndOpenSurviveLostResponses(string name)
    {
        var db = await RequireAsync(name);
        // A lost open response: the resent open (same nonce) returns the same session.
        DbProxyConnection conn;
        using (var plan = FaultPlan.Inject("open", Fault.DropResponse))
        {
            conn = (DbProxyConnection)db.CreateProxy();
            await conn.OpenAsync();
            Assert.Equal(ConnectionState.Open, conn.State);
            if (!conn.ServerCapabilities.Contains("replay"))
            {
                await conn.DisposeAsync();
                Assert.Skip($"{name}: the server under test does not offer the optional 'replay' capability (PROTOCOL.md §5.4).");
            }
            Assert.Equal(2, plan.Seen);
        }
        await using var _ = conn;
        const string table = "conf_replay_tx";
        await ResetTableAsync(db, conn, table);

        await using (var tx = await conn.BeginTransactionAsync())
        {
            await using (var cmd = Cmd(conn, $"INSERT INTO {table} (id) VALUES (1)"))
            {
                cmd.Transaction = tx;
                using (FaultPlan.Inject("execute", Fault.DropResponse)) await cmd.ExecuteNonQueryAsync();
            }
            using (var plan = FaultPlan.Inject("commit", Fault.DropResponse))
            {
                await tx.CommitAsync();
                Assert.Equal(2, plan.Seen);
            }
        }
        Assert.Equal(1, await CountAsync(conn, table));

        using (FaultPlan.Inject("begin", Fault.DropResponse))
        await using (var tx = await conn.BeginTransactionAsync())
        {
            await using (var cmd = Cmd(conn, $"INSERT INTO {table} (id) VALUES (2)"))
            {
                cmd.Transaction = tx;
                await cmd.ExecuteNonQueryAsync();
            }
            using (FaultPlan.Inject("rollback", Fault.DropResponse)) await tx.RollbackAsync();
        }
        Assert.Equal(1, await CountAsync(conn, table));
        await using (var d = Cmd(conn, Drop(db, table))) await d.ExecuteNonQueryAsync();
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public async Task WithoutARetryWindowALostResponseBreaksTheConnection(string name)
    {
        // As with a native driver after a network failure: the outcome is unknown, the connection must be reopened.
        var (_, conn) = await OpenAsync(name, "Retry Window=0");
        await using var __ = conn;
        using (var plan = FaultPlan.Inject("execute", Fault.DropResponse))
        {
            await using var cmd = Cmd(conn, "SELECT 1");
            var ex = await Assert.ThrowsAsync<DbProxyException>(() => cmd.ExecuteScalarAsync());
            Assert.Equal("transport", ex.Kind);
            Assert.Equal(1, plan.Seen);
        }
        await using (var cmd = Cmd(conn, "SELECT 2"))
            Assert.Equal("session", (await Assert.ThrowsAsync<DbProxyException>(() => cmd.ExecuteScalarAsync())).Kind);
        await conn.CloseAsync();
        await conn.OpenAsync();
        await using (var cmd = Cmd(conn, "SELECT 3"))
            Assert.Equal(3L, Convert.ToInt64(await cmd.ExecuteScalarAsync()));
    }
}
