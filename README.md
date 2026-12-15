# DbProxy

An ADO.NET provider and a server-side service that together tunnel database access over HTTPS. The application keeps
using ADO.NET unchanged — `DbConnection`, `DbCommand`, `DbDataReader`, `DbTransaction`, `DbParameter`,
`DbDataAdapter`/`DataSet`, `DbProviderFactory`, Dapper on top — but instead of opening a socket to the database, the
provider sends each operation to the service, which executes it on the real database with the real driver and returns
the result.

The reason: .NET applications running in the browser as WebAssembly (for example WinForms-NT and WPF-NT applications)
can only make HTTP calls. The provider works the same on desktop, server and mobile .NET.

```
 .NET app (desktop / mobile / browser-wasm)                    DbProxy service                  database
 ┌──────────────────────────────────────┐   HTTPS POST   ┌──────────────────────────┐  native  ┌──────────┐
 │ ADO.NET code ─► System.Data.DbProxy  │ ─────────────► │ ASP.NET Core │ Java │ Node│ ───────► │ SQLite   │
 │                 (DbProxyConnection…) │ ◄───────────── │  one wire protocol       │  driver  │ Postgres │
 └──────────────────────────────────────┘  binary frames └──────────────────────────┘          │ SQL Srv  │
                                                                                               │ MySQL    │
                                                                                               └──────────┘
```

* **It behaves like the database's own .NET driver.** Values, CLR types, typed getters, errors (numbers, states,
  messages), transactions, schema tables — checked against Microsoft.Data.Sqlite, Npgsql, Microsoft.Data.SqlClient and
  MySqlConnector by a conformance suite.
* **Session = connection.** `Open()` creates the real connection on the server; `Close()` ends it.
* **Security = the database's own.** User and password go to the database; the service stores no credentials and adds
  no accounts. See [docs/SECURITY.md](docs/SECURITY.md) — exposing the service exposes the database login.
* **The protocol is the product.** One specification, three server implementations, one client.

## Install

**Preview release** (1.0.0-preview). The client is one NuGet package; pick one of the servers. The NuGet packages are
published under the IceTeaGroup.* prefix (formerly DbProxy-NT and DbProxy-NT.Server).

| Part | Package |
|---|---|
| ADO.NET provider (.NET 8+, desktop, mobile, browser) | `dotnet add package IceTeaGroup.DbProxy-NT --prerelease` |
| ASP.NET Core service, in your application | `dotnet add package IceTeaGroup.DbProxy-NT.Server --prerelease` |
| ASP.NET Core service, ready to run | `docker run ghcr.io/iceteagroup/dbproxy-aspnet:preview`, or a download from the GitHub release |
| Node.js service | `npm install dbproxy-server`, or `docker run ghcr.io/iceteagroup/dbproxy-node:preview` |
| Java service | Maven `com.iceteagroup:dbproxy-server`, the standalone jar from the GitHub release, or `docker run ghcr.io/iceteagroup/dbproxy-java:preview` |

How releases are made: [docs/RELEASING.md](docs/RELEASING.md).

## Repository

| Path | Contents |
|---|---|
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | the wire protocol (normative) |
| [docs/TYPE-MAPPING.md](docs/TYPE-MAPPING.md) | per-database type mapping, generated from measured driver behaviour |
| [docs/SECURITY.md](docs/SECURITY.md) | what the service does and does not protect against; operator checklist |
| [docs/CLIENT.md](docs/CLIENT.md) | client guide: connection strings, behaviour, sync/async and the browser, AOT |
| [docs/SERVER-ASPNET.md](docs/SERVER-ASPNET.md), [docs/SERVER-JAVA.md](docs/SERVER-JAVA.md), [docs/SERVER-NODE.md](docs/SERVER-NODE.md) | server guides |
| [docs/PERFORMANCE.md](docs/PERFORMANCE.md) | measured round trips, latency, throughput, first-connection cost |
| `client/dotnet` | the ADO.NET provider (NuGet package `IceTeaGroup.DbProxy-NT`, namespace `System.Data.DbProxy`) and its unit tests |
| `server/aspnet` | ASP.NET Core service (NuGet package `IceTeaGroup.DbProxy-NT.Server`, library and middleware) and standalone host |
| `server/java` | Java service (Maven `com.iceteagroup:dbproxy-server`; JDBC; standalone server and servlet filter) |
| `server/node` | Node.js service (npm `dbproxy-server`; standalone server, Express and Fastify middleware) |
| `conformance` | the shared conformance suite, reference traces of the .NET drivers, scripts per server |
| `samples` | console sample (also the Native AOT check) and browser (WebAssembly) sample |

