# DbProxy security

## The model in one paragraph

DbProxy has **no security model of its own**. A client opens a session by sending a target name, a database user
and a password; the service hands those to the real database, which accepts or rejects them and then enforces its
own permissions on every statement. Consequently **putting a DbProxy service on the internet exposes the
database's login to the internet exactly as opening the database port would**: anyone who can reach the service
URL can try user names and passwords, and anyone holding valid credentials can run any SQL those credentials
allow. What the service adds is transport security (TLS), a fixed list of databases it will connect to, and
resource limits. Everything below states what that does and does not protect against.

Each protection is marked with how it was checked in this repository (test name or manual run).
"ASP.NET" means the ASP.NET Core server; the Java and Node.js servers document their own status in
[SERVER-JAVA.md](SERVER-JAVA.md) and [SERVER-NODE.md](SERVER-NODE.md).

## What the service protects

| Protection | Details | Checked by |
|---|---|---|
| **TLS only** | The server answers plain HTTP with 403 unless the request comes from a loopback address **and** `AllowInsecureLoopback` is set (development). Behind a TLS-terminating proxy, `X-Forwarded-Proto` is trusted only from addresses in `TrustedProxies`. The client refuses an `http://` service URL for any host other than localhost. | `ServerSecurityTests.PlainHttpIsRefusedUnlessLoopbackIsExplicitlyAllowed`, `ProtocolTests.ClientRefusesPlainHttpToRemoteHosts`; manual run: HTTPS with a pinned self-signed certificate works, default validation rejects the untrusted certificate, `curl` over plain HTTP gets 403 |
| **Fixed targets** | The client chooses a target by name. Host, port, file and every other connection setting come from the server's configuration. A client may add connection-string options only if the target's allow-list names them; options that select a host, port, file, pipe or credential source (`Host`, `Data Source`, `Server`, `Port`, `Integrated Security`, key files, …) are refused even if allow-listed, unless the operator sets `AllowUnsafeOptions` — the server refuses to start otherwise. `ChangeDatabase` is refused unless the target allows it. | `ProtocolTests.OptionsOutsideTheAllowListAreRefused`, `ProtocolTests.UnknownTargetIsRefused`, `ServerSecurityTests.UnsafeAllowListedOptionsStopTheServerAtStartup`, `ServerSecurityTests.ChangeDatabaseIsRefusedUnlessAllowed` |
| **No stored credentials** | User and password are used once, to open the real connection (the driver's connection pool may keep a pooled connection under that connection string, as in any application). The service has no accounts, stores no passwords and never logs them. On the client, `ConnectionString` no longer returns the password once the connection is open (`Persist Security Info=false`, as SqlClient). | code review (`DbProxyHandler.OpenAsync`, `ProviderAdapter.BuildConnectionString`); `ProtocolTests.ErrorsDoNotLeakServerDetails` |
| **Unguessable sessions bound to their creator** | A session is identified by 16 random bytes and authenticated by a separate 32-byte random token, both from a cryptographic generator and returned only in the `open` response. The server keeps only the SHA-256 of the token and compares in constant time. A wrong token and an unknown id produce the same answer (no oracle). Optionally (`BindSessionsToClientAddress`) a session is usable only from the address that opened it — off by default because mobile clients change address. | `ProtocolTests.SessionsRequireTheirToken` |
| **Limits** | Request body size (16 MiB, HTTP 413), sessions per client address (32) and in total (1 000) (HTTP 429), open readers per session (16), optional cap on command timeouts, optional limit of `open` attempts per client address per minute (`MaxOpenAttemptsPerMinute`, off by default), rows and bytes per fetch. | `ServerSecurityTests.SessionsPerClientAreLimited`, `…OpenReadersPerSessionAreLimited`, `…OpenAttemptsArePerClientRateLimited`, `ProtocolTests.HttpStatusCodes` (413) |
| **Idle sessions are closed** | A session unused for `IdleTimeoutSeconds` (300) is closed and an open transaction is **rolled back**, as when a client disappears from a database. A browser tab that vanishes without `Close()` therefore does not hold locks for long. | `ProtocolTests.IdleTimeoutRollsBack` (all four databases) |
| **Errors reach the client, never escape the service** | Every exception — database, driver, hook, service — becomes an error response; none escapes the request pipeline. Database errors carry the database's own message, number and state, unchanged. Other failures carry their exception type and message (never stack traces); set `HideServerErrorDetails` to replace those with a generic message. | `HookTests.ExceptionsThrownByHooksReachTheClient`, `HookTests.ServerErrorDetailsCanBeHidden` |
| **Policy hooks** | The operator's own code can inspect, block, change or answer any operation before or after it runs ([HOOKS.md](HOOKS.md)) — for example refuse DDL, restrict logins, audit. DbProxy itself still adds no security model; hooks are where a deployment adds its own. | `HookTests` |
| **No SQL or credentials in logs by default** | Logs record session open/close with an 8-hex-digit prefix of the session id and the target name. SQL text is logged only with `LogCommandText` (Debug level), which is off by default. | code review |
| **Browser rules** | CORS answers only origins in `AllowedOrigins` (empty = same origin only). The protocol uses no cookies, so another site cannot ride on ambient credentials (no CSRF). Responses carry `Cache-Control: no-store`. | `ProtocolTests.Cors`, `ProtocolTests.ResponsesAreNotCacheable` |

## What the service does not protect against

* **Password guessing.** Every `open` is a login attempt on the database. The database's own lockout and password
  policies apply; the service adds only the optional per-address attempt limit. An attacker who can reach the
  service can guess passwords as fast as the limits allow — exactly as with an open database port.
* **Anything valid credentials allow.** Whoever holds a working user name and password can run *any* SQL the
  database permits for that login — not only the statements your application uses. In a **browser (WebAssembly)
  application the connection string, including the password, is visible to the user of the page** (it is in the
  downloaded code or typed by the user). Never put a shared, privileged database account into a browser
  application. The intended model is one database login per end user (or a login that may only do what every user
  may do), with permissions granted in the database.
* **SQL injection in the application.** The service runs whatever SQL the client sends; use parameters.
* **Denial of service by expensive queries.** A session can run a query that occupies the database for a long
  time. The limits above bound the number of sessions, not the cost of a statement; use the database's statement
  timeouts and resource governance.
* **A compromised client.** Session tokens and passwords live in the client process (in the browser: in the page,
  reachable by XSS). Protect the application as you would any client holding database credentials.
* **SQLite targets.** SQLite has no logins: user and password are ignored and **anyone who reaches the service can
  read and write the SQLite file** of a SQLite target. Expose SQLite targets only on trusted networks or with
  files that may be public.
* **The link between the service and the database.** It uses whatever the target's connection string configures.
  The conformance configuration uses `TrustServerCertificate=true` for SQL Server, which is acceptable only on a
  local or private link.
* **Auditing.** The service does not record who ran which statement. Use the database's auditing.
* **Replay within a session.** Requests carry the session token; TLS protects it in transit. There is no
  per-request nonce: a stolen token is usable until the session closes or idles out.

## What an operator should do

(The database settings named here are features of the databases themselves; they were not exercised in this
repository's tests.)

1. **Do not expose the service to the whole internet if you can avoid it**: put it behind a VPN, an IP allow-list,
   or an authenticating reverse proxy (single sign-on in front of the service is compatible with DbProxy — the
   protocol is plain HTTPS POST).
2. **Use per-user, least-privilege database logins.** No `sa`, `postgres` or `root`. Grant only the tables and
   procedures the application needs. Consider read-only logins for read-only applications.
3. **Turn on the database's login protections**: password policy and lockout (SQL Server `CHECK_POLICY`,
   PostgreSQL `auth_delay`/`passwordcheck` or an external authenticator, MySQL `FAILED_LOGIN_ATTEMPTS`/
   `PASSWORD_LOCK_TIME`, MariaDB `max_password_errors`), and log failed logins.
4. **Limit login attempts at the edge**: set `MaxOpenAttemptsPerMinute` or rate-limit `POST …/v1/open` in the
   reverse proxy, and alert on HTTP 429 and on failed logins.
5. **Bound statement cost in the database**: PostgreSQL `statement_timeout` per role, MySQL
   `max_execution_time`, SQL Server Resource Governor; and cap `MaxCommandTimeoutSeconds` in the service.
6. **TLS**: use a certificate from a trusted CA, TLS 1.2+, HSTS on the host; configure `TrustedProxies` only with
   your own proxies' addresses; never set `AllowInsecureLoopback` in production.
7. **Keep the configuration narrow**: only the targets you need, empty option allow-lists unless needed,
   `ChangeDatabase` off, `RevealDataSource` off, CORS limited to your application's origins, a short
   `IdleTimeoutSeconds`.
8. **Keep `LogCommandText` off in production**; SQL text can contain personal data.
9. **Treat SQLite targets as unauthenticated.**

## Reporting

The repository has no private disclosure channel yet; until it does, contact the maintainer before publishing a
vulnerability.
