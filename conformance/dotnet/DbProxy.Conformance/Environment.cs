// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.Common;
using System.Data.DbProxy;
using System.Net;
using System.Text.Json;
using DbProxy.Server;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.Data.SqlClient;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using MySqlConnector;
using Npgsql;
using Oracle.ManagedDataAccess.Client;

namespace DbProxy.Conformance;

/// <summary>A database of the suite: how to reach it natively (reference) and through DbProxy.</summary>
public sealed class Db
{
    public required string Name { get; init; }
    public required string Provider { get; init; }
    public required string NativeConnectionString { get; init; }
    public required string ServerConnectionString { get; init; }
    public string? User { get; init; }
    public string? Password { get; init; }
    public string? UnavailableReason { get; set; }

    public bool IsSqlite => Provider == "sqlite";
    public bool IsPostgres => Provider == "postgresql";
    public bool IsSqlServer => Provider == "sqlserver";
    public bool IsMySql => Provider == "mysql";
    public bool IsOracle => Provider == "oracle";

    public DbConnection CreateNative() => Provider switch
    {
        "sqlite" => new SqliteConnection(NativeConnectionString),
        "postgresql" => new NpgsqlConnection(NativeConnectionString),
        "sqlserver" => new SqlConnection(NativeConnectionString),
        "mysql" => new MySqlConnection(NativeConnectionString),
        "oracle" => new OracleConnection(NativeConnectionString),
        _ => throw new InvalidOperationException(Provider),
    };

    public DbProviderFactory NativeFactory => Provider switch
    {
        "sqlite" => SqliteFactory.Instance,
        "postgresql" => NpgsqlFactory.Instance,
        "sqlserver" => SqlClientFactory.Instance,
        "mysql" => MySqlConnectorFactory.Instance,
        "oracle" => OracleClientFactory.Instance,
        _ => throw new InvalidOperationException(Provider),
    };

    public DbConnection CreateProxy(string? extra = null)
    {
        var b = new DbProxyConnectionStringBuilder
        {
            Server = ConformanceEnvironment.ServerUrl,
            Target = Name,
        };
        if (User is not null) b.UserID = User;
        if (Password is not null) b.Password = Password;
        var cs = b.ConnectionString;
        if (extra is not null) cs += ";" + extra;
        return new DbProxyConnection(cs);
    }

    public override string ToString() => Name;
}

/// <summary>Configuration and the server under test, shared by all tests of the process.</summary>
public static class ConformanceEnvironment
{
    private static readonly Lazy<Task> s_init = new(InitializeAsync);
    private static WebApplication? s_app;

    public static string ServerUrl { get; private set; } = string.Empty;
    public static string ServerName { get; private set; } = string.Empty;
    public static int IdleTimeoutSeconds { get; private set; } = 8;
    public static string Password { get; private set; } = string.Empty;
    public static Dictionary<string, Db> Databases { get; } = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>Names of the databases enabled for this run (DBPROXY_DATABASES, default all five).</summary>
    public static IEnumerable<string> DatabaseNames
    {
        get
        {
            var env = System.Environment.GetEnvironmentVariable("DBPROXY_DATABASES");
            return string.IsNullOrWhiteSpace(env)
                ? new[] { "sqlite", "postgresql", "sqlserver", "mysql", "oracle" }
                : env.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        }
    }

    public static Task EnsureInitializedAsync() => s_init.Value;

    private static string ConfigPath()
    {
        var env = System.Environment.GetEnvironmentVariable("DBPROXY_CONFORMANCE_CONFIG");
        if (!string.IsNullOrEmpty(env)) return env;
        return Path.Combine(AppContext.BaseDirectory, "conformance.json");
    }

