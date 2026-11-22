// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Net;
using System.Runtime.ExceptionServices;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.AspNetCore.Http;

namespace DbProxy.Server
{
    /// <summary>The operations a hook can attach to (flags: combine them, or use <see cref="All"/>).</summary>
    [Flags]
    public enum DbProxyOperation
    {
        None = 0,
        Open = 1 << 0,
        Close = 1 << 1,
        Ping = 1 << 2,
        ChangeDatabase = 1 << 3,
        BeginTransaction = 1 << 4,
        Commit = 1 << 5,
        Rollback = 1 << 6,
        Savepoint = 1 << 7,
        Execute = 1 << 8,
        ExecuteBatch = 1 << 9,
        Fetch = 1 << 10,
        NextResult = 1 << 11,
        CloseReader = 1 << 12,
        ReaderSchema = 1 << 13,
        GetSchema = 1 << 14,
        Cancel = 1 << 15,

        /// <summary>A session ended (closed by the client, idle timeout, server shutdown). After-hooks only; notification.</summary>
        SessionEnded = 1 << 16,

        All = (1 << 17) - 1,
    }

    /// <summary>When a hook runs: before the operation (it can change, take over or reject it) or after it.</summary>
    public enum DbProxyHookPhase
    {
        Before,
        After,
    }

    /// <summary>What an execute operation was asked to produce.</summary>
    public enum DbProxyExecuteMode
    {
        NonQuery = 1,
        Scalar = 2,
        Reader = 3,
    }

    /// <summary>A hook handler. It may inspect and change the context; see <see cref="DbProxyHookContext"/>.</summary>
    public delegate ValueTask DbProxyHookHandler(DbProxyHookContext context);

    /// <summary>A hook as a class, for registration through dependency injection (<c>services.AddDbProxyHook&lt;T&gt;()</c>).</summary>
    public interface IDbProxyHook
    {
        /// <summary>The operations this hook wants to see.</summary>
        DbProxyOperation Operations { get; }

        /// <summary>Runs before the operation.</summary>
        ValueTask BeforeAsync(DbProxyHookContext context);

        /// <summary>Runs after the operation (also after a failure or a rejection; see <see cref="DbProxyHookContext.Exception"/>).</summary>
        ValueTask AfterAsync(DbProxyHookContext context);
    }

    /// <summary>
    /// The exception a hook uses (directly or through <see cref="DbProxyHookContext.Reject"/>) to refuse an operation.
    /// The client receives a <c>DbProxyException</c> with <c>Kind == "rejected"</c>, this message, number and SQL state.
    /// </summary>
    public sealed class DbProxyRejectedException : Exception
    {
        public DbProxyRejectedException(string message, int number = 0, string? sqlState = null)
            : base(message)
        {
            Number = number;
            SqlState = sqlState;
        }

        public int Number { get; }
        public string? SqlState { get; }
    }

    /// <summary>
    /// The registered hooks. Handlers run in registration order; code-registered handlers (options) run before
    /// DI-registered <see cref="IDbProxyHook"/> services.
    /// </summary>
    public sealed class DbProxyHooks
    {
        private readonly List<(DbProxyOperation Operations, DbProxyHookPhase Phase, DbProxyHookHandler Handler)> _handlers = new();

        /// <summary>Adds a handler that runs before the given operations.</summary>
        public DbProxyHooks Before(DbProxyOperation operations, DbProxyHookHandler handler)
        {
            ArgumentNullException.ThrowIfNull(handler);
            _handlers.Add((operations, DbProxyHookPhase.Before, handler));
            return this;
        }

        /// <summary>Adds a handler that runs after the given operations.</summary>
        public DbProxyHooks After(DbProxyOperation operations, DbProxyHookHandler handler)
        {
            ArgumentNullException.ThrowIfNull(handler);
            _handlers.Add((operations, DbProxyHookPhase.After, handler));
            return this;
        }

        /// <summary>Adds both phases of a hook object.</summary>
        public DbProxyHooks Add(IDbProxyHook hook)
        {
            ArgumentNullException.ThrowIfNull(hook);
            _handlers.Add((hook.Operations, DbProxyHookPhase.Before, hook.BeforeAsync));
            _handlers.Add((hook.Operations, DbProxyHookPhase.After, hook.AfterAsync));
            return this;
        }

        internal bool IsEmpty => _handlers.Count == 0;

        internal IEnumerable<DbProxyHookHandler> For(DbProxyOperation operation, DbProxyHookPhase phase)
        {
            foreach (var (ops, p, handler) in _handlers)
            {
                if (p == phase && (ops & operation) != 0) yield return handler;
            }
        }

