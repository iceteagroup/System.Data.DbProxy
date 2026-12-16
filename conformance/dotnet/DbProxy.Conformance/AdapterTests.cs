// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using System.Data.DbProxy;
using Dapper;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>DataAdapter.Fill/FillSchema/Update with CommandBuilder, DataTable.Load and Dapper on top.</summary>
public sealed class AdapterTests : ConformanceTest
{
    /// <summary>Microsoft.Data.Sqlite has no DataAdapter; this minimal one gives the native reference for Fill.</summary>
    private sealed class GenericDataAdapter : DbDataAdapter
    {
    }

    private static DbDataAdapter Adapter(Ctx ctx)
    {
        if (ctx.IsProxy) return DbProxyFactory.Instance.CreateDataAdapter();
        return ctx.Db.NativeFactory.CreateDataAdapter() ?? new GenericDataAdapter();
    }

    private static DbCommandBuilder? Builder(Ctx ctx)
        => ctx.IsProxy ? DbProxyFactory.Instance.CreateCommandBuilder() : ctx.Db.NativeFactory.CreateCommandBuilder();

    private static void CreateTable(Ctx ctx)
    {
        ctx.ExecQuiet(ctx.DropTable("conf_adapter"));
        ctx.Exec(ctx.Sql(
            sqlite: "CREATE TABLE conf_adapter (id INTEGER PRIMARY KEY, name TEXT NOT NULL, price NUMERIC(10,2), added DATETIME)",
            postgresql: "CREATE TABLE conf_adapter (id int PRIMARY KEY, name varchar(30) NOT NULL, price numeric(10,2), added timestamp)",
            sqlserver: "CREATE TABLE conf_adapter (id int CONSTRAINT pk_conf_adapter PRIMARY KEY, name nvarchar(30) NOT NULL, price decimal(10,2), added datetime2)",
            mysql: "CREATE TABLE conf_adapter (id INT PRIMARY KEY, name VARCHAR(30) NOT NULL, price DECIMAL(10,2), added DATETIME(6))",
            oracle: "CREATE TABLE conf_adapter (id NUMBER(10) CONSTRAINT pk_conf_adapter PRIMARY KEY, name VARCHAR2(30) NOT NULL, price NUMBER(10,2), added TIMESTAMP)"));
        ctx.Exec(ctx.Db.IsOracle
            ? "INSERT INTO conf_adapter (id, name, price, added) VALUES (1, 'one', 1.10, TIMESTAMP '2024-01-01 10:00:00'), (2, 'two', NULL, NULL), (3, 'three', 3.30, TIMESTAMP '2024-03-03 03:03:03')"
            : "INSERT INTO conf_adapter (id, name, price, added) VALUES (1, 'one', 1.10, '2024-01-01 10:00:00'), (2, 'two', NULL, NULL), (3, 'three', 3.30, '2024-03-03 03:03:03')");
    }

