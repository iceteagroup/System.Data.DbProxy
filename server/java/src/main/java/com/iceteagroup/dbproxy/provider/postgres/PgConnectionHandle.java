// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.server.DbError;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import java.lang.reflect.Field;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ScheduledFuture;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.postgresql.core.CachedQuery;
import org.postgresql.core.ParameterList;
import org.postgresql.core.Query;
import org.postgresql.core.QueryExecutor;
import org.postgresql.core.ResultCursor;
import org.postgresql.core.ResultHandler;
import org.postgresql.core.Tuple;
import org.postgresql.jdbc.PgConnection;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLWarning;
import org.postgresql.util.ServerErrorMessage;

/**
 * A pgjdbc connection with Npgsql semantics. Commands are sent as Npgsql sends them (one Parse/Bind/Describe/Execute
 * per statement and a single Sync) and their results streamed to the reader ({@link PgStreamResults}); a few commands
 * go through pgjdbc's query executor, which collects the results ({@link PgStreamResults#streams}). Values are read
 * in text format and converted as Npgsql converts.
 */
final class PgConnectionHandle extends ConnectionHandle {
    private static final Logger LOG = Logger.getLogger(PgConnectionHandle.class.getName());
    static final String REDACTED = "Detail redacted as it may contain sensitive data. Specify 'Include Error Detail' in the connection string "
            + "to include this information.";
    private static final int BASE_FLAGS = QueryExecutor.QUERY_SUPPRESS_BEGIN | QueryExecutor.QUERY_ONESHOT | QueryExecutor.QUERY_NO_BINARY_TRANSFER;

    PgConnection pg;
    PgTypes types;
    private final String url;
    private final Properties props;
    private final String typeKeyPrefix;
    private final String dataSource;
    private final boolean includeErrorDetail;
    private final String timezone;
    private String database;
    private volatile boolean running;
    /** The streamed results that own the connection until their ReadyForQuery (Npgsql's current reader). */
    private volatile PgStreamResults stream;
    /**
     * The streaming command was canceled / timed out. Kept with the command rather than the operation: its error
     * reaches the application at a later Read or NextResult, as with Npgsql.
     */
    private volatile boolean streamCanceled;
    private volatile boolean streamTimedOut;
    /** The DbProxy transaction ended (failed Commit/Rollback) while a reader streamed: roll back when it is done. */
    private boolean rollbackWhenIdle;
    private String streamCommandText;
    /** A reader was abandoned mid-stream: the connection was closed under it (the server rolled the command back). */
    private boolean abandoned;
    /** Connection for the catalog queries of reader schemas while a reader streams (Npgsql clones the connection). */
    private PgConnection side;
    String standardConformingStrings = "on";

    PgConnectionHandle(PgConnection pg, String url, Properties props, String typeKeyPrefix, String dataSource, boolean includeErrorDetail,
            String timezone) throws SQLException {
        super(pg);
        this.pg = pg;
        this.url = url;
        this.props = props;
        this.typeKeyPrefix = typeKeyPrefix;
        this.dataSource = dataSource;
        this.includeErrorDetail = includeErrorDetail;
        this.timezone = timezone;
        init();
    }

    private void init() throws SQLException {
        // pgjdbc sets TimeZone to the JVM's zone at startup; Npgsql leaves the server default (or the Timezone keyword).
        execRaw(timezone != null ? "SET TimeZone = '" + timezone.replace("'", "''") + "'" : "RESET TimeZone");
        database = pg.getCatalog();
        types = PgTypes.of(typeKeyPrefix + "|" + database, pg);
        String scs = pg.getParameterStatus("standard_conforming_strings");
        if (scs != null) standardConformingStrings = scs;
    }

    @Override
    public String serverVersion() {
        return pg.getParameterStatus("server_version");
    }

    @Override
    public String database() {
        return database;
    }

    @Override
    public String dataSource() {
        return dataSource;
    }

    @Override
    protected void cancelRunning() {
        if (!running) return;
        try {
            pg.cancelQuery();
        } catch (SQLException ignored) {
            // best effort
        }
    }

    // ------------------------------------------------------------------ streamed results

    /** A read of streamed results waited longer than the command timeout: the command is canceled, as by Npgsql. */
    void readTimedOut() {
        timedOut = true;
        streamTimedOut = true;
        cancelRunning();
    }

