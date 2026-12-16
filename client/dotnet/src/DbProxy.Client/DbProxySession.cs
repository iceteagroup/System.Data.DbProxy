// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections.Generic;
using System.Data.DbProxy.Protocol;
using System.Threading;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>Provider information returned by the server when the session was opened.</summary>
    internal sealed class SessionInfo
    {
        public string ServerVersion = string.Empty;
        public string Database = string.Empty;
        public string DataSource = string.Empty;
        public string Provider = string.Empty;
        public string ServerName = string.Empty;
        public int ProtocolVersion;
        public int IdleTimeoutSeconds;
        public string QuotePrefix = "\"";
        public string QuoteSuffix = "\"";
        public string ParameterMarker = "@";
        public bool SupportsNamedParameters = true;
        public bool SupportsSavepoints;
        public bool CanCreateBatch;
        public string CatalogSeparator = ".";
        public string SchemaSeparator = ".";
        public int MaxRowsPerFetch = 65536;
        public int MaxBytesPerFetch = 8 * 1024 * 1024;
        public HashSet<string> Capabilities = new(StringComparer.Ordinal);
    }

    /// <summary>
    /// Resends a request after a network failure that may have prevented its processing, with backoff, within the retry
    /// window. Only used when the service deduplicates (replay capability, or the open nonce).
    /// </summary>
    internal static class Retry
    {
        private static TimeSpan Delay(int attempt) => TimeSpan.FromMilliseconds(Math.Min(2000, 100 * (1 << Math.Min(attempt, 5))));

        public static async Task<byte[]> SendAsync(DbProxyTransport transport, string op, WireWriter request, TimeSpan timeout, int windowSeconds, CancellationToken abort)
        {
            var started = System.Diagnostics.Stopwatch.StartNew();
            for (var attempt = 0; ; attempt++)
            {
                try
                {
                    return await transport.SendAsync(op, request, timeout, abort).ConfigureAwait(false);
                }
                catch (DbProxyException ex) when (ex.Retryable && started.Elapsed + Delay(attempt) < TimeSpan.FromSeconds(windowSeconds))
                {
                    await Task.Delay(Delay(attempt), abort).ConfigureAwait(false);
                }
            }
        }

        public static byte[] Send(DbProxyTransport transport, string op, WireWriter request, TimeSpan timeout, int windowSeconds, string asyncAlternative)
        {
            var started = System.Diagnostics.Stopwatch.StartNew();
            for (var attempt = 0; ; attempt++)
            {
                try
                {
                    return transport.Send(op, request, timeout, asyncAlternative);
                }
                catch (DbProxyException ex) when (ex.Retryable && started.Elapsed + Delay(attempt) < TimeSpan.FromSeconds(windowSeconds)
                                                  && (!OperatingSystem.IsBrowser() || attempt < 3))
                {
                    // The browser's main thread cannot sleep; there a few immediate attempts are made instead.
                    if (!OperatingSystem.IsBrowser()) Thread.Sleep(Delay(attempt));
                }
            }
        }
    }

    /// <summary>One server session (= one real database connection on the server).</summary>
    internal sealed class DbProxySession
    {
        /// <summary>Seconds added to a command timeout for the HTTP request, so the database timeout fires first.</summary>
        internal const int TimeoutGraceSeconds = 15;

        /// <summary>How long a token-cancelled request may still take before the HTTP request is abandoned.</summary>
        internal static readonly TimeSpan CancelGrace = TimeSpan.FromSeconds(10);

        private readonly DbProxyConnection _owner;
        private readonly byte[] _id;
        private readonly byte[] _token;
        private int _inFlight;

        // Replay (PROTOCOL.md 5.4): every request carries a sequence number and the highest number up to which all
        // responses have arrived; the service keeps unacknowledged responses and answers a resent number from them.
        private readonly object _seqLock = new();
        private long _nextSeq;
        private long _ack;
        private readonly SortedSet<long> _completedAhead = new();

        public DbProxySession(DbProxyConnection owner, DbProxyTransport transport, byte[] id, byte[] token, SessionInfo info)
        {
            _owner = owner;
            Transport = transport;
            _id = id;
            _token = token;
            Info = info;
        }

        public DbProxyTransport Transport { get; }

        /// <summary>Hex of the session id (diagnostics, page-lifecycle bookkeeping); not a secret.</summary>
        public string Key => Convert.ToHexString(_id);
        public SessionInfo Info { get; }
        public bool Replay => Info.Capabilities.Contains(Ops.CapabilityReplay);
        public bool IsBroken { get; private set; }
        public bool IsBusy => Volatile.Read(ref _inFlight) > 0;

        /// <summary>Short id prefix for diagnostics (never the token).</summary>
        public string DiagnosticId => Convert.ToHexString(_id, 0, 4);

        public WireWriter Begin(int capacity = 256)
        {
            var w = new WireWriter(capacity);
            w.BeginStruct();
            w.FieldBinary(F.ConnectionId, _id);
            w.FieldBinary(F.Token, _token);
            return w;
        }

        public static TimeSpan HttpTimeout(int seconds)
            => seconds <= 0 ? Timeout.InfiniteTimeSpan : TimeSpan.FromSeconds((double)seconds + TimeoutGraceSeconds);

        /// <summary>
        /// Sends a request built with <see cref="Begin"/>; raises notices; throws the mapped exception when
        /// the response carries an error. With <paramref name="async"/> false the call is synchronous.
        /// </summary>
        public async ValueTask<WireStruct> CallAsync(bool async, string op, WireWriter request, int timeoutSeconds,
            CancellationToken cancellationToken, string asyncAlternative, Action<WireStruct>? beforeError = null)
        {
            if (IsBroken)
                throw new DbProxyException("The DbProxy session is no longer valid (it ended on the server). Close and reopen the connection.", ErrorKinds.Session);
            long seq = 0;
            if (Replay)
            {
                lock (_seqLock)
                {
                    seq = ++_nextSeq;
                    request.FieldInt64(F.Seq, seq);
                    request.FieldInt64(F.Ack, _ack);
                }
            }
            request.EndStruct();
            Interlocked.Increment(ref _inFlight);
            byte[] bytes;
            try
            {
                var retryWindow = Replay ? _owner.Settings.RetryWindow : 0;
                if (async)
                {
                    cancellationToken.ThrowIfCancellationRequested();
                    using var abort = new CancellationTokenSource();
                    using var registration = cancellationToken.CanBeCanceled
                        ? cancellationToken.Register(static state =>
                        {
                            var (session, abortSource) = ((DbProxySession, CancellationTokenSource))state!;
                            _ = session.SendCancelAsync(2);
                            try { abortSource.CancelAfter(CancelGrace); } catch (ObjectDisposedException) { }
                        }, (this, abort))
                        : default;
                    try
                    {
                        bytes = await Retry.SendAsync(Transport, op, request, HttpTimeout(timeoutSeconds), retryWindow, abort.Token).ConfigureAwait(false);
                    }
                    catch (OperationCanceledException) when (abort.IsCancellationRequested)
                    {
                        throw new OperationCanceledException(cancellationToken);
                    }
                }
                else
                {
                    bytes = Retry.Send(Transport, op, request, HttpTimeout(timeoutSeconds), retryWindow, asyncAlternative);
                }
                if (seq != 0) Completed(seq);
            }
            catch (DbProxyException ex) when (ex.Kind == "transport")
            {
                // The state of the server session is unknown after a transport failure.
                IsBroken = true;
                _owner.OnSessionBroken();
                throw;
            }
            finally
            {
                Interlocked.Decrement(ref _inFlight);
            }

            var response = new WireReader(bytes).ReadStruct();
            if (response.GetList(F.Notices) is { Count: > 0 } notices) _owner.RaiseInfoMessage(notices);
            if (response.GetStruct(F.Error) is { } error)
            {
                beforeError?.Invoke(response);
                if (error.GetString(F.ErrKind) == ErrorKinds.Session)
                {
                    IsBroken = true;
                    _owner.OnSessionBroken();
                }
                // ODP.NET: a command cancelled or timed out raises ORA-01013 from synchronous calls and
                // OperationCanceledException (same message) from asynchronous ones.
                if (async && Info.Provider == ValueConverter.Oracle && error.GetString(F.ErrKind) == ErrorKinds.Database && error.GetInt32(F.ErrNumber) == 1013)
                    throw new OperationCanceledException(error.GetString(F.ErrMessage), cancellationToken);
                throw ErrorMapper.ToException(error, cancellationToken);
            }
            return response;
        }

        private void Completed(long seq)
        {
            lock (_seqLock)
            {
                if (seq != _ack + 1)
                {
                    _completedAhead.Add(seq);
                    return;
                }
                _ack = seq;
                while (_completedAhead.Remove(_ack + 1)) _ack++;
            }
        }

        /// <summary>Sends a cancel request without waiting for the connection (mode 1 = Cancel(), 2 = token).</summary>
        public async Task SendCancelAsync(int mode)
        {
            if (IsBroken) return;
            try
            {
                var w = Begin(64);
                w.FieldInt32(F.CancelMode, mode);
                w.EndStruct();
                await Transport.SendAsync(Ops.Cancel, w, TimeSpan.FromSeconds(30), CancellationToken.None).ConfigureAwait(false);
            }
            catch
            {
                // Cancellation is best effort, as with native drivers.
            }
        }

        /// <summary>Closes the server session; errors are swallowed because the session ends either way.</summary>
        public async ValueTask CloseAsync(bool async)
        {
            if (IsBroken) return;
            try
            {
                var w = Begin(64);
                await CallAsync(async, Ops.Close, w, 30, CancellationToken.None, "CloseAsync").ConfigureAwait(false);
            }
            catch (DbProxyException)
            {
            }
            catch (PlatformNotSupportedException)
            {
                // Synchronous Close in a browser without a sync strategy: close in the background.
                _ = CloseAsync(true).AsTask();
            }
            finally
            {
                IsBroken = true;
            }
        }
    }
}
