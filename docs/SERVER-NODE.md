# DbProxy Node.js server

`server/node` is the npm package **`dbproxy-server`** (1.0.0-preview.1, MIT): the DbProxy protocol
([PROTOCOL.md](PROTOCOL.md)) for Node.js 22+, as a standalone HTTPS server with a CLI, as Express/Connect middleware
and as a Fastify plugin, with server hooks ([HOOKS.md](HOOKS.md)) and numbered requests (optional capability
`replay`, PROTOCOL.md §5.4). It talks to the databases with the usual Node
drivers and reproduces, on the wire, what the reference .NET drivers do — so an application using the
`System.Data.DbProxy` client sees the same values, types, schema tables and errors as with Microsoft.Data.Sqlite,
Npgsql, Microsoft.Data.SqlClient, MySqlConnector or ODP.NET.

| Database family | Node driver | Emulated .NET driver |
|---|---|---|
| `sqlite` | better-sqlite3 13.0.3 (bundles SQLite 3.53.4), `safeIntegers` | Microsoft.Data.Sqlite 11 |
| `postgresql` | pg 8.23 (connection/authentication; the protocol after login is driven by `providers/pg-wire.js`) | Npgsql 11 |
| `sqlserver` | tedious 20.4 | Microsoft.Data.SqlClient 7.1 |
| `mysql` (MySQL and MariaDB) | mysql2 3.24 (connection/authentication; commands through a raw text-protocol command) | MySqlConnector 3 |
| `oracle` | oracledb (node-oracledb) 26.1.0, thin mode (no Oracle Client libraries) | ODP.NET, managed (Oracle.ManagedDataAccess.Core 23.26.401) |

Plain JavaScript (ES modules, JSDoc types) rather than TypeScript: the package runs from its sources with no build
step, so what is tested is what is shipped; Node 22 cannot run TypeScript without a flag or a compiler; and almost all
of the code is byte-level protocol and driver emulation whose correctness is established by the conformance suite and
unit tests, not by static types.

## Conformance status

Command (databases from `conformance/conformance.json`, started by `conformance/scripts/start-local-dbs.sh`):

```bash
DBPROXY_DATABASE_NAME=dbproxy_node conformance/scripts/run-node.sh
```

`run-node.sh` installs the package (`npm ci`) if needed, turns `conformance.json` into a server configuration
(`conformance/results/node-server.json`), starts `bin/dbproxy-server.js` on `http://127.0.0.1:5300/dbproxy`
(`DBPROXY_NODE_PORT`), runs the suite over HTTP and stops the server. Result of the last run (2026-12-16, Node
22.23.5, SQLite 3.53.4, PostgreSQL 16.15, SQL Server 2022 16.0.4335, MariaDB 10.11.14, Oracle AI Database 26ai Free
23.26.4):

**Total: 214, Failed: 0, Skipped: 4** — 210 pass.

| Class | SQLite | PostgreSQL | SQL Server | MySQL (MariaDB) | Oracle | database-independent |
|---|---|---|---|---|---|---|
| TypeTests | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | |
| ParameterTests | 4/4 | 4/4 | 4/4 | 4/4 | 4/4 | |
| ResultTests | 5/5 | 5/5 | 5/5 | 5/5 | 5/5 | |
| ErrorTests | 2/2 | 2/2 | 2/2 | 2/2 | 2/2 | |
| TransactionTests | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | |
| SchemaTests | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | |
| AdapterTests | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | |
| BehaviorTests | 6/6 | 6/6 | 6/6 | 6/6 | 6/6 | |
| BatchTests | 1/1 | skipped | skipped | skipped | 1/1 | |
| StreamingTests | 4/4 | 4/4 | 4/4 | 4/4 | 4/4 | |
| ResilienceTests (`replay`) | 4/5 (1 skipped) | 5/5 | 5/5 | 5/5 | 5/5 | |
| ProviderSpecificTests | 1/1 | | | | | |
| ProtocolTests | 1/1 (idle timeout) | 1/1 (idle timeout) | 1/1 (idle timeout) | 1/1 (idle timeout) | 1/1 (idle timeout) | 13/13 |
| **Total** | **40/41** | **39/40** | **39/40** | **39/40** | **40/40** | **13/13** |