    @Override
    public void cancel(int mode) {
        if (stream != null) streamCanceled = true;
        super.cancel(mode);
    }

    ScheduledFuture<?> every(long periodMillis, Runnable task) {
        return repeat(task, periodMillis);
    }

    void streamEnded(PgStreamResults r) {
        if (stream != r) return;
        stream = null;
        streamCommandText = null;
        running = false;
        if (rollbackWhenIdle && !abandoned) {
            rollbackWhenIdle = false;
            try {
                execRaw("ROLLBACK");
            } catch (SQLException ex) {
                LOG.log(Level.FINE, "Rolling back a transaction ended while a reader was open failed", ex);
            }
        }
    }

    /** An I/O error: the connection is closed, as Npgsql breaks its connector. */
    void streamFailed(PgStreamResults r) {
        streamEnded(r);
        pg.getQueryExecutor().abort();
    }

    /**
     * The session ends while the reader streams (close, idle timeout, shutdown): the connection is closed without
     * reading on. Whatever the command had not completed on the server is rolled back with its implicit transaction;
     * an open client transaction is rolled back by the server as well.
     */
    void streamAbandoned(PgStreamResults r) {
        streamEnded(r);
        abandoned = true;
        pg.getQueryExecutor().abort();
    }

    private void checkIdle() throws ProxyException {
        if (stream != null) throw inProgress(streamCommandText);
        if (abandoned) throw npgsqlException("Exception while reading from stream", true);
    }

    private static ProxyException inProgress(String commandText) {
        var e = new DbError(DbError.KIND_DATABASE, "A command is already in progress: " + commandText);
        e.exceptionType = "Npgsql.NpgsqlOperationInProgressException";
        e.errorCode = -2147467259;
        return new ProxyException(e);
    }

    /** Runs a catalog query of the schema of a reader: on the connection, or on a second one while a reader streams. */
    Collector catalog(String sql) throws SQLException {
        if (stream == null) return run(pg, sql, List.of(), 0, 0);
        if (side == null || side.isClosed()) side = (PgConnection) DriverManager.getConnection(PostgresAdapter.withDatabase(url, database), props);
        return run(side, sql, List.of(), 0, 0);
    }

    private void closeSide() {
        if (side == null) return;
        try {
            side.close();
        } catch (SQLException ignored) {
            // nothing more to do
        }
        side = null;
    }

    @Override
    public void close() {
        closeSide();
        super.close();
    }

    // ------------------------------------------------------------------ execution

    /** Collects what the executor reports, in order: result rows, command tags, the first error. */
    static final class Collector implements ResultHandler {
        static final class Res {
            org.postgresql.core.Field[] fields;
            List<Tuple> tuples;
            String tag;
            SQLException error;
        }

        final List<Res> results = new ArrayList<>();
        private final PgConnectionHandle owner;
        private boolean failed;

        Collector(PgConnectionHandle owner) {
            this.owner = owner;
        }

        @Override
        public void handleResultRows(Query fromQuery, org.postgresql.core.Field[] fields, List<Tuple> tuples, ResultCursor cursor) {
            if (failed) return;
            var r = new Res();
            r.fields = fields;
            r.tuples = tuples == null ? List.of() : tuples;
            results.add(r);
        }

        @Override
        public void handleCommandStatus(String status, long updateCount, long insertOID) {
            if (failed) return;
            Res last = results.isEmpty() ? null : results.get(results.size() - 1);
            if (last != null && last.fields != null && last.tag == null) {
                last.tag = status;
                return;
            }
            var r = new Res();
            r.tag = status;
            results.add(r);
        }

        @Override
        public void handleWarning(SQLWarning warning) {
            if (owner != null) owner.notice(warning);
        }

        @Override
        public void handleError(SQLException error) {
            if (failed) return;
            failed = true;
            var r = new Res();
            r.error = error;
            results.add(r);
        }

        @Override
        public void handleCompletion() {
        }

        @Override
        public void secureProgress() {
        }

        @Override
        public SQLException getException() {
            return null;
        }
    }

    /** Runs a query through the executor with the command timeout; the results (and the error, in place) are collected. */
    Collector run(String sql, List<PgParams.Bound> bound, int flags, int timeoutSeconds) throws SQLException, ProxyException {
        checkIdle();
        return run(pg, sql, bound, flags, timeoutSeconds);
    }

