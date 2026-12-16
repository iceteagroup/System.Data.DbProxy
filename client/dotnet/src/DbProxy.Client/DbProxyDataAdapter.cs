// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.Common;

namespace System.Data.DbProxy
{
    /// <summary>Fills DataSets and updates the database through DbProxy commands.</summary>
    public sealed class DbProxyDataAdapter : DbDataAdapter
    {
        public DbProxyDataAdapter() { }

        public DbProxyDataAdapter(DbProxyCommand? selectCommand)
        {
            SelectCommand = selectCommand;
        }

        public DbProxyDataAdapter(string? selectCommandText, DbProxyConnection? selectConnection)
        {
            SelectCommand = new DbProxyCommand(selectCommandText, selectConnection);
        }

        public DbProxyDataAdapter(string? selectCommandText, string selectConnectionString)
        {
            SelectCommand = new DbProxyCommand(selectCommandText, new DbProxyConnection(selectConnectionString));
        }

        /// <summary>Raised before a command is executed against the data source during Update.</summary>
        public event EventHandler<RowUpdatingEventArgs>? RowUpdating;

        /// <summary>Raised after a command is executed against the data source during Update.</summary>
        public event EventHandler<RowUpdatedEventArgs>? RowUpdated;

        public new DbProxyCommand? SelectCommand
        {
            get => (DbProxyCommand?)base.SelectCommand;
            set => base.SelectCommand = value;
        }

        public new DbProxyCommand? InsertCommand
        {
            get => (DbProxyCommand?)base.InsertCommand;
            set => base.InsertCommand = value;
        }

        public new DbProxyCommand? UpdateCommand
        {
            get => (DbProxyCommand?)base.UpdateCommand;
            set => base.UpdateCommand = value;
        }

        public new DbProxyCommand? DeleteCommand
        {
            get => (DbProxyCommand?)base.DeleteCommand;
            set => base.DeleteCommand = value;
        }

        /// <inheritdoc />
        protected override void OnRowUpdating(RowUpdatingEventArgs value) => RowUpdating?.Invoke(this, value);

        /// <inheritdoc />
        protected override void OnRowUpdated(RowUpdatedEventArgs value) => RowUpdated?.Invoke(this, value);

        // Fill reads results to the end: ask for large blocks from the first request on.

        /// <inheritdoc />
        protected override int Fill(DataSet dataSet, int startRecord, int maxRecords, string srcTable, IDbCommand command, CommandBehavior behavior)
        {
            var c = command as DbProxyCommand;
            if (c is not null) c.ReadAllHint = maxRecords == 0;
            try
            {
                return base.Fill(dataSet, startRecord, maxRecords, srcTable, command, behavior);
            }
            finally
            {
                if (c is not null) c.ReadAllHint = false;
            }
        }

        /// <inheritdoc />
        protected override int Fill(DataTable[] dataTables, int startRecord, int maxRecords, IDbCommand command, CommandBehavior behavior)
        {
            var c = command as DbProxyCommand;
            if (c is not null) c.ReadAllHint = maxRecords == 0;
            try
            {
                return base.Fill(dataTables, startRecord, maxRecords, command, behavior);
            }
            finally
            {
                if (c is not null) c.ReadAllHint = false;
            }
        }
    }

    /// <summary>
    /// Generates INSERT, UPDATE and DELETE commands for a DbProxyDataAdapter from the schema of its
    /// SELECT command (base tables and key columns reported by the database through DbProxy).
    /// </summary>
    public sealed class DbProxyCommandBuilder : DbCommandBuilder
    {
        public DbProxyCommandBuilder()
        {
            QuotePrefix = "\"";
            QuoteSuffix = "\"";
        }

        public DbProxyCommandBuilder(DbProxyDataAdapter adapter) : this()
        {
            DataAdapter = adapter;
            ApplyDialect(adapter.SelectCommand?.Connection);
        }

        public new DbProxyDataAdapter? DataAdapter
        {
            get => (DbProxyDataAdapter?)base.DataAdapter;
            set
            {
                base.DataAdapter = value;
                ApplyDialect(value?.SelectCommand?.Connection);
            }
        }

        private void ApplyDialect(DbProxyConnection? connection)
        {
            if (connection?.Session?.Info is { } info)
            {
                QuotePrefix = info.QuotePrefix;
                QuoteSuffix = info.QuoteSuffix;
                CatalogSeparator = info.CatalogSeparator;
                SchemaSeparator = info.SchemaSeparator;
                _parameterMarker = info.ParameterMarker;
            }
        }

        private string _parameterMarker = "@";

        public new DbProxyCommand GetInsertCommand() => (DbProxyCommand)base.GetInsertCommand();
        public new DbProxyCommand GetInsertCommand(bool useColumnsForParameterNames) => (DbProxyCommand)base.GetInsertCommand(useColumnsForParameterNames);
        public new DbProxyCommand GetUpdateCommand() => (DbProxyCommand)base.GetUpdateCommand();
        public new DbProxyCommand GetUpdateCommand(bool useColumnsForParameterNames) => (DbProxyCommand)base.GetUpdateCommand(useColumnsForParameterNames);
        public new DbProxyCommand GetDeleteCommand() => (DbProxyCommand)base.GetDeleteCommand();
        public new DbProxyCommand GetDeleteCommand(bool useColumnsForParameterNames) => (DbProxyCommand)base.GetDeleteCommand(useColumnsForParameterNames);

