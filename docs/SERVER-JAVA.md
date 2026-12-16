# DbProxy Java server

`server/java` is the Maven project **`com.iceteagroup:dbproxy-server`** (1.0.0-preview.2, MIT, Java 21; Java
packages `com.iceteagroup.dbproxy.*`): the
DbProxy protocol ([PROTOCOL.md](PROTOCOL.md)) as a standalone HTTPS server on the JDK's built-in HTTP server and as a
Jakarta Servlet filter, with server hooks ([HOOKS.md](HOOKS.md)) and numbered requests (optional capability `replay`,
PROTOCOL.md §5.4). It talks to the databases through JDBC and reproduces, on the wire, what the reference .NET drivers
do — so an application using the `System.Data.DbProxy` client sees the same values, types, schema tables and errors as
with Microsoft.Data.Sqlite, Npgsql, Microsoft.Data.SqlClient, MySqlConnector or ODP.NET.

| Database family | JDBC driver | Emulated .NET driver |
|---|---|---|
| `sqlite` | xerial sqlite-jdbc 3.53.4.0 (bundles SQLite 3.53.4; its low-level `DB` API is used for statement stepping) | Microsoft.Data.Sqlite 11 |
| `postgresql` | pgjdbc 42.7.14 (connection, authentication, TLS; commands are sent and their results read message by message on its protocol stream, as Npgsql sends and reads them; results in text format) | Npgsql 11 |
| `sqlserver` | Microsoft mssql-jdbc 13.6.2 | Microsoft.Data.SqlClient 7.1 |
| `mysql` (MySQL and MariaDB) | MariaDB Connector/J 3.5.11 (connection, authentication and packet framing; queries are sent and read one response at a time) | MySqlConnector 3 |
| `oracle` | Oracle JDBC `ojdbc11` 23.26.4.0.0 (thin, pure Java) | ODP.NET, managed (Oracle.ManagedDataAccess.Core 23.26.401) |

