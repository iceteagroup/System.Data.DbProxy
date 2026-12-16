// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using System.Security.Cryptography;
using System.Text;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>Result sets, records affected, command behaviors, reader state, large reads across row blocks.</summary>
public sealed class ResultTests : ConformanceTest
{
    private static void CreateItems(Ctx ctx, int rows)
    {
        ctx.ExecQuiet(ctx.DropTable("conf_items"));
        ctx.Exec(ctx.Sql(
            sqlite: "CREATE TABLE conf_items (id INTEGER PRIMARY KEY, name TEXT NOT NULL, qty INTEGER, price NUMERIC(10,2))",
            postgresql: "CREATE TABLE conf_items (id int PRIMARY KEY, name text NOT NULL, qty int, price numeric(10,2))",
            sqlserver: "CREATE TABLE conf_items (id int PRIMARY KEY, name nvarchar(50) NOT NULL, qty int, price decimal(10,2))",
            mysql: "CREATE TABLE conf_items (id INT PRIMARY KEY, name VARCHAR(50) NOT NULL, qty INT, price DECIMAL(10,2))",
            oracle: "CREATE TABLE conf_items (id NUMBER(10) PRIMARY KEY, name VARCHAR2(50) NOT NULL, qty NUMBER(10), price NUMBER(10,2))"));
        if (rows <= 0) return;
        var sb = new StringBuilder();
        for (var i = 1; i <= rows; i++)
        {
            if (sb.Length == 0) sb.Append("INSERT INTO conf_items (id, name, qty, price) VALUES ");
            else sb.Append(',');
            sb.Append($"({i}, 'item {i}', {(i % 7 == 0 ? "NULL" : (i % 100).ToString())}, {i}.{i % 100:00})");
            if (i % 500 == 0 || i == rows)
            {
                ctx.Exec(sb.ToString());
                sb.Clear();
            }
        }
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task RecordsAffected(string db) => Compare(db, async ctx =>
    {
        CreateItems(ctx, 10);
        using (var cmd = ctx.Cmd("UPDATE conf_items SET qty = 0 WHERE id <= 3")) ctx.T.Try("update", () => cmd.ExecuteNonQuery());
        using (var cmd = ctx.Cmd("DELETE FROM conf_items WHERE id = 10")) ctx.T.Try("delete", () => cmd.ExecuteNonQuery());
        using (var cmd = ctx.Cmd("UPDATE conf_items SET qty = 0 WHERE id = 999")) ctx.T.Try("update none", () => cmd.ExecuteNonQuery());
        using (var cmd = ctx.Cmd("SELECT * FROM conf_items")) ctx.T.Try("select as nonquery", () => cmd.ExecuteNonQuery());
        using (var cmd = ctx.Cmd(ctx.Sql(
                   sqlite: "CREATE TABLE IF NOT EXISTS conf_ddl (x int)",
                   postgresql: "CREATE TABLE IF NOT EXISTS conf_ddl (x int)",
                   sqlserver: "IF OBJECT_ID('conf_ddl') IS NULL CREATE TABLE conf_ddl (x int)",
                   mysql: "CREATE TABLE IF NOT EXISTS conf_ddl (x int)",
                   oracle: "CREATE TABLE IF NOT EXISTS conf_ddl (x int)")))
            ctx.T.Try("ddl", () => cmd.ExecuteNonQuery());
        ctx.ExecQuiet(ctx.DropTable("conf_ddl"));
        using (var cmd = ctx.Cmd("UPDATE conf_items SET qty = 1 WHERE id = 1"))
        {
            using var r = await cmd.ExecuteReaderAsync();
            ctx.T.Reader("update via reader", r);
            ctx.T.Value("update via reader records", r.RecordsAffected);
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task MultipleResults(string db) => Compare(db, async ctx =>
    {
        CreateItems(ctx, 5);
        var sql = ctx.Sql(
            sqlite: "SELECT id, name FROM conf_items WHERE id <= 2; UPDATE conf_items SET qty = 5 WHERE id <= 3; SELECT count(*) AS n FROM conf_items; SELECT 1 WHERE 1 = 0",
            postgresql: "SELECT id, name FROM conf_items WHERE id <= 2; UPDATE conf_items SET qty = 5 WHERE id <= 3; SELECT count(*) AS n FROM conf_items; SELECT 1 WHERE false",
            sqlserver: "SELECT id, name FROM conf_items WHERE id <= 2; UPDATE conf_items SET qty = 5 WHERE id <= 3; SELECT count(*) AS n FROM conf_items; SELECT 1 AS x WHERE 1 = 0",
            mysql: "SELECT id, name FROM conf_items WHERE id <= 2; UPDATE conf_items SET qty = 5 WHERE id <= 3; SELECT count(*) AS n FROM conf_items; SELECT 1 FROM DUAL WHERE 1 = 0",
            oracle: ctx.Script("SELECT id, name FROM conf_items WHERE id <= 2", "UPDATE conf_items SET qty = 5 WHERE id <= 3", "SELECT count(*) AS n FROM conf_items", "SELECT 1 FROM DUAL WHERE 1 = 0"));
        using (var cmd = ctx.Cmd(sql))
        using (var r = await cmd.ExecuteReaderAsync())
        {
            ctx.T.Reader("batch", r);
            ctx.T.Value("batch records", r.RecordsAffected);
            ctx.T.Try("batch NextResult again", () => r.NextResult());
            ctx.T.Try("batch FieldCount at end", () => r.FieldCount);
            ctx.T.Try("batch Read at end", () => r.Read());
        }
        using (var cmd = ctx.Cmd(sql))
        using (var r = await cmd.ExecuteReaderAsync())
        {
            await ctx.T.ReaderAsync("batch async", r);
        }
        using (var cmd = ctx.Cmd(sql))
        {
            ctx.T.Try("batch scalar", () => cmd.ExecuteScalar());
            ctx.T.Try("batch nonquery", () => cmd.ExecuteNonQuery());
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task LargeRead(string db) => Compare(db, async ctx =>
    {
        CreateItems(ctx, 5000);
        using var cmd = ctx.Cmd("SELECT id, name, qty, price FROM conf_items ORDER BY id");
        using var r = await cmd.ExecuteReaderAsync();
        using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        var rows = 0;
        while (await r.ReadAsync())
        {
            for (var i = 0; i < r.FieldCount; i++) sha.AppendData(Encoding.UTF8.GetBytes(Trace.Canon(r.GetValue(i)) + "|"));
            rows++;
            if (rows % 997 == 0) ctx.T.Value($"row {rows}", r.GetValue(1));
        }
        ctx.T.Value("rows", rows);
        ctx.T.Value("hash", Convert.ToHexString(sha.GetHashAndReset()));
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task Behaviors(string db) => Compare(db, async ctx =>
    {
        CreateItems(ctx, 20);
        const string sql = "SELECT id, name, qty, price FROM conf_items ORDER BY id";
        foreach (var behavior in new[] { CommandBehavior.SingleRow, CommandBehavior.SingleResult, CommandBehavior.SchemaOnly, CommandBehavior.KeyInfo, CommandBehavior.SequentialAccess })
        {
            using var cmd = ctx.Cmd(sql);
            await ctx.T.DoAsync("behavior " + behavior, async () =>
            {
                using var r = await cmd.ExecuteReaderAsync(behavior);
                ctx.T.Reader("behavior " + behavior, r);
            });
        }

        using (var cmd = ctx.Cmd("SELECT name FROM conf_items WHERE id = 12"))
        using (var r = await cmd.ExecuteReaderAsync(CommandBehavior.SequentialAccess))
        {
            r.Read();
            var buffer = new char[3];
            ctx.T.Try("GetChars length", () => r.GetChars(0, 0, null, 0, 0));
            ctx.T.Try("GetChars chunk", () => new string(buffer, 0, (int)r.GetChars(0, 0, buffer, 0, 3)));
        }
        using (var cmd = ctx.Cmd("SELECT id, name, qty FROM conf_items WHERE id = 12"))
        using (var r = await cmd.ExecuteReaderAsync(CommandBehavior.SequentialAccess))
        {
            r.Read();
            ctx.T.Try("seq col 1", () => r.GetValue(1));
            ctx.T.Try("seq col 1 again", () => r.GetValue(1));
            ctx.T.Try("seq col 0 backwards", () => r.GetValue(0));
            ctx.T.Try("seq col 2 isnull", () => r.IsDBNull(2));
            ctx.T.Try("seq col 2", () => r.GetValue(2));
        }

        using (var conn = ctx.NewConnection())
        {
            await conn.OpenAsync();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT count(*) FROM conf_items";
            var r = await cmd.ExecuteReaderAsync(CommandBehavior.CloseConnection);
            ctx.T.Value("CloseConnection before", conn.State);
            r.Close();
            ctx.T.Value("CloseConnection after", conn.State);
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ReaderState(string db) => Compare(db, async ctx =>
    {
        CreateItems(ctx, 3);
        using var cmd = ctx.Cmd("SELECT id, name FROM conf_items WHERE id > 100");
        var r = await cmd.ExecuteReaderAsync();
        ctx.T.Value("empty hasRows", r.HasRows);
        ctx.T.Try("value before read", () => r.GetValue(0));
        ctx.T.Value("read", r.Read());
        ctx.T.Try("value after end", () => r.GetValue(0));
        ctx.T.Try("ordinal", () => r.GetOrdinal("NAME"));
        ctx.T.Try("ordinal missing", () => r.GetOrdinal("nope"));
        ctx.T.Try("name out of range", () => r.GetName(5));
        r.Close();
        ctx.T.Value("closed", r.IsClosed);
        ctx.T.Try("read after close", () => r.Read());
        ctx.T.Try("records after close", () => r.RecordsAffected);

        using var cmd2 = ctx.Cmd("SELECT id, name FROM conf_items ORDER BY id");
        using (var r2 = await cmd2.ExecuteReaderAsync())
        {
            r2.Read();
            ctx.T.Try("second reader on busy connection", () =>
            {
                using var c3 = ctx.Cmd("SELECT 1");
                return c3.ExecuteScalar();
            });
            var values = new object[5];
            ctx.T.Try("GetValues", () => r2.GetValues(values));
            ctx.T.Value("values", values);
            ctx.T.Try("indexer by name", () => r2["name"]);
        }
        ctx.T.Try("connection usable after reader", () =>
        {
            using var c4 = ctx.Cmd("SELECT 1");
            return c4.ExecuteScalar();
        });
    });
}