    private Collector run(PgConnection pg, String sql, List<PgParams.Bound> bound, int flags, int timeoutSeconds) throws SQLException {
        QueryExecutor qe = pg.getQueryExecutor();
        CachedQuery cq = qe.createQuery(sql, false, true);
        Query q = cq.query;
        ParameterList pl = q.createParameterList();
        for (int i = 0; i < bound.size() && i < pl.getParameterCount(); i++) {
            PgParams.Bound b = bound.get(i);
            if (b.bytes() != null) pl.setBytea(i + 1, b.bytes(), 0, b.bytes().length);
            else if (b.text() == null) pl.setNull(i + 1, b.oid());
            else pl.setStringParameter(i + 1, b.text(), b.oid());
        }
        boolean main = pg == this.pg;
        var collector = new Collector(main ? this : null);
        ScheduledFuture<?> timer = main ? armTimeout(timeoutSeconds) : null;
        if (main) running = true;
        try {
            qe.execute(q, pl, collector, 0, 0, BASE_FLAGS | flags);
        } finally {
            if (main) running = false;
            disarm(timer);
        }
        return collector;
    }

    /** Runs a statement without parameters and throws its error. */
    void exec(String sql) throws SQLException, ProxyException {
        checkIdle();
        execRaw(sql);
    }

    private void execRaw(String sql) throws SQLException {
        QueryExecutor qe = pg.getQueryExecutor();
        CachedQuery cq = qe.createQuery(sql, false, false);
        var collector = new Collector(this);
        running = true;
        try {
            qe.execute(cq.query, cq.query.createParameterList(), collector, 0, 0, BASE_FLAGS);
        } finally {
            running = false;
        }
        for (Collector.Res r : collector.results) if (r.error != null) throw r.error;
    }

    @Override
    public void checkNotBusy(ProxyReader open, String openCommandText) throws ProxyException {
        throw inProgress(openCommandText);
    }

    @Override
    public ProxyReader execute(CommandSpec command) throws Exception {
        String sql;
        List<ParamSpec> bindings;
        switch (command.commandType) {
            case CommandSpec.STORED_PROCEDURE -> {
                var sb = new StringBuilder("CALL ").append(command.text).append('(');
                bindings = new ArrayList<>();
                boolean first = true;
                boolean seenNamed = false;
                for (ParamSpec p : command.parameters) {
                    if (!first) sb.append(", ");
                    first = false;
                    if (p.name.isEmpty()) {
                        if (seenNamed) throw ProxyException.clr("System.ArgumentException", "Positional parameter cannot come after a named parameter.");
                    } else {
                        seenNamed = true;
                        sb.append('"').append(p.bareName().replace("\"", "\"\"")).append("\" := ");
                    }
                    if (p.direction == ParamSpec.OUTPUT) {
                        sb.append("NULL");
                    } else {
                        sb.append('?');
                        bindings.add(p);
                    }
                }
                sql = sb.append(')').toString();
            }
            case CommandSpec.TABLE_DIRECT -> {
                sql = "SELECT * FROM " + command.text;
                bindings = List.of();
            }
            default -> {
                var rw = PgSql.rewrite(command.text, command.parameters, "on".equals(standardConformingStrings));
                sql = rw.sql();
                bindings = rw.bindings();
            }
        }
        var bound = new ArrayList<PgParams.Bound>(bindings.size());
        for (ParamSpec p : bindings) bound.add(PgParams.bind(p, types));
        checkIdle();
        List<PgStreamResults.Statement> statements = PgStreamResults.split(pg.getQueryExecutor(), sql, bound);
        PgReader reader;
        streamCanceled = false;
        streamTimedOut = false;
        if (PgStreamResults.streams(command.behavior, statements)) {
            running = true;
            streamCommandText = command.text;
            try {
                stream = PgStreamResults.send(this, statements, command.timeoutSeconds);
            } finally {
                if (stream == null) {
                    running = false;
                    streamCommandText = null;
                }
            }
            reader = new PgReader(this, command, stream);
        } else {
            int flags = command.has(CommandSpec.SCHEMA_ONLY) ? QueryExecutor.QUERY_DESCRIBE_ONLY : QueryExecutor.QUERY_BOTH_ROWS_AND_STATUS;
            Collector c = run(sql, bound, flags, command.timeoutSeconds);
            reader = new PgReader(this, command, new PgReader.Buffered(c.results));
        }
        try {
            reader.start();
        } catch (Exception | Error ex) {
            // a failure that is not the command's own error leaves no reader: its results are consumed
            PgStreamResults open = stream;
            if (open != null) open.consume();
            throw ex;
        }
        return reader;
    }

