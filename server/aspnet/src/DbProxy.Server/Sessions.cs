// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

namespace DbProxy.Server
{
    /// <summary>One DbProxy session: one real connection, its transaction and its open readers.</summary>
    internal sealed class Session : IAsyncDisposable
    {
        private readonly byte[] _tokenHash;
        private readonly List<object> _pendingNotices = new();
        private int _nextId;
        private int _busy;
        private long _lastActivityTicks;
        private int _disposed;

        public Session(byte[] id, byte[] token, IPAddress? clientAddress, string targetName, DbProxyTarget target, string? userName,
            IDictionary<string, object?> items, ProviderAdapter adapter, DbConnection connection)
        {
            Id = id;
            Key = Convert.ToHexString(id);
            _tokenHash = SHA256.HashData(token);
            ClientAddress = clientAddress;
            TargetName = targetName;
            Target = target;
            UserName = userName;
            Items = items;
            Adapter = adapter;
            Connection = connection;
            Touch();
            HookNotices();
        }

        public byte[] Id { get; }
        public string Key { get; }
        public string DiagnosticId => Key.Substring(0, 8);
        public IPAddress? ClientAddress { get; }
        public string TargetName { get; }
        public DbProxyTarget Target { get; }
        public string? UserName { get; }

        /// <summary>Per-session state for hooks (DbProxyHookContext.SessionItems).</summary>
        public IDictionary<string, object?> Items { get; }

        public ProviderAdapter Adapter { get; }
        public DbConnection Connection { get; }
        public SemaphoreSlim Lock { get; } = new(1, 1);

        public DbTransaction? Transaction { get; set; }
        public int TransactionId { get; set; }
        public Dictionary<int, ReaderState> Readers { get; } = new();

        /// <summary>Command or batch currently executing or owning the newest open reader (target of cancel mode 1).</summary>
        public volatile ExecUnit? CurrentCommand;

        /// <summary>Cancellation source of the operation in progress (target of cancel mode 2).</summary>
        public volatile CancellationTokenSource? OperationCancellation;

        public bool IsDisposed => Volatile.Read(ref _disposed) != 0;

        // ------------------------------------------------------------------ replay (PROTOCOL.md 5.4)

        private readonly SortedDictionary<long, TaskCompletionSource<(int Status, byte[] Body)>> _replay = new();

        /// <summary>The client negotiated numbered requests.</summary>
        public bool Replay { get; set; }

        /// <summary>Most unacknowledged responses kept; a correct client has at most two requests in flight.</summary>
        private const int MaxReplayEntries = 8;

        /// <summary>
        /// Claims a sequence number: the first claim runs the request; later claims (resends) get its response, waiting
        /// for it when the original is still running.
        /// </summary>
        public (bool IsNew, TaskCompletionSource<(int Status, byte[] Body)> Entry) ClaimSequence(long seq, long ack)
        {
            lock (_replay)
            {
                // Responses the client has acknowledged are no longer needed.
                while (_replay.Count > 0)
                {
                    var first = _replay.Keys.First();
                    if (first > ack) break;
                    _replay.Remove(first);
                }
                if (_replay.TryGetValue(seq, out var existing)) return (false, existing);
                var entry = new TaskCompletionSource<(int, byte[])>(TaskCreationOptions.RunContinuationsAsynchronously);
                _replay[seq] = entry;
                while (_replay.Count > MaxReplayEntries) _replay.Remove(_replay.Keys.First());
                return (true, entry);
            }
        }

        public int NextId() => Interlocked.Increment(ref _nextId);

        public bool VerifyToken(byte[]? token)
        {
            if (token is null || token.Length != 32) return false;
            return CryptographicOperations.FixedTimeEquals(SHA256.HashData(token), _tokenHash);
        }

        public void Touch() => Interlocked.Exchange(ref _lastActivityTicks, DateTime.UtcNow.Ticks);
        public void EnterBusy() { Interlocked.Increment(ref _busy); Touch(); }
        public void ExitBusy() { Touch(); Interlocked.Decrement(ref _busy); }

        public bool IsIdleFor(TimeSpan idle)
            => Volatile.Read(ref _busy) == 0 && DateTime.UtcNow.Ticks - Interlocked.Read(ref _lastActivityTicks) > idle.Ticks;

        // ------------------------------------------------------------------ notices

