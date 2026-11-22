// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlserver;

import com.microsoft.sqlserver.jdbc.SQLServerError;
import com.microsoft.sqlserver.jdbc.SQLServerException;
import com.microsoft.sqlserver.jdbc.SQLServerWarning;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.provider.sqlserver.MsParams.SqlType;
import com.iceteagroup.dbproxy.server.DbError;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** A mssql-jdbc connection with Microsoft.Data.SqlClient semantics. */
final class MsConnectionHandle extends ConnectionHandle {
    static final int SQL_ERROR_CODE = -2146232060;
    private static final Set<Integer> TRANSIENT = Set.of(1205, 4060, 4221, 40143, 40197, 40501, 40540, 40613, 42108, 42109, 49918, 49919,
            49920, 10928, 10929, 10053, 10054, 10060, 233, 64, 20, 121);

    private final String dataSource;
    private final String version;

    MsConnectionHandle(Connection c, String dataSource) throws SQLException {
        super(c);
        this.dataSource = dataSource;
        this.version = c.getMetaData().getDatabaseProductVersion();
    }

    @Override
    public String serverVersion() {
        return version;
    }

    @Override
    public String database() throws Exception {
        return connection.getCatalog();
    }

    @Override
    public String dataSource() {
        return dataSource;
    }

    // ------------------------------------------------------------------ errors and notices

    /** One SqlError. */
    static DbError sqlError(SQLServerError e) {
        var d = new DbError();
        d.message = e.getErrorMessage();
        d.number = e.getErrorNumber();
        d.state = (int) e.getErrorState();
        d.errorClass = (int) e.getErrorSeverity();
        d.server = e.getServerName();
        d.procedure = e.getProcedureName() == null ? "" : e.getProcedureName();
        d.lineNumber = (int) e.getLineNumber();
        return d;
    }