        /// <inheritdoc />
        protected override void ApplyParameterInfo(DbParameter parameter, DataRow row, StatementType statementType, bool whereClause)
        {
            // Pass the database type name so that the server-side driver can type NULL values precisely.
            // (Not for the IS NULL test parameters, which DbCommandBuilder types as Int32 itself.)
            if (parameter is DbProxyParameter p && !p.SourceColumnNullMapping
                && row.Table.Columns.Contains("DataTypeName") && row["DataTypeName"] is string name && name.Length > 0)
                p.DataTypeName = name;
        }

        /// <inheritdoc />
        protected override string GetParameterName(int parameterOrdinal) => _parameterMarker + "p" + parameterOrdinal.ToString(Globalization.CultureInfo.InvariantCulture);

        /// <inheritdoc />
        protected override string GetParameterName(string parameterName) => _parameterMarker + parameterName;

        /// <inheritdoc />
        protected override string GetParameterPlaceholder(int parameterOrdinal) => GetParameterName(parameterOrdinal);

        /// <inheritdoc />
        protected override DataTable? GetSchemaTable(DbCommand sourceCommand)
        {
            ApplyDialect(sourceCommand.Connection as DbProxyConnection);
            using var reader = sourceCommand.ExecuteReader(CommandBehavior.SchemaOnly | CommandBehavior.KeyInfo);
            return reader.GetSchemaTable();
        }

        /// <inheritdoc />
        protected override void SetRowUpdatingHandler(DbDataAdapter adapter)
        {
            if (adapter is not DbProxyDataAdapter a)
                throw new InvalidOperationException("DbProxyCommandBuilder works with a DbProxyDataAdapter.");
            if (ReferenceEquals(adapter, base.DataAdapter)) a.RowUpdating -= OnRowUpdating;
            else a.RowUpdating += OnRowUpdating;
        }

        private void OnRowUpdating(object? sender, RowUpdatingEventArgs e) => RowUpdatingHandler(e);

        /// <inheritdoc />
        public override string QuoteIdentifier(string unquotedIdentifier)
        {
            ArgumentNullException.ThrowIfNull(unquotedIdentifier);
            return QuotePrefix + unquotedIdentifier.Replace(QuoteSuffix, QuoteSuffix + QuoteSuffix, StringComparison.Ordinal) + QuoteSuffix;
        }

        /// <inheritdoc />
        public override string UnquoteIdentifier(string quotedIdentifier)
        {
            ArgumentNullException.ThrowIfNull(quotedIdentifier);
            if (quotedIdentifier.Length >= QuotePrefix.Length + QuoteSuffix.Length
                && quotedIdentifier.StartsWith(QuotePrefix, StringComparison.Ordinal)
                && quotedIdentifier.EndsWith(QuoteSuffix, StringComparison.Ordinal))
            {
                return quotedIdentifier.Substring(QuotePrefix.Length, quotedIdentifier.Length - QuotePrefix.Length - QuoteSuffix.Length)
                    .Replace(QuoteSuffix + QuoteSuffix, QuoteSuffix, StringComparison.Ordinal);
            }
            return quotedIdentifier;
        }
    }

    /// <summary>The DbProviderFactory of DbProxy, registered under the invariant name "System.Data.DbProxy".</summary>
    public sealed class DbProxyFactory : DbProviderFactory
    {
        /// <summary>Provider invariant name.</summary>
        public const string InvariantName = "System.Data.DbProxy";

        /// <summary>The singleton instance.</summary>
        public static readonly DbProxyFactory Instance = new();

        private DbProxyFactory() { }

        /// <summary>Registers the factory with DbProviderFactories (idempotent).</summary>
        public static void Register() => DbProviderFactories.RegisterFactory(InvariantName, Instance);

        public override bool CanCreateDataAdapter => true;
        public override bool CanCreateCommandBuilder => true;
        public override bool CanCreateDataSourceEnumerator => false;
        public override bool CanCreateBatch => true;
        public override DbBatch CreateBatch() => new DbProxyBatch();
        public override DbBatchCommand CreateBatchCommand() => new DbProxyBatchCommand();

        public override DbCommand CreateCommand() => new DbProxyCommand();
        public override DbConnection CreateConnection() => new DbProxyConnection();
        public override DbParameter CreateParameter() => new DbProxyParameter();
        public override DbDataAdapter CreateDataAdapter() => new DbProxyDataAdapter();
        public override DbCommandBuilder CreateCommandBuilder() => new DbProxyCommandBuilder();
        public override DbConnectionStringBuilder CreateConnectionStringBuilder() => new DbProxyConnectionStringBuilder();
    }
}
