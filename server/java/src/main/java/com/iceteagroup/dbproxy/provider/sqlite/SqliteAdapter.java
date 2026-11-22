// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlite;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ProviderAdapter;
import com.iceteagroup.dbproxy.server.ProxyException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteException;

/** SQLite through sqlite-jdbc, emulating Microsoft.Data.Sqlite. */
public final class SqliteAdapter extends ProviderAdapter {
    public SqliteAdapter() {
        // Microsoft.Data.Sqlite keywords a target may let clients pass through.
        keyword("Foreign Keys", (s, v) -> s.properties.setProperty("foreign_keys", Boolean.toString(parseBool(v))), "ForeignKeys");
        keyword("Recursive Triggers", (s, v) -> s.properties.setProperty("recursive_triggers", Boolean.toString(parseBool(v))), "RecursiveTriggers");
        keyword("Default Timeout", (s, v) -> s.emulation.put("Default Timeout", v), "DefaultTimeout", "Command Timeout");
        keyword("Pooling", (s, v) -> {
        });
        keyword("Cache", (s, v) -> s.properties.setProperty("shared_cache", Boolean.toString("shared".equalsIgnoreCase(v.trim()))));
    }

    static boolean parseBool(String v) {
        String t = v.trim();
        return t.equalsIgnoreCase("true") || t.equalsIgnoreCase("yes") || t.equals("1");
    }

    @Override
    public String name() {
        return TargetConfig.SQLITE;
    }

    @Override
    protected boolean canCreateBatch() {
        return false;
    }

    @Override
    public ConnectionHandle adopt(TargetConfig target, Connection c) throws Exception {
        return new SqliteConnectionHandle(c.unwrap(SQLiteConnection.class), dataSourceOf(target.url));
    }

    @Override
    public ConnectionHandle open(TargetConfig target, String user, String password, ConnectSettings settings, int connectTimeoutSeconds)
            throws Exception {
        // SQLite has no logins: credentials, if any, are ignored.
        var props = new Properties();
        props.putAll(target.properties);
        props.putAll(settings.properties);
        Connection c = DriverManager.getConnection(target.url, props);
        try {
            return new SqliteConnectionHandle((SQLiteConnection) c, dataSourceOf(target.url));
        } catch (RuntimeException | SQLException ex) {
            c.close();
            throw ex;
        }
    }

    /** "Data Source" of the equivalent Microsoft.Data.Sqlite connection string. */
    static String dataSourceOf(String url) {
        String rest = url.substring("jdbc:sqlite:".length());
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        if (rest.startsWith("file:")) rest = rest.substring(5);
        return rest;
    }

    @Override
    public ProxyException translateOpenError(Throwable t) {
        if (t instanceof SQLiteException e) return SqliteConnectionHandle.error(e.getResultCode().code, SqliteConnectionHandle.rawMessage(e));
        if (t instanceof ProxyException pe) return pe;
        return SqliteConnectionHandle.error(14, "unable to open database file");
    }
}