Skipped: `BatchTests.Batches` for PostgreSQL, SQL Server and MySQL — this server does not offer the optional `batch`
capability (PROTOCOL.md §6.15), and the suite skips servers without it by design (for SQLite and Oracle the test runs
and passes: Microsoft.Data.Sqlite and ODP.NET have no `DbBatch` either); and `ResilienceTests.AResendWaitsForTheOriginalStillRunning` for
SQLite, which the suite skips for every server (SQLite has no sleep function). No test fails; there are no
Node-specific entries in `KnownDeviations.cs`.

Unit tests (`cd server/node && npm test`, `node:test`): 54 tests, all passing — wire codec (round trips of every
value tag, varint/zigzag boundaries, decimal two's complement, GUID byte order, RowBlock u32 row count, envelopes,
format errors), hooks (the eleven scenarios of the ASP.NET `HookTests` plus Node-specific ones), Express and Fastify
integration, limits and transport security (429s, reader limit, token/id oracle, session binding, trusted proxies,
configuration refusals, HTTPS with a self-signed certificate made by `openssl` — skipped if `openssl` is missing), and
numbered requests (open nonces, resends answered from the cache, a resend waiting for the running original, `ack`
pruning and the cache bound, sessions without `replay`, hooks running once), and PostgreSQL's `DataTypes` collection
built from catalogue rows (order, retried types, the types Npgsql leaves out, hard-coded facts, NpgsqlDbType).

## Install

```bash
cd server/node
npm ci            # better-sqlite3 needs a prebuilt binary for your platform or a C++ toolchain
```

The package is not published to a registry (`npm install dbproxy-server` is **not verified**). From another project:
`npm install /path/to/server/node`. Requires Node.js ≥ 22 (tested with 22.23.5).

## Configuration

One JSON object (`loadConfigFile(path)` or a plain object passed to `createServer`/the middleware). Paths (SQLite files,
TLS files) are relative to the configuration file.

```json
{
  "basePath": "/dbproxy",
  "listen": { "host": "0.0.0.0", "port": 8443 },
  "tls": { "cert": "certs/server.crt", "key": "certs/server.key" },
  "allowInsecureLoopback": false,
  "trustedProxies": [],
  "idleTimeoutSeconds": 300,
  "allowedOrigins": ["https://app.example.com"],
  "bindSessionsToClientAddress": false,
  "hideServerErrorDetails": false,
  "logCommandText": false,
  "logLevel": "info",
  "limits": { "maxSessionsPerClient": 32, "maxOpenAttemptsPerMinute": 30, "maxCommandTimeoutSeconds": 300 },
  "targets": {
    "sales": {
      "provider": "sqlserver",
      "connection": { "host": "sql.internal", "port": 1433, "database": "Sales", "encrypt": true },
      "allowedOptions": ["Application Name"]
    },
    "reports": {
      "provider": "postgresql",
      "connection": { "host": "pg.internal", "port": 5432, "database": "reports", "ssl": { "rejectUnauthorized": true } },
      "allowedOptions": ["Application Name", "Search Path"],
      "allowChangeDatabase": false
    },
    "shop": {
      "provider": "mysql",
      "connection": { "host": "maria.internal", "port": 3306, "database": "shop" }
    },
    "erp": {
      "provider": "oracle",
      "connection": { "host": "ora.internal", "port": 1521, "service": "ERPPDB" }
    },
    "local": {
      "provider": "sqlite",
      "connection": { "file": "data/local.db" },
      "allowedOptions": ["Foreign Keys"]
    }
  }
}
```

