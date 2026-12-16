# DbProxy client guide (ADO.NET provider)

`System.Data.DbProxy` is an ADO.NET provider: `DbProxyConnection`, `DbProxyCommand`, `DbProxyDataReader`,
`DbProxyTransaction`, `DbProxyParameter`/`DbProxyParameterCollection`, `DbProxyDataAdapter`, `DbProxyCommandBuilder`,
`DbProxyConnectionStringBuilder` and `DbProxyFactory`. Every database operation is sent over HTTPS to a DbProxy
service, which performs it with the database's own driver. The application keeps using ADO.NET (and Dapper, DataSets,
`DbProviderFactories`) unchanged.

* NuGet package: `IceTeaGroup.DbProxy-NT` (assembly `DbProxy.Client.dll`, namespace `System.Data.DbProxy`). Not published; build
  it with `dotnet pack client/dotnet/src/DbProxy.Client` or reference the project.
* Targets `net8.0` and `net10.0` (one assembly runs on desktop, server, mobile and browser-wasm). .NET 8 reached end of
  support in November 2026; the `net8.0` target is kept because it was a requirement.
* Trimming and Native AOT compatible (no reflection-based serialisation).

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

Provider-agnostic code registers the factory once:

```csharp
DbProxyFactory.Register();                                   // invariant name "System.Data.DbProxy"
var factory = DbProviderFactories.GetFactory("System.Data.DbProxy");
```

SQL text is written for the **real** database (T-SQL for SQL Server, PostgreSQL SQL with `@name` parameters as with
Npgsql, Oracle SQL with `:name` placeholders bound by position as with ODP.NET, …): DbProxy passes it through.

## Connection string

| Keyword (synonyms) | Default | Meaning |
|---|---|---|
| `Server` (`Url`, `Service`, `Service Url`, `Address`) | — | URL of the DbProxy service, e.g. `https://host/dbproxy`. `http://` is accepted only for `localhost`. |
| `Target` | — | name of the database configured on the service |
| `User ID` (`UID`, `User`, `Username`, `User Name`) | — | database user, passed to the database |
| `Password` (`PWD`) | — | database password, passed to the database |
| `Connect Timeout` (`Connection Timeout`, `Timeout`) | 15 | seconds for `Open` (passed to the database driver, capped by the service) |
| `Command Timeout` (`Default Command Timeout`) | 30 | default `DbCommand.CommandTimeout` |
| `Fetch Size` | 100 | rows in the first block of a data reader |
| `Max Fetch Size` | 16384 | upper bound of the adaptive block size |
| `Persist Security Info` | false | when false, `ConnectionString` omits the password once the connection is open |
| `Prefetch` | true | request the next block of rows while the application reads the current one (below) |
| `Retry Window` | 30 | seconds during which a request lost in the network is resent, exactly once in effect (below); `0` = never |

Any other keyword (for example `Application Name`) is passed to the real driver — the service accepts it only if the
target's allow-list contains it, otherwise `Open` fails with a `DbProxyException` of kind `target`.

## Behaviour: the same as the database's own .NET driver

