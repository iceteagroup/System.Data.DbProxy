// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.postgres.PgConnectionHandle.Collector.Res;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import org.postgresql.core.EncodingPredictor;
import org.postgresql.core.Oid;
import org.postgresql.core.PGStream;
import org.postgresql.core.Query;
import org.postgresql.core.QueryExecutor;
import org.postgresql.core.QueryExecutorBase;
import org.postgresql.core.TransactionState;
import org.postgresql.core.Tuple;
import org.postgresql.core.v3.QueryExecutorImpl;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.PSQLWarning;
import org.postgresql.util.ServerErrorMessage;

/**
 * The statements of one command sent and read as Npgsql sends and reads them: Parse/Bind/Describe/Execute for every
 * statement and a single Sync, then the responses read one message at a time as the reader asks for rows. Rows are
 * never collected: the server produces them while the client fetches blocks, and TCP flow control holds it back when
 * the client is slower, so a reader costs the service the row it is reading.
 *
 * <p>Outside a transaction block PostgreSQL runs the statements of such a pipeline in one implicit transaction that
 * commits at the Sync, once the last statement has run, and that an error rolls back. That is the transaction Npgsql's
 * commands run in, so commands behave exactly as with Npgsql: inside a client transaction they are part of it, an
 * error rolls back what the command did, and closing the connection while the server is still producing rows (the
 * session ends with the reader open: close, idle timeout, shutdown) rolls the command back.</p>
 *
 * <p>pgjdbc's connection does the login, TLS and the encoding; this class writes and reads its {@link PGStream} while the
 * executor is idle and tells the executor the transaction state and parameter statuses it would have seen.</p>
 */
final class PgStreamResults implements PgReader.Results {
    /**
     * Multi-statement commands whose statements after the first are larger than this are collected by pgjdbc: what
     * follows the first statement must fit into the socket buffers.
     */
    static final long MAX_PIPELINED_BYTES = 64 * 1024;

    private static final Field PG_STREAM;

