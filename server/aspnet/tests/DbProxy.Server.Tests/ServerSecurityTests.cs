// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

extern alias client;
using System.Net;
using DbProxy.Server;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using Xunit;
using DbProxyConnection = client::System.Data.DbProxy.DbProxyConnection;
using DbProxyException = client::System.Data.DbProxy.DbProxyException;

namespace DbProxy.Server.Tests;

/// <summary>Security behaviour of the ASP.NET Core server that needs a specially configured instance.</summary>
public class ServerSecurityTests
{
    private static async Task<(WebApplication App, string Url)> StartAsync(Action<DbProxyServerOptions> configure)
    {
        var builder = WebApplication.CreateSlimBuilder();
        builder.WebHost.UseKestrel(o => o.Listen(IPAddress.Loopback, 0));
        builder.Logging.ClearProviders();
        builder.Services.AddDbProxy(null, o =>
        {
            o.ProviderFactories["sqlite"] = SqliteFactory.Instance;
            o.Targets["lite"] = new DbProxyTarget { Provider = "sqlite", ConnectionString = "Data Source=:memory:" };
            configure(o);
        });
        var app = builder.Build();
        app.MapDbProxy("/dbproxy");
        await app.StartAsync();
        var address = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>()!.Addresses.First();
        return (app, address.Replace("127.0.0.1", "localhost") + "/dbproxy");
    }

    [Fact]
    public async Task PlainHttpIsRefusedUnlessLoopbackIsExplicitlyAllowed()
    {
        var (app, url) = await StartAsync(o => o.AllowInsecureLoopback = false);
        await using var _ = app;
        await using var c = new DbProxyConnection($"Server={url};Target=lite");
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => c.OpenAsync());
        Assert.Equal("DbProxy accepts HTTPS requests only.", ex.Message);
    }

    [Fact]
    public async Task OpenAttemptsArePerClientRateLimited()
    {
        var (app, url) = await StartAsync(o =>
        {
            o.AllowInsecureLoopback = true;
            o.Limits.MaxOpenAttemptsPerMinute = 3;
        });
        await using var _ = app;
        for (var i = 0; i < 3; i++)
        {
            await using var ok = new DbProxyConnection($"Server={url};Target=lite");
            await ok.OpenAsync();
        }
        await using var c = new DbProxyConnection($"Server={url};Target=lite");
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => c.OpenAsync());
        Assert.Equal("limit", ex.Kind);
    }

    [Fact]
    public async Task SessionsPerClientAreLimited()
    {
        var (app, url) = await StartAsync(o =>
        {
            o.AllowInsecureLoopback = true;
            o.Limits.MaxSessionsPerClient = 2;
        });
        await using var _ = app;
        await using var a = new DbProxyConnection($"Server={url};Target=lite");
        await using var b = new DbProxyConnection($"Server={url};Target=lite");
        await a.OpenAsync();
        await b.OpenAsync();
        await using var c = new DbProxyConnection($"Server={url};Target=lite");
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => c.OpenAsync());
        Assert.Equal("limit", ex.Kind);
        await a.CloseAsync();
        await c.OpenAsync(); // a slot is free again
    }

    [Theory]
    [InlineData("Data Source")]
    [InlineData("Host")]
    [InlineData("Password")]
    [InlineData("Integrated Security")]
    public async Task UnsafeAllowListedOptionsStopTheServerAtStartup(string option)
    {
        var ex = await Assert.ThrowsAnyAsync<Exception>(() => StartAsync(o => o.Targets["lite"].AllowedOptions.Add(option)));
        Assert.Contains(option, (ex as OptionsValidationException)?.Message ?? ex.ToString());
    }

    [Fact]
    public async Task OpenReadersPerSessionAreLimited()
    {
        var (app, url) = await StartAsync(o =>
        {
            o.AllowInsecureLoopback = true;
            o.Limits.MaxOpenReadersPerSession = 2;
        });
        await using var _ = app;
        await using var c = new DbProxyConnection($"Server={url};Target=lite");
        await c.OpenAsync();
        var readers = new List<System.Data.Common.DbDataReader>();
        for (var i = 0; i < 2; i++)
        {
            var cmd = c.CreateCommand();
            cmd.CommandText = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 1000) SELECT i FROM n";
            readers.Add(await cmd.ExecuteReaderAsync());
        }
        var third = c.CreateCommand();
        third.CommandText = "SELECT 1";
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => third.ExecuteReaderAsync());
        Assert.Equal("limit", ex.Kind);
        await readers[0].DisposeAsync();
        await using var ok = await third.ExecuteReaderAsync(); // a slot is free again
    }

    [Fact]
    public async Task ChangeDatabaseIsRefusedUnlessAllowed()
    {
        var (app, url) = await StartAsync(o => o.AllowInsecureLoopback = true);
        await using var _ = app;
        await using var c = new DbProxyConnection($"Server={url};Target=lite");
        await c.OpenAsync();
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => c.ChangeDatabaseAsync("other"));
        Assert.Equal("target", ex.Kind);
    }
}