    private static async Task InitializeAsync()
    {
        // Network faults are injected per test (FaultPlan); without a plan the handler is a pass-through.
        DbProxyPlatform.HttpMessageHandlerFactory ??= () => new FaultInjectingHandler();
        using var doc = JsonDocument.Parse(await File.ReadAllTextAsync(ConfigPath()));
        var root = doc.RootElement;
        Password = System.Environment.GetEnvironmentVariable("DBPROXY_TEST_PASSWORD") ?? root.GetProperty("password").GetString()!;
        IdleTimeoutSeconds = root.GetProperty("idleTimeoutSeconds").GetInt32();
        // DBPROXY_DATABASE_NAME isolates concurrent runs (one database per server under test).
        var databaseOverride = System.Environment.GetEnvironmentVariable("DBPROXY_DATABASE_NAME");
        string Database(JsonElement e) => string.IsNullOrEmpty(databaseOverride) ? e.GetProperty("database").GetString()! : databaseOverride;
        foreach (var t in root.GetProperty("targets").EnumerateObject())
        {
            var e = t.Value;
            var provider = e.GetProperty("provider").GetString()!;
            string native, server;
            string? user = e.TryGetProperty("user", out var u) ? u.GetString() : null;
            switch (provider)
            {
                case "sqlite":
                {
                    var file = System.Environment.GetEnvironmentVariable("DBPROXY_SQLITE_FILE")
                        ?? (string.IsNullOrEmpty(databaseOverride) ? e.GetProperty("file").GetString()! : $"/tmp/dbproxy-conformance/{databaseOverride}.db");
                    Directory.CreateDirectory(Path.GetDirectoryName(file)!);
                    native = server = $"Data Source={file}";
                    user = null;
                    break;
                }
                case "postgresql":
                    server = $"Host={e.GetProperty("host").GetString()};Port={e.GetProperty("port").GetInt32()};Database={Database(e)}";
                    native = server + $";Username={user};Password={Password}";
                    break;
                case "sqlserver":
                    server = $"Server={e.GetProperty("host").GetString()},{e.GetProperty("port").GetInt32()};Database={Database(e)};TrustServerCertificate=true";
                    native = server + $";User ID={user};Password={Password}";
                    break;
                case "mysql":
                    server = $"Server={e.GetProperty("host").GetString()};Port={e.GetProperty("port").GetInt32()};Database={Database(e)}";
                    native = server + $";User ID={user};Password={Password}";
                    break;
                case "oracle":
                    // Oracle has no databases inside an instance in the sense of the others: each run uses its own
                    // schema, i.e. its own user, named like the database of the other targets.
                    user = Database(e);
                    // Self Tuning (ODP.NET's default with pooling) caches statements per pooled connection, so the
                    // outcome of re-running a statement with other parameter types depends on what that pooled
                    // connection ran before (ORA-24449). The suite turns it off on both sides.
                    server = $"Data Source={e.GetProperty("host").GetString()}:{e.GetProperty("port").GetInt32()}/{e.GetProperty("service").GetString()};Self Tuning=false";
                    native = server + $";User Id={user};Password={Password}";
                    break;
                default:
                    throw new InvalidOperationException("Unknown provider " + provider);
            }
            Databases[t.Name] = new Db
            {
                Name = t.Name,
                Provider = provider,
                NativeConnectionString = native,
                ServerConnectionString = server,
                User = user,
                Password = provider == "sqlite" ? null : Password,
            };
        }

        // Which databases are reachable? Unreachable ones are skipped with the reason.
        foreach (var db in Databases.Values)
        {
            if (!DatabaseNames.Contains(db.Name, StringComparer.OrdinalIgnoreCase))
            {
                db.UnavailableReason = "not selected (DBPROXY_DATABASES)";
                continue;
            }
            try
            {
                await using var c = db.CreateNative();
                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
                await c.OpenAsync(cts.Token);
            }
            catch (Exception ex)
            {
                db.UnavailableReason = $"database not reachable: {ex.GetType().Name}: {ex.Message}";
            }
        }

        var url = System.Environment.GetEnvironmentVariable("DBPROXY_SERVER_URL");
        if (!string.IsNullOrEmpty(url))
        {
            ServerUrl = url;
            ServerName = System.Environment.GetEnvironmentVariable("DBPROXY_SERVER_NAME") ?? "external";
        }
        else
        {
            await StartInProcessServerAsync(root);
            ServerName = "aspnet (in-process)";
        }
    }

    private static async Task StartInProcessServerAsync(JsonElement root)
    {
        var builder = WebApplication.CreateSlimBuilder();
        builder.WebHost.UseKestrel(o => o.Listen(IPAddress.Loopback, 0));
        builder.Logging.ClearProviders();
        builder.Services.AddDbProxy(null, o =>
        {
            o.AllowInsecureLoopback = true;
            o.IdleTimeoutSeconds = IdleTimeoutSeconds;
            o.ProviderFactories["sqlite"] = SqliteFactory.Instance;
            o.ProviderFactories["postgresql"] = NpgsqlFactory.Instance;
            o.ProviderFactories["sqlserver"] = SqlClientFactory.Instance;
            o.ProviderFactories["mysql"] = MySqlConnectorFactory.Instance;
            o.ProviderFactories["oracle"] = OracleClientFactory.Instance;
            var allowed = root.GetProperty("allowedOptions");
            foreach (var origin in root.GetProperty("allowedOrigins").EnumerateArray()) o.AllowedOrigins.Add(origin.GetString()!);
            var allowChange = root.GetProperty("allowChangeDatabase").GetBoolean();
            foreach (var db in Databases.Values)
            {
                var target = new DbProxyTarget { Provider = db.Provider, ConnectionString = db.ServerConnectionString, AllowChangeDatabase = allowChange };
                if (allowed.TryGetProperty(db.Name, out var list))
                {
                    foreach (var item in list.EnumerateArray()) target.AllowedOptions.Add(item.GetString()!);
                }
                o.Targets[db.Name] = target;
            }
        });
        var app = builder.Build();
        app.MapDbProxy("/dbproxy");
        await app.StartAsync();
        var address = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>()!.Addresses.First();
        ServerUrl = address.Replace("127.0.0.1", "localhost") + "/dbproxy";
        s_app = app;
    }
}
