// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

import com.iceteagroup.dbproxy.server.DbError;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * One real database connection of a session, with the reference driver's semantics for commands, transactions,
 * schema, cancellation and errors. Operations are serialised by the session; {@link #cancel} may run concurrently.
 */
public abstract class ConnectionHandle implements AutoCloseable {
    private static final ScheduledExecutorService TIMER = Executors.newScheduledThreadPool(1, r -> {
        var t = new Thread(r, "dbproxy-command-timeout");
        t.setDaemon(true);
        return t;
    });

    protected Connection connection;
    private final List<DbError> notices = new ArrayList<>();

    /** Statement currently executing or owning the newest open reader (target of cancel). */
    public volatile Statement current;
    /** Cancellation state of the operation in progress. */
    protected volatile boolean cancelRequested;
    protected volatile boolean cancelByToken;
    protected volatile boolean timedOut;

    protected ConnectionHandle(Connection connection) {
        this.connection = connection;
    }

    public Connection connection() {
        return connection;
    }

    /** DbConnection.ServerVersion of the reference driver. */
    public abstract String serverVersion();

    /** DbConnection.Database. */
    public abstract String database() throws Exception;

    /** DbConnection.DataSource of the reference driver (only revealed when the target allows it). */
    public abstract String dataSource();

    /** Executes a command; the returned reader produces the results (NonQuery/Scalar are driven from it). */
    public abstract ProxyReader execute(CommandSpec command) throws Exception;

    /** Called when the session receives execute while a reader is open (the driver's busy-connection rule). */
    public void checkNotBusy(ProxyReader open, String openCommandText) throws ProxyException {
    }

    /** The transaction rule for a command without transaction while one is pending (SqlClient, Sqlite). */
    public void checkTransactionAssociation(boolean commandHasTransaction, boolean sessionHasTransaction) throws ProxyException {
    }

    /** Result of begin: the isolation level the real transaction reports and SupportsSavepoints. */
    public record TxInfo(int isolationLevel, boolean supportsSavepoints) {
    }

    /** Begins a transaction; {@code isolationLevel} is the System.Data.IsolationLevel value (-1 = Unspecified). */
    public abstract TxInfo begin(int isolationLevel) throws Exception;

    /** The error of BeginTransaction while a transaction is pending (the driver's nested-transaction rule). */
    public ProxyException nestedTransactionError() {
        return ProxyException.invalidOperation("Transactions may not be nested.");
    }

    public abstract void commit() throws Exception;

    public abstract void rollback() throws Exception;

    public abstract void rollbackTo(String savepoint) throws Exception;

    public abstract void save(String savepoint) throws Exception;

    public abstract void release(String savepoint) throws Exception;

    /** ChangeDatabase; returns the new DbConnection.Database. */
    public abstract String changeDatabase(String database) throws Exception;

    /** DbConnection.GetSchema(collection, restrictions); collection null = GetSchema(). */
    public abstract WireTable getSchema(String collection, List<String> restrictions) throws Exception;

    /** Maps a driver exception to the error the reference driver would raise. */
    public abstract ProxyException translate(Throwable t);

    // ------------------------------------------------------------------ notices

    protected void addNotice(DbError notice) {
        synchronized (notices) {
            notices.add(notice);
        }
    }

    /** Informational messages raised since the last call (PROTOCOL.md 8.3). */
    public List<DbError> drainNotices() {
        synchronized (notices) {
            if (notices.isEmpty()) return List.of();
            var list = new ArrayList<>(notices);
            notices.clear();
            return list;
        }
    }

    // ------------------------------------------------------------------ cancellation and timeouts

    /** Resets the cancellation state at the start of an operation. */
    public void beginOperation() {
        cancelRequested = false;
        cancelByToken = false;
        timedOut = false;
    }

    /** Cancels the running operation: mode 1 = DbCommand.Cancel(), 2 = cancellation token. Never fails. */
    public void cancel(int mode) {
        if (mode == 2) cancelByToken = true;
        cancelRequested = true;
        cancelRunning();
    }

    /** Interrupts the statement in progress (driver-specific). */
    protected void cancelRunning() {
        Statement s = current;
        if (s == null) return;
        try {
            s.cancel();
        } catch (Exception ignored) {
            // best effort, as with native drivers
        }
    }

    /** Arms the command timeout; returns a handle to disarm, or null for no timeout. */
    public ScheduledFuture<?> armTimeout(int seconds) {
        if (seconds <= 0) return null;
        return TIMER.schedule(() -> {
            timedOut = true;
            cancelRunning();
        }, seconds, TimeUnit.SECONDS);
    }

    public static void disarm(ScheduledFuture<?> timeout) {
        if (timeout != null) timeout.cancel(false);
    }

    /** Runs a task periodically on the timer thread (watchdogs); cancel the result with {@link #disarm}. */
    protected static ScheduledFuture<?> repeat(Runnable task, long periodMillis) {
        return TIMER.scheduleWithFixedDelay(task, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
    }

    public boolean wasTimedOut() {
        return timedOut;
    }

    public boolean wasCanceled() {
        return cancelRequested;
    }

    public boolean wasCanceledByToken() {
        return cancelByToken;
    }

    /** Closes the real connection (rolling back an open transaction first). */
    @Override
    public void close() {
        try {
            if (!connection.isClosed() && !connection.getAutoCommit()) connection.rollback();
        } catch (Exception ignored) {
            // the connection is going away anyway
        }
        try {
            connection.close();
        } catch (Exception ignored) {
            // nothing more to do
        }
    }
}