**Why MariaDB Connector/J for the MySQL family.** It is LGPL-2.1 (usable from an MIT project as an unmodified
dependency), whereas MySQL Connector/J is GPL-2.0 with the FOSS exception — a licence an MIT library should not force
on its users. It speaks both MySQL and MariaDB, and the tested server is MariaDB. Its protocol client can be driven one
server response at a time, which the emulation needs (MySqlConnector raises an error of a later statement from
`NextResult`, after the earlier results were read — Connector/J's own `Statement` would read ahead and lose them).

**Oracle JDBC for Oracle.** `ojdbc11` is Oracle's pure-Java (thin) driver: no Oracle Client libraries are needed, like
the managed ODP.NET it emulates. It is licensed under the Oracle Free Use Terms and Conditions (FUTC), which allow
redistribution, so it is bundled in the standalone jar and the Docker image (its licence text is
`META-INF/license.txt` there).

## Conformance status

Command (databases from `conformance/conformance.json`, started by `conformance/scripts/start-local-dbs.sh`):

```bash
DBPROXY_DATABASE_NAME=dbproxy_java conformance/scripts/run-java.sh      # DBPROXY_DATABASES=mysql … for a subset
```

`run-java.sh` builds the shaded jar (`mvn -q package -DskipTests`), turns `conformance.json` into a server
configuration (`conformance/.build/java/dbproxy-java.json`), starts the standalone server on
`http://127.0.0.1:5200/dbproxy` (`DBPROXY_JAVA_PORT`; log in `conformance/results/java-server.log`), runs the suite
over HTTP with the .NET client and stops the server. Result of the last run (2026-12-16, OpenJDK 21.0.13, SQLite
3.53.4, PostgreSQL 16.15, SQL Server 2022 16.0.4335, MariaDB 10.11.14, Oracle AI Database 26ai Free 23.26.4):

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
| StreamingTests | 4/4 | 4/4 | 4/4 | 4/4 | 4/4 | |
| BatchTests | 1/1 | skipped | skipped | skipped | 1/1 | |
| ResilienceTests (`replay`) | 4/4 (1 skipped) | 5/5 | 5/5 | 5/5 | 5/5 | |
| ProviderSpecificTests | 1/1 | | | | | |
| ProtocolTests | 1/1 (idle timeout) | 1/1 (idle timeout) | 1/1 (idle timeout) | 1/1 (idle timeout) | 1/1 (idle timeout) | 13/13 |
| **Total** | **40/40** | **39/39** | **39/39** | **39/39** | **40/40** | **13/13** |

Skipped: `BatchTests.Batches` for PostgreSQL, SQL Server and MySQL — this server does not offer the optional `batch`
capability (PROTOCOL.md §6.15) and the suite skips servers without it by design (for SQLite and Oracle the test runs
and passes: Microsoft.Data.Sqlite and ODP.NET have no `DbBatch` either); `ResilienceTests.AResendWaitsForTheOriginalStillRunning` for SQLite,
which the suite skips for every server (SQLite has no sleep function). There are no Java-specific entries in
`KnownDeviations.cs`.

## Build

Requires JDK 21 and Maven 3.9 (tested with OpenJDK 21.0.13 and Maven 3.9.11).

```bash
cd server/java
mvn -q package                      # compiles, runs the unit tests, builds both jars
mvn -q package -DskipTests          # without the unit tests (PostgresStreamingTest needs PostgreSQL, else it is skipped)
```

* `target/dbproxy-server-1.0.0-preview.2.jar` — the library (servlet filter, service, providers); the five JDBC
  drivers are ordinary Maven dependencies, `jakarta.servlet-api` 6.0 is `provided`. Carries `META-INF/LICENSE` and
  `META-INF/THIRD-PARTY-NOTICES.md` (material from Microsoft.Data.SqlClient, MySqlConnector and the .NET runtime).
* `target/dbproxy-server-1.0.0-preview.2-standalone.jar` — the runnable jar (`Main-Class`
  `com.iceteagroup.dbproxy.server.StandaloneServer`) with the SQLite, PostgreSQL, SQL Server and Oracle drivers inside, but
  **not MariaDB Connector/J** (see below). `META-INF/BUNDLED-COMPONENTS.txt` lists what it bundles and where each
  licence text is.
* `target/mariadb-java-client.jar` — a copy of MariaDB Connector/J for local runs and the conformance suite; it is
  never published.

### As a Maven dependency

```xml
<dependency>
  <groupId>com.iceteagroup</groupId>
  <artifactId>dbproxy-server</artifactId>
  <version>1.0.0-preview.2</version>
</dependency>
```

The five JDBC drivers, MariaDB Connector/J included, come along as normal dependencies from Maven Central. The
release profile (`mvn -P release deploy`) adds sources and javadoc jars, GPG signatures and the upload to the Maven
Central Portal; nothing has been published yet.

### MariaDB Connector/J is not bundled

MySQL/MariaDB targets need MariaDB Connector/J, which is licensed under the LGPL-2.1, so the standalone jar and the
Docker image do not contain it. Add it yourself, version 3.5.11 (the one tested):

1. Download `mariadb-java-client-3.5.11.jar` from Maven Central:
   `https://repo1.maven.org/maven2/org/mariadb/jdbc/mariadb-java-client/3.5.11/mariadb-java-client-3.5.11.jar`
2. Save it as **`mariadb-java-client.jar` in the directory of the standalone jar**: the jar's manifest
   (`Class-Path: mariadb-java-client.jar`) picks it up from there. Or put it on the class path yourself:
   `java -cp dbproxy-server-1.0.0-preview.2-standalone.jar:mariadb-java-client-3.5.11.jar com.iceteagroup.dbproxy.server.StandaloneServer --config dbproxy.json`.
3. In Docker, mount it at `/opt/dbproxy/mariadb-java-client.jar` (below).

When a MySQL/MariaDB target is configured and the driver is missing, the server refuses to start and prints these
instructions (exit code 1); the servlet filter fails its `init` with the same message. Servers without a MySQL target
do not need the driver.

## Configuration

One JSON file. Unknown keys are errors (a misspelt security setting must not be ignored silently).

```json
{
  "basePath": "/dbproxy",
  "listen": { "host": "0.0.0.0", "port": 8443 },
  "tls": { "keyStore": "/etc/dbproxy/server.p12", "keyStoreType": "PKCS12", "keyStorePasswordEnv": "DBPROXY_KEYSTORE_PASSWORD" },
  "allowInsecureLoopback": false,
  "trustedProxies": [],
  "idleTimeoutSeconds": 300,
  "allowedOrigins": ["https://app.example.com"],
  "bindSessionsToClientAddress": false,
  "hideServerErrorDetails": false,
  "logCommandText": false,
  "maxThreads": 256,
  "limits": { "maxSessionsPerClient": 32, "maxOpenAttemptsPerMinute": 30, "maxCommandTimeoutSeconds": 300 },
  "targets": {
    "sales": {
      "provider": "sqlserver",
      "url": "jdbc:sqlserver://sql.internal:1433;databaseName=Sales;encrypt=true",
      "allowedOptions": ["Application Name"]
    },
    "reports": {
      "provider": "postgresql",
      "url": "jdbc:postgresql://pg.internal:5432/reports?sslmode=verify-full",
      "allowedOptions": ["Application Name", "Search Path"]
    },
    "shop": { "provider": "mysql", "url": "jdbc:mariadb://maria.internal:3306/shop" },
    "erp": { "provider": "oracle", "url": "jdbc:oracle:thin:@//ora.internal:1521/ERPPDB" },
    "local": { "provider": "sqlite", "url": "jdbc:sqlite:/var/lib/dbproxy/local.db", "allowedOptions": ["Foreign Keys"] }
  }
}
```

| Option | Default | Meaning |
|---|---|---|
| `basePath` | `/dbproxy` | URL prefix: `GET {basePath}/` is discovery, `POST {basePath}/v1/{op}` the operations |
| `listen.host` / `listen.port` | `127.0.0.1` / 8443 | standalone server only (port 0 = any free port) |
| `tls.keyStore`, `keyStoreType` (`PKCS12`), `keyStorePassword` or `keyStorePasswordEnv`, `keyPassword` | none | standalone server only: TLS 1.3/1.2 with this key store. Prefer `keyStorePasswordEnv` (the name of an environment variable) so that the file holds no secret |
| `allowInsecureLoopback` | false | accept plain HTTP from loopback addresses (development only); every other request that is not HTTPS gets 403 |
| `trustedProxies` | empty | IP addresses or networks (`172.16.0.0/12`) whose `X-Forwarded-Proto` (HTTPS) and `X-Forwarded-For` (client address) are trusted |
| `idleTimeoutSeconds` | 300 | sessions unused this long are closed; open transactions are rolled back |
| `allowedOrigins` | empty | CORS origins (`*` allows any); empty = same-origin only |
| `bindSessionsToClientAddress` | false | a session is usable only from the address that opened it |
| `hideServerErrorDetails` | false | errors of kind `server` carry a generic message instead of the exception's message and type (PROTOCOL.md §8.2) |
| `logCommandText` | false | log SQL text at `FINE` (off: SQL can contain personal data) |
| `maxThreads` | 256 | standalone server: request threads |
| `limits.maxRequestBytes` | 16 MiB | larger requests get HTTP 413 |
| `limits.maxRowsPerFetch` / `maxBytesPerFetch` | 65 536 / 8 MiB | caps on one block of rows |
| `limits.maxOpenReadersPerSession` | 16 | |
| `limits.maxSessionsPerClient` / `maxSessions` | 32 / 1 000 | HTTP 429 on `open` |
| `limits.maxCommandTimeoutSeconds` | 0 (no cap) | caps `CommandTimeout`; 0 from the client becomes this value |
| `limits.maxOpenAttemptsPerMinute` | 0 (off) | `open` attempts per client address per minute (HTTP 429) |
| `limits.maxValueBytes` | 256 MiB | accepted but not enforced separately: a value is bounded by `maxRequestBytes` |

Targets:

| Option | Default | Meaning |
|---|---|---|
| `provider` | — | `sqlite`, `postgresql` (`postgres`), `sqlserver` (`mssql`), `mysql` (`mariadb`), `oracle` (`odp`) |
| `url` | — | JDBC URL **without credentials** (`jdbc:sqlite:`, `jdbc:postgresql:`, `jdbc:sqlserver:`, `jdbc:mariadb:`, `jdbc:mysql:` or `jdbc:oracle:thin:@//host:port/service`); a `user`/`password` in the URL (for Oracle anything before the `@`) or in `properties` is refused at startup |
| `properties` | empty | extra JDBC driver properties (strings), e.g. TLS settings of the driver |
| `allowedOptions` | empty | connection-string keywords a client may add, by their .NET driver names (synonyms resolved) |
| `allowChangeDatabase` | false | allow `ChangeDatabase` and a client-supplied database keyword (if also allow-listed) |
| `revealDataSource` | false | report the driver's data source instead of the target name |
| `allowUnsafeOptions` | false | allow-list keywords that choose host/port/file/credentials (otherwise the server refuses to start) |
| `maxConnectTimeoutSeconds` | 30 | cap for the client's `Connect Timeout` |

Client keywords the server can apply when a target allow-lists them (anything else in `allowedOptions` stops the
server at startup): SQLite `Foreign Keys`, `Recursive Triggers`, `Default Timeout`, `Cache`, `Pooling`; PostgreSQL
`Application Name`, `Search Path`, `Include Error Detail`, `Timezone`, `Options`, `SSL Mode`, `Keepalive`, `Pooling`,
`Database`; SQL Server `Application Name` (`App`), `Workstation ID` (`WSID`), `Packet Size`, `Encrypt`,
`TrustServerCertificate`, `Application Intent`, `Pooling`, `Initial Catalog` (`Database`); MySQL `Application Name`,
`Allow User Variables`, `Treat Tiny As Boolean`, `Convert Zero DateTime`, `Pooling`, `Database`; Oracle `Pooling`,
`Min Pool Size`, `Max Pool Size`, `Statement Cache Size`. Pooling and statement-cache keywords are accepted and ignored (a session is one connection). Credentials come from the client and go to the database; the
server stores none.

## Standalone server

```bash
java -jar dbproxy-server-1.0.0-preview.2-standalone.jar --config dbproxy.json     # or DBPROXY_CONFIG=dbproxy.json
java -jar dbproxy-server-1.0.0-preview.2-standalone.jar --config dbproxy.json --host 0.0.0.0 --port 8443
java -jar dbproxy-server-1.0.0-preview.2-standalone.jar --version
```

`--host`/`--port` override the configuration's `listen`. A configuration error (including a missing MariaDB driver)
is printed as one message and the process exits with code 1. Without `tls` the server accepts nothing but loopback
HTTP, and only when `allowInsecureLoopback` is set (it logs a
warning). A JVM shutdown (SIGINT/SIGTERM) closes every session, rolling back open transactions. Logging is
`java.util.logging` (configure it with `-Djava.util.logging.config.file=…`).

Programmatically (also how the hook tests start it):

```java
var hooks = new DbProxyHooks().before(DbProxyOperation.EXECUTE, ctx -> { /* … */ });
StandaloneServer server = StandaloneServer.start(ServerConfig.load(Path.of("dbproxy.json")), hooks);
// server.port(), server.service(); server.close()
```

## Docker

`server/java/Dockerfile` builds the standalone server (Maven on `maven:3.9-eclipse-temurin-21`, running on
`eclipse-temurin:21-jre` as the non-root user `dbproxy`). It listens on `0.0.0.0:8080` and reads its configuration
from `/etc/dbproxy/dbproxy.json`:

```bash
docker run -d -p 8080:8080 -v "$PWD/dbproxy.json:/etc/dbproxy/dbproxy.json:ro" ghcr.io/iceteagroup/dbproxy-java:1.0.0-preview.2

# with MySQL/MariaDB targets, also mount MariaDB Connector/J:
docker run -d -p 8080:8080 -v "$PWD/dbproxy.json:/etc/dbproxy/dbproxy.json:ro" \
  -v "$PWD/mariadb-java-client-3.5.11.jar:/opt/dbproxy/mariadb-java-client.jar:ro" \
  ghcr.io/iceteagroup/dbproxy-java:1.0.0-preview.2

docker build -t dbproxy-java server/java          # building it yourself
```

Requests must arrive over TLS: configure `tls` in the configuration and mount the certificate files, or put the
container behind a TLS-terminating reverse proxy listed in `trustedProxies` (plain HTTP from outside the container is
refused with 403). Verified here: the image builds; it runs as `dbproxy`, listens on 8080, refuses to start with a
MySQL target and no driver, and starts with the driver mounted. The build was run with this environment's network
proxy settings added; a TLS deployment of the image was **not verified**.

## Embedding: servlet filter

`com.iceteagroup.dbproxy.server.DbProxyFilter` (Jakarta Servlet 6) answers the requests below `basePath`
(relative to the context path) and passes every other request down the chain.

```xml
<filter>
  <filter-name>dbproxy</filter-name>
  <filter-class>com.iceteagroup.dbproxy.server.DbProxyFilter</filter-class>
  <init-param><param-name>config</param-name><param-value>/etc/dbproxy/dbproxy.json</param-value></init-param>
  <!-- optional: <init-param><param-name>basePath</param-name><param-value>/dbproxy</param-value></init-param> -->
</filter>
<filter-mapping><filter-name>dbproxy</filter-name><url-pattern>/*</url-pattern></filter-mapping>
```

or programmatically (`ServletContext.addFilter("dbproxy", new DbProxyFilter(config, hooks))`, also
`new DbProxyFilter(DbProxyService)`). The `listen`, `tls` and `maxThreads` settings are ignored there: the container
owns the connectors, so TLS is configured in the container or on a reverse proxy listed in `trustedProxies`
(`request.isSecure()` decides what counts as HTTPS on the direct hop). The filter compiles against
`jakarta.servlet-api` 6.0; running it in a container (Tomcat 10.1+, Jetty 12, …) is **not verified** — the
conformance suite runs against the standalone server.

## TLS and reverse proxies

* Standalone: set `tls` (PKCS12 or JKS key store); TLS 1.3 and 1.2 are enabled. **Not verified** end to end: the
  conformance run uses plain HTTP on loopback.
* Behind a reverse proxy (TLS terminated there): list the proxy's IP address in `trustedProxies`. A request from that
  address counts as HTTPS when `X-Forwarded-Proto` is `https`, and the right-most `X-Forwarded-For` entry that is not a
  trusted proxy is the client address used for per-client limits, `bindSessionsToClientAddress` and hooks. A request
  with `X-Forwarded-For` never counts as a loopback client. **Not verified** with a real proxy (nginx, …).
* The proxy must pass `POST` bodies of up to `limits.maxRequestBytes` and must not buffer or cache responses (they
  carry `Cache-Control: no-store`). Requests take as long as the database operation; configure its read timeout.

## Security

* Session ids (16 bytes) and tokens (32 bytes) come from `SecureRandom`; only the SHA-256 of the token is kept and it
  is compared in constant time (`MessageDigest.isEqual`). An unknown id and a wrong token fail identically (same
  work, same error), so the error is no oracle for valid ids.
* Limits answer 413 (request size) and 429 (sessions per client, sessions, open attempts); the reader limit is an
  error of kind `limit`, the command-timeout cap is applied silently; idle sessions are swept (open transactions
  rolled back).
* Allow-listing a keyword that chooses where or as whom the server connects (host, port, file, user, password,
  certificates, …) stops the server at startup unless the target sets `allowUnsafeOptions`.
* Credentials are never logged and never stored beyond the connection (exceptions: PostgreSQL keeps the password in
  memory to reconnect for `ChangeDatabase`, as Npgsql does; MySQL's cancel opens a second connection with them, as
  MySqlConnector does). SQL text is logged only with `logCommandText`.
* Errors of kind `server` carry the exception's message and Java type (set `hideServerErrorDetails` to replace them by
  a generic message); stack traces never leave the server.
