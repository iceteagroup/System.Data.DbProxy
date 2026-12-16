// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** One database the service tunnels to. Clients pick it by name; they can never supply host, port or file. */
public final class TargetConfig {
    public static final String SQLITE = "sqlite";
    public static final String POSTGRESQL = "postgresql";
    public static final String SQLSERVER = "sqlserver";
    public static final String MYSQL = "mysql";
    public static final String ORACLE = "oracle";

    public String name;
    /** Provider family: sqlite, postgresql, sqlserver, mysql or oracle. */
    public String provider;
    /** JDBC URL of the real database without credentials (host, port, database, TLS settings). */
    public String url;
    /** Additional JDBC driver properties (no credentials). */
    public Map<String, String> properties = new LinkedHashMap<>();
    /**
     * Connection-string keywords (in the reference .NET driver's spelling, e.g. "Application Name") a client may
     * pass through. Keywords that select host, port, file, pipe or a credential source are refused at startup
     * unless {@link #allowUnsafeOptions}.
     */
    public List<String> allowedOptions = new ArrayList<>();
    /** Permit change-database (and an initial "Database" option if allow-listed). */
    public boolean allowChangeDatabase;
    /** Return the real data source to clients instead of the target name. */
    public boolean revealDataSource;
    /** Skip the startup check that refuses dangerous allow-listed options. */
    public boolean allowUnsafeOptions;
    /** Upper bound for the client's connect timeout in seconds. */
    public int maxConnectTimeoutSeconds = 30;

    private static final Set<String> CREDENTIAL_KEYS = Set.of("user", "username", "userid", "user id", "uid", "password",
            "pwd", "passwd", "pass", "accesstoken", "accesstokencallback", "accesstokencallbackclass", "sslpassword",
            "keystoresecret", "trustStorePassword".toLowerCase(Locale.ROOT), "clientcertificatekeypassword");

    public static String normaliseProvider(String provider, String target) {
        if (provider == null) throw new IllegalArgumentException("targets." + target + ".provider is required.");
        return switch (provider.toLowerCase(Locale.ROOT)) {
            case "sqlite" -> SQLITE;
            case "postgresql", "postgres", "npgsql", "pgsql" -> POSTGRESQL;
            case "sqlserver", "mssql" -> SQLSERVER;
            case "mysql", "mariadb" -> MYSQL;
            case "oracle", "odp" -> ORACLE;
            default -> throw new IllegalArgumentException("Unknown DbProxy provider family '" + provider + "' (target '" + target
                    + "'). Use sqlite, postgresql, sqlserver, mysql or oracle.");
        };
    }

    void validate() {
        String expectedPrefix = switch (provider) {
            case SQLITE -> "jdbc:sqlite:";
            case POSTGRESQL -> "jdbc:postgresql:";
            case SQLSERVER -> "jdbc:sqlserver:";
            case ORACLE -> "jdbc:oracle:thin:";
            default -> "jdbc:mariadb:";
        };
        if (!url.startsWith(expectedPrefix) && !(MYSQL.equals(provider) && url.startsWith("jdbc:mysql:")))
            throw new IllegalArgumentException("targets." + name + ".url must start with " + expectedPrefix);
        if (ORACLE.equals(provider)) {
            String rest = url.substring(expectedPrefix.length());
            if (!rest.startsWith("@")) {
                throw new IllegalArgumentException("targets." + name + ".url must have the form jdbc:oracle:thin:@//host:port/service, without"
                        + " credentials. Credentials come from the client; the server stores none.");
            }
        }
        for (String key : urlKeys(url)) {
            if (CREDENTIAL_KEYS.contains(key)) {
                throw new IllegalArgumentException("targets." + name + ".url contains the credential setting '" + key
                        + "'. Credentials come from the client; the server stores none.");
            }
        }
        for (String key : properties.keySet()) {
            if (CREDENTIAL_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("targets." + name + ".properties contains the credential setting '" + key
                        + "'. Credentials come from the client; the server stores none.");
            }
        }
        if (maxConnectTimeoutSeconds < 1) throw new IllegalArgumentException("targets." + name + ".maxConnectTimeoutSeconds must be at least 1.");
    }

    /** Keys of key=value settings in a JDBC URL (after '?', separated by '&' or ';'). */
    static List<String> urlKeys(String url) {
        var keys = new ArrayList<String>();
        int q = url.indexOf('?');
        int s = url.indexOf(';');
        int start = q < 0 ? s : (s < 0 ? q : Math.min(q, s));
        if (start < 0) return keys;
        for (String part : url.substring(start + 1).split("[&;]")) {
            int eq = part.indexOf('=');
            if (eq > 0) keys.add(part.substring(0, eq).trim().toLowerCase(Locale.ROOT));
        }
        return keys;
    }
}