| Option | Default | Meaning |
|---|---|---|
| `basePath` | `/dbproxy` | URL prefix: `GET {basePath}/` is discovery, `POST {basePath}/v1/{op}` the operations |
| `listen.host` / `listen.port` | `0.0.0.0` / 8443 | standalone server only |
| `tls` | none | standalone server only: `cert`, `key` (PEM files or PEM text), optional `ca`, `pfx`, `passphrase` — passed to `https.createServer` |
| `allowInsecureLoopback` | false | accept plain HTTP from loopback addresses (development only); everything else that is not HTTPS gets 403 |
| `trustedProxies` | empty | addresses or networks (`172.16.0.0/12`) whose `X-Forwarded-Proto` (HTTPS) and `X-Forwarded-For` (client address) are trusted; the last entry of each header is used |
| `idleTimeoutSeconds` | 300 | sessions unused this long are closed; open transactions are rolled back |
| `allowedOrigins` | empty | CORS origins (`*` allows any); empty = same-origin only |
| `bindSessionsToClientAddress` | false | a session is usable only from the address that opened it |
| `hideServerErrorDetails` | false | errors of kind `server` carry a generic message instead of the exception's message and type |
| `logCommandText` | false | log SQL text at debug level (off: SQL can contain personal data) |
| `logLevel` | `info` | `error`, `warn`, `info`, `debug` (stderr) |
| `shutdownGraceSeconds` | 10 | CLI: how long SIGINT/SIGTERM waits for sessions to close |
| `limits.maxRequestBytes` | 16 MiB | larger requests get HTTP 413 |
| `limits.maxRowsPerFetch` / `maxBytesPerFetch` | 65 536 / 8 MiB | caps on one block of rows |
| `limits.maxOpenReadersPerSession` | 16 | |
| `limits.maxSessionsPerClient` / `maxSessions` | 32 / 1 000 | HTTP 429 on `open` |
| `limits.maxCommandTimeoutSeconds` | 0 (no cap) | caps `CommandTimeout`; 0 from the client becomes this value |
| `limits.maxOpenAttemptsPerMinute` | 0 (off) | `open` attempts per client address per minute (HTTP 429) |

Targets:

| Option | Default | Meaning |
|---|---|---|
| `provider` | — | `sqlite`, `postgresql` (`postgres`, `pg`), `sqlserver` (`mssql`), `mysql` (`mariadb`), `oracle` (`odp`) |
| `connection` | — | where the database is, **never credentials** (a `user`/`password` key is refused at startup); see below |
| `allowedOptions` | empty | connection-string keywords a client may add, by their .NET driver names (synonyms resolved) |
| `allowChangeDatabase` | false | allow `ChangeDatabase` and a client-supplied database option (if also allow-listed) |
| `revealDataSource` | false | report the real data source instead of the target name |
| `allowUnsafeOptions` | false | allow-list keywords that choose host/port/file/credentials (otherwise the server refuses to start) |
| `maxConnectTimeoutSeconds` | 30 | cap for the client's `Connect Timeout` |

`connection` per provider: SQLite `file` (or `:memory:`), `readonly`, `fileMustExist`, `foreignKeys`,
`recursiveTriggers`; PostgreSQL `host`, `port`, `database`, `ssl` (node-postgres `ssl` option), `options`,
`applicationName`; SQL Server `host`, `port`, `instanceName`, `database`, `encrypt` (default true),
`trustServerCertificate`, `applicationName`; MySQL `host`, `port`, `database`, `ssl` (mysql2 `ssl` option), `charset`;
Oracle `host`, `port` (1521), `service` (the service name, e.g. a pluggable database) or `connectString` (an Easy
Connect string or connect descriptor instead), `options` (further node-oracledb connection attributes, never
credentials).

