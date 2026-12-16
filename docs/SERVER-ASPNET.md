# DbProxy ASP.NET Core server

The ASP.NET Core implementation of the DbProxy service (`server/aspnet`), usable as a standalone server or as
middleware in an existing ASP.NET Core application. It executes operations with the five reference ADO.NET drivers
(Microsoft.Data.Sqlite, Npgsql, Microsoft.Data.SqlClient, MySqlConnector, and ODP.NET's fully managed
Oracle.ManagedDataAccess.Core) — or any other `DbProviderFactory` of the same five families.

| Project | Package id | Purpose |
|---|---|---|
| `server/aspnet/src/DbProxy.Server` | `IceTeaGroup.DbProxy-NT.Server` | the service as a library: `AddDbProxy` + `MapDbProxy` (net8.0, net10.0) |
| `server/aspnet/src/DbProxy.Server.Host` | — | standalone server with the five drivers (net10.0) |
| `server/aspnet/tests/DbProxy.Server.Tests` | — | security tests that need a specially configured server |

Nothing is published; `dotnet pack server/aspnet/src/DbProxy.Server` builds the package.

## Conformance status

`conformance/scripts/run-aspnet.sh` builds the standalone host, configures it from `conformance/conformance.json`,
starts it on `http://127.0.0.1:5100` and runs the suite over HTTP: **213 of 214 tests pass, 1 skipped** (SQLite has no
sleep function for the in-flight resend test) on SQLite 3.53, PostgreSQL 16.15, SQL Server 2022 (16.0), MariaDB 10.11
(the suite's MySQL family) and Oracle AI Database 26ai Free 23.26.4 (last run 2026-12-16). The suite also runs with the
server hosted in-process (`dotnet run` in `conformance/dotnet/DbProxy.Conformance`).

## Standalone server

```bash
dotnet run --project server/aspnet/src/DbProxy.Server.Host -c Release
```

Configuration is standard ASP.NET Core configuration (`appsettings.json`, environment variables with `__` separators,
command line). Example `appsettings.json`:

```json
{
  "Kestrel": {
    "Endpoints": {
      "Https": {
        "Url": "https://0.0.0.0:443",
        "Certificate": { "Path": "/etc/dbproxy/cert.pem", "KeyPath": "/etc/dbproxy/key.pem" }
      }
    }
  },
  "DbProxy": {
    "BasePath": "/dbproxy",
    "IdleTimeoutSeconds": 300,
    "AllowedOrigins": [ "https://app.example.com" ],
    "TrustedProxies": [],
    "Limits": { "MaxSessionsPerClient": 32, "MaxOpenAttemptsPerMinute": 30, "MaxCommandTimeoutSeconds": 300 },
    "Targets": {
      "sales": {
        "Provider": "sqlserver",
        "ConnectionString": "Server=sql.internal,1433;Database=Sales;Encrypt=true",
        "AllowedOptions": [ "Application Name" ]
      },
      "reports": {
        "Provider": "postgresql",
        "ConnectionString": "Host=pg.internal;Database=reports;SSL Mode=Require"
      }
    }
  }
}
```

Environment-variable form of the same target: `DbProxy__Targets__sales__Provider=sqlserver`,
`DbProxy__Targets__sales__ConnectionString=...`.

The connection strings contain **no credentials**: user and password come from each client.

## Docker

The image `ghcr.io/iceteagroup/dbproxy-aspnet` is the standalone server (`server/aspnet/Dockerfile`, built from the
repository root). It listens on plain HTTP port 8080 inside the container, as a non-root user, and is configured with
environment variables or a mounted `/app/appsettings.Production.json`:

```bash
docker run -d -p 8080:8080 \
  -e DbProxy__Targets__sales__Provider=sqlserver \
  -e "DbProxy__Targets__sales__ConnectionString=Server=sql.internal;Database=Sales;Encrypt=true" \
  -e DbProxy__AllowedOrigins__0=https://app.example.com \
  -e DbProxy__TrustedProxies__0=172.16.0.0/12 \
  ghcr.io/iceteagroup/dbproxy-aspnet:1.0.0-preview.1
```

The service accepts only HTTPS requests, so either put a TLS-terminating reverse proxy in front and list its address
or network in `TrustedProxies` (as above), or give Kestrel a certificate: mount it and set
`Kestrel__Endpoints__Https__Url=https://+:8443`, `Kestrel__Endpoints__Https__Certificate__Path=/certs/cert.pem` and
`…__KeyPath=/certs/key.pem`. Verified here: the image built and passed the conformance suite (173 of 174, 1 skipped)
with host networking and plain HTTP on loopback; the reverse-proxy and certificate set-ups were not exercised.

## As middleware in an existing application

```csharp
using Microsoft.Data.SqlClient;
using Npgsql;

builder.Services.AddDbProxy(builder.Configuration.GetSection("DbProxy"), options =>
{
    // Register the drivers you ship; the library references none.
    options.ProviderFactories["sqlserver"] = SqlClientFactory.Instance;
    options.ProviderFactories["postgresql"] = NpgsqlFactory.Instance;
});
…
app.MapDbProxy("/dbproxy");       // GET /dbproxy/, POST /dbproxy/v1/{op}, OPTIONS /dbproxy/v1/{op}
```

`MapDbProxy` returns the route group, so the usual endpoint conventions apply (for example `.RequireHost(...)`, rate
limiting, or an authorization policy in front of the service).

## Options

`DbProxyServerOptions` (section `DbProxy`):

| Option | Default | Meaning |
|---|---|---|
| `Targets` | — | the databases, by name (below) |
| `ProviderFactories` | — | code only: `DbProviderFactory` per family `sqlite`, `postgresql`, `sqlserver`, `mysql`, `oracle` |
| `IdleTimeoutSeconds` | 300 | sessions unused this long are closed; open transactions are rolled back |
| `AllowInsecureLoopback` | false | accept plain HTTP from loopback addresses (development only) |
| `AllowedOrigins` | empty | CORS origins allowed to call the service from a browser (`*` allows any) |
| `BindSessionsToClientAddress` | false | a session is usable only from the address that opened it |
| `LogCommandText` | false | log SQL text at Debug level |
| `Limits.MaxRequestBytes` | 16 MiB | larger requests get HTTP 413 |
| `Limits.MaxRowsPerFetch` / `MaxBytesPerFetch` | 65 536 / 8 MiB | caps on a block of rows |
| `Limits.MaxOpenReadersPerSession` | 16 | |
| `Limits.MaxSessionsPerClient` / `MaxSessions` | 32 / 1 000 | HTTP 429 on `open` |
| `Limits.MaxCommandTimeoutSeconds` | 0 (no cap) | caps `CommandTimeout`; 0 from the client becomes this value |
| `Limits.MaxOpenAttemptsPerMinute` | 0 (off) | `open` attempts per client address per minute (HTTP 429) |
| `BasePath` | `/dbproxy` | standalone host only |
| `TrustedProxies` | empty | standalone host only: IP addresses or networks (`172.16.0.0/12`) whose `X-Forwarded-Proto`/`-For` are trusted |

`DbProxyTarget`:

| Option | Default | Meaning |
|---|---|---|
| `Provider` | — | `sqlite`, `postgresql`, `sqlserver`, `mysql` (MariaDB uses `mysql`) or `oracle` (ODP.NET connection string, e.g. `Data Source=ora.internal:1521/ERPPDB`) |
| `ConnectionString` | — | the real database's connection string without credentials |
| `AllowedOptions` | empty | connection-string keywords a client may add (`Application Name`, …) |
| `AllowChangeDatabase` | false | allow `ChangeDatabase` and a client-supplied `Database` option (if allow-listed) |
| `RevealDataSource` | false | report the real `DataSource` instead of the target name |
| `AllowUnsafeOptions` | false | allow-list keywords that choose host/port/file/credentials (refused at startup otherwise) |
| `MaxConnectTimeoutSeconds` | 30 | cap for the client's `Connect Timeout` |

## TLS and reverse proxies

* Terminate TLS in Kestrel (see the example) or in a reverse proxy. With a proxy, list its address in `TrustedProxies`
  so that the service sees `X-Forwarded-Proto: https`; requests that are not HTTPS get 403.
* Verified here: HTTPS through Kestrel with a PEM certificate and key (client pinning that certificate), and 403 for
  plain HTTP when `AllowInsecureLoopback` is off. The `TrustedProxies` path (ASP.NET Core `ForwardedHeaders`) was built
  but **not exercised** with a real proxy.

## Logging

Information level: session opened/closed (8 hex digits of the session id, target name, reason — closed by client,
idle timeout, server shutdown). Error level: unexpected failures of the service itself, with the exception (database
errors are not logged; they go to the client). No credentials are logged; SQL text only with `LogCommandText`.

## Implementation notes

* One SemaphoreSlim per session serialises operations as an ADO.NET connection requires; `cancel` bypasses it.
* Cells are read with `GetValue`; a failure of one value becomes a ValueError for that cell (PROTOCOL.md §10.6).
  PostgreSQL numerics outside `System.Decimal` are read from Npgsql's raw binary value and sent exactly; SQL Server
  decimals outside `System.Decimal` through `SqlDecimal`.
* Errors raised while reading ahead are delivered after the rows read before them (§7.4).
* The idle sweeper runs every `IdleTimeoutSeconds/4` seconds (1–15 s).
* Numbered requests (capability `replay`, PROTOCOL.md §5.4): each session keeps the responses of its last
  unacknowledged requests (at most 8; normally one) so that a resent request is answered without running it again;
  open nonces are remembered for 2 minutes (at most 10 000). Hooks run once per request, not per resend.
* **Oracle.** ODP.NET (Oracle.ManagedDataAccess.Core 23.26.401) runs the commands. The server adds what the wire
  needs and ODP.NET does not expose through `DbDataReader`: the leading and fractional-second precisions of INTERVAL
  columns (which ODP.NET's `GetString` uses), and NUMBER values outside `System.Decimal`, read through `OracleDecimal`
  and sent exactly (the client raises ODP.NET's `OverflowException`). The server runs commands asynchronously, where
  `DbCommand.Cancel()` and the command timeout surface as `OperationCanceledException`; it reports them as the ORA-01013
  error that the application's own call to ODP.NET would raise. `Self Tuning=false` in the target's connection string is recommended: with statement
  self-tuning, a pooled connection keeps the bind types of a statement's first run (ORA-24449 on a later run with other
  parameter types).
* Notices: `InfoMessage`/`Notice` events of the connection are subscribed by reflection and forwarded with the
  response of the operation that produced them.