    private static string DescribeSet(DataSet ds)
    {
        var parts = new List<string>();
        foreach (DataTable t in ds.Tables)
        {
            parts.Add("pk=" + string.Join(",", t.PrimaryKey.Select(c => c.ColumnName)));
            foreach (DataColumn c in t.Columns)
                parts.Add($"{t.TableName}.{c.ColumnName}: {c.DataType.FullName} null={c.AllowDBNull} auto={c.AutoIncrement} max={c.MaxLength} unique={c.Unique} ro={c.ReadOnly}");
            parts.Add(Trace.CanonTable(t));
        }
        return string.Join("\n", parts);
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task FillAndLoad(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        var adapter = Adapter(ctx);
        adapter.SelectCommand = ctx.Cmd(ctx.Script("SELECT * FROM conf_adapter ORDER BY id", "SELECT count(*) AS n FROM conf_adapter"));
        var ds = new DataSet();
        ctx.T.Try("fill", () => adapter.Fill(ds));
        ctx.T.Add(DescribeSet(ds));

        var ds2 = new DataSet();
        adapter.SelectCommand = ctx.Cmd("SELECT * FROM conf_adapter ORDER BY id");
        adapter.MissingSchemaAction = MissingSchemaAction.AddWithKey;
        ctx.T.Try("fill with key", () => adapter.Fill(ds2, "items"));
        ctx.T.Add(DescribeSet(ds2));

        var ds3 = new DataSet();
        ctx.T.Try("fill schema", () => adapter.FillSchema(ds3, SchemaType.Source, "items").Length);
        ctx.T.Add(DescribeSet(ds3));

        var ds4 = new DataSet();
        ctx.T.Try("fill paged", () => adapter.Fill(ds4, 1, 1, "page"));
        ctx.T.Add(DescribeSet(ds4));

        using var cmd = ctx.Cmd("SELECT * FROM conf_adapter ORDER BY id");
        using var reader = await cmd.ExecuteReaderAsync();
        var table = new DataTable();
        ctx.T.Do("DataTable.Load", () => table.Load(reader));
        var set = new DataSet();
        set.Tables.Add(table);
        ctx.T.Add(DescribeSet(set));
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task UpdateWithCommandBuilder(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        var builder = Builder(ctx);
        if (builder is null || !ctx.Db.NativeFactory.CanCreateCommandBuilder)
        {
            ctx.T.Add("no command builder");
            return;
        }
        var adapter = Adapter(ctx);
        adapter.SelectCommand = ctx.Cmd("SELECT id, name, price, added FROM conf_adapter");
        builder.DataAdapter = adapter;
        var table = new DataTable();
        adapter.Fill(table);
        table.PrimaryKey = new[] { table.Columns["id"]! };
        table.Rows.Find(1)!["name"] = "uno";
        table.Rows.Find(2)!.Delete();
        table.Rows.Add(4, "four", 4.40m, new DateTime(2024, 4, 4));
        table.Rows.Add(5, "five", DBNull.Value, DBNull.Value);
        ctx.T.Try("update", () => adapter.Update(table));
        ctx.T.Try("insert command params", () => builder.GetInsertCommand().Parameters.Count);
        using var cmd = ctx.Cmd("SELECT * FROM conf_adapter ORDER BY id");
        using var r = await cmd.ExecuteReaderAsync();
        ctx.T.Reader("after update", r);
    });

    public sealed class Item
    {
        public int Id { get; set; }
        public string Name { get; set; } = "";
        public decimal? Price { get; set; }
        public DateTime? Added { get; set; }
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task Dapper(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        // SQLite returns INTEGER as long; Dapper converts it for the Item.Id property either way.
        ctx.T.Try("query typed", () => string.Join(";", ctx.Conn.Query<Item>("SELECT id AS Id, name AS Name, price AS Price, added AS Added FROM conf_adapter ORDER BY id")
            .Select(i => $"{i.Id}|{i.Name}|{Trace.Canon(i.Price)}|{Trace.Canon(i.Added)}")));
        ctx.T.Try("query scalar", () => ctx.Conn.ExecuteScalar<long>($"SELECT count(*) FROM conf_adapter WHERE price > {ctx.P("min")}", new { min = 2m }));
        ctx.T.Try("execute", () => ctx.Conn.Execute($"UPDATE conf_adapter SET name = {ctx.P("name")} WHERE id = {ctx.P("id")}", new { name = "dapper", id = 3 }));
        ctx.T.Try("query dynamic", () => string.Join(";", ctx.Conn.Query("SELECT id, name FROM conf_adapter ORDER BY id")
            .Select(row => string.Join(",", ((IDictionary<string, object>)row).Select(kv => kv.Key + "=" + Trace.Canon(kv.Value))))));
        await ctx.T.TryAsync("query async", async () => (await ctx.Conn.QueryAsync<Item>($"SELECT id AS Id, name AS Name FROM conf_adapter WHERE id = {ctx.P("id")}", new { id = 1 })).Single().Name);
        ctx.T.Try("query multiple", () =>
        {
            using var grid = ctx.Conn.QueryMultiple(ctx.Script("SELECT id FROM conf_adapter ORDER BY id", "SELECT name FROM conf_adapter ORDER BY id"));
            var ids = grid.Read<int>().ToList();
            var names = grid.Read<string>().ToList();
            return string.Join(",", ids) + "/" + string.Join(",", names);
        });
        // (Dapper passes arrays straight through only when the connection's type is NpgsqlConnection; the
        // portable IN @list expansion works with every provider, DbProxy included. See deviation "dapper-npgsql-arrays".)
        if (ctx.Db.IsPostgres) ctx.T.Add("query with list param: deviation:dapper-npgsql-arrays");
        else ctx.T.Try("query with list param", () =>
            string.Join(",", ctx.Conn.Query<int>($"SELECT id FROM conf_adapter WHERE id IN {ctx.P("ids")} ORDER BY id", new { ids = new[] { 1, 3 } })));
        ctx.T.Try("transaction", () =>
        {
            using var tx = ctx.Conn.BeginTransaction();
            ctx.Conn.Execute("DELETE FROM conf_adapter WHERE id = 1", transaction: tx);
            var n = ctx.Conn.ExecuteScalar<long>("SELECT count(*) FROM conf_adapter", transaction: tx);
            tx.Rollback();
            return n;
        });
    });
}
