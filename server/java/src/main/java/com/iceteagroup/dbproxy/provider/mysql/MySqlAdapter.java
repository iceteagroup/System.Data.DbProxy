// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ProviderAdapter;
import com.iceteagroup.dbproxy.server.ProxyException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;

/**
 * MySQL and MariaDB through MariaDB Connector/J, emulating MySqlConnector. The driver only transports text queries:
 * parameters are substituted the way MySqlConnector does it and values are decoded from the raw text protocol.
 */
public final class MySqlAdapter extends ProviderAdapter {
    private static final String ALLOW_USER_VARIABLES = "Allow User Variables";
    private static final String TREAT_TINY_AS_BOOLEAN = "Treat Tiny As Boolean";
    private static final String CONVERT_ZERO_DATETIME = "Convert Zero DateTime";
    private static final String APPLICATION_NAME = "Application Name";

    public MySqlAdapter() {
        // MySqlConnector keywords a target may let clients pass through.
        keyword(APPLICATION_NAME, (s, v) -> s.emulation.put(APPLICATION_NAME, v), "ApplicationName");
        keyword(ALLOW_USER_VARIABLES, (s, v) -> s.emulation.put(ALLOW_USER_VARIABLES, v), "AllowUserVariables");
        keyword(TREAT_TINY_AS_BOOLEAN, (s, v) -> s.emulation.put(TREAT_TINY_AS_BOOLEAN, v), "TreatTinyAsBoolean");
        keyword(CONVERT_ZERO_DATETIME, (s, v) -> s.emulation.put(CONVERT_ZERO_DATETIME, v), "ConvertZeroDateTime");
        keyword("Pooling", (s, v) -> {
        });
        keyword("Database", (s, v) -> s.database = v, "Initial Catalog");
    }

    @Override
    public String name() {
        return TargetConfig.MYSQL;
    }

    @Override
    protected boolean canCreateBatch() {
        return true;
    }

    private static boolean bool(String v, boolean defaultValue) {
        if (v == null) return defaultValue;
        return switch (v.trim().toLowerCase(Locale.ROOT)) {
            case "true", "yes", "on", "1" -> true;
            case "false", "no", "off", "0" -> false;
            default -> defaultValue;
        };
    }

    /** The JDBC URL with the mariadb scheme and, when given, another database. */
    static String url(String url, String database) {
        String u = url.startsWith("jdbc:mysql:") ? "jdbc:mariadb:" + url.substring("jdbc:mysql:".length()) : url;
        if (database == null) return u;
        int hostStart = u.indexOf("//") + 2;
        int query = u.indexOf('?', hostStart);
        String base = query < 0 ? u : u.substring(0, query);
        String rest = query < 0 ? "" : u.substring(query);
        int slash = base.indexOf('/', hostStart);
        String hosts = slash < 0 ? base : base.substring(0, slash);
        return hosts + "/" + java.net.URLEncoder.encode(database, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20") + rest;
    }

    /** MySqlConnection.DataSource: the Server value (host names without ports). */
    static String dataSourceOf(String url) {
        int hostStart = url.indexOf("//") + 2;
        int end = url.length();
        for (char c : new char[] {'/', '?'}) {
            int i = url.indexOf(c, hostStart);
            if (i >= 0 && i < end) end = i;
        }
        var sb = new StringBuilder();
        for (String h : url.substring(hostStart, end).split(",")) {
            String host = h;
            if (host.startsWith("[")) {
                int close = host.indexOf(']');
                host = close > 0 ? host.substring(1, close) : host;
            } else if (host.indexOf(':') >= 0) {
                host = host.substring(0, host.indexOf(':'));
            }
            if (sb.length() > 0) sb.append(',');
            sb.append(host);
        }
        return sb.toString();
    }

    @Override
    public ConnectionHandle adopt(TargetConfig target, Connection c) throws Exception {
        Connection mariadb = c.unwrap(org.mariadb.jdbc.Connection.class);
        try (Statement s = mariadb.createStatement()) {
            s.execute(RESET_SQL_MODE);
        }
        return new MyConnectionHandle(mariadb, dataSourceOf(target.url), false, true, false);
    }

    /** Connector/J always asks for CLIENT_IGNORE_SPACE, which adds IGNORE_SPACE to sql_mode; MySqlConnector does not. */
    private static final String RESET_SQL_MODE = "SET SESSION sql_mode = IF(FIND_IN_SET('IGNORE_SPACE', @@global.sql_mode), @@session.sql_mode, "
            + "TRIM(BOTH ',' FROM REPLACE(CONCAT(',', @@session.sql_mode, ','), ',IGNORE_SPACE,', ',')))";

    @Override
    public ConnectionHandle open(TargetConfig target, String user, String password, ConnectSettings settings, int connectTimeoutSeconds)
            throws Exception {
        var props = new Properties();
        props.putAll(target.properties);
        if (user != null) props.setProperty("user", user);
        if (password != null) props.setProperty("password", password);
        props.setProperty("allowMultiQueries", "true");
        props.setProperty("useServerPrepStmts", "false");
        props.setProperty("jdbcCompliantTruncation", "false");
        props.setProperty("permitMysqlScheme", "true");
        props.setProperty("allowLocalInfile", "false");
        if (connectTimeoutSeconds > 0) props.setProperty("connectTimeout", Integer.toString(connectTimeoutSeconds * 1000));
        String app = settings.emulation.get(APPLICATION_NAME);
        if (app != null && !app.isEmpty()) props.setProperty("connectionAttributes", "program_name:" + app.replace(",", "").replace(":", ""));
        boolean allowUserVariables = bool(settings.emulation.get(ALLOW_USER_VARIABLES), false);
        boolean treatTinyAsBoolean = bool(settings.emulation.get(TREAT_TINY_AS_BOOLEAN), true);
        boolean convertZeroDateTime = bool(settings.emulation.get(CONVERT_ZERO_DATETIME), false);
        Connection c = new org.mariadb.jdbc.Driver().connect(url(target.url, settings.database), props);
        if (c == null) throw new SQLException("Unable to connect to any of the specified MySQL hosts.", null, 1042);
        try {
            try (Statement s = c.createStatement()) {
                s.execute(RESET_SQL_MODE);
            }
            return new MyConnectionHandle(c, dataSourceOf(target.url), allowUserVariables, treatTinyAsBoolean, convertZeroDateTime);
        } catch (SQLException | RuntimeException ex) {
            c.close();
            throw ex;
        }
    }

    @Override
    public ProxyException translateOpenError(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof SQLException ex && ex.getErrorCode() > 0 && ex.getErrorCode() < 5000 && ex.getErrorCode() != 1220) {
            return new ProxyException(MyConnectionHandle.fromSqlException(ex));
        }
        return new ProxyException(MyConnectionHandle.mysqlException(1042, null, "Unable to connect to any of the specified MySQL hosts."));
    }
}