* CORS per PROTOCOL.md §3.4; unknown operations answer 404 (before the method check), wrong methods 405, wrong content
  types 415, plain HTTP 403.

## Hooks

The semantics are those of [HOOKS.md](HOOKS.md); this is the Java API (package `com.iceteagroup.dbproxy.hooks`).

```java
var hooks = new DbProxyHooks()
    // log every operation with its outcome (no SQL text, no credentials)
    .after(DbProxyOperation.ALL, ctx -> log.info(ctx.sessionId() + " " + ctx.operation() + " " + (ctx.exception() == null ? "ok" : "failed")))
    // block DDL
    .before(DbProxyOperation.EXECUTE, ctx -> {
        if (ctx.command().text().matches("(?is).*\\b(DROP|ALTER|TRUNCATE)\\b.*")) ctx.reject("DDL is not allowed through this service.", 50001, "42000");
    })
    // answer a "virtual table" without the database
    .before(DbProxyOperation.EXECUTE, ctx -> {
        if (ctx.command().text().equals("SELECT * FROM service_info") && ctx.executeMode() == ExecuteMode.READER) {
            ctx.setResult(SyntheticReader.builder().column("version", "System.String").row("1.0").build());
            ctx.setHandled(true);
        }
    })
    // routing and per-session state at open
    .before(DbProxyOperation.OPEN, ctx -> {
        if (ctx.openRequest().targetName().equals("reports") && LocalTime.now(ZoneOffset.UTC).getHour() < 6) ctx.openRequest().setTargetName("reports-replica");
        ctx.sessionItems().put("openedAt", Instant.now());
    })
    // turn a known failure into a result
    .after(DbProxyOperation.EXECUTE, ctx -> {
        if (ctx.exception() instanceof ProxyException pe && "42P01".equals(pe.error().sqlState) && ctx.executeMode() == ExecuteMode.SCALAR) {
            ctx.setException(null);
            ctx.setResult(0);
        }
    })
    // hook classes
    .add(new AuditHook());   // implements DbProxyHookHandler { operations(); before(ctx); after(ctx); }
```