## Quick start

```bash
# a server with a SQLite target (development: plain HTTP on localhost)
DbProxy__AllowInsecureLoopback=true \
DbProxy__Targets__sample__Provider=sqlite \
DbProxy__Targets__sample__ConnectionString="Data Source=sample.db" \
ASPNETCORE_URLS=http://localhost:5000 \
dotnet run --project server/aspnet/src/DbProxy.Server.Host

# the console sample against it
dotnet run --project samples/console -- "Server=http://localhost:5000/dbproxy;Target=sample"
```

## Status

Everything below was run in this repository's environment unless marked otherwise.

| Item | Status |
|---|---|
| Protocol specification | written; field-level details settled by the conformance suite |
| .NET client | implemented; 64 unit tests pass |
| ASP.NET Core server | **173/174** conformance tests pass, 1 skipped (SQLite has no sleep for the in-flight resend test), on SQLite, PostgreSQL 16, SQL Server 2022 and MariaDB 10.11 (in-process and as standalone host over HTTP); 20 server tests (security, hooks) pass |
| Java server | **170/174** conformance tests pass, 4 skipped (3: it does not offer the optional capability `batch`; 1: SQLite in-flight resend, as for every server), on the same four databases over HTTP; PostgreSQL results stream (5 million rows read with a 64 MB heap); 56 unit tests pass — [docs/SERVER-JAVA.md](docs/SERVER-JAVA.md) |
| Node.js server | **170/174** conformance tests pass, 4 skipped (3: it does not offer the optional capability `batch`; 1: SQLite in-flight resend, as for every server), on the same four databases over HTTP; 54 unit tests pass — [docs/SERVER-NODE.md](docs/SERVER-NODE.md) |
| Browser (WebAssembly) | async API and synchronous API (sync XHR fallback) verified in headless Chromium 157 cross-origin; Firefox/Safari and WinForms-NT's JSPI host **not verified** |
| Native AOT / trimming | console sample AOT-published and run without warnings; browser sample trimmed without warnings |
| Mobile (Android/iOS) | **not verified** |
| MySQL proper | the MySQL family was tested with MariaDB 10.11 only (no MySQL server image could be pulled here) |

## Building and testing

```bash
dotnet build DbProxy.sln                                   # .NET 10 SDK (the client also targets net8.0)
dotnet run --project client/dotnet/tests/DbProxy.Client.Tests
dotnet run --project server/aspnet/tests/DbProxy.Server.Tests
conformance/scripts/start-local-dbs.sh                     # databases for the conformance suite
conformance/scripts/run-aspnet.sh                          # suite against the ASP.NET Core server
```

## Reporting security issues

Please do not open public issues for vulnerabilities; see [SECURITY.md](SECURITY.md).

## Code of conduct

Everyone taking part in this project is expected to follow the [Code of Conduct](CODE_OF_CONDUCT.md) (Contributor
Covenant 2.1).

## Licence

MIT — Copyright (c) Ice Tea Group LLC, see [LICENSE](LICENSE). Data captured from the reference drivers is listed
in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

## Authors

Created by **Gianluca Pivato** ([Ice Tea Group](https://iceteagroup.com)), developed together with **Claude**
(Anthropic's AI model). See [AUTHORS.md](AUTHORS.md).

Copyright (c) Ice Tea Group LLC. MIT license ([LICENSE](LICENSE)).
