// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>Transactions, isolation levels, savepoints and the drivers' own rules around them.</summary>
public sealed class TransactionTests : ConformanceTest
{
    private static void CreateTable(Ctx ctx)
    {
        ctx.ExecQuiet(ctx.DropTable("conf_tx"));
        ctx.Exec(ctx.Sql(
            sqlite: "CREATE TABLE conf_tx (id INTEGER PRIMARY KEY, v TEXT)",
            postgresql: "CREATE TABLE conf_tx (id int PRIMARY KEY, v text)",
            sqlserver: "CREATE TABLE conf_tx (id int PRIMARY KEY, v nvarchar(20))",
            mysql: "CREATE TABLE conf_tx (id INT PRIMARY KEY, v VARCHAR(20)) ENGINE=InnoDB",
            oracle: "CREATE TABLE conf_tx (id NUMBER(10) PRIMARY KEY, v VARCHAR2(20))"));
    }

    private static object? Count(Ctx ctx, DbTransaction? tx = null)
    {
        using var c = ctx.Cmd("SELECT count(*) FROM conf_tx");
        c.Transaction = tx;
        return c.ExecuteScalar();
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task CommitAndRollback(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        using (var tx = await ctx.Conn.BeginTransactionAsync())
        {
            using var c = ctx.Cmd("INSERT INTO conf_tx VALUES (1, 'a')");
            c.Transaction = tx;
            ctx.T.Try("insert in tx", () => c.ExecuteNonQuery());
            ctx.T.Try("count in tx", () => Count(ctx, tx));
            ctx.T.Value("tx isolation", tx.IsolationLevel);
            await tx.RollbackAsync();
            ctx.T.Try("connection after rollback", () => tx.Connection is null ? "null" : "set");
            ctx.T.Try("commit after rollback", () => { tx.Commit(); return "committed"; });
        }
        ctx.T.Try("count after rollback", () => Count(ctx));

        using (var tx = ctx.Conn.BeginTransaction())
        {
            using var c = ctx.Cmd("INSERT INTO conf_tx VALUES (2, 'b')");
            c.Transaction = tx;
            c.ExecuteNonQuery();
            tx.Commit();
        }
        ctx.T.Try("count after commit", () => Count(ctx));

        using (var tx = ctx.Conn.BeginTransaction())
        {
            using var c = ctx.Cmd("INSERT INTO conf_tx VALUES (3, 'c')");
            c.Transaction = tx;
            c.ExecuteNonQuery();
            // Disposed without commit: rolled back.
        }
        ctx.T.Try("count after dispose", () => Count(ctx));

        using (var tx = ctx.Conn.BeginTransaction())
        {
            ctx.T.Try("command without transaction while pending", () => Count(ctx));
            ctx.T.Try("second BeginTransaction", () => { using var t2 = ctx.Conn.BeginTransaction(); return "began"; });
            tx.Rollback();
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task IsolationLevels(string db) => Compare(db, async ctx =>
    {
        foreach (var level in new[] { IsolationLevel.Unspecified, IsolationLevel.ReadUncommitted, IsolationLevel.ReadCommitted,
                     IsolationLevel.RepeatableRead, IsolationLevel.Serializable, IsolationLevel.Snapshot, IsolationLevel.Chaos })
        {
            await ctx.T.DoAsync("begin " + level, async () =>
            {
                await using var tx = await ctx.Conn.BeginTransactionAsync(level);
                ctx.T.Value("reported " + level, tx.IsolationLevel);
                using var c = ctx.Cmd(ctx.Sql(
                    sqlite: "SELECT 1",
                    postgresql: "SELECT current_setting('transaction_isolation')",
                    sqlserver: "SELECT transaction_isolation_level FROM sys.dm_exec_sessions WHERE session_id = @@SPID",
                    mysql: "SELECT @@transaction_isolation",
                    // The transaction starts with the first statement; this one reads the level the session will use.
                    oracle: "SELECT isolation_level FROM (SELECT CASE WHEN BITAND(t.flag, 268435456) = 0 THEN 'READ COMMITTED' ELSE 'SERIALIZABLE' END AS isolation_level FROM v$transaction t JOIN v$session s ON t.addr = s.taddr WHERE s.sid = SYS_CONTEXT('USERENV', 'SID') UNION ALL SELECT 'none' FROM DUAL) WHERE ROWNUM = 1"));
                c.Transaction = tx;
                ctx.T.Try("server level " + level, () => c.ExecuteScalar());
                await tx.RollbackAsync();
            });
        }
        // Isolation levels survive in pooled sessions on some servers: put the default back.
        ctx.ExecQuiet(ctx.Sql(sqlite: "SELECT 1", postgresql: "SELECT 1",
            sqlserver: "SET TRANSACTION ISOLATION LEVEL READ COMMITTED", mysql: "SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ",
            oracle: "SELECT 1"));
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task Savepoints(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        using var tx = ctx.Conn.BeginTransaction();
        ctx.T.Value("supports savepoints", tx.SupportsSavepoints);
        void Insert(int id)
        {
            using var c = ctx.Cmd($"INSERT INTO conf_tx VALUES ({id}, 'x')");
            c.Transaction = tx;
            c.ExecuteNonQuery();
        }
        Insert(1);
        ctx.T.Do("save s1", () => tx.Save("s1"));
        Insert(2);
        ctx.T.Do("rollback s1", () => tx.Rollback("s1"));
        ctx.T.Try("count after rollback to s1", () => Count(ctx, tx));
        ctx.T.Do("save s2", () => tx.Save("s2"));
        Insert(3);
        ctx.T.Do("release s2", () => tx.Release("s2"));
        ctx.T.Do("rollback unknown savepoint", () => tx.Rollback("nope"));
        await ctx.T.DoAsync("commit", () => tx.CommitAsync());
        ctx.T.Try("count after commit", () => Count(ctx));
    });
}