* Registration: `before(operation or Set<DbProxyOperation>, handler)`, `after(…)`, `add(DbProxyHookHandler)`;
  handlers run in registration order. `DbProxyOperation.ALL` and `allExceptSessionEnded()` are predefined sets
  (`EnumSet.of(…)` for others). Hooks are passed to `new DbProxyService(config, hooks)`,
  `StandaloneServer.start(config, hooks)` or `new DbProxyFilter(config, hooks)`, or added later through
  `service.hooks()`. The standalone server and a filter configured through `web.xml` also register every
  `DbProxyHookHandler` found by `ServiceLoader` (`META-INF/services/com.iceteagroup.dbproxy.hooks.DbProxyHookHandler`
  in a jar on the class path: `java -cp dbproxy-server-…-standalone.jar:my-hooks.jar com.iceteagroup.dbproxy.server.StandaloneServer --config …`).
  Handlers may throw any exception (checked ones included).
* Context (`HookContext`): `operation()`, `phase()`, `httpRequest()` (the `com.sun.net.httpserver.HttpExchange` or the
  `HttpServletRequest`; null for `SESSION_ENDED`), `clientAddress()`, `targetName()`/`target()`, `sessionId()` (8 hex
  digits), `userName()`, `sessionItems()` (a map that lives as long as the session), `connection()` (the real
  `java.sql.Connection`), `inTransaction()`/`transactionId()`.