    /** A SqlException made of SqlErrors: Number/State/Class/... of the first, Message = all messages joined. */
    static DbError sqlException(List<DbError> errors) {
        DbError first = errors.get(0);
        var e = new DbError(DbError.KIND_DATABASE, null);
        var sb = new StringBuilder();
        for (DbError x : errors) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(x.message);
        }
        e.message = sb.toString();
        e.exceptionType = "Microsoft.Data.SqlClient.SqlException";
        e.errorCode = SQL_ERROR_CODE;
        e.number = first.number;
        e.state = first.state;
        e.errorClass = first.errorClass;
        e.server = first.server;
        e.procedure = first.procedure;
        e.lineNumber = first.lineNumber;
        e.isTransient = TRANSIENT.contains(first.number);
        e.errors = errors;
        return e;
    }

    static DbError simpleError(int number, int errorClass, String message, String server) {
        var d = new DbError();
        d.message = message;
        d.number = number;
        d.state = 0;
        d.errorClass = errorClass;
        d.server = server;
        d.procedure = "";
        d.lineNumber = 0;
        return d;
    }

    /** Warnings of a statement: notices, except the info messages SqlClient folds into the exception being raised. */
    List<DbError> drainWarnings(Statement s, boolean failing) {
        var folded = new ArrayList<DbError>();
        try {
            SQLWarning w = s.getWarnings();
            while (w != null) {
                DbError d = warning(w);
                if (failing && d.number != null && d.number == 3621) folded.add(d);
                else addNotice(notice(d));
                w = w.getNextWarning();
            }
            s.clearWarnings();
        } catch (SQLException ignored) {
            // the statement is gone
        }
        return folded;
    }

    private static DbError notice(DbError d) {
        d.kind = DbError.KIND_NOTICE;
        return d;
    }

    private static DbError warning(SQLWarning w) {
        if (w instanceof SQLServerWarning sw && sw.getSQLServerError() != null) return sqlError(sw.getSQLServerError());
        var d = new DbError();
        d.message = w.getMessage();
        d.number = w.getErrorCode();
        d.state = 0;
        d.errorClass = 0;
        return d;
    }

    String serverName() {
        return null;
    }

    @Override
    public ProxyException translate(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        if (timedOut) {
            var d = simpleError(-2, 11, "Execution Timeout Expired.  The timeout period elapsed prior to completion of the operation or the server is not responding.", null);
            return new ProxyException(sqlException(new ArrayList<>(List.of(d))));
        }
        if (cancelRequested) {
            var a = simpleError(0, 11, "A severe error occurred on the current command.  The results, if any, should be discarded.", null);
            var b = simpleError(0, 11, "Operation cancelled by user.", null);
            return new ProxyException(sqlException(new ArrayList<>(List.of(a, b))));
        }
        if (t instanceof SQLException sql) {
            var errors = new ArrayList<DbError>();
            for (SQLException x = sql; x != null; x = x.getNextException()) {
                if (x instanceof SQLServerException se && se.getSQLServerError() != null) errors.add(sqlError(se.getSQLServerError()));
            }
            if (t instanceof MsFailure f) errors.addAll(f.folded);
            if (errors.isEmpty()) {
                errors.add(simpleError(0, 20, sql.getMessage() == null ? "A transport-level error has occurred." : sql.getMessage(), null));
            }
            return new ProxyException(sqlException(errors));
        }
        throw new IllegalStateException("Unexpected failure", t);
    }

    /** A driver exception with the info messages that belong to it. */
    static final class MsFailure extends SQLException {
        private static final long serialVersionUID = 1L;
        final transient List<DbError> folded;

        MsFailure(SQLException cause, List<DbError> folded) {
            super(cause.getMessage(), cause.getSQLState(), cause.getErrorCode(), cause);
            this.folded = folded;
            setNextException(cause);
        }
    }

    // ------------------------------------------------------------------ commands

    @Override
    public void checkNotBusy(ProxyReader open, String openCommandText) throws ProxyException {
        throw ProxyException.invalidOperation("There is already an open DataReader associated with this Connection which must be closed first.");
    }

    @Override
    public void checkTransactionAssociation(boolean commandHasTransaction, boolean sessionHasTransaction) throws ProxyException {
        if (sessionHasTransaction && !commandHasTransaction) {
            throw ProxyException.invalidOperation("ExecuteReader requires the command to have a transaction when the connection assigned to the "
                    + "command is in a pending local transaction.  The Transaction property of the command has not been initialized.");
        }
    }

    @Override
    public ProxyReader execute(CommandSpec command) throws Exception {
        Statement statement;
        List<ParamSpec> outputs = new ArrayList<>();
        List<SqlType> outputTypes = new ArrayList<>();
        List<Integer> outputIndexes = new ArrayList<>();
        boolean schemaOnly = command.has(CommandSpec.SCHEMA_ONLY);
        if (command.has(CommandSpec.KEY_INFO)) browseMode(true);
        if (schemaOnly) runSilently("SET FMTONLY ON");
        try {
            if (command.commandType == CommandSpec.STORED_PROCEDURE) {
                ParamSpec ret = null;
                var inputs = new ArrayList<ParamSpec>();
                for (ParamSpec p : command.parameters) {
                    if (p.direction == ParamSpec.RETURN_VALUE) ret = p;
                    else inputs.add(p);
                }
                var sb = new StringBuilder("{");
                if (ret != null) sb.append("? = ");
                sb.append("call ").append(command.text).append('(');
                for (int i = 0; i < inputs.size(); i++) sb.append(i == 0 ? "?" : ", ?");
                sb.append(")}");
                CallableStatement cs = connection.prepareCall(sb.toString());
                int index = 1;
                if (ret != null) {
                    cs.registerOutParameter(index, java.sql.Types.INTEGER);
                    outputs.add(ret);
                    outputTypes.add(SqlType.INT);
                    outputIndexes.add(index);
                    index++;
                }
                for (ParamSpec p : inputs) {
                    SqlType t = MsParams.typeOf(p);
                    if (p.direction != ParamSpec.OUTPUT) MsParams.bind(cs, index, p, t);
                    if (p.direction != ParamSpec.INPUT) {
                        cs.registerOutParameter(index, MsParams.jdbcType(t));
                        outputs.add(p);
                        outputTypes.add(t);
                        outputIndexes.add(index);
                    }
                    index++;
                }
                statement = cs;
            } else if (command.parameters.isEmpty()) {
                Statement s = connection.createStatement();
                s.setEscapeProcessing(false);
                statement = s;
            } else {
                // SqlClient: sp_executesql @stmt, @params, values (one RPC; variables declared in the text stay untouched)
                var decl = new StringBuilder();
                var types = new ArrayList<SqlType>();
                for (ParamSpec p : command.parameters) {
                    SqlType t = MsParams.typeOf(p);
                    types.add(t);
                    if (decl.length() > 0) decl.append(',');
                    decl.append(MsParams.declaration(p, t));
                }
                var call = new StringBuilder("{call sp_executesql(?, ?");
                var sent = new ArrayList<ParamSpec>();
                for (ParamSpec p : command.parameters) {
                    // A parameter whose Value is null is not sent: sp_executesql reports it as not supplied.
                    if (!p.hasValue && p.direction == ParamSpec.INPUT) break;
                    sent.add(p);
                    call.append(", ?");
                }
                call.append(")}");
                CallableStatement cs = connection.prepareCall(call.toString());
                String text = command.commandType == CommandSpec.TABLE_DIRECT ? "SELECT * FROM " + command.text : command.text;
                cs.setNString(1, text);
                cs.setNString(2, decl.toString());
                for (int i = 0; i < sent.size(); i++) {
                    ParamSpec p = sent.get(i);
                    SqlType t = types.get(i);
                    int index = i + 3;
                    if (p.direction != ParamSpec.OUTPUT) MsParams.bind(cs, index, p, t);
                    if (p.direction != ParamSpec.INPUT) {
                        if (p.direction == ParamSpec.OUTPUT) cs.setNull(index, MsParams.jdbcType(t));
                        cs.registerOutParameter(index, MsParams.jdbcType(t));
                        outputs.add(p);
                        outputTypes.add(t);
                        outputIndexes.add(index);
                    }
                }
                statement = cs;
            }
            var reader = new MsReader(this, command, statement, outputs, outputTypes, outputIndexes);
            reader.start();
            return reader;
        } finally {
            if (schemaOnly) runSilently("SET FMTONLY OFF");
        }
    }

    /** SqlClient sends SET NO_BROWSETABLE ON for KeyInfo and resets it when the reader closes. */
    void browseMode(boolean on) {
        try {
            runSilently(on ? "SET NO_BROWSETABLE ON" : "SET NO_BROWSETABLE OFF");
        } catch (SQLException ignored) {
            // the command reports its own errors
        }
    }

    private void runSilently(String sql) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.execute(sql);
        }
    }

    /** Runs a statement for transaction control; errors are those of SqlClient. */
    private void exec(String sql) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            try {
                s.execute(sql);
                while (s.getMoreResults() || s.getUpdateCount() != -1) {
                    // drain
                }
            } catch (SQLException ex) {
                throw new MsFailure(ex, drainWarnings(s, true));
            }
            drainWarnings(s, false);
        }
    }

    // ------------------------------------------------------------------ transactions

    @Override
    public ProxyException nestedTransactionError() {
        return ProxyException.invalidOperation("SqlConnection does not support parallel transactions.");
    }

    @Override
    public TxInfo begin(int isolationLevel) throws Exception {
        String level = switch (isolationLevel) {
            case -1 -> null;
            case 256 -> "READ UNCOMMITTED";
            case 4096 -> "READ COMMITTED";
            case 65536 -> "REPEATABLE READ";
            case 1048576 -> "SERIALIZABLE";
            case 16777216 -> "SNAPSHOT";
            default -> throw ProxyException.clr("System.ArgumentOutOfRangeException",
                    "The IsolationLevel enumeration value, " + isolationLevel + ", is not supported by the .Net Framework SqlClient Data Provider.");
        };
        exec((level == null ? "" : "SET TRANSACTION ISOLATION LEVEL " + level + "; ") + "BEGIN TRANSACTION");
        return new TxInfo(isolationLevel == -1 ? 4096 : isolationLevel, false);
    }

    @Override
    public void commit() throws Exception {
        exec("COMMIT TRANSACTION");
    }

    @Override
    public void rollback() throws Exception {
        exec("IF @@TRANCOUNT > 0 ROLLBACK TRANSACTION");
    }

    private static String quote(String name) {
        return "[" + name.replace("]", "]]") + "]";
    }

    @Override
    public void rollbackTo(String savepoint) throws Exception {
        exec("ROLLBACK TRANSACTION " + quote(savepoint));
    }

    @Override
    public void save(String savepoint) throws Exception {
        exec("SAVE TRANSACTION " + quote(savepoint));
    }

    @Override
    public void release(String savepoint) {
        // SqlTransaction.Release is a no-op
    }

    @Override
    public String changeDatabase(String database) throws Exception {
        connection.setCatalog(database);
        connection.clearWarnings();
        return connection.getCatalog();
    }

    @Override
    public WireTable getSchema(String collection, List<String> restrictions) throws Exception {
        return MsSchema.getSchema(this, collection, restrictions);
    }
}
