// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlite;

import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.server.DbError;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteException;
import org.sqlite.core.SafeStmtPtr;

/** A sqlite-jdbc connection with Microsoft.Data.Sqlite semantics. */
final class SqliteConnectionHandle extends ConnectionHandle {
    static final int SERIALIZABLE = 1048576;
    private static final int READ_UNCOMMITTED = 256;

    final SqliteNative nat;
    final String dataSource;
    private final String version;
    private boolean readUncommitted;

    SqliteConnectionHandle(SQLiteConnection c, String dataSource) throws SQLException {
        super(c);
        this.nat = new SqliteNative(c);
        this.dataSource = dataSource;
        this.version = nat.libversion();
    }

    /** A failed sqlite3_* call: result code (possibly extended) and sqlite3_errmsg. */
    static final class SqliteFailure extends SQLException {
        private static final long serialVersionUID = 1L;
        final int rc;
        final String errmsg;

        SqliteFailure(int rc, String errmsg) {
            super(errmsg);
            this.rc = rc;
            this.errmsg = errmsg;
        }
    }

    /** The SqliteException of Microsoft.Data.Sqlite: "SQLite Error {rc}: '{errmsg}'.". */
    static ProxyException error(int rc, String errmsg) {
        int primary = rc & 0xFF;
        var e = new DbError(DbError.KIND_DATABASE, "SQLite Error " + primary + ": '" + errmsg + "'.");
        e.exceptionType = "Microsoft.Data.Sqlite.SqliteException";
        e.errorCode = -2147467259;
        e.number = primary;
        e.isTransient = primary == SqliteNative.SQLITE_BUSY || primary == SqliteNative.SQLITE_LOCKED;
        e.property("SqliteExtendedErrorCode", rc);
        return new ProxyException(e);
    }

    /** sqlite3_errmsg text inside sqlite-jdbc's message "[CODE] description (errmsg)". */
    static String rawMessage(SQLiteException e) {
        String m = e.getMessage();
        if (m == null) return "";
        String prefix = "[" + e.getResultCode().name() + "] " + e.getResultCode().message + " (";
        if (m.startsWith(prefix) && m.endsWith(")")) return m.substring(prefix.length(), m.length() - 1);
        return m;
    }

    /** Converts a sqlite-jdbc exception raised by a native call into the failure with the real errmsg. */
    SqliteFailure failure(SQLException ex) {
        if (ex instanceof SqliteFailure f) return f;
        if (ex instanceof SQLiteException se) {
            String msg = nat.errmsg();
            if (msg == null || msg.isEmpty() || msg.equals("not an error")) msg = rawMessage(se);
            return new SqliteFailure(se.getResultCode().code, msg);
        }
        return new SqliteFailure(1, ex.getMessage() == null ? "" : ex.getMessage());
    }