* Input per operation: `OPEN` → `openRequest()` (`targetName`, `userName`, `password`, `options`, `connectTimeout`,
  all settable; the target is resolved and the allow-list checked after the Before-handlers, so changing
  `targetName` routes the session); `EXECUTE` → `command()` (`HookCommand`: `text`, `commandType`, `timeoutSeconds`,
  mutable `parameters()` of `HookParameter` — `name`, `direction`, `dbType`, `size`, `value` as a wire value, settable,
  `outputValue()` after the operation; `parameter(name)` finds one; `new HookParameter(name, value)` adds one),
  `executeMode()` and `behavior()`/`setBehavior` (CommandBehavior flags); `FETCH`, `NEXT_RESULT`, `CLOSE_READER`,
  `READER_SCHEMA` → `reader()`, `command()`; `BEGIN_TRANSACTION` → `isolationLevel()`/`setIsolationLevel(IsolationLevel)`;
  `ROLLBACK` (to a savepoint) and `SAVEPOINT` → `savepointName()`; `CHANGE_DATABASE` → `databaseName()` (settable);
  `GET_SCHEMA` → `schemaCollection()`, `schemaRestrictions()` (settable); `CANCEL` → `cancelMode()`;
  `SESSION_ENDED` → `sessionEndReason()` (`closed by client`, `idle timeout`, `server shutdown`).
* Outcome: `handled()`/`setHandled`, `result()`/`setResult`, `exception()`/`setException`, `reject(message[, number,
  sqlState])`. Results: `OPEN` the provider's `ConnectionHandle` (a take-over may supply an open `java.sql.Connection`
  of the target's driver: the provider adopts it); `EXECUTE` NonQuery an `Integer`, Scalar the value (a wire value:
  `Integer`, `Long`, `String`, `BigDecimal`, `byte[]`, `WireValues.*`; null = no rows, `DbNull.INSTANCE` = DBNull),
  Reader a `ProxyReader` (`SyntheticReader` builds one from columns — name and CLR type — and rows, with several
  result sets if needed); `READER_SCHEMA` a `WireTable` (or, for GetColumnSchema, a `List<ColumnInfo>`);
  `BEGIN_TRANSACTION` a `ConnectionHandle.TxInfo`; `GET_SCHEMA` a `WireTable`; `CHANGE_DATABASE` the new database
  name. A result of the wrong type reaches the client as `InvalidOperationException`.
