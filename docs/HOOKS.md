# Server hooks

Hooks let the developer of a DbProxy service pre-process and post-process every operation: log it, block it, change
it, answer it without the database, change its result, or turn a failure into a result. Handlers chain in
registration order.

The semantics below are the same for every server implementation; the API section shows the ASP.NET Core one
(NuGet package `IceTeaGroup.DbProxy-NT.Server`). Hooks are a server-side extension point: the wire protocol is unchanged except for the error
kind `rejected` (PROTOCOL.md §8.2).

## Semantics

Every operation runs as:

```
Before-handlers (in order)  →  the operation  →  After-handlers (in order)  →  response
```

| In a Before-handler | Effect |
|---|---|
| change the input (`Command` text/parameters/timeout, `OpenRequest`, `IsolationLevel`, `DatabaseName`, `SchemaCollection`, `Behavior`, …) | the operation runs with the changed input |
| set `Handled = true` (and `Result`) | **take over**: the operation is not run; `Result` is used as its result; the remaining Before-handlers are skipped |
| call `Reject(message, number, sqlState)` or throw | **cancel**: the operation is not run; the remaining Before-handlers are skipped; the client gets the error |

| In an After-handler (runs for every outcome: success, take-over, failure, rejection) | Effect |
|---|---|
| replace `Result` | **override** the result |
| call `Reject(...)`, set `Exception`, or throw | **cancel**: the client gets an error (a completed database operation is not undone — use a transaction) |
| set `Exception = null` and `Result` | **recover**: a failed or rejected operation becomes a success |
| set `Handled = true` | the remaining After-handlers are skipped |

Whatever `Exception` holds at the end goes to the client; **no exception ever escapes the service** (not from the
operation, not from a hook, not from the HTTP plumbing). A rejection reaches the client as a `DbProxyException` with
`Kind == "rejected"` and the given message, `Number` and `SqlState`; any other exception keeps its normal mapping
(database errors as they are; `InvalidOperationException`, `ArgumentException`, … as the same BCL type; anything else
as kind `server` with its type and message).

### What each operation offers

| Operation | Input a Before-handler may change | `Result` (type) | Take over (`Handled`) |
|---|---|---|---|
| `Open` | `OpenRequest`: `TargetName` (routing), `UserName`, `Password`, `Options`, `ConnectTimeout` | `DbConnection` (open) | yes — supply your own open connection |
| `Execute` | `Command` (the real, fully built `DbCommand`), `Behavior` | NonQuery: `int`; Scalar: the value (`null` = no rows); Reader: `DbDataReader` | yes — e.g. a `DataTableReader` |
| `ExecuteBatch` | `Batch` (the real `DbBatch`), `Behavior` | as `Execute` | yes |
| `Fetch`, `NextResult`, `CloseReader` | — (`Reader` is visible) | — | no (Handled only ends the Before chain) |
| `ReaderSchema` | — | `DataTable` (GetSchemaTable) or `IReadOnlyCollection<DbColumn>` | yes |
| `BeginTransaction` | `IsolationLevel` | `DbTransaction` | yes |
| `Commit`, `Rollback` | — (`Transaction`, `SavepointName` visible) | — | yes — the hook ended the transaction itself; the service then forgets it |
| `Savepoint` | — | — | yes |
| `GetSchema` | `SchemaCollection`, `SchemaRestrictions` | `DataTable` | yes |
| `ChangeDatabase` | `DatabaseName` | the new database name | yes |
| `Ping` | — | — | yes |
| `Cancel` | — (`CancelMode`) | — | yes (the cancel is not performed) |
| `Close` | — | — | no |
| `SessionEnded` | After only — notification with `SessionEndReason` ("closed by client", "idle timeout", "server shutdown"); failures are logged, not sent | — | — |

Every context also carries: `Operation`, `Phase`, `HttpContext` (null for SessionEnded from the idle sweeper),
`ClientAddress`, `TargetName`/`Target`, `SessionId` (8 hex digits), `UserName`, `Connection`, `Transaction`,
`SessionItems` (a dictionary that lives as long as the session — set it in an Open hook, use it later) and the
`CancellationToken` of the request.

Hooks run inside the session's lock, one operation at a time, except `Cancel` (which must not wait). A slow hook slows
that session only.

## ASP.NET Core API

