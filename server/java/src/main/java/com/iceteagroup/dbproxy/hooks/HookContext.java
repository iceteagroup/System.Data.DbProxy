// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything a hook sees and can change for one operation (docs/HOOKS.md).
 * <p>Before: change the input ({@link #command()}, {@link #openRequest()}, {@link #setIsolationLevel}, …); take over by
 * {@link #setHandled(boolean) setHandled(true)} (with {@link #setResult} where the operation has a result); or refuse
 * with {@link #reject} (or by throwing). The first handler that takes over or refuses ends the Before chain.</p>
 * <p>After: runs for every outcome. {@link #result()} holds what the operation produced and may be replaced;
 * {@link #exception()} holds its failure (or rejection) and may be replaced, set (to cancel a successful operation)
 * or cleared (to turn a failure into a success, with a result). {@code setHandled(true)} ends the After chain.</p>
 * <p>Whatever {@link #exception()} holds at the end is sent to the client; nothing escapes the service.</p>
 */
public final class HookContext {
    private final DbProxyOperation operation;
    private HookPhase phase = HookPhase.BEFORE;
    private final Object httpRequest;
    private final String clientAddress;

    private String targetName;
    private TargetConfig target;
    private String sessionId;
    private String userName;
    private Map<String, Object> sessionItems = new HashMap<>();
    private Connection connection;
    private int transactionId;

    private OpenRequest openRequest;
    private HookCommand command;
    private ExecuteMode executeMode;
    private int behavior;
    private ProxyReader reader;
    private int isolationLevel = IsolationLevel.UNSPECIFIED.value();
    private String savepointName;
    private String databaseName;
    private String schemaCollection;
    private List<String> schemaRestrictions;
    private int cancelMode;
    private String sessionEndReason;

    private boolean handled;
    private Object result;
    private Throwable exception;

    public HookContext(DbProxyOperation operation, Object httpRequest, String clientAddress) {
        this.operation = operation;
        this.httpRequest = httpRequest;
        this.clientAddress = clientAddress;
    }

    // ------------------------------------------------------------ identity

    public DbProxyOperation operation() {
        return operation;
    }

    public HookPhase phase() {
        return phase;
    }

    public void setPhase(HookPhase phase) {
        this.phase = phase;
    }

    /**
     * The HTTP request: a {@code com.sun.net.httpserver.HttpExchange} (standalone server) or a
     * {@code jakarta.servlet.http.HttpServletRequest} (filter); null for SESSION_ENDED raised by the idle sweeper or
     * shutdown.
     */
    public Object httpRequest() {
        return httpRequest;
    }

    /** The client's address (the forwarded address behind a trusted proxy). */
    public String clientAddress() {
        return clientAddress;
    }

    /** The target of the session (for OPEN: the requested target while it is a configured one). */
    public String targetName() {
        return targetName;
    }

    public TargetConfig target() {
        return target;
    }

    public void setTarget(String name, TargetConfig target) {
        this.targetName = name;
        this.target = target;
    }

    /** First 8 hex digits of the session id (diagnostics); null before OPEN succeeded. */
    public String sessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    /** The database user that opened the session. */
    public String userName() {
        return userName;
    }

    public void setUserName(String userName) {
        this.userName = userName;
    }

    /** State that lives as long as the session (set it in OPEN hooks, read it in later operations). */
    public Map<String, Object> sessionItems() {
        return sessionItems;
    }

    public void setSessionItems(Map<String, Object> sessionItems) {
        this.sessionItems = sessionItems;
    }

    /** The real JDBC connection (after OPEN succeeded; for OPEN in the After phase). */
    public Connection connection() {
        return connection;
    }

    public void setConnection(Connection connection) {
        this.connection = connection;
    }

    /** Whether the session has a pending transaction. */
    public boolean inTransaction() {
        return transactionId != 0;
    }

    /** The protocol id of the session's transaction (0 = none). */
    public int transactionId() {
        return transactionId;
    }

    public void setTransactionId(int transactionId) {
        this.transactionId = transactionId;
    }

    // ------------------------------------------------------------ input

    /** OPEN: the request (Before-handlers may change it, including the target: routing). */
    public OpenRequest openRequest() {
        return openRequest;
    }

    public void setOpenRequest(OpenRequest openRequest) {
        this.openRequest = openRequest;
    }

    /** EXECUTE: the command (Before-handlers may change it); also visible to FETCH, NEXT_RESULT, CLOSE_READER, READER_SCHEMA. */
    public HookCommand command() {
        return command;
    }

    public void setCommand(HookCommand command) {
        this.command = command;
    }

    public ExecuteMode executeMode() {
        return executeMode;
    }

    public void setExecuteMode(ExecuteMode executeMode) {
        this.executeMode = executeMode;
    }

    /** EXECUTE in reader mode: System.Data.CommandBehavior flags (Before-handlers may change them). */
    public int behavior() {
        return behavior;
    }

    public void setBehavior(int behavior) {
        this.behavior = behavior;
    }

    /** FETCH, NEXT_RESULT, CLOSE_READER, READER_SCHEMA: the open reader. */
    public ProxyReader reader() {
        return reader;
    }

    public void setReader(ProxyReader reader) {
        this.reader = reader;
    }

    /** BEGIN_TRANSACTION: the requested System.Data.IsolationLevel value (Before-handlers may change it). */
    public int isolationLevel() {
        return isolationLevel;
    }

    public void setIsolationLevel(int isolationLevel) {
        this.isolationLevel = isolationLevel;
    }

    public void setIsolationLevel(IsolationLevel level) {
        this.isolationLevel = level.value();
    }

    /** SAVEPOINT and ROLLBACK to a savepoint: the savepoint name. */
    public String savepointName() {
        return savepointName;
    }

    public void setSavepointName(String savepointName) {
        this.savepointName = savepointName;
    }

    /** CHANGE_DATABASE: the requested database (Before-handlers may change it). */
    public String databaseName() {
        return databaseName;
    }

    public void setDatabaseName(String databaseName) {
        this.databaseName = databaseName;
    }

    /** GET_SCHEMA: the collection (null = GetSchema()) and restrictions (Before-handlers may change them). */
    public String schemaCollection() {
        return schemaCollection;
    }

    public void setSchemaCollection(String schemaCollection) {
        this.schemaCollection = schemaCollection;
    }

    public List<String> schemaRestrictions() {
        return schemaRestrictions;
    }

    public void setSchemaRestrictions(List<String> schemaRestrictions) {
        this.schemaRestrictions = schemaRestrictions;
    }

    /** CANCEL: 1 = DbCommand.Cancel(), 2 = cancellation token. */
    public int cancelMode() {
        return cancelMode;
    }

    public void setCancelMode(int cancelMode) {
        this.cancelMode = cancelMode;
    }

    /** SESSION_ENDED: why ("closed by client", "idle timeout", "server shutdown"). */
    public String sessionEndReason() {
        return sessionEndReason;
    }

    public void setSessionEndReason(String sessionEndReason) {
        this.sessionEndReason = sessionEndReason;
    }

    // ------------------------------------------------------------ outcome

    /** Before: take over (the service does not run the operation). After: stop the remaining After-handlers. */
    public boolean handled() {
        return handled;
    }

    public void setHandled(boolean handled) {
        this.handled = handled;
    }

    /**
     * The operation's result. OPEN: the {@code ConnectionHandle} (a take-over may supply an open
     * {@link java.sql.Connection}); EXECUTE: NON_QUERY an {@link Integer}, SCALAR the value (null = no rows), READER a
     * {@link ProxyReader} (for example a {@link SyntheticReader}); BEGIN_TRANSACTION: a
     * {@code ConnectionHandle.TxInfo}; GET_SCHEMA and READER_SCHEMA: a {@code WireTable} (column schema: a
     * {@code List<ColumnInfo>}); CHANGE_DATABASE: the new database name. Other operations: null.
     */
    public Object result() {
        return result;
    }

    public void setResult(Object result) {
        this.result = result;
    }

    /** The failure of the operation, or the rejection; sent to the client. */
    public Throwable exception() {
        return exception;
    }

    public void setException(Throwable exception) {
        this.exception = exception;
    }

    /** Refuses the operation: the client receives a DbProxyException of kind "rejected" with this message. */
    public void reject(String message) {
        reject(message, 0, null);
    }

    /** Refuses the operation with a number and an SQLSTATE for the client's DbProxyException. */
    public void reject(String message, int number, String sqlState) {
        this.exception = new DbProxyRejectedException(message, number, sqlState);
    }
}
