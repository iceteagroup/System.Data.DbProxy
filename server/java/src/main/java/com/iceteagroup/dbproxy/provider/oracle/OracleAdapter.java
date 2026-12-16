// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.oracle;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ProviderAdapter;
import com.iceteagroup.dbproxy.server.ProxyException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Oracle Database through Oracle JDBC (ojdbc11, thin), emulating ODP.NET (Oracle.ManagedDataAccess.Core 23): the
 * driver connects and runs the statements; the provider reports types, values, parameters, errors and schema as
 * ODP.NET does.
 */
public final class OracleAdapter extends ProviderAdapter {
    private static final String STATEMENT_CACHE_SIZE = "Statement Cache Size";

    public OracleAdapter() {
        // ODP.NET keywords a target may let clients pass through (they do not change what the client observes)
        keyword("Pooling", (s, v) -> {
        });
        keyword("Max Pool Size", (s, v) -> {
        });
        keyword("Min Pool Size", (s, v) -> {
        });
        keyword(STATEMENT_CACHE_SIZE, (s, v) -> {
        });
    }

    @Override
    public String name() {
        return TargetConfig.ORACLE;
    }

    @Override
    protected boolean canCreateBatch() {
        return false;
    }

    private static final Pattern HOST_PORT = Pattern.compile("@(?://)?([^:/?]+)(?::(\\d+))?");

    /** OracleConnection.DataSource: the connect descriptor of the URL (host:port/service). */
    static String dataSourceOf(String url) {
        String u = url.startsWith("jdbc:oracle:thin:") ? url.substring("jdbc:oracle:thin:".length()) : url;
        if (u.startsWith("@")) u = u.substring(1);
        if (u.startsWith("//")) u = u.substring(2);
        int q = u.indexOf('?');
        return q < 0 ? u : u.substring(0, q);
    }

    @Override
    public ConnectionHandle open(TargetConfig target, String user, String password, ConnectSettings settings, int connectTimeoutSeconds)
            throws Exception {
        var props = new Properties();
        props.putAll(target.properties);
        if (user != null) props.setProperty("user", user);
        if (password != null) props.setProperty("password", password);
        int timeout = connectTimeoutSeconds > 0 ? connectTimeoutSeconds : 15;
        props.setProperty("oracle.net.CONNECT_TIMEOUT", Integer.toString(timeout * 1000));
        // ODP.NET (Self Tuning off) describes every execution: a cached cursor would keep the bind types of its first run
        props.setProperty("oracle.jdbc.implicitStatementCacheSize", "0");
        Connection c;
        try {
            c = new oracle.jdbc.OracleDriver().connect(target.url, props);
        } catch (SQLException ex) {
            throw openError(ex, target.url);
        }
        if (c == null) throw openError(new SQLException("The URL is not an Oracle JDBC URL", null, 17067), target.url);
        try {
            return new OraConnectionHandle(c, dataSourceOf(target.url));
        } catch (SQLException | RuntimeException ex) {
            c.close();
            throw ex;
        }
    }

    @Override
    public ConnectionHandle adopt(TargetConfig target, Connection c) throws Exception {
        Connection oracle = c.unwrap(oracle.jdbc.OracleConnection.class);
        oracle.setAutoCommit(true);
        return new OraConnectionHandle(oracle, dataSourceOf(target.url));
    }

    /** Errors of the server (ORA-nnnnn) are reported as they are; network failures as ODP.NET reports a missing listener. */
    static ProxyException openError(Throwable t, String url) {
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof SQLException ex && ex.getErrorCode() > 0 && ex.getErrorCode() < 17000 && ex.getErrorCode() != 12541
                && ex.getMessage() != null && ex.getMessage().startsWith("ORA-")) {
            return new ProxyException(OraConnectionHandle.oracleError(ex.getErrorCode(), ex.getMessage()));
        }
        Matcher m = HOST_PORT.matcher(url == null ? "" : url);
        boolean found = m.find();
        String host = found ? m.group(1) : "";
        String port = found && m.group(2) != null ? m.group(2) : "1521";
        return new ProxyException(OraConnectionHandle.clientOracleError(12541, "Cannot connect. No listener at host " + host + " port " + port + "."));
    }

    @Override
    public ProxyException translateOpenError(Throwable t) {
        return openError(t, null);
    }
}
