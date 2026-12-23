[![DbProxy-NT: your ADO.NET code, now over HTTPS. From the desktop, mobile and the browser.](https://raw.githubusercontent.com/iceteagroup/system.data.dbproxy/main/docs/images/banner/banner-dark.svg)](https://github.com/iceteagroup/system.data.dbproxy#quick-start)

# IceTeaGroup.DbProxy-NT.Server

**The DbProxy server for ASP.NET Core:** it receives the ADO.NET operations sent by the
[DbProxy-NT](https://www.nuget.org/packages/IceTeaGroup.DbProxy-NT) provider over HTTPS and runs them on your databases with
their own .NET drivers.

Add it to any ASP.NET Core application with two calls, AddDbProxy and MapDbProxy, and reference the drivers you
use: Microsoft.Data.SqlClient, Npgsql, MySqlConnector, Microsoft.Data.Sqlite or Oracle.ManagedDataAccess.Core.

> **Preview release.** Feedback is welcome on GitHub.

![DbProxy: your .NET application uses DbProxy-NT; it sends the ADO.NET operations over HTTPS to a DbProxy server (DbProxy-NT.Server on ASP.NET Core, or Node.js, Java, Docker), which runs them on SQL Server, PostgreSQL, MySQL / MariaDB, Oracle or SQLite with the database's own driver](https://raw.githubusercontent.com/iceteagroup/System.Data.DbProxy/main/docs/images/architecture.svg)

## Quick start (development)

```bash
dotnet new web -n DbServer && cd DbServer
dotnet add package IceTeaGroup.DbProxy-NT.Server --prerelease
dotnet add package Microsoft.Data.Sqlite
```

```csharp
using DbProxy.Server;
using Microsoft.Data.Sqlite;

var builder = WebApplication.CreateBuilder(args);
builder.Services.AddDbProxy(configure: options =>
{
    options.AllowInsecureLoopback = true;   // development only: plain HTTP from localhost
    options.ProviderFactories["sqlite"] = SqliteFactory.Instance;
    options.Targets["demo"] = new DbProxyTarget { Provider = "sqlite", ConnectionString = "Data Source=demo.db" };
});

var app = builder.Build();
app.MapDbProxy("/dbproxy");
app.Run();
```

dotnet run prints the address it listens on; a client then connects with
Server=http://localhost:&lt;port&gt;/dbproxy;Target=demo, using that port.

## Production

Targets come from configuration and hold **no credentials**: every client logs in with its own database user.

```csharp
builder.Services.AddDbProxy(builder.Configuration.GetSection("DbProxy"), options =>
{
    options.ProviderFactories["sqlserver"] = Microsoft.Data.SqlClient.SqlClientFactory.Instance;
});
```

```json
{
  "DbProxy": {
    "AllowedOrigins": [ "https://app.example.com" ],
    "IdleTimeoutSeconds": 300,
    "Targets": {
      "sales": {
        "Provider": "sqlserver",
        "ConnectionString": "Server=sql.internal;Database=Sales;Encrypt=true",
        "AllowedOptions": [ "Application Name" ]
      }
    }
  }
}
```

Requests must arrive over HTTPS (Kestrel with a certificate, or a TLS-terminating reverse proxy listed in
TrustedProxies). A ready-to-run server is the Docker image ghcr.io/iceteagroup/dbproxy-aspnet.

## Highlights

* **Hooks.** Before and after every operation: log it, block it, rewrite the SQL or its parameters, answer it without
  the database, change its result, or route a login to another target.
* **Nothing escapes.** Every failure (database, driver, hook or the service itself) reaches the client as an error;
  none is thrown into your application.
* **Sessions as connections.** Open creates the real connection, Close ends it; idle sessions are closed with
  their transactions rolled back, as a database does when a client vanishes.
* **Limits and CORS.** Request sizes, rows per block, open readers, sessions per client, open attempts per minute,
  command timeouts; an allow-list of browser origins.
* **Exactly once.** A request the client resends after a network failure is answered from a replay cache instead of
  running twice.

The provider names, and the driver package and factory each one needs:

| Provider name | Driver package | Factory |
|---|---|---|
| sqlserver | Microsoft.Data.SqlClient | SqlClientFactory.Instance |
| postgresql | Npgsql | NpgsqlFactory.Instance |
| mysql (also MariaDB) | MySqlConnector | MySqlConnectorFactory.Instance |
| sqlite | Microsoft.Data.Sqlite | SqliteFactory.Instance |
| oracle | Oracle.ManagedDataAccess.Core | OracleClientFactory.Instance |

## Learn more

* [Server guide](https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/SERVER-ASPNET.md): options, TLS,
  Docker, logging
* [Hooks](https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/HOOKS.md)
* [Security model and operator checklist](https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/SECURITY.md)
* [Source, issues and the protocol specification](https://github.com/iceteagroup/System.Data.DbProxy)

Created by Gianluca Pivato (Ice Tea Group), developed together with Claude (Anthropic's AI model). Copyright (c) Ice Tea Group LLC, MIT license.
