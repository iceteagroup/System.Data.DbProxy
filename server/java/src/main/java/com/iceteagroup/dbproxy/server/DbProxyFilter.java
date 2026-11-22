// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import com.iceteagroup.dbproxy.config.ServerConfig;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;

/**
 * Embeds DbProxy in an existing web application (Jakarta Servlet 6). Requests under the configured base path
 * (relative to the context path) are answered by DbProxy; all others continue down the filter chain.
 *
 * <p>Configuration: the init parameter {@code config} (or the system property / environment variable
 * {@code DBPROXY_CONFIG}) names the JSON configuration file; the optional init parameter {@code basePath} overrides
 * its base path. Programmatic registration can pass a {@link ServerConfig} or {@link DbProxyService} instead.
 * The listen/tls/maxThreads settings of the file are ignored: the container owns the connectors, so TLS is
 * configured there (or on a reverse proxy listed in trustedProxies).
 */
public class DbProxyFilter implements Filter {
    private DbProxyService service;
    private boolean ownsService;

    public DbProxyFilter() {
    }

    public DbProxyFilter(ServerConfig config) {
        this(config, DbProxyService.discoveredHooks());
    }

    /** A filter whose service runs the given hooks (docs/HOOKS.md). */
    public DbProxyFilter(ServerConfig config, com.iceteagroup.dbproxy.hooks.DbProxyHooks hooks) {
        this.service = new DbProxyService(config, hooks);
        this.ownsService = true;
    }

    public DbProxyFilter(DbProxyService service) {
        this.service = service;
    }

    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        if (service != null) return;
        String path = filterConfig.getInitParameter("config");
        if (path == null) path = System.getProperty("DBPROXY_CONFIG");
        if (path == null) path = System.getenv("DBPROXY_CONFIG");
        if (path == null) throw new ServletException("DbProxyFilter needs the init parameter 'config' (path of the JSON configuration).");
        try {
            ServerConfig config = ServerConfig.load(Path.of(path));
            String base = filterConfig.getInitParameter("basePath");
            if (base != null) config.basePath = base.equals("/") ? "" : (base.startsWith("/") ? base : "/" + base).replaceAll("/+$", "");
            service = new DbProxyService(config, DbProxyService.discoveredHooks());
            ownsService = true;
        } catch (IOException | RuntimeException ex) {
            throw new ServletException("DbProxy configuration " + path + " could not be loaded: " + ex.getMessage(), ex);
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse res)) {
            chain.doFilter(request, response);
            return;
        }
        String uri = req.getRequestURI();
        String context = req.getContextPath();
        String path = context != null && !context.isEmpty() && uri.startsWith(context) ? uri.substring(context.length()) : uri;
        if (path.isEmpty()) path = "/";
        if (!service.handles(path)) {
            chain.doFilter(request, response);
            return;
        }
        service.handle(new ServletExchange(req, res, path));
    }

    @Override
    public void destroy() {
        if (ownsService && service != null) service.close();
    }

    /** Exchange over the Servlet API. */
    private static final class ServletExchange implements Exchange {
        private final HttpServletRequest req;
        private final HttpServletResponse res;
        private final String path;

        ServletExchange(HttpServletRequest req, HttpServletResponse res, String path) {
            this.req = req;
            this.res = res;
            this.path = path;
        }

        @Override
        public Object nativeRequest() {
            return req;
        }

        @Override
        public String method() {
            return req.getMethod();
        }

        @Override
        public String path() {
            return path;
        }

        @Override
        public String header(String name) {
            return req.getHeader(name);
        }

        @Override
        public String remoteAddress() {
            return req.getRemoteAddr();
        }

        @Override
        public boolean isSecure() {
            return req.isSecure();
        }

        @Override
        public long contentLength() {
            return req.getContentLengthLong();
        }

        @Override
        public InputStream body() throws IOException {
            return req.getInputStream();
        }

        @Override
        public void addHeader(String name, String value) {
            res.addHeader(name, value);
        }

        @Override
        public void send(int status, String contentType, byte[] body) throws IOException {
            res.setStatus(status);
            if (contentType != null) res.setContentType(contentType);
            if (body.length == 0 || status == 204 || "HEAD".equalsIgnoreCase(req.getMethod())) {
                res.setContentLength(0);
                return;
            }
            res.setContentLength(body.length);
            try (OutputStream out = res.getOutputStream()) {
                out.write(body);
            }
        }
    }
}