Client options that are mapped to the Node driver when allow-listed: SQLite `Foreign Keys`, `Recursive Triggers`,
`Default Timeout`; PostgreSQL `Application Name`, `Search Path`, `Timezone`, `Options`, `Include Error Detail`,
`Client Encoding`, `Database`; SQL Server `Application Name`, `Workstation ID`, `Current Language`, `Packet Size`,
`Encrypt`, `Trust Server Certificate`, `Initial Catalog`, `Application Intent`; MySQL `Application Name`,
`Allow User Variables`, `Character Set`, `Use Affected Rows`, `Database`; Oracle `Connection Timeout`. Pooling and
statement-cache keywords (Oracle `Pooling`, `Min Pool Size`, `Max Pool Size`, `Statement Cache Size`) are accepted and ignored
(a session is one connection). Credentials come from the client and go to the database; the server stores none.

## Standalone server

```bash
node server/node/bin/dbproxy-server.js --config dbproxy.json \
    [--host 0.0.0.0] [--port 8443] [--base-path /dbproxy] [--allow-insecure-loopback]
# installed as a dependency, the same program is the `dbproxy-server` bin
```

The CLI refuses to start without `tls` unless `allowInsecureLoopback` is set, logs unhandled promise rejections
instead of exiting (`installProcessGuards`), and on SIGINT/SIGTERM closes every session (rolling back open
transactions) before exiting. Programmatically:

```js
import { createServer, loadConfigFile } from 'dbproxy-server';

const server = createServer(loadConfigFile('dbproxy.json'));   // https when config.tls is set
server.hooks.before(['execute'], (ctx) => { /* … */ });
await server.listen();                                            // listen(port?, host?)
// server.server is the node:http(s) Server, server.service the DbProxyService; await server.close()
```

## Docker

The image `ghcr.io/iceteagroup/dbproxy-node` is the standalone server (`server/node/Dockerfile`, built from the
repository root). It reads its configuration from `/etc/dbproxy/dbproxy.json` and listens on port 8080 (the `listen`
settings of the file are overridden), as the non-root user `node`:

```bash
docker run -d -p 8080:8080 -v ./dbproxy.json:/etc/dbproxy/dbproxy.json:ro ghcr.io/iceteagroup/dbproxy-node:1.0.0-preview.1
```

The service accepts only HTTPS requests: put a TLS-terminating reverse proxy in front and list its address or network
in `trustedProxies` (for example `"172.16.0.0/12"`), or configure `tls` with a mounted certificate and key. Verified
here: the image built and passed the conformance suite (170 of 174, 4 skipped as for the plain server) with host
networking and plain HTTP on loopback; the reverse-proxy and certificate set-ups were not exercised.

## Express and Fastify

```js
import express from 'express';
import https from 'node:https';
import { dbproxy } from 'dbproxy-server/express';

const app = express();
const middleware = dbproxy(config);        // config object or loadConfigFile(...)
middleware.hooks.after('*', (ctx) => { /* … */ });
app.use(middleware);                       // or app.use(config.basePath, middleware) — the same path
https.createServer({ key, cert }, app).listen(8443);
```

```js
import Fastify from 'fastify';
import { dbproxyFastify } from 'dbproxy-server/fastify';

const app = Fastify({ https: { key, cert } });
const plugin = dbproxyFastify(config);
plugin.hooks.before(['open'], (ctx) => { /* … */ });
await app.register(plugin);                // no `prefix`: routes come from config.basePath
await app.listen({ port: 8443 });
```

The middleware answers only paths below `basePath` and calls `next()` for everything else; it reads the body itself
(or uses a Buffer from `express.raw({ type: 'application/vnd.dbproxy' })`) and never calls `next(err)`. The Fastify
plugin registers `GET/OPTIONS {basePath}`, `{basePath}/` and `{basePath}/v1/:op`, and, scoped to the plugin, content-type
parsers that hand the body stream to the service — so oversized bodies, wrong content types and every other failure are
answered as DbProxy errors (Error Structs), not as Fastify JSON errors. The service closes with the Fastify instance.
Both are verified with Express 5.3 and Fastify 5.12 over plain HTTP on loopback (`test/frameworks.test.js`); Express 4
and Fastify 4 are **not verified**. `createRequestHandler(service)` adapts the service to any `(req, res, next)` stack.

