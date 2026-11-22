// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlserver;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ProviderAdapter;
import com.iceteagroup.dbproxy.server.ProxyException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** SQL Server through mssql-jdbc, emulating Microsoft.Data.SqlClient. */
public final class SqlServerAdapter extends ProviderAdapter {
    /** SqlClient's default application name. */
    static final String DEFAULT_APPLICATION_NAME = "Core Microsoft SqlClient Data Provider";

    public SqlServerAdapter() {
        // SqlClient keywords a target may let clients pass through.
        keyword("Application Name", (s, v) -> s.properties.setProperty("applicationName", v), "App");
        keyword("Workstation ID", (s, v) -> s.properties.setProperty("workstationID", v), "WSID");
        keyword("Packet Size", (s, v) -> s.properties.setProperty("packetSize", v.trim()));
        keyword("Encrypt", (s, v) -> s.properties.setProperty("encrypt", v.trim().toLowerCase(java.util.Locale.ROOT)));
        keyword("TrustServerCertificate", (s, v) -> s.properties.setProperty("trustServerCertificate", v.trim().toLowerCase(java.util.Locale.ROOT)),
                "Trust Server Certificate");
        keyword("Application Intent", (s, v) -> s.properties.setProperty("applicationIntent", v.trim()), "ApplicationIntent");
        keyword("Pooling", (s, v) -> {
        });
        keyword("Initial Catalog", (s, v) -> s.database = v, "Database");
    }

    @Override
    public String name() {
        return TargetConfig.SQLSERVER;
    }

    @Override
    protected boolean canCreateBatch() {
        return true;
    }

    /** SqlClient's DataSource: the "Server" value (host,port). */
    static String dataSourceOf(String url) {
        String rest = url.substring("jdbc:sqlserver://".length());
        int semi = rest.indexOf(';');
        String hostPort = semi < 0 ? rest : rest.substring(0, semi);
        return hostPort.replace(':', ',');
    }

    @Override
    public ConnectionHandle adopt(TargetConfig target, Connection c) throws Exception {
        c.clearWarnings();
        return new MsConnectionHandle(c, dataSourceOf(target.url));
    }

    @Override
    public ConnectionHandle open(TargetConfig target, String user, String password, ConnectSettings settings, int connectTimeoutSeconds)
            throws Exception {
        var props = new Properties();
        props.setProperty("applicationName", DEFAULT_APPLICATION_NAME);
        props.putAll(target.properties);
        props.putAll(settings.properties);
        props.setProperty("lastUpdateCount", "false");
        if (settings.database != null) props.setProperty("databaseName", settings.database);
        if (user != null) props.setProperty("user", user);
        if (password != null) props.setProperty("password", password);
        if (connectTimeoutSeconds > 0) props.setProperty("loginTimeout", Integer.toString(connectTimeoutSeconds));
        Connection c = DriverManager.getConnection(target.url, props);
        try {
            c.clearWarnings();
            return new MsConnectionHandle(c, dataSourceOf(target.url));
        } catch (SQLException | RuntimeException ex) {
            c.close();
            throw ex;
        }
    }

    @Override
    public ProxyException translateOpenError(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        var errors = new ArrayList<com.iceteagroup.dbproxy.server.DbError>();
        if (t instanceof com.microsoft.sqlserver.jdbc.SQLServerException se && se.getSQLServerError() != null) {
            errors.add(MsConnectionHandle.sqlError(se.getSQLServerError()));
        } else {
            errors.add(MsConnectionHandle.simpleError(0, 20, "A network-related or instance-specific error occurred while establishing a connection to SQL Server.", null));
        }
        return new ProxyException(MsConnectionHandle.sqlException(errors));
    }
}
