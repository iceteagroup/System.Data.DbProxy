// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Standalone DbProxy service: Kestrel + the DbProxy endpoints + the five reference drivers.
// Configuration: appsettings.json section "DbProxy" (targets, limits, CORS), environment variables
// (DbProxy__Targets__main__ConnectionString=...), or the command line. Kestrel HTTPS: section "Kestrel".
using System.Net;
using DbProxy.Server;
using Microsoft.AspNetCore.HttpOverrides;
using Microsoft.Data.SqlClient;
using Microsoft.Data.Sqlite;
using MySqlConnector;
using Npgsql;
using Oracle.ManagedDataAccess.Client;

var builder = WebApplication.CreateBuilder(args);
builder.Services.AddDbProxy(builder.Configuration.GetSection("DbProxy"), options =>
{
    options.ProviderFactories["sqlite"] = SqliteFactory.Instance;
    options.ProviderFactories["postgresql"] = NpgsqlFactory.Instance;
    options.ProviderFactories["sqlserver"] = SqlClientFactory.Instance;
    options.ProviderFactories["mysql"] = MySqlConnectorFactory.Instance;
    options.ProviderFactories["oracle"] = OracleClientFactory.Instance;
});

// Behind a TLS-terminating reverse proxy: trust X-Forwarded-Proto/-For only from the listed proxy addresses.
var trustedProxies = builder.Configuration.GetSection("DbProxy:TrustedProxies").Get<string[]>() ?? Array.Empty<string>();
if (trustedProxies.Length > 0)
{
    builder.Services.Configure<ForwardedHeadersOptions>(o =>
    {
        o.ForwardedHeaders = ForwardedHeaders.XForwardedProto | ForwardedHeaders.XForwardedFor;
        o.KnownProxies.Clear();
        o.KnownIPNetworks.Clear();
        // An address (10.0.0.5) or, for containers whose proxy address is not fixed, a network (172.16.0.0/12).
        foreach (var p in trustedProxies)
        {
            if (p.Contains('/')) o.KnownIPNetworks.Add(System.Net.IPNetwork.Parse(p));
            else o.KnownProxies.Add(IPAddress.Parse(p));
        }
    });
}

var app = builder.Build();
if (trustedProxies.Length > 0) app.UseForwardedHeaders();
var basePath = builder.Configuration["DbProxy:BasePath"] ?? "/dbproxy";
app.MapDbProxy(basePath);
app.Run();