        private void HookNotices()
        {
            // SqlConnection/MySqlConnection.InfoMessage and NpgsqlConnection.Notice; subscribed by reflection
            // (a (object, EventArgs) handler binds to any EventHandler-shaped delegate by contravariance).
            var type = Connection.GetType();
            var handler = typeof(Session).GetMethod(nameof(OnNotice), BindingFlags.NonPublic | BindingFlags.Instance)!;
            foreach (var name in new[] { "InfoMessage", "Notice" })
            {
                var ev = type.GetEvent(name, BindingFlags.Public | BindingFlags.Instance);
                if (ev?.EventHandlerType is null) continue;
                try
                {
                    ev.AddEventHandler(Connection, Delegate.CreateDelegate(ev.EventHandlerType, this, handler));
                }
                catch (ArgumentException)
                {
                    // Event signature not compatible: notices of this driver are not forwarded.
                }
            }
        }

        private void OnNotice(object sender, EventArgs e)
        {
            var errors = e.GetType().GetProperty("Errors")?.GetValue(e);
            lock (_pendingNotices)
            {
                if (errors is System.Collections.IEnumerable list and not string)
                {
                    foreach (var item in list) if (item is not null) _pendingNotices.Add(item);
                }
                else if (e.GetType().GetProperty("Notice")?.GetValue(e) is { } notice)
                {
                    _pendingNotices.Add(notice);
                }
            }
        }

        public void WriteNotices(WireWriter w)
        {
            object[] items;
            lock (_pendingNotices)
            {
                if (_pendingNotices.Count == 0) return;
                items = _pendingNotices.ToArray();
                _pendingNotices.Clear();
            }
            w.Field(F.Notices);
            w.BeginList(items.Length);
            foreach (var item in items) ErrorEncoder.WriteErrorObject(w, item, ErrorKinds.Notice);
        }

        // ------------------------------------------------------------------ disposal

        public async ValueTask DisposeAsync()
        {
            if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
            foreach (var reader in Readers.Values.ToArray())
            {
                try { await reader.DisposeAsync().ConfigureAwait(false); } catch (Exception) { }
            }
            Readers.Clear();
            if (Transaction is not null)
            {
                // A dropped connection rolls back: do it explicitly before closing.
                try { await Transaction.RollbackAsync().ConfigureAwait(false); } catch (Exception) { }
                try { await Transaction.DisposeAsync().ConfigureAwait(false); } catch (Exception) { }
                Transaction = null;
            }
            try { await Connection.DisposeAsync().ConfigureAwait(false); } catch (Exception) { }
        }
    }

    /// <summary>An open server-side reader and the command that produced it.</summary>
    /// <summary>What an execute operation runs: one DbCommand, or a DbBatch (execute-batch).</summary>
    internal sealed class ExecUnit : IAsyncDisposable
    {
        public ExecUnit(DbCommand command, DbParameter[] parameters)
        {
            Command = command;
            Parameters = new[] { parameters };
        }

        public ExecUnit(DbBatch batch, DbParameter[][] parameters)
        {
            Batch = batch;
            Parameters = parameters;
        }

        public DbCommand? Command { get; }
        public DbBatch? Batch { get; }

        /// <summary>The parameters sent, per command (one entry for a single command).</summary>
        public DbParameter[][] Parameters { get; }

        public void Cancel()
        {
            Command?.Cancel();
            Batch?.Cancel();
        }

        public Task PrepareAsync(CancellationToken token) => Command?.PrepareAsync(token) ?? Batch!.PrepareAsync(token);
        public Task<int> ExecuteNonQueryAsync(CancellationToken token) => Command?.ExecuteNonQueryAsync(token) ?? Batch!.ExecuteNonQueryAsync(token);
        public Task<object?> ExecuteScalarAsync(CancellationToken token) => Command?.ExecuteScalarAsync(token) ?? Batch!.ExecuteScalarAsync(token);

        public Task<DbDataReader> ExecuteReaderAsync(System.Data.CommandBehavior behavior, CancellationToken token)
            => Command?.ExecuteReaderAsync(behavior, token) ?? Batch!.ExecuteReaderAsync(behavior, token);

        public ValueTask DisposeAsync() => Command?.DisposeAsync() ?? Batch!.DisposeAsync();
    }

    internal sealed class ReaderState : IAsyncDisposable
    {
        public ReaderState(int id, ExecUnit command, DbDataReader reader)
        {
            Id = id;
            Command = command;
            Reader = reader;
        }

