// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using System.Data.DbProxy;
using System.Diagnostics;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>Timeouts, cancellation, notices and connection-level behaviour.</summary>
public sealed class BehaviorTests : ConformanceTest
{
    private static string? Sleep(Ctx ctx, int seconds) => ctx.Db.Provider switch
    {
        "sqlserver" => $"WAITFOR DELAY '00:00:{seconds:00}'",
        "postgresql" => $"SELECT pg_sleep({seconds})",
        "mysql" => $"SELECT SLEEP({seconds})",
        // a busy loop: ojdbc's cancel does not interrupt DBMS_SESSION.SLEEP (docs/SERVER-JAVA.md)
        "oracle" => $"DECLARE t TIMESTAMP := SYSTIMESTAMP; BEGIN WHILE SYSTIMESTAMP < t + NUMTODSINTERVAL({seconds}, 'SECOND') LOOP NULL; END LOOP; END;",
        _ => null, // SQLite has no sleep and its CommandTimeout only covers lock waits
    };

    private static object? Ping(Ctx ctx)
    {
        using var c = ctx.Cmd("SELECT 1");
        return c.ExecuteScalar();
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task CommandTimeout(string db) => Compare(db, async ctx =>
    {
        var sql = Sleep(ctx, 5);
        if (sql is null)
        {
            ctx.T.Add("not applicable");
            return;
        }
        using var cmd = ctx.Cmd(sql);
        cmd.CommandTimeout = 1;
        var sw = Stopwatch.StartNew();
        await ctx.T.TryAsync("timeout", async () => await cmd.ExecuteNonQueryAsync());
        ctx.T.Value("timed out within 4s", sw.Elapsed < TimeSpan.FromSeconds(4));
        ctx.T.Value("state after timeout", ctx.Conn.State);
        ctx.T.Try("usable after timeout", () => Ping(ctx));
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task CancelFromAnotherThread(string db) => Compare(db, async ctx =>
    {
        var sql = Sleep(ctx, 5);
        if (sql is null)
        {
            ctx.T.Add("not applicable");
            return;
        }
        using var cmd = ctx.Cmd(sql);
        var sw = Stopwatch.StartNew();
        var canceller = Task.Run(async () =>
        {
            await Task.Delay(1000);
            cmd.Cancel();
        });
        ctx.T.Try("cancel", () => cmd.ExecuteNonQuery());
        await canceller;
        ctx.T.Value("cancelled within 4s", sw.Elapsed < TimeSpan.FromSeconds(4));
        ctx.T.Value("state after cancel", ctx.Conn.State);
        ctx.T.Try("usable after cancel", () => Ping(ctx));
        ctx.T.Do("cancel when idle", () => cmd.Cancel());
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task CancellationToken(string db) => Compare(db, async ctx =>
    {
        var sql = Sleep(ctx, 5);
        if (sql is null)
        {
            ctx.T.Add("not applicable");
            return;
        }
        using var cmd = ctx.Cmd(sql);
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(1));
        var sw = Stopwatch.StartNew();
        await ctx.T.TryAsync("token", async () => await cmd.ExecuteNonQueryAsync(cts.Token));
        ctx.T.Value("cancelled within 4s", sw.Elapsed < TimeSpan.FromSeconds(4));
        ctx.T.Value("state after token", ctx.Conn.State);
        ctx.T.Try("usable after token", () => Ping(ctx));
        using var pre = new CancellationTokenSource();
        pre.Cancel();
        await ctx.T.TryAsync("already cancelled token", async () => await cmd.ExecuteScalarAsync(pre.Token));
    });

    private static void HookNotices(Ctx ctx, List<string> sink)
    {
        switch (ctx.Conn)
        {
            case DbProxyConnection p:
                p.InfoMessage += (_, e) =>
                {
                    foreach (var err in e.Errors)
                    {
                        sink.Add(ctx.Db.Provider switch
                        {
                            "postgresql" => $"{err.SqlState}: {err.Message}",
                            _ => $"{err.Number}/{err.State}/{err.Class}: {err.Message}",
                        });
                    }
                };
                break;
            case Microsoft.Data.SqlClient.SqlConnection s:
                s.InfoMessage += (_, e) =>
                {
                    foreach (Microsoft.Data.SqlClient.SqlError err in e.Errors) sink.Add($"{err.Number}/{err.State}/{err.Class}: {err.Message}");
                };
                break;
            case Npgsql.NpgsqlConnection n:
                n.Notice += (_, e) => sink.Add($"{e.Notice.SqlState}: {e.Notice.MessageText}");
                break;
            case Oracle.ManagedDataAccess.Client.OracleConnection o:
                o.InfoMessage += (_, e) =>
                {
                    foreach (Oracle.ManagedDataAccess.Client.OracleError err in e.Errors) sink.Add($"{err.Number}/0/0: {err.Message}");
                };
                break;
            case MySqlConnector.MySqlConnection m:
                m.InfoMessage += (_, e) =>
                {
                    foreach (var err in e.Errors) sink.Add($"{(int)err.ErrorCode}/0/0: {err.Message}");
                };
                break;
        }
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task Notices(string db) => Compare(db, async ctx =>
    {
        var notices = new List<string>();
        HookNotices(ctx, notices);
        var sql = ctx.Db.Provider switch
        {
            "sqlserver" => "PRINT 'hello'; RAISERROR('warning %d', 10, 3, 7); SELECT 1",
            "postgresql" => "DO $$ BEGIN RAISE NOTICE 'hello %', 42; RAISE WARNING 'careful'; END $$",
            "mysql" => "DROP TABLE IF EXISTS conf_no_such_table_for_notice",
            // Compiles with errors: ORA-24344 "success with compilation error" is a warning, not an error.
            "oracle" => "CREATE OR REPLACE PROCEDURE conf_notice AS BEGIN no_such_procedure; END;",
            _ => "SELECT 1",
        };
        using var cmd = ctx.Cmd(sql);
        await ctx.T.TryAsync("execute", async () => await cmd.ExecuteNonQueryAsync());
        foreach (var n in notices) ctx.T.Add("notice " + n);
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ConnectionLifecycle(string db) => Compare(db, async ctx =>
    {
        await using var conn = ctx.NewConnection();
        var events = new List<string>();
        conn.StateChange += (_, e) => events.Add($"{e.OriginalState}->{e.CurrentState}");
        ctx.T.Value("initial state", conn.State);
        if (ctx.Db.IsSqlite) ctx.T.Add("server version when closed: deviation:sqlite-version-before-open");
        else ctx.T.Try("server version when closed", () => conn.ServerVersion);
        ctx.T.Try("command on closed", () =>
        {
            using var c = conn.CreateCommand();
            c.CommandText = "SELECT 1";
            return c.ExecuteScalar();
        });
        await conn.OpenAsync();
        ctx.T.Value("open state", conn.State);
        ctx.T.Value("server version", conn.ServerVersion);
        ctx.T.Value("database", conn.Database);
        ctx.T.Try("open twice", () => { conn.Open(); return "opened"; });
        ctx.T.Try("change connection string while open", () => { conn.ConnectionString = conn.ConnectionString; return "changed"; });
        await conn.CloseAsync();
        ctx.T.Value("closed state", conn.State);
        ctx.T.Do("close twice", () => conn.Close());
        conn.Open();
        ctx.T.Try("reopen ping", () =>
        {
            using var c = conn.CreateCommand();
            c.CommandText = "SELECT 1";
            return c.ExecuteScalar();
        });
        conn.Dispose();
        ctx.T.Value("disposed state", conn.State);
        ctx.T.Add("events " + string.Join(",", events));
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ChangeDatabase(string db) => Compare(db, async ctx =>
    {
        var other = ctx.Db.Provider switch
        {
            "sqlserver" => "master",
            "postgresql" => "postgres",
            "mysql" => "mysql",
            "oracle" => "FREEPDB1",
            _ => "main",
        };
        await ctx.T.DoAsync("change database", () => ctx.Conn.ChangeDatabaseAsync(other));
        ctx.T.Value("database after change", ctx.Conn.Database);
        ctx.T.Try("ping after change", () => Ping(ctx));
    });
}