    static {
        try {
            PG_STREAM = QueryExecutorBase.class.getDeclaredField("pgStream");
            PG_STREAM.setAccessible(true);
        } catch (ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private final PgConnectionHandle conn;
    private final QueryExecutorImpl qe;
    private final PGStream s;
    private final long timeoutNanos;
    /** When the read in progress times out (0 = no read in progress); checked by the watchdog. */
    private volatile long deadline;
    private ScheduledFuture<?> watchdog;
    /** ReadyForQuery has been read (or the connection failed): the command is over. */
    private boolean done;

    private PgStreamResults(PgConnectionHandle conn, QueryExecutorImpl qe, PGStream s, int timeoutSeconds) {
        this.conn = conn;
        this.qe = qe;
        this.s = s;
        this.timeoutNanos = timeoutSeconds > 0 ? timeoutSeconds * 1_000_000_000L : 0;
    }

    /** One statement of a command: its native SQL ($n placeholders) and its parameters. */
    record Statement(String sql, List<PgParams.Bound> parameters) {
    }

    // ------------------------------------------------------------------ when to stream

    /**
     * Whether a command's results are streamed; otherwise pgjdbc's executor runs it and collects the results (the
     * buffered path). The exceptions: SchemaOnly (Describe without Execute), COPY (pgjdbc refuses its copy
     * sub-protocol outside the CopyManager, as Npgsql refuses it outside BeginBinaryImport and the like), and
     * multi-statement commands whose messages may not fit into the socket buffers (the server would block sending the
     * first statement's rows while the rest of the command is still being written).
     */
    static boolean streams(int behavior, List<Statement> statements) {
        if ((behavior & CommandSpec.SCHEMA_ONLY) != 0) return false;
        for (Statement st : statements) {
            if (firstKeyword(st.sql()).equals("COPY")) return false;
        }
        // the server reads a statement's messages before it runs it: only what follows the first one must fit
        return statements.size() <= 1 || size(statements.subList(1, statements.size())) <= MAX_PIPELINED_BYTES;
    }

    /**
     * The statements of a command as pgjdbc's parser splits it (the split of the buffered path), with the command's
     * parameters distributed over them in order.
     */
    static List<Statement> split(QueryExecutor qe, String sql, List<PgParams.Bound> bound) throws SQLException {
        Query q = qe.createQuery(sql, false, true).query;
        Query[] subqueries = q.getSubqueries();
        if (subqueries == null) subqueries = new Query[] {q};
        var statements = new ArrayList<Statement>(subqueries.length);
        int next = 0;
        for (Query sub : subqueries) {
            int n = sub.createParameterList().getParameterCount();
            var params = new ArrayList<PgParams.Bound>(n);
            for (int i = 0; i < n; i++) params.add(next < bound.size() ? bound.get(next++) : null);
            statements.add(new Statement(sub.getNativeSql(), params));
        }
        return statements;
    }

    /** First keyword of a statement (after comments and opening parentheses), upper case. */
    static String firstKeyword(String sql) {
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c) || c == '(') {
                i++;
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int depth = 1;
                i += 2;
                while (i < n && depth > 0) {
                    if (sql.startsWith("/*", i)) {
                        depth++;
                        i += 2;
                    } else if (sql.startsWith("*/", i)) {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
            } else {
                break;
            }
        }
        int start = i;
        while (i < n && (Character.isLetter(sql.charAt(i)) || sql.charAt(i) == '_')) i++;
        return sql.substring(start, i).toUpperCase(Locale.ROOT);
    }

    /** Size of the frontend messages of statements (and the Sync). */
    static long size(List<Statement> statements) {
        long total = 5;
        for (Statement st : statements) {
            total += 32 + utf8Length(st.sql());
            for (PgParams.Bound b : st.parameters()) {
                total += 10;
                if (b == null) continue;
                total += b.bytes() != null ? b.bytes().length : b.text() == null ? 0 : utf8Length(b.text());
            }
        }
        return total;
    }

    private static long utf8Length(String s) {
        long n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                n++;
            } else if (c < 0x800) {
                n += 2;
            } else if (Character.isHighSurrogate(c)) {
                n += 4;
                i++;
            } else {
                n += 3;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ sending

    private static byte[] cstring(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        byte[] r = new byte[b.length + 1];
        System.arraycopy(b, 0, r, 0, b.length);
        return r;
    }

    private static PGStream streamOf(QueryExecutorImpl qe) throws SQLException {
        try {
            return (PGStream) PG_STREAM.get(qe);
        } catch (ReflectiveOperationException ex) {
            throw new SQLException("pgjdbc's stream is not accessible", ex);
        }
    }

    /**
     * Sends the statements (Parse, Bind with text parameters and binary bytea, Describe portal, Execute) and one Sync.
     * The connection is the results' until their ReadyForQuery.
     */
    static PgStreamResults send(PgConnectionHandle conn, List<Statement> statements, int timeoutSeconds) throws SQLException {
        var qe = (QueryExecutorImpl) conn.pg.getQueryExecutor();
        PGStream s = streamOf(qe);
        var results = new PgStreamResults(conn, qe, s, timeoutSeconds);
        try {
            for (Statement st : statements) {
                byte[] sql = cstring(st.sql());
                List<PgParams.Bound> params = st.parameters();
                int n = params.size();
                s.sendChar('P');
                s.sendInteger4(4 + 1 + sql.length + 2 + 4 * n);
                s.sendChar(0);
                s.send(sql);
                s.sendInteger2(n);
                for (PgParams.Bound b : params) s.sendInteger4(b == null ? Oid.UNSPECIFIED : b.bytes() != null ? Oid.BYTEA : b.oid());
                byte[][] values = new byte[n][];
                int length = 4 + 1 + 1 + 2 + 2 * n + 2 + 2;
                for (int i = 0; i < n; i++) {
                    PgParams.Bound b = params.get(i);
                    values[i] = b == null ? null : b.bytes() != null ? b.bytes() : b.text() == null ? null : b.text().getBytes(StandardCharsets.UTF_8);
                    length += 4 + (values[i] == null ? 0 : values[i].length);
                }
                s.sendChar('B');
                s.sendInteger4(length);
                s.sendChar(0);
                s.sendChar(0);
                s.sendInteger2(n);
                for (PgParams.Bound b : params) s.sendInteger2(b != null && b.bytes() != null ? 1 : 0);
                s.sendInteger2(n);
                for (byte[] v : values) {
                    if (v == null) {
                        s.sendInteger4(-1);
                    } else {
                        s.sendInteger4(v.length);
                        s.send(v);
                    }
                }
                s.sendInteger2(0);
                s.sendChar('D');
                s.sendInteger4(6);
                s.sendChar('P');
                s.sendChar(0);
                s.sendChar('E');
                s.sendInteger4(9);
                s.sendChar(0);
                s.sendInteger4(0);
            }
            s.sendChar('S');
            s.sendInteger4(4);
            s.flush();
        } catch (IOException ex) {
            results.failed();
            throw connectionFailure("Exception while writing to stream", ex);
        }
        if (results.timeoutNanos > 0) {
            long period = Math.max(50, Math.min(1000, results.timeoutNanos / 10_000_000L));
            results.watchdog = conn.every(period, results::checkTimeout);
        }
        return results;
    }

    private static SQLException connectionFailure(String message, IOException ex) {
        return new PSQLException(message, PSQLState.CONNECTION_FAILURE, ex);
    }

    // ------------------------------------------------------------------ reading

    /** Npgsql's command timeout applies to every read from the server: a read that waits longer cancels the command. */
    private void checkTimeout() {
        long d = deadline;
        if (d != 0 && System.nanoTime() - d >= 0) {
            deadline = 0;
            conn.readTimedOut();
        }
    }

    private void startRead() {
        if (timeoutNanos > 0) deadline = System.nanoTime() + timeoutNanos;
    }

    @Override
    public Res nextStatement() throws SQLException {
        startRead();
        try {
            while (!done) {
                int c = s.receiveChar();
                switch (c) {
                    case '1', '2', '3', 'n' -> s.receiveInteger4(); // ParseComplete, BindComplete, CloseComplete, NoData
                    case 'T' -> {
                        var r = new Res();
                        r.fields = receiveFields();
                        return r;
                    }
                    case 'C' -> {
                        var r = new Res();
                        r.tag = receiveCommandStatus();
                        return r;
                    }
                    case 'I' -> {
                        s.receiveInteger4();
                        var r = new Res();
                        r.tag = "EMPTY";
                        return r;
                    }
                    default -> handleOther(c);
                }
            }
            return null;
        } catch (IOException ex) {
            failed();
            throw connectionFailure("Exception while reading from stream", ex);
        } finally {
            deadline = 0;
        }
    }

    @Override
    public Tuple nextRow(Res r) throws SQLException {
        startRead();
        try {
            while (!done) {
                int c = s.receiveChar();
                switch (c) {
                    case 'D' -> {
                        return s.receiveTupleV3();
                    }
                    case 'C' -> {
                        r.tag = receiveCommandStatus();
                        return null;
                    }
                    case 's' -> {
                        s.receiveInteger4();
                        return null;
                    }
                    default -> handleOther(c);
                }
            }
            return null;
        } catch (IOException ex) {
            failed();
            throw connectionFailure("Exception while reading from stream", ex);
        } finally {
            deadline = 0;
        }
    }

    /** Messages that can come at any point: errors, notices, parameter statuses, notifications, ReadyForQuery. */
    private void handleOther(int c) throws IOException, SQLException {
        switch (c) {
            case 'E' -> {
                int len = s.receiveInteger4();
                EncodingPredictor.DecodeResult text = s.receiveErrorString(len - 4);
                var error = new PSQLException(new ServerErrorMessage(text));
                // the server skips the remaining statements up to the Sync and answers ReadyForQuery
                drain();
                throw error;
            }
            case 'N' -> {
                int len = s.receiveInteger4();
                conn.notice(new PSQLWarning(new ServerErrorMessage(s.receiveString(len - 4))));
            }
            case 'S' -> qe.receiveParameterStatus();
            case 'A' -> skipMessage();
            case 'Z' -> {
                if (s.receiveInteger4() != 5) throw new IOException("unexpected length of ReadyForQuery message");
                char status = (char) s.receiveChar();
                qe.setTransactionState(switch (status) {
                    case 'T' -> TransactionState.OPEN;
                    case 'E' -> TransactionState.FAILED;
                    default -> TransactionState.IDLE;
                });
                finished();
            }
            default -> throw new IOException("Unexpected PostgreSQL message '" + (char) c + "' while reading a result.");
        }
    }

    /** Reads to ReadyForQuery, discarding rows and further errors; notices and parameter statuses are processed. */
    private void drain() throws IOException, SQLException {
        while (!done) {
            int c = s.receiveChar();
            switch (c) {
                case 'E' -> {
                    int len = s.receiveInteger4();
                    s.receiveErrorString(len - 4);
                }
                case 'N', 'S', 'A', 'Z' -> handleOther(c);
                default -> skipMessage();
            }
        }
    }

    /** Reads to ReadyForQuery, discarding results and errors. */
    @Override
    public void consume() {
        while (!done) {
            try {
                drain();
            } catch (IOException ex) {
                failed();
            } catch (SQLException ignored) {
                // a parameter status pgjdbc rejects: read on
            }
        }
    }

    private void skipMessage() throws IOException {
        int len = s.receiveInteger4();
        if (len > 4) s.skip(len - 4);
    }

    private org.postgresql.core.Field[] receiveFields() throws IOException {
        s.receiveInteger4();
        int size = s.receiveInteger2();
        var fields = new org.postgresql.core.Field[size];
        for (int i = 0; i < size; i++) {
            String label = s.receiveCanonicalString();
            int tableOid = s.receiveInteger4();
            short position = (short) s.receiveInteger2();
            int typeOid = s.receiveInteger4();
            short typeLength = (short) s.receiveInteger2();
            int typeModifier = s.receiveInteger4();
            int format = s.receiveInteger2();
            fields[i] = new org.postgresql.core.Field(label, typeOid, typeLength, typeModifier, tableOid, position);
            fields[i].setFormat(format);
        }
        return fields;
    }

    private String receiveCommandStatus() throws IOException {
        int len = s.receiveInteger4();
        String status = s.receiveString(len - 5);
        s.receiveChar();
        return status;
    }

    // ------------------------------------------------------------------ end

    /** ReadyForQuery: the connection is free again. */
    private void finished() {
        done = true;
        stopWatchdog();
        conn.streamEnded(this);
    }

    /** The connection failed: it is closed, as Npgsql breaks a connector on an I/O error. */
    private void failed() {
        done = true;
        stopWatchdog();
        conn.streamFailed(this);
    }

    private void stopWatchdog() {
        deadline = 0;
        PgConnectionHandle.disarm(watchdog);
        watchdog = null;
    }

    @Override
    public void abandon() {
        if (done) return;
        done = true;
        stopWatchdog();
        conn.streamAbandoned(this);
    }
}
