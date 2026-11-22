// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections;
using System.Collections.Generic;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Diagnostics.CodeAnalysis;
using System.Threading;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>
    /// A DbBatch executed as one request by the target's driver (SqlClient, Npgsql, MySqlConnector support batches;
    /// Microsoft.Data.Sqlite does not). Available when <see cref="DbProxyConnection.CanCreateBatch"/> is true.
    /// </summary>
    public sealed class DbProxyBatch : DbBatch
    {
        private readonly DbProxyBatchCommandCollection _commands = new();
        private DbProxyConnection? _connection;
        private DbProxyTransaction? _transaction;
        private int? _timeout;
        private bool _prepared;

        public new DbProxyBatchCommandCollection BatchCommands => _commands;
        protected override DbBatchCommandCollection DbBatchCommands => _commands;

        public override int Timeout
        {
            get => _timeout ?? _connection?.Settings.CommandTimeout ?? DbProxyConnectionStringBuilder.DefaultCommandTimeout;
            set
            {
                if (value < 0) throw new ArgumentException("Invalid Timeout value " + value + "; the value must be >= 0.", nameof(value));
                _timeout = value;
            }
        }

        public new DbProxyConnection? Connection
        {
            get => _connection;
            set => _connection = value;
        }

        protected override DbConnection? DbConnection
        {
            get => _connection;
            set => _connection = value is null or DbProxyConnection ? (DbProxyConnection?)value
                : throw new ArgumentException("A DbProxyBatch needs a DbProxyConnection.", nameof(value));
        }

        public new DbProxyTransaction? Transaction
        {
            get => _transaction is { IsCompleted: true } ? null : _transaction;
            set => _transaction = value;
        }

        protected override DbTransaction? DbTransaction
        {
            get => Transaction;
            set => _transaction = value is null or DbProxyTransaction ? (DbProxyTransaction?)value
                : throw new ArgumentException("A DbProxyBatch needs a DbProxyTransaction.", nameof(value));
        }

        protected override DbBatchCommand CreateDbBatchCommand() => new DbProxyBatchCommand();

        public override void Prepare()
        {
            GetSession(nameof(Prepare));
            _prepared = true;
        }

        public override Task PrepareAsync(CancellationToken cancellationToken = default)
        {
            Prepare();
            return Task.CompletedTask;
        }

        public override void Cancel()
        {
            var session = _connection?.Session;
            if (session is { IsBusy: true }) _ = session.SendCancelAsync(1);
        }

        private DbProxySession GetSession(string operation)
        {
            if (_connection is null) throw new InvalidOperationException($"{operation}: Connection property has not been initialized.");
            var session = _connection.GetOpenSession(operation);
            if (!_connection.CanCreateBatch)
                throw new NotSupportedException("The database driver behind this DbProxy target does not support DbBatch.");
            if (_commands.Count == 0) throw new InvalidOperationException($"{operation}: the batch has no commands.");
            return session;
        }

        private (WireWriter Writer, OutputSink Outputs) Build(DbProxySession session, ExecuteMode mode, CommandBehavior behavior, int maxRows, int maxBytes)
        {
            var commands = _commands.ToArray();
            var parameters = new DbProxyParameter[commands.Length][];
            var w = session.Begin(512);
            if (Transaction is { } tx) w.FieldInt32(F.ExecTransactionId, tx.Id);
            w.FieldInt32(F.ExecCommandTimeout, Timeout);
            w.Field(F.ExecBatchCommands);
            w.BeginList(commands.Length);
            for (var i = 0; i < commands.Length; i++)
            {
                var c = commands[i];
                parameters[i] = c.Parameters.ToArray();
                w.BeginStruct();
                w.FieldString(F.BatchText, c.CommandText);
                if (c.CommandType != CommandType.Text) w.FieldInt32(F.BatchType, (int)c.CommandType);
                if (parameters[i].Length > 0)
                {
                    w.Field(F.BatchParameters);
                    w.BeginList(parameters[i].Length);
                    foreach (var p in parameters[i]) DbProxyCommand.WriteParameter(w, p);
                }
                w.EndStruct();
            }
            w.FieldInt32(F.ExecMode, (int)mode);
            if (mode == ExecuteMode.Reader)
            {
                if (behavior != CommandBehavior.Default) w.FieldInt32(F.ExecBehavior, (int)behavior);
                w.FieldInt32(F.ExecMaxRows, maxRows);
                w.FieldInt32(F.ExecMaxBytes, maxBytes);
            }
            if (_prepared) w.FieldBool(F.ExecPrepare, true);
            return (w, new OutputSink(parameters, commands));
        }

        public override int ExecuteNonQuery() => NonQueryCore(false, CancellationToken.None).GetAwaiter().GetResult();
        public override Task<int> ExecuteNonQueryAsync(CancellationToken cancellationToken = default) => NonQueryCore(true, cancellationToken).AsTask();

        private async ValueTask<int> NonQueryCore(bool async, CancellationToken cancellationToken)
        {
            var session = GetSession(nameof(ExecuteNonQuery));
            var (w, outputs) = Build(session, ExecuteMode.NonQuery, CommandBehavior.Default, 0, 0);
            var r = await session.CallAsync(async, Ops.ExecuteBatch, w, Timeout, cancellationToken, nameof(ExecuteNonQueryAsync),
                e => outputs.ApplyCounts(e.GetList(F.ExecRBatchRecordsAffected))).ConfigureAwait(false);
            outputs.Apply(r.GetList(F.ExecROutputs));
            outputs.ApplyCounts(r.GetList(F.ExecRBatchRecordsAffected));
            return r.GetInt32(F.ExecRRecordsAffected, -1);
        }

        public override object? ExecuteScalar() => ScalarCore(false, CancellationToken.None).GetAwaiter().GetResult();
        public override Task<object?> ExecuteScalarAsync(CancellationToken cancellationToken = default) => ScalarCore(true, cancellationToken).AsTask();

        private async ValueTask<object?> ScalarCore(bool async, CancellationToken cancellationToken)
        {
            var session = GetSession(nameof(ExecuteScalar));
            var (w, outputs) = Build(session, ExecuteMode.Scalar, CommandBehavior.Default, 0, 0);
            var r = await session.CallAsync(async, Ops.ExecuteBatch, w, Timeout, cancellationToken, nameof(ExecuteScalarAsync),
                e => outputs.ApplyCounts(e.GetList(F.ExecRBatchRecordsAffected))).ConfigureAwait(false);
            outputs.Apply(r.GetList(F.ExecROutputs));
            outputs.ApplyCounts(r.GetList(F.ExecRBatchRecordsAffected));
            return r.TryGet(F.ExecRScalar, out var value) ? ValueConverter.Materialize(value, session.Info.Provider) : null;
        }

        public new DbProxyDataReader ExecuteReader(CommandBehavior behavior = CommandBehavior.Default)
            => ReaderCore(false, behavior, CancellationToken.None).GetAwaiter().GetResult();

        protected override DbDataReader ExecuteDbDataReader(CommandBehavior behavior) => ReaderCore(false, behavior, CancellationToken.None).GetAwaiter().GetResult();

        protected override async Task<DbDataReader> ExecuteDbDataReaderAsync(CommandBehavior behavior, CancellationToken cancellationToken)
            => await ReaderCore(true, behavior, cancellationToken).ConfigureAwait(false);

        private async ValueTask<DbProxyDataReader> ReaderCore(bool async, CommandBehavior behavior, CancellationToken cancellationToken)
        {
            var session = GetSession(nameof(ExecuteReader));
            var sizing = FetchSizing.Create(_connection!.Settings, session.Info, behavior, readAll: false);
            var (w, outputs) = Build(session, ExecuteMode.Reader, behavior, sizing.NextRows, sizing.NextBytes);
            var r = await session.CallAsync(async, Ops.ExecuteBatch, w, Timeout, cancellationToken, nameof(ExecuteReaderAsync),
                e => outputs.ApplyCounts(e.GetList(F.ExecRBatchRecordsAffected))).ConfigureAwait(false);
            sizing.Grow();
            outputs.Apply(r.GetList(F.ExecROutputs));
            var reader = new DbProxyDataReader(_connection, session, r.GetInt32(F.ExecRReaderId), behavior, outputs, Timeout, false, sizing,
                r.GetStruct(F.ExecRResult), r.GetInt32(F.ExecRRecordsAffected, -1));
            _connection.RegisterReader(reader);
            return reader;
        }
    }

    /// <summary>One command of a <see cref="DbProxyBatch"/>.</summary>
    public sealed class DbProxyBatchCommand : DbBatchCommand
    {
        private string _commandText = string.Empty;
        private readonly DbProxyParameterCollection _parameters = new();
        private int _recordsAffected = -1;

        public DbProxyBatchCommand() { }

        public DbProxyBatchCommand(string commandText) => _commandText = commandText;

        [AllowNull]
        public override string CommandText
        {
            get => _commandText;
            set => _commandText = value ?? string.Empty;
        }

        public override CommandType CommandType { get; set; } = CommandType.Text;

        /// <summary>Rows affected by this command, known once the batch has executed (or its reader is closed).</summary>
        public override int RecordsAffected => _recordsAffected;

        internal void SetRecordsAffected(int value) => _recordsAffected = value;

        public new DbProxyParameterCollection Parameters => _parameters;
        protected override DbParameterCollection DbParameterCollection => _parameters;

        public override bool CanCreateParameter => true;
        public override DbParameter CreateParameter() => new DbProxyParameter();
    }

    /// <summary>The commands of a <see cref="DbProxyBatch"/>.</summary>
    public sealed class DbProxyBatchCommandCollection : DbBatchCommandCollection, IList<DbProxyBatchCommand>
    {
        private readonly List<DbProxyBatchCommand> _items = new();

        public override int Count => _items.Count;
        public override bool IsReadOnly => false;

        private static DbProxyBatchCommand Cast(DbBatchCommand item)
            => item as DbProxyBatchCommand ?? throw new InvalidCastException("A DbProxyBatch accepts DbProxyBatchCommand objects only.");

        public new DbProxyBatchCommand this[int index]
        {
            get => _items[index];
            set => _items[index] = value;
        }

        public override void Add(DbBatchCommand item) => _items.Add(Cast(item));
        public void Add(DbProxyBatchCommand item) => _items.Add(item);
        public override void Clear() => _items.Clear();
        public override bool Contains(DbBatchCommand item) => item is DbProxyBatchCommand c && _items.Contains(c);
        public bool Contains(DbProxyBatchCommand item) => _items.Contains(item);
        public override void CopyTo(DbBatchCommand[] array, int arrayIndex)
        {
            for (var i = 0; i < _items.Count; i++) array[arrayIndex + i] = _items[i];
        }
        public void CopyTo(DbProxyBatchCommand[] array, int arrayIndex) => _items.CopyTo(array, arrayIndex);
        public override IEnumerator<DbBatchCommand> GetEnumerator() => _items.GetEnumerator();
        IEnumerator<DbProxyBatchCommand> IEnumerable<DbProxyBatchCommand>.GetEnumerator() => _items.GetEnumerator();
        public override int IndexOf(DbBatchCommand item) => item is DbProxyBatchCommand c ? _items.IndexOf(c) : -1;
        public int IndexOf(DbProxyBatchCommand item) => _items.IndexOf(item);
        public override void Insert(int index, DbBatchCommand item) => _items.Insert(index, Cast(item));
        public void Insert(int index, DbProxyBatchCommand item) => _items.Insert(index, item);
        public override bool Remove(DbBatchCommand item) => item is DbProxyBatchCommand c && _items.Remove(c);
        public bool Remove(DbProxyBatchCommand item) => _items.Remove(item);
        public override void RemoveAt(int index) => _items.RemoveAt(index);
        protected override DbBatchCommand GetBatchCommand(int index) => _items[index];
        protected override void SetBatchCommand(int index, DbBatchCommand batchCommand) => _items[index] = Cast(batchCommand);

        internal DbProxyBatchCommand[] ToArray() => _items.ToArray();
    }
}