* Errors: `reject()` (or throwing `DbProxyRejectedException`) → kind `rejected` with message, number and SQLSTATE.
  After-handlers see failures of the operation already translated: a database error is a `ProxyException` whose
  `error()` holds what the client will get (kind `database`, the reference driver's exception type, `number`,
  `sqlState`, …). `ProxyException.invalidOperation(…)`/`ProxyException.clr(type, message)` travel as that BCL
  exception; Java exceptions with an obvious counterpart do too (`IllegalStateException` → InvalidOperationException,
  `IllegalArgumentException` → ArgumentException, `NumberFormatException` → FormatException,
  `UnsupportedOperationException` → NotSupportedException, `ArithmeticException` → OverflowException,
  `ClassCastException` → InvalidCastException, `IndexOutOfBoundsException` → IndexOutOfRangeException,
  `TimeoutException` → TimeoutException, `CancellationException` → OperationCanceledException). Anything else → kind
  `server` with its message and Java type name (HTTP 500), or the generic message with `hideServerErrorDetails`.
* `SESSION_ENDED` handlers are notifications: their failures are logged, never sent. Hooks run inside the session's
  lock (one operation at a time per session) except `CANCEL`.

Differences from the ASP.NET API, by design of the platform: hooks see the client's command (`HookCommand`) rather
than a fully built driver command — the provider then builds the real JDBC statement from it with the reference
driver's rules (sp_executesql for SQL Server, client-side substitution for MySQL, Npgsql's parameter rewriting for
PostgreSQL); `java.sql.Connection` instead of `DbConnection`; `SyntheticReader`/`WireTable` instead of
`DataTableReader`/`DataTable`; `ServiceLoader` instead of dependency injection; no `CancellationToken` (a protocol
`cancel` interrupts the statement as usual). `EXECUTE_BATCH` exists in the enumeration but is never raised (no batch
support, below). A take-over of `OPEN` with a hook-supplied PostgreSQL connection cannot `ChangeDatabase` (no
credentials are known to reconnect).

Verified by `HookTest` (15 tests over HTTP against an in-memory SQLite target, mirroring the eleven scenarios of the
ASP.NET `HookTests` plus take-over of `OPEN`, translated errors in After-handlers, reader hooks and execute modes).

## Numbered requests (`replay`)

The server offers the capability `replay` (PROTOCOL.md §5.4) to every client that lists it in `open`; there is nothing
to configure.

* `open` with an `openNonce` (field 102): the first request with a nonce runs and its complete response (HTTP status
  and body) is kept for 2 minutes; a resend with the same nonce gets that response — the same session — waiting for it
  if the original is still running. At most 10 000 nonces are kept; past that, a resent open opens a second session,
  which the idle timeout closes.
* Every other request except `cancel` of a session that negotiated `replay` carries `seq` (100) and `ack` (101).
  Responses with `seq ≤ ack` are dropped; the first request with a `seq` runs and its response is kept; a resend gets
  the kept response, waiting for the original while it runs. At most 8 unacknowledged responses are kept per session,
  as in the ASP.NET server.
* Hooks see each request once: a resend is answered before the hooks and the operation run.

Verified by the conformance suite's `ResilienceTests` (fault injection in the .NET client: dropped requests, dropped
responses, gateway 502s, a client that stops waiting while the statement still runs).

## Errors and logging

No exception escapes the service: `DbProxyService.handle` answers every failure — of the database, the driver, a hook,
the service or the request itself — with an Error Struct (a response that can no longer be written is logged); the
standalone server's handler and the filter add a last catch-all; the idle sweeper and `SESSION_ENDED` notifications
log their failures and continue. Driver errors become the reference driver's exception (§11 of the protocol); errors
raised while reading ahead are kept as `pendingError` and raised where the native driver raises them (§7.4).

Logged (`java.util.logging`): sessions opened/closed (8 hex digits of the id, target, reason) at `INFO`; Java
exceptions mapped to a BCL type at `WARNING`; unexpected failures (kind `server`) at `SEVERE` with the stack. Database
errors are not logged (they go to the client).

## Implementation notes and known differences

* The standalone server uses the JDK's `com.sun.net.httpserver` and turns on `TCP_NODELAY`
  (`sun.net.httpserver.nodelay=true`, unless set explicitly): with the JDK default every response waited ~40 ms for
  the client's delayed ACK (measured: `ExecuteScalar` 44 ms → 0.3–1.0 ms, docs/PERFORMANCE.md). Response bodies are
  written in 32 KiB slices: the socket channel copies every write into a temporary direct buffer that each HTTP thread
  keeps, sized by its largest write, so whole fetch blocks (up to `maxBytesPerFetch`) on every thread exhausted the
  direct memory of a small heap (`-Xmx64m` allows 64 MB). A response that fails part-way closes the connection, so that
  the client does not wait for the rest of the body.
