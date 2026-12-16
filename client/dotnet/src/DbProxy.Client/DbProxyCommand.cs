// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.ComponentModel;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Diagnostics.CodeAnalysis;
using System.IO;
using System.Threading;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>A command executed by the real driver on the server.</summary>
    public sealed class DbProxyCommand : DbCommand, ICloneable
    {
        private string _commandText = string.Empty;
        private int? _commandTimeout;
        private CommandType _commandType = CommandType.Text;
        private DbProxyConnection? _connection;
        private DbProxyTransaction? _transaction;
        private readonly DbProxyParameterCollection _parameters;
        private bool _prepared;

        public DbProxyCommand()
        {
            _parameters = new DbProxyParameterCollection { Owner = this };
        }

        public DbProxyCommand(string? commandText) : this() => CommandText = commandText;

        public DbProxyCommand(string? commandText, DbProxyConnection? connection) : this()
        {
            CommandText = commandText;
            Connection = connection;
        }

        public DbProxyCommand(string? commandText, DbProxyConnection? connection, DbProxyTransaction? transaction)
            : this(commandText, connection)
        {
            Transaction = transaction;
        }

        /// <summary>Set by DbProxyDataAdapter while filling: the whole result will be read, so start with large blocks.</summary>
        internal bool ReadAllHint { get; set; }

        /// <inheritdoc />
        [AllowNull]
        public override string CommandText
        {
            get => _commandText;
            set => _commandText = value ?? string.Empty;
        }

        /// <inheritdoc />
        public override int CommandTimeout
        {
            get => _commandTimeout ?? _connection?.Settings.CommandTimeout ?? DbProxyConnectionStringBuilder.DefaultCommandTimeout;
            set
            {
                if (value < 0) throw new ArgumentException("Invalid CommandTimeout value " + value + "; the value must be >= 0.", nameof(value));
                _commandTimeout = value;
            }
        }

        /// <inheritdoc />
        public override CommandType CommandType
        {
            get => _commandType;
            set
            {
                if (value is not (CommandType.Text or CommandType.StoredProcedure or CommandType.TableDirect))
                    throw new ArgumentOutOfRangeException(nameof(value), value, "Invalid CommandType value.");
                if (value != CommandType.Text && _connection?.Session?.Info.Provider == ValueConverter.Sqlite)
                    throw new ArgumentException($"The CommandType '{value}' is not supported.");
                _commandType = value;
            }
        }

        /// <inheritdoc />
        [DefaultValue(true)]
        [DesignOnly(true)]
        [Browsable(false)]
        [EditorBrowsable(EditorBrowsableState.Never)]
        public override bool DesignTimeVisible { get; set; } = true;

        /// <inheritdoc />
        public override UpdateRowSource UpdatedRowSource { get; set; } = UpdateRowSource.Both;

        /// <summary>The connection used by this command.</summary>
        public new DbProxyConnection? Connection
        {
            get => _connection;
            set => _connection = value;
        }

        /// <inheritdoc />
        protected override DbConnection? DbConnection
        {
            get => _connection;
            set => _connection = value is null or DbProxyConnection ? (DbProxyConnection?)value
                : throw new ArgumentException("A DbProxyCommand needs a DbProxyConnection.", nameof(value));
        }

        /// <summary>The parameters of the command.</summary>
        public new DbProxyParameterCollection Parameters => _parameters;

        /// <inheritdoc />
        protected override DbParameterCollection DbParameterCollection => _parameters;

        /// <summary>The transaction within which the command executes.</summary>
        public new DbProxyTransaction? Transaction
        {
            get => _transaction is { IsCompleted: true } ? null : _transaction;
            set => _transaction = value;
        }

        /// <inheritdoc />
        protected override DbTransaction? DbTransaction
        {
            get => Transaction;
            set => _transaction = value is null or DbProxyTransaction ? (DbProxyTransaction?)value
                : throw new ArgumentException("A DbProxyCommand needs a DbProxyTransaction.", nameof(value));
        }

        /// <summary>Creates a parameter.</summary>
        public new DbProxyParameter CreateParameter() => new() { CreatorProvider = _connection?.Session?.Info.Provider };

        /// <inheritdoc />
        protected override DbParameter CreateDbParameter() => CreateParameter();

        /// <inheritdoc />
        public override void Prepare()
        {
            var session = GetSession("Prepare");
            if (session.Info.Provider == ValueConverter.SqlServer && _commandType == CommandType.Text)
            {
                // SqlClient validates eagerly what it needs to describe the parameters to the server.
                foreach (var p in _parameters.ToArray())
                {
                    if (p.Direction == ParameterDirection.ReturnValue) continue;
                    if (!p.IsDbTypeSet)
                        throw new InvalidOperationException("SqlCommand.Prepare method requires all parameters to have an explicitly set type.");
                    if (p.Size == 0 && p.DbType is DbType.String or DbType.AnsiString or DbType.Binary or DbType.StringFixedLength or DbType.AnsiStringFixedLength)
                        throw new InvalidOperationException($"SqlCommand.Prepare method requires all variable length parameters to have an explicitly set non-zero Size.");
                }
            }
            _prepared = true;
        }

        /// <inheritdoc />
        public override Task PrepareAsync(CancellationToken cancellationToken = default)
        {
            Prepare();
            return Task.CompletedTask;
        }

        /// <inheritdoc />
        public override void Cancel()
        {
            var session = _connection?.Session;
            if (session is null || !session.IsBusy) return;
            _ = session.SendCancelAsync(1);
        }

        private DbProxySession GetSession(string operation)
        {
            if (_connection is null)
                throw new InvalidOperationException($"{operation}: Connection property has not been initialized.");
            return _connection.GetOpenSession(operation);
        }

        // ------------------------------------------------------------------ execution

        /// <inheritdoc />
        public override int ExecuteNonQuery() => ExecuteNonQueryCore(false, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task<int> ExecuteNonQueryAsync(CancellationToken cancellationToken)
            => ExecuteNonQueryCore(true, cancellationToken).AsTask();

        private async ValueTask<int> ExecuteNonQueryCore(bool async, CancellationToken cancellationToken)
        {
            var session = GetSession(nameof(ExecuteNonQuery));
            var (w, sent) = BuildExecute(session, ExecuteMode.NonQuery, CommandBehavior.Default, 0, 0);
            var r = await session.CallAsync(async, Ops.Execute, w, CommandTimeout, cancellationToken, nameof(ExecuteNonQueryAsync)).ConfigureAwait(false);
            new OutputSink(sent).Apply(r.GetList(F.ExecROutputs));
            return r.GetInt32(F.ExecRRecordsAffected, -1);
        }

        /// <inheritdoc />
        public override object? ExecuteScalar() => ExecuteScalarCore(false, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task<object?> ExecuteScalarAsync(CancellationToken cancellationToken)
            => ExecuteScalarCore(true, cancellationToken).AsTask();

        private async ValueTask<object?> ExecuteScalarCore(bool async, CancellationToken cancellationToken)
        {
            var session = GetSession(nameof(ExecuteScalar));
            var (w, sent) = BuildExecute(session, ExecuteMode.Scalar, CommandBehavior.Default, 0, 0);
            var r = await session.CallAsync(async, Ops.Execute, w, CommandTimeout, cancellationToken, nameof(ExecuteScalarAsync)).ConfigureAwait(false);
            new OutputSink(sent).Apply(r.GetList(F.ExecROutputs));
            if (!r.TryGet(F.ExecRScalar, out var value)) return null;
            return ValueConverter.Materialize(value, session.Info.Provider);
        }

        /// <summary>Executes the command and returns a reader.</summary>
        public new DbProxyDataReader ExecuteReader() => ExecuteReaderCore(false, CommandBehavior.Default, CancellationToken.None).GetAwaiter().GetResult();

        /// <summary>Executes the command and returns a reader.</summary>
        public new DbProxyDataReader ExecuteReader(CommandBehavior behavior) => ExecuteReaderCore(false, behavior, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        protected override DbDataReader ExecuteDbDataReader(CommandBehavior behavior)
            => ExecuteReaderCore(false, behavior, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        protected override async Task<DbDataReader> ExecuteDbDataReaderAsync(CommandBehavior behavior, CancellationToken cancellationToken)
            => await ExecuteReaderCore(true, behavior, cancellationToken).ConfigureAwait(false);

        private async ValueTask<DbProxyDataReader> ExecuteReaderCore(bool async, CommandBehavior behavior, CancellationToken cancellationToken)
        {
            var session = GetSession(nameof(ExecuteReader));
            var sizing = FetchSizing.Create(_connection!.Settings, session.Info, behavior, ReadAllHint);
            var (w, sent) = BuildExecute(session, ExecuteMode.Reader, behavior, sizing.NextRows, sizing.NextBytes);
            var r = await session.CallAsync(async, Ops.Execute, w, CommandTimeout, cancellationToken, nameof(ExecuteReaderAsync)).ConfigureAwait(false);
            sizing.Grow();
            var sink = new OutputSink(sent);
            sink.Apply(r.GetList(F.ExecROutputs));
            var result = r.GetStruct(F.ExecRResult);
            var reader = new DbProxyDataReader(_connection, session, r.GetInt32(F.ExecRReaderId), behavior, sink, CommandTimeout, ReadAllHint,
                sizing, result, r.GetInt32(F.ExecRRecordsAffected, -1));
            _connection.RegisterReader(reader);
            return reader;
        }

        private (WireWriter Writer, DbProxyParameter[] Sent) BuildExecute(DbProxySession session, ExecuteMode mode, CommandBehavior behavior, int maxRows, int maxBytes)
        {
            var parameters = _parameters.ToArray();
            var w = session.Begin(256 + _commandText.Length * 3);
            var tx = Transaction;
            if (tx is not null) w.FieldInt32(F.ExecTransactionId, tx.Id);
            w.FieldString(F.ExecCommandText, _commandText);
            if (_commandType != CommandType.Text) w.FieldInt32(F.ExecCommandType, (int)_commandType);
            w.FieldInt32(F.ExecCommandTimeout, CommandTimeout);
            if (parameters.Length > 0)
            {
                w.Field(F.ExecParameters);
                w.BeginList(parameters.Length);
                foreach (var p in parameters) WriteParameter(w, p);
            }
            w.FieldInt32(F.ExecMode, (int)mode);
            if (mode == ExecuteMode.Reader)
            {
                if (behavior != CommandBehavior.Default) w.FieldInt32(F.ExecBehavior, (int)behavior);
                w.FieldInt32(F.ExecMaxRows, maxRows);
                w.FieldInt32(F.ExecMaxBytes, maxBytes);
            }
            if (_prepared) w.FieldBool(F.ExecPrepare, true);
            return (w, parameters);
        }

        internal static void WriteParameter(WireWriter w, DbProxyParameter p)
        {
            w.BeginStruct();
            w.FieldString(F.ParamName, p.ParameterName);
            if (p.Direction != ParameterDirection.Input) w.FieldInt32(F.ParamDirection, (int)p.Direction);
            if (p.IsDbTypeSet) w.FieldInt32(F.ParamDbType, (int)p.DbType);
            if (p.Size != 0) w.FieldInt32(F.ParamSize, p.Size);
            if (p.Precision != 0) w.FieldInt32(F.ParamPrecision, p.Precision);
            if (p.Scale != 0) w.FieldInt32(F.ParamScale, p.Scale);
            if (p.IsNullable) w.FieldBool(F.ParamIsNullable, true);
            var value = p.Value;
            if (value is not null)
            {
                value = value switch
                {
                    Stream s => ReadAll(s),
                    TextReader t => t.ReadToEnd(),
                    _ => value,
                };
                w.Field(F.ParamValue);
                if (!w.TryWriteValue(value))
                {
                    throw new NotSupportedException(
                        $"The value of parameter '{p.ParameterName}' has type {value.GetType().FullName}, which DbProxy cannot transmit. " +
                        "Supported: primitive types, string, decimal, Guid, byte[], date/time types and one-dimensional arrays of those.");
                }
            }
            w.FieldString(F.ParamDataTypeName, p.DataTypeName);
            w.EndStruct();
        }

        private static byte[] ReadAll(Stream s)
        {
            using var ms = new MemoryStream();
            s.CopyTo(ms);
            return ms.ToArray();
        }

        /// <summary>Creates a copy of the command (parameters are cloned).</summary>
        public DbProxyCommand Clone()
        {
            var c = new DbProxyCommand(_commandText, _connection, _transaction)
            {
                _commandTimeout = _commandTimeout,
                _commandType = _commandType,
                UpdatedRowSource = UpdatedRowSource,
                DesignTimeVisible = DesignTimeVisible,
            };
            _parameters.CloneTo(c._parameters);
            return c;
        }

        object ICloneable.Clone() => Clone();
    }

    /// <summary>Applies output parameter values and batch record counts returned by the server.</summary>
    internal sealed class OutputSink
    {
        private readonly DbProxyParameter[][] _parameters;
        private readonly DbProxyBatchCommand[]? _batchCommands;

        public OutputSink(DbProxyParameter[] parameters) => _parameters = new[] { parameters };

        public OutputSink(DbProxyParameter[][] parameters, DbProxyBatchCommand[] batchCommands)
        {
            _parameters = parameters;
            _batchCommands = batchCommands;
        }

        public void Apply(System.Collections.Generic.List<object?>? outputs)
        {
            if (outputs is null) return;
            foreach (var o in outputs)
            {
                if (o is not WireStruct s) continue;
                var command = s.GetInt32(F.OutCommand, 0);
                var index = s.GetInt32(F.OutIndex, -1);
                if ((uint)command >= (uint)_parameters.Length || (uint)index >= (uint)_parameters[command].Length) continue;
                var value = s.TryGet(F.OutValue, out var v) ? v : null;
                _parameters[command][index].Value = value switch
                {
                    WireValueError e => throw e.ToException(),
                    WireBigDecimal => throw new OverflowException("Conversion overflows."),
                    _ => value,
                };
            }
        }

        public void ApplyCounts(System.Collections.Generic.List<object?>? counts)
        {
            if (counts is null || _batchCommands is null) return;
            for (var i = 0; i < counts.Count && i < _batchCommands.Length; i++)
            {
                if (counts[i] is int n) _batchCommands[i].SetRecordsAffected(n);
            }
        }
    }

    /// <summary>Adaptive block sizing of a reader (PROTOCOL.md 7.1).</summary>
    internal sealed class FetchSizing
    {
        private const int InitialBytes = 256 * 1024;
        private const int MaxBytes = 4 * 1024 * 1024;
        private int _maxRows;
        private int _maxBytes;

        public int NextRows;
        public int NextBytes;

        public static FetchSizing Create(DbProxyConnectionStringBuilder settings, SessionInfo info, CommandBehavior behavior, bool readAll)
        {
            var maxRows = Math.Max(1, Math.Min(settings.MaxFetchSize, info.MaxRowsPerFetch));
            var maxBytes = Math.Max(1024, Math.Min(MaxBytes, info.MaxBytesPerFetch));
            var s = new FetchSizing { _maxRows = maxRows, _maxBytes = maxBytes };
            if ((behavior & CommandBehavior.SingleRow) != 0)
            {
                s.NextRows = 1;
                s.NextBytes = maxBytes;
            }
            else if (readAll)
            {
                s.NextRows = maxRows;
                s.NextBytes = maxBytes;
            }
            else
            {
                s.NextRows = Math.Max(1, Math.Min(settings.FetchSize, maxRows));
                s.NextBytes = Math.Min(InitialBytes, maxBytes);
            }
            return s;
        }

        public void Grow()
        {
            NextRows = (int)Math.Min((long)NextRows * 4, _maxRows);
            NextBytes = (int)Math.Min((long)NextBytes * 4, _maxBytes);
        }

        public void ResetForNextResult(int fetchSize)
        {
            NextRows = Math.Max(1, Math.Min(fetchSize, _maxRows));
            NextBytes = Math.Min(InitialBytes, _maxBytes);
        }
    }
}
