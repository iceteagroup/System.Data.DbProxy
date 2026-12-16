// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import com.iceteagroup.dbproxy.config.Json;
import com.iceteagroup.dbproxy.config.ServerConfig;
import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.hooks.DbProxyHooks;
import com.iceteagroup.dbproxy.hooks.DbProxyOperation;
import com.iceteagroup.dbproxy.hooks.DbProxyRejectedException;
import com.iceteagroup.dbproxy.hooks.ExecuteMode;
import com.iceteagroup.dbproxy.hooks.HookCommand;
import com.iceteagroup.dbproxy.hooks.HookContext;
import com.iceteagroup.dbproxy.hooks.HookRunner;
import com.iceteagroup.dbproxy.hooks.OpenRequest;
import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProviderAdapter;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.server.Session.ReaderState;
import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.WireFormatException;
import com.iceteagroup.dbproxy.wire.WireReader;
import com.iceteagroup.dbproxy.wire.WireStruct;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireTag;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Processes DbProxy protocol requests (PROTOCOL.md 3 and 6), independent of the HTTP stack. Used by the standalone
 * server and by the servlet filter.
 */
public final class DbProxyService implements AutoCloseable {
    public static final String IMPLEMENTATION_NAME = "DbProxy.Server.Java/1.0";
    public static final String CONTENT_TYPE = "application/vnd.dbproxy";
    private static final int PROTOCOL_MINOR = 0;
    private static final Logger LOG = Logger.getLogger(DbProxyService.class.getName());
    private static final String GENERIC_SERVER_ERROR = "The DbProxy service failed to process the request. Details are in the service log.";
    /** Capability: numbered requests with replay of lost responses (PROTOCOL.md 5.4). */
    public static final String CAPABILITY_REPLAY = "replay";

    private static final Set<String> OPS = Set.of("open", "close", "ping", "change-database", "begin", "commit", "rollback",
            "savepoint", "execute", "fetch", "next-result", "close-reader", "reader-schema", "get-schema", "cancel");

    private final ServerConfig config;
    private final SessionManager sessions;
    private final Map<String, ProviderAdapter> adapters = new HashMap<>();
    private final String discovery;
    private final DbProxyHooks hooks;

    public DbProxyService(ServerConfig config) {
        this(config, new DbProxyHooks());
    }

    /** A service with hooks (docs/HOOKS.md); more can be registered later through {@link #hooks()}. */
    public DbProxyService(ServerConfig config, DbProxyHooks hooks) {
        this.config = config;
        this.hooks = hooks == null ? new DbProxyHooks() : hooks;
        for (TargetConfig t : config.targets.values()) {
            ProviderAdapter adapter = adapters.computeIfAbsent(t.provider, ProviderAdapter::create);
            adapter.validateTarget(t);
        }
        this.sessions = new SessionManager(config);
        this.sessions.onEnded = this::notifySessionEnded;
        this.discovery = "{\"protocol\":\"dbproxy\",\"versions\":[1],\"server\":" + Json.quote(IMPLEMENTATION_NAME) + "}";
    }

    public ServerConfig config() {
        return config;
    }

    /** Hooks registered through {@link java.util.ServiceLoader} ({@code DbProxyHookHandler} implementations on the class path). */
    public static DbProxyHooks discoveredHooks() {
        var hooks = new DbProxyHooks();
        for (var handler : java.util.ServiceLoader.load(com.iceteagroup.dbproxy.hooks.DbProxyHookHandler.class)) hooks.add(handler);
        return hooks;
    }

    /** The hooks of this service (handlers run in registration order). */
    public DbProxyHooks hooks() {
        return hooks;
    }

    /** True when the path belongs to this service (base path and below). */
    public boolean handles(String path) {
        String base = config.basePath;
        return base.isEmpty() || path.equals(base) || path.startsWith(base + "/");
    }

    // ------------------------------------------------------------------ HTTP plumbing

    /**
     * Handles one request under the base path. Never throws: every failure is answered with an Error Struct (or, when
     * the response cannot be written any more, logged).
     */
    public void handle(Exchange ex) {
        try {
            handleRequest(ex);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            if (t instanceof IOException) {
                LOG.log(Level.FINE, "Writing a DbProxy response failed", t);
                return;
            }
            LOG.log(Level.SEVERE, "Unhandled failure while processing a DbProxy request", t);
            try {
                var w = new WireWriter(256);
                w.beginStruct();
                w.field(F.ERROR);
                serverError(t).write(w);
                w.endStruct();
                ex.send(500, CONTENT_TYPE, w.toByteArray());
            } catch (Throwable ignored) {
                // the response was already (partly) sent
            }
        }
    }

