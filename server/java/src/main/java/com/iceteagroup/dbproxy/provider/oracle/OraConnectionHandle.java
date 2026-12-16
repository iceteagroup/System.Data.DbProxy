// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.oracle;

import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.server.DbError;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** An ojdbc (thin) connection with the semantics of ODP.NET's OracleConnection (Oracle.ManagedDataAccess.Core). */
final class OraConnectionHandle extends ConnectionHandle {
    static final String EXCEPTION_TYPE = "Oracle.ManagedDataAccess.Client.OracleException";
    static final int E_FAIL = -2147467259;
    static final String COMPILATION_ERROR = "ORA-24344: A compilation error occurred while creating an object.\n"
            + "https://docs.oracle.com/error-help/db/ora-24344/";
    /** ojdbc's SQLWarning for a statement that completed with a compilation warning. */
    private static final int OJDBC_COMPILATION_WARNING = 17110;
    /** ojdbc errors of a lost or unusable connection. */
    private static final Set<Integer> BROKEN = Set.of(17002, 17008, 17401, 17410, 17447, 3113, 3114, 3135);

    final String dataSource;
    final String serverVersion;
    /** Offset (minutes) of DBTIMEZONE, in which TIMESTAMP WITH LOCAL TIME ZONE values travel. */
    int dbTzOffset;
    boolean inTransaction;
    volatile boolean broken;
    /** ODP.NET allows several open readers on a connection: each is its own cursor. */
    final Set<OraReader> readers = new LinkedHashSet<>();