Once open, the connection knows the database family behind the target (`DbProxyConnection.Provider`: `sqlite`,
`postgresql`, `sqlserver`, `mysql`, `oracle`) and behaves like that family's reference driver — Microsoft.Data.Sqlite,
Npgsql, Microsoft.Data.SqlClient, MySqlConnector or ODP.NET (Oracle.ManagedDataAccess.Core): the same values and CLR types, `GetFieldType`, `GetDataTypeName`, typed
getter conversions and exceptions, `DbParameter.DbType` inference, `RecordsAffected`, output parameters, schema tables,
transaction and savepoint behaviour, sequential-access rules and error numbers/states/messages. This is checked by the
conformance suite (`conformance/`), which compares DbProxy with the reference driver line by line. The few documented
differences are listed in [PROTOCOL.md §11.3](PROTOCOL.md#113-documented-deviations); the most visible ones:

* `DataSource` is the target name (the service does not reveal host names unless configured to).
* Driver-specific types without a BCL equivalent (Npgsql geometric, range and network types) arrive as strings.
* Exceptions are `DbProxyException` (a `DbException`), not `SqlException`/`PostgresException`/…: catch `DbException` or
  `DbProxyException`, and read `Number`, `SqlState`, `State`, `Class`, `ErrorCode`, `Errors` and `Properties` (PostgreSQL
  `Detail`, `Hint`, `ConstraintName`, …), which carry what the driver reported. `ProviderExceptionType` names the
  original exception type.
* Before the first `Open` the provider family is unknown, so provider-specific checks that need it (for example SqlClient's
  validation in `Prepare()`) happen once the connection is open.

## Data readers and round trips

The data reader on the service stays open; the client fetches rows in blocks and hands them out one by one. The first
block (`Fetch Size` rows, at most 256 KiB) comes with `ExecuteReader`; each further block is 4× larger up to
`Max Fetch Size` rows / 4 MiB. `DbDataAdapter.Fill` and `DataTable.Load` start with the maximum block size. One block of
rows is decoded only when a value is read (typed getters read straight from the received bytes).

HTTP requests per operation, measured with the benchmark in `conformance/dotnet/DbProxy.Benchmarks`:

| Operation | Requests |
|---|---|
| `Open` | 1 |
| `ExecuteNonQuery`, `ExecuteScalar` | 1 |
| `ExecuteReader`, read a small result, `Dispose` | 2 (execute with the first block, close) |
| read 1 000 rows with default sizes | 4 (blocks of 100, 400, 1 600 rows) |
| `DataAdapter.Fill` (1 000 rows) | 2 |
| `NextResult` | 1 each |
| `BeginTransaction` + `Commit` | 2 |
| `GetSchemaTable` | 1 (unless the command used `KeyInfo`/`SchemaOnly`, then 0) |
| `Close` | 1 |

**Prefetch** (`Prefetch=true`, the default): the reader requests the next block while the application is still
reading the current one — from the middle of the first block (an application that reads a few rows costs no extra
block), and from the first row of every later block (the application reads on, so the time it spends on the whole
block hides the round trip). In a browser only `ReadAsync` prefetches. A block requested ahead and never read is
discarded by `NextResult` and `Close`, so an application that stops early reads at most one block more from the
database than it would without prefetch. With a fast consumer the gain is small (5–25 % here); with an application
that does a few microseconds of work per row it removes most of the network wait (measurements in
[PERFORMANCE.md](PERFORMANCE.md)).

Errors raised by the database while rows are being read ahead are delivered at the `Read()` call that reaches them, as
with the native driver (for example SQL Server's *Divide by zero* on the second row). An error in rows the application
skips is reported where the driver reports it: by `NextResult` (all but Microsoft.Data.Sqlite, which does not evaluate
skipped rows) and, for PostgreSQL, by `Close`/`Dispose` — also when the service had already met it while reading
ahead (`StreamingTests` in the conformance suite).

See [PERFORMANCE.md](PERFORMANCE.md) for throughput and latency.

## Timeouts, cancellation and broken sessions

* `CommandTimeout` is applied by the database driver on the service, so a timeout raises the driver's own timeout error.
  The HTTP request itself times out 15 seconds later as a safety net (`DbProxyException` with kind `transport`).
* `DbCommand.Cancel()` (from another thread) sends a cancel request; the running statement fails as it would natively.
* Cancellation tokens of the async methods cancel the operation on the service; the call then throws
  `OperationCanceledException` (or the driver's own exception where the driver throws one). If the service does not
  answer within 10 seconds of the cancellation, the client abandons the request.
* When the service has ended the session (idle timeout, restart), the next call throws `DbProxyException` with
  `IsSessionLost = true` and `Connection.State` becomes `Broken`; close and reopen. An open transaction was rolled back
  by the service, as a database does when a client disappears.
* **Lost requests are resent, and run once.** When a request fails in the network (connection refused or reset,
  response cut off, a gateway's 502/503/504), the client resends it with backoff for up to `Retry Window` seconds. The
  service recognises a resent request by its sequence number and answers it from its replay cache instead of running
  it again — also while the original is still running — so an `INSERT`, a `Commit` or a block of rows is never
  executed twice or skipped. A lost `Open` response is handled the same way (the resend gets the same session). This
  needs a service with the `replay` capability (`DbProxyConnection.ServerCapabilities`); with other services only
  `Open` is resent. Verified by `conformance/dotnet/DbProxy.Conformance/ResilienceTests.cs`, which drops requests and
  responses, answers 502, and abandons a slow `INSERT` mid-flight on all five databases.
* A network failure that outlasts the retry window (or with `Retry Window=0`) marks the connection `Broken`, because
  the state of the session is unknown — as a native driver does.

## Synchronous calls, and the browser

All asynchronous methods work everywhere. Most existing WinForms code uses the synchronous ones (`Open`,
`ExecuteReader`, `Fill`), so the client supports them as follows (`DbProxyPlatform.SyncStrategy` tells which applies):

| Strategy | When | How |
|---|---|---|
| `Host` | a host has installed `DbProxyPlatform.SyncHost` and it reports `CanBlock` | the host blocks until the async operation completes (for example with JavaScript Promise Integration) |
| `BlockingHttp` | desktop, server, mobile .NET | a truly synchronous `HttpClient.Send`; if a platform handler does not support it, the call waits on the thread pool |
| `SynchronousXhr` | browser, no blocking host, `DbProxyPlatform.AllowSynchronousXhr` (default true) | a synchronous `XMLHttpRequest` |
| `None` | browser with `AllowSynchronousXhr = false` | synchronous methods throw `PlatformNotSupportedException` naming the async method to use |

### What was verified (headless Chromium 157, .NET 10 WebAssembly, `samples/browser`)

* The async API over `fetch`, cross-origin with CORS: open, transaction, 500-row read.
* The synchronous API over synchronous XHR: `Open`, `ExecuteScalar`, `ExecuteReader`, `DataAdapter.Fill`,
  transactions; the content hash of 500 rows with 64-byte random blobs is identical to the async read (binary data is
  intact).
* With `AllowSynchronousXhr = false`, `Open()` throws `PlatformNotSupportedException`: *"Synchronous database calls are
  not possible in this browser host. Use OpenAsync instead, or install a blocking host with DbProxyPlatform.SyncHost."*
* Chromium 157 exposes JSPI (`WebAssembly.Suspending`). The .NET runtime does not use it by itself; a host that can
  suspend WebAssembly (WinForms-NT's browser backend on Chrome/Edge) plugs in through `IDbProxySyncHost`. That
  integration was **not verified** here: WinForms-NT is not available in this environment. The hook itself is covered by
  `TransportTests.TheSyncHostHookTakesPrecedence`.
* Firefox and Safari: **not verified** (only Chromium is installed here).

### Limits of the synchronous XMLHttpRequest fallback

* The page is frozen for the duration of each call (no rendering, no input). Keep synchronous calls for short
  operations; prefer the async API in new code.
* On the main thread a synchronous XHR may not set `responseType` or `timeout`. The client therefore reads binary
  responses through the `x-user-defined` charset (one character per byte) and **no client-side timeout applies**; the
  command timeout on the service still does.
* Browsers deprecate synchronous XHR on the main thread and may print a console warning (none appeared in headless
  Chromium 157). It still works in all current major browsers as far as is documented, but it could be removed in the
  future; the host hook is the long-term path.
* The helper function is installed with an indirect `eval`. Under a Content-Security-Policy without `'unsafe-eval'`,
  define it yourself before the first synchronous call:

  ```js
  globalThis.__dbproxySyncXhr = function (url, contentType, body) {
    var xhr = new XMLHttpRequest();
    try {
      xhr.open('POST', url, false);
      xhr.setRequestHeader('Content-Type', contentType);
      xhr.setRequestHeader('Accept', contentType);
      xhr.overrideMimeType('text/plain; charset=x-user-defined');
      xhr.send(body.slice());
    } catch (e) { return '0\n\n' + ((e && e.message) || String(e)); }
    return String(xhr.status) + '\n' + (xhr.getResponseHeader('Content-Type') || '') + '\n' + xhr.responseText;
  };
  ```

### Writing a blocking host

```csharp
sealed class MyHost : IDbProxySyncHost
{
    public bool CanBlock => /* e.g. JSPI available and the current call stack can suspend */;
    public void RunSynchronously(Func<Task> operation) => /* start operation(), suspend until the task completes */;
}
DbProxyPlatform.SyncHost = new MyHost();
```

### Closing sessions when the page goes away

A page that is closed or left without closing its connections would leave their sessions — database connections and
open transactions — on the service until its idle timeout. In a browser the client therefore sends the `close` of
every open session from the page's `pagehide` event with `fetch(…, { keepalive: true })`, which the browser delivers
after the page is gone. Pages that enter the back/forward cache (`pagehide` with `persisted = true`) keep their
sessions, since they may come back. `DbProxyPlatform.CloseSessionsOnPageHide = false` turns this off.

Verified in headless Chromium 157 with the browser sample (`?lifecycle=1`: a connection with an open transaction),
cross-origin with the CORS preflight: the service logged the session *closed by client* 10 ms after navigating to
another page, 19 ms after a reload and 54 ms after closing the tab. Killing the whole browser process sends nothing
(the idle timeout remains the backstop), `navigator.sendBeacon` cannot be used (it sends credentials, and the DbProxy
content type needs a preflight it does not pass), and the back/forward-cache path and other browsers were **not
verified**. The page-side helper is installed with an indirect `eval`; under a Content-Security-Policy without
`'unsafe-eval'`, define it yourself before the first `Open`:

```js
globalThis.__dbproxyPageLifecycle = (function () {
  var sessions = new Map(), listening = false;
  function onPageHide(e) {
    if (e && e.persisted) return;
    sessions.forEach(function (s) {
      try {
        fetch(s.url, { method: 'POST', keepalive: true, mode: 'cors', credentials: 'omit', cache: 'no-store',
                       headers: { 'Content-Type': s.type, 'Accept': s.type }, body: s.body }).catch(function () { });
      } catch (x) { }
    });
    sessions.clear();
  }
  return {
    register: function (key, url, type, body) {
      if (!listening) { addEventListener('pagehide', onPageHide); listening = true; }
      sessions.set(key, { url: url, type: type, body: body.slice() });
    },
    unregister: function (key) { sessions.delete(key); }
  };
})();
```

The close request holds the session's token, as every request does; it stays in the page's memory like the
connection itself.

### Other browser facts

* Requests go through `fetch`; when the page and the service are on different origins the service must list the page's
  origin in its CORS configuration.
* Response streaming is not needed: every response is one bounded block.
* Browsers do not support client certificates for this; authentication is the database login.
* In a browser the connection string is visible to the user — see [SECURITY.md](SECURITY.md).

## Mobile

The `net8.0`/`net10.0` assembly runs on Android and iOS .NET. **Not verified** here (no mobile workloads or devices).
Native HTTP handlers that do not implement synchronous `Send` are handled by waiting on the thread pool.

## Customising HTTP

`DbProxyPlatform.HttpMessageHandlerFactory` supplies the `HttpMessageHandler` used by all connections (proxies, custom
certificate validation, test doubles). Set it before the first connection opens. One `HttpClient` is shared by all
connections so TCP/TLS connections are reused.

Example: trust exactly one self-signed certificate (used for the TLS checks in this repository):

```csharp
var pinned = X509Certificate2.CreateFromPem(File.ReadAllText("service.pem"));
DbProxyPlatform.HttpMessageHandlerFactory = () => new HttpClientHandler
{
    ServerCertificateCustomValidationCallback = (_, cert, _, _) =>
        cert is not null && cert.GetCertHash(HashAlgorithmName.SHA256).SequenceEqual(pinned.GetCertHash(HashAlgorithmName.SHA256)),
};
```

## Trimming and Native AOT

* `samples/console` publishes with `-p:PublishAot=true` without warnings and runs (8.4 MB executable, linux-x64).
* `samples/browser` publishes trimmed for browser-wasm without trim warnings and runs.
* Values are decoded with a fixed set of types; `DataTable` schema tables map type names to BCL types through a fixed table.

## Not supported (yet)

* `System.Transactions` enlistment; `DbDataSource`.
* `DbBatch` works when the target's driver supports it (SQL Server, PostgreSQL, MySQL) and the server offers the
  `batch` capability; `DbProxyConnection.CanCreateBatch` tells, once the connection is open (false for SQLite, as with
  Microsoft.Data.Sqlite).
* Driver-specific types (`SqlDecimal` via `GetSqlDecimal`, `NpgsqlPoint`, …): use the standard getters.
* Values are fully materialised in memory: `GetStream`/`GetTextReader` read a value that has already arrived.
* `Prepare()` asks the service to prepare the command at each execution; prepared handles are not reused across
  executions.
* `DateTime` parameters of kind `Local` travel as instants; drivers that use the clock value of a local `DateTime`
  (SqlClient) see the service's local clock. Use `Utc` or `Unspecified`.
