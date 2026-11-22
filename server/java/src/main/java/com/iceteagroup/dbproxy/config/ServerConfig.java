// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.config;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Configuration of a DbProxy server (JSON file). See docs/SERVER-JAVA.md for the format. Unknown keys are errors,
 * so that a misspelt security setting cannot be silently ignored.
 */
public final class ServerConfig {
    /** Base path of the endpoints, e.g. "/dbproxy" (no trailing slash; "" for the root). */
    public String basePath = "/dbproxy";
    /** Standalone server: address and port to listen on. */
    public String listenHost = "127.0.0.1";
    public int listenPort = 8443;
    /** Standalone server: TLS key store; without it only insecure loopback (development) is possible. */
    public TlsConfig tls;
    /** Accept plain HTTP from loopback clients (development only). */
    public boolean allowInsecureLoopback;
    /** Reverse proxies whose X-Forwarded-Proto / X-Forwarded-For headers are trusted (IP addresses). */
    public List<String> trustedProxies = new ArrayList<>();
    /** Seconds after which an unused session is closed (its transaction rolled back). */
    public int idleTimeoutSeconds = 300;
    /** Origins allowed to call the service from a browser (CORS). Empty = same origin only. */
    public List<String> allowedOrigins = new ArrayList<>();
    /** Bind sessions to the client address that opened them. */
    public boolean bindSessionsToClientAddress;
    /** Log SQL text of executed commands (debug only: SQL can contain personal data). */
    public boolean logCommandText;
    /**
     * Send a generic message instead of the type and message of unexpected exceptions (errors of kind "server"),
     * which can name hosts, ports or files. Database errors and hook rejections are unaffected (PROTOCOL.md 8.2).
     */
    public boolean hideServerErrorDetails;
    /** Standalone server: maximum number of request threads. */
    public int maxThreads = 256;
    public Limits limits = new Limits();
    /** Targets by name (case-insensitive). */
    public Map<String, TargetConfig> targets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    /** TLS settings of the standalone server. */
    public static final class TlsConfig {
        public String keyStore;
        public String keyStoreType = "PKCS12";
        /** Password of the key store; prefer keyStorePasswordEnv so that the file holds no secret. */
        public String keyStorePassword;
        /** Name of an environment variable holding the key store password. */
        public String keyStorePasswordEnv;
        public String keyPassword;

        public char[] password() {
            if (keyStorePasswordEnv != null) {
                String v = System.getenv(keyStorePasswordEnv);
                if (v == null) throw new IllegalArgumentException("Environment variable " + keyStorePasswordEnv + " (tls.keyStorePasswordEnv) is not set.");
                return v.toCharArray();
            }
            return keyStorePassword == null ? new char[0] : keyStorePassword.toCharArray();
        }
    }

    /** Limits (PROTOCOL.md 14). */
    public static final class Limits {
        public int maxRequestBytes = 16 * 1024 * 1024;
        public int maxRowsPerFetch = 65536;
        public int maxBytesPerFetch = 8 * 1024 * 1024;
        public int maxOpenReadersPerSession = 16;
        public int maxSessionsPerClient = 32;
        public int maxSessions = 1000;
        /** Upper bound for command timeouts in seconds; 0 = no cap. */
        public int maxCommandTimeoutSeconds;
        public long maxValueBytes = 256L * 1024 * 1024;
        /** Maximum open requests (successful or not) per client address per minute; 0 = unlimited. */
        public int maxOpenAttemptsPerMinute;
    }

    // ------------------------------------------------------------------ loading

