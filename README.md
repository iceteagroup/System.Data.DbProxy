<p align="center">
<a href="https://github.com/iceteagroup/system.data.dbproxy#quick-start"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/banner/banner-dark.svg"><img src="docs/images/banner/banner-light.svg" alt="DbProxy-NT: your ADO.NET code, now over HTTPS. From the desktop, mobile and the browser." width="100%"></picture></a>
</p>

# DbProxy

An ADO.NET provider and a server-side service that together tunnel database access over HTTPS. The application keeps
using ADO.NET unchanged — `DbConnection`, `DbCommand`, `DbDataReader`, `DbTransaction`, `DbParameter`,
`DbDataAdapter`/`DataSet`, `DbProviderFactory`, Dapper on top — but instead of opening a socket to the database, the
provider sends each operation to the service, which executes it on the real database with the real driver and returns
the result.

The reason: .NET applications running in the browser as WebAssembly (for example WinForms-NT and WPF-NT applications)
can only make HTTP calls. The provider works the same on desktop, server and mobile .NET.

```mermaid
flowchart LR
    subgraph app [".NET app: desktop, mobile or browser (WebAssembly)"]
        code["Your ADO.NET code"] --> client["DbProxy client<br/>IceTeaGroup.DbProxy-NT"]
    end
    subgraph server ["DbProxy server: pick one"]
        aspnet["ASP.NET Core"]
        node["Node.js"]
        java["Java"]
    end
    subgraph db ["Database"]
        dbs["SQLite<br/>PostgreSQL<br/>SQL Server<br/>MySQL / MariaDB<br/>Oracle"]
    end
    client -- "HTTPS POST, binary frames" --> server
    server -- "native driver" --> db
```

* **It behaves like the database's own .NET driver.** Values, CLR types, typed getters, errors (numbers, states,
  messages), transactions, schema tables — checked against Microsoft.Data.Sqlite, Npgsql, Microsoft.Data.SqlClient,
  MySqlConnector and ODP.NET (Oracle.ManagedDataAccess.Core, fully managed) by a conformance suite.
* **Session = connection.** `Open()` creates the real connection on the server; `Close()` ends it.
* **Security = the database's own.** User and password go to the database; the service stores no credentials and adds
  no accounts. See [docs/SECURITY.md](docs/SECURITY.md) — exposing the service exposes the database login.
* **The protocol is the product.** One specification, three server implementations, one client.

## Install

**Preview release** (1.0.0-preview). You always need two parts: the **client** in your .NET application, and **one
server** next to your database. The three servers speak the same protocol and are checked by the same conformance suite, so they
are interchangeable: pick the one that fits the backend you already run.

| You run… | Use this server |
|---|---|
| .NET / ASP.NET Core, or you just want a ready-made server | **ASP.NET Core** |
| Node.js (Express, Fastify) | **Node.js** |
| Java (any Jakarta Servlet container, or plain JVM) | **Java** |

The NuGet packages are published under the `IceTeaGroup.*` prefix (formerly `DbProxy-NT` and `DbProxy-NT.Server`).

### What gets published where

