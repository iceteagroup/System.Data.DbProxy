// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections;
using System.Data.Common;
using System.Data.DbProxy;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>Database errors: numbers, states, SQLSTATEs, messages and provider fields.</summary>
public sealed class ErrorTests : ConformanceTest
{
    /// <summary>Provider fields of an exception, read from the native exception or from DbProxyException.</summary>
    private static string Details(Exception ex, string provider)
    {
        var parts = new List<string>();
        if (ex is DbProxyException p)
        {
            switch (provider)
            {
                case "sqlserver":
                    parts.Add($"state={p.State} class={p.Class} line={p.LineNumber} proc={p.Procedure} errors={p.Errors.Count}");
                    foreach (var e in p.Errors) parts.Add($"  err {e.Number}/{e.State}/{e.Class}: {e.Message}");
                    break;
                case "postgresql":
                    foreach (var key in new[] { "Severity", "MessageText", "Detail", "Hint", "Position", "SchemaName", "TableName", "ColumnName", "ConstraintName", "Where" })
                        parts.Add($"{key}={(p.Properties.TryGetValue(key, out var v) ? Trace.Canon(v) : "null")}");
                    break;
                case "sqlite":
                    parts.Add($"ext={(p.Properties.TryGetValue("SqliteExtendedErrorCode", out var x) ? x : null)}");
                    break;
                case "oracle":
                    parts.Add($"proc={p.Procedure} errors={p.Errors.Count}");
                    foreach (var e in p.Errors) parts.Add($"  err {e.Number}: {e.Message}");
                    break;
            }
            return string.Join("; ", parts);
        }
        object? Get(string name) => ex.GetType().GetProperty(name)?.GetValue(ex);
        switch (provider)
        {
            case "sqlserver":
            {
                var errors = ((IEnumerable)Get("Errors")!).Cast<object>().ToList();
                parts.Add($"state={Get("State")} class={Get("Class")} line={Get("LineNumber")} proc={Get("Procedure")} errors={errors.Count}");
                foreach (var e in errors)
                {
                    object? G(string n) => e.GetType().GetProperty(n)!.GetValue(e);
                    parts.Add($"  err {G("Number")}/{G("State")}/{G("Class")}: {G("Message")}");
                }
                break;
            }
            case "postgresql":
                foreach (var key in new[] { "Severity", "MessageText", "Detail", "Hint", "Position", "SchemaName", "TableName", "ColumnName", "ConstraintName", "Where" })
                {
                    var v = Get(key);
                    if (v is int i && i == 0) v = null;
                    parts.Add($"{key}={(v is null ? "null" : Trace.Canon(v))}");
                }
                break;
            case "sqlite":
                parts.Add($"ext={Get("SqliteExtendedErrorCode")}");
                break;
            case "oracle":
            {
                var errors = ((IEnumerable)Get("Errors")!).Cast<object>().ToList();
                var proc = Get("Procedure") as string;
                parts.Add($"proc={(string.IsNullOrEmpty(proc) ? null : proc)} errors={errors.Count}");
                foreach (var e in errors)
                {
                    object? G(string n) => e.GetType().GetProperty(n)!.GetValue(e);
                    parts.Add($"  err {G("Number")}: {G("Message")}");
                }
                break;
            }
        }
        return string.Join("; ", parts);
    }

