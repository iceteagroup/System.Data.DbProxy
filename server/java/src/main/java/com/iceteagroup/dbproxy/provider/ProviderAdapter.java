// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Provider-family specific behaviour: connecting through JDBC and making the client observe what the reference
 * .NET driver of the family would produce.
 */
public abstract class ProviderAdapter {
    /**
     * Keywords that choose where or as whom the server connects (.NET spellings, compared after normalisation).
     * Never accepted from clients unless the target sets allowUnsafeOptions.
     */
    private static final Set<String> UNSAFE = normalisedSet("server", "host", "data source", "datasource", "address", "addr",
            "network address", "port", "file", "filename", "attachdbfilename", "initial file name", "extended properties", "pipe",
            "pipename", "unix socket", "socket", "integrated security", "trusted_connection", "kerberos", "gss",
            "kerberos service name", "include realm", "sslkey", "ssl key", "sslcert", "ssl cert", "ssl certificate", "sslrootcert",
            "root certificate", "ssl ca", "sslca", "certificate file", "certificatefile", "certificate password", "passfile",
            "user id", "userid", "uid", "user", "username", "user name", "password", "pwd", "authentication", "credential", "keytab",
            "load balance hosts", "target session attributes", "failover partner", "multi subnet failover", "multisubnetfailover",
            "plugin", "allowloadlocalinfile", "allow load local infile", "server rsa public key file", "serverrsapublickeyfile",
            "host recheck seconds", "mode", "vfs", "dba privilege", "proxy user id", "proxy password", "tns_admin", "wallet_location",
            "wallet location", "token authentication", "token location", "connectstring", "connect string", "connectionstring");

    /** A pass-through connection-string keyword the adapter knows how to apply. */
    public interface OptionApplier {
        void apply(ConnectSettings settings, String value);
    }

    /** Settings assembled for one connection attempt. */
    public static final class ConnectSettings {
        public final java.util.Properties properties = new java.util.Properties();
        public final Map<String, String> emulation = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        public String database;
    }

    private final Map<String, String> canonicalByNormalised = new TreeMap<>();
    private final Map<String, OptionApplier> appliers = new TreeMap<>();

    /** sqlite, postgresql, sqlserver, mysql or oracle (the "provider" field of the open response). */
    public abstract String name();

    /** Registers a pass-through keyword with its synonyms (as the reference driver's connection string builder knows them). */
    protected final void keyword(String canonical, OptionApplier applier, String... synonyms) {
        canonicalByNormalised.put(normalise(canonical), canonical);
        for (String s : synonyms) canonicalByNormalised.put(normalise(s), canonical);
        appliers.put(canonical, applier);
    }

    public static String normalise(String key) {
        var sb = new StringBuilder();
        for (char c : key.trim().toLowerCase(Locale.ROOT).toCharArray()) if (c != ' ' && c != '_') sb.append(c);
        return sb.toString();
    }

    private static Set<String> normalisedSet(String... keys) {
        var set = new java.util.HashSet<String>();
        for (String k : keys) set.add(normalise(k));
        return set;
    }

    /** The driver's own name for a keyword (resolves synonyms such as "App" to "Application Name"). */
    public final String canonical(String key) {
        return canonicalByNormalised.getOrDefault(normalise(key), key.trim());
    }

    public static boolean isUnsafeOption(String key) {
        return UNSAFE.contains(normalise(key));
    }

    private static boolean isDatabaseKeyword(String key) {
        String n = normalise(key);
        return n.equals("database") || n.equals("initialcatalog") || n.equals("db");
    }

    /** Validates a target's allow-list at startup. */
    public void validateTarget(TargetConfig target) {
        for (String option : target.allowedOptions) {
            if (!target.allowUnsafeOptions && isUnsafeOption(option)) {
                throw new IllegalArgumentException("DbProxy target '" + target.name + "' allow-lists the connection-string keyword '" + option
                        + "', which would let clients choose the host, file or credentials. Remove it or set allowUnsafeOptions=true for this target.");
            }
            if (!appliers.containsKey(canonical(option))) {
                throw new IllegalArgumentException("DbProxy target '" + target.name + "' allow-lists the connection-string keyword '" + option
                        + "', which the Java server cannot apply for provider " + name() + ". Supported: " + String.join(", ", appliers.keySet()) + ".");
            }
        }
    }

    /** Applies the client's pass-through options after checking them against the target's allow-list (PROTOCOL.md 6.1.1). */
    public ConnectSettings settings(TargetConfig target, List<Map.Entry<String, String>> options) throws ProxyException {
        var settings = new ConnectSettings();
        for (var kv : options) {
            String key = kv.getKey();
            if (!isAllowed(target, key)) {
                throw ProxyException.target("Connection string keyword '" + key + "' is not allowed for target '" + target.name + "'.");
            }
            appliers.get(canonical(key)).apply(settings, kv.getValue());
        }
        return settings;
    }

