[![DbProxy-NT: your ADO.NET code, now over HTTPS. From the desktop, mobile and the browser.](https://raw.githubusercontent.com/iceteagroup/system.data.dbproxy/main/docs/images/banner/banner-dark.svg)](https://github.com/iceteagroup/system.data.dbproxy#quick-start)

# IceTeaGroup.DbProxy-NT

**ADO.NET for .NET apps that can only speak HTTPS.**

DbProxy-NT is an ADO.NET provider that sends every database operation over HTTPS to a DbProxy server, which runs it
with the database's own .NET driver. Your code keeps using DbConnection, DbCommand, DbDataReader,
DbTransaction, DbDataAdapter and DbBatch, and gets the same values, types and errors as with the database's own
driver.

It is made for .NET applications running in the **browser as WebAssembly** (for example WinForms-NT and WPF-NT
applications), which cannot open a database connection, and works the same on desktop and server .NET.

> **Preview release.** Feedback is welcome on GitHub.

![DbProxy: your .NET application uses DbProxy-NT; it sends the ADO.NET operations over HTTPS to a DbProxy server (DbProxy-NT.Server on ASP.NET Core, or Node.js, Java, Docker), which runs them on SQL Server, PostgreSQL, MySQL / MariaDB, Oracle or SQLite with the database's own driver](https://raw.githubusercontent.com/iceteagroup/System.Data.DbProxy/main/docs/images/architecture.svg)

## Quick start

```csharp
using System.Data.DbProxy;

await using var connection = new DbProxyConnection(
    "Server=https://db.example.com/dbproxy;Target=sales;User ID=alice;Password=…");
await connection.OpenAsync();

await using var command = connection.CreateCommand();
command.CommandText = "SELECT id, name FROM customers WHERE country = @country";
command.Parameters.AddWithValue("@country", "IT");

await using var reader = await command.ExecuteReaderAsync();
while (await reader.ReadAsync())
    Console.WriteLine($"{reader.GetInt32(0)} {reader.GetString(1)}");
```

The SQL is the real database's SQL (T-SQL for SQL Server, PostgreSQL SQL for PostgreSQL, …): DbProxy passes it
through. You need a DbProxy server in front of the database; the quickest is the
[IceTeaGroup.DbProxy-NT.Server](https://www.nuget.org/packages/IceTeaGroup.DbProxy-NT.Server) package in any ASP.NET Core app.

## Highlights

* **Behaves like the database's own driver.** Values, .NET types, typed getters, errors with their numbers and
  states, transactions, schema tables: compared value by value with Microsoft.Data.SqlClient, Npgsql,
  MySqlConnector, Microsoft.Data.Sqlite and ODP.NET (Oracle.ManagedDataAccess.Core) by a conformance suite.
* **The whole ADO.NET surface.** Readers with multiple results, output parameters, DbDataAdapter and
  DbCommandBuilder, DbBatch, GetSchema, cancellation, DbProviderFactories (DbProxyFactory.Register()),
  Dapper.
* **Sync and async, also in the browser.** The synchronous methods work in WebAssembly too (through a blocking host
  such as JSPI, or synchronous XMLHttpRequest).
* **Resilient.** A request lost in the network is resent and runs exactly once on the server; rows are fetched in
  growing blocks and the next block is requested while you read; a browser page that closes ends its sessions.
* **Small and trimmable.** No dependencies; trimming and Native AOT without warnings.
* **The database's own security.** The login goes to the database over TLS; the server stores no credentials.

## Supported

| Databases | Servers | Client platforms |
|---|---|---|
| SQL Server, PostgreSQL, MySQL / MariaDB, SQLite, Oracle | ASP.NET Core ([IceTeaGroup.DbProxy-NT.Server](https://www.nuget.org/packages/IceTeaGroup.DbProxy-NT.Server)), Node.js (dbproxy-server on npm), Java (com.iceteagroup:dbproxy-server); Docker images for all three | .NET 8 and later: Windows, Linux, macOS, browser (WebAssembly) |

## Connection string

| Keyword | Default | Meaning |
|---|---|---|
| Server | | URL of the DbProxy server (https://…; http:// only for localhost) |
| Target | | name of the database configured on the server |
| User ID, Password | | the database login |
| Connect Timeout, Command Timeout | 15, 30 | seconds |
| Fetch Size | 100 | rows in a reader's first block (later blocks grow ×4) |
| Prefetch | true | request the next block while the application reads |
| Retry Window | 30 | seconds during which a request lost in the network is resent |

Other keywords (for example Application Name) go to the database's driver, if the server allows them.

## Learn more

* [Client guide](https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/CLIENT.md): connection strings,
  behaviour, the browser, trimming and AOT
* [Security model](https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/SECURITY.md)
* [Performance](https://github.com/iceteagroup/System.Data.DbProxy/blob/main/docs/PERFORMANCE.md)
* [Source, issues and the protocol specification](https://github.com/iceteagroup/System.Data.DbProxy)

Created by Gianluca Pivato (Ice Tea Group), developed together with Claude (Anthropic's AI model). Copyright (c) Ice Tea Group LLC, MIT license.
