# Samples

| Sample | What it shows |
|---|---|
| `console/` | Provider-agnostic use through `DbProviderFactories`, parameters, a transaction, a data reader, `DataAdapter.Fill`, the async API and database errors. Also the Native AOT check: `dotnet publish -c Release -r linux-x64 -p:PublishAot=true` builds without warnings. |
| `browser/` | The provider in a .NET WebAssembly app in the browser: a query page (service URL, target, user, password, SQL; async API over `fetch` or synchronous API through the synchronous XMLHttpRequest fallback) and, with `?selftest=1`, an automated self-test of both APIs, cross-origin with CORS. |

## Running the console sample

Start a server (for example the standalone ASP.NET Core server with its SQLite `sample` target, see docs/SERVER-ASPNET.md), then:

```bash
dotnet run --project samples/console -- "Server=https://localhost:5001/dbproxy;Target=sample"
```

## Running the browser sample

```bash
dotnet publish samples/browser -c Release -o out/browser
# serve out/browser/wwwroot from any static web server, e.g.
python3 -m http.server 8080 --directory out/browser/wwwroot
```

The DbProxy service must list the page's origin in `DbProxy:AllowedOrigins` (CORS). Open
`http://localhost:8080/index.html`, fill in the service URL, target, user, password and SQL, choose the async or the
synchronous API and run; the result appears as a table with each column's database type and .NET type, or the
database's error. `index.html?selftest=1&server=…&target=…` runs the self-test instead: the async report, the sync
report (strategy, timings, a content hash that must equal the async one), what happens when synchronous calls are
disabled, and whether the browser exposes JSPI. `index.html?lifecycle=1&server=…&target=…` opens a connection with an
open transaction and keeps it, to check that leaving the page closes the session (docs/CLIENT.md).

WinForms-NT is not reachable from this environment, so there is no WinForms-NT sample; the browser sample uses the
plain .NET WebAssembly host.
