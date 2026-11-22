// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ProviderAdapter;
import com.iceteagroup.dbproxy.server.DbError;
import com.iceteagroup.dbproxy.server.ProxyException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import org.postgresql.jdbc.PgConnection;
import org.postgresql.util.PSQLException;

/** PostgreSQL through pgjdbc, emulating Npgsql. */
public final class PostgresAdapter extends ProviderAdapter {
    public PostgresAdapter() {
        // Npgsql keywords a target may let clients pass through (synonyms without spaces are matched by normalisation).
        keyword("Application Name", (s, v) -> s.properties.setProperty("ApplicationName", v));
        keyword("Search Path", (s, v) -> s.properties.setProperty("currentSchema", v));
        keyword("Include Error Detail", (s, v) -> s.emulation.put("Include Error Detail", v));
        keyword("Timezone", (s, v) -> s.emulation.put("Timezone", v));
        keyword("Options", (s, v) -> s.properties.setProperty("options", v));
        keyword("SSL Mode", (s, v) -> s.properties.setProperty("sslmode", v.toLowerCase(java.util.Locale.ROOT)));
        keyword("Keepalive", (s, v) -> s.properties.setProperty("tcpKeepAlive", Boolean.toString(!v.trim().equals("0"))));
        keyword("Pooling", (s, v) -> {
        });
        keyword("Database", (s, v) -> s.database = v, "DB");
    }

    @Override
    public String name() {
        return TargetConfig.POSTGRESQL;
    }

    @Override
    protected boolean canCreateBatch() {
        return true;
    }

    static String withDatabase(String url, String database) {
        // jdbc:postgresql://host:port/database?params
        int start = url.indexOf("//");
        int slash = start < 0 ? -1 : url.indexOf('/', start + 2);
        if (slash < 0) return url + "/" + database;
        int q = url.indexOf('?', slash);
        return url.substring(0, slash + 1) + database + (q < 0 ? "" : url.substring(q));
    }

    /** Npgsql's DataSource: tcp://host:port. */
    static String dataSourceOf(String url) {
        int start = url.indexOf("//");
        if (start < 0) return url;
        int end = url.indexOf('/', start + 2);
        String hostPort = end < 0 ? url.substring(start + 2) : url.substring(start + 2, end);
        int q = hostPort.indexOf('?');
        if (q >= 0) hostPort = hostPort.substring(0, q);
        if (!hostPort.contains(":")) hostPort += ":5432";
        return "tcp://" + hostPort;
    }

    @Override
    public ConnectionHandle adopt(TargetConfig target, java.sql.Connection c) throws Exception {
        // No credentials are known for a hook-supplied connection: ChangeDatabase (a reconnect for Npgsql) then fails.
        String user = c.getMetaData().getUserName();
        return new PgConnectionHandle(c.unwrap(PgConnection.class), target.url, new Properties(), target.name + "|" + user,
                dataSourceOf(target.url), false, null);
    }

    @Override
    public ConnectionHandle open(TargetConfig target, String user, String password, ConnectSettings settings, int connectTimeoutSeconds)
            throws Exception {
        var props = new Properties();
        props.putAll(target.properties);
        props.setProperty("ApplicationName", "");
        props.putAll(settings.properties);
        if (user != null) props.setProperty("user", user);
        if (password != null) props.setProperty("password", password);
        if (connectTimeoutSeconds > 0) {
            props.setProperty("connectTimeout", Integer.toString(connectTimeoutSeconds));
            props.setProperty("loginTimeout", Integer.toString(connectTimeoutSeconds));
        }
        String url = settings.database != null ? withDatabase(target.url, settings.database) : target.url;
        var c = (PgConnection) DriverManager.getConnection(url, props);
        try {
            boolean detail = "true".equalsIgnoreCase(settings.emulation.getOrDefault("Include Error Detail", "false").trim());
            return new PgConnectionHandle(c, url, props, target.name + "|" + user, dataSourceOf(target.url), detail, settings.emulation.get("Timezone"));
        } catch (SQLException | RuntimeException ex) {
            c.close();
            throw ex;
        }
    }

    @Override
    public ProxyException translateOpenError(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof PSQLException pe && pe.getServerErrorMessage() != null) {
            return new ProxyException(PgConnectionHandle.fromServerMessage(pe.getServerErrorMessage(), DbError.KIND_DATABASE, false));
        }
        String message = t.getMessage() == null ? "Failed to connect" : t.getMessage();
        return PgConnectionHandle.npgsqlException(message, true);
    }
}
