// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections.Generic;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Diagnostics.CodeAnalysis;
using System.Threading;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>
    /// A connection to a database reached through a DbProxy service. Opening it opens one real
    /// connection on the server (a session); closing it closes that connection.
    /// </summary>
    public sealed class DbProxyConnection : DbConnection, ICloneable
    {
        private string _connectionString = string.Empty;
        private DbProxyConnectionStringBuilder _settings = new();
        private ConnectionState _state = ConnectionState.Closed;
        private bool _openedBefore;
        private DbProxySession? _session;
        private bool _hidePassword;
        private readonly List<DbProxyDataReader> _openReaders = new();

        public DbProxyConnection() { }

        public DbProxyConnection(string? connectionString)
        {
            ConnectionString = connectionString;
        }

        /// <summary>Raised for informational messages of the database (PRINT, notices, warnings).</summary>
        public event DbProxyInfoMessageEventHandler? InfoMessage;

        internal DbProxyConnectionStringBuilder Settings => _settings;
        internal DbProxySession? Session => _session;
        internal DbProxyTransaction? CurrentTransaction { get; set; }

        /// <inheritdoc />
        [AllowNull]
        public override string ConnectionString
        {
            get => _hidePassword ? _settings.WithoutPassword() : _connectionString;
            set
            {
                if (_state != ConnectionState.Closed)
                    throw new InvalidOperationException("Not allowed to change the 'ConnectionString' property while the connection is open.");
                var cs = value ?? string.Empty;
                _settings = new DbProxyConnectionStringBuilder(cs);
                _connectionString = cs;
                _hidePassword = false;
            }
        }

        /// <inheritdoc />
        public override int ConnectionTimeout => _settings.ConnectTimeout;

        /// <inheritdoc />
        public override string Database
        {
            get
            {
                if (_session is not null) return _session.Info.Database;
                foreach (var key in new[] { "Database", "Initial Catalog" })
                {
                    if (_settings.TryGetValue(key, out var v)) return Convert.ToString(v, Globalization.CultureInfo.InvariantCulture) ?? string.Empty;
                }
                return string.Empty;
            }
        }

        /// <inheritdoc />
        public override string DataSource => _session?.Info.DataSource ?? _settings.Target ?? string.Empty;

        /// <inheritdoc />
        public override string ServerVersion
            => _session?.Info.ServerVersion ?? throw new InvalidOperationException("Invalid operation. The connection is closed.");

        /// <inheritdoc />
        public override ConnectionState State
            => _state == ConnectionState.Open && _session is { IsBroken: true } ? ConnectionState.Broken : _state;

        /// <summary>Provider family of the target: sqlite, postgresql, sqlserver, mysql or oracle (available once open).</summary>
        public string? Provider => _session?.Info.Provider;

        /// <summary>Name and version of the DbProxy server implementation (available once open).</summary>
        public string? ServiceName => _session?.Info.ServerName;

        /// <summary>Protocol capabilities the service agreed to for this connection (available once open).</summary>
        public IReadOnlyCollection<string> ServerCapabilities => (IReadOnlyCollection<string>?)_session?.Info.Capabilities ?? Array.Empty<string>();

        /// <summary>Seconds after which the server ends an unused session (available once open).</summary>
        public int IdleTimeout => _session?.Info.IdleTimeoutSeconds ?? 0;

        /// <inheritdoc />
        protected override DbProviderFactory DbProviderFactory => DbProxyFactory.Instance;

        /// <summary>True once open when the target's driver supports DbBatch and the server implements it.</summary>
        public override bool CanCreateBatch => _session?.Info.Capabilities.Contains(Ops.CapabilityBatch) == true;

        /// <inheritdoc />
        protected override DbBatch CreateDbBatch() => new DbProxyBatch { Connection = this };

        /// <summary>Creates a batch on this connection.</summary>
        public new DbProxyBatch CreateBatch() => new() { Connection = this };

        // ------------------------------------------------------------------ open / close

        /// <inheritdoc />
        public override void Open() => OpenCore(false, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task OpenAsync(CancellationToken cancellationToken) => OpenCore(true, cancellationToken).AsTask();

        private async ValueTask OpenCore(bool async, CancellationToken cancellationToken)
        {
            // Microsoft.Data.Sqlite ignores Open() on an open connection.
            if (_state == ConnectionState.Open && _session?.Info.Provider == ValueConverter.Sqlite) return;
            if (_state != ConnectionState.Closed)
                throw new InvalidOperationException("The connection was not closed. The connection's current state is " + _state + ".");
            var settings = _settings;
            var uri = DbProxyTransport.ValidateServiceUri(settings.Server);
            if (string.IsNullOrWhiteSpace(settings.Target))
                throw new InvalidOperationException("The connection string does not specify the target (Target=name).");
            var transport = new DbProxyTransport(uri);

            var w = new WireWriter(512);
            w.BeginStruct();
            w.FieldString(F.OpenTarget, settings.Target);
            w.FieldString(F.OpenUser, settings.UserID);
            w.FieldString(F.OpenPassword, settings.Password);
            var options = new List<KeyValuePair<string, string>>(settings.PassThroughOptions);
            if (options.Count > 0)
            {
                w.Field(F.OpenOptions);
                w.BeginList(options.Count);
                foreach (var kv in options)
                {
                    w.BeginStruct();
                    w.FieldString(F.KvKey, kv.Key);
                    w.FieldString(F.KvValue, kv.Value);
                    w.EndStruct();
                }
            }
            w.FieldInt32(F.OpenConnectTimeout, settings.ConnectTimeout);
            w.FieldInt32(F.OpenProtocolVersion, Ops.ProtocolMinor);
            w.FieldStringList(F.OpenCapabilities, new[] { Ops.CapabilityBatch, Ops.CapabilityReplay });
            // A resent open with the same nonce gets the same session (no orphan session when a response is lost).
            w.FieldBinary(F.OpenNonce, System.Security.Cryptography.RandomNumberGenerator.GetBytes(16));
            w.FieldString(F.OpenClientName, "DbProxy.Client/" + typeof(DbProxyConnection).Assembly.GetName().Version + (OperatingSystem.IsBrowser() ? " (browser)" : string.Empty));
            w.EndStruct();

            _state = ConnectionState.Connecting;
            try
            {
                var timeout = DbProxySession.HttpTimeout(settings.ConnectTimeout);
                var window = Math.Min(settings.RetryWindow, Math.Max(settings.ConnectTimeout, 1));
                var bytes = async
                    ? await Retry.SendAsync(transport, Ops.Open, w, timeout, window, cancellationToken).ConfigureAwait(false)
                    : Retry.Send(transport, Ops.Open, w, timeout, window, nameof(OpenAsync));
                var response = new WireReader(bytes).ReadStruct();
                if (response.GetList(F.Notices) is { Count: > 0 } notices) RaiseInfoMessage(notices);
                if (response.GetStruct(F.Error) is { } error) throw ErrorMapper.ToException(error, cancellationToken);

                var info = new SessionInfo
                {
                    ServerVersion = response.GetString(F.OpenRServerVersion) ?? string.Empty,
                    Database = response.GetString(F.OpenRDatabase) ?? string.Empty,
                    DataSource = response.GetString(F.OpenRDataSource) ?? settings.Target!,
                    ProtocolVersion = response.GetInt32(F.OpenRProtocolVersion),
                    IdleTimeoutSeconds = response.GetInt32(F.OpenRIdleTimeout),
                    Provider = response.GetString(F.OpenRProvider) ?? string.Empty,
                    ServerName = response.GetString(F.OpenRServerName) ?? string.Empty,
                };
                if (response.GetList(F.OpenRCapabilities) is { } caps)
                {
                    foreach (var c in caps) if (c is string s) info.Capabilities.Add(s);
                }
                if (response.GetStruct(F.OpenRDialect) is { } d)
                {
                    info.QuotePrefix = d.GetString(F.DialectQuotePrefix) ?? info.QuotePrefix;
                    info.QuoteSuffix = d.GetString(F.DialectQuoteSuffix) ?? info.QuoteSuffix;
                    info.ParameterMarker = d.GetString(F.DialectParameterMarker) ?? info.ParameterMarker;
                    info.SupportsNamedParameters = d.GetBool(F.DialectSupportsNamedParameters, true);
                    info.SupportsSavepoints = d.GetBool(F.DialectSupportsSavepoints);
                    info.CanCreateBatch = d.GetBool(F.DialectCanCreateBatch);
                    info.CatalogSeparator = d.GetString(F.DialectCatalogSeparator) ?? info.CatalogSeparator;
                    info.SchemaSeparator = d.GetString(F.DialectSchemaSeparator) ?? info.SchemaSeparator;
                }
                if (response.GetStruct(F.OpenRLimits) is { } l)
                {
                    info.MaxRowsPerFetch = l.GetInt32(F.LimitMaxRowsPerFetch, info.MaxRowsPerFetch);
                    info.MaxBytesPerFetch = l.GetInt32(F.LimitMaxBytesPerFetch, info.MaxBytesPerFetch);
                }
                var id = response.GetBinary(F.OpenRConnectionId) ?? throw new WireFormatException("open response without connection id");
                var token = response.GetBinary(F.OpenRToken) ?? throw new WireFormatException("open response without token");
                _session = new DbProxySession(this, transport, id, token, info);
                BrowserPageLifecycle.Register(_session);
            }
            catch
            {
                _state = ConnectionState.Closed;
                throw;
            }
            _state = ConnectionState.Open;
            _hidePassword = !settings.PersistSecurityInfo;
            var openedBefore = _openedBefore;
            _openedBefore = true;
            if (_session.Info.Provider == ValueConverter.MySql)
            {
                // MySqlConnector reports the Connecting state as well.
                OnStateChange(new StateChangeEventArgs(ConnectionState.Closed, ConnectionState.Connecting));
                OnStateChange(new StateChangeEventArgs(ConnectionState.Connecting, ConnectionState.Open));
            }
            else if (_session.Info.Provider == ValueConverter.Oracle && !openedBefore)
            {
                // ODP.NET reports Connecting->Open for the first Open of a connection object, Closed->Open afterwards.
                OnStateChange(new StateChangeEventArgs(ConnectionState.Connecting, ConnectionState.Open));
            }
            else
            {
                OnStateChange(new StateChangeEventArgs(ConnectionState.Closed, ConnectionState.Open));
            }
        }

        /// <inheritdoc />
        public override void Close() => CloseCore(false).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task CloseAsync() => CloseCore(true).AsTask();

        private async ValueTask CloseCore(bool async)
        {
            if (_state == ConnectionState.Closed) return;
            var session = _session;
            foreach (var reader in _openReaders.ToArray()) reader.MarkClosedByConnection();
            _openReaders.Clear();
            CurrentTransaction?.MarkCompleted();
            CurrentTransaction = null;
            _session = null;
            var previous = State;
            _state = ConnectionState.Closed;
            if (session is not null)
            {
                BrowserPageLifecycle.Unregister(session);
                await session.CloseAsync(async).ConfigureAwait(false);
            }
            OnStateChange(new StateChangeEventArgs(previous == ConnectionState.Broken ? ConnectionState.Open : previous, ConnectionState.Closed));
        }

        /// <inheritdoc />
        protected override void Dispose(bool disposing)
        {
            if (disposing) Close();
            base.Dispose(disposing);
        }

        /// <inheritdoc />
        public override async ValueTask DisposeAsync()
        {
            await CloseAsync().ConfigureAwait(false);
            await base.DisposeAsync().ConfigureAwait(false);
        }

        internal void OnSessionBroken()
        {
            foreach (var reader in _openReaders.ToArray()) reader.MarkClosedByConnection();
            _openReaders.Clear();
            CurrentTransaction?.MarkCompleted();
            CurrentTransaction = null;
        }

        internal DbProxySession GetOpenSession(string operation)
        {
            if (_session is null || _state != ConnectionState.Open)
                throw new InvalidOperationException($"{operation} requires an open and available Connection. The connection's current state is {State}.");
            return _session;
        }

        internal void RegisterReader(DbProxyDataReader reader) => _openReaders.Add(reader);
        internal void UnregisterReader(DbProxyDataReader reader) => _openReaders.Remove(reader);

        internal void RaiseInfoMessage(List<object?> notices)
        {
            var handler = InfoMessage;
            if (handler is null) return;
            var errors = new List<DbProxyError>(notices.Count);
            foreach (var n in notices) if (n is WireStruct s) errors.Add(new DbProxyError(s));
            handler(this, new DbProxyInfoMessageEventArgs(errors));
        }

        // ------------------------------------------------------------------ transactions

        /// <inheritdoc />
        protected override DbTransaction BeginDbTransaction(IsolationLevel isolationLevel)
            => BeginCore(false, isolationLevel, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        protected override async ValueTask<DbTransaction> BeginDbTransactionAsync(IsolationLevel isolationLevel, CancellationToken cancellationToken)
            => await BeginCore(true, isolationLevel, cancellationToken).ConfigureAwait(false);

        /// <summary>Begins a transaction.</summary>
        public new DbProxyTransaction BeginTransaction() => BeginCore(false, IsolationLevel.Unspecified, CancellationToken.None).GetAwaiter().GetResult();

        /// <summary>Begins a transaction with the given isolation level.</summary>
        public new DbProxyTransaction BeginTransaction(IsolationLevel isolationLevel) => BeginCore(false, isolationLevel, CancellationToken.None).GetAwaiter().GetResult();

        private async ValueTask<DbProxyTransaction> BeginCore(bool async, IsolationLevel isolationLevel, CancellationToken cancellationToken)
        {
            var session = GetOpenSession("BeginTransaction");
            var w = session.Begin(64);
            w.FieldInt32(F.BeginIsolationLevel, (int)isolationLevel);
            var r = await session.CallAsync(async, Ops.Begin, w, _settings.CommandTimeout, cancellationToken, "BeginTransactionAsync").ConfigureAwait(false);
            var tx = new DbProxyTransaction(this, r.GetInt32(F.BeginRTransactionId), (IsolationLevel)r.GetInt32(F.BeginRIsolationLevel, (int)isolationLevel),
                r.GetBool(F.BeginRSupportsSavepoints, session.Info.SupportsSavepoints));
            CurrentTransaction = tx;
            return tx;
        }

        // ------------------------------------------------------------------ misc

        /// <inheritdoc />
        public override void ChangeDatabase(string databaseName) => ChangeDatabaseCore(false, databaseName, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task ChangeDatabaseAsync(string databaseName, CancellationToken cancellationToken = default)
            => ChangeDatabaseCore(true, databaseName, cancellationToken).AsTask();

        private async ValueTask ChangeDatabaseCore(bool async, string databaseName, CancellationToken cancellationToken)
        {
            var session = GetOpenSession("ChangeDatabase");
            var w = session.Begin(64);
            w.FieldString(F.Database, databaseName);
            var r = await session.CallAsync(async, Ops.ChangeDatabase, w, _settings.CommandTimeout, cancellationToken, nameof(ChangeDatabaseAsync)).ConfigureAwait(false);
            session.Info.Database = r.GetString(F.Database) ?? databaseName;
        }

        /// <inheritdoc />
        protected override DbCommand CreateDbCommand() => new DbProxyCommand { Connection = this };

        /// <summary>Creates a command associated with this connection.</summary>
        public new DbProxyCommand CreateCommand() => new() { Connection = this };

        /// <inheritdoc />
        public override DataTable GetSchema() => GetSchemaCore(false, null, null, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override DataTable GetSchema(string collectionName) => GetSchemaCore(false, collectionName, null, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override DataTable GetSchema(string collectionName, string?[] restrictionValues)
            => GetSchemaCore(false, collectionName, restrictionValues, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task<DataTable> GetSchemaAsync(CancellationToken cancellationToken = default)
            => GetSchemaCore(true, null, null, cancellationToken).AsTask();

        /// <inheritdoc />
        public override Task<DataTable> GetSchemaAsync(string collectionName, CancellationToken cancellationToken = default)
            => GetSchemaCore(true, collectionName, null, cancellationToken).AsTask();

        /// <inheritdoc />
        public override Task<DataTable> GetSchemaAsync(string collectionName, string?[] restrictionValues, CancellationToken cancellationToken = default)
            => GetSchemaCore(true, collectionName, restrictionValues, cancellationToken).AsTask();

        private async ValueTask<DataTable> GetSchemaCore(bool async, string? collection, string?[]? restrictions, CancellationToken cancellationToken)
        {
            var session = GetOpenSession("GetSchema");
            var w = session.Begin(128);
            w.FieldString(F.GetSchemaCollection, collection);
            if (restrictions is not null)
            {
                w.Field(F.GetSchemaRestrictions);
                w.BeginList(restrictions.Length);
                foreach (var r in restrictions) w.WriteStringOrNull(r);
            }
            var resp = await session.CallAsync(async, Ops.GetSchema, w, _settings.CommandTimeout, cancellationToken, nameof(GetSchemaAsync)).ConfigureAwait(false);
            return resp.GetTable(F.GetSchemaRTable) ?? new DataTable(collection ?? "MetaDataCollections");
        }

        /// <summary>Creates a new connection with the same connection string (including the password).</summary>
        public DbProxyConnection Clone() => new(_connectionString);

        object ICloneable.Clone() => Clone();
    }
}