        public int Id { get; }
        public ExecUnit Command { get; }
        public DbDataReader Reader { get; }
        public FieldInfo[] Fields { get; set; } = Array.Empty<FieldInfo>();
        public System.Data.CommandBehavior Behavior { get; set; }
        public bool EndOfResult { get; set; }

        /// <summary>An error raised while reading rows ahead; delivered after the rows read before it.</summary>
        public Exception? PendingError { get; set; }

        public async ValueTask DisposeAsync()
        {
            try { await Reader.DisposeAsync().ConfigureAwait(false); }
            finally { await Command.DisposeAsync().ConfigureAwait(false); }
        }
    }

    /// <summary>Holds the sessions of the server and enforces session limits.</summary>
    internal sealed class SessionManager
    {
        private readonly ConcurrentDictionary<string, Session> _sessions = new(StringComparer.Ordinal);
        private readonly ConcurrentDictionary<string, int> _perClient = new(StringComparer.Ordinal);
        private readonly ConcurrentDictionary<string, (long Window, int Count)> _openAttempts = new(StringComparer.Ordinal);
        private readonly IOptionsMonitor<DbProxyServerOptions> _options;
        private readonly ILogger<SessionManager> _logger;

        public SessionManager(IOptionsMonitor<DbProxyServerOptions> options, ILogger<SessionManager> logger)
        {
            _options = options;
            _logger = logger;
        }

        public int Count => _sessions.Count;

        /// <summary>Raised (never throwing) when a session ends: closed by client, idle timeout or shutdown.</summary>
        public Func<Session, string, Task>? SessionEnded { get; set; }

        private static string ClientKey(IPAddress? address) => address?.ToString() ?? "unknown";

        /// <summary>Counts an open attempt; throws LimitException (HTTP 429) above MaxOpenAttemptsPerMinute.</summary>
        public void CountOpenAttempt(IPAddress? client)
        {
            var max = _options.CurrentValue.Limits.MaxOpenAttemptsPerMinute;
            if (max <= 0) return;
            var window = DateTime.UtcNow.Ticks / TimeSpan.TicksPerMinute;
            var entry = _openAttempts.AddOrUpdate(ClientKey(client), (window, 1),
                (_, e) => e.Window == window ? (window, e.Count + 1) : (window, 1));
            if (entry.Count > max)
                throw new LimitException("Too many connection attempts from this client address; try again later.", 429);
            if (_openAttempts.Count > 10000)
            {
                foreach (var kv in _openAttempts)
                    if (kv.Value.Window < window) _openAttempts.TryRemove(kv.Key, out _);
            }
        }

        /// <summary>Reserves a session slot for a client; throws LimitException when a limit is reached.</summary>
        public void Reserve(IPAddress? client)
        {
            var limits = _options.CurrentValue.Limits;
            if (_sessions.Count >= limits.MaxSessions)
                throw new LimitException("The DbProxy service has reached its maximum number of sessions.", 429);
            var key = ClientKey(client);
            var count = _perClient.AddOrUpdate(key, 1, (_, c) => c + 1);
            if (count > limits.MaxSessionsPerClient)
            {
                Release(client);
                throw new LimitException("Too many DbProxy sessions are open from this client address.", 429);
            }
        }

        public void Release(IPAddress? client)
        {
            var key = ClientKey(client);
            _perClient.AddOrUpdate(key, 0, (_, c) => Math.Max(0, c - 1));
        }

        public static byte[] NewId() => RandomNumberGenerator.GetBytes(16);
        public static byte[] NewToken() => RandomNumberGenerator.GetBytes(32);

        public void Add(Session session) => _sessions[session.Key] = session;

        private const int MaxOpenNonces = 10_000;
        private readonly ConcurrentDictionary<string, (TaskCompletionSource<(int Status, byte[] Body)> Entry, long Expires)> _opens = new(StringComparer.Ordinal);

        /// <summary>Claims an open nonce: a resent open (lost response) gets the response of the first, i.e. the same session.</summary>
        public (bool IsNew, TaskCompletionSource<(int Status, byte[] Body)> Entry) ClaimOpen(byte[] nonce)
        {
            var key = Convert.ToHexString(nonce);
            var created = (Entry: new TaskCompletionSource<(int, byte[])>(TaskCreationOptions.RunContinuationsAsynchronously),
                Expires: DateTime.UtcNow.AddMinutes(2).Ticks);
            // Bounded: past the cap a resent open is simply not recognised (the client then opens a second session,
            // and the first is closed by the idle sweeper).
            if (_opens.Count >= MaxOpenNonces) return (true, created.Entry);
            var actual = _opens.GetOrAdd(key, created);
            return (ReferenceEquals(actual.Entry, created.Entry), actual.Entry);
        }