    public static ServerConfig load(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    public static ServerConfig parse(String json) {
        Object root = Json.parse(json);
        if (!(root instanceof Map<?, ?> map)) throw new IllegalArgumentException("The configuration must be a JSON object.");
        var c = new ServerConfig();
        var r = new Reader("", asMap(map));
        c.basePath = normaliseBasePath(r.string("basePath", c.basePath));
        var listen = r.object("listen");
        if (listen != null) {
            c.listenHost = listen.string("host", c.listenHost);
            c.listenPort = listen.integer("port", c.listenPort);
            listen.done();
        }
        var tls = r.object("tls");
        if (tls != null) {
            var t = new TlsConfig();
            t.keyStore = tls.string("keyStore", null);
            t.keyStoreType = tls.string("keyStoreType", t.keyStoreType);
            t.keyStorePassword = tls.string("keyStorePassword", null);
            t.keyStorePasswordEnv = tls.string("keyStorePasswordEnv", null);
            t.keyPassword = tls.string("keyPassword", null);
            tls.done();
            if (t.keyStore == null) throw new IllegalArgumentException("tls.keyStore is required when tls is configured.");
            c.tls = t;
        }
        c.allowInsecureLoopback = r.bool("allowInsecureLoopback", false);
        c.trustedProxies = r.strings("trustedProxies");
        c.idleTimeoutSeconds = r.integer("idleTimeoutSeconds", c.idleTimeoutSeconds);
        c.allowedOrigins = r.strings("allowedOrigins");
        c.bindSessionsToClientAddress = r.bool("bindSessionsToClientAddress", false);
        c.logCommandText = r.bool("logCommandText", false);
        c.hideServerErrorDetails = r.bool("hideServerErrorDetails", false);
        c.maxThreads = r.integer("maxThreads", c.maxThreads);
        var limits = r.object("limits");
        if (limits != null) {
            var l = c.limits;
            l.maxRequestBytes = limits.integer("maxRequestBytes", l.maxRequestBytes);
            l.maxRowsPerFetch = limits.integer("maxRowsPerFetch", l.maxRowsPerFetch);
            l.maxBytesPerFetch = limits.integer("maxBytesPerFetch", l.maxBytesPerFetch);
            l.maxOpenReadersPerSession = limits.integer("maxOpenReadersPerSession", l.maxOpenReadersPerSession);
            l.maxSessionsPerClient = limits.integer("maxSessionsPerClient", l.maxSessionsPerClient);
            l.maxSessions = limits.integer("maxSessions", l.maxSessions);
            l.maxCommandTimeoutSeconds = limits.integer("maxCommandTimeoutSeconds", l.maxCommandTimeoutSeconds);
            l.maxValueBytes = limits.longValue("maxValueBytes", l.maxValueBytes);
            l.maxOpenAttemptsPerMinute = limits.integer("maxOpenAttemptsPerMinute", l.maxOpenAttemptsPerMinute);
            limits.done();
        }
        var targets = r.object("targets");
        if (targets != null) {
            for (String name : new ArrayList<>(targets.map.keySet())) {
                var t = targets.object(name);
                if (t == null) continue;
                var target = new TargetConfig();
                target.name = name;
                target.provider = TargetConfig.normaliseProvider(t.string("provider", null), name);
                target.url = t.string("url", null);
                if (target.url == null) throw new IllegalArgumentException("targets." + name + ".url is required (a JDBC URL without credentials).");
                var props = t.object("properties");
                if (props != null) {
                    for (String k : new ArrayList<>(props.map.keySet())) target.properties.put(k, props.scalarString(k));
                    props.done();
                }
                target.allowedOptions = t.strings("allowedOptions");
                target.allowChangeDatabase = t.bool("allowChangeDatabase", false);
                target.revealDataSource = t.bool("revealDataSource", false);
                target.allowUnsafeOptions = t.bool("allowUnsafeOptions", false);
                target.maxConnectTimeoutSeconds = t.integer("maxConnectTimeoutSeconds", target.maxConnectTimeoutSeconds);
                t.done();
                if (c.targets.containsKey(name)) throw new IllegalArgumentException("Duplicate target name '" + name + "' (names are case-insensitive).");
                c.targets.put(name, target);
            }
            targets.done();
        }
        r.done();
        c.validate();
        return c;
    }

    static String normaliseBasePath(String p) {
        if (p == null || p.isEmpty() || p.equals("/")) return "";
        if (!p.startsWith("/")) p = "/" + p;
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    public void validate() {
        if (idleTimeoutSeconds < 1) throw new IllegalArgumentException("idleTimeoutSeconds must be at least 1.");
        if (limits.maxRequestBytes < 1024) throw new IllegalArgumentException("limits.maxRequestBytes must be at least 1024.");
        if (limits.maxRowsPerFetch < 1 || limits.maxBytesPerFetch < 1024) throw new IllegalArgumentException("limits.maxRowsPerFetch/maxBytesPerFetch are too small.");
        if (limits.maxOpenReadersPerSession < 1 || limits.maxSessions < 1 || limits.maxSessionsPerClient < 1)
            throw new IllegalArgumentException("Session and reader limits must be at least 1.");
        for (var t : targets.values()) t.validate();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    /** Reads typed values from a JSON object and remembers which keys were used. */
    private static final class Reader {
        final String path;
        final Map<String, Object> map;
        final Set<String> used = new java.util.HashSet<>();

        Reader(String path, Map<String, Object> map) {
            this.path = path;
            this.map = new LinkedHashMap<>(map);
        }

        private String key(String k) {
            return path.isEmpty() ? k : path + "." + k;
        }

        private Object get(String k) {
            used.add(k);
            return map.get(k);
        }

        String string(String k, String def) {
            Object v = get(k);
            if (v == null) return def;
            if (v instanceof String s) return s;
            throw new IllegalArgumentException(key(k) + " must be a string.");
        }

        String scalarString(String k) {
            Object v = get(k);
            if (v == null) return null;
            if (v instanceof String s) return s;
            if (v instanceof Boolean || v instanceof BigDecimal) return v.toString();
            throw new IllegalArgumentException(key(k) + " must be a string, number or boolean.");
        }

        boolean bool(String k, boolean def) {
            Object v = get(k);
            if (v == null) return def;
            if (v instanceof Boolean b) return b;
            throw new IllegalArgumentException(key(k) + " must be true or false.");
        }

        int integer(String k, int def) {
            Object v = get(k);
            if (v == null) return def;
            if (v instanceof BigDecimal d) {
                try {
                    return d.intValueExact();
                } catch (ArithmeticException ex) {
                    // fall through
                }
            }
            throw new IllegalArgumentException(key(k) + " must be an integer.");
        }

        long longValue(String k, long def) {
            Object v = get(k);
            if (v == null) return def;
            if (v instanceof BigDecimal d) {
                try {
                    return d.longValueExact();
                } catch (ArithmeticException ex) {
                    // fall through
                }
            }
            throw new IllegalArgumentException(key(k) + " must be an integer.");
        }

        List<String> strings(String k) {
            Object v = get(k);
            var list = new ArrayList<String>();
            if (v == null) return list;
            if (v instanceof List<?> l) {
                for (Object o : l) {
                    if (!(o instanceof String s)) throw new IllegalArgumentException(key(k) + " must be a list of strings.");
                    list.add(s);
                }
                return list;
            }
            throw new IllegalArgumentException(key(k) + " must be a list of strings.");
        }

        Reader object(String k) {
            Object v = get(k);
            if (v == null) return null;
            if (v instanceof Map<?, ?> m) return new Reader(key(k), asMap(m));
            throw new IllegalArgumentException(key(k) + " must be an object.");
        }

        void done() {
            for (String k : map.keySet()) {
                if (!used.contains(k)) {
                    throw new IllegalArgumentException("Unknown configuration key '" + key(k) + "'.");
                }
            }
        }
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
