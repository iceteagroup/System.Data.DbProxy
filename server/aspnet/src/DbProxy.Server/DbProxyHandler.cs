// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Data;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.IO;
using System.Net;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

namespace DbProxy.Server
{
    /// <summary>Processes DbProxy protocol requests (PROTOCOL.md 3 and 6).</summary>
    internal sealed class DbProxyHandler
    {
        public const string ImplementationName = "DbProxy.Server.AspNetCore/1.0";

        private readonly SessionManager _sessions;
        private readonly IOptionsMonitor<DbProxyServerOptions> _options;
        private readonly ILogger<DbProxyHandler> _logger;
        private readonly ConcurrentDictionary<string, ProviderAdapter> _adapters = new(StringComparer.OrdinalIgnoreCase);

        private readonly DbProxyHooks _hooks;

        public DbProxyHandler(SessionManager sessions, IOptionsMonitor<DbProxyServerOptions> options, ILogger<DbProxyHandler> logger,
            IEnumerable<IDbProxyHook> hookServices)
        {
            _sessions = sessions;
            _options = options;
            _logger = logger;
            _hooks = DbProxyHooks.Combine(options.CurrentValue.Hooks, hookServices);
            _sessions.SessionEnded = NotifySessionEndedAsync;
        }

        /// <summary>A hook context with the session's identity filled in.</summary>
        private static DbProxyHookContext NewContext(DbProxyOperation operation, HttpContext http, Session session, CancellationToken token)
            => new(operation, http, http.Connection.RemoteIpAddress, token)
            {
                TargetName = session.TargetName,
                Target = session.Target,
                SessionId = session.DiagnosticId,
                UserName = session.UserName,
                SessionItems = session.Items,
                Connection = session.Connection,
                Transaction = session.Transaction,
            };

        private Task<object?> Hooked(DbProxyHookContext context, Func<Task<object?>> operation, bool canTakeOver = true)
        {
            if (_hooks.IsEmpty) return operation();
            if (canTakeOver) return HookRunner.RunAsync(_hooks, context, operation);
            // Operations that cannot be taken over: Handled only ends the Before chain.
            return HookRunner.RunAsync(_hooks, context, operation, honourHandled: false);
        }

        private async Task NotifySessionEndedAsync(Session session, string reason)
        {
            if (_hooks.IsEmpty) return;
            var context = new DbProxyHookContext(DbProxyOperation.SessionEnded, null, session.ClientAddress, CancellationToken.None)
            {
                TargetName = session.TargetName,
                Target = session.Target,
                SessionId = session.DiagnosticId,
                UserName = session.UserName,
                SessionItems = session.Items,
                SessionEndReason = reason,
            };
            var failure = await HookRunner.NotifyAsync(_hooks, context).ConfigureAwait(false);
            if (failure is not null) _logger.LogError(failure, "A DbProxy SessionEnded hook failed for session {Session}.", session.DiagnosticId);
        }

        private DbProxyServerOptions Options => _options.CurrentValue;

        // ------------------------------------------------------------------ HTTP plumbing

        public async Task InfoAsync(HttpContext context)
        {
            try
            {
                ApplyCors(context);
                if (!IsSecure(context))
                {
                    context.Response.StatusCode = StatusCodes.Status403Forbidden;
                    return;
                }
                context.Response.ContentType = "application/json";
                context.Response.Headers.CacheControl = "no-store";
                await context.Response.WriteAsync("{\"protocol\":\"dbproxy\",\"versions\":[1],\"server\":\"" + ImplementationName + "\"}").ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "DbProxy discovery request failed.");
                if (!context.Response.HasStarted) context.Response.StatusCode = StatusCodes.Status500InternalServerError;
            }
        }