## TLS and reverse proxies

* Standalone: set `tls` (PEM files). Verified: HTTPS with a self-signed certificate (`test/security.test.js`) — not
  with the .NET client (the conformance run uses plain HTTP on loopback).
* Behind a reverse proxy (TLS terminated there): list the proxy's address in `trustedProxies`. A request from that
  address counts as HTTPS when the last `X-Forwarded-Proto` value is `https`, and the last `X-Forwarded-For` entry is
  the client address used for per-client limits, `bindSessionsToClientAddress`, hooks and `allowInsecureLoopback`.
  Verified with synthetic requests (`test/security.test.js`); **not verified** with a real proxy (nginx, …).
* The proxy must pass `POST` bodies of up to `limits.maxRequestBytes` and must not buffer or cache responses (they
  carry `Cache-Control: no-store`). Requests take as long as the database operation (command timeouts apply);
  configure the proxy's read timeout accordingly.

## Hooks

The semantics are those of [HOOKS.md](HOOKS.md); this is the JavaScript API.

```js
import { IsolationLevel, toWire, invalidOperation } from 'dbproxy-server';

server.hooks
  // log every operation with its outcome (no SQL text, no credentials)
  .after('*', (ctx) => log.info(`${ctx.sessionId} ${ctx.operation} ${ctx.error ? ctx.error.name : 'ok'}`))
  // block DDL
  .before(['execute'], (ctx) => {
    if (/\b(DROP|ALTER|TRUNCATE)\b/i.test(ctx.command.text)) ctx.reject('DDL is not allowed through this service.', 50001, '42000');
  })
  // answer a "virtual table" without the database
  .before(['execute'], (ctx) => {
    if (ctx.command.text === 'SELECT * FROM service_info' && ctx.executeMode === 'reader') {
      ctx.handled = true;
      ctx.result = { columns: [{ name: 'version', type: 'System.String' }], rows: [['1.0']] };
    }
  })
  // routing and per-session state at open
  .before(['open'], (ctx) => {
    if (ctx.openRequest.targetName === 'reports' && new Date().getUTCHours() < 6) ctx.openRequest.targetName = 'reports-replica';
    ctx.sessionItems.set('openedAt', Date.now());
  })
  // turn a known failure into a result
  .after(['execute'], (ctx) => {
    if (ctx.error?.info?.sqlState === '42P01' && ctx.executeMode === 'scalar') {
      ctx.error = null;
      ctx.result = 0;
    }
  })
  // hook objects
  .add({ operations: new Set(['execute', 'sessionEnded']), before(ctx) {}, after(ctx) {} });
```

* `before(operations, handler)` / `after(operations, handler)` / `add({ operations, before?, after? })`; `operations`
  is a name, an array or a Set of names, or `'*'`. Names: `open`, `close`, `ping`, `changeDatabase`,
  `beginTransaction`, `commit`, `rollback`, `savepoint`, `execute`, `executeBatch` (never raised: no batch support),
  `fetch`, `nextResult`, `closeReader`, `readerSchema`, `getSchema`, `cancel`, `sessionEnded` (protocol spellings such
  as `begin` or `next-result` are accepted). Handlers may be async; they run in registration order. Hooks are given
  to `createServer(config, { hooks })` as a `DbProxyHooks` or a function `(hooks) => …`, or added later through
  `.hooks`.
* Context (`HookContext`): `operation`, `phase` (`'before'`/`'after'`), `request` (the framework's request object;
  null for `sessionEnded`), `clientAddress`, `targetName`, `target` (the target's configuration), `sessionId` (8 hex
  digits), `userName`, `sessionItems` (a `Map` that lives as long as the session), `connection` (the provider
  connection — an internal interface), `transactionId`, `signal` (an `AbortSignal` aborted by a protocol `cancel`).