    private boolean isAllowed(TargetConfig target, String key) {
        if (isUnsafeOption(key) && !target.allowUnsafeOptions) return false;
        if (isDatabaseKeyword(key) && !target.allowChangeDatabase) return false;
        String canonical = canonical(key);
        if (!appliers.containsKey(canonical)) return false;
        for (String allowed : target.allowedOptions) {
            if (canonical(allowed).equalsIgnoreCase(canonical)) return true;
        }
        return false;
    }

    /** Opens a real connection with the client's credentials. */
    public abstract ConnectionHandle open(TargetConfig target, String user, String password, ConnectSettings settings, int connectTimeoutSeconds)
            throws Exception;

    /**
     * Wraps an open JDBC connection that an OPEN hook supplied (take-over), with the reference driver's semantics.
     * The connection must belong to this adapter's driver.
     */
    public abstract ConnectionHandle adopt(TargetConfig target, java.sql.Connection connection) throws Exception;

    /** Maps a failure of {@link #open} to the error the reference driver would raise. */
    public abstract ProxyException translateOpenError(Throwable t);

    /** Writes the dialect Struct (PROTOCOL.md 6.1.2). */
    public void writeDialect(WireWriter w) {
        String prefix = switch (name()) {
            case TargetConfig.SQLSERVER -> "[";
            case TargetConfig.MYSQL -> "`";
            default -> "\"";
        };
        String suffix = switch (name()) {
            case TargetConfig.SQLSERVER -> "]";
            case TargetConfig.MYSQL -> "`";
            default -> "\"";
        };
        w.beginStruct();
        w.fieldString(F.DIALECT_QUOTE_PREFIX, prefix);
        w.fieldString(F.DIALECT_QUOTE_SUFFIX, suffix);
        w.fieldString(F.DIALECT_PARAMETER_MARKER, TargetConfig.ORACLE.equals(name()) ? ":" : "@");
        w.fieldBool(F.DIALECT_SUPPORTS_NAMED_PARAMETERS, true);
        w.fieldBool(F.DIALECT_SUPPORTS_SAVEPOINTS, true);
        w.fieldBool(F.DIALECT_CAN_CREATE_BATCH, canCreateBatch());
        w.fieldString(F.DIALECT_CATALOG_SEPARATOR, ".");
        w.fieldString(F.DIALECT_SCHEMA_SEPARATOR, ".");
        w.endStruct();
    }

    /** DbProviderFactory.CanCreateBatch of the reference driver. */
    protected abstract boolean canCreateBatch();

    public static ProviderAdapter create(String provider) {
        return switch (provider) {
            case TargetConfig.SQLITE -> new com.iceteagroup.dbproxy.provider.sqlite.SqliteAdapter();
            case TargetConfig.POSTGRESQL -> new com.iceteagroup.dbproxy.provider.postgres.PostgresAdapter();
            case TargetConfig.SQLSERVER -> new com.iceteagroup.dbproxy.provider.sqlserver.SqlServerAdapter();
            case TargetConfig.ORACLE -> new com.iceteagroup.dbproxy.provider.oracle.OracleAdapter();
            case TargetConfig.MYSQL -> {
                requireMariaDbDriver();
                yield new com.iceteagroup.dbproxy.provider.mysql.MySqlAdapter();
            }
            default -> throw new IllegalArgumentException("Unknown provider " + provider);
        };
    }

    /**
     * MySQL/MariaDB targets need MariaDB Connector/J, which the standalone jar and the Docker image do not bundle (it
     * is licensed under the LGPL-2.1). Checked when a MySQL target is configured, so that the server refuses to start
     * with instructions instead of failing later with NoClassDefFoundError.
     */
    static void requireMariaDbDriver() {
        try {
            Class.forName("org.mariadb.jdbc.Driver", false, ProviderAdapter.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IllegalStateException(mariaDbDriverMissingMessage(), e);
        }
    }

    static String mariaDbDriverMissingMessage() {
        String v = com.iceteagroup.dbproxy.BuildInfo.MARIADB_VERSION;
        String jar = "mariadb-java-client-" + v + ".jar";
        return "A MySQL/MariaDB target is configured, but MariaDB Connector/J (org.mariadb.jdbc) is not on the class path.\n"
            + "DbProxy does not bundle it (it is licensed under the LGPL-2.1). To add it:\n"
            + "  1. Download " + jar + " from Maven Central:\n"
            + "     https://repo1.maven.org/maven2/org/mariadb/jdbc/mariadb-java-client/" + v + "/" + jar + "\n"
            + "  2. Save it as mariadb-java-client.jar in the directory of the standalone jar"
            + " (dbproxy-server-" + com.iceteagroup.dbproxy.BuildInfo.VERSION + "-standalone.jar), which finds it there;\n"
            + "     in the Docker image, mount it at /opt/dbproxy/mariadb-java-client.jar;\n"
            + "     or put it on the class path yourself: java -cp dbproxy-server-<version>-standalone.jar:" + jar
            + " com.iceteagroup.dbproxy.server.StandaloneServer --config <file.json>\n"
            + "  When the server is embedded (servlet filter, Maven/Gradle build), add the dependency"
            + " org.mariadb.jdbc:mariadb-java-client:" + v + ".";
    }
}