* No server-side connection pool: each DbProxy session opens its own database connection (Open + Close 2–16 ms on
  loopback, against 0.5–0.7 ms for the ASP.NET Core server, which reuses the drivers' pools).

* **SQLite.** sqlite-jdbc's low-level `DB` API (`prepare`, `step`, `column_*`, `bind_*`) is used through reflection,
  so statements run one at a time as Microsoft.Data.Sqlite runs them (its statement splitting, its parameter binding
  rules and formats, `SqliteException` texts with extended codes, `BEGIN IMMEDIATE`/`read_uncommitted` transactions).
  Column origins (`BaseTableName`, …) come from `EXPLAIN` of the statement, since sqlite-jdbc exposes no
  `sqlite3_column_table_name`.
* **PostgreSQL.** Results are in text format and converted as Npgsql converts the binary values (assumes
  `DateStyle=ISO`, `IntervalStyle=postgres`; other settings **not verified**). Parameters are rewritten as Npgsql
  rewrites them; the type catalog is loaded once per target, like Npgsql's type cache.
* **PostgreSQL readers stream.** A command is sent as Npgsql sends it — Parse/Bind/Describe/Execute for each statement
  and one Sync — directly on pgjdbc's protocol stream (`PgStreamResults`; pgjdbc keeps the login, TLS, encoding,
  parameter statuses and transaction state), and its results are read one message at a time as the reader asks for
  rows: nothing is collected, the server produces rows while the client fetches blocks and TCP flow control holds it
  back when the client is slower, so a reader costs the Java server the block being fetched. Errors surface where
  Npgsql raises them: rows before an error in a statement are delivered first and the error comes from the `Read`
  that reaches it; the first row of each result is read ahead (`HasRows`), so an error before it comes from
  `ExecuteReader`/`NextResult`; `NextResult` and `Close` consume the rows left behind and raise the errors in them.
  Memory check (OpenJDK 21, `DBPROXY_JAVA_OPTS=-Xmx64m`, the .NET client reading
  `SELECT g, md5(g::text) FROM generate_series(1, 5000000) g`): all 5,000,000 rows in 6.0–6.7 s, at most 8 MB of
  heap in use after any GC. The previous server (which let pgjdbc collect the results) failed at `ExecuteReader`
  after 1.3 s with `OutOfMemoryError: Java heap space` and lost the session; with `-Xmx4g` it delivered the rows in
  9.8 s, the first after 6.4 s, with up to 889 MB of heap in use after a GC. Small commands cost the same as before
  (`ExecuteScalar` 0.23–0.27 ms, a 100-row reader 0.9–1.0 ms on loopback).