* Input per operation: `open` → `openRequest` `{ targetName, userName, password, options: [{ key, value }],
  connectTimeout }` (the target is resolved after the Before-handlers, so changing `targetName` routes the session;
  the allow-list is checked after them too); `execute` → `command` `{ text, type, timeout, prepare, parameters }`,
  `executeMode` (`'nonQuery'`, `'scalar'`, `'reader'`) and `behavior` (CommandBehavior flags); parameters are
  `HookParameter` objects (`name`, `direction`, `dbType`, `size`, `precision`, `scale`, `value` as a JavaScript value,
  `typedValue` as the exact wire value, `outputValue` after the operation) and plain `{ name, value }` objects may be
  pushed; `fetch`/`nextResult`/`closeReader`/`readerSchema` → `reader`, `command`; `beginTransaction` →
  `isolationLevel` (number or name, see `IsolationLevel`); `rollback`/`savepoint` → `savepointName`;
  `changeDatabase` → `databaseName`; `getSchema` → `schemaCollection`, `schemaRestrictions`; `cancel` → `cancelMode`;
  `sessionEnded` → `sessionEndReason` (`closed by client`, `idle timeout`, `server shutdown`).
* Outcome: `handled`, `result`, `error`, `reject(message, number = 0, sqlState = null)`. Results: `open` the provider
  connection; `execute` NonQuery a number, Scalar a JavaScript value (`undefined` = no rows, `null` = DBNull; a value
  the hooks leave unchanged keeps the driver's exact type, a new one is converted by JavaScript type — integer →
  Int32/Int64, other number → Double, bigint → Int64, string, Buffer → byte[], Date → DateTime (UTC) — or use
  `toWire(value, 'System.Decimal')` for an exact .NET type), Reader a reader, `{ columns: [{ name, type?,
  dataTypeName? }], rows }` (rows as arrays or objects; types inferred when omitted) or an array of such result sets
  (or a `ResultReader`); `readerSchema` a table `{ name, columns: [{ name, type }], rows }` or (columns kind) an array
  of column objects; `beginTransaction` `{ isolationLevel, supportsSavepoints }`; `getSchema` a table;
  `changeDatabase` the new database name. A result of the wrong shape is reported to the client as
  `InvalidOperationException`.
* Errors: `reject()` → kind `rejected` (message, number, SQLSTATE). Errors made with `invalidOperation`,
  `argumentError`, `notSupported`, `exceptionError(type, message)` or `dbError(info)` travel like the drivers' own
  exceptions (kind `exception`/`database`). Any other thrown value → kind `server` with its message and JavaScript type
  name (`TypeError`, a custom class name, …), or a generic message with `hideServerErrorDetails`. HTTP status: 500 for
  kind `server`, 200 for `rejected`, `database` and `exception` (as the ASP.NET server).
* `sessionEnded` hooks are notifications: their failures are logged, never sent. Hooks run inside the session's
  serialisation (one operation at a time per session) except `cancel`.

Differences from the ASP.NET API, by design of the platform: no `DbCommand`/`DbDataReader`/`DataTable` objects (the
JavaScript shapes above instead), no dependency injection, `request` instead of `HttpContext`, `signal` is not aborted
when the HTTP client disconnects. A hook that takes over `open` must supply an object implementing the internal provider
connection interface (`src/providers/*.js`) — possible but **not verified**.

## Numbered requests (`replay`)

The server offers the capability `replay` (PROTOCOL.md §5.4) to every client that lists it in `open`; there is nothing
to configure. With it, the .NET client resends a request whose outcome is unknown (connection reset, response cut off,
gateway 502/503/504), and the server guarantees that each request runs at most once:

* `open` with an `openNonce` (field 102): the first request with a nonce runs and its response (HTTP status and body)
  is kept for 2 minutes; a resend with the same nonce gets that response — the same session — waiting for it if the
  original is still running. At most 10 000 nonces are kept; past that, a resent open is not recognised and opens a
  second session, which the idle timeout closes (harmless, as the spec says).
