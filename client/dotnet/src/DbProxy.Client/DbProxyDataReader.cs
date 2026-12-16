// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Buffers.Binary;
using System.Collections;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Diagnostics.CodeAnalysis;
using System.IO;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>
    /// Reads the results of a command. The real data reader stays open on the server; rows arrive in
    /// blocks whose size adapts as reading continues (PROTOCOL.md 7).
    /// </summary>
    public sealed class DbProxyDataReader : DbDataReader, IDbColumnSchemaGenerator
    {
        private static readonly UTF8Encoding s_utf8 = new(false, false);

        private readonly OutputSink _outputs;
        private readonly int _timeout;
        private readonly bool _readAll;
        private readonly DbProxyConnection _connection;
        private readonly DbProxySession _session;
        private readonly int _readerId;
        private readonly CommandBehavior _behavior;
        private readonly FetchSizing _sizing;
        private readonly string _provider;

        private ResultInfo? _result;
        private RowBlock _block = RowBlock.Empty;
        private WireReader? _cellReader;
        private RowBlock? _cellReaderBlock;
        private int _row = -1;
        private bool _onRow;
        private bool _endOfResult;
        private bool _closed;

        /// <summary>ODP.NET keeps reporting the field count of the last result set after NextResult returned false.</summary>
        private int _fieldCountAfterEnd;
        private bool _serverClosed;
        private int _recordsAffected;
        private WireStruct? _pendingError;
        private readonly bool _prefetchEnabled;
        private Task<WireStruct>? _prefetch;
        private int _fetchedBlocks;

        // Sequential-access state of the current row (enforced as Npgsql and SqlClient enforce it).
        private int _seqColumn = -1;
        private bool _seqValueRead;
        private bool _seqLengthQueried;
        private long _seqNextOffset;

        private enum Access { None, Value, Null, Chunk }

        internal DbProxyDataReader(DbProxyConnection connection, DbProxySession session, int readerId, CommandBehavior behavior,
            OutputSink outputs, int timeout, bool readAll, FetchSizing sizing, WireStruct? firstResult, int recordsAffected)
        {
            _connection = connection;
            _session = session;
            _readerId = readerId;
            _behavior = behavior;
            _outputs = outputs;
            _timeout = timeout;
            _readAll = readAll;
            _sizing = sizing;
            _provider = session.Info.Provider;
            _recordsAffected = recordsAffected;
            _prefetchEnabled = connection.Settings.Prefetch && (behavior & CommandBehavior.SingleRow) == 0;
            if (firstResult is not null) SetResult(firstResult);
        }

        private sealed class ResultInfo
        {
            public string[] Names = Array.Empty<string>();
            public string[] DataTypeNames = Array.Empty<string>();
            public Type[] FieldTypes = Array.Empty<Type>();
            public bool[] Dynamic = Array.Empty<bool>();
            public bool[] DataTypeFromValue = Array.Empty<bool>();
            public string?[] FieldTypeErrors = Array.Empty<string?>();
            public int[] Precisions = Array.Empty<int>();
            public int[] Scales = Array.Empty<int>();
            public Type?[] LastSeenTypes = Array.Empty<Type?>();
            public bool HasRows;
            public int VisibleFieldCount;
            public DataTable? SchemaTable;
            public bool SchemaTableLoaded;
            public ReadOnlyCollection<DbColumn>? ColumnSchema;
            public Dictionary<string, int>? OrdinalsExact;
            public Dictionary<string, int>? OrdinalsIgnoreCase;
        }

        private void SetResult(WireStruct rs)
        {
            var info = new ResultInfo();
            if (rs.GetList(F.RsFields) is { } fields)
            {
                var n = fields.Count;
                info.Names = new string[n];
                info.DataTypeNames = new string[n];
                info.FieldTypes = new Type[n];
                info.Dynamic = new bool[n];
                info.DataTypeFromValue = new bool[n];
                info.FieldTypeErrors = new string?[n];
                info.Precisions = new int[n];
                info.Scales = new int[n];
                info.LastSeenTypes = new Type?[n];
                for (var i = 0; i < n; i++)
                {
                    var f = (WireStruct)fields[i]!;
                    info.Names[i] = f.GetString(F.FieldName) ?? string.Empty;
                    info.DataTypeNames[i] = f.GetString(F.FieldDataTypeName) ?? string.Empty;
                    info.FieldTypes[i] = ClrTypeMap.FindOrObject(f.GetString(F.FieldType));
                    info.Dynamic[i] = f.GetBool(F.FieldDynamicType);
                    info.FieldTypeErrors[i] = f.GetString(F.FieldTypeError);
                    info.Precisions[i] = f.GetInt32(F.FieldPrecision, -1);
                    info.Scales[i] = f.GetInt32(F.FieldScale, -1);
                    info.DataTypeFromValue[i] = f.GetBool(F.FieldDataTypeFromValue);
                }
            }
            info.HasRows = rs.GetBool(F.RsHasRows);
            info.VisibleFieldCount = rs.GetInt32(F.RsVisibleFieldCount, info.Names.Length);
            if (rs.TryGet(F.RsSchemaTable, out var st))
            {
                info.SchemaTable = st as DataTable;
                info.SchemaTableLoaded = true;
                if (info.SchemaTable is not null) FixSchemaTableTypes(info.SchemaTable, info);
            }
            if (rs.TryGet(F.RsRecordsAffected, out var ra) && ra is int rai) _recordsAffected = rai;
            _result = info;
            _fetchedBlocks = 0;
            _block = rs.GetRowBlock(F.RsRows) ?? RowBlock.Empty;
            _endOfResult = rs.GetBool(F.RsEndOfResult, true);
            _pendingError = rs.GetStruct(F.RsPendingError);
            _row = -1;
            _onRow = false;
        }

        // ------------------------------------------------------------------ navigation

        /// <inheritdoc />
        public override bool Read() => ReadCore(false, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task<bool> ReadAsync(CancellationToken cancellationToken) => ReadCore(true, cancellationToken).AsTask();

        private async ValueTask<bool> ReadCore(bool async, CancellationToken cancellationToken)
        {
            if (_closed) throw new InvalidOperationException("Invalid attempt to call Read when reader is closed.");
            if (_result is null) return false;
            while (true)
            {
                if (_row + 1 < _block.Rows)
                {
                    _row++;
                    _onRow = true;
                    _seqColumn = -1;
                    // The next block is requested while the application reads this one: from the middle of the first
                    // block (an application that reads a few rows costs no extra block), from the first row of later
                    // blocks (the application reads on, so the whole block's processing time hides the round trip).
                    if (_prefetchEnabled && _prefetch is null && !_endOfResult && (_fetchedBlocks > 0 || _row >= _block.Rows / 2)
                        && (async || !OperatingSystem.IsBrowser()))
                        StartPrefetch();
                    return true;
                }
                if (_endOfResult)
                {
                    _row = _block.Rows;
                    _onRow = false;
                    if (_pendingError is { } error)
                    {
                        // The server hit this error while reading ahead; it belongs to this Read() call.
                        _pendingError = null;
                        // ODP.NET: fetching again from a cursor that failed is ORA-01002.
                        if (_provider == ValueConverter.Oracle) _pendingError = OracleClientErrors.FetchOutOfSequence();
                        throw ErrorMapper.ToException(error, cancellationToken);
                    }
                    return false;
                }
                WireStruct r;
                if (_prefetch is { } pending)
                {
                    _prefetch = null;
                    r = await CompletePrefetchAsync(pending, async, cancellationToken, nameof(ReadAsync)).ConfigureAwait(false);
                }
                else
                {
                    var w = _session.Begin(64);
                    w.FieldInt32(F.ReaderId, _readerId);
                    w.FieldInt32(F.FetchMaxRows, _sizing.NextRows);
                    w.FieldInt32(F.FetchMaxBytes, _sizing.NextBytes);
                    r = await _session.CallAsync(async, Ops.Fetch, w, _timeout, cancellationToken, nameof(ReadAsync)).ConfigureAwait(false);
                    _sizing.Grow();
                }
                _fetchedBlocks++;
                _block = r.GetRowBlock(F.FetchRRows) ?? RowBlock.Empty;
                _endOfResult = r.GetBool(F.FetchREndOfResult, true);
                _pendingError = r.GetStruct(F.FetchRPendingError);
                _row = -1;
            }
        }

        private void StartPrefetch()
        {
            var w = _session.Begin(64);
            w.FieldInt32(F.ReaderId, _readerId);
            w.FieldInt32(F.FetchMaxRows, _sizing.NextRows);
            w.FieldInt32(F.FetchMaxBytes, _sizing.NextBytes);
            _sizing.Grow();
            var task = _session.CallAsync(true, Ops.Fetch, w, _timeout, CancellationToken.None, nameof(ReadAsync)).AsTask();
            // A prefetch that is never consumed (reader closed early) must not leave an unobserved exception.
            task.ContinueWith(static t => _ = t.Exception, CancellationToken.None,
                TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);
            _prefetch = task;
        }

        /// <summary>Waits for a prefetched block as the fetch it replaces would have been waited for.</summary>
        private async ValueTask<WireStruct> CompletePrefetchAsync(Task<WireStruct> pending, bool async, CancellationToken cancellationToken,
            string asyncAlternative)
        {
            if (!pending.IsCompleted)
            {
                if (!async)
                {
                    WaitSynchronously(pending, asyncAlternative);
                }
                else
                {
                    // Cancelling the wait cancels the fetch on the service, as for a fetch sent now.
                    using var registration = cancellationToken.CanBeCanceled
                        ? cancellationToken.Register(static state => _ = ((DbProxySession)state!).SendCancelAsync(2), _session)
                        : default;
                    try
                    {
                        await ((Task)pending).ConfigureAwait(false);
                    }
                    catch
                    {
                        // observed below
                    }
                }
            }
            try
            {
                return pending.GetAwaiter().GetResult();
            }
            catch (OperationCanceledException ex) when (cancellationToken.IsCancellationRequested)
            {
                throw new OperationCanceledException(ex.Message, ex, cancellationToken);
            }
        }

        private static void WaitSynchronously(Task pending, string asyncAlternative)
        {
            if (!OperatingSystem.IsBrowser())
            {
                ((IAsyncResult)pending).AsyncWaitHandle.WaitOne();
                return;
            }
            if (DbProxyPlatform.SyncHost is { CanBlock: true } host)
            {
                host.RunSynchronously(async () => { try { await pending.ConfigureAwait(false); } catch { } });
                if (pending.IsCompleted) return;
            }
            throw new PlatformNotSupportedException(
                $"A block of rows requested asynchronously is still on its way; this browser host cannot wait for it synchronously. Use {asyncAlternative} instead.");
        }

        /// <summary>Waits for an unconsumed prefetch (the result it belongs to is being left) and returns its pending error, if any.</summary>
        private async ValueTask<Exception?> AbandonPrefetchAsync(bool async, bool wait, string asyncAlternative)
        {
            if (_prefetch is not { } pending) return null;
            _prefetch = null;
            if (!wait && !pending.IsCompleted) return null;
            try
            {
                var r = await CompletePrefetchAsync(pending, async, CancellationToken.None, asyncAlternative).ConfigureAwait(false);
                return r.GetStruct(F.FetchRPendingError) is { } error ? ErrorMapper.ToException(error, CancellationToken.None) : null;
            }
            catch (DbProxyException ex) when (ex.Kind is "transport" or ErrorKinds.Session)
            {
                return null; // the session is broken; the next call reports it
            }
            catch (Exception ex)
            {
                return ex;
            }
        }

        /// <inheritdoc />
        public override bool NextResult() => NextResultCore(false, CancellationToken.None).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task<bool> NextResultAsync(CancellationToken cancellationToken) => NextResultCore(true, cancellationToken).AsTask();

        private async ValueTask<bool> NextResultCore(bool async, CancellationToken cancellationToken)
        {
            if (_closed) throw new InvalidOperationException("Invalid attempt to call NextResult when reader is closed.");
            if (_serverClosed) return false;
            // Rows the application skips may contain an error the service already met while reading ahead (in the
            // block held here, or in a block requested ahead). The drivers that read the skipped rows in NextResult
            // (all but Microsoft.Data.Sqlite, which steps to the next statement without evaluating them) report it
            // there, and the result is then over.
            var skippedRowsAreRead = _provider != "sqlite";
            var skippedError = _pendingError is { } held ? ErrorMapper.ToException(held, cancellationToken) : null;
            if (await AbandonPrefetchAsync(async, wait: true, nameof(NextResultAsync)).ConfigureAwait(false) is { } prefetchError)
                skippedError ??= prefetchError;
            if (skippedError is not null && skippedRowsAreRead)
            {
                EndCurrentResult();
                throw skippedError;
            }
            _sizing.ResetForNextResult(_connection.Settings.FetchSize);
            if (_readAll) _sizing.Grow();
            var w = _session.Begin(64);
            w.FieldInt32(F.ReaderId, _readerId);
            w.FieldInt32(F.FetchMaxRows, _sizing.NextRows);
            w.FieldInt32(F.FetchMaxBytes, _sizing.NextBytes);
            WireStruct r;
            try
            {
                r = await _session.CallAsync(async, Ops.NextResult, w, _timeout, cancellationToken, nameof(NextResultAsync)).ConfigureAwait(false);
            }
            catch
            {
                // As with the drivers: after a failed NextResult the rows of the result that was left are gone.
                EndCurrentResult();
                throw;
            }
            _sizing.Grow();
            if (r.GetBool(F.NextRHasResult) && r.GetStruct(F.NextRResult) is { } rs)
            {
                SetResult(rs);
                return true;
            }
            _serverClosed = true;
            if (_provider == ValueConverter.Oracle) _fieldCountAfterEnd = _result?.Names.Length ?? 0;
            _result = null;
            _block = RowBlock.Empty;
            _onRow = false;
            _recordsAffected = r.GetInt32(F.NextRRecordsAffected, _recordsAffected);
            _outputs.Apply(r.GetList(F.NextROutputs));
            _outputs.ApplyCounts(r.GetList(F.NextRBatchRecordsAffected));
            return false;
        }

        private void EndCurrentResult()
        {
            _block = RowBlock.Empty;
            _row = -1;
            _onRow = false;
            _endOfResult = true;
            _pendingError = null;
        }

        /// <inheritdoc />
        public override void Close() => CloseCore(false).GetAwaiter().GetResult();

        /// <inheritdoc />
        public override Task CloseAsync() => CloseCore(true).AsTask();

        private async ValueTask CloseCore(bool async)
        {
            if (_closed) return;
            _closed = true;
            _onRow = false;
            _connection.UnregisterReader(this);
            // Npgsql reads the unread rows on Close and throws an error found there; the service may already have met
            // it while reading ahead (in the block held here or in a block requested ahead), so it is reported here.
            // The other reference drivers close without reporting it.
            var reportsUnreadErrors = _provider == "postgresql";
            Exception? unreadError = reportsUnreadErrors && _pendingError is { } held ? ErrorMapper.ToException(held, CancellationToken.None) : null;
            _pendingError = null;
            try
            {
                // An unconsumed block requested ahead is discarded. In a browser a synchronous Close cannot wait for it;
                // it need not: the service answers whichever of the two requests comes second consistently.
                var prefetchError = await AbandonPrefetchAsync(async, wait: async || !OperatingSystem.IsBrowser(), nameof(CloseAsync)).ConfigureAwait(false);
                if (reportsUnreadErrors) unreadError ??= prefetchError;
                if (!_serverClosed && !_session.IsBroken)
                {
                    _serverClosed = true;
                    var w = _session.Begin(64);
                    w.FieldInt32(F.ReaderId, _readerId);
                    var r = await _session.CallAsync(async, Ops.CloseReader, w, _timeout, CancellationToken.None, nameof(CloseAsync)).ConfigureAwait(false);
                    _recordsAffected = r.GetInt32(F.CloseRRecordsAffected, _recordsAffected);
                    _outputs.Apply(r.GetList(F.CloseROutputs));
                    _outputs.ApplyCounts(r.GetList(F.CloseRBatchRecordsAffected));
                }
            }
            finally
            {
                if ((_behavior & CommandBehavior.CloseConnection) != 0)
                {
                    if (async) await _connection.CloseAsync().ConfigureAwait(false);
                    else _connection.Close();
                }
            }
            if (unreadError is not null) throw unreadError;
        }

        internal void MarkClosedByConnection()
        {
            _prefetch = null;
            _closed = true;
            _serverClosed = true;
            _onRow = false;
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

        // ------------------------------------------------------------------ metadata

        /// <inheritdoc />
        public override int Depth => 0;

        /// <inheritdoc />
        public override bool IsClosed => _closed;

        /// <inheritdoc />
        public override int RecordsAffected => _recordsAffected;

        /// <inheritdoc />
        public override bool HasRows
        {
            get
            {
                if (_closed) throw new InvalidOperationException("Invalid attempt to call HasRows when reader is closed.");
                return _result?.HasRows ?? false;
            }
        }

        /// <inheritdoc />
        public override int FieldCount
        {
            get
            {
                if (_closed) throw new InvalidOperationException("Invalid attempt to call FieldCount when reader is closed.");
                return _result?.Names.Length ?? _fieldCountAfterEnd;
            }
        }

        /// <inheritdoc />
        public override int VisibleFieldCount
        {
            get
            {
                if (_closed) throw new InvalidOperationException("Invalid attempt to call VisibleFieldCount when reader is closed.");
                return _result?.VisibleFieldCount ?? 0;
            }
        }

        private ResultInfo Result
            => _closed ? throw new InvalidOperationException("Invalid attempt to read when the reader is closed.")
                : _result ?? throw new InvalidOperationException("No result set is available.");

        private void CheckOrdinal(ResultInfo info, int ordinal)
        {
            if ((uint)ordinal >= (uint)info.Names.Length)
                throw new IndexOutOfRangeException($"Index {ordinal} is out of range; the result has {info.Names.Length} columns.");
        }

        /// <inheritdoc />
        public override string GetName(int ordinal)
        {
            var info = Result;
            CheckOrdinal(info, ordinal);
            return info.Names[ordinal];
        }

        /// <inheritdoc />
        public override int GetOrdinal(string name)
        {
            ArgumentNullException.ThrowIfNull(name);
            var info = Result;
            if (info.OrdinalsExact is null)
            {
                info.OrdinalsExact = new Dictionary<string, int>(StringComparer.Ordinal);
                info.OrdinalsIgnoreCase = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
                for (var i = 0; i < info.Names.Length; i++)
                {
                    info.OrdinalsExact.TryAdd(info.Names[i], i);
                    info.OrdinalsIgnoreCase.TryAdd(info.Names[i], i);
                }
            }
            if (info.OrdinalsExact.TryGetValue(name, out var o)) return o;
            if (info.OrdinalsIgnoreCase!.TryGetValue(name, out o)) return o;
            if (_provider == ValueConverter.Sqlite)
                throw new ArgumentOutOfRangeException(nameof(name), name, $"No column with the specified name '{name}' was found.");
            throw new IndexOutOfRangeException(name);
        }

        /// <inheritdoc />
        public override string GetDataTypeName(int ordinal)
        {
            var info = Result;
            CheckOrdinal(info, ordinal);
            if (info.DataTypeFromValue[ordinal])
            {
                // Microsoft.Data.Sqlite: without a declared type the name is the current value's storage class.
                if (_onRow)
                {
                    return _block.TagAt(_row, ordinal) switch
                    {
                        WireTag.Int64 => "INTEGER",
                        WireTag.Double => "REAL",
                        WireTag.String => "TEXT",
                        _ => "BLOB",
                    };
                }
                if (_row >= 0) return "BLOB"; // past the last row
            }
            return info.DataTypeNames[ordinal];
        }

        /// <inheritdoc />
        [return: DynamicallyAccessedMembers(DynamicallyAccessedMemberTypes.PublicFields | DynamicallyAccessedMemberTypes.PublicProperties)]
        [UnconditionalSuppressMessage("Trimming", "IL2063", Justification = "Field types come from ClrTypeMap, which holds only statically referenced BCL types.")]
        [UnconditionalSuppressMessage("Trimming", "IL2073", Justification = "As above.")]
        public override Type GetFieldType(int ordinal)
        {
            var info = Result;
            CheckOrdinal(info, ordinal);
            if (info.FieldTypeErrors[ordinal] is { } error) throw new InvalidCastException(error);
            if (info.Dynamic[ordinal] && _onRow)
            {
                // Microsoft.Data.Sqlite: the type of the current value; for NULL the type last reported for the column.
                var tag = _block.TagAt(_row, ordinal);
                if (tag != WireTag.Null && ClrTypeMap.ForTag(tag) is { } t)
                {
                    info.LastSeenTypes[ordinal] = t;
                    return t;
                }
                if (info.LastSeenTypes[ordinal] is { } last) return last;
            }
            return info.FieldTypes[ordinal];
        }

        /// <inheritdoc />
        [return: DynamicallyAccessedMembers(DynamicallyAccessedMemberTypes.PublicFields | DynamicallyAccessedMemberTypes.PublicProperties)]
        public override Type GetProviderSpecificFieldType(int ordinal) => GetFieldType(ordinal);

        /// <inheritdoc />
        public override DataTable? GetSchemaTable()
        {
            if (_closed) throw new InvalidOperationException("Invalid attempt to call GetSchemaTable when reader is closed.");
            var info = _result;
            if (info is null) return null;
            if (!info.SchemaTableLoaded)
            {
                var r = CallSchema(1);
                info.SchemaTable = r.GetTable(F.SchemaRTable);
                if (info.SchemaTable is not null) FixSchemaTableTypes(info.SchemaTable, info);
                info.SchemaTableLoaded = true;
            }
            return info.SchemaTable;
        }

        /// <inheritdoc />
        public override async Task<DataTable?> GetSchemaTableAsync(CancellationToken cancellationToken = default)
        {
            if (_closed) throw new InvalidOperationException("Invalid attempt to call GetSchemaTable when reader is closed.");
            var info = _result;
            if (info is null) return null;
            if (!info.SchemaTableLoaded)
            {
                var r = await CallSchemaAsync(true, 1, cancellationToken).ConfigureAwait(false);
                info.SchemaTable = r.GetTable(F.SchemaRTable);
                if (info.SchemaTable is not null) FixSchemaTableTypes(info.SchemaTable, info);
                info.SchemaTableLoaded = true;
            }
            return info.SchemaTable;
        }

        private WireStruct CallSchema(int kind) => CallSchemaAsync(false, kind, CancellationToken.None).GetAwaiter().GetResult();

        private async ValueTask<WireStruct> CallSchemaAsync(bool async, int kind, CancellationToken cancellationToken)
        {
            if (_serverClosed)
                throw new InvalidOperationException("The schema of a result set is not available after the reader has moved past it.");
            var w = _session.Begin(64);
            w.FieldInt32(F.ReaderId, _readerId);
            w.FieldInt32(F.ReaderSchemaKind, kind);
            return await _session.CallAsync(async, Ops.ReaderSchema, w, _timeout, cancellationToken, nameof(GetSchemaTableAsync)).ConfigureAwait(false);
        }

        /// <summary>
        /// DataType values of driver-specific CLR types cannot be loaded on the client; they become the
        /// field type the client surfaces for that column (PROTOCOL.md 13.1).
        /// </summary>
        private static void FixSchemaTableTypes(DataTable table, ResultInfo info)
        {
            var dataType = table.Columns["DataType"];
            var ordinal = table.Columns["ColumnOrdinal"];
            if (dataType is null || ordinal is null || dataType.DataType != typeof(Type)) return;
            var ro = dataType.ReadOnly;
            dataType.ReadOnly = false;
            foreach (DataRow row in table.Rows)
            {
                if (row[dataType] is Type t && t != typeof(object)) continue;
                if (row[ordinal] is int o && (uint)o < (uint)info.FieldTypes.Length && info.FieldTypes[o] != typeof(object))
                    row[dataType] = info.FieldTypes[o];
            }
            dataType.ReadOnly = ro;
            table.AcceptChanges();
        }

        /// <inheritdoc />
        public ReadOnlyCollection<DbColumn> GetColumnSchema()
        {
            var info = Result;
            if (info.ColumnSchema is null)
            {
                var r = CallSchema(2);
                var list = new List<DbColumn>();
                if (r.GetList(F.SchemaRColumns) is { } cols)
                {
                    foreach (var c in cols)
                    {
                        if (c is WireStruct s) list.Add(new DbProxyDbColumn(s, info.FieldTypes));
                    }
                }
                info.ColumnSchema = new ReadOnlyCollection<DbColumn>(list);
            }
            return info.ColumnSchema;
        }

        // ------------------------------------------------------------------ values

        private int CellOffset(int ordinal, Access access = Access.Value, long dataOffset = 0, bool lengthQuery = false)
        {
            if (_closed) throw new InvalidOperationException("Invalid attempt to read when the reader is closed.");
            var info = _result;
            if (info is null || !_onRow) throw new InvalidOperationException("Invalid attempt to read when no data is present.");
            CheckOrdinal(info, ordinal);
            if (access != Access.None && (_behavior & CommandBehavior.SequentialAccess) != 0
                && _provider is ValueConverter.PostgreSql or ValueConverter.SqlServer)
            {
                CheckSequential(ordinal, access, dataOffset, lengthQuery);
            }
            return _block.CellOffset(_row, ordinal);
        }

        private void CheckSequential(int ordinal, Access access, long dataOffset, bool lengthQuery)
        {
            var pg = _provider == ValueConverter.PostgreSql;
            if (ordinal < _seqColumn)
                throw new InvalidOperationException($"Invalid attempt to read from column ordinal '{ordinal}'. With CommandBehavior.SequentialAccess, you may only read from column ordinal '{_seqColumn}' or greater.");
            if (ordinal > _seqColumn)
            {
                _seqColumn = ordinal;
                _seqValueRead = false;
                _seqLengthQueried = false;
                _seqNextOffset = 0;
            }
            var consumed = _seqValueRead || (pg && (_seqLengthQueried || _seqNextOffset > 0));
            switch (access)
            {
                case Access.Null:
                    if (pg && consumed) throw new InvalidOperationException("The column has already been consumed.");
                    break;
                case Access.Value:
                    if (consumed || (!pg && _seqNextOffset > 0))
                        throw new InvalidOperationException($"Invalid attempt to read from column ordinal '{ordinal}'. With CommandBehavior.SequentialAccess, you may only read from column ordinal '{ordinal + 1}' or greater.");
                    _seqValueRead = true;
                    break;
                case Access.Chunk:
                    if (_seqValueRead || (pg && _seqLengthQueried) || dataOffset < _seqNextOffset)
                        throw new InvalidOperationException($"Invalid attempt to read from column ordinal '{ordinal}' at offset {dataOffset} in sequential access mode.");
                    if (lengthQuery) _seqLengthQueried = true;
                    break;
            }
        }

        private void AdvanceChunk(long next) => _seqNextOffset = next;

        private object? DecodeCell(int ordinal, Access access = Access.Value)
        {
            var offset = CellOffset(ordinal, access);
            // A column whose type the driver cannot name (Npgsql unmapped enum) fails on every read, NULL included.
            if (_result!.FieldTypeErrors[ordinal] is { } typeError) throw new InvalidCastException(typeError);
            // One reader per row block, repositioned per cell (cells are self-delimiting).
            if (!ReferenceEquals(_cellReaderBlock, _block))
            {
                _cellReader = new WireReader(_block.Buffer);
                _cellReaderBlock = _block;
            }
            _cellReader!.Position = offset;
            return _cellReader.ReadValue();
        }

        private object DecodeNonNull(int ordinal, Access access = Access.Value)
        {
            var v = DecodeCell(ordinal, access);
            if (v is DBNull) throw ValueConverter.NullValue(_provider, ordinal, _result!.Names[ordinal]);
            return v!;
        }

        /// <inheritdoc />
        public override object GetValue(int ordinal) => ValueConverter.Materialize(DecodeCell(ordinal), _provider)!;

        /// <inheritdoc />
        public override object GetProviderSpecificValue(int ordinal) => GetValue(ordinal);

        /// <inheritdoc />
        public override int GetValues(object[] values)
        {
            ArgumentNullException.ThrowIfNull(values);
            var n = Math.Min(values.Length, Result.Names.Length);
            for (var i = 0; i < n; i++) values[i] = GetValue(i);
            return n;
        }

        /// <inheritdoc />
        public override int GetProviderSpecificValues(object[] values) => GetValues(values);

        /// <inheritdoc />
        public override bool IsDBNull(int ordinal) => _block.Buffer[CellOffset(ordinal, Access.Null)] == (byte)WireTag.Null;

        /// <inheritdoc />
        public override object this[int ordinal] => GetValue(ordinal);

        /// <inheritdoc />
        public override object this[string name] => GetValue(GetOrdinal(name));

        private T Typed<T>(int ordinal, Access access = Access.Value)
        {
            var v = DecodeNonNull(ordinal, access);
            if (v is T t && v is not WireValueError) return t;
            var info = _result!;
            return (T)ValueConverter.Convert(_provider, v, typeof(T), fieldValue: false, nullable: false, info.FieldTypes[ordinal], info.DataTypeNames[ordinal],
                info.Precisions[ordinal], info.Scales[ordinal]);
        }

        /// <inheritdoc />
        public override bool GetBoolean(int ordinal)
        {
            var o = CellOffset(ordinal);
            var tag = (WireTag)_block.Buffer[o];
            if (tag == WireTag.True) return true;
            if (tag == WireTag.False) return false;
            return Typed<bool>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override byte GetByte(int ordinal)
        {
            var o = CellOffset(ordinal);
            return (WireTag)_block.Buffer[o] == WireTag.Byte ? _block.Buffer[o + 1] : Typed<byte>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override short GetInt16(int ordinal)
        {
            var o = CellOffset(ordinal);
            return (WireTag)_block.Buffer[o] == WireTag.Int16 ? BinaryPrimitives.ReadInt16LittleEndian(_block.Buffer.AsSpan(o + 1)) : Typed<short>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override int GetInt32(int ordinal)
        {
            var o = CellOffset(ordinal);
            return (WireTag)_block.Buffer[o] == WireTag.Int32 ? BinaryPrimitives.ReadInt32LittleEndian(_block.Buffer.AsSpan(o + 1)) : Typed<int>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override long GetInt64(int ordinal)
        {
            var o = CellOffset(ordinal);
            return (WireTag)_block.Buffer[o] == WireTag.Int64 ? BinaryPrimitives.ReadInt64LittleEndian(_block.Buffer.AsSpan(o + 1)) : Typed<long>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override float GetFloat(int ordinal)
        {
            var o = CellOffset(ordinal);
            return (WireTag)_block.Buffer[o] == WireTag.Single ? BinaryPrimitives.ReadSingleLittleEndian(_block.Buffer.AsSpan(o + 1)) : Typed<float>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override double GetDouble(int ordinal)
        {
            var o = CellOffset(ordinal);
            return (WireTag)_block.Buffer[o] == WireTag.Double ? BinaryPrimitives.ReadDoubleLittleEndian(_block.Buffer.AsSpan(o + 1)) : Typed<double>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override decimal GetDecimal(int ordinal) => Typed<decimal>(ordinal);

        /// <inheritdoc />
        public override string GetString(int ordinal)
        {
            var o = CellOffset(ordinal);
            if ((WireTag)_block.Buffer[o] == WireTag.String)
            {
                if (!ReferenceEquals(_cellReaderBlock, _block))
                {
                    _cellReader = new WireReader(_block.Buffer);
                    _cellReaderBlock = _block;
                }
                _cellReader!.Position = o + 1;
                return _cellReader.ReadUtf8Payload();
            }
            return Typed<string>(ordinal, Access.None);
        }

        /// <inheritdoc />
        public override char GetChar(int ordinal)
        {
            if (_provider == ValueConverter.SqlServer)
                throw new NotSupportedException("SqlClient does not support GetChar; use GetString.");
            if (_provider == ValueConverter.Oracle)
                throw new NotSupportedException("Specified method is not supported.");
            return Typed<char>(ordinal);
        }

        /// <inheritdoc />
        public override DateTime GetDateTime(int ordinal) => Typed<DateTime>(ordinal);

        /// <inheritdoc />
        public override Guid GetGuid(int ordinal) => Typed<Guid>(ordinal);

        /// <summary>Gets a value as a DateTimeOffset.</summary>
        public DateTimeOffset GetDateTimeOffset(int ordinal) => Typed<DateTimeOffset>(ordinal);

        /// <summary>Gets a value as a TimeSpan.</summary>
        public TimeSpan GetTimeSpan(int ordinal) => Typed<TimeSpan>(ordinal);

        /// <inheritdoc />
        public override T GetFieldValue<T>(int ordinal)
        {
            var v = DecodeCell(ordinal);
            var underlying = Nullable.GetUnderlyingType(typeof(T));
            var target = underlying ?? typeof(T);
            if (v is DBNull)
            {
                if (typeof(T) == typeof(DBNull) || typeof(T) == typeof(object)) return (T)(object)DBNull.Value;
                if (_provider == ValueConverter.Sqlite && target == typeof(System.Numerics.BigInteger))
                    throw ValueConverter.CastError(DBNull.Value, target);
                if (underlying is not null && ValueConverter.NullableReturnsNull(_provider)
                    && ValueConverter.NullableSuits(_provider, underlying, _result!.FieldTypes[ordinal], _result.DataTypeNames[ordinal]))
                    return default!;
                throw ValueConverter.NullValue(_provider, ordinal, _result!.Names[ordinal]);
            }
            if (typeof(T) == typeof(object))
            {
                // Microsoft.Data.Sqlite returns BLOB values as text from GetFieldValue<object>.
                if (_provider == ValueConverter.Sqlite && v is byte[] blob) return (T)(object)Encoding.UTF8.GetString(blob);
                return (T)ValueConverter.Materialize(v, _provider)!;
            }
            if (typeof(T) == typeof(Stream) && v is byte[] bytes) return (T)(object)new MemoryStream(bytes, writable: false);
            if (typeof(T) == typeof(TextReader) && v is string text) return (T)(object)new StringReader(text);
            if (v is T t && v is not WireValueError) return t;
            var info = _result!;
            return (T)ValueConverter.Convert(_provider, v!, target, fieldValue: true, nullable: underlying is not null, info.FieldTypes[ordinal], info.DataTypeNames[ordinal]);
        }

        /// <inheritdoc />
        public override long GetBytes(int ordinal, long dataOffset, byte[]? buffer, int bufferOffset, int length)
        {
            CellOffset(ordinal, Access.Chunk, dataOffset, buffer is null);
            var v = DecodeCell(ordinal, Access.None);
            if (v is DBNull) throw ValueConverter.NullValue(_provider, ordinal, _result!.Names[ordinal]);
            var info = _result!;
            var bytes = v as byte[] ?? (byte[])ValueConverter.Convert(_provider, v!, typeof(byte[]), false, false, info.FieldTypes[ordinal], info.DataTypeNames[ordinal]);
            if (buffer is null) return bytes.Length;
            if (dataOffset < 0 || dataOffset > bytes.Length && bytes.Length > 0)
                throw new ArgumentOutOfRangeException(nameof(dataOffset));
            var count = (int)Math.Max(0, Math.Min(length, bytes.Length - dataOffset));
            Array.Copy(bytes, dataOffset, buffer, bufferOffset, count);
            AdvanceChunk(dataOffset + count);
            return count;
        }

        /// <inheritdoc />
        public override long GetChars(int ordinal, long dataOffset, char[]? buffer, int bufferOffset, int length)
        {
            CellOffset(ordinal, Access.Chunk, dataOffset, buffer is null);
            var v = DecodeCell(ordinal, Access.None);
            if (v is DBNull) throw ValueConverter.NullValue(_provider, ordinal, _result!.Names[ordinal]);
            var info = _result!;
            var s = v as string ?? (string)ValueConverter.Convert(_provider, v!, typeof(string), false, false, info.FieldTypes[ordinal], info.DataTypeNames[ordinal]);
            if (buffer is null) return s.Length;
            if (dataOffset < 0 || dataOffset > s.Length && s.Length > 0)
                throw new ArgumentOutOfRangeException(nameof(dataOffset));
            var count = (int)Math.Max(0, Math.Min(length, s.Length - dataOffset));
            s.CopyTo((int)dataOffset, buffer, bufferOffset, count);
            AdvanceChunk(dataOffset + count);
            return count;
        }

        /// <inheritdoc />
        public override Stream GetStream(int ordinal) => new MemoryStream(Typed<byte[]>(ordinal), writable: false);

        /// <inheritdoc />
        public override TextReader GetTextReader(int ordinal) => new StringReader(GetString(ordinal));

        /// <inheritdoc />
        public override IEnumerator GetEnumerator() => new DbEnumerator(this, closeReader: (_behavior & CommandBehavior.CloseConnection) != 0);
    }

    /// <summary>Column metadata returned by <see cref="DbProxyDataReader.GetColumnSchema"/>.</summary>
    public sealed class DbProxyDbColumn : DbColumn
    {
        internal DbProxyDbColumn(WireStruct s, Type[] fieldTypes)
        {
            ColumnName = s.GetString(F.ColColumnName) ?? string.Empty;
            ColumnOrdinal = s.Has(F.ColColumnOrdinal) ? s.GetInt32(F.ColColumnOrdinal) : null;
            ColumnSize = s.Has(F.ColColumnSize) ? s.GetInt32(F.ColColumnSize) : null;
            NumericPrecision = s.Has(F.ColNumericPrecision) ? s.GetInt32(F.ColNumericPrecision) : null;
            NumericScale = s.Has(F.ColNumericScale) ? s.GetInt32(F.ColNumericScale) : null;
            DataTypeName = s.GetString(F.ColDataTypeName);
            var typeName = s.Get(F.ColDataType) is WireTypeRef tr ? tr.Name : null;
            DataType = ClrTypeMap.Find(typeName)
                ?? (ColumnOrdinal is int o && (uint)o < (uint)fieldTypes.Length ? fieldTypes[o] : null);
            AllowDBNull = NullableBool(s, F.ColAllowDBNull);
            BaseCatalogName = s.GetString(F.ColBaseCatalogName);
            BaseColumnName = s.GetString(F.ColBaseColumnName);
            BaseSchemaName = s.GetString(F.ColBaseSchemaName);
            BaseServerName = s.GetString(F.ColBaseServerName);
            BaseTableName = s.GetString(F.ColBaseTableName);
            IsAliased = NullableBool(s, F.ColIsAliased);
            IsAutoIncrement = NullableBool(s, F.ColIsAutoIncrement);
            IsExpression = NullableBool(s, F.ColIsExpression);
            IsHidden = NullableBool(s, F.ColIsHidden);
            IsIdentity = NullableBool(s, F.ColIsIdentity);
            IsKey = NullableBool(s, F.ColIsKey);
            IsLong = NullableBool(s, F.ColIsLong);
            IsReadOnly = NullableBool(s, F.ColIsReadOnly);
            IsUnique = NullableBool(s, F.ColIsUnique);
            UdtAssemblyQualifiedName = s.GetString(F.ColUdtAssemblyQualifiedName);
        }

        private static bool? NullableBool(WireStruct s, int id) => s.TryGet(id, out var v) && v is bool b ? b : null;
    }
}
