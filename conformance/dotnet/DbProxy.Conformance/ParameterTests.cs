// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>Parameters: every .NET value type the driver infers, explicit DbTypes, NULLs, output and return values.</summary>
public sealed class ParameterTests : ConformanceTest
{
    public static readonly (string Name, object? Value)[] Values =
    {
        ("int", 42), ("long", 9223372036854775807L), ("short", (short)-7), ("byte", (byte)200), ("sbyte", (sbyte)-5),
        ("bool", true), ("decimal", 12.340m), ("decimalMax", decimal.MaxValue), ("double", 1.0 / 3), ("float", 2.5f),
        ("string", "héllo 😀"), ("emptyString", ""), ("char", 'x'), ("guid", Guid.Parse("6f9619ff-8b86-d011-b42d-00c04fc964ff")),
        ("bytes", new byte[] { 0, 1, 255 }), ("emptyBytes", Array.Empty<byte>()),
        ("dateTime", new DateTime(2024, 2, 29, 13, 14, 15, 123, DateTimeKind.Unspecified).AddTicks(4567)),
        ("dateTimeUtc", new DateTime(2024, 2, 29, 13, 14, 15, DateTimeKind.Utc)),
        ("dateTimeOffset", new DateTimeOffset(2024, 2, 29, 13, 14, 15, TimeSpan.FromHours(2))),
        ("timeSpan", new TimeSpan(0, 13, 14, 15, 500)), ("dateOnly", new DateOnly(2024, 2, 29)), ("timeOnly", new TimeOnly(13, 14, 15)),
        ("dbNull", DBNull.Value), ("uint", 7u), ("ulong", 18446744073709551615UL), ("ushort", (ushort)65535),
        ("intArray", new[] { 1, 2, 3 }), ("stringArray", new[] { "a", null, "c" }),
    };

    private static string SelectParam(Ctx ctx) => ctx.Sql(sqlite: "SELECT @p", postgresql: "SELECT @p", sqlserver: "SELECT @p", mysql: "SELECT @p", oracle: "SELECT :p");

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task InferredTypes(string db) => Compare(db, async ctx =>
    {
        foreach (var (name, value) in Values)
        {
            DbCommand built;
            try
            {
                built = ctx.Cmd(SelectParam(ctx), ("@p", value));
            }
            catch (Exception ex)
            {
                // ODP.NET refuses some CLR types when the value is assigned.
                ctx.T.Add($"param {name} value -> {Trace.CanonException(ex)}");
                continue;
            }
            using var cmd = built;
            await ctx.T.DoAsync("param " + name, async () =>
            {
                using var r = await cmd.ExecuteReaderAsync();
                ctx.T.Reader("param " + name, r);
            });
            ctx.T.Try("param " + name + " dbtype", () => cmd.Parameters[0].DbType);
        }
    });