* Every other request except `cancel` of a session that negotiated `replay` carries `seq` (100) and `ack` (101).
  Entries with `seq ≤ ack` are dropped; the first request with a `seq` runs and its complete response is kept; a
  resend gets the kept response, waiting for the original while it runs (it does not queue behind the session's
  other operations and does not run again). At most 8 unacknowledged responses are kept per session (the oldest go
  first), as in the ASP.NET server; a correct client has at most one request in flight besides `cancel`.
* Sessions that did not negotiate `replay` ignore fields 100–101; nonces are honoured for every `open`.
* Hooks see each request once: a resend is answered before the hooks and the operation run.
* The cache is per session and reached only with the session's token; kept responses (row blocks are bounded by
  `limits.maxBytesPerFetch`) stay in memory until acknowledged or the session ends. The nonce cache is
  swept with the idle sessions. A resent `close` whose first response was lost gets a `session` error, because the
  session no longer exists (as with the ASP.NET server).

Verified by the conformance suite's `ResilienceTests` (fault injection in the .NET client's HTTP handler: dropped
requests, dropped responses, 502 from a gateway, a client that stops waiting while the statement still runs; for
`execute`, `fetch`, `open`, `begin`, `commit`, `rollback`) on all five databases — the still-running case on
PostgreSQL, SQL Server, MySQL and Oracle only — and by `test/replay.test.js`.

## Errors and logging

No exception escapes the service: `DbProxyService.handle` answers every failure (including a failing body read or a
malformed request object) with an Error Struct; the HTTP handler, the Express middleware and the Fastify route catch
what remains (a response that cannot be written is logged); the idle sweeper and `sessionEnded` notifications log their
failures; driver socket callbacks (the PostgreSQL message parser, mysql2 command, tedious event handlers, scheduled
resumes) catch and route errors to the operation that is waiting. A process-wide `unhandledRejection` logger is installed
by the CLI only (`installProcessGuards(logger)` for embedding applications that want it). Verified by
`test/hooks.test.js` ("the service never throws", hook exceptions of every kind); driver-callback containment is by code
review.

The message of a `server` error is the exception's own message, which can name a host, port or file (a DNS or socket
error, a hook's exception). Deployments that must not reveal their internals should set `hideServerErrorDetails: true`
(PROTOCOL.md §8.2); database and driver-style errors (kinds `database`, `exception`) and rejections are unaffected.

Logged: session opened/closed (8 hex digits of the id, target, reason) at info; unexpected failures (kind `server`) at
error with the stack. Database errors are not logged (they go to the client). Credentials are never logged; SQL text
only with `logCommandText`.

## Implementation notes and known differences

