// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.Common;
using System.Runtime.CompilerServices;
using System.Text;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>What a scenario works with: the connection under test and the trace it records into.</summary>
public sealed class Ctx
{
    public Ctx(Db db, DbConnection connection, bool isProxy, Trace trace)
    {
        Db = db;
        Conn = connection;
        IsProxy = isProxy;
        T = trace;
    }

    public Db Db { get; }
    public DbConnection Conn { get; }
    public bool IsProxy { get; }
    public Trace T { get; }

    public DbCommand Cmd(string sql, params (string Name, object? Value)[] parameters)
    {
        var c = Conn.CreateCommand();
        c.CommandText = sql;
        foreach (var (name, value) in parameters)
        {
            var p = c.CreateParameter();
            p.ParameterName = name;
            p.Value = value;
            c.Parameters.Add(p);
        }
        return c;
    }

    public int Exec(string sql)
    {
        using var c = Cmd(sql);
        return c.ExecuteNonQuery();
    }

    /// <summary>Executes statements one by one, ignoring errors (cleanup such as DROP of missing objects).</summary>
    public void ExecQuiet(params string[] statements)
    {
        foreach (var s in statements)
        {
            try { Exec(s); } catch (Exception) { }
        }
    }

    /// <summary>A fresh connection of the same kind (native or proxy) as the one under test.</summary>
    public DbConnection NewConnection(string? extra = null) => IsProxy ? Db.CreateProxy(extra) : Db.CreateNative();

    /// <summary>Picks the SQL for the current database.</summary>
    public string Sql(string? sqlite = null, string? postgresql = null, string? sqlserver = null, string? mysql = null, string? oracle = null)
        => Db.Provider switch
        {
            "sqlite" => sqlite,
            "postgresql" => postgresql,
            "sqlserver" => sqlserver,
            "mysql" => mysql,
            "oracle" => oracle,
            _ => null,
        } ?? throw new InvalidOperationException("No SQL for " + Db.Provider);

    public string DropTable(string name) => DropTableSql(Db, name);

    public static string DropTableSql(Db db, string name) => db.Provider switch
    {
        "sqlserver" => $"IF OBJECT_ID('{name}') IS NOT NULL DROP TABLE {name}",
        "oracle" => $"DROP TABLE IF EXISTS {name} PURGE",
        _ => $"DROP TABLE IF EXISTS {name}",
    };

    /// <summary>
    /// Several statements as one command. Oracle runs one statement per command: there the statements become a PL/SQL
    /// block that returns each query as an implicit result set (DBMS_SQL.RETURN_RESULT).
    /// </summary>
    public string Script(params string[] statements) => ScriptSql(Db, statements);

    public static string ScriptSql(Db db, params string[] statements)
    {
        if (!db.IsOracle) return string.Join(";\n", statements);
        var sb = new StringBuilder("DECLARE\n");
        var queries = 0;
        foreach (var s in statements) if (IsQuery(s)) sb.Append($"  c{++queries} SYS_REFCURSOR;\n");
        sb.Append("BEGIN\n");
        queries = 0;
        foreach (var s in statements)
        {
            if (IsQuery(s))
            {
                queries++;
                sb.Append($"  OPEN c{queries} FOR {s};\n  DBMS_SQL.RETURN_RESULT(c{queries});\n");
            }
            else
            {
                sb.Append($"  {s};\n");
            }
        }
        return sb.Append("END;").ToString();
    }

    private static bool IsQuery(string sql)
    {
        var s = sql.TrimStart();
        return s.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase) || s.StartsWith("WITH", StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>A named parameter marker in SQL text: ':name' for Oracle, '@name' for the others.</summary>
    public string P(string name) => (Db.IsOracle ? ":" : "@") + name;
}

public abstract class ConformanceTest
{
    public static TheoryData<string> AllDatabases => new() { "sqlite", "postgresql", "sqlserver", "mysql", "oracle" };

    /// <summary>Returns the database, or skips the test (with the reason) when it is not available.</summary>
    protected static async Task<Db> RequireAsync(string name)
    {
        await ConformanceEnvironment.EnsureInitializedAsync();
        var db = ConformanceEnvironment.Databases[name];
        if (db.UnavailableReason is not null) Assert.Skip($"{name}: {db.UnavailableReason}");
        return db;
    }

    /// <summary>Runs the scenario on the native reference driver and through DbProxy and compares the traces.</summary>
    protected static async Task Compare(string database, Func<Ctx, Task> scenario, [CallerMemberName] string test = "", bool open = true)
    {
        var db = await RequireAsync(database);
        var native = await RunAsync(db, scenario, isProxy: false, open);
        var proxy = await RunAsync(db, scenario, isProxy: true, open);
        Save(test, db, native, proxy);
        AssertSame(native, proxy, $"{test} on {db.Name} via {ConformanceEnvironment.ServerName}");
    }

    private static async Task<Trace> RunAsync(Db db, Func<Ctx, Task> scenario, bool isProxy, bool open)
    {
        var trace = new Trace(db.Provider);
        await using var conn = isProxy ? db.CreateProxy() : db.CreateNative();
        if (open) await conn.OpenAsync();
        await scenario(new Ctx(db, conn, isProxy, trace));
        return trace;
    }

    private static void Save(string test, Db db, Trace native, Trace proxy)
    {
        var dir = System.Environment.GetEnvironmentVariable("DBPROXY_TRACE_DIR") ?? Path.Combine(AppContext.BaseDirectory, "traces");
        dir = Path.Combine(dir, db.Name);
        Directory.CreateDirectory(dir);
        File.WriteAllLines(Path.Combine(dir, test + ".native.txt"), native.Lines);
        File.WriteAllLines(Path.Combine(dir, test + ".proxy.txt"), proxy.Lines);
    }

    public static void AssertSame(Trace expected, Trace actual, string what)
    {
        var n = Math.Max(expected.Lines.Count, actual.Lines.Count);
        var diffs = new List<int>();
        for (var i = 0; i < n; i++)
        {
            var e = i < expected.Lines.Count ? expected.Lines[i] : "<missing>";
            var a = i < actual.Lines.Count ? actual.Lines[i] : "<missing>";
            if (e != a) diffs.Add(i);
        }
        if (diffs.Count == 0) return;
        var sb = new StringBuilder();
        sb.AppendLine($"{what}: {diffs.Count} of {n} lines differ (native reference vs DbProxy).");
        foreach (var i in diffs.Take(40))
        {
            sb.AppendLine($"  [{i}] native: {(i < expected.Lines.Count ? expected.Lines[i] : "<missing>")}");
            sb.AppendLine($"  [{i}] proxy : {(i < actual.Lines.Count ? actual.Lines[i] : "<missing>")}");
        }
        Assert.Fail(sb.ToString());
    }
}
