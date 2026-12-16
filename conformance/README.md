# DbProxy conformance suite

The suite runs the same ADO.NET scenarios twice — once with the native reference .NET driver straight against the
database, once with the DbProxy client through a DbProxy server — and compares what the application observes, line
by line: every value with its CLR type, every `GetFieldType`/`GetDataTypeName`, every typed getter's result or
exception, records affected, output parameters, schema tables, error numbers/states/messages, notices, transaction
and connection state. A server implementation is done when the suite passes against it.

| Part | Where |
|---|---|
| Test project (xUnit v3, .NET 10) | `dotnet/DbProxy.Conformance` |
| Databases and targets | `conformance.json` |
| Reference behaviour of the .NET drivers (what the suite compares against) | `reference/<database>/<Test>.native.txt` |
| Documented, intentional deviations | `dotnet/DbProxy.Conformance/KnownDeviations.cs`, PROTOCOL.md §11.3 |
| Scripts | `scripts/` |
| Trace tools | `tools/diffsum.py` (summarise differences), `tools/mapping.py` (regenerate docs/TYPE-MAPPING.md) |

## Running

```bash
conformance/scripts/start-local-dbs.sh          # PostgreSQL, MariaDB (local binaries), SQL Server and Oracle Free (docker); idempotent
conformance/scripts/run-aspnet.sh               # builds + starts the ASP.NET Core server, runs the suite over HTTP
conformance/scripts/run-java.sh                 # same for the Java server
conformance/scripts/run-node.sh                 # same for the Node.js server
conformance/scripts/run-suite.sh <url> <name>   # any running server
```

Without `DBPROXY_SERVER_URL` the test project hosts the ASP.NET Core server in-process (`dotnet run` in the project
directory), which is the fastest loop when working on the client.

Environment:

| Variable | Meaning |
|---|---|
| `DBPROXY_SERVER_URL`, `DBPROXY_SERVER_NAME` | server under test (set by `run-suite.sh`) |
| `DBPROXY_DATABASE_NAME` | database (and SQLite file) of the run. Concurrent runs against different servers use different names (`dbproxy_java`, `dbproxy_node`); the server's targets must use the same. `start-local-dbs.sh` creates them. For Oracle the name is the user (schema) the run connects as, in the pluggable database `FREEPDB1`. |
| `DBPROXY_DATABASES` | comma list of databases to test (default all five); unavailable databases are skipped with the reason |
| `DBPROXY_TRACE_DIR` | where `<db>/<Test>.native.txt` and `.proxy.txt` are written |
| `DBPROXY_TRACE_STACKS=1` | print the stack trace of every exception recorded in a trace |

xUnit filters work as usual: `-class DbProxy.Conformance.TypeTests`, `-method "...TypeMatrix"`.

## Server configuration expected by the suite

Each server script turns `conformance.json` into its server's configuration (`scripts/config-from-json.py` prints the
resolved targets). The suite expects:

* targets named `sqlite`, `postgresql`, `sqlserver`, `mysql`, `oracle` with the hosts/databases (Oracle: host, port and
  service) of `conformance.json`;
* credentials from the client (user/password in the DbProxy connection string; none for SQLite);
* `idleTimeoutSeconds` = 8, CORS origin `https://app.example`, `ChangeDatabase` allowed, the per-target option
  allow-list (`Application Name`), plain HTTP accepted from loopback.

## Reading a failure

A failing test prints the first differing lines. Both traces are in the trace directory:

```bash
python3 conformance/tools/diffsum.py conformance/results/<server-name>     # differences grouped by getter/type
diff conformance/results/<server>/postgresql/TypeMatrix.{native,proxy}.txt
```

## What is covered

| Class | Scenarios |
|---|---|
| TypeTests | every column type of a table per database (values, NULLs, extremes), literal expressions, ExecuteScalar types — each with GetValue, GetFieldType, GetDataTypeName and 26 typed getters |
| ParameterTests | parameter value types and the driver's inference, explicit DbTypes, names with/without prefix, missing parameters, markers in literals/comments, Prepare, output/input-output/return values (stored procedures, text commands) |
| ResultTests | records affected, multiple result sets, 5 000-row read across row blocks (hash), CommandBehavior (SingleRow, SingleResult, SchemaOnly, KeyInfo, SequentialAccess, CloseConnection), reader state errors |
| TransactionTests | commit/rollback/dispose, parallel-transaction and missing-transaction errors, all isolation levels, savepoints |
| ErrorTests | syntax, unknown objects, constraint violations, conversion, custom errors (RAISERROR/RAISE/SIGNAL/RAISE()), errors after the first result, several errors, errors inside a transaction — number, state, class, SQLSTATE, message, provider fields |
| SchemaTests | GetSchemaTable (default, KeyInfo, SchemaOnly), GetColumnSchema, GetSchema collections with restrictions |
| AdapterTests | DataAdapter Fill/FillSchema/paged Fill, DataTable.Load, Update through a CommandBuilder, Dapper |
| BehaviorTests | command timeout, Cancel() from another thread, cancellation tokens, notices/InfoMessage, connection lifecycle and StateChange, ChangeDatabase |
| BatchTests | DbBatch: CanCreateBatch, per-command RecordsAffected, readers over mixed commands, scalar, failure in the middle, transactions (skipped for servers without the optional `batch` capability) |
| ProviderSpecificTests | SQLite type names of columns without a declared type |
| ProtocolTests | discovery, session tokens, unknown targets, option allow-list, HTTP status codes, CORS, no-store, plain-HTTP refusal, idle timeout with rollback |