        internal static DbProxyHooks Combine(DbProxyHooks configured, IEnumerable<IDbProxyHook> services)
        {
            var all = new DbProxyHooks();
            all._handlers.AddRange(configured._handlers);
            foreach (var hook in services) all.Add(hook);
            return all;
        }
    }

    /// <summary>The client's open request as hooks see it; Before-hooks may change any of it (for example route to another target).</summary>
    public sealed class DbProxyOpenRequest
    {
        public string TargetName { get; set; } = string.Empty;
        public string? UserName { get; set; }

        /// <summary>The database password sent by the client. Hooks must not log it.</summary>
        public string? Password { get; set; }

        /// <summary>Pass-through connection-string options (still checked against the target's allow-list).</summary>
        public List<KeyValuePair<string, string>> Options { get; } = new();

        public int ConnectTimeout { get; set; }
    }

    /// <summary>
    /// Everything a hook sees and can change for one operation.
    /// <para>Before: change the input (<see cref="Command"/>, <see cref="OpenRequest"/>, <see cref="IsolationLevel"/>, …);
    /// take over by setting <see cref="Handled"/> (and <see cref="Result"/> where the operation has one); or refuse with
    /// <see cref="Reject"/> (or by throwing). The first handler that takes over or refuses ends the Before chain.</para>
    /// <para>After: runs for every outcome. <see cref="Result"/> holds what the operation produced and may be replaced;
    /// <see cref="Exception"/> holds its failure (or rejection) and may be replaced, set (to cancel a successful
    /// operation) or cleared (to turn a failure into a success, with a <see cref="Result"/>). Setting
    /// <see cref="Handled"/> ends the After chain.</para>
    /// <para>Whatever <see cref="Exception"/> holds at the end is sent to the client; nothing escapes the service.</para>
    /// </summary>
    public sealed class DbProxyHookContext
    {
        internal DbProxyHookContext(DbProxyOperation operation, HttpContext? httpContext, IPAddress? clientAddress, CancellationToken cancellationToken)
        {
            Operation = operation;
            HttpContext = httpContext;
            ClientAddress = clientAddress;
            CancellationToken = cancellationToken;
        }

        // ------------------------------------------------------------ identity

        public DbProxyOperation Operation { get; }
        public DbProxyHookPhase Phase { get; internal set; }

        /// <summary>The HTTP request (null for <see cref="DbProxyOperation.SessionEnded"/> raised by the idle sweeper or shutdown).</summary>
        public HttpContext? HttpContext { get; }

        public IServiceProvider? Services => HttpContext?.RequestServices;
        public IPAddress? ClientAddress { get; }
        public CancellationToken CancellationToken { get; }

        /// <summary>The target of the session (for Open: the configured target, once resolved).</summary>
        public string? TargetName { get; internal set; }
        public DbProxyTarget? Target { get; internal set; }

        /// <summary>First 8 hex digits of the session id (diagnostics), null before Open.</summary>
        public string? SessionId { get; internal set; }

        /// <summary>The database user that opened the session.</summary>
        public string? UserName { get; internal set; }

        /// <summary>State that lives as long as the session (set it in Open hooks, read it in later operations).</summary>
        public IDictionary<string, object?> SessionItems { get; internal set; } = new Dictionary<string, object?>();

        /// <summary>The real connection (after Open succeeded; for Open in the After phase).</summary>
        public DbConnection? Connection { get; internal set; }

        /// <summary>The session's current transaction, if any.</summary>
        public DbTransaction? Transaction { get; internal set; }

        // ------------------------------------------------------------ input

        /// <summary>Open: the request (Before-hooks may change it).</summary>
        public DbProxyOpenRequest? OpenRequest { get; internal set; }

        /// <summary>Execute: the real command, fully built (text, type, timeout, parameters, transaction); Before-hooks may change it.</summary>
        public DbCommand? Command { get; internal set; }

        /// <summary>ExecuteBatch: the real batch, fully built; Before-hooks may change it.</summary>
        public DbBatch? Batch { get; internal set; }

        public DbProxyExecuteMode? ExecuteMode { get; internal set; }

        /// <summary>Execute/ExecuteBatch in reader mode: the requested behavior (Before-hooks may change it).</summary>
        public CommandBehavior Behavior { get; set; }

        /// <summary>Fetch, NextResult, CloseReader, ReaderSchema: the open reader.</summary>
        public DbDataReader? Reader { get; internal set; }

        /// <summary>BeginTransaction: the requested level (Before-hooks may change it).</summary>
        public IsolationLevel IsolationLevel { get; set; }