    private void handleRequest(Exchange ex) throws IOException {
        String rel = ex.path().substring(config.basePath.length());
        String method = ex.method().toUpperCase(Locale.ROOT);
        applyCors(ex, method);
        ex.addHeader("Cache-Control", "no-store");
        if (rel.isEmpty() || rel.equals("/")) {
            if (method.equals("OPTIONS")) {
                ex.send(204, null, new byte[0]);
            } else if (!method.equals("GET") && !method.equals("HEAD")) {
                ex.addHeader("Allow", "GET");
                ex.send(405, null, new byte[0]);
            } else if (!isSecure(ex)) {
                ex.send(403, "text/plain; charset=utf-8", "DbProxy accepts HTTPS requests only.".getBytes(StandardCharsets.UTF_8));
            } else {
                ex.send(200, "application/json", discovery.getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        if (!rel.startsWith("/v1/")) {
            sendError(ex, 404, DbError.KIND_PROTOCOL, "Unknown DbProxy endpoint.");
            return;
        }
        String op = rel.substring(4);
        if (!OPS.contains(op)) {
            sendError(ex, 404, DbError.KIND_PROTOCOL, "Unknown DbProxy operation '" + op + "'.");
            return;
        }
        if (method.equals("OPTIONS")) {
            ex.send(204, null, new byte[0]);
            return;
        }
        if (!method.equals("POST")) {
            ex.addHeader("Allow", "POST, OPTIONS");
            sendError(ex, 405, DbError.KIND_PROTOCOL, "DbProxy operations use POST.");
            return;
        }
        if (!isSecure(ex)) {
            sendError(ex, 403, DbError.KIND_PROTOCOL, "DbProxy accepts HTTPS requests only.");
            return;
        }
        String contentType = ex.header("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith(CONTENT_TYPE)) {
            sendError(ex, 415, DbError.KIND_PROTOCOL, "Content-Type must be " + CONTENT_TYPE + ".");
            return;
        }
        byte[] body = readBody(ex);
        if (body == null) {
            sendError(ex, 413, DbError.KIND_LIMIT, "The request is larger than the service accepts.");
            return;
        }
        var w = new WireWriter(1024);
        int status = process(ex, op, body, w);
        ex.send(status, CONTENT_TYPE, w.toByteArray());
    }

    private void sendError(Exchange ex, int status, String kind, String message) throws IOException {
        var w = new WireWriter(256);
        w.beginStruct();
        w.field(F.ERROR);
        new DbError(kind, message).write(w);
        w.endStruct();
        ex.send(status, CONTENT_TYPE, w.toByteArray());
    }

    /** CORS (PROTOCOL.md 3.4): headers for an allowed origin; returns whether the origin is allowed. */
    private boolean applyCors(Exchange ex, String method) {
        String origin = ex.header("Origin");
        if (origin == null || origin.isEmpty()) return false;
        boolean allowed = false;
        for (String o : config.allowedOrigins) {
            String trimmed = o.endsWith("/") ? o.substring(0, o.length() - 1) : o;
            if (o.equals("*") || trimmed.equalsIgnoreCase(origin)) {
                allowed = true;
                break;
            }
        }
        if (!allowed) return false;
        ex.addHeader("Access-Control-Allow-Origin", origin);
        ex.addHeader("Vary", "Origin");
        if (method.equals("OPTIONS")) {
            ex.addHeader("Access-Control-Allow-Methods", "POST");
            ex.addHeader("Access-Control-Allow-Headers", "Content-Type");
            ex.addHeader("Access-Control-Max-Age", "600");
        }
        return true;
    }

    /** An entry of trustedProxies: an address (10.0.0.5) or a network (172.16.0.0/12, for containers). */
    private boolean isTrustedProxy(String address) {
        if (address == null) return false;
        for (String p : config.trustedProxies) {
            if (p.equals(address)) return true;
            int slash = p.indexOf('/');
            if (slash > 0) {
                try {
                    if (inNetwork(address, p.substring(0, slash).trim(), Integer.parseInt(p.substring(slash + 1).trim()))) return true;
                } catch (NumberFormatException ignored) {
                    // not a network: never matches
                }
            }
        }
        return false;
    }

    /** True when the IP literal lies in the network; IPv4-mapped IPv6 addresses count as IPv4. No name lookups. */
    static boolean inNetwork(String address, String network, int prefix) {
        if (!isIpLiteral(address) || !isIpLiteral(network)) return false;
        try {
            byte[] a = InetAddress.getByName(address).getAddress();
            byte[] n = InetAddress.getByName(network).getAddress();
            if (a.length != n.length || prefix < 0 || prefix > a.length * 8) return false;
            for (int bit = 0; bit < prefix; bit++) {
                int mask = 0x80 >> (bit % 8);
                if ((a[bit / 8] & mask) != (n[bit / 8] & mask)) return false;
            }
            return true;
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    private static boolean isIpLiteral(String s) {
        return s != null && !s.isEmpty() && s.matches("[0-9A-Fa-f:.]+") && (s.indexOf('.') >= 0 || s.indexOf(':') >= 0);
    }

    /** TLS on this hop, or X-Forwarded-Proto: https from a trusted proxy, or loopback when explicitly allowed. */
    private boolean isSecure(Exchange ex) {
        if (ex.isSecure()) return true;
        String remote = ex.remoteAddress();
        if (isTrustedProxy(remote)) {
            String proto = ex.header("X-Forwarded-Proto");
            if (proto != null && proto.trim().equalsIgnoreCase("https")) return true;
        }
        return config.allowInsecureLoopback && isLoopback(remote) && ex.header("X-Forwarded-For") == null;
    }

    static boolean isLoopback(String address) {
        if (address == null || address.isEmpty()) return false;
        char c = address.charAt(0);
        // Only IP literals are passed here; never resolve names.
        if (!(Character.isDigit(c) || c == ':' || c == '[')) return false;
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** The client address for limits and binding: the forwarded address when the peer is a trusted proxy. */
    private String clientAddress(Exchange ex) {
        String remote = ex.remoteAddress();
        if (isTrustedProxy(remote)) {
            String forwarded = ex.header("X-Forwarded-For");
            if (forwarded != null) {
                String[] parts = forwarded.split(",");
                for (int i = parts.length - 1; i >= 0; i--) {
                    String p = parts[i].trim();
                    if (!p.isEmpty() && !isTrustedProxy(p)) return p;
                }
            }
        }
        return remote == null ? "unknown" : remote;
    }

    private byte[] readBody(Exchange ex) throws IOException {
        long max = config.limits.maxRequestBytes;
        long declared = ex.contentLength();
        if (declared > max) {
            drain(ex, max);
            return null;
        }
        var out = new ByteArrayOutputStream(declared > 0 ? (int) declared : 1024);
        byte[] buf = new byte[16 * 1024];
        try (InputStream in = ex.body()) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > max) {
                    drain(in, max);
                    return null;
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static void drain(Exchange ex, long max) {
        try (InputStream in = ex.body()) {
            drain(in, max);
        } catch (IOException ignored) {
            // the response is sent anyway
        }
    }

    /** Reads (and discards) a bounded amount more so that the client can receive the response. */
    private static void drain(InputStream in, long max) {
        try {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while (total < max * 2 && (n = in.read(buf)) > 0) total += n;
        } catch (IOException ignored) {
            // the response is sent anyway
        }
    }

    // ------------------------------------------------------------------ dispatch

    private int process(Exchange ex, String op, byte[] body, WireWriter w) {
        WireStruct req;
        try {
            req = WireReader.decodeBody(body);
        } catch (WireFormatException e) {
            w.beginStruct();
            w.field(F.ERROR);
            new DbError(DbError.KIND_PROTOCOL, "Malformed DbProxy request: " + e.getMessage()).write(w);
            w.endStruct();
            return 400;
        }
        String client = clientAddress(ex);
        // Numbered requests (PROTOCOL.md 5.4): a resent request is answered from the replay cache, never run twice.
        if (op.equals("open") && req.getBinary(F.OPEN_NONCE) instanceof byte[] nonce && nonce.length == 16) {
            return withReplay(sessions.claimOpen(nonce), w, () -> run(ex, op, req, w, client));
        }
        if (!op.equals("open") && !op.equals("cancel") && req.has(F.SEQ)) {
            Session replaySession = sessions.tryFind(req.getBinary(F.CONNECTION_ID), req.getBinary(F.TOKEN), client);
            if (replaySession != null && replaySession.replay) {
                Session.Claim claim = replaySession.claimSequence(longOf(req.get(F.SEQ)), req.has(F.ACK) ? longOf(req.get(F.ACK)) : 0);
                return withReplay(claim, w, () -> run(ex, op, req, w, client));
            }
        }
        return run(ex, op, req, w, client);
    }

    private static long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }

    private int withReplay(Session.Claim claim, WireWriter w, java.util.function.IntSupplier run) {
        if (!claim.isNew()) {
            Session.Response r;
            try {
                r = claim.entry().get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return writeError(w, new ProxyException(new DbError(DbError.KIND_SERVER, "The DbProxy service is shutting down."), 503, e), null);
            } catch (java.util.concurrent.ExecutionException e) {
                return writeError(w, errorFor(e.getCause(), null, "replay"), null);
            }
            w.reset();
            w.writeRawBytes(r.body(), 0, r.body().length);
            return r.status();
        }
        try {
            int status = run.getAsInt();
            claim.entry().complete(new Session.Response(status, w.toByteArray()));
            return status;
        } catch (RuntimeException | Error t) {
            claim.entry().completeExceptionally(t);
            throw t;
        }
    }

    /** Runs one operation; every failure becomes an Error Struct (nothing escapes). */
    private int run(Exchange ex, String op, WireStruct req, WireWriter w, String client) {
        Session session = null;
        w.beginStruct();
        try {
            if (op.equals("open")) {
                open(ex, req, w, client);
            } else {
                session = sessions.find(req.getBinary(F.CONNECTION_ID), req.getBinary(F.TOKEN), client);
                if (op.equals("cancel")) {
                    cancel(ex, session, req);
                } else {
                    session.enterBusy();
                    try {
                        session.lock.lockInterruptibly();
                        try {
                            if (session.isDisposed()) throw ProxyException.session();
                            session.handle.beginOperation();
                            dispatch(ex, op, session, req, w);
                        } finally {
                            session.lock.unlock();
                        }
                    } finally {
                        session.exitBusy();
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return writeError(w, errorFor(t, session, op), session);
        }
        writeNotices(w, session);
        w.endStruct();
        return 200;
    }

    private static int writeError(WireWriter w, ProxyException pe, Session session) {
        w.reset();
        w.beginStruct();
        w.field(F.ERROR);
        pe.error().write(w);
        writeNotices(w, session);
        w.endStruct();
        return pe.httpStatus();
    }

    /** Java exceptions that travel as the BCL exception a .NET service would raise (kind exception). */
    private static String clrTypeOf(Throwable t) {
        return switch (t) {
            case NumberFormatException e -> "System.FormatException";
            case IllegalArgumentException e -> "System.ArgumentException";
            case java.util.concurrent.CancellationException e -> "System.OperationCanceledException";
            case IllegalStateException e -> "System.InvalidOperationException";
            case UnsupportedOperationException e -> "System.NotSupportedException";
            case ArithmeticException e -> "System.OverflowException";
            case ClassCastException e -> "System.InvalidCastException";
            case IndexOutOfBoundsException e -> "System.IndexOutOfRangeException";
            case java.util.concurrent.TimeoutException e -> "System.TimeoutException";
            default -> null;
        };
    }

    /**
     * The Error Struct of any failure (PROTOCOL.md 8.2): DbProxy errors as they are, hook rejections as kind rejected,
     * driver exceptions as the reference driver's exception, Java exceptions with a BCL counterpart as that type, and
     * anything else as kind server with its message and type (generic when hideServerErrorDetails is set).
     */
    ProxyException errorFor(Throwable t, Session session, String op) {
        if (t instanceof UncheckedError ue) t = ue.getCause();
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof DbProxyRejectedException r) {
            var e = new DbError(DbError.KIND_REJECTED, r.getMessage() == null ? "" : r.getMessage());
            if (r.number() != 0) e.number = r.number();
            e.sqlState = r.sqlState();
            return new ProxyException(e);
        }
        if (t instanceof WireFormatException wf) return ProxyException.protocol(wf.getMessage());
        if (t instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return new ProxyException(new DbError(DbError.KIND_SERVER, "The DbProxy service is shutting down."), 503, t);
        }
        if (session != null && (t instanceof SQLException || t instanceof DriverFailure)) {
            try {
                return session.handle.translate(t instanceof DriverFailure df ? df.getCause() : t);
            } catch (RuntimeException ex) {
                LOG.log(Level.SEVERE, "Translating an error of session " + session.diagnosticId() + " failed", ex);
            }
        }
        String where = "DbProxy operation " + op + " failed" + (session == null ? "" : " on session " + session.diagnosticId());
        String clr = clrTypeOf(t);
        if (clr != null) {
            LOG.log(Level.WARNING, where, t);
            return ProxyException.clr(clr, messageOf(t));
        }
        LOG.log(Level.SEVERE, where, t);
        return new ProxyException(serverError(t), 500, t);
    }

    private static String messageOf(Throwable t) {
        return t.getMessage() == null ? t.getClass().getName() : t.getMessage();
    }

    /** Kind server: the exception's message and type, or a generic message (hideServerErrorDetails). */
    private DbError serverError(Throwable t) {
        if (config.hideServerErrorDetails) return new DbError(DbError.KIND_SERVER, GENERIC_SERVER_ERROR);
        var e = new DbError(DbError.KIND_SERVER, messageOf(t));
        e.exceptionType = t.getClass().getName();
        return e;
    }

    /** Wraps a non-SQLException failure of a driver that the adapter knows how to translate. */
    public static final class DriverFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public DriverFailure(Throwable cause) {
            super(cause);
        }
    }

    /** Carries an Error (not an Exception) of a hook or an operation through the dispatch code. */
    private static final class UncheckedError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UncheckedError(Throwable cause) {
            super(cause);
        }
    }

    private static void writeNotices(WireWriter w, Session session) {
        if (session == null) return;
        List<DbError> notices;
        try {
            notices = session.handle.drainNotices();
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "Reading the notices of session " + session.diagnosticId() + " failed", ex);
            return;
        }
        if (notices.isEmpty()) return;
        w.field(F.NOTICES);
        w.beginList(notices.size());
        for (DbError n : notices) n.write(w);
    }

    private void dispatch(Exchange ex, String op, Session s, WireStruct req, WireWriter w) throws Exception {
        switch (op) {
            case "execute" -> execute(ex, s, req, w);
            case "fetch" -> fetch(ex, s, req, w);
            case "next-result" -> nextResult(ex, s, req, w);
            case "close-reader" -> closeReader(ex, s, req, w);
            case "reader-schema" -> readerSchema(ex, s, req, w);
            case "begin" -> begin(ex, s, req, w);
            case "commit" -> endTransaction(ex, s, req, true);
            case "rollback" -> rollback(ex, s, req);
            case "savepoint" -> savepoint(ex, s, req);
            case "get-schema" -> getSchema(ex, s, req, w);
            case "change-database" -> changeDatabase(ex, s, req, w);
            case "ping" -> hooked(context(DbProxyOperation.PING, s, ex), s, () -> null, true);
            case "close" -> hooked(context(DbProxyOperation.CLOSE, s, ex), s, () -> {
                sessions.remove(s, "closed by client");
                return null;
            }, false);
            default -> throw ProxyException.protocol("Unknown DbProxy operation '" + op + "'.");
        }
    }

    // ------------------------------------------------------------------ hooks

    /** A hook context with the session's identity filled in. */
    private static HookContext context(DbProxyOperation operation, Session s, Exchange ex) {
        var ctx = new HookContext(operation, ex == null ? null : ex.nativeRequest(), s.clientAddress);
        ctx.setTarget(s.target.name, s.target);
        ctx.setSessionId(s.diagnosticId());
        ctx.setUserName(s.userName);
        ctx.setSessionItems(s.items);
        ctx.setConnection(s.handle.connection());
        ctx.setTransactionId(s.transactionId);
        return ctx;
    }

    /**
     * Runs an operation through the hooks (directly when none are registered). Driver exceptions of the operation are
     * translated first, so that After-handlers see the error the client would get (a {@link ProxyException}).
     */
    private Object hooked(HookContext ctx, Session s, HookRunner.Operation operation, boolean canTakeOver) throws Exception {
        HookRunner.Operation translated = () -> {
            try {
                return operation.run();
            } catch (SQLException | DriverFailure e) {
                if (s == null) throw e;
                throw errorFor(e, s, ctx.operation().name());
            }
        };
        if (hooks.isEmpty()) return translated.run();
        try {
            return HookRunner.run(hooks, ctx, translated, canTakeOver);
        } catch (Exception e) {
            throw e;
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            throw new UncheckedError(t);
        }
    }

    private void notifySessionEnded(Session s, String reason) {
        if (!hooks.has(DbProxyOperation.SESSION_ENDED)) return;
        var ctx = new HookContext(DbProxyOperation.SESSION_ENDED, null, s.clientAddress);
        ctx.setTarget(s.target.name, s.target);
        ctx.setSessionId(s.diagnosticId());
        ctx.setUserName(s.userName);
        ctx.setSessionItems(s.items);
        ctx.setSessionEndReason(reason);
        Throwable failure = HookRunner.notify(hooks, ctx);
        if (failure != null) LOG.log(Level.SEVERE, "A DbProxy SESSION_ENDED hook failed for session " + s.diagnosticId() + ".", failure);
    }

    private static <T> T as(HookContext ctx, Object result, Class<T> type) throws ProxyException {
        if (type.isInstance(result)) return type.cast(result);
        throw ProxyException.invalidOperation("The DbProxy hooks of operation " + ctx.operation() + " produced a result of type "
                + (result == null ? "null" : result.getClass().getName()) + "; expected " + type.getName() + ".");
    }

    // ------------------------------------------------------------------ open

    private void open(Exchange ex, WireStruct req, WireWriter w, String client) throws Exception {
        String requestedTarget = req.getString(F.OPEN_TARGET);
        if (requestedTarget == null) throw ProxyException.protocol("open without target");
        sessions.countOpenAttempt(client);
        var options = new ArrayList<Map.Entry<String, String>>();
        List<Object> list = req.getList(F.OPEN_OPTIONS);
        if (list != null) {
            for (Object item : list) {
                if (item instanceof WireStruct kv && kv.getString(F.KV_KEY) != null) {
                    String v = kv.getString(F.KV_VALUE);
                    options.add(Map.entry(kv.getString(F.KV_KEY), v == null ? "" : v));
                }
            }
        }
        var request = new OpenRequest(requestedTarget, req.getString(F.OPEN_USER), req.getString(F.OPEN_PASSWORD), options,
                req.getInt32(F.OPEN_CONNECT_TIMEOUT, 15));
        var ctx = new HookContext(DbProxyOperation.OPEN, ex == null ? null : ex.nativeRequest(), client);
        ctx.setOpenRequest(request);
        ctx.setUserName(request.userName());
        ctx.setSessionItems(java.util.Collections.synchronizedMap(new HashMap<>()));
        TargetConfig requested = config.targets.get(requestedTarget);
        if (requested != null) ctx.setTarget(requested.name, requested);

        sessions.reserve(client);
        ConnectionHandle handle = null;
        try {
            Object result = hooked(ctx, null, () -> {
                // resolved after the Before-handlers, which may route the request to another target
                TargetConfig target = resolveTarget(request.targetName());
                ctx.setTarget(target.name, target);
                ProviderAdapter adapter = adapters.get(target.provider);
                var settings = adapter.settings(target, request.options());
                int connectTimeout = Math.min(Math.max(0, request.connectTimeout()), target.maxConnectTimeoutSeconds);
                ConnectionHandle h;
                try {
                    h = adapter.open(target, request.userName(), request.password(), settings, connectTimeout);
                } catch (ProxyException pe) {
                    throw pe;
                } catch (Exception e) {
                    throw adapter.translateOpenError(e);
                }
                ctx.setConnection(h.connection());
                return h;
            }, true);
            TargetConfig target = resolveTarget(request.targetName());
            ProviderAdapter adapter = adapters.get(target.provider);
            if (result instanceof ConnectionHandle h) {
                handle = h;
            } else if (result instanceof java.sql.Connection c) {
                handle = adapter.adopt(target, c);
            } else {
                as(ctx, result, ConnectionHandle.class);
            }
            byte[] id = sessions.newId();
            byte[] token = sessions.newToken();
            var session = new Session(id, token, client, target, adapter, handle, request.userName(), ctx.sessionItems());
            String database = handle.database();
            List<String> capabilities = new ArrayList<>();
            List<Object> requestedCapabilities = req.getList(F.OPEN_CAPABILITIES);
            if (requestedCapabilities != null && requestedCapabilities.contains(CAPABILITY_REPLAY)) {
                capabilities.add(CAPABILITY_REPLAY);
                session.replay = true;
            }
            sessions.add(session);
            LOG.info(() -> "DbProxy session " + session.diagnosticId() + " opened on target " + target.name + ".");

            var limits = config.limits;
            w.fieldBinary(F.OPEN_R_CONNECTION_ID, id);
            w.fieldBinary(F.OPEN_R_TOKEN, token);
            w.fieldString(F.OPEN_R_SERVER_VERSION, handle.serverVersion());
            w.fieldString(F.OPEN_R_DATABASE, database);
            w.fieldString(F.OPEN_R_DATA_SOURCE, target.revealDataSource ? handle.dataSource() : target.name);
            w.fieldInt32(F.OPEN_R_PROTOCOL_VERSION, Math.min(req.getInt32(F.OPEN_PROTOCOL_VERSION, 0), PROTOCOL_MINOR));
            w.fieldStringList(F.OPEN_R_CAPABILITIES, capabilities);
            w.fieldInt32(F.OPEN_R_IDLE_TIMEOUT, config.idleTimeoutSeconds);
            w.fieldString(F.OPEN_R_PROVIDER, adapter.name());
            w.field(F.OPEN_R_DIALECT);
            adapter.writeDialect(w);
            w.field(F.OPEN_R_LIMITS);
            w.beginStruct();
            w.fieldInt32(F.LIMIT_MAX_REQUEST_BYTES, limits.maxRequestBytes);
            w.fieldInt32(F.LIMIT_MAX_ROWS_PER_FETCH, limits.maxRowsPerFetch);
            w.fieldInt32(F.LIMIT_MAX_BYTES_PER_FETCH, limits.maxBytesPerFetch);
            w.fieldInt32(F.LIMIT_MAX_OPEN_READERS, limits.maxOpenReadersPerSession);
            w.fieldInt32(F.LIMIT_MAX_SESSIONS_PER_CLIENT, limits.maxSessionsPerClient);
            w.fieldInt32(F.LIMIT_MAX_SESSIONS, limits.maxSessions);
            w.fieldInt32(F.LIMIT_MAX_COMMAND_TIMEOUT, limits.maxCommandTimeoutSeconds);
            w.endStruct();
            w.fieldString(F.OPEN_R_SERVER_NAME, IMPLEMENTATION_NAME);
            writeNotices(w, session);
            handle = null; // owned by the session now
        } catch (Exception | Error e) {
            sessions.release(client);
            throw e;
        } finally {
            if (handle != null) handle.close();
        }
    }

    private TargetConfig resolveTarget(String name) throws ProxyException {
        TargetConfig target = name == null ? null : config.targets.get(name);
        if (target == null) throw ProxyException.target("Unknown DbProxy target '" + name + "'.");
        return target;
    }

    private void cancel(Exchange ex, Session s, WireStruct req) throws Exception {
        var ctx = context(DbProxyOperation.CANCEL, s, ex);
        ctx.setCancelMode(req.getInt32(F.CANCEL_MODE, 1));
        hooked(ctx, s, () -> {
            s.handle.cancel(ctx.cancelMode());
            return null;
        }, true);
    }

    // ------------------------------------------------------------------ execute

    private int capTimeout(int seconds) {
        int max = config.limits.maxCommandTimeoutSeconds;
        if (max <= 0) return Math.max(0, seconds);
        return seconds <= 0 ? max : Math.min(seconds, max);
    }

    private static final Object NO_ROWS = new Object();

    /** The value of a cell as a wire value object (what the reader writes, decoded). */
    private static Object cellValue(ProxyReader reader, int ordinal) {
        var tmp = new WireWriter(64);
        reader.writeCell(tmp, ordinal);
        return new WireReader(tmp.buffer(), 0, tmp.length()).readValue();
    }

    private void execute(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        int txId = req.getInt32(F.EXEC_TRANSACTION_ID);
        if (txId != 0 && txId != s.transactionId) {
            throw ProxyException.invalidOperation("The transaction is either not associated with the current connection or has been completed.");
        }
        int mode = req.getInt32(F.EXEC_MODE, CommandSpec.MODE_NON_QUERY);
        if (mode < 1 || mode > 3) throw ProxyException.protocol("Unknown execute mode " + mode);
        String text = req.getString(F.EXEC_COMMAND_TEXT);
        if (text == null) text = "";
        if (!s.readers.isEmpty()) {
            ReaderState newest = null;
            for (ReaderState r : s.readers.values()) newest = r;
            s.handle.checkNotBusy(newest.reader, newest.commandText);
        }
        s.handle.checkTransactionAssociation(txId != 0, s.inTransaction());
        if (mode == CommandSpec.MODE_READER && s.readers.size() >= config.limits.maxOpenReadersPerSession) {
            throw ProxyException.limit("A DbProxy session may have at most " + config.limits.maxOpenReadersPerSession + " open data readers.", 200);
        }
        var parameters = new ArrayList<ParamSpec>();
        List<Object> specs = req.getList(F.EXEC_PARAMETERS);
        if (specs != null) {
            for (Object o : specs) {
                if (!(o instanceof WireStruct ps)) throw ProxyException.protocol("Invalid parameter entry.");
                parameters.add(new ParamSpec(parameters.size(), ps));
            }
        }
        var command = new HookCommand(text, req.getInt32(F.EXEC_COMMAND_TYPE, CommandSpec.TEXT), capTimeout(req.getInt32(F.EXEC_COMMAND_TIMEOUT, 30)),
                parameters, req.getBool(F.EXEC_PREPARE), txId != 0);
        var ctx = context(DbProxyOperation.EXECUTE, s, ex);
        ctx.setCommand(command);
        ctx.setExecuteMode(mode == CommandSpec.MODE_NON_QUERY ? ExecuteMode.NON_QUERY : mode == CommandSpec.MODE_SCALAR ? ExecuteMode.SCALAR : ExecuteMode.READER);
        ctx.setBehavior(req.getInt32(F.EXEC_BEHAVIOR, 0));

        Object result = hooked(ctx, s, () -> {
            CommandSpec spec = command.toSpec(mode, ctx.behavior(), config.limits.maxCommandTimeoutSeconds);
            if (config.logCommandText && LOG.isLoggable(Level.FINE)) LOG.fine("Session " + s.diagnosticId() + " executes: " + spec.text);
            ProxyReader reader = s.handle.execute(spec);
            switch (mode) {
                case CommandSpec.MODE_NON_QUERY -> {
                    try {
                        do {
                            while (reader.read()) {
                                // rows of a SELECT run as non-query are read and discarded, as by the drivers
                            }
                        } while (reader.nextResult());
                    } finally {
                        reader.close();
                    }
                    return reader.recordsAffected();
                }
                case CommandSpec.MODE_SCALAR -> {
                    Object value = NO_ROWS;
                    try {
                        if (!reader.fields().isEmpty() && reader.read()) value = cellValue(reader, 0);
                    } finally {
                        reader.close();
                    }
                    return value == NO_ROWS ? null : value;
                }
                default -> {
                    return reader;
                }
            }
        }, true);
        List<ParamSpec> built = command.builtParameters();
        switch (mode) {
            case CommandSpec.MODE_NON_QUERY -> {
                w.fieldInt32(F.EXEC_R_RECORDS_AFFECTED, result instanceof Integer n ? n : as(ctx, result, Number.class).intValue());
                writeOutputs(w, F.EXEC_R_OUTPUTS, built);
            }
            case CommandSpec.MODE_SCALAR -> {
                writeOutputs(w, F.EXEC_R_OUTPUTS, built);
                if (result != null) {
                    w.field(F.EXEC_R_SCALAR);
                    w.writeValue(result);
                }
            }
            default -> {
                ProxyReader reader = as(ctx, result, ProxyReader.class);
                int id = s.nextId();
                var state = new ReaderState(id, reader, built, command.text(), ctx.behavior(), command);
                s.readers.put(id, state);
                try {
                    w.fieldInt32(F.EXEC_R_READER_ID, id);
                    w.field(F.EXEC_R_RESULT);
                    writeResultSet(s, w, state, req.getInt32(F.EXEC_MAX_ROWS, 100), req.getInt32(F.EXEC_MAX_BYTES, 256 * 1024));
                    w.fieldInt32(F.EXEC_R_RECORDS_AFFECTED, reader.recordsAffected());
                    writeOutputs(w, F.EXEC_R_OUTPUTS, built);
                } catch (Exception e) {
                    s.readers.remove(id);
                    try {
                        reader.close();
                    } catch (Exception ignored) {
                        // the original failure is reported
                    }
                    throw e;
                }
            }
        }
    }

    private static void writeOutputs(WireWriter w, int field, List<ParamSpec> parameters) {
        int count = 0;
        for (ParamSpec p : parameters) if (p.direction != ParamSpec.INPUT && p.index >= 0) count++;
        if (count == 0) return;
        w.field(field);
        w.beginList(count);
        for (ParamSpec p : parameters) {
            if (p.direction == ParamSpec.INPUT || p.index < 0) continue;
            w.beginStruct();
            w.fieldInt32(F.OUT_INDEX, p.index);
            if (p.currentValue != null) {
                w.field(F.OUT_VALUE);
                w.writeValue(p.currentValue);
            }
            w.endStruct();
        }
    }

    // ------------------------------------------------------------------ readers

    private void writeResultSet(Session s, WireWriter w, ReaderState state, int maxRows, int maxBytes) throws Exception {
        ProxyReader reader = state.reader;
        List<FieldInfo> fields = reader.fields();
        state.fields = fields;
        state.endOfResult = false;
        w.beginStruct();
        w.field(F.RS_FIELDS);
        w.beginList(fields.size());
        for (FieldInfo f : fields) {
            w.beginStruct();
            w.fieldString(F.FIELD_NAME, f.name);
            w.fieldString(F.FIELD_DATA_TYPE_NAME, f.dataTypeName);
            w.fieldString(F.FIELD_TYPE, f.fieldType);
            if (f.dynamicType) w.fieldBool(F.FIELD_DYNAMIC_TYPE, true);
            w.fieldString(F.FIELD_TYPE_ERROR, f.fieldTypeError);
            if (f.dataTypeFromValue) w.fieldBool(F.FIELD_DATA_TYPE_FROM_VALUE, true);
            if (f.precision != null) w.fieldInt32(F.FIELD_PRECISION, f.precision);
            if (f.scale != null) w.fieldInt32(F.FIELD_SCALE, f.scale);
            w.endStruct();
        }
        if ((state.behavior & (CommandSpec.KEY_INFO | CommandSpec.SCHEMA_ONLY)) != 0) {
            WireTable schema = reader.schemaTable();
            w.field(F.RS_SCHEMA_TABLE);
            if (schema == null) w.writeNull();
            else w.writeTable(schema);
        }
        w.fieldBool(F.RS_HAS_ROWS, reader.hasRows());
        w.field(F.RS_ROWS);
        boolean end = writeRows(s, w, state, maxRows, maxBytes);
        w.fieldBool(F.RS_END_OF_RESULT, end);
        writePendingError(w, F.RS_PENDING_ERROR, state);
        w.fieldInt32(F.RS_RECORDS_AFFECTED, reader.recordsAffected());
        if (reader.visibleFieldCount() != fields.size()) w.fieldInt32(F.RS_VISIBLE_FIELD_COUNT, reader.visibleFieldCount());
        w.endStruct();
    }

    private boolean writeRows(Session s, WireWriter w, ReaderState state, int maxRows, int maxBytes) {
        var limits = config.limits;
        maxRows = Math.max(1, Math.min(maxRows, limits.maxRowsPerFetch));
        maxBytes = Math.max(1024, Math.min(maxBytes, limits.maxBytesPerFetch));
        ProxyReader reader = state.reader;
        int columns = state.fields.size();
        w.writeTag(WireTag.ROW_BLOCK);
        w.writeVarint(columns);
        int countPosition = w.reserveUInt32();
        int start = w.length();
        int rows = 0;
        int rowStart = w.length();
        try {
            while (!state.endOfResult && rows < maxRows && w.length() - start < maxBytes) {
                rowStart = w.length();
                if (!reader.read()) {
                    state.endOfResult = true;
                    break;
                }
                for (int i = 0; i < columns; i++) reader.writeCell(w, i);
                rows++;
            }
        } catch (Exception | Error ex) {
            if (ex instanceof VirtualMachineError vme) throw vme;
            // Reading ahead must not move errors: the rows read so far are delivered and the error is raised by the
            // client when the application reads past them, exactly where the native driver raises it.
            w.truncate(rowStart);
            state.endOfResult = true;
            state.pendingError = errorFor(ex, s, "fetch").error();
        }
        w.patchUInt32(countPosition, rows);
        return state.endOfResult;
    }

    private static void writePendingError(WireWriter w, int field, ReaderState state) {
        DbError error = state.pendingError;
        if (error == null) return;
        state.pendingError = null;
        w.field(field);
        error.write(w);
    }

    private static ReaderState getReader(Session s, WireStruct req) throws ProxyException {
        ReaderState state = s.readers.get(req.getInt32(F.READER_ID));
        if (state == null) throw ProxyException.invalidOperation("Invalid attempt to read when the reader is closed.");
        return state;
    }

    private static HookContext readerContext(DbProxyOperation operation, Session s, ReaderState state, Exchange ex) {
        var ctx = context(operation, s, ex);
        ctx.setReader(state.reader);
        ctx.setCommand(state.command);
        return ctx;
    }

    private void fetch(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        ReaderState state = getReader(s, req);
        hooked(readerContext(DbProxyOperation.FETCH, s, state, ex), s, () -> {
            w.field(F.FETCH_R_ROWS);
            boolean end = writeRows(s, w, state, req.getInt32(F.FETCH_MAX_ROWS, 100), req.getInt32(F.FETCH_MAX_BYTES, 256 * 1024));
            w.fieldBool(F.FETCH_R_END_OF_RESULT, end);
            writePendingError(w, F.FETCH_R_PENDING_ERROR, state);
            return null;
        }, false);
    }

    private void nextResult(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        ReaderState state = getReader(s, req);
        hooked(readerContext(DbProxyOperation.NEXT_RESULT, s, state, ex), s, () -> {
            if (state.reader.nextResult()) {
                w.fieldBool(F.NEXT_R_HAS_RESULT, true);
                w.field(F.NEXT_R_RESULT);
                writeResultSet(s, w, state, req.getInt32(F.FETCH_MAX_ROWS, 100), req.getInt32(F.FETCH_MAX_BYTES, 256 * 1024));
                return true;
            }
            w.fieldBool(F.NEXT_R_HAS_RESULT, false);
            int records = closeReaderState(s, state);
            w.fieldInt32(F.NEXT_R_RECORDS_AFFECTED, records);
            writeOutputs(w, F.NEXT_R_OUTPUTS, state.parameters);
            return false;
        }, false);
    }

    private void closeReader(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        ReaderState state = s.readers.get(req.getInt32(F.READER_ID));
        if (state == null) return;
        hooked(readerContext(DbProxyOperation.CLOSE_READER, s, state, ex), s, () -> {
            int records = closeReaderState(s, state);
            w.fieldInt32(F.CLOSE_R_RECORDS_AFFECTED, records);
            writeOutputs(w, F.CLOSE_R_OUTPUTS, state.parameters);
            return null;
        }, false);
    }

    private static int closeReaderState(Session s, ReaderState state) throws Exception {
        s.readers.remove(state.id);
        state.reader.close();
        return state.reader.recordsAffected();
    }

    private void readerSchema(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        ReaderState state = getReader(s, req);
        boolean columns = req.getInt32(F.READER_SCHEMA_KIND, 1) == 2;
        var ctx = readerContext(DbProxyOperation.READER_SCHEMA, s, state, ex);
        Object result = hooked(ctx, s, () -> columns ? state.reader.columnSchema() : state.reader.schemaTable(), true);
        if (columns) {
            List<?> list = as(ctx, result, List.class);
            w.field(F.SCHEMA_R_COLUMNS);
            w.beginList(list.size());
            for (Object c : list) as(ctx, c, ColumnInfo.class).write(w);
            return;
        }
        w.field(F.SCHEMA_R_TABLE);
        if (result == null) w.writeNull();
        else w.writeTable(as(ctx, result, WireTable.class));
    }

    // ------------------------------------------------------------------ transactions

    private void begin(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        var ctx = context(DbProxyOperation.BEGIN_TRANSACTION, s, ex);
        ctx.setIsolationLevel(req.getInt32(F.BEGIN_ISOLATION_LEVEL, -1));
        Object result = hooked(ctx, s, () -> {
            if (s.inTransaction()) throw s.handle.nestedTransactionError();
            return s.handle.begin(ctx.isolationLevel());
        }, true);
        ConnectionHandle.TxInfo info = as(ctx, result, ConnectionHandle.TxInfo.class);
        s.transactionId = s.nextId();
        w.fieldInt32(F.BEGIN_R_TRANSACTION_ID, s.transactionId);
        w.fieldInt32(F.BEGIN_R_ISOLATION_LEVEL, info.isolationLevel());
        w.fieldBool(F.BEGIN_R_SUPPORTS_SAVEPOINTS, info.supportsSavepoints());
    }

    private static void checkTransaction(Session s, WireStruct req) throws ProxyException {
        int id = req.getInt32(F.TX_ID);
        if (s.transactionId == 0 || id != s.transactionId) {
            throw ProxyException.invalidOperation("This transaction has completed; it is no longer usable.");
        }
    }

    /** Commit or rollback of the whole transaction. Handled by a hook means the hook ended it itself. */
    private void endTransaction(Exchange ex, Session s, WireStruct req, boolean commit) throws Exception {
        checkTransaction(s, req);
        var ctx = context(commit ? DbProxyOperation.COMMIT : DbProxyOperation.ROLLBACK, s, ex);
        try {
            hooked(ctx, s, () -> {
                if (commit) s.handle.commit();
                else s.handle.rollback();
                return null;
            }, true);
        } finally {
            // a failed COMMIT still ends the transaction, as natively
            s.transactionId = 0;
        }
    }

    private void rollback(Exchange ex, Session s, WireStruct req) throws Exception {
        String savepoint = req.getString(F.ROLLBACK_SAVEPOINT);
        if (savepoint == null) {
            endTransaction(ex, s, req, false);
            return;
        }
        checkTransaction(s, req);
        var ctx = context(DbProxyOperation.ROLLBACK, s, ex);
        ctx.setSavepointName(savepoint);
        hooked(ctx, s, () -> {
            s.handle.rollbackTo(savepoint);
            return null;
        }, true);
    }

    private void savepoint(Exchange ex, Session s, WireStruct req) throws Exception {
        checkTransaction(s, req);
        String name = req.getString(F.SAVEPOINT_NAME);
        if (name == null) throw ProxyException.protocol("savepoint without name");
        boolean release = req.getInt32(F.SAVEPOINT_ACTION, 1) == 2;
        var ctx = context(DbProxyOperation.SAVEPOINT, s, ex);
        ctx.setSavepointName(name);
        hooked(ctx, s, () -> {
            if (release) s.handle.release(name);
            else s.handle.save(name);
            return null;
        }, true);
    }

    // ------------------------------------------------------------------ misc

    private void getSchema(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        var ctx = context(DbProxyOperation.GET_SCHEMA, s, ex);
        ctx.setSchemaCollection(req.getString(F.GET_SCHEMA_COLLECTION));
        List<Object> list = req.getList(F.GET_SCHEMA_RESTRICTIONS);
        if (list != null) {
            var restrictions = new ArrayList<String>();
            for (Object o : list) restrictions.add(o instanceof String str ? str : null);
            ctx.setSchemaRestrictions(restrictions);
        }
        Object result = hooked(ctx, s, () -> s.handle.getSchema(ctx.schemaCollection(), ctx.schemaRestrictions()), true);
        w.field(F.GET_SCHEMA_R_TABLE);
        w.writeTable(as(ctx, result, WireTable.class));
    }

    private void changeDatabase(Exchange ex, Session s, WireStruct req, WireWriter w) throws Exception {
        String name = req.getString(F.DATABASE);
        if (name == null) throw ProxyException.protocol("change-database without database");
        var ctx = context(DbProxyOperation.CHANGE_DATABASE, s, ex);
        ctx.setDatabaseName(name);
        Object result = hooked(ctx, s, () -> {
            if (!s.target.allowChangeDatabase) throw ProxyException.target("Changing the database is not allowed for this target.");
            return s.handle.changeDatabase(ctx.databaseName());
        }, true);
        w.fieldString(F.DATABASE, result instanceof String db ? db : s.handle.database());
    }

    @Override
    public void close() {
        sessions.close();
    }
}
