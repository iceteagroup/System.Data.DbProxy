// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlite;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.SQLException;
import org.sqlite.SQLiteConnection;
import org.sqlite.core.DB;
import org.sqlite.core.SafeStmtPtr;

/**
 * Direct access to the sqlite3_* functions that sqlite-jdbc wraps, so that statements are prepared, bound, stepped
 * and read exactly as Microsoft.Data.Sqlite does it (one statement at a time, binding by parameter index, the
 * storage class of each value). A few of the functions are not public in sqlite-jdbc and are reached by reflection.
 */
final class SqliteNative {
    // SQLite result codes and fundamental datatypes
    static final int SQLITE_OK = 0;
    static final int SQLITE_BUSY = 5;
    static final int SQLITE_LOCKED = 6;
    static final int SQLITE_ROW = 100;
    static final int SQLITE_DONE = 101;
    static final int SQLITE_INTEGER = 1;
    static final int SQLITE_FLOAT = 2;
    static final int SQLITE_TEXT = 3;
    static final int SQLITE_BLOB = 4;
    static final int SQLITE_NULL = 5;

    private static final Method PREPARE;
    private static final Method ERRMSG;
    private static final Method BIND_NULL;
    private static final Method BIND_LONG;
    private static final Method BIND_DOUBLE;
    private static final Method BIND_TEXT;
    private static final Method BIND_BLOB;
    private static final Method BIND_PARAMETER_COUNT;

    static {
        try {
            Class<?> nativeDb = Class.forName("org.sqlite.core.NativeDB");
            PREPARE = accessible(DB.class.getDeclaredMethod("prepare", String.class));
            ERRMSG = accessible(nativeDb.getDeclaredMethod("errmsg"));
            BIND_NULL = accessible(nativeDb.getDeclaredMethod("bind_null", long.class, int.class));
            BIND_LONG = accessible(nativeDb.getDeclaredMethod("bind_long", long.class, int.class, long.class));
            BIND_DOUBLE = accessible(nativeDb.getDeclaredMethod("bind_double", long.class, int.class, double.class));
            BIND_TEXT = accessible(nativeDb.getDeclaredMethod("bind_text", long.class, int.class, String.class));
            BIND_BLOB = accessible(nativeDb.getDeclaredMethod("bind_blob", long.class, int.class, byte[].class));
            BIND_PARAMETER_COUNT = accessible(nativeDb.getDeclaredMethod("bind_parameter_count", long.class));
        } catch (ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static Method accessible(Method m) {
        m.setAccessible(true);
        return m;
    }

    final DB db;

    SqliteNative(SQLiteConnection connection) {
        this.db = connection.getDatabase();
    }

    private Object invoke(Method m, Object... args) throws SQLException {
        try {
            return m.invoke(db, args);
        } catch (InvocationTargetException ex) {
            if (ex.getCause() instanceof SQLException sql) throw sql;
            if (ex.getCause() instanceof RuntimeException re) throw re;
            throw new IllegalStateException(ex.getCause());
        } catch (IllegalAccessException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** sqlite3_prepare_v2 of the first statement of the text (throws SQLiteException with the SQLite error). */
    SafeStmtPtr prepare(String sql) throws SQLException {
        return (SafeStmtPtr) invoke(PREPARE, sql);
    }

    String errmsg() {
        try {
            return (String) invoke(ERRMSG);
        } catch (SQLException ex) {
            return ex.getMessage();
        }
    }

    String libversion() throws SQLException {
        return db.libversion();
    }

    long changes() throws SQLException {
        return db.changes();
    }

    void interrupt() {
        try {
            db.interrupt();
        } catch (SQLException ignored) {
            // nothing to interrupt
        }
    }

    void busyTimeout(int millis) throws SQLException {
        db.busy_timeout(millis);
    }

    int step(SafeStmtPtr s) throws SQLException {
        return s.safeRunInt((d, p) -> d.step(p));
    }

    int reset(SafeStmtPtr s) throws SQLException {
        return s.safeRunInt((d, p) -> d.reset(p));
    }

    int columnCount(SafeStmtPtr s) throws SQLException {
        return s.safeRunInt((d, p) -> d.column_count(p));
    }

    int columnType(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRunInt((d, p) -> d.column_type(p, col));
    }

    String columnDecltype(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRun((d, p) -> d.column_decltype(p, col));
    }

    String columnName(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRun((d, p) -> d.column_name(p, col));
    }

    String columnTableName(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRun((d, p) -> d.column_table_name(p, col));
    }

    long columnLong(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRunLong((d, p) -> d.column_long(p, col));
    }

    double columnDouble(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRunDouble((d, p) -> d.column_double(p, col));
    }

    String columnText(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRun((d, p) -> d.column_text(p, col));
    }

    byte[] columnBlob(SafeStmtPtr s, int col) throws SQLException {
        return s.safeRun((d, p) -> d.column_blob(p, col));
    }

    int bindParameterCount(SafeStmtPtr s) throws SQLException {
        return s.safeRunInt((d, p) -> (Integer) invoke(BIND_PARAMETER_COUNT, p));
    }

    int bindNull(SafeStmtPtr s, int index) throws SQLException {
        return s.safeRunInt((d, p) -> (Integer) invoke(BIND_NULL, p, index));
    }

    int bindLong(SafeStmtPtr s, int index, long v) throws SQLException {
        return s.safeRunInt((d, p) -> (Integer) invoke(BIND_LONG, p, index, v));
    }

    int bindDouble(SafeStmtPtr s, int index, double v) throws SQLException {
        return s.safeRunInt((d, p) -> (Integer) invoke(BIND_DOUBLE, p, index, v));
    }

    int bindText(SafeStmtPtr s, int index, String v) throws SQLException {
        return s.safeRunInt((d, p) -> (Integer) invoke(BIND_TEXT, p, index, v));
    }

    int bindBlob(SafeStmtPtr s, int index, byte[] v) throws SQLException {
        return s.safeRunInt((d, p) -> (Integer) invoke(BIND_BLOB, p, index, v));
    }

    boolean[][] columnMetadata(SafeStmtPtr s) throws SQLException {
        return s.safeRun((d, p) -> {
            try {
                Method m = d.getClass().getDeclaredMethod("column_metadata", long.class);
                m.setAccessible(true);
                return (boolean[][]) m.invoke(d, p);
            } catch (ReflectiveOperationException ex) {
                return null;
            }
        });
    }

    void close(SafeStmtPtr s) {
        try {
            s.close();
        } catch (SQLException ignored) {
            // finalising a statement reports the last error again; it was handled already
        }
    }
}