* **The transaction of a PostgreSQL command** is the one PostgreSQL gives a pipeline outside a transaction block, as
  with Npgsql: nothing is added around the command; its statements run in one implicit transaction that commits at the
  Sync, after the last statement has run, and that an error in any statement rolls back. The server runs ahead of the
  reader only as far as the socket buffers allow, so for a large result the commit happens when the reader has
  consumed it: closing the reader early consumes the rest and commits, as Npgsql's `Close` does (an `INSERT …
  RETURNING` read part-way and then closed inserts all its rows, as with Npgsql). Cancel and command timeouts cancel
  the statement on the server: the rows already sent are delivered, then the error (`Query was cancelled`, or the
  timeout's `Exception while reading from stream`), and the command is rolled back. The command timeout applies to
  every wait for the server, as Npgsql applies it to every read. When the client closes the connection while a reader
  still streams, the remaining results are consumed first, as the drivers' `Connection.Close` does, so the command
  completes and commits (`StreamingTests.ConnectionClosedWithAReaderOpen`, the same with all five reference drivers).
  When the session ends otherwise — idle timeout, server shutdown — the database connection is closed without reading
  on and PostgreSQL rolls back what the command had not completed (and an open client transaction). Inside a client
  transaction commands simply run as part of it. Statements that cannot run in a transaction block (`VACUUM`,
  `CREATE/DROP DATABASE`, `… CONCURRENTLY`, `ALTER SYSTEM`, …) run as with Npgsql, since no transaction is added.
  While a reader is open the connection is busy, as with Npgsql: `BeginTransaction` fails with *Connection is busy*,
  commands, `GetSchema`, `Commit`, `Rollback` and savepoints with `A command is already in progress: …`; since a DbProxy
  transaction ends with a failed `Commit`/`Rollback` (the client marks it completed), the database transaction is then
  rolled back as soon as the reader is done. The schema of an open reader (`KeyInfo`, `GetColumnSchema`) is queried on
  a second connection, as Npgsql queries it on a clone of the connection; `ChangeDatabase` consumes an open reader's
  results first.
* **PostgreSQL commands that do not stream** are run by pgjdbc's `QueryExecutor` and their results collected:
  `SchemaOnly` (Describe without Execute), commands containing `COPY` (pgjdbc refuses the copy sub-protocol outside its
  `CopyManager`, as Npgsql refuses it outside its import/export API), and multi-statement commands whose statements
  after the first exceed 64 KiB (the server could block sending the first statement's rows while the rest is still
  being written; a single statement is read whole by the server before it answers). A server-side cursor (a portal
  fetched N rows at a time through pgjdbc's executor) was not used: pgjdbc discards the rows of a fetch that ends in an
  error, and a portal needs a transaction block, which would change when commands commit compared with Npgsql.
* Remaining PostgreSQL difference: after `ChangeDatabase` with an open reader, rows already sent to the client can
  still be read, where Npgsql's reader is closed.
* **SQL Server.** Commands with parameters run as `sp_executesql` with SqlClient's declaration list; stored procedures
  as `{? = call …}`; KeyInfo uses `SET NO_BROWSETABLE ON` and mssql-jdbc's column metadata (read by reflection) for the
  schema table; SchemaOnly uses `SET FMTONLY ON`. Update counts of DDL statements are not reported by mssql-jdbc in
  every case; a heuristic (whether the batch contains DML) decides RecordsAffected for them. `tinyint` and `smallint`
  inside `sql_variant` both arrive as `Short` from mssql-jdbc. Static `GetSchema` tables come from SqlClient's
  `SqlClientMetaData.xml` (MIT, copied with attribution).
* **MySQL/MariaDB.** Connector/J is used for connection, authentication and packet framing only: queries are
  substituted as MySqlConnector does (raw `_binary` bytes included), sent as raw COM_QUERY packets and read one
  response at a time, one row per round (`setFetchSize(1)` streaming); values are decoded from the text protocol with
  MySqlConnector's column readers (System.Decimal parsing, zero dates, `BIT`, `CHAR(36)` Guids). Connector/J always
  requests `CLIENT_IGNORE_SPACE`; the server removes `IGNORE_SPACE` from the session's `sql_mode` again after
  connecting (unless the global mode has it). `ServerVersion` adds the `5.5.5-` prefix that MariaDB servers before 11.0
  send in the handshake (Connector/J strips it; for MariaDB 11+ the prefix is assumed absent — **not verified**).
  `Prepare()` is a no-op (MySqlConnector prepares on the server; results agree for the tested statements). Stored
  procedure parameters are read from `information_schema.parameters` (MySqlConnector tries `mysql.proc` first). Cancel
  and command timeouts issue `KILL QUERY` from a second connection, as MySqlConnector does.
* **Oracle.** ojdbc connects and runs the statements; the provider reports what ODP.NET reports: the OracleDbType names
  and CLR types of the columns (NUMBER by precision and scale: `Int16`/`Int32`/`Int64`/`Single`/`Double`/`Decimal`),
  values read exactly (NUMBER as `BigDecimal`, DATE/TIMESTAMP/INTERVAL from their bytes; TIMESTAMP WITH LOCAL TIME ZONE in
  the machine's time zone, which ODP.NET sets as the session time zone, as does the server after connecting),
  parameters bound by position (ODP.NET's default `BindByName = false`) with ODP.NET's type inference (numbers bound
  exactly, doubles with 15 significant digits; output numbers returned as text), ORA-nnnnn messages with the help URL
  as ODP.NET shows them, `OracleException` with `ErrorCode` E_FAIL. Rows arrive in a first block of 25 and then
  blocks of 1000, as ODP.NET fetches them (an error inside a block loses that block's rows, as with ODP.NET); PL/SQL
  implicit results (`DBMS_SQL.RETURN_RESULT`) are the reader's further results; `RecordsAffected` is only reported for
  DML; a compilation warning raises ORA-24344 as an InfoMessage; savepoints run in an anonymous PL/SQL block with the
  name unquoted, `Release` does nothing and `ChangeDatabase` is not supported, as with ODP.NET; several readers can be
  open on one connection. `GetSchema` returns ODP.NET's collections as captured from ODP.NET 23.26 (static ones as
  captured, the others by running ODP.NET's population query with the restrictions bound by name).
  `GetSchemaTable`: ojdbc does not report the character semantics and identity of a column, so they come from the data
  dictionary (`ALL_TAB_COLUMNS`, `ALL_TAB_IDENTITY_COLS`) for columns of the base table; for an expression such as
  `CAST(x AS VARCHAR2(10 CHAR))` `IsByteSemantic` is reported as true, where ODP.NET reports false — **known
  difference**. ojdbc's cancel (command timeout, `Cancel()`, cancellation token) interrupts SQL and running PL/SQL, but
  **not a statement waiting in `DBMS_SESSION.SLEEP`**: that statement completes normally, whereas ODP.NET raises the
  cancellation error when the wait ends (the conformance suite's cancel tests therefore use a busy PL/SQL loop on Oracle).
* Messages are the drivers' messages as produced on Linux; the reference traces were recorded on Linux.
* The optional `batch` capability (`execute-batch`) is **not implemented**: `open` never offers it, the client then
  reports `CanCreateBatch = false`, and `POST /v1/execute-batch` answers 404 like any unknown operation.

## Unit tests

`mvn test`: 56 tests, all passing — `TrustedProxyNetworkTest` (2: networks in `trustedProxies`, no name lookups), `WireCodecTest` (15: varint and zigzag boundaries, decimal two's complement,
GUID byte order, UTF-8 with unpaired surrogates, .NET ticks, arrays, Structs, RowBlock row counts, tables, truncation),
`MySqlEmulationTest` (9: MySqlConnector's parameter parsing and literals, raw binary values, round-trip double
formatting, System.Decimal parsing and range, type mapping, procedure parameter types), `HookTest` (15, described under
Hooks), `PgStreamResultsTest` (6: which PostgreSQL commands stream and which are collected by pgjdbc) and
`PostgresStreamingTest` (9, against PostgreSQL through the standalone server: rows before an error first and the
command rolled back; a reader closed early commits as Npgsql; closing the connection with a streaming reader finishes
the command and commits as Npgsql; rollback when the session ends with a streaming reader by idle timeout and server
shutdown; cancel; per-read command timeout; a reader inside a client transaction and
Commit while it is open; `VACUUM`, `… CONCURRENTLY`, `CREATE/DROP DATABASE`, explicit `BEGIN`/`ROLLBACK` in command
text). `PostgresStreamingTest` uses `DBPROXY_TEST_POSTGRES_URL` (default
`jdbc:postgresql://127.0.0.1:5432/dbproxy_java`), `DBPROXY_TEST_POSTGRES_USER` (`postgres`) and `DBPROXY_TEST_PASSWORD`
(default: `conformance/conformance.json`), and is skipped when PostgreSQL cannot be reached; the other tests need no
database.