* No server-side connection pool: each DbProxy session opens its own database connection (Open + Close 2–14 ms on
  loopback, against 0.5–0.7 ms for the ASP.NET Core server, which reuses the drivers' pools). Converting each value to
  its exact .NET representation in JavaScript makes reads from PostgreSQL, SQL Server and MySQL 0.11–0.20× as fast as
  the native drivers on loopback (SQLite: 0.84×); see docs/PERFORMANCE.md.

* **SQLite.** better-sqlite3 is synchronous: a long SQLite statement blocks the Node process — every session — until
  it finishes, and `Cancel()` cannot interrupt it (better-sqlite3 exposes no `sqlite3_interrupt`); the command timeout
  is the busy timeout, as in Microsoft.Data.Sqlite. better-sqlite3 refuses writes while an iterator is open, so other
  open readers of the session buffer their remaining rows before a statement runs. The statement splitting, parameter
  binding rules, type names (`dataTypeFromValue`), error texts and schema tables of Microsoft.Data.Sqlite are
  re-implemented.
* **PostgreSQL.** Results are requested in text format and converted as Npgsql converts the binary values; this
  assumes the server defaults `DateStyle=ISO` and `IntervalStyle=postgres` (other settings **not verified**). The type
  catalog (OIDs, ranges, enums, domains) is loaded once per target and kept, like the type cache of an Npgsql data
  source; types created afterwards are unknown to the server until it restarts (reported with a field-type error). KeyInfo schema queries and `ChangeDatabase` open a second connection with
  the session's credentials, which are therefore kept in memory for the session's lifetime (as inside Npgsql).
  `GetSchema("DataTypes")` is built as Npgsql's `GetDataTypes` builds it, from the same snapshot: Npgsql's own
  type-loading query (same SQL, same order) and its rules for which types get a row and how each row is filled
  (`src/providers/pg-datatypes.js`). Only what Npgsql hard-codes is stored: the CLR type of each built-in and extension
  type it can read (`src/providers/data/npgsql-type-mappings.json`; extension types: citext, hstore, ltree, lquery,
  ltxtquery, cube). Verified row by row (every column, in order) against Npgsql 11 on seven databases: fresh, empty,
  the suite's databases, one with enums, domains (over base types, enums, arrays, composites, domains), composites,
  user-defined ranges and the citext/hstore/ltree/cube extensions, and one with quoted names, a range over a domain and
  an enum named like a built-in type. PostGIS types (`geometry`, `geography`) are **not verified** (no PostGIS here):
  without an entry in the mapping file they get no row.
* **SQL Server.** tedious is used with SqlClient's session settings; two internal tedious modules are wrapped (value
  parser and token handler, scoped to connections created by this package) to get raw decimal/money/date bytes and
  DONE token details. Cancel and timeouts send an attention, as SqlClient. Static GetSchema tables (DataTypes,
  ReservedWords, …) and SqlClient's metadata SQL are captured from SqlClient 7 (`src/providers/data/`).
* **MySQL/MariaDB.** Commands run through a raw text-protocol command over mysql2's authenticated connection;
  parameters are substituted as MySqlConnector does. Cancel and command timeouts issue `KILL QUERY` from a second
  connection with the session's credentials (kept in memory, as in MySqlConnector). Closing a reader consumes the
  unread rows and results without reporting server errors met there, as `MySqlDataReader.Dispose` does (checked
  against MySqlConnector 3 for an error in an unread row and for a failing later statement); `ExecuteNonQuery` and
  `ExecuteScalar` still report them.
* **Oracle.** node-oracledb (thin mode) connects and runs the statements. `providers/oracle-patch.js` hooks a few of
  its internal functions (scoped to the values this package asks for) to keep the exact NUMBER text, the bytes of
  DATE/TIMESTAMP values, the precision, scale, sizes and identity flags of described columns, and to bind numbers and
  timestamps without going through JavaScript numbers and `Date`s. The provider reports what ODP.NET reports: the
  OracleDbType names and CLR types of the columns, values converted as ODP.NET converts them, parameters bound by
  position (ODP.NET's default `BindByName = false`) with ODP.NET's type inference, ORA-nnnnn messages with the help URL
  as ODP.NET shows them (node-oracledb's `Help: ` prefix removed), `OracleException` with `ErrorCode` E_FAIL; rows
  in a first block of 25 and then blocks of 1000 (an error inside a block loses that block's rows), PL/SQL implicit
  results as further results, `RecordsAffected` only for DML, compilation warnings as ORA-24344 InfoMessages,
  savepoints in an anonymous PL/SQL block, several open readers per connection; node-oracledb's statement cache is
  off (ODP.NET with `Self Tuning=false` describes every execution). `GetSchema` returns ODP.NET's collections as
  captured from ODP.NET 23.26 (`src/providers/data/odpnet-schema.json`). The session time zone is set to the
  machine's, as ODP.NET does. Known difference: a TIMESTAMP WITH TIME ZONE value with a region name (`Europe/Rome`) is
  returned with offset 0 (node-oracledb does not convert region names).
* Messages are the drivers' messages as produced on Linux (`\n` line separators); the reference traces were recorded
  on Linux.
* The optional `batch` capability (`execute-batch`) is **not implemented**: `open` never offers it, the client then
  reports `CanCreateBatch = false`, and `POST /v1/execute-batch` answers 404 like any unknown operation.