        /// <summary>Savepoint / Rollback to a savepoint: the savepoint name.</summary>
        public string? SavepointName { get; internal set; }

        /// <summary>ChangeDatabase: the requested database (Before-hooks may change it).</summary>
        public string? DatabaseName { get; set; }

        /// <summary>GetSchema: collection and restrictions (Before-hooks may change them).</summary>
        public string? SchemaCollection { get; set; }
        public string?[]? SchemaRestrictions { get; set; }

        /// <summary>Cancel: 1 = Cancel(), 2 = cancellation token.</summary>
        public int CancelMode { get; internal set; }

        /// <summary>SessionEnded: why ("closed by client", "idle timeout", "server shutdown", …).</summary>
        public string? SessionEndReason { get; internal set; }

        // ------------------------------------------------------------ outcome

        /// <summary>Before: take over (the service does not run the operation). After: stop the remaining After-hooks.</summary>
        public bool Handled { get; set; }

        /// <summary>
        /// The operation's result. Open: an open <see cref="DbConnection"/>; Execute/ExecuteBatch: NonQuery an <see cref="int"/>
        /// (records affected), Scalar the value (null = no rows), Reader a <see cref="DbDataReader"/> (for example a
        /// <see cref="System.Data.DataTableReader"/>); BeginTransaction: a <see cref="DbTransaction"/>; GetSchema and
        /// ReaderSchema: a <see cref="DataTable"/>; ChangeDatabase: the new database name. Other operations: null.
        /// </summary>
        public object? Result { get; set; }

        /// <summary>The failure of the operation, or the rejection; sent to the client.</summary>
        public Exception? Exception { get; set; }

        /// <summary>Refuses the operation: the client receives a DbProxyException of kind "rejected" with this message.</summary>
        public void Reject(string message, int number = 0, string? sqlState = null)
            => Exception = new DbProxyRejectedException(message, number, sqlState);
    }

    /// <summary>Runs the Before chain, the operation and the After chain.</summary>
    internal static class HookRunner
    {
        public static async Task<object?> RunAsync(DbProxyHooks hooks, DbProxyHookContext context, Func<Task<object?>> operation, bool honourHandled = true)
        {
            context.Phase = DbProxyHookPhase.Before;
            foreach (var handler in hooks.For(context.Operation, DbProxyHookPhase.Before))
            {
                try
                {
                    await handler(context).ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    context.Exception = ex;
                }
                if (context.Exception is not null || context.Handled) break;
            }

            object? produced = null;
            if (!honourHandled) context.Handled = false;
            if (context.Exception is null && !context.Handled)
            {
                try
                {
                    produced = await operation().ConfigureAwait(false);
                    context.Result = produced;
                }
                catch (Exception ex)
                {
                    context.Exception = ex;
                }
            }

            context.Phase = DbProxyHookPhase.After;
            context.Handled = false;
            foreach (var handler in hooks.For(context.Operation, DbProxyHookPhase.After))
            {
                try
                {
                    await handler(context).ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    context.Exception = ex;
                }
                if (context.Handled) break;
            }

            if (context.Exception is { } failure)
            {
                // A resource the operation produced is not handed out when the outcome is a failure.
                await DisposeQuietly(produced).ConfigureAwait(false);
                if (!ReferenceEquals(context.Result, produced)) await DisposeQuietly(context.Result).ConfigureAwait(false);
                ExceptionDispatchInfo.Capture(failure).Throw();
            }
            return context.Result;
        }

        /// <summary>Runs notification hooks (SessionEnded): failures are logged by the caller, never thrown.</summary>
        public static async Task<Exception?> NotifyAsync(DbProxyHooks hooks, DbProxyHookContext context)
        {
            context.Phase = DbProxyHookPhase.After;
            Exception? first = null;
            foreach (var handler in hooks.For(context.Operation, DbProxyHookPhase.After))
            {
                try
                {
                    await handler(context).ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    first ??= ex;
                }
            }
            return first;
        }

        /// <summary>Casts a hook-supplied result, explaining a wrong type to the developer.</summary>
        public static T As<T>(DbProxyHookContext context, object? result)
        {
            if (result is T t) return t;
            throw new InvalidOperationException(
                $"The DbProxy hooks of operation {context.Operation} produced a result of type {result?.GetType().FullName ?? "null"}; expected {typeof(T).FullName}.");
        }

        private static async ValueTask DisposeQuietly(object? value)
        {
            try
            {
                switch (value)
                {
                    case IAsyncDisposable a: await a.DisposeAsync().ConfigureAwait(false); break;
                    case IDisposable d: d.Dispose(); break;
                }
            }
            catch (Exception)
            {
            }
        }
    }
}