    public static readonly (DbType Type, object Value)[] Explicit =
    {
        (DbType.AnsiString, "ansi"), (DbType.String, "unicode"), (DbType.StringFixedLength, "fixed"), (DbType.AnsiStringFixedLength, "afix"),
        (DbType.Int32, 5), (DbType.Int64, 5L), (DbType.Int16, (short)5), (DbType.Byte, (byte)5), (DbType.Boolean, false),
        (DbType.Decimal, 1.5m), (DbType.Currency, 1.5m), (DbType.Double, 1.5), (DbType.Single, 1.5f),
        (DbType.Date, new DateTime(2024, 1, 2)), (DbType.DateTime, new DateTime(2024, 1, 2, 3, 4, 5)),
        (DbType.DateTime2, new DateTime(2024, 1, 2, 3, 4, 5, 6)), (DbType.Time, new TimeSpan(1, 2, 3)),
        (DbType.DateTimeOffset, new DateTimeOffset(2024, 1, 2, 3, 4, 5, TimeSpan.Zero)), (DbType.Guid, Guid.Empty),
        (DbType.Binary, new byte[] { 1 }), (DbType.String, DBNull.Value), (DbType.Int32, DBNull.Value), (DbType.Object, 3),
    };

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task ExplicitDbTypes(string db) => Compare(db, async ctx =>
    {
        var i = 0;
        foreach (var (type, value) in Explicit)
        {
            var label = $"dbtype {i++} {type}";
            using var cmd = ctx.Cmd(SelectParam(ctx));
            var p = cmd.CreateParameter();
            p.ParameterName = "@p";
            try
            {
                p.DbType = type;
                p.Value = value;
            }
            catch (Exception ex)
            {
                // ODP.NET refuses DbTypes without an OracleDbType when they are assigned.
                ctx.T.Add($"{label} set -> {Trace.CanonException(ex)}");
                continue;
            }
            cmd.Parameters.Add(p);
            await ctx.T.DoAsync(label, async () =>
            {
                using var r = await cmd.ExecuteReaderAsync();
                ctx.T.Reader(label, r);
            });
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task NamesAndMissing(string db) => Compare(db, async ctx =>
    {
        using (var cmd = ctx.Cmd(ctx.Sql(sqlite: "SELECT @a + @b", postgresql: "SELECT @a + @b", sqlserver: "SELECT @a + @b", mysql: "SELECT @a + @b", oracle: "SELECT :a + :b"),
                   ("a", 1), ("@b", 2)))
        {
            await ctx.T.TryAsync("names without prefix", () => cmd.ExecuteScalarAsync());
        }
        using (var cmd = ctx.Cmd(SelectParam(ctx)))
        {
            await ctx.T.TryAsync("missing parameter", () => cmd.ExecuteScalarAsync());
        }
        using (var cmd = ctx.Cmd(SelectParam(ctx), ("@p", null)))
        {
            await ctx.T.TryAsync("null (not DBNull) value", () => cmd.ExecuteScalarAsync());
        }
        using (var cmd = ctx.Cmd(ctx.Db.IsOracle ? "SELECT ':p'" : "SELECT '@p'", ("@p", 1)))
        {
            await ctx.T.TryAsync("marker inside literal", () => cmd.ExecuteScalarAsync());
        }
        using (var cmd = ctx.Cmd(ctx.Sql(sqlite: "SELECT @p -- @q", postgresql: "SELECT @p -- @q", sqlserver: "SELECT @p -- @q", mysql: "SELECT @p -- @q", oracle: "SELECT :p -- :q"), ("@p", 5)))
        {
            await ctx.T.TryAsync("marker inside comment", () => cmd.ExecuteScalarAsync());
        }
        using (var cmd = ctx.Cmd(SelectParam(ctx), ("@p", 1)))
        {
            ctx.T.Do("prepare untyped", () => cmd.Prepare());
            await ctx.T.TryAsync("prepared 1", () => cmd.ExecuteScalarAsync());
            cmd.Parameters[0].Value = 2;
            await ctx.T.TryAsync("prepared 2", () => cmd.ExecuteScalarAsync());
        }
        using (var cmd = ctx.Cmd(SelectParam(ctx)))
        {
            var p = cmd.CreateParameter();
            p.ParameterName = "@p";
            p.DbType = DbType.Int32;
            p.Value = 3;
            cmd.Parameters.Add(p);
            ctx.T.Do("prepare typed", () => cmd.Prepare());
            await ctx.T.TryAsync("prepared typed", () => cmd.ExecuteScalarAsync());
        }
    });

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public Task OutputAndReturnValues(string db) => Compare(db, async ctx =>
    {
        switch (ctx.Db.Provider)
        {
            case "sqlserver":
                ctx.ExecQuiet("DROP PROCEDURE IF EXISTS conf_proc");
                ctx.Exec("CREATE PROCEDURE conf_proc @a int, @b int OUTPUT, @c nvarchar(20) OUTPUT AS BEGIN SET @b = @a * 2; SET @c = N'done'; SELECT @a AS a; RETURN 7; END");
                break;
            case "postgresql":
                ctx.ExecQuiet("DROP PROCEDURE IF EXISTS conf_proc");
                ctx.Exec("CREATE PROCEDURE conf_proc(a int, INOUT b int, INOUT c text) LANGUAGE plpgsql AS $$ BEGIN b := a * 2; c := 'done'; END $$");
                break;
            case "mysql":
                ctx.ExecQuiet("DROP PROCEDURE IF EXISTS conf_proc");
                ctx.Exec("CREATE PROCEDURE conf_proc(IN a INT, OUT b INT, OUT c VARCHAR(20)) BEGIN SET b = a * 2; SET c = 'done'; SELECT a AS a; END");
                break;
            case "oracle":
                ctx.Exec(@"CREATE OR REPLACE PROCEDURE conf_proc(a IN NUMBER, b OUT NUMBER, c OUT VARCHAR2) AS
                    rc SYS_REFCURSOR;
                    BEGIN b := a * 2; c := 'done'; OPEN rc FOR SELECT a AS a FROM DUAL; DBMS_SQL.RETURN_RESULT(rc); END;");
                break;
        }

        using var cmd = ctx.Conn.CreateCommand();
        cmd.CommandText = "conf_proc";
        ctx.T.Do("set StoredProcedure", () => cmd.CommandType = CommandType.StoredProcedure);
        if (ctx.Db.IsSqlite) return;
        var a = cmd.CreateParameter(); a.ParameterName = ctx.Db.IsSqlServer ? "@a" : "a"; a.Value = 21; cmd.Parameters.Add(a);
        var b = cmd.CreateParameter(); b.ParameterName = ctx.Db.IsSqlServer ? "@b" : "b"; b.DbType = DbType.Int32;
        b.Direction = ctx.Db.IsPostgres ? ParameterDirection.InputOutput : ParameterDirection.Output;
        if (ctx.Db.IsPostgres) b.Value = DBNull.Value;
        cmd.Parameters.Add(b);
        var c = cmd.CreateParameter(); c.ParameterName = ctx.Db.IsSqlServer ? "@c" : "c"; c.DbType = DbType.String; c.Size = 20;
        c.Direction = ctx.Db.IsPostgres ? ParameterDirection.InputOutput : ParameterDirection.Output;
        if (ctx.Db.IsPostgres) c.Value = DBNull.Value;
        cmd.Parameters.Add(c);
        DbParameter? ret = null;
        if (ctx.Db.IsSqlServer)
        {
            ret = cmd.CreateParameter(); ret.ParameterName = "@RETURN_VALUE"; ret.Direction = ParameterDirection.ReturnValue; ret.DbType = DbType.Int32;
            cmd.Parameters.Add(ret);
        }

        await ctx.T.TryAsync("proc nonquery", async () => await cmd.ExecuteNonQueryAsync());
        ctx.T.Value("out b", b.Value);
        ctx.T.Value("out c", c.Value);
        if (ret is not null) ctx.T.Value("return", ret.Value);

        b.Value = DBNull.Value;
        c.Value = DBNull.Value;
        await ctx.T.DoAsync("proc reader", async () =>
        {
            using var r = await cmd.ExecuteReaderAsync();
            ctx.T.Value("out b before close", b.Value);
            ctx.T.Reader("proc reader", r);
        });
        ctx.T.Value("out b after close", b.Value);
        ctx.T.Value("out c after close", c.Value);
        if (ret is not null) ctx.T.Value("return after close", ret.Value);

        // Output parameter on a plain text command (SQL Server, and an anonymous PL/SQL block on Oracle).
        if (ctx.Db.IsOracle)
        {
            using var t = ctx.Cmd("BEGIN :o := 99; END;");
            var o = t.CreateParameter(); o.ParameterName = "o"; o.DbType = DbType.Int32; o.Direction = ParameterDirection.Output;
            t.Parameters.Add(o);
            await ctx.T.TryAsync("text output nonquery", async () => await t.ExecuteNonQueryAsync());
            ctx.T.Value("text output", o.Value);

            using var f = ctx.Cmd("BEGIN :r := UPPER(:s); END;");
            var r = f.CreateParameter(); r.ParameterName = "r"; r.DbType = DbType.String; r.Size = 20; r.Direction = ParameterDirection.Output;
            f.Parameters.Add(r);
            var s = f.CreateParameter(); s.ParameterName = "s"; s.Value = "abc"; f.Parameters.Add(s);
            await ctx.T.TryAsync("text output string", async () => await f.ExecuteNonQueryAsync());
            ctx.T.Value("text output string value", r.Value);
        }
        if (ctx.Db.IsSqlServer)
        {
            using var t = ctx.Cmd("SET @o = 99; SELECT 1");
            var o = t.CreateParameter(); o.ParameterName = "@o"; o.DbType = DbType.Int32; o.Direction = ParameterDirection.Output;
            t.Parameters.Add(o);
            await ctx.T.TryAsync("text output scalar", () => t.ExecuteScalarAsync());
            ctx.T.Value("text output", o.Value);
        }
    });
}