    OraConnectionHandle(Connection c, String dataSource) throws SQLException {
        super(c);
        this.dataSource = dataSource;
        this.serverVersion = versionOf(c.getMetaData().getDatabaseProductVersion());
        // ODP.NET sets the session time zone to the machine's (TIMESTAMP WITH LOCAL TIME ZONE, SESSIONTIMEZONE)
        try (Statement s = c.createStatement()) {
            s.execute("ALTER SESSION SET TIME_ZONE = '" + java.util.TimeZone.getDefault().getID().replace("'", "''") + "'");
        } catch (SQLException ignored) {
            // unknown region: keep the database default
        }
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT DBTIMEZONE FROM DUAL")) {
            Matcher m = rs.next() ? Pattern.compile("^([+-])(\\d\\d):(\\d\\d)$").matcher(String.valueOf(rs.getString(1))) : null;
            dbTzOffset = m != null && m.matches()
                    ? (m.group(1).equals("-") ? -1 : 1) * (Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3))) : 0;
        } catch (SQLException ignored) {
            dbTzOffset = 0;
        }
    }

    private static final Pattern VERSION = Pattern.compile("(\\d+\\.\\d+\\.\\d+\\.\\d+\\.\\d+)");

    /** OracleConnection.ServerVersion: the version number of the banner. */
    static String versionOf(String banner) {
        if (banner == null) return "";
        Matcher m = VERSION.matcher(banner);
        String last = "";
        while (m.find()) last = m.group(1);
        return last;
    }

    @Override
    public String serverVersion() {
        return serverVersion;
    }

    @Override
    public String database() {
        return "";
    }

    @Override
    public String dataSource() {
        return dataSource;
    }

    void checkIdle() throws ProxyException {
        if (broken) throw ProxyException.invalidOperation("Connection must be open for this operation");
    }

    // ------------------------------------------------------------------ errors

    /** Message as ODP.NET shows it: the server text, one newline and the help URL. */
    static String oracleMessage(String message) {
        return message == null ? "" : message.replace("\n\nhttps://", "\nhttps://");
    }

    static DbError oracleError(int number, String message) {
        String text = oracleMessage(message);
        var e = new DbError(DbError.KIND_DATABASE, text);
        e.exceptionType = EXCEPTION_TYPE;
        e.errorCode = E_FAIL;
        e.number = number;
        var entry = new DbError();
        entry.message = text;
        entry.number = number;
        e.errors = List.of(entry);
        return e;
    }

    /** An ORA-nnnnn error ODP.NET raises itself (with Oracle's message text and help URL). */
    static DbError clientOracleError(int number, String text) {
        String code = String.format("%05d", number);
        return oracleError(number, "ORA-" + code + ": " + text + "\nhttps://docs.oracle.com/error-help/db/ora-" + code + "/");
    }

    static DbError cancelError() {
        return clientOracleError(1013, "User requested cancel of current operation.");
    }

    static DbError brokenError() {
        return clientOracleError(3113, "end-of-file on communication channel");
    }

    @Override
    public ProxyException translate(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof SQLException sql) {
            int code = sql.getErrorCode();
            if (code == 1013) {
                if (cancelByToken) return ProxyException.canceled("The operation was canceled.");
                return new ProxyException(cancelError());
            }
            // ojdbc checks the binds itself; the server would have refused the statement
            if (code == 17041) return new ProxyException(clientOracleError(1008, "value for bind variable placeholder  was not provided"));
            if (code == 17003) return new ProxyException(clientOracleError(1006, "Bind variable does not exist."));
            if (BROKEN.contains(code)) {
                broken = true;
                return new ProxyException(brokenError());
            }
            if (code > 0) return new ProxyException(oracleError(code, sql.getMessage()));
            broken = true;
            return new ProxyException(brokenError());
        }
        throw new IllegalStateException("Unexpected failure", t);
    }

    // ------------------------------------------------------------------ commands

    @Override
    public ProxyReader execute(CommandSpec command) throws Exception {
        checkIdle();
        String sql = command.text;
        List<ParamSpec> params = command.parameters;
        if (command.commandType == CommandSpec.STORED_PROCEDURE) {
            ParamSpec ret = null;
            var args = new ArrayList<ParamSpec>();
            for (ParamSpec p : params) {
                if (p.direction == ParamSpec.RETURN_VALUE && ret == null) ret = p;
                else if (p.direction != ParamSpec.RETURN_VALUE) args.add(p);
            }
            var marks = new ArrayList<String>();
            for (int i = 0; i < args.size(); i++) marks.add(":" + (i + 1 + (ret != null ? 1 : 0)));
            String call = sql.trim() + "(" + String.join(", ", marks) + ")";
            sql = ret != null ? "BEGIN :1 := " + call + "; END;" : "BEGIN " + call + "; END;";
            var ordered = new ArrayList<ParamSpec>();
            if (ret != null) ordered.add(ret);
            ordered.addAll(args);
            params = ordered;
        } else if (command.commandType == CommandSpec.TABLE_DIRECT) {
            sql = "SELECT * FROM " + sql;
        }
        // the parameters' types are checked before anything runs
        for (ParamSpec p : params) OraParams.typeOf(p);
        if (command.commandType != CommandSpec.STORED_PROCEDURE && !params.isEmpty() && !OraSql.hasPlaceholder(sql)) {
            // ODP.NET binds nothing when the statement has no placeholder
            params = List.of();
        }
        var reader = new OraReader(this, command, sql, params);
        synchronized (readers) {
            readers.add(reader);
        }
        try {
            reader.start();
        } catch (Exception ex) {
            reader.closeQuietly();
            throw ex;
        }
        return reader;
    }

    void removeReader(OraReader r) {
        synchronized (readers) {
            readers.remove(r);
        }
    }

    /** Raises the compilation warning of a statement as ODP.NET does (InfoMessage ORA-24344). */
    void collectWarnings(Statement s) {
        try {
            for (SQLWarning w = s.getWarnings(); w != null; w = w.getNextWarning()) {
                if (w.getErrorCode() == OJDBC_COMPILATION_WARNING || w.getErrorCode() == 24344) {
                    var d = new DbError(DbError.KIND_NOTICE, COMPILATION_ERROR);
                    d.number = 24344;
                    addNotice(d);
                    break;
                }
            }
            s.clearWarnings();
        } catch (SQLException ignored) {
            // the statement itself succeeded
        }
    }

    /** Runs a statement without results (transactions, savepoints). */
    void exec(String sql) throws SQLException, ProxyException {
        checkIdle();
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            s.execute(sql);
        }
    }

    // ------------------------------------------------------------------ transactions

    @Override
    public ProxyException nestedTransactionError() {
        return ProxyException.invalidOperation("ORA-50006: Connection is already part of a local or a distributed transaction");
    }

    @Override
    public TxInfo begin(int isolationLevel) throws Exception {
        checkIdle();
        if (inTransaction) throw nestedTransactionError();
        String sql;
        int level = isolationLevel;
        switch (isolationLevel) {
            case -1, 4096 -> {
                sql = "SET TRANSACTION ISOLATION LEVEL READ COMMITTED";
                level = 4096;
            }
            case 1048576 -> sql = "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE";
            default -> throw OraParams.argument("ORA-50002: IsolationLevel must be ReadCommitted or Serializable (Parameter 'isolationLevel')");
        }
        connection.setAutoCommit(false);
        try {
            exec(sql);
        } catch (SQLException | ProxyException ex) {
            connection.setAutoCommit(true);
            throw ex;
        }
        inTransaction = true;
        return new TxInfo(level, true);
    }

    @Override
    public void commit() throws Exception {
        checkIdle();
        try {
            connection.commit();
        } finally {
            inTransaction = false;
            restoreAutoCommit();
        }
    }

    @Override
    public void rollback() throws Exception {
        checkIdle();
        try {
            connection.rollback();
        } finally {
            inTransaction = false;
            restoreAutoCommit();
        }
    }

    private void restoreAutoCommit() {
        try {
            if (!connection.isClosed()) connection.setAutoCommit(true);
        } catch (SQLException ignored) {
            // the next statement reports the connection's state
        }
    }

    // ODP.NET runs savepoint statements in an anonymous block, with the name as given (unquoted)
    @Override
    public void rollbackTo(String savepoint) throws Exception {
        exec("BEGIN ROLLBACK TO SAVEPOINT " + savepoint + "; END;");
    }

    @Override
    public void save(String savepoint) throws Exception {
        exec("BEGIN SAVEPOINT " + savepoint + "; END;");
    }

    @Override
    public void release(String savepoint) {
        // OracleTransaction.Release does nothing
    }

    @Override
    public String changeDatabase(String database) throws Exception {
        checkIdle();
        throw ProxyException.clr("System.NotSupportedException", "Specified method is not supported.");
    }

    @Override
    public WireTable getSchema(String collection, List<String> restrictions) throws Exception {
        checkIdle();
        return OraSchema.getSchema(this, collection, restrictions);
    }

    @Override
    public void close() {
        List<OraReader> open;
        synchronized (readers) {
            open = new ArrayList<>(readers);
        }
        for (OraReader r : open) r.closeQuietly();
        super.close();
    }
}