| Part | nuget.org | npmjs.com | Maven Central | Docker (ghcr.io) | [GitHub Releases](https://github.com/iceteagroup/System.Data.DbProxy/releases) |
|---|---|---|---|---|---|
| Client (ADO.NET provider) | `IceTeaGroup.DbProxy-NT` | | | | `.nupkg` |
| ASP.NET Core server | `IceTeaGroup.DbProxy-NT.Server` (library) | | | `dbproxy-aspnet` | ready-to-run builds (below), `.nupkg` |
| Node.js server | | `dbproxy-server` (library + command) | | `dbproxy-node` | `.tgz` |
| Java server | | | `com.iceteagroup:dbproxy-server` (library + standalone jar) | `dbproxy-java` | standalone `.jar` |

Every image is multi-platform (linux/amd64 and linux/arm64). Image tags: `1.0.0-preview.2`, `preview` and
`latest` for previews; `1.2.0`, `1.2`, `1` and `latest` for releases. `latest` is always the newest version published.

### Client

```bash
dotnet add package IceTeaGroup.DbProxy-NT --prerelease
```

.NET 8 or later, on desktop, server, mobile and browser (WebAssembly). Guide: [docs/CLIENT.md](docs/CLIENT.md).

### ASP.NET Core server

Inside your own ASP.NET Core application:

```bash
dotnet add package IceTeaGroup.DbProxy-NT.Server --prerelease
```

Ready to run, in Docker:

```bash
docker run -d -p 8080:8080 \
  -e DbProxy__Targets__sales__Provider=sqlserver \
  -e "DbProxy__Targets__sales__ConnectionString=Server=sql.internal;Database=Sales;Encrypt=true" \
  ghcr.io/iceteagroup/dbproxy-aspnet:preview
```

Ready to run, without Docker: download from [GitHub Releases](https://github.com/iceteagroup/System.Data.DbProxy/releases).

| Download | Runs on | Start with |
|---|---|---|
| `dbproxy-aspnet-<version>-linux-x64.tar.gz` | Linux x64, no .NET needed | `./DbProxy.Server.Host` |
| `dbproxy-aspnet-<version>-linux-arm64.tar.gz` | Linux arm64, no .NET needed | `./DbProxy.Server.Host` |
| `dbproxy-aspnet-<version>-win-x64.zip` | Windows x64, no .NET needed | `DbProxy.Server.Host.exe` |
| `dbproxy-aspnet-<version>-portable.zip` | any OS with the .NET 10 runtime, including macOS | `dotnet DbProxy.Server.Host.dll` |

Guide: [docs/SERVER-ASPNET.md](docs/SERVER-ASPNET.md).

### Node.js server

```bash
npm install dbproxy-server@preview             # as a library, or as Express / Fastify middleware
npx dbproxy-server@preview --config dbproxy.json   # as a standalone server
docker run -d -p 8080:8080 -v ./dbproxy.json:/etc/dbproxy/dbproxy.json:ro ghcr.io/iceteagroup/dbproxy-node:preview
```

Node.js 22 or later. Guide: [docs/SERVER-NODE.md](docs/SERVER-NODE.md).

### Java server

As a library (standalone server or Jakarta Servlet filter in your application), Maven:

```xml
<dependency>
  <groupId>com.iceteagroup</groupId>
  <artifactId>dbproxy-server</artifactId>
  <version>1.0.0-preview.2</version>
</dependency>
```

or Gradle: `implementation("com.iceteagroup:dbproxy-server:1.0.0-preview.2")`.

As a standalone server, with the jar from [GitHub Releases](https://github.com/iceteagroup/System.Data.DbProxy/releases)
or in Docker (Java 21 or later):

```bash
java -jar dbproxy-server-1.0.0-preview.2-standalone.jar --config dbproxy.json
docker run -d -p 8080:8080 -v "$PWD/dbproxy.json:/etc/dbproxy/dbproxy.json:ro" ghcr.io/iceteagroup/dbproxy-java:preview
```

> [!IMPORTANT]
> **MySQL / MariaDB with the standalone jar or the Docker image:** add MariaDB Connector/J yourself. It is LGPL-2.1, so
> it is not bundled. Download
> [`mariadb-java-client-3.5.11.jar`](https://repo1.maven.org/maven2/org/mariadb/jdbc/mariadb-java-client/3.5.11/mariadb-java-client-3.5.11.jar),
> save it as `mariadb-java-client.jar` next to the standalone jar, or in Docker mount it at
> `/opt/dbproxy/mariadb-java-client.jar`. Maven and Gradle users get it automatically as a normal dependency.

Guide: [docs/SERVER-JAVA.md](docs/SERVER-JAVA.md).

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
| ASP.NET Core server | **213/214** conformance tests pass, 1 skipped (SQLite has no sleep for the in-flight resend test), on SQLite, PostgreSQL 16, SQL Server 2022, MariaDB 10.11 and Oracle AI Database 26ai Free (23.26.4) as standalone host over HTTP; 20 server tests (security, hooks) pass |
| Java server | **210/214** conformance tests pass, 4 skipped (3: it does not offer the optional capability `batch`; 1: SQLite in-flight resend, as for every server), on the same five databases over HTTP; PostgreSQL results stream (5 million rows read with a 64 MB heap); 56 unit tests pass — [docs/SERVER-JAVA.md](docs/SERVER-JAVA.md) |
| Node.js server | **210/214** conformance tests pass, 4 skipped (3: it does not offer the optional capability `batch`; 1: SQLite in-flight resend, as for every server), on the same five databases over HTTP; 54 unit tests pass — [docs/SERVER-NODE.md](docs/SERVER-NODE.md) |
| Browser (WebAssembly) | async API and synchronous API (sync XHR fallback) verified in headless Chromium 157 cross-origin; Firefox/Safari and WinForms-NT's JSPI host **not verified** |
| Native AOT / trimming | console sample AOT-published and run without warnings; browser sample trimmed without warnings |
| Mobile (Android/iOS) | **not verified** |
| MySQL proper | the MySQL family was tested with MariaDB 10.11 only (no MySQL server image could be pulled here) |
| Oracle | tested with Oracle AI Database 26ai Free 23.26.4 (container `gvenzl/oracle-free:23-slim-faststart`) only; other Oracle versions and editions **not verified** |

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