    private static async Task Error(Ctx ctx, string label, string sql)
    {
        try
        {
            using var c = ctx.Cmd(sql);
            using var r = await c.ExecuteReaderAsync();
            ctx.T.Reader(label, r);
            ctx.T.Add(label + " -> no error");
        }
        catch (Exception ex)
        {
            ctx.T.Add(label + " -> " + Trace.CanonException(ex));
            if (ex is DbException) ctx.T.Add(label + " details: " + Details(ex, ctx.Db.Provider));
        }
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task DatabaseErrors(string db) => Compare(db, async ctx =>
    {
        ctx.ExecQuiet(ctx.DropTable("conf_child"), ctx.DropTable("conf_err"));
        ctx.Exec(ctx.Sql(
            sqlite: "CREATE TABLE conf_err (id INTEGER PRIMARY KEY, code TEXT UNIQUE NOT NULL)",
            postgresql: "CREATE TABLE conf_err (id int PRIMARY KEY, code text UNIQUE NOT NULL)",
            sqlserver: "CREATE TABLE conf_err (id int CONSTRAINT pk_conf_err PRIMARY KEY, code nvarchar(10) CONSTRAINT uq_conf_err UNIQUE NOT NULL)",
            mysql: "CREATE TABLE conf_err (id INT PRIMARY KEY, code VARCHAR(10) UNIQUE NOT NULL) ENGINE=InnoDB",
            oracle: "CREATE TABLE conf_err (id NUMBER(10) CONSTRAINT pk_conf_err PRIMARY KEY, code VARCHAR2(10) CONSTRAINT uq_conf_err UNIQUE NOT NULL)"));
        ctx.Exec("INSERT INTO conf_err VALUES (1, 'a')");

        await Error(ctx, "syntax", "SELEC 1");
        await Error(ctx, "unknown table", "SELECT * FROM conf_nosuch");
        await Error(ctx, "unknown column", "SELECT nosuch FROM conf_err");
        await Error(ctx, "duplicate key", "INSERT INTO conf_err VALUES (1, 'b')");
        await Error(ctx, "unique", "INSERT INTO conf_err VALUES (2, 'a')");
        await Error(ctx, "not null", "INSERT INTO conf_err VALUES (3, NULL)");
        await Error(ctx, "divide by zero", ctx.Sql(sqlite: "SELECT 1/0", postgresql: "SELECT 1/0", sqlserver: "SELECT 1/0", mysql: "SELECT 1 DIV 0", oracle: "SELECT 1/0"));
        await Error(ctx, "conversion", ctx.Sql(sqlite: "SELECT CAST('x' AS INTEGER)", postgresql: "SELECT 'x'::int", sqlserver: "SELECT CAST('x' AS int)", mysql: "SELECT CAST('x' AS SIGNED)", oracle: "SELECT CAST('x' AS NUMBER)"));
        await Error(ctx, "custom", ctx.Sql(
            sqlite: "SELECT RAISE(ABORT, 'custom failure')",
            postgresql: "DO $$ BEGIN RAISE EXCEPTION USING MESSAGE = 'custom failure', ERRCODE = 'P0042', DETAIL = 'some detail', HINT = 'a hint'; END $$",
            sqlserver: "RAISERROR('custom failure %d', 16, 3, 42)",
            mysql: "SIGNAL SQLSTATE '45042' SET MESSAGE_TEXT = 'custom failure', MYSQL_ERRNO = 5042",
            oracle: "BEGIN RAISE_APPLICATION_ERROR(-20042, 'custom failure'); END;"));
        await Error(ctx, "error after first result", ctx.Sql(
            sqlite: "SELECT 1; SELECT * FROM conf_nosuch",
            postgresql: "SELECT 1; SELECT * FROM conf_nosuch",
            sqlserver: "SELECT 1; SELECT * FROM conf_nosuch",
            mysql: "SELECT 1; SELECT * FROM conf_nosuch",
            oracle: ctx.Script("SELECT 1 FROM DUAL", "EXECUTE IMMEDIATE 'SELECT * FROM conf_nosuch'")));
        if (ctx.Db.IsOracle)
        {
            await Error(ctx, "error in nested procedure", @"DECLARE
                PROCEDURE inner_proc IS BEGIN RAISE_APPLICATION_ERROR(-20001, 'inner failure'); END;
                BEGIN inner_proc; END;");
            await Error(ctx, "value too large", "INSERT INTO conf_err VALUES (4, 'abcdefghijklmnop')");
            await Error(ctx, "two statements", "SELECT 1 FROM DUAL; SELECT 2 FROM DUAL");
        }
        if (ctx.Db.IsSqlServer)
        {
            await Error(ctx, "several errors", "RAISERROR('first', 10, 1); RAISERROR('second', 16, 2); SELECT 1");
            await Error(ctx, "error in procedure", "EXEC sp_executesql N'SELECT * FROM conf_nosuch'");
        }
        ctx.T.Try("connection usable after errors", () =>
        {
            using var c = ctx.Cmd("SELECT count(*) FROM conf_err");
            return c.ExecuteScalar();
        });
        ctx.ExecQuiet(ctx.DropTable("conf_err"));
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ErrorInsideTransaction(string db) => Compare(db, async ctx =>
    {
        ctx.ExecQuiet(ctx.DropTable("conf_err2"));
        ctx.Exec(ctx.Db.IsSqlServer || ctx.Db.IsOracle ? "CREATE TABLE conf_err2 (id int CONSTRAINT pk_conf_err2 PRIMARY KEY)" : "CREATE TABLE conf_err2 (id int PRIMARY KEY)");
        using var tx = await ctx.Conn.BeginTransactionAsync();
        using (var c = ctx.Cmd("INSERT INTO conf_err2 VALUES (1)")) { c.Transaction = tx; c.ExecuteNonQuery(); }
        using (var c = ctx.Cmd("INSERT INTO conf_err2 VALUES (1)"))
        {
            c.Transaction = tx;
            ctx.T.Try("duplicate in tx", () => c.ExecuteNonQuery());
        }
        using (var c = ctx.Cmd("SELECT count(*) FROM conf_err2"))
        {
            c.Transaction = tx;
            ctx.T.Try("statement after error in tx", () => c.ExecuteScalar());
        }
        ctx.T.Do("commit after error", () => tx.Commit());
        using (var c = ctx.Cmd("SELECT count(*) FROM conf_err2")) ctx.T.Try("count", () => c.ExecuteScalar());
    });
}