```csharp
builder.Services.AddDbProxy(builder.Configuration.GetSection("DbProxy"), options =>
{
    options.ProviderFactories["sqlserver"] = SqlClientFactory.Instance;

    options.Hooks
        // log every operation with its outcome (no SQL text, no credentials)
        .After(DbProxyOperation.All, ctx =>
        {
            logger.LogInformation("{Session} {Op} {Outcome}", ctx.SessionId, ctx.Operation,
                ctx.Exception is null ? "ok" : ctx.Exception.GetType().Name);
            return ValueTask.CompletedTask;
        })
        // block DDL
        .Before(DbProxyOperation.Execute | DbProxyOperation.ExecuteBatch, ctx =>
        {
            var sql = ctx.Command?.CommandText ?? string.Join(";", ctx.Batch!.BatchCommands.Select(c => c.CommandText));
            if (Regex.IsMatch(sql, @"\b(DROP|ALTER|TRUNCATE)\b", RegexOptions.IgnoreCase))
                ctx.Reject("DDL is not allowed through this service.", 50001, "42000");
            return ValueTask.CompletedTask;
        })
        // answer a "virtual table" without the database
        .Before(DbProxyOperation.Execute, ctx =>
        {
            if (ctx.Command!.CommandText == "SELECT * FROM service_info" && ctx.ExecuteMode == DbProxyExecuteMode.Reader)
            {
                var t = new DataTable();
                t.Columns.Add("version", typeof(string));
                t.Rows.Add("1.0");
                ctx.Result = t.CreateDataReader();
                ctx.Handled = true;
            }
            return ValueTask.CompletedTask;
        })
        // per-session state and routing at Open
        .Before(DbProxyOperation.Open, ctx =>
        {
            if (ctx.OpenRequest!.TargetName == "reports" && DateTime.UtcNow.Hour < 6) ctx.OpenRequest.TargetName = "reports-replica";
            ctx.SessionItems["openedAt"] = DateTimeOffset.UtcNow;
            return ValueTask.CompletedTask;
        })
        // turn a known failure into a result
        .After(DbProxyOperation.Execute, ctx =>
        {
            if (ctx.Exception is DbException { SqlState: "42P01" } && ctx.ExecuteMode == DbProxyExecuteMode.Scalar)
            {
                ctx.Exception = null;
                ctx.Result = 0;
            }
            return ValueTask.CompletedTask;
        });
});

// or as classes, through dependency injection (they run after the handlers added in code)
builder.Services.AddDbProxyHook<AuditHook>();

public sealed class AuditHook : IDbProxyHook
{
    public DbProxyOperation Operations => DbProxyOperation.Execute | DbProxyOperation.SessionEnded;
    public ValueTask BeforeAsync(DbProxyHookContext context) => ValueTask.CompletedTask;
    public ValueTask AfterAsync(DbProxyHookContext context) { /* write an audit record */ return ValueTask.CompletedTask; }
}
```

`options.HideServerErrorDetails = true` sends a generic message instead of the type and message of unexpected
exceptions (kind `server`); rejections and database errors are unaffected.

### Verified behaviour

`server/aspnet/tests/DbProxy.Server.Tests/HookTests.cs`, run against the real client over HTTP:

| Test | Shows |
|---|---|
| `BeforeCanRejectWithMessageNumberAndSqlState` | rejection reaches the client as kind `rejected` with message, number, SQLSTATE; the session stays usable |
| `BeforeCanChangeTheCommandAndItsParameters` | rewriting the real `DbCommand` |
| `BeforeCanTakeOverWithASyntheticReaderScalarOrCount` | take-over in NonQuery, Scalar and Reader mode (a `DataTableReader`) |
| `AfterCanOverrideCancelOrRecover` | result override, cancel after success, recovery from a database error |
| `HandlersChainInOrderAndTheFirstTakeOverWins` | ordering and chain rules |
| `OpenHooksCanRejectRouteAndKeepSessionState` | rejecting a login, routing to another target, `SessionItems` |
| `EveryOperationIsVisibleAndSessionEndIsNotified` | the operation sequence of a typical client flow and SessionEnded |
| `ExceptionsThrownByHooksReachTheClient` | arbitrary exceptions in hooks reach the client (kind `server` with type and message; BCL types mapped) |
| `ServerErrorDetailsCanBeHidden` | `HideServerErrorDetails` |
| `HookClassesCanBeRegisteredThroughDependencyInjection` | `AddDbProxyHook<T>()`, result post-processing |
| `TransactionHooksCanChangeTheIsolationLevelOrBlockCommits` | changing the isolation level, refusing commits |

## Cautions

* Hooks see passwords (`OpenRequest.Password`) and SQL text: do not log them.
* Hooks are the service's own code: a hook that rewrites credentials or routes requests changes what "the database's
  own security" means for your deployment. Document such hooks for your operators.
* An After-handler that cancels a successful `Execute` does not undo it; wrap such policies in transactions.
* A hook-supplied `DbDataReader` is read through the same machinery as a real one: its `GetFieldType`,
  `GetDataTypeName` and values are what the client sees.
