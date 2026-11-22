// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

extern alias client;
using System.Collections.Concurrent;
using System.Data;
using System.Data.Common;
using System.Net;
using DbProxy.Server;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Xunit;
using DbProxyConnection = client::System.Data.DbProxy.DbProxyConnection;
using DbProxyException = client::System.Data.DbProxy.DbProxyException;

namespace DbProxy.Server.Tests;

/// <summary>Hooks: before/after every operation, take over, reject, override, chain; exceptions reach the client.</summary>
public class HookTests
{
    private static async Task<(WebApplication App, string Url)> StartAsync(Action<DbProxyServerOptions> configure, Action<IServiceCollection>? services = null)
    {
        var builder = WebApplication.CreateSlimBuilder();
        builder.WebHost.UseKestrel(o => o.Listen(IPAddress.Loopback, 0));
        builder.Logging.ClearProviders();
        builder.Services.AddDbProxy(null, o =>
        {
            o.AllowInsecureLoopback = true;
            o.ProviderFactories["sqlite"] = SqliteFactory.Instance;
            o.Targets["lite"] = new DbProxyTarget { Provider = "sqlite", ConnectionString = "Data Source=:memory:" };
            o.Targets["other"] = new DbProxyTarget { Provider = "sqlite", ConnectionString = "Data Source=:memory:" };
            configure(o);
        });
        services?.Invoke(builder.Services);
        var app = builder.Build();
        app.MapDbProxy("/dbproxy");
        await app.StartAsync();
        var address = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>()!.Addresses.First();
        return (app, address.Replace("127.0.0.1", "localhost") + "/dbproxy");
    }

    private static async Task<DbProxyConnection> OpenAsync(string url, string target = "lite", string? user = null)
    {
        var c = new DbProxyConnection($"Server={url};Target={target}" + (user is null ? "" : $";User ID={user}"));
        await c.OpenAsync();
        return c;
    }

    private static async Task<object?> ScalarAsync(DbConnection c, string sql)
    {
        await using var cmd = c.CreateCommand();
        cmd.CommandText = sql;
        return await cmd.ExecuteScalarAsync();
    }