        public Task PreflightAsync(HttpContext context)
        {
            try
            {
                ApplyCors(context);
                context.Response.StatusCode = StatusCodes.Status204NoContent;
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "DbProxy CORS preflight failed.");
                if (!context.Response.HasStarted) context.Response.StatusCode = StatusCodes.Status500InternalServerError;
            }
            return Task.CompletedTask;
        }

        private bool ApplyCors(HttpContext context)
        {
            var origin = context.Request.Headers.Origin.ToString();
            if (string.IsNullOrEmpty(origin)) return false;
            var allowed = false;
            foreach (var o in Options.AllowedOrigins)
            {
                if (o == "*" || string.Equals(o.TrimEnd('/'), origin, StringComparison.OrdinalIgnoreCase))
                {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) return false;
            var h = context.Response.Headers;
            h.AccessControlAllowOrigin = origin;
            h.Vary = "Origin";
            if (HttpMethods.IsOptions(context.Request.Method))
            {
                h.AccessControlAllowMethods = "POST, GET";
                h.AccessControlAllowHeaders = "Content-Type, Accept";
                h.AccessControlMaxAge = "600";
            }
            return true;
        }

        private bool IsSecure(HttpContext context)
        {
            if (context.Request.IsHttps) return true;
            var remote = context.Connection.RemoteIpAddress;
            return Options.AllowInsecureLoopback && remote is not null && IPAddress.IsLoopback(remote);
        }

        private static readonly HashSet<string> s_ops = new(StringComparer.Ordinal)
        {
            Ops.Open, Ops.Close, Ops.Ping, Ops.ChangeDatabase, Ops.Begin, Ops.Commit, Ops.Rollback, Ops.Savepoint, Ops.Execute,
            Ops.Fetch, Ops.NextResult, Ops.CloseReader, Ops.ReaderSchema, Ops.GetSchema, Ops.Cancel, Ops.ExecuteBatch,
        };

        /// <summary>
        /// Entry point of every operation. Nothing escapes: any exception becomes a DbProxy error response that the
        /// client turns into an exception.
        /// </summary>
        public async Task HandleAsync(HttpContext context, string op)
        {
            var w = new WireWriter(1024);
            int status;
            try
            {
                status = await HandleCoreAsync(context, op, w).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "DbProxy request {Op} failed.", op);
                w.Reset();
                w.BeginStruct();
                ErrorEncoder.WriteError(w, ex, canceledByClient: false, Options.HideServerErrorDetails);
                w.EndStruct();
                status = ex is BadHttpRequestException bad ? bad.StatusCode : StatusCodes.Status500InternalServerError;
            }
            try
            {
                if (context.Response.HasStarted) return;
                context.Response.StatusCode = status;
                context.Response.ContentType = Ops.ContentType;
                context.Response.ContentLength = w.Length;
                await context.Response.Body.WriteAsync(w.WrittenMemory, context.RequestAborted).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                // The client went away while the response was written; there is nobody left to tell.
                _logger.LogDebug(ex, "DbProxy response to {Op} could not be written.", op);
            }
        }

        private async Task<int> HandleCoreAsync(HttpContext context, string op, WireWriter w)
        {
            ApplyCors(context);
            context.Response.Headers.CacheControl = "no-store";
            int status;
            if (!s_ops.Contains(op))
            {
                status = StatusCodes.Status404NotFound;
                WriteSimpleError(w, ErrorKinds.Protocol, $"Unknown DbProxy operation '{op}'.");
            }
            else if (!IsSecure(context))
            {
                status = StatusCodes.Status403Forbidden;
                WriteSimpleError(w, ErrorKinds.Protocol, "DbProxy accepts HTTPS requests only.");
            }
            else if (!(context.Request.ContentType ?? string.Empty).StartsWith(Ops.ContentType, StringComparison.OrdinalIgnoreCase))
            {
                status = StatusCodes.Status415UnsupportedMediaType;
                WriteSimpleError(w, ErrorKinds.Protocol, "Content-Type must be " + Ops.ContentType + ".");
            }
            else
            {
                var body = await ReadBodyAsync(context).ConfigureAwait(false);
                if (body is null)
                {
                    status = StatusCodes.Status413PayloadTooLarge;
                    WriteSimpleError(w, ErrorKinds.Limit, "The request is larger than the service accepts.");
                }
                else
                {
                    status = await ProcessAsync(context, op, body, w).ConfigureAwait(false);
                }
            }
            return status;
        }

        private static void WriteSimpleError(WireWriter w, string kind, string message)
        {
            w.BeginStruct();
            w.Field(F.Error);
            w.BeginStruct();
            w.FieldString(F.ErrKind, kind);
            w.FieldString(F.ErrMessage, message);
            w.EndStruct();
            w.EndStruct();
        }

        private async Task<byte[]?> ReadBodyAsync(HttpContext context)
        {
            var max = Options.Limits.MaxRequestBytes;
            var declared = context.Request.ContentLength;
            if (declared > max) return null;
            using var ms = declared is > 0 ? new MemoryStream((int)declared.Value) : new MemoryStream();
            var buffer = new byte[16 * 1024];
            int n;
            while ((n = await context.Request.Body.ReadAsync(buffer, context.RequestAborted).ConfigureAwait(false)) > 0)
            {
                if (ms.Length + n > max) return null;
                ms.Write(buffer, 0, n);
            }
            return ms.ToArray();
        }

        private async Task<int> ProcessAsync(HttpContext context, string op, byte[] body, WireWriter w)
        {
            WireStruct request;
            try
            {
                request = new WireReader(body).ReadStruct();
            }
            catch (WireFormatException ex)
            {
                WriteSimpleError(w, ErrorKinds.Protocol, "Malformed DbProxy request: " + ex.Message);
                return StatusCodes.Status400BadRequest;
            }

            var client = context.Connection.RemoteIpAddress;

            // Numbered requests (PROTOCOL.md 5.4): a resent request is answered from the replay cache, never run twice.
            if (op == Ops.Open && request.GetBinary(F.OpenNonce) is { Length: 16 } nonce)
                return await WithReplayAsync(_sessions.ClaimOpen(nonce), w, context, () => ExecuteOperationAsync(context, op, request, w, client)).ConfigureAwait(false);
            if (op != Ops.Open && op != Ops.Cancel && request.Has(F.Seq)
                && _sessions.TryFind(request.GetBinary(F.ConnectionId), request.GetBinary(F.Token), client) is { Replay: true } replaySession)
            {
                var claim = replaySession.ClaimSequence(request.GetInt64(F.Seq), request.GetInt64(F.Ack));
                return await WithReplayAsync(claim, w, context, () => ExecuteOperationAsync(context, op, request, w, client)).ConfigureAwait(false);
            }
            return await ExecuteOperationAsync(context, op, request, w, client).ConfigureAwait(false);
        }

        private static async Task<int> WithReplayAsync((bool IsNew, TaskCompletionSource<(int Status, byte[] Body)> Entry) claim, WireWriter w,
            HttpContext context, Func<Task<int>> run)
        {
            if (!claim.IsNew)
            {
                var (status, body) = await claim.Entry.Task.WaitAsync(context.RequestAborted).ConfigureAwait(false);
                w.Reset();
                w.WriteRawBytes(body);
                return status;
            }
            try
            {
                var status = await run().ConfigureAwait(false);
                claim.Entry.TrySetResult((status, w.ToArray()));
                return status;
            }
            catch (Exception ex)
            {
                claim.Entry.TrySetException(ex);
                throw;
            }
        }

        private async Task<int> ExecuteOperationAsync(HttpContext context, string op, WireStruct request, WireWriter w, IPAddress? client)
        {
            Session? session = null;
            var canceledByClient = false;
            w.BeginStruct();
            try
            {
                if (op == Ops.Open)
                {
                    await OpenAsync(context, request, w, client).ConfigureAwait(false);
                }
                else
                {
                    session = _sessions.Find(request.GetBinary(F.ConnectionId), request.GetBinary(F.Token), client);
                    if (op == Ops.Cancel)
                    {
                        await CancelAsync(context, session, request).ConfigureAwait(false);
                    }
                    else
                    {
                        session.EnterBusy();
                        try
                        {
                            await session.Lock.WaitAsync(context.RequestAborted).ConfigureAwait(false);
                            try
                            {
                                if (session.IsDisposed) throw new SessionException();
                                using var cts = CancellationTokenSource.CreateLinkedTokenSource(context.RequestAborted);
                                session.OperationCancellation = cts;
                                try
                                {
                                    await DispatchAsync(context, op, session, request, w, cts.Token).ConfigureAwait(false);
                                }
                                catch (Exception) when (cts.IsCancellationRequested && !context.RequestAborted.IsCancellationRequested)
                                {
                                    canceledByClient = true;
                                    throw;
                                }
                                finally
                                {
                                    session.OperationCancellation = null;
                                }
                            }
                            finally
                            {
                                session.Lock.Release();
                            }
                        }
                        finally
                        {
                            session.ExitBusy();
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                w.Reset();
                w.BeginStruct();
                if (ex is OperationCanceledException && !canceledByClient && session?.Adapter.Name == ProviderAdapter.Oracle)
                {
                    // DbCommand.Cancel() during an asynchronous ODP.NET call surfaces as OperationCanceledException;
                    // the application's synchronous call would have seen ODP.NET's ORA-01013.
                    ErrorEncoder.WriteOracleCancel(w);
                }
                else
                {
                    ErrorEncoder.WriteError(w, ex, canceledByClient, Options.HideServerErrorDetails);
                }
                if (s_failedBatchCounts.TryGetValue(ex, out var counts))
                {
                    w.Field(F.ExecRBatchRecordsAffected);
                    w.BeginList(counts.Length);
                    foreach (var n in counts) w.WriteInt32(n);
                }
                if (ex is not (DbException or SessionException or TargetNotAllowedException or LimitException or OperationCanceledException or DbProxyRejectedException)
                    && !ProviderAdapter.IsValueException(ex) && ex is not (InvalidOperationException or IndexOutOfRangeException or TimeoutException))
                {
                    _logger.LogError(ex, "DbProxy operation {Op} failed on session {Session}.", op, session?.DiagnosticId);
                }
                session?.WriteNotices(w);
                w.EndStruct();
                return ex switch
                {
                    LimitException le => le.HttpStatus,
                    ProtocolException or WireFormatException => StatusCodes.Status400BadRequest,
                    DbException or SessionException or TargetNotAllowedException or OperationCanceledException or DbProxyRejectedException => StatusCodes.Status200OK,
                    _ when ProviderAdapter.IsValueException(ex) || ex is InvalidOperationException or IndexOutOfRangeException or TimeoutException
                        => StatusCodes.Status200OK,
                    _ => StatusCodes.Status500InternalServerError,
                };
            }
            session?.WriteNotices(w);
            w.EndStruct();
            return StatusCodes.Status200OK;
        }

        private Task DispatchAsync(HttpContext http, string op, Session session, WireStruct req, WireWriter w, CancellationToken token) => op switch
        {
            Ops.Execute => ExecuteAsync(http, session, req, w, token, batch: false),
            Ops.ExecuteBatch => ExecuteAsync(http, session, req, w, token, batch: true),
            Ops.Fetch => FetchAsync(http, session, req, w, token),
            Ops.NextResult => NextResultAsync(http, session, req, w, token),
            Ops.CloseReader => CloseReaderAsync(http, session, req, w, token),
            Ops.ReaderSchema => ReaderSchemaAsync(http, session, req, w, token),
            Ops.Begin => BeginAsync(http, session, req, w, token),
            Ops.Commit => EndTransactionAsync(http, session, req, commit: true, token),
            Ops.Rollback => EndTransactionAsync(http, session, req, commit: false, token),
            Ops.Savepoint => SavepointAsync(http, session, req, token),
            Ops.GetSchema => GetSchemaAsync(http, session, req, w, token),
            Ops.ChangeDatabase => ChangeDatabaseAsync(http, session, req, w, token),
            Ops.Ping => Hooked(NewContext(DbProxyOperation.Ping, http, session, token), () => Task.FromResult<object?>(null)),
            Ops.Close => Hooked(NewContext(DbProxyOperation.Close, http, session, token), async () =>
            {
                await _sessions.RemoveAsync(session, "closed by client").ConfigureAwait(false);
                return null;
            }, canTakeOver: false),
            _ => throw new ProtocolException($"Unknown DbProxy operation '{op}'."),
        };

        // ------------------------------------------------------------------ open

        private ProviderAdapter GetAdapter(string targetName, DbProxyTarget target)
            => _adapters.GetOrAdd(targetName, _ =>
            {
                if (!Options.ProviderFactories.TryGetValue(target.Provider, out var factory))
                    throw new InvalidOperationException($"No ADO.NET provider is registered for provider family '{target.Provider}' (target '{targetName}').");
                return ProviderAdapter.Create(target.Provider, factory);
            });

        private (DbProxyTarget Target, ProviderAdapter Adapter) ResolveTarget(string targetName)
        {
            if (!Options.Targets.TryGetValue(targetName, out var target))
                throw new TargetNotAllowedException($"Unknown DbProxy target '{targetName}'.");
            return (target, GetAdapter(targetName, target));
        }

        private async Task OpenAsync(HttpContext context, WireStruct req, WireWriter w, IPAddress? client)
        {
            _sessions.CountOpenAttempt(client);
            var request = new DbProxyOpenRequest
            {
                TargetName = req.GetString(F.OpenTarget) ?? throw new ProtocolException("open without target"),
                UserName = req.GetString(F.OpenUser),
                Password = req.GetString(F.OpenPassword),
                ConnectTimeout = req.GetInt32(F.OpenConnectTimeout),
            };
            if (req.GetList(F.OpenOptions) is { } list)
            {
                foreach (var item in list)
                {
                    if (item is WireStruct kv && kv.GetString(F.KvKey) is { } key)
                        request.Options.Add(new(key, kv.GetString(F.KvValue) ?? string.Empty));
                }
            }
            var ctx = new DbProxyHookContext(DbProxyOperation.Open, context, client, context.RequestAborted) { OpenRequest = request, UserName = request.UserName };
            if (Options.Targets.TryGetValue(request.TargetName, out var requested))
            {
                ctx.TargetName = request.TargetName;
                ctx.Target = requested;
            }

            _sessions.Reserve(client);
            DbConnection? connection = null;
            try
            {
                var result = await Hooked(ctx, async () =>
                {
                    // Resolved after the Before-hooks, which may route the request to another target.
                    var (target, adapter) = ResolveTarget(request.TargetName);
                    ctx.TargetName = request.TargetName;
                    ctx.Target = target;
                    var connectionString = adapter.BuildConnectionString(target, request.UserName, request.Password, request.Options, request.ConnectTimeout);
                    var c = adapter.Factory.CreateConnection() ?? throw new InvalidOperationException("The provider factory returned no connection.");
                    try
                    {
                        c.ConnectionString = connectionString;
                        await c.OpenAsync(context.RequestAborted).ConfigureAwait(false);
                    }
                    catch
                    {
                        await c.DisposeAsync().ConfigureAwait(false);
                        throw;
                    }
                    ctx.Connection = c;
                    return c;
                }).ConfigureAwait(false);
                connection = HookRunner.As<DbConnection>(ctx, result);
                if (connection.State != ConnectionState.Open)
                    throw new InvalidOperationException("A DbProxy Open hook supplied a connection that is not open.");
                var (target, adapter) = ResolveTarget(request.TargetName);
                var id = SessionManager.NewId();
                var token = SessionManager.NewToken();
                var session = new Session(id, token, client, request.TargetName, target, request.UserName, ctx.SessionItems, adapter, connection);
                _sessions.Add(session);
                _logger.LogInformation("DbProxy session {Session} opened on target {Target}.", session.DiagnosticId, request.TargetName);

                var limits = Options.Limits;
                w.FieldBinary(F.OpenRConnectionId, id);
                w.FieldBinary(F.OpenRToken, token);
                w.FieldString(F.OpenRServerVersion, connection.ServerVersion);
                w.FieldString(F.OpenRDatabase, connection.Database);
                w.FieldString(F.OpenRDataSource, target.RevealDataSource ? connection.DataSource : request.TargetName);
                w.FieldInt32(F.OpenRProtocolVersion, Math.Min(req.GetInt32(F.OpenProtocolVersion), Ops.ProtocolMinor));
                var capabilities = new List<string>();
                if (req.GetList(F.OpenCapabilities) is { } caps)
                {
                    if (caps.Contains(Ops.CapabilityBatch) && adapter.Factory.CanCreateBatch) capabilities.Add(Ops.CapabilityBatch);
                    if (caps.Contains(Ops.CapabilityReplay))
                    {
                        capabilities.Add(Ops.CapabilityReplay);
                        session.Replay = true;
                    }
                }
                w.FieldStringList(F.OpenRCapabilities, capabilities);
                w.FieldInt32(F.OpenRIdleTimeout, Options.IdleTimeoutSeconds);
                w.FieldString(F.OpenRProvider, adapter.Name);
                w.Field(F.OpenRDialect);
                adapter.WriteDialect(w);
                w.Field(F.OpenRLimits);
                w.BeginStruct();
                w.FieldInt32(F.LimitMaxRequestBytes, limits.MaxRequestBytes);
                w.FieldInt32(F.LimitMaxRowsPerFetch, limits.MaxRowsPerFetch);
                w.FieldInt32(F.LimitMaxBytesPerFetch, limits.MaxBytesPerFetch);
                w.FieldInt32(F.LimitMaxOpenReaders, limits.MaxOpenReadersPerSession);
                w.FieldInt32(F.LimitMaxSessionsPerClient, limits.MaxSessionsPerClient);
                w.FieldInt32(F.LimitMaxSessions, limits.MaxSessions);
                w.FieldInt32(F.LimitMaxCommandTimeout, limits.MaxCommandTimeoutSeconds);
                w.EndStruct();
                w.FieldString(F.OpenRServerName, ImplementationName);
                session.WriteNotices(w);
            }
            catch
            {
                _sessions.Release(client);
                if (connection is not null) await connection.DisposeAsync().ConfigureAwait(false);
                throw;
            }
        }

        private async Task CancelAsync(HttpContext http, Session session, WireStruct req)
        {
            var ctx = NewContext(DbProxyOperation.Cancel, http, session, http.RequestAborted);
            ctx.CancelMode = req.GetInt32(F.CancelMode, 1);
            await Hooked(ctx, () =>
            {
                if (ctx.CancelMode == 2)
                {
                    try { session.OperationCancellation?.Cancel(); } catch (ObjectDisposedException) { }
                }
                else
                {
                    try { session.CurrentCommand?.Cancel(); } catch (Exception) { }
                }
                return Task.FromResult<object?>(null);
            }).ConfigureAwait(false);
        }

        // ------------------------------------------------------------------ execute

        private int CapTimeout(int seconds)
        {
            var max = Options.Limits.MaxCommandTimeoutSeconds;
            if (max <= 0) return seconds;
            return seconds == 0 ? max : Math.Min(seconds, max);
        }

        private async Task ExecuteAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token, bool batch)
        {
            var txId = req.GetInt32(F.ExecTransactionId);
            DbTransaction? tx = null;
            if (txId != 0)
            {
                if (txId != session.TransactionId || session.Transaction is null)
                    throw new InvalidOperationException("The transaction is either not associated with the current connection or has been completed.");
                tx = session.Transaction;
            }
            var mode = (ExecuteMode)req.GetInt32(F.ExecMode, (int)ExecuteMode.NonQuery);
            if (mode is not (ExecuteMode.NonQuery or ExecuteMode.Scalar or ExecuteMode.Reader))
                throw new ProtocolException("Unknown execute mode " + (int)mode);
            if (mode == ExecuteMode.Reader && session.Readers.Count >= Options.Limits.MaxOpenReadersPerSession)
                throw new LimitException($"A DbProxy session may have at most {Options.Limits.MaxOpenReadersPerSession} open data readers.");

            var unit = batch ? BuildBatch(session, tx, req) : BuildCommand(session, tx, req);
            var ctx = NewContext(batch ? DbProxyOperation.ExecuteBatch : DbProxyOperation.Execute, http, session, token);
            ctx.Command = unit.Command;
            ctx.Batch = unit.Batch;
            ctx.ExecuteMode = (DbProxyExecuteMode)mode;
            ctx.Behavior = (CommandBehavior)req.GetInt32(F.ExecBehavior);
            var keepCommand = false;
            try
            {
                session.CurrentCommand = unit;
                object? result;
                try
                {
                    result = await Hooked(ctx, async () =>
                    {
                        if (req.GetBool(F.ExecPrepare)) await unit.PrepareAsync(token).ConfigureAwait(false);
                        return mode switch
                        {
                            ExecuteMode.NonQuery => await unit.ExecuteNonQueryAsync(token).ConfigureAwait(false),
                            ExecuteMode.Scalar => await unit.ExecuteScalarAsync(token).ConfigureAwait(false),
                            _ => await unit.ExecuteReaderAsync(ctx.Behavior, token).ConfigureAwait(false),
                        };
                    }).ConfigureAwait(false);
                }
                catch (Exception ex) when (unit.Batch is { } failed)
                {
                    // The drivers report RecordsAffected of the commands that ran before (and, for SQL Server, after) a failure.
                    var counts = new int[failed.BatchCommands.Count];
                    for (var i = 0; i < counts.Length; i++) counts[i] = failed.BatchCommands[i].RecordsAffected;
                    s_failedBatchCounts.AddOrUpdate(ex, counts);
                    throw;
                }

                switch (mode)
                {
                    case ExecuteMode.NonQuery:
                        w.FieldInt32(F.ExecRRecordsAffected, result is int n ? n : HookRunner.As<int>(ctx, result));
                        WriteOutputs(w, F.ExecROutputs, unit);
                        WriteBatchCounts(w, F.ExecRBatchRecordsAffected, unit);
                        break;
                    case ExecuteMode.Scalar:
                        WriteOutputs(w, F.ExecROutputs, unit);
                        WriteBatchCounts(w, F.ExecRBatchRecordsAffected, unit);
                        if (result is not null)
                        {
                            w.Field(F.ExecRScalar);
                            ProviderAdapter.WriteObject(w, result);
                        }
                        break;
                    default:
                    {
                        var reader = HookRunner.As<DbDataReader>(ctx, result);
                        var id = session.NextId();
                        var state = new ReaderState(id, unit, reader) { Behavior = ctx.Behavior };
                        session.Readers[id] = state;
                        keepCommand = true;
                        w.FieldInt32(F.ExecRReaderId, id);
                        w.Field(F.ExecRResult);
                        await WriteResultSetAsync(session, w, state, req.GetInt32(F.ExecMaxRows, 100), req.GetInt32(F.ExecMaxBytes, 256 * 1024), token).ConfigureAwait(false);
                        w.FieldInt32(F.ExecRRecordsAffected, reader.RecordsAffected);
                        WriteOutputs(w, F.ExecROutputs, unit);
                        break;
                    }
                }
            }
            finally
            {
                if (!keepCommand)
                {
                    if (ReferenceEquals(session.CurrentCommand, unit)) session.CurrentCommand = null;
                    await unit.DisposeAsync().ConfigureAwait(false);
                }
            }
        }

        private static readonly System.Runtime.CompilerServices.ConditionalWeakTable<Exception, int[]> s_failedBatchCounts = new();

        private ExecUnit BuildCommand(Session session, DbTransaction? tx, WireStruct req)
        {
            var command = session.Connection.CreateCommand();
            try
            {
                command.Transaction = tx;
                command.CommandText = req.GetString(F.ExecCommandText) ?? string.Empty;
                var commandType = (CommandType)req.GetInt32(F.ExecCommandType, (int)CommandType.Text);
                if (commandType != CommandType.Text) command.CommandType = commandType;
                command.CommandTimeout = CapTimeout(req.GetInt32(F.ExecCommandTimeout, 30));
                var parameters = BuildParameters(session, command.CreateParameter, command.Parameters, req.GetList(F.ExecParameters));
                if (Options.LogCommandText && _logger.IsEnabled(LogLevel.Debug))
                    _logger.LogDebug("Session {Session} executes: {Sql}", session.DiagnosticId, command.CommandText);
                return new ExecUnit(command, parameters);
            }
            catch
            {
                command.Dispose();
                throw;
            }
        }

        private ExecUnit BuildBatch(Session session, DbTransaction? tx, WireStruct req)
        {
            if (!session.Adapter.Factory.CanCreateBatch)
                throw new NotSupportedException("The database driver of this target does not support DbBatch.");
            var batch = session.Connection.CreateBatch();
            try
            {
                batch.Transaction = tx;
                batch.Timeout = CapTimeout(req.GetInt32(F.ExecCommandTimeout, 30));
                var all = new List<DbParameter[]>();
                foreach (var item in req.GetList(F.ExecBatchCommands) ?? new List<object?>())
                {
                    var spec = item as WireStruct ?? throw new ProtocolException("Invalid batch command.");
                    var bc = batch.CreateBatchCommand();
                    bc.CommandText = spec.GetString(F.BatchText) ?? string.Empty;
                    var commandType = (CommandType)spec.GetInt32(F.BatchType, (int)CommandType.Text);
                    if (commandType != CommandType.Text) bc.CommandType = commandType;
                    Func<DbParameter> create = bc.CanCreateParameter ? bc.CreateParameter : () => session.Adapter.Factory.CreateParameter()!;
                    all.Add(BuildParameters(session, create, bc.Parameters, spec.GetList(F.BatchParameters)));
                    batch.BatchCommands.Add(bc);
                    if (Options.LogCommandText && _logger.IsEnabled(LogLevel.Debug))
                        _logger.LogDebug("Session {Session} batches: {Sql}", session.DiagnosticId, bc.CommandText);
                }
                return new ExecUnit(batch, all.ToArray());
            }
            catch
            {
                batch.Dispose();
                throw;
            }
        }

        private static DbParameter[] BuildParameters(Session session, Func<DbParameter> create, DbParameterCollection target, List<object?>? specs)
        {
            if (specs is null || specs.Count == 0) return Array.Empty<DbParameter>();
            var result = new DbParameter[specs.Count];
            for (var i = 0; i < specs.Count; i++)
            {
                var s = specs[i] as WireStruct ?? throw new ProtocolException("Invalid parameter entry.");
                var p = create();
                p.ParameterName = s.GetString(F.ParamName) ?? string.Empty;
                var direction = (ParameterDirection)s.GetInt32(F.ParamDirection, (int)ParameterDirection.Input);
                if (direction != ParameterDirection.Input) p.Direction = direction;
                // The type name is a hint; an explicit DbType set by the application wins.
                if (s.GetString(F.ParamDataTypeName) is { Length: > 0 } typeName && !s.Has(F.ParamDbType)) session.Adapter.ApplyDataTypeName(p, typeName);
                if (s.TryGet(F.ParamDbType, out var dbType) && dbType is int dt) p.DbType = (DbType)dt;
                if (s.TryGet(F.ParamSize, out var size) && size is int sz) p.Size = sz;
                if (s.TryGet(F.ParamPrecision, out var prec) && prec is int pr) p.Precision = (byte)pr;
                if (s.TryGet(F.ParamScale, out var scale) && scale is int sc) p.Scale = (byte)sc;
                if (s.GetBool(F.ParamIsNullable)) p.IsNullable = true;
                if (s.TryGet(F.ParamValue, out var value))
                {
                    p.Value = value switch
                    {
                        WireBigDecimal big => System.Data.SqlTypes.SqlDecimal.Parse(big.ToString()).Value,
                        _ => value,
                    };
                }
                target.Add(p);
                result[i] = p;
            }
            return result;
        }

        private static void WriteOutputs(WireWriter w, int field, ExecUnit unit)
        {
            var count = 0;
            foreach (var ps in unit.Parameters)
                foreach (var p in ps) if (p.Direction != ParameterDirection.Input) count++;
            if (count == 0) return;
            w.Field(field);
            w.BeginList(count);
            for (var c = 0; c < unit.Parameters.Length; c++)
            {
                var ps = unit.Parameters[c];
                for (var i = 0; i < ps.Length; i++)
                {
                    var p = ps[i];
                    if (p.Direction == ParameterDirection.Input) continue;
                    w.BeginStruct();
                    w.FieldInt32(F.OutIndex, i);
                    if (unit.Batch is not null) w.FieldInt32(F.OutCommand, c);
                    if (p.Value is not null)
                    {
                        w.Field(F.OutValue);
                        ProviderAdapter.WriteObject(w, p.Value);
                    }
                    w.EndStruct();
                }
            }
        }

        /// <summary>DbBatchCommand.RecordsAffected of every command of a batch.</summary>
        private static void WriteBatchCounts(WireWriter w, int field, ExecUnit unit)
        {
            if (unit.Batch is not { } batch) return;
            w.Field(field);
            w.BeginList(batch.BatchCommands.Count);
            foreach (DbBatchCommand bc in batch.BatchCommands) w.WriteInt32(bc.RecordsAffected);
        }

        // ------------------------------------------------------------------ readers

        private async Task WriteResultSetAsync(Session session, WireWriter w, ReaderState state, int maxRows, int maxBytes, CancellationToken token)
        {
            var reader = state.Reader;
            var count = reader.FieldCount;
            var fields = new FieldInfo[count];
            for (var i = 0; i < count; i++) fields[i] = session.Adapter.DescribeField(reader, i);
            await session.Adapter.MarkSqliteValueTypedAsync(reader, fields, token).ConfigureAwait(false);
            await session.Adapter.AddOracleIntervalPrecisionAsync(reader, fields, token).ConfigureAwait(false);
            state.Fields = fields;
            state.EndOfResult = false;

            w.BeginStruct();
            w.Field(F.RsFields);
            w.BeginList(count);
            foreach (var f in fields)
            {
                w.BeginStruct();
                w.FieldString(F.FieldName, f.Name);
                w.FieldString(F.FieldDataTypeName, f.DataTypeName);
                w.FieldString(F.FieldType, f.FieldType.FullName);
                if (f.Dynamic) w.FieldBool(F.FieldDynamicType, true);
                w.FieldString(F.FieldTypeError, f.FieldTypeError);
                if (f.DataTypeFromValue) w.FieldBool(F.FieldDataTypeFromValue, true);
                if (f.Precision is int precision) w.FieldInt32(F.FieldPrecision, precision);
                if (f.Scale is int scale) w.FieldInt32(F.FieldScale, scale);
                w.EndStruct();
            }
            if ((state.Behavior & (CommandBehavior.KeyInfo | CommandBehavior.SchemaOnly)) != 0)
            {
                var schema = await reader.GetSchemaTableAsync(token).ConfigureAwait(false);
                w.Field(F.RsSchemaTable);
                if (schema is null) w.WriteNull();
                else w.WriteTable(schema);
            }
            w.FieldBool(F.RsHasRows, reader.HasRows);
            w.Field(F.RsRows);
            var end = await WriteRowsAsync(session, w, state, maxRows, maxBytes, token).ConfigureAwait(false);
            w.FieldBool(F.RsEndOfResult, end);
            WritePendingError(w, F.RsPendingError, state);
            w.FieldInt32(F.RsRecordsAffected, reader.RecordsAffected);
            if (reader.VisibleFieldCount != count) w.FieldInt32(F.RsVisibleFieldCount, reader.VisibleFieldCount);
            w.EndStruct();
        }

        private async Task<bool> WriteRowsAsync(Session session, WireWriter w, ReaderState state, int maxRows, int maxBytes, CancellationToken token)
        {
            var limits = Options.Limits;
            maxRows = Math.Clamp(maxRows, 1, limits.MaxRowsPerFetch);
            maxBytes = Math.Clamp(maxBytes, 1024, limits.MaxBytesPerFetch);
            var reader = state.Reader;
            var fields = state.Fields;
            w.WriteTag(WireTag.RowBlock);
            w.WriteVarint((ulong)fields.Length);
            var countPosition = w.ReserveUInt32();
            var start = w.Length;
            uint rows = 0;
            var rowStart = w.Length;
            try
            {
                while (!state.EndOfResult && rows < maxRows && w.Length - start < maxBytes)
                {
                    rowStart = w.Length;
                    if (!await reader.ReadAsync(token).ConfigureAwait(false))
                    {
                        state.EndOfResult = true;
                        break;
                    }
                    for (var i = 0; i < fields.Length; i++) session.Adapter.WriteCell(w, reader, i, fields[i]);
                    rows++;
                }
            }
            catch (Exception ex) when (!(ex is OperationCanceledException && token.IsCancellationRequested))
            {
                // Reading ahead must not move errors: the rows read so far are delivered and the error is raised by
                // the client when the application reads past them, exactly where the native driver raises it.
                w.Truncate(rowStart);
                state.EndOfResult = true;
                state.PendingError = ex;
            }
            w.PatchUInt32(countPosition, rows);
            return state.EndOfResult;
        }

        private void WritePendingError(WireWriter w, int field, ReaderState state)
        {
            if (state.PendingError is not { } error) return;
            state.PendingError = null;
            w.Field(field);
            ErrorEncoder.WriteErrorStruct(w, error, canceledByClient: false, Options.HideServerErrorDetails);
        }

        private static ReaderState GetReader(Session session, WireStruct req)
        {
            var id = req.GetInt32(F.ReaderId);
            if (!session.Readers.TryGetValue(id, out var state))
                throw new InvalidOperationException("Invalid attempt to read when the reader is closed.");
            session.CurrentCommand = state.Command;
            return state;
        }

        private DbProxyHookContext ReaderContext(DbProxyOperation operation, HttpContext http, Session session, ReaderState state, CancellationToken token)
        {
            var ctx = NewContext(operation, http, session, token);
            ctx.Reader = state.Reader;
            ctx.Command = state.Command.Command;
            ctx.Batch = state.Command.Batch;
            return ctx;
        }

        private async Task FetchAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token)
        {
            var state = GetReader(session, req);
            await Hooked(ReaderContext(DbProxyOperation.Fetch, http, session, state, token), async () =>
            {
                w.Field(F.FetchRRows);
                var end = await WriteRowsAsync(session, w, state, req.GetInt32(F.FetchMaxRows, 100), req.GetInt32(F.FetchMaxBytes, 256 * 1024), token).ConfigureAwait(false);
                w.FieldBool(F.FetchREndOfResult, end);
                WritePendingError(w, F.FetchRPendingError, state);
                return null;
            }, canTakeOver: false).ConfigureAwait(false);
        }

        private async Task NextResultAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token)
        {
            var state = GetReader(session, req);
            await Hooked(ReaderContext(DbProxyOperation.NextResult, http, session, state, token), async () =>
            {
                if (await state.Reader.NextResultAsync(token).ConfigureAwait(false))
                {
                    w.FieldBool(F.NextRHasResult, true);
                    w.Field(F.NextRResult);
                    await WriteResultSetAsync(session, w, state, req.GetInt32(F.FetchMaxRows, 100), req.GetInt32(F.FetchMaxBytes, 256 * 1024), token).ConfigureAwait(false);
                    return true;
                }
                w.FieldBool(F.NextRHasResult, false);
                await CloseAsync(session, state, w, F.NextRRecordsAffected, F.NextROutputs, F.NextRBatchRecordsAffected).ConfigureAwait(false);
                return false;
            }, canTakeOver: false).ConfigureAwait(false);
        }

        private async Task CloseReaderAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token)
        {
            var id = req.GetInt32(F.ReaderId);
            if (!session.Readers.TryGetValue(id, out var state)) return;
            await Hooked(ReaderContext(DbProxyOperation.CloseReader, http, session, state, token), async () =>
            {
                await CloseAsync(session, state, w, F.CloseRRecordsAffected, F.CloseROutputs, F.CloseRBatchRecordsAffected).ConfigureAwait(false);
                return null;
            }, canTakeOver: false).ConfigureAwait(false);
        }

        /// <summary>Closes a reader and writes records affected, outputs and batch counts (read before disposal).</summary>
        private static async Task CloseAsync(Session session, ReaderState state, WireWriter w, int recordsField, int outputsField, int countsField)
        {
            session.Readers.Remove(state.Id);
            if (ReferenceEquals(session.CurrentCommand, state.Command)) session.CurrentCommand = null;
            try
            {
                await state.Reader.CloseAsync().ConfigureAwait(false);
                w.FieldInt32(recordsField, state.Reader.RecordsAffected);
                WriteOutputs(w, outputsField, state.Command);
                WriteBatchCounts(w, countsField, state.Command);
            }
            finally
            {
                await state.DisposeAsync().ConfigureAwait(false);
            }
        }

        private async Task ReaderSchemaAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token)
        {
            var state = GetReader(session, req);
            var columns = req.GetInt32(F.ReaderSchemaKind, 1) == 2;
            var ctx = ReaderContext(DbProxyOperation.ReaderSchema, http, session, state, token);
            var result = await Hooked(ctx, async () => columns
                ? (object?)await state.Reader.GetColumnSchemaAsync(token).ConfigureAwait(false)
                : await state.Reader.GetSchemaTableAsync(token).ConfigureAwait(false)).ConfigureAwait(false);
            if (columns)
            {
                var list = HookRunner.As<IReadOnlyCollection<DbColumn>>(ctx, result);
                w.Field(F.SchemaRColumns);
                w.BeginList(list.Count);
                foreach (var c in list)
                {
                    var dtnOverride = session.Adapter.Name == ProviderAdapter.Sqlite && c.ColumnOrdinal is int o && (uint)o < (uint)state.Fields.Length
                        ? state.Fields[o].DataTypeName : null;
                    WriteColumn(w, c, dtnOverride);
                }
                return;
            }
            var table = result is null ? null : HookRunner.As<DataTable>(ctx, result);
            if (table is not null && session.Adapter.Name == ProviderAdapter.Sqlite) PatchSqliteDataTypeNames(table, state);
            w.Field(F.SchemaRTable);
            if (table is null) w.WriteNull();
            else w.WriteTable(table);
        }

        /// <summary>
        /// Microsoft.Data.Sqlite derives DataTypeName of columns without a declared type from the current row.
        /// The server has read ahead, so the names captured when the result started (what the application would see
        /// before reading) are put back.
        /// </summary>
        private static void PatchSqliteDataTypeNames(DataTable table, ReaderState state)
        {
            var dtn = table.Columns["DataTypeName"];
            var ordinal = table.Columns["ColumnOrdinal"];
            if (dtn is null || ordinal is null) return;
            foreach (DataRow row in table.Rows)
            {
                if (row[ordinal] is int o && (uint)o < (uint)state.Fields.Length) row[dtn] = state.Fields[o].DataTypeName;
            }
        }

        private static void WriteColumn(WireWriter w, DbColumn c, string? dataTypeNameOverride)
        {
            w.BeginStruct();
            w.FieldString(F.ColColumnName, c.ColumnName);
            if (c.ColumnOrdinal is int o) w.FieldInt32(F.ColColumnOrdinal, o);
            if (c.ColumnSize is int s) w.FieldInt32(F.ColColumnSize, s);
            if (c.NumericPrecision is int p) w.FieldInt32(F.ColNumericPrecision, p);
            if (c.NumericScale is int sc) w.FieldInt32(F.ColNumericScale, sc);
            if (c.DataType is not null)
            {
                w.Field(F.ColDataType);
                w.WriteTypeRef(ProviderAdapter.IsWireType(c.DataType) ? c.DataType : typeof(string));
            }
            w.FieldString(F.ColDataTypeName, dataTypeNameOverride ?? c.DataTypeName);
            Bool(w, F.ColAllowDBNull, c.AllowDBNull);
            w.FieldString(F.ColBaseCatalogName, c.BaseCatalogName);
            w.FieldString(F.ColBaseColumnName, c.BaseColumnName);
            w.FieldString(F.ColBaseSchemaName, c.BaseSchemaName);
            w.FieldString(F.ColBaseServerName, c.BaseServerName);
            w.FieldString(F.ColBaseTableName, c.BaseTableName);
            Bool(w, F.ColIsAliased, c.IsAliased);
            Bool(w, F.ColIsAutoIncrement, c.IsAutoIncrement);
            Bool(w, F.ColIsExpression, c.IsExpression);
            Bool(w, F.ColIsHidden, c.IsHidden);
            Bool(w, F.ColIsIdentity, c.IsIdentity);
            Bool(w, F.ColIsKey, c.IsKey);
            Bool(w, F.ColIsLong, c.IsLong);
            Bool(w, F.ColIsReadOnly, c.IsReadOnly);
            Bool(w, F.ColIsUnique, c.IsUnique);
            w.FieldString(F.ColUdtAssemblyQualifiedName, c.UdtAssemblyQualifiedName);
            w.EndStruct();
        }

        private static void Bool(WireWriter w, int id, bool? value)
        {
            if (value is bool b) w.FieldBool(id, b);
        }

        // ------------------------------------------------------------------ transactions

        private async Task BeginAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token)
        {
            var ctx = NewContext(DbProxyOperation.BeginTransaction, http, session, token);
            ctx.IsolationLevel = (IsolationLevel)req.GetInt32(F.BeginIsolationLevel, (int)IsolationLevel.Unspecified);
            var result = await Hooked(ctx, async () => ctx.IsolationLevel == IsolationLevel.Unspecified
                ? await session.Connection.BeginTransactionAsync(token).ConfigureAwait(false)
                : await session.Connection.BeginTransactionAsync(ctx.IsolationLevel, token).ConfigureAwait(false)).ConfigureAwait(false);
            var tx = HookRunner.As<DbTransaction>(ctx, result);
            session.Transaction = tx;
            session.TransactionId = session.NextId();
            w.FieldInt32(F.BeginRTransactionId, session.TransactionId);
            w.FieldInt32(F.BeginRIsolationLevel, (int)tx.IsolationLevel);
            w.FieldBool(F.BeginRSupportsSavepoints, tx.SupportsSavepoints);
        }

        private static DbTransaction CurrentTransaction(Session session, WireStruct req)
        {
            var id = req.GetInt32(F.TxId);
            if (session.Transaction is null || id != session.TransactionId)
                throw new InvalidOperationException("This transaction has completed; it is no longer usable.");
            return session.Transaction;
        }

        /// <summary>Commit or rollback (whole transaction or to a savepoint). Handled by a hook means the hook ended it itself.</summary>
        private async Task EndTransactionAsync(HttpContext http, Session session, WireStruct req, bool commit, CancellationToken token)
        {
            var tx = CurrentTransaction(session, req);
            var savepoint = commit ? null : req.GetString(F.RollbackSavepoint);
            var ctx = NewContext(commit ? DbProxyOperation.Commit : DbProxyOperation.Rollback, http, session, token);
            ctx.SavepointName = savepoint;
            if (savepoint is not null)
            {
                await Hooked(ctx, async () =>
                {
                    await tx.RollbackAsync(savepoint, token).ConfigureAwait(false);
                    return null;
                }).ConfigureAwait(false);
                return;
            }
            try
            {
                await Hooked(ctx, async () =>
                {
                    if (commit) await tx.CommitAsync(token).ConfigureAwait(false);
                    else await tx.RollbackAsync(token).ConfigureAwait(false);
                    return null;
                }).ConfigureAwait(false);
            }
            finally
            {
                // A failed COMMIT still ends the transaction, as natively.
                session.Transaction = null;
                session.TransactionId = 0;
                await tx.DisposeAsync().ConfigureAwait(false);
            }
        }

        private async Task SavepointAsync(HttpContext http, Session session, WireStruct req, CancellationToken token)
        {
            var tx = CurrentTransaction(session, req);
            var ctx = NewContext(DbProxyOperation.Savepoint, http, session, token);
            ctx.SavepointName = req.GetString(F.SavepointName) ?? throw new ProtocolException("savepoint without name");
            var release = req.GetInt32(F.SavepointAction, 1) == 2;
            await Hooked(ctx, async () =>
            {
                if (release) await tx.ReleaseAsync(ctx.SavepointName, token).ConfigureAwait(false);
                else await tx.SaveAsync(ctx.SavepointName, token).ConfigureAwait(false);
                return null;
            }).ConfigureAwait(false);
        }

        // ------------------------------------------------------------------ misc

        private async Task GetSchemaAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token)
        {
            var ctx = NewContext(DbProxyOperation.GetSchema, http, session, token);
            ctx.SchemaCollection = req.GetString(F.GetSchemaCollection);
            if (req.GetList(F.GetSchemaRestrictions) is { } list)
            {
                ctx.SchemaRestrictions = new string?[list.Count];
                for (var i = 0; i < list.Count; i++) ctx.SchemaRestrictions[i] = list[i] as string;
            }
            var result = await Hooked(ctx, async () =>
            {
                if (ctx.SchemaCollection is null) return await session.Connection.GetSchemaAsync(token).ConfigureAwait(false);
                if (ctx.SchemaRestrictions is not null)
                    return await session.Connection.GetSchemaAsync(ctx.SchemaCollection, ctx.SchemaRestrictions, token).ConfigureAwait(false);
                return await session.Connection.GetSchemaAsync(ctx.SchemaCollection, token).ConfigureAwait(false);
            }).ConfigureAwait(false);
            w.Field(F.GetSchemaRTable);
            w.WriteTable(HookRunner.As<DataTable>(ctx, result));
        }

        private async Task ChangeDatabaseAsync(HttpContext http, Session session, WireStruct req, WireWriter w, CancellationToken token)
        {
            var ctx = NewContext(DbProxyOperation.ChangeDatabase, http, session, token);
            ctx.DatabaseName = req.GetString(F.Database) ?? throw new ProtocolException("change-database without database");
            var result = await Hooked(ctx, async () =>
            {
                if (!session.Target.AllowChangeDatabase)
                    throw new TargetNotAllowedException("Changing the database is not allowed for this target.");
                await session.Connection.ChangeDatabaseAsync(ctx.DatabaseName!, token).ConfigureAwait(false);
                return session.Connection.Database;
            }).ConfigureAwait(false);
            w.FieldString(F.Database, result as string ?? session.Connection.Database);
        }
    }
}