    @Override
    public ProxyException translate(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof SqliteFailure f) return error(f.rc, f.errmsg);
        if (t instanceof SQLiteException se) return error(se.getResultCode().code, rawMessage(se));
        if (t instanceof SQLException sql) return error(1, sql.getMessage() == null ? "" : sql.getMessage());
        throw new IllegalStateException("Unexpected failure", t);
    }

    @Override
    public String serverVersion() {
        return version;
    }

    @Override
    public String database() {
        return "main";
    }

    @Override
    public String dataSource() {
        return dataSource;
    }

    @Override
    protected void cancelRunning() {
        nat.interrupt();
    }

    // ------------------------------------------------------------------ commands

    @Override
    public void checkTransactionAssociation(boolean commandHasTransaction, boolean sessionHasTransaction) throws ProxyException {
        if (sessionHasTransaction && !commandHasTransaction) {
            throw ProxyException.invalidOperation("Execute requires the command to have a transaction object when the connection assigned to the "
                    + "command is in a pending local transaction. The Transaction property of the command has not been initialized.");
        }
    }

    @Override
    public ProxyReader execute(CommandSpec command) throws Exception {
        if (command.commandType != CommandSpec.TEXT) throw ProxyException.clr("System.ArgumentException", "The CommandType '" + command.commandType + "' is not supported.");
        int timeout = command.timeoutSeconds;
        nat.busyTimeout(timeout <= 0 ? Integer.MAX_VALUE : (int) Math.min(Integer.MAX_VALUE, timeout * 1000L));
        var reader = new SqliteReader(this, command);
        reader.start();
        return reader;
    }

    /** Runs one statement to completion (transaction control). */
    void exec(String sql) throws SQLException {
        SafeStmtPtr s;
        try {
            s = nat.prepare(sql);
        } catch (SQLException ex) {
            throw failure(ex);
        }
        try {
            int rc;
            while ((rc = nat.step(s)) == SqliteNative.SQLITE_ROW) {
                // discard rows
            }
            if (rc != SqliteNative.SQLITE_DONE) throw new SqliteFailure(rc, nat.errmsg());
        } finally {
            nat.close(s);
        }
    }

    // ------------------------------------------------------------------ transactions

    @Override
    public ProxyException nestedTransactionError() {
        return ProxyException.invalidOperation("SqliteConnection does not support nested transactions.");
    }

    @Override
    public TxInfo begin(int isolationLevel) throws Exception {
        switch (isolationLevel) {
            case -1, READ_UNCOMMITTED, 4096, 65536, SERIALIZABLE -> {
            }
            default -> throw ProxyException.clr("System.ArgumentException",
                    "The IsolationLevel '" + isolationName(isolationLevel) + "' is not supported by SQLite.");
        }
        if (isolationLevel == READ_UNCOMMITTED) {
            exec("PRAGMA read_uncommitted = 1;");
            readUncommitted = true;
            exec("BEGIN;");
        } else {
            exec("BEGIN IMMEDIATE;");
        }
        return new TxInfo(SERIALIZABLE, true);
    }

    static String isolationName(int level) {
        return switch (level) {
            case -1 -> "Unspecified";
            case 16 -> "Chaos";
            case 256 -> "ReadUncommitted";
            case 4096 -> "ReadCommitted";
            case 65536 -> "RepeatableRead";
            case 1048576 -> "Serializable";
            case 16777216 -> "Snapshot";
            default -> Integer.toString(level);
        };
    }

    private void endTransaction(String sql) throws SQLException {
        try {
            exec(sql);
        } finally {
            if (readUncommitted) {
                readUncommitted = false;
                try {
                    exec("PRAGMA read_uncommitted = 0;");
                } catch (SQLException ignored) {
                    // the transaction outcome is what matters
                }
            }
        }
    }

    @Override
    public void commit() throws Exception {
        endTransaction("COMMIT;");
    }

    @Override
    public void rollback() throws Exception {
        endTransaction("ROLLBACK;");
    }

    private static String quote(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    @Override
    public void rollbackTo(String savepoint) throws Exception {
        exec("ROLLBACK TO SAVEPOINT " + quote(savepoint) + ";");
    }

    @Override
    public void save(String savepoint) throws Exception {
        exec("SAVEPOINT " + quote(savepoint) + ";");
    }

    @Override
    public void release(String savepoint) throws Exception {
        exec("RELEASE SAVEPOINT " + quote(savepoint) + ";");
    }

    @Override
    public String changeDatabase(String database) throws Exception {
        throw ProxyException.clr("System.NotSupportedException", "Specified method is not supported.");
    }

    // ------------------------------------------------------------------ schema

    private static final String[] KEYWORDS = ("ABORT ACTION ADD AFTER ALL ALTER ALWAYS ANALYZE AND AS ASC ATTACH AUTOINCREMENT BEFORE BEGIN "
            + "BETWEEN BY CASCADE CASE CAST CHECK COLLATE COLUMN COMMIT CONFLICT CONSTRAINT CREATE CROSS CURRENT CURRENT_DATE CURRENT_TIME "
            + "CURRENT_TIMESTAMP DATABASE DEFAULT DEFERRABLE DEFERRED DELETE DESC DETACH DISTINCT DO DROP EACH ELSE END ESCAPE EXCEPT EXCLUDE "
            + "EXCLUSIVE EXISTS EXPLAIN FAIL FILTER FIRST FOLLOWING FOR FOREIGN FROM FULL GENERATED GLOB GROUP GROUPS HAVING IF IGNORE "
            + "IMMEDIATE IN INDEX INDEXED INITIALLY INNER INSERT INSTEAD INTERSECT INTO IS ISNULL JOIN KEY LAST LEFT LIKE LIMIT MATCH "
            + "MATERIALIZED NATURAL NO NOT NOTHING NOTNULL NULL NULLS OF OFFSET ON OR ORDER OTHERS OUTER OVER PARTITION PLAN PRAGMA PRECEDING "
            + "PRIMARY QUERY RAISE RANGE RECURSIVE REFERENCES REGEXP REINDEX RELEASE RENAME REPLACE RESTRICT RETURNING RIGHT ROLLBACK ROW ROWS "
            + "SAVEPOINT SELECT SET TABLE TEMP TEMPORARY THEN TIES TO TRANSACTION TRIGGER UNBOUNDED UNION UNIQUE UPDATE USING VACUUM VALUES "
            + "VIEW VIRTUAL WHEN WHERE WINDOW WITH WITHOUT").split(" ");

    @Override
    public WireTable getSchema(String collection, List<String> restrictions) throws Exception {
        String name = collection == null ? "MetaDataCollections" : collection;
        if (restrictions != null && !restrictions.isEmpty()) {
            throw ProxyException.clr("System.ArgumentException", "The collection '" + name + "' does not support restrictions.");
        }
        switch (name.toLowerCase(Locale.ROOT)) {
            case "metadatacollections" -> {
                var t = new WireTable("MetaDataCollections").column("CollectionName", "System.String")
                        .column("NumberOfRestrictions", "System.Int32").column("NumberOfIdentifierParts", "System.Int32");
                t.addRow("MetaDataCollections", 0, 0);
                t.addRow("ReservedWords", 0, 0);
                return t;
            }
            case "reservedwords" -> {
                var t = new WireTable("ReservedWords").column("ReservedWord", "System.String");
                for (String k : KEYWORDS) t.addRow(k);
                return t;
            }
            default -> throw ProxyException.clr("System.ArgumentException", "The requested collection (" + name + ") is not defined.");
        }
    }
}
