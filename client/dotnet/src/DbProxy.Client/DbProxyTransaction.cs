// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Threading;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>A transaction on the server-side connection.</summary>
    public sealed class DbProxyTransaction : DbTransaction
    {
        private readonly DbProxyConnection _connection;
        private readonly IsolationLevel _isolationLevel;
        private bool _completed;

        private readonly bool _supportsSavepoints;

        internal DbProxyTransaction(DbProxyConnection connection, int id, IsolationLevel isolationLevel, bool supportsSavepoints)
        {
            _connection = connection;
            Id = id;
            _isolationLevel = isolationLevel;
            _supportsSavepoints = supportsSavepoints;
        }

        internal int Id { get; }
        internal bool IsCompleted => _completed;

        /// <summary>The connection, or null once the transaction has completed (Npgsql keeps it, as natively).</summary>
        public new DbProxyConnection? Connection
            => _completed && _connection.Session?.Info.Provider != ValueConverter.PostgreSql ? null : _connection;

        /// <inheritdoc />
        protected override DbConnection? DbConnection => Connection;

        /// <inheritdoc />
        public override IsolationLevel IsolationLevel
        {
            get
            {
                CheckActive();
                return _isolationLevel;
            }
        }

        /// <inheritdoc />
        public override bool SupportsSavepoints => _supportsSavepoints;

        internal void MarkCompleted() => _completed = true;

        private DbProxySession CheckActive()
        {
            if (_completed)
                throw new InvalidOperationException("This transaction has completed; it is no longer usable.");
            return _connection.GetOpenSession("The transaction");
        }

        /// <inheritdoc />
        public override void Commit() => EndCore(false, Ops.Commit, null, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task CommitAsync(CancellationToken cancellationToken = default)
            => EndCore(true, Ops.Commit, null, cancellationToken).AsTask();

        /// <inheritdoc />
        public override void Rollback() => EndCore(false, Ops.Rollback, null, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task RollbackAsync(CancellationToken cancellationToken = default)
            => EndCore(true, Ops.Rollback, null, cancellationToken).AsTask();

        /// <inheritdoc />
        public override void Rollback(string savepointName) => EndCore(false, Ops.Rollback, savepointName, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task RollbackAsync(string savepointName, CancellationToken cancellationToken = default)
            => EndCore(true, Ops.Rollback, savepointName, cancellationToken).AsTask();

        /// <inheritdoc />
        public override void Save(string savepointName) => SavepointCore(false, savepointName, 1, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task SaveAsync(string savepointName, CancellationToken cancellationToken = default)
            => SavepointCore(true, savepointName, 1, cancellationToken).AsTask();

        /// <inheritdoc />
        public override void Release(string savepointName) => SavepointCore(false, savepointName, 2, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task ReleaseAsync(string savepointName, CancellationToken cancellationToken = default)
            => SavepointCore(true, savepointName, 2, cancellationToken).AsTask();

        private async ValueTask EndCore(bool async, string op, string? savepoint, CancellationToken cancellationToken)
        {
            var session = CheckActive();
            var w = session.Begin(64);
            w.FieldInt32(F.TxId, Id);
            if (savepoint is not null) w.FieldString(F.RollbackSavepoint, savepoint);
            try
            {
                await session.CallAsync(async, op, w, _connection.Settings.CommandTimeout, cancellationToken,
                    op == Ops.Commit ? nameof(CommitAsync) : nameof(RollbackAsync)).ConfigureAwait(false);
            }
            finally
            {
                // A failed COMMIT still ends the transaction on the server (the driver rolls back), as natively.
                if (savepoint is null) Complete();
            }
        }

        private async ValueTask SavepointCore(bool async, string name, int action, CancellationToken cancellationToken)
        {
            var session = CheckActive();
            var w = session.Begin(64);
            w.FieldInt32(F.TxId, Id);
            w.FieldString(F.SavepointName, name);
            w.FieldInt32(F.SavepointAction, action);
            await session.CallAsync(async, Ops.Savepoint, w, _connection.Settings.CommandTimeout, cancellationToken,
                action == 1 ? nameof(SaveAsync) : nameof(ReleaseAsync)).ConfigureAwait(false);
        }

        private void Complete()
        {
            _completed = true;
            if (ReferenceEquals(_connection.CurrentTransaction, this)) _connection.CurrentTransaction = null;
        }

        /// <inheritdoc />
        protected override void Dispose(bool disposing)
        {
            if (disposing && !_completed && _connection.State == ConnectionState.Open)
            {
                try { Rollback(); }
                catch (DbProxyException) { Complete(); }
                catch (PlatformNotSupportedException) { _ = RollbackAsync(); }
            }
            base.Dispose(disposing);
        }

        /// <inheritdoc />
        public override async ValueTask DisposeAsync()
        {
            if (!_completed && _connection.State == ConnectionState.Open)
            {
                try { await RollbackAsync().ConfigureAwait(false); }
                catch (DbProxyException) { Complete(); }
            }
            await base.DisposeAsync().ConfigureAwait(false);
        }
    }
}