        /// <summary>Finds a session without throwing (replay bookkeeping happens before normal processing).</summary>
        public Session? TryFind(byte[]? id, byte[]? token, IPAddress? client)
        {
            try { return Find(id, token, client); }
            catch (SessionException) { return null; }
        }

        /// <summary>Finds a session and checks its token (and client address when configured).</summary>
        public Session Find(byte[]? id, byte[]? token, IPAddress? client)
        {
            if (id is null || id.Length != 16) throw new SessionException();
            if (!_sessions.TryGetValue(Convert.ToHexString(id), out var session) || session.IsDisposed) throw new SessionException();
            if (!session.VerifyToken(token)) throw new SessionException();
            if (_options.CurrentValue.BindSessionsToClientAddress && !Equals(session.ClientAddress, client)) throw new SessionException();
            return session;
        }

        public async ValueTask RemoveAsync(Session session, string reason)
        {
            var removed = _sessions.TryRemove(session.Key, out _);
            if (removed)
            {
                Release(session.ClientAddress);
                _logger.LogInformation("DbProxy session {Session} on target {Target} closed ({Reason}).", session.DiagnosticId, session.TargetName, reason);
            }
            await session.DisposeAsync().ConfigureAwait(false);
            if (removed && SessionEnded is { } ended)
            {
                try { await ended(session, reason).ConfigureAwait(false); }
                catch (Exception ex) { _logger.LogError(ex, "DbProxy SessionEnded notification failed."); }
            }
        }

        public async Task SweepAsync()
        {
            var now = DateTime.UtcNow.Ticks;
            foreach (var kv in _opens)
            {
                if (kv.Value.Expires < now) _opens.TryRemove(kv.Key, out _);
            }
            var idle = TimeSpan.FromSeconds(Math.Max(1, _options.CurrentValue.IdleTimeoutSeconds));
            foreach (var session in _sessions.Values)
            {
                if (session.IsIdleFor(idle) && session.Lock.Wait(0))
                {
                    try
                    {
                        if (session.IsIdleFor(idle)) await RemoveAsync(session, "idle timeout").ConfigureAwait(false);
                    }
                    finally
                    {
                        session.Lock.Release();
                    }
                }
            }
        }

        public async Task CloseAllAsync()
        {
            foreach (var session in _sessions.Values) await RemoveAsync(session, "server shutdown").ConfigureAwait(false);
        }
    }

    /// <summary>Closes idle sessions periodically and all sessions at shutdown.</summary>
    internal sealed class SessionSweeper : BackgroundService
    {
        private readonly SessionManager _sessions;
        private readonly IOptionsMonitor<DbProxyServerOptions> _options;
        private readonly ILogger<SessionSweeper> _logger;

        public SessionSweeper(SessionManager sessions, IOptionsMonitor<DbProxyServerOptions> options, ILogger<SessionSweeper> logger)
        {
            _sessions = sessions;
            _options = options;
            _logger = logger;
        }

        protected override async Task ExecuteAsync(CancellationToken stoppingToken)
        {
            try
            {
                while (!stoppingToken.IsCancellationRequested)
                {
                    var period = Math.Clamp(_options.CurrentValue.IdleTimeoutSeconds / 4, 1, 15);
                    await Task.Delay(TimeSpan.FromSeconds(period), stoppingToken).ConfigureAwait(false);
                    try
                    {
                        await _sessions.SweepAsync().ConfigureAwait(false);
                    }
                    catch (Exception ex) when (ex is not OperationCanceledException)
                    {
                        _logger.LogError(ex, "DbProxy idle-session sweep failed.");
                    }
                }
            }
            catch (OperationCanceledException)
            {
            }
        }

        public override async Task StopAsync(CancellationToken cancellationToken)
        {
            await base.StopAsync(cancellationToken).ConfigureAwait(false);
            try
            {
                await _sessions.CloseAllAsync().ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "DbProxy failed to close sessions at shutdown.");
            }
        }
    }
}
