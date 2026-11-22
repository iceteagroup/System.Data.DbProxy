// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import com.iceteagroup.dbproxy.config.ServerConfig;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * Standalone DbProxy server on the JDK's built-in HTTP(S) server.
 *
 * <pre>java -jar dbproxy-server-standalone.jar --config dbproxy.json</pre>
 */
public final class StandaloneServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(StandaloneServer.class.getName());

    private final HttpServer server;
    private final DbProxyService service;
    private final ThreadPoolExecutor executor;

    private StandaloneServer(HttpServer server, DbProxyService service, ThreadPoolExecutor executor) {
        this.server = server;
        this.service = service;
        this.executor = executor;
    }

    public static void main(String[] args) throws Exception {
        String configPath = System.getenv("DBPROXY_CONFIG");
        String host = null;
        Integer port = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config", "-c" -> configPath = args[++i];
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--version" -> {
                    System.out.println("DbProxy server (Java) " + com.iceteagroup.dbproxy.BuildInfo.VERSION);
                    return;
                }
                case "--help", "-h" -> {
                    System.out.println("Usage: java -jar dbproxy-server-<version>-standalone.jar --config <file.json> [--host <address>] [--port <port>]");
                    System.out.println("       (or set DBPROXY_CONFIG; --host/--port override the configuration's \"listen\").");
                    System.out.println("       See docs/SERVER-JAVA.md for the configuration format.");
                    return;
                }
                default -> {
                    System.err.println("Unknown argument " + args[i] + " (see --help).");
                    System.exit(2);
                }
            }
        }
        if (configPath == null) {
            System.err.println("No configuration: use --config <file.json> or DBPROXY_CONFIG.");
            System.exit(2);
        }
        StandaloneServer s;
        try {
            ServerConfig config = ServerConfig.load(Path.of(configPath));
            if (host != null) config.listenHost = host;
            if (port != null) config.listenPort = port;
            s = start(config);
        } catch (IllegalStateException | IllegalArgumentException | java.io.IOException e) {
            // Configuration problems (including a missing MariaDB driver): a clear message instead of a stack trace.
            System.err.println("DbProxy server not started: " + e.getMessage());
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(s::close, "dbproxy-shutdown"));
    }

    /**
     * Starts a server for a configuration (also used by tests). Hook classes found through
     * {@link java.util.ServiceLoader} ({@code META-INF/services/com.iceteagroup.dbproxy.hooks.DbProxyHookHandler} on
     * the class path) are registered.
     */
    public static StandaloneServer start(ServerConfig config) throws Exception {
        return start(config, DbProxyService.discoveredHooks());
    }

    /** Starts a server with the given hooks (docs/HOOKS.md). */
    public static StandaloneServer start(ServerConfig config, com.iceteagroup.dbproxy.hooks.DbProxyHooks hooks) throws Exception {
        // The JDK server leaves Nagle's algorithm on unless told otherwise: a response written as headers + body then
        // waits for the client's delayed ACK (~40 ms on Linux) on every request. Read once, before the first server.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) System.setProperty("sun.net.httpserver.nodelay", "true");
        var service = new DbProxyService(config, hooks);
        var address = new InetSocketAddress(config.listenHost, config.listenPort);
        HttpServer server;
        if (config.tls != null) {
            var https = HttpsServer.create(address, 512);
            SSLContext ssl = sslContext(config.tls);
            https.setHttpsConfigurator(new HttpsConfigurator(ssl) {
                @Override
                public void configure(HttpsParameters params) {
                    SSLParameters p = ssl.getDefaultSSLParameters();
                    p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
                    params.setSSLParameters(p);
                }
            });
            server = https;
        } else {
            server = HttpServer.create(address, 512);
            if (!config.allowInsecureLoopback) {
                LOG.warning("No TLS configured and allowInsecureLoopback is false: every DbProxy request will be refused (403).");
            } else {
                LOG.warning("No TLS configured: plain HTTP is accepted from loopback clients only (development).");
            }
        }
        var counter = new AtomicInteger();
        var executor = new ThreadPoolExecutor(config.maxThreads, config.maxThreads, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            var t = new Thread(r, "dbproxy-http-" + counter.incrementAndGet());
            t.setDaemon(false);
            return t;
        });
        executor.allowCoreThreadTimeOut(true);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try {
                var ex = new JdkExchange(exchange);
                String path = ex.path();
                if (service.handles(path)) {
                    service.handle(ex);
                } else {
                    ex.send(404, "text/plain; charset=utf-8", "Not found".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Throwable t) {
                LOG.log(Level.SEVERE, "Unhandled failure while processing a request", t);
                if (exchange.getResponseCode() != -1) {
                    // The response is incomplete (the body failed part-way): the HTTP server closes the connection
                    // when the handler fails, so that the client is not left waiting for the rest of the body.
                    throw new IOException("The response could not be completed.", t);
                }
                try {
                    exchange.sendResponseHeaders(500, -1);
                } catch (IOException ignored) {
                    // the client is gone
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        LOG.info(() -> "DbProxy Java server listening on " + (config.tls != null ? "https" : "http") + "://" + config.listenHost + ":"
                + server.getAddress().getPort() + config.basePath + "/ (" + config.targets.size() + " target(s)).");
        return new StandaloneServer(server, service, executor);
    }

    /** The port actually bound (useful with port 0). */
    public int port() {
        return server.getAddress().getPort();
    }

    public DbProxyService service() {
        return service;
    }

    private static SSLContext sslContext(ServerConfig.TlsConfig tls) throws Exception {
        var ks = KeyStore.getInstance(tls.keyStoreType);
        char[] password = tls.password();
        try (InputStream in = Files.newInputStream(Path.of(tls.keyStore))) {
            ks.load(in, password);
        }
        var kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, tls.keyPassword != null ? tls.keyPassword.toCharArray() : password);
        var ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    @Override
    public void close() {
        server.stop(1);
        service.close();
        executor.shutdown();
    }

    /** Exchange over com.sun.net.httpserver. */
    private static final class JdkExchange implements Exchange {
        private static final int WRITE_SLICE = 32 * 1024;
        private final HttpExchange ex;

        JdkExchange(HttpExchange ex) {
            this.ex = ex;
        }

        @Override
        public Object nativeRequest() {
            return ex;
        }

        @Override
        public String method() {
            return ex.getRequestMethod();
        }

        @Override
        public String path() {
            String p = ex.getRequestURI().getRawPath();
            return p == null ? "/" : p;
        }

        @Override
        public String header(String name) {
            return ex.getRequestHeaders().getFirst(name);
        }

        @Override
        public String remoteAddress() {
            var a = ex.getRemoteAddress();
            return a == null || a.getAddress() == null ? null : a.getAddress().getHostAddress();
        }

        @Override
        public boolean isSecure() {
            return ex instanceof HttpsExchange;
        }

        @Override
        public long contentLength() {
            String v = ex.getRequestHeaders().getFirst("Content-Length");
            if (v == null) return -1;
            try {
                return Long.parseLong(v.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        @Override
        public InputStream body() {
            return ex.getRequestBody();
        }

        @Override
        public void addHeader(String name, String value) {
            ex.getResponseHeaders().add(name, value);
        }

        @Override
        public void send(int status, String contentType, byte[] body) throws IOException {
            if (contentType != null) ex.getResponseHeaders().set("Content-Type", contentType);
            boolean noBody = body.length == 0 || status == 204 || status == 304 || "HEAD".equalsIgnoreCase(ex.getRequestMethod());
            ex.sendResponseHeaders(status, noBody ? -1 : body.length);
            if (!noBody) {
                try (OutputStream out = ex.getResponseBody()) {
                    // In slices: the socket channel copies each write into a temporary direct buffer that every HTTP
                    // thread keeps (sized by its largest write), so whole bodies would hold up to a fetch block of
                    // direct memory per thread.
                    for (int off = 0; off < body.length; off += WRITE_SLICE) out.write(body, off, Math.min(WRITE_SLICE, body.length - off));
                }
            }
        }
    }
}
