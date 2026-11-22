// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>GetSchemaTable, GetColumnSchema and DbConnection.GetSchema.</summary>
public sealed class SchemaTests : ConformanceTest
{
    private static void CreateTable(Ctx ctx)
    {
        ctx.ExecQuiet(ctx.DropTable("conf_schema"));
        ctx.Exec(ctx.Sql(
            sqlite: "CREATE TABLE conf_schema (id INTEGER PRIMARY KEY AUTOINCREMENT, code TEXT NOT NULL UNIQUE, amount NUMERIC(10,2), note TEXT DEFAULT 'x')",
            postgresql: "CREATE TABLE conf_schema (id serial PRIMARY KEY, code varchar(10) NOT NULL UNIQUE, amount numeric(10,2), note text DEFAULT 'x')",
            sqlserver: "CREATE TABLE conf_schema (id int IDENTITY CONSTRAINT pk_conf_schema PRIMARY KEY, code nvarchar(10) NOT NULL CONSTRAINT uq_conf_schema UNIQUE, amount decimal(10,2), note nvarchar(max) DEFAULT 'x', ver rowversion)",
            mysql: "CREATE TABLE conf_schema (id INT AUTO_INCREMENT PRIMARY KEY, code VARCHAR(10) NOT NULL UNIQUE, amount DECIMAL(10,2), note TEXT)"));
        ctx.Exec("INSERT INTO conf_schema (code, amount) VALUES ('a', 1.5)");
    }

    private const string Select = "SELECT id, code, amount, note, code AS alias, amount * 2 AS expr FROM conf_schema";

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task SchemaTable(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        foreach (var behavior in new[] { CommandBehavior.Default, CommandBehavior.KeyInfo, CommandBehavior.SchemaOnly | CommandBehavior.KeyInfo })
        {
            using var cmd = ctx.Cmd(Select);
            await ctx.T.DoAsync("schema " + behavior, async () =>
            {
                using var r = await cmd.ExecuteReaderAsync(behavior);
                ctx.T.Try("schema table " + behavior, () => r.GetSchemaTable());
                ctx.T.Try("field count " + behavior, () => r.FieldCount);
                ctx.T.Try("visible field count " + behavior, () => r.VisibleFieldCount);
                while (r.Read()) { }
                ctx.T.Try("schema table after rows " + behavior, () => r.GetSchemaTable() is null ? "null" : "table");
            });
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ColumnSchema(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        using var cmd = ctx.Cmd(Select);
        using var r = await cmd.ExecuteReaderAsync(CommandBehavior.KeyInfo);
        var columns = r.GetColumnSchema();
        foreach (var c in columns)
        {
            ctx.T.Add($"col {c.ColumnOrdinal} {c.ColumnName}: type={c.DataType?.FullName} dtn={c.DataTypeName} size={c.ColumnSize} prec={c.NumericPrecision} scale={c.NumericScale} " +
                      $"null={c.AllowDBNull} key={c.IsKey} unique={c.IsUnique} auto={c.IsAutoIncrement} identity={c.IsIdentity} ro={c.IsReadOnly} " +
                      $"expr={c.IsExpression} alias={c.IsAliased} hidden={c.IsHidden} long={c.IsLong} base={c.BaseSchemaName}.{c.BaseTableName}.{c.BaseColumnName} catalog={c.BaseCatalogName}");
        }
    });

    /// <summary>
    /// MySQL's Tables collection reports when the table was created and last written; the native and the DbProxy run
    /// can fall on different seconds. The values are replaced by a fixed time of the same kind (types stay compared).
    /// </summary>
    private static DataTable WithoutClockValues(DataTable table)
    {
        foreach (var name in new[] { "CREATE_TIME", "UPDATE_TIME", "CHECK_TIME" })
        {
            if (table.Columns[name] is not { } column || column.DataType != typeof(DateTime)) continue;
            foreach (DataRow row in table.Rows)
            {
                if (row[column] is DateTime t) row[column] = new DateTime(2000, 1, 1, 0, 0, 0, t.Kind);
            }
        }
        return table;
    }

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ConnectionSchema(string db) => Compare(db, async ctx =>
    {
        CreateTable(ctx);
        ctx.T.Try("collections", () => ctx.Conn.GetSchema());
        await ctx.T.TryAsync("collections async", async () => (await ctx.Conn.GetSchemaAsync()).Rows.Count);
        ctx.T.Try("DataTypes", () => ctx.Conn.GetSchema("DataTypes").Rows.Count);
        ctx.T.Try("Restrictions", () => ctx.Conn.GetSchema("Restrictions"));
        var restrictions = ctx.Db.Provider switch
        {
            "sqlserver" => new string?[] { null, null, "conf_schema", null },
            "postgresql" => new string?[] { null, null, "conf_schema", null },
            "mysql" => new string?[] { null, null, "conf_schema", null },
            _ => new string?[] { null, null, "conf_schema" },
        };
        ctx.T.Try("Tables", () => WithoutClockValues(ctx.Conn.GetSchema("Tables", restrictions)));
        ctx.T.Try("Columns", () => ctx.Conn.GetSchema("Columns", new string?[] { null, null, "conf_schema" }));
        ctx.T.Try("unknown collection", () => ctx.Conn.GetSchema("NoSuchCollection"));
    });
}