    // ------------------------------------------------------------------ errors and notices

    private static String part(ServerErrorMessage m, char key) {
        try {
            Field f = ServerErrorMessage.class.getDeclaredField("mesgParts");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Character, String> parts = (Map<Character, String>) f.get(m);
            return parts.get(key);
        } catch (ReflectiveOperationException | RuntimeException ex) {
            return null;
        }
    }

    static boolean isTransient(String sqlState) {
        if (sqlState == null) return false;
        return sqlState.startsWith("08") || sqlState.startsWith("53") || sqlState.equals("40001") || sqlState.equals("40P01")
                || sqlState.equals("55P03") || sqlState.equals("55006") || sqlState.equals("57P01") || sqlState.equals("57P02")
                || sqlState.equals("57P03") || sqlState.equals("58000") || sqlState.equals("58030");
    }

    /** The fields of a PostgresException / PostgresNotice. */
    static DbError fromServerMessage(ServerErrorMessage m, String kind, boolean includeErrorDetail) {
        String detail = m.getDetail();
        if (detail != null && !includeErrorDetail) detail = REDACTED;
        String sqlState = m.getSQLState();
        String text = m.getMessage();
        var e = new DbError(kind, text);
        if (DbError.KIND_NOTICE.equals(kind)) {
            e.message = text;
        } else {
            var sb = new StringBuilder(sqlState).append(": ").append(text);
            if (m.getPosition() != 0) sb.append("\n\nPOSITION: ").append(m.getPosition());
            if (detail != null) sb.append("\n\nDETAIL: ").append(detail);
            e.message = sb.toString();
            e.exceptionType = "Npgsql.PostgresException";
            e.errorCode = -2147467259;
            e.isTransient = isTransient(sqlState);
        }
        e.sqlState = sqlState;
        String severity = m.getSeverity();
        String invariant = part(m, 'V');
        if (severity != null) e.property("Severity", severity);
        e.property("InvariantSeverity", invariant != null ? invariant : severity);
        if (text != null) e.property("MessageText", text);
        if (detail != null) e.property("Detail", detail);
        if (m.getHint() != null) e.property("Hint", m.getHint());
        if (m.getPosition() != 0) e.property("Position", m.getPosition());
        if (m.getInternalPosition() != 0) e.property("InternalPosition", m.getInternalPosition());
        if (m.getInternalQuery() != null) e.property("InternalQuery", m.getInternalQuery());
        if (m.getWhere() != null) e.property("Where", m.getWhere());
        if (m.getSchema() != null) e.property("SchemaName", m.getSchema());
        if (m.getTable() != null) e.property("TableName", m.getTable());
        if (m.getColumn() != null) e.property("ColumnName", m.getColumn());
        if (m.getDatatype() != null) e.property("DataTypeName", m.getDatatype());
        if (m.getConstraint() != null) e.property("ConstraintName", m.getConstraint());
        if (m.getFile() != null) e.property("File", m.getFile());
        String line = part(m, 'L');
        if (line != null) e.property("Line", line);
        if (m.getRoutine() != null) e.property("Routine", m.getRoutine());
        return e;
    }

    void notice(SQLWarning w) {
        ServerErrorMessage m = w instanceof PSQLWarning pw ? pw.getServerErrorMessage() : null;
        if (m == null) {
            var e = new DbError(DbError.KIND_NOTICE, w.getMessage());
            e.sqlState = w.getSQLState();
            addNotice(e);
            return;
        }
        addNotice(fromServerMessage(m, DbError.KIND_NOTICE, includeErrorDetail));
    }

    static ProxyException npgsqlException(String message, boolean transientError) {
        var e = new DbError(DbError.KIND_DATABASE, message);
        e.exceptionType = "Npgsql.NpgsqlException";
        e.errorCode = -2147467259;
        e.isTransient = transientError;
        return new ProxyException(e);
    }