    [Fact]
    public async Task BeforeCanRejectWithMessageNumberAndSqlState()
    {
        var (app, url) = await StartAsync(o => o.Hooks.Before(DbProxyOperation.Execute, ctx =>
        {
            if (ctx.Command!.CommandText.Contains("DROP", StringComparison.OrdinalIgnoreCase)) ctx.Reject("DDL is not allowed here.", 50001, "42000");
            return default;
        }));
        await using var _ = app;
        await using var c = await OpenAsync(url);
        Assert.Equal(1L, await ScalarAsync(c, "SELECT 1"));
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => ScalarAsync(c, "DROP TABLE x"));
        Assert.Equal("rejected", ex.Kind);
        Assert.Equal("DDL is not allowed here.", ex.Message);
        Assert.Equal(50001, ex.Number);
        Assert.Equal("42000", ex.SqlState);
        Assert.Equal(1L, await ScalarAsync(c, "SELECT 1")); // the session is still usable
    }

    [Fact]
    public async Task BeforeCanChangeTheCommandAndItsParameters()
    {
        var (app, url) = await StartAsync(o => o.Hooks.Before(DbProxyOperation.Execute, ctx =>
        {
            ctx.Command!.CommandText = ctx.Command.CommandText.Replace("@x", "@x * 10");
            return default;
        }));
        await using var _ = app;
        await using var c = await OpenAsync(url);
        await using var cmd = c.CreateCommand();
        cmd.CommandText = "SELECT @x";
        cmd.Parameters.AddWithValue("@x", 4);
        Assert.Equal(40L, await cmd.ExecuteScalarAsync());
    }

    [Fact]
    public async Task BeforeCanTakeOverWithASyntheticReaderScalarOrCount()
    {
        var (app, url) = await StartAsync(o => o.Hooks.Before(DbProxyOperation.Execute, ctx =>
        {
            if (ctx.Command!.CommandText != "virtual") return default;
            ctx.Handled = true;
            switch (ctx.ExecuteMode)
            {
                case DbProxyExecuteMode.NonQuery:
                    ctx.Result = 7;
                    break;
                case DbProxyExecuteMode.Scalar:
                    ctx.Result = "from hook";
                    break;
                default:
                    var t = new DataTable();
                    t.Columns.Add("id", typeof(int));
                    t.Columns.Add("name", typeof(string));
                    t.Rows.Add(1, "alpha");
                    t.Rows.Add(2, "beta");
                    ctx.Result = t.CreateDataReader();
                    break;
            }
            return default;
        }));
        await using var _ = app;
        await using var c = await OpenAsync(url);
        await using var cmd = c.CreateCommand();
        cmd.CommandText = "virtual";
        Assert.Equal(7, await cmd.ExecuteNonQueryAsync());
        Assert.Equal("from hook", await cmd.ExecuteScalarAsync());
        await using var r = await cmd.ExecuteReaderAsync();
        var rows = new List<string>();
        while (await r.ReadAsync()) rows.Add($"{r.GetInt32(0)}:{r.GetString(1)}");
        Assert.Equal(new[] { "1:alpha", "2:beta" }, rows);
        Assert.Equal(typeof(int), r.GetFieldType(0));
    }

    [Fact]
    public async Task AfterCanOverrideCancelOrRecover()
    {
        var (app, url) = await StartAsync(o => o.Hooks.After(DbProxyOperation.Execute, ctx =>
        {
            var sql = ctx.Command!.CommandText;
            if (sql == "SELECT 2") ctx.Result = 20L;                                   // override a result
            if (sql == "SELECT 3") ctx.Reject("Cancelled after execution.");          // cancel a success
            if (sql == "SELEC 4" && ctx.Exception is not null)                         // recover from a failure
            {
                ctx.Exception = null;
                ctx.Result = 4L;
            }
            return default;
        }));
        await using var _ = app;
        await using var c = await OpenAsync(url);
        Assert.Equal(20L, await ScalarAsync(c, "SELECT 2"));
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => ScalarAsync(c, "SELECT 3"));
        Assert.Equal("rejected", ex.Kind);
        Assert.Equal(4L, await ScalarAsync(c, "SELEC 4"));
        var native = await Assert.ThrowsAsync<DbProxyException>(() => ScalarAsync(c, "SELEC 5"));
        Assert.Equal("database", native.Kind); // unhandled failures still carry the database's own error
    }

    [Fact]
    public async Task HandlersChainInOrderAndTheFirstTakeOverWins()
    {
        var log = new ConcurrentQueue<string>();
        var (app, url) = await StartAsync(o => o.Hooks
            .Before(DbProxyOperation.Execute, ctx => { log.Enqueue("before1"); return default; })
            .Before(DbProxyOperation.Execute, ctx => { log.Enqueue("before2"); ctx.Handled = true; ctx.Result = 99L; return default; })
            .Before(DbProxyOperation.Execute, ctx => { log.Enqueue("before3"); return default; })
            .After(DbProxyOperation.Execute, ctx => { log.Enqueue("after1:" + ctx.Result); ctx.Result = (long)ctx.Result! + 1; return default; })
            .After(DbProxyOperation.Execute, ctx => { log.Enqueue("after2:" + ctx.Result); return default; }));
        await using var _ = app;
        await using var c = await OpenAsync(url);
        Assert.Equal(100L, await ScalarAsync(c, "SELECT 1"));
        Assert.Equal(new[] { "before1", "before2", "after1:99", "after2:100" }, log.ToArray());
    }

    [Fact]
    public async Task OpenHooksCanRejectRouteAndKeepSessionState()
    {
        var (app, url) = await StartAsync(o => o.Hooks
            .Before(DbProxyOperation.Open, ctx =>
            {
                if (ctx.OpenRequest!.UserName == "mallory") ctx.Reject("User not allowed.");
                if (ctx.OpenRequest.TargetName == "alias") ctx.OpenRequest.TargetName = "other"; // routing
                ctx.SessionItems["tenant"] = "acme";
                return default;
            })
            .Before(DbProxyOperation.Execute, ctx =>
            {
                ctx.Command!.CommandText = $"SELECT '{ctx.SessionItems["tenant"]}:{ctx.TargetName}'";
                return default;
            }));
        await using var _ = app;
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => OpenAsync(url, user: "mallory"));
        Assert.Equal("rejected", ex.Kind);
        await using var c = await OpenAsync(url, target: "alias");
        Assert.Equal("acme:other", await ScalarAsync(c, "SELECT 1"));
        Assert.Equal("other", c.DataSource);
    }

    [Fact]
    public async Task EveryOperationIsVisibleAndSessionEndIsNotified()
    {
        var log = new ConcurrentQueue<string>();
        var ended = new TaskCompletionSource<string>();
        var (app, url) = await StartAsync(o => o.Hooks
            .After(DbProxyOperation.All & ~DbProxyOperation.SessionEnded, ctx =>
            {
                log.Enqueue($"{ctx.Operation}{(ctx.Exception is null ? "" : "!")}");
                return default;
            })
            .After(DbProxyOperation.SessionEnded, ctx => { ended.TrySetResult(ctx.SessionEndReason!); return default; }));
        await using var _ = app;
        var c = await OpenAsync(url);
        await using (var tx = await c.BeginTransactionAsync())
        {
            await using var cmd = c.CreateCommand();
            cmd.Transaction = (client::System.Data.DbProxy.DbProxyTransaction)tx;
            cmd.CommandText = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 500) SELECT i FROM n";
            await using (var r = await cmd.ExecuteReaderAsync())
            {
                while (await r.ReadAsync()) { }
            }
            await tx.CommitAsync();
        }
        await c.CloseAsync();
        Assert.Equal("closed by client", await ended.Task.WaitAsync(TimeSpan.FromSeconds(10)));
        Assert.Equal(new[] { "Open", "BeginTransaction", "Execute", "Fetch", "Fetch", "CloseReader", "Commit", "Close" }, log.ToArray());
    }

    [Fact]
    public async Task ExceptionsThrownByHooksReachTheClient()
    {
        var (app, url) = await StartAsync(o => o.Hooks.Before(DbProxyOperation.Execute, ctx => ctx.Command!.CommandText switch
        {
            "boom" => throw new ApplicationException("custom failure in a hook"),
            "invalid" => throw new InvalidOperationException("not now"),
            _ => default,
        }));
        await using var _ = app;
        await using var c = await OpenAsync(url);
        var server = await Assert.ThrowsAsync<DbProxyException>(() => ScalarAsync(c, "boom"));
        Assert.Equal("server", server.Kind);
        Assert.Equal("custom failure in a hook", server.Message);
        Assert.Equal("System.ApplicationException", server.ProviderExceptionType);
        await Assert.ThrowsAsync<InvalidOperationException>(() => ScalarAsync(c, "invalid"));
        Assert.Equal(1L, await ScalarAsync(c, "SELECT 1"));
    }

    [Fact]
    public async Task ServerErrorDetailsCanBeHidden()
    {
        var (app, url) = await StartAsync(o =>
        {
            o.HideServerErrorDetails = true;
            o.Hooks.Before(DbProxyOperation.Execute, ctx => throw new ApplicationException("secret detail"));
        });
        await using var _ = app;
        await using var c = await OpenAsync(url);
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => ScalarAsync(c, "SELECT 1"));
        Assert.Equal("server", ex.Kind);
        Assert.DoesNotContain("secret", ex.Message);
    }

    private sealed class AuditHook : IDbProxyHook
    {
        public static readonly ConcurrentQueue<string> Log = new();
        public DbProxyOperation Operations => DbProxyOperation.Execute | DbProxyOperation.GetSchema;
        public ValueTask BeforeAsync(DbProxyHookContext context)
        {
            Log.Enqueue("before " + context.Operation);
            return default;
        }
        public ValueTask AfterAsync(DbProxyHookContext context)
        {
            if (context.Operation == DbProxyOperation.GetSchema && context.Result is DataTable t) t.TableName = "audited";
            Log.Enqueue("after " + context.Operation);
            return default;
        }
    }

    [Fact]
    public async Task HookClassesCanBeRegisteredThroughDependencyInjection()
    {
        var (app, url) = await StartAsync(_ => { }, s => s.AddDbProxyHook<AuditHook>());
        await using var _ = app;
        await using var c = await OpenAsync(url);
        await ScalarAsync(c, "SELECT 1");
        var schema = await c.GetSchemaAsync();
        Assert.Equal("audited", schema.TableName);
        Assert.Equal(new[] { "before Execute", "after Execute", "before GetSchema", "after GetSchema" }, AuditHook.Log.ToArray());
    }

    [Fact]
    public async Task TransactionHooksCanChangeTheIsolationLevelOrBlockCommits()
    {
        var (app, url) = await StartAsync(o => o.Hooks
            .Before(DbProxyOperation.BeginTransaction, ctx => { ctx.IsolationLevel = IsolationLevel.Serializable; return default; })
            .Before(DbProxyOperation.Commit, ctx => { ctx.Reject("Read-only service: commits are refused."); return default; }));
        await using var _ = app;
        await using var c = await OpenAsync(url);
        await using var tx = await c.BeginTransactionAsync(IsolationLevel.ReadUncommitted);
        Assert.Equal(IsolationLevel.Serializable, tx.IsolationLevel);
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => tx.CommitAsync());
        Assert.Equal("rejected", ex.Kind);
    }
}