    @Override
    public ProxyException translate(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof SQLException sql) {
            String state = sql.getSQLState();
            if ("57014".equals(state) && (timedOut || streamTimedOut)) return npgsqlException("Exception while reading from stream", true);
            if ("57014".equals(state) && (cancelRequested || streamCanceled)) return ProxyException.canceled("Query was cancelled");
            if (sql instanceof PSQLException pe && pe.getServerErrorMessage() != null) {
                return new ProxyException(fromServerMessage(pe.getServerErrorMessage(), DbError.KIND_DATABASE, includeErrorDetail));
            }
            if (timedOut) return npgsqlException("Exception while reading from stream", true);
            return npgsqlException(sql.getMessage() == null ? "Exception while reading from stream" : sql.getMessage(),
                    state != null && state.startsWith("08"));
        }
        throw new IllegalStateException("Unexpected failure", t);
    }

    // ------------------------------------------------------------------ transactions

    @Override
    public ProxyException nestedTransactionError() {
        return ProxyException.invalidOperation("A transaction is already in progress; nested/concurrent transactions aren't supported.");
    }

    @Override
    public TxInfo begin(int isolationLevel) throws Exception {
        // NpgsqlConnection.BeginTransaction while a reader is open
        if (stream != null) throw ProxyException.invalidOperation("Connection is busy");
        String sql;
        int reported;
        switch (isolationLevel) {
            case -1 -> {
                sql = "BEGIN";
                reported = 4096;
            }
            case 256 -> {
                sql = "BEGIN TRANSACTION ISOLATION LEVEL READ UNCOMMITTED";
                reported = 256;
            }
            case 4096 -> {
                sql = "BEGIN TRANSACTION ISOLATION LEVEL READ COMMITTED";
                reported = 4096;
            }
            case 65536, 16777216 -> {
                sql = "BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ";
                reported = isolationLevel;
            }
            case 1048576 -> {
                sql = "BEGIN TRANSACTION ISOLATION LEVEL SERIALIZABLE";
                reported = 1048576;
            }
            default -> throw ProxyException.clr("System.NotSupportedException", "Unsupported IsolationLevel: " + isolationName(isolationLevel));
        }
        exec(sql);
        return new TxInfo(reported, true);
    }

    static String isolationName(int level) {
        return switch (level) {
            case 16 -> "Chaos";
            default -> Integer.toString(level);
        };
    }

    @Override
    public void commit() throws Exception {
        endWhileStreaming();
        exec("COMMIT");
    }

    @Override
    public void rollback() throws Exception {
        // after an abandoned reader the connection is closed: the server has rolled back
        if (abandoned) return;
        endWhileStreaming();
        exec("ROLLBACK");
    }

    /**
     * Commit or Rollback while a reader streams fails as with Npgsql (a command is in progress), but the DbProxy
     * transaction ends with a failed Commit or Rollback: the database transaction is rolled back once the reader's
     * results are consumed.
     */
    private void endWhileStreaming() throws ProxyException {
        if (stream == null) return;
        rollbackWhenIdle = true;
        throw inProgress(streamCommandText);
    }

    private static String savepointName(String name) throws ProxyException {
        if (name == null || name.isBlank()) throw ProxyException.clr("System.ArgumentException", "name can't be empty");
        if (name.matches("[a-z_][a-z0-9_$]*")) return name;
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    @Override
    public void rollbackTo(String savepoint) throws Exception {
        exec("ROLLBACK TO SAVEPOINT " + savepointName(savepoint));
    }

    @Override
    public void save(String savepoint) throws Exception {
        exec("SAVEPOINT " + savepointName(savepoint));
    }

    @Override
    public void release(String savepoint) throws Exception {
        exec("RELEASE SAVEPOINT " + savepointName(savepoint));
    }

    // ------------------------------------------------------------------ misc

    @Override
    public String changeDatabase(String db) throws Exception {
        // Npgsql closes the connection (consuming the results of a reader still open on it) and opens a new one on the
        // other database.
        String newUrl = PostgresAdapter.withDatabase(url, db);
        var c = (PgConnection) DriverManager.getConnection(newUrl, props);
        if (stream != null) stream.consume();
        closeSide();
        PgConnection old = pg;
        pg = c;
        connection = c;
        abandoned = false;
        try {
            old.close();
        } catch (SQLException ignored) {
            // the old connection is gone either way
        }
        init();
        return database;
    }

    @Override
    public WireTable getSchema(String collection, List<String> restrictions) throws Exception {
        // NpgsqlConnection.GetSchema runs its queries on the connection itself
        checkIdle();
        return PgSchema.getSchema(this, collection, restrictions);
    }
}
