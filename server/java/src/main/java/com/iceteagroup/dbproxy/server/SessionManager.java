// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import com.iceteagroup.dbproxy.config.ServerConfig;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Holds the sessions of the server, enforces session limits and closes idle sessions (PROTOCOL.md 5). */
final class SessionManager implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(SessionManager.class.getName());

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Integer> perClient = new ConcurrentHashMap<>();
    private final Map<String, long[]> openAttempts = new ConcurrentHashMap<>();
    private final ServerConfig config;
    private final ScheduledExecutorService sweeper;
    /** Called after a session was removed (SESSION_ENDED hooks); never throws. */
    volatile java.util.function.BiConsumer<Session, String> onEnded;
    private final Map<String, OpenNonce> opens = new ConcurrentHashMap<>();
    static final int MAX_OPEN_NONCES = 10_000;
    private static final long OPEN_NONCE_NANOS = TimeUnit.MINUTES.toNanos(2);

    /** The response of an open with a nonce (PROTOCOL.md 5.4), remembered for two minutes. */
    record OpenNonce(java.util.concurrent.CompletableFuture<Session.Response> entry, long expires) {
    }

    SessionManager(ServerConfig config) {
        this.config = config;
        sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "dbproxy-idle-sweeper");
            t.setDaemon(true);
            return t;
        });
        long period = Math.max(1, Math.min(15, config.idleTimeoutSeconds / 4));
        sweeper.scheduleWithFixedDelay(this::sweep, period, period, TimeUnit.SECONDS);
    }

    int count() {
        return sessions.size();
    }

    /** Reserves a session slot for a client; throws a limit error (HTTP 429) when a limit is reached. */
    void reserve(String client) throws ProxyException {
        var limits = config.limits;
        if (sessions.size() >= limits.maxSessions)
            throw ProxyException.limit("The DbProxy service has reached its maximum number of sessions.", 429);
        int n = perClient.merge(client, 1, Integer::sum);
        if (n > limits.maxSessionsPerClient) {
            release(client);
            throw ProxyException.limit("Too many DbProxy sessions are open from this client address.", 429);
        }
    }

    /** Counts an open attempt; a limit error (HTTP 429) above limits.maxOpenAttemptsPerMinute. */
    void countOpenAttempt(String client) throws ProxyException {
        int max = config.limits.maxOpenAttemptsPerMinute;
        if (max <= 0) return;
        long window = System.currentTimeMillis() / 60_000;
        long[] entry = openAttempts.compute(client, (k, e) -> e == null || e[0] != window ? new long[] {window, 1} : new long[] {window, e[1] + 1});
        if (openAttempts.size() > 10_000) openAttempts.entrySet().removeIf(e -> e.getValue()[0] < window);
        if (entry[1] > max) throw ProxyException.limit("Too many connection attempts from this client address; try again later.", 429);
    }

    void release(String client) {
        perClient.computeIfPresent(client, (k, c) -> c <= 1 ? null : c - 1);
    }

    byte[] newId() {
        byte[] b = new byte[16];
        random.nextBytes(b);
        return b;
    }

    byte[] newToken() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return b;
    }

    void add(Session s) {
        sessions.put(s.key, s);
    }

    /**
     * Finds a session and checks its token (and client address when configured). Unknown ids and wrong tokens fail
     * identically, so that the error is no oracle for valid ids.
     */
    Session find(byte[] id, byte[] token, String client) throws ProxyException {
        if (id == null || id.length != 16) throw ProxyException.session();
        Session s = sessions.get(HexFormat.of().formatHex(id));
        if (s == null) {
            Session.sha256(token == null ? new byte[0] : token); // same work as for a known id
            throw ProxyException.session();
        }
        if (!s.verifyToken(token) || s.isDisposed()) throw ProxyException.session();
        if (config.bindSessionsToClientAddress && !s.clientAddress.equals(client)) throw ProxyException.session();
        return s;
    }

    /** Finds a session without failing (replay bookkeeping happens before normal processing). */
    Session tryFind(byte[] id, byte[] token, String client) {
        try {
            return find(id, token, client);
        } catch (ProxyException ex) {
            return null;
        }
    }

    /** Claims an open nonce: the first open with it runs, resends get (or wait for) its response. */
    Session.Claim claimOpen(byte[] nonce) {
        long now = System.nanoTime();
        if (opens.size() >= MAX_OPEN_NONCES) opens.values().removeIf(o -> now - o.expires() > 0);
        var created = new OpenNonce(new java.util.concurrent.CompletableFuture<>(), now + OPEN_NONCE_NANOS);
        // Bounded: past the cap a resent open is simply not recognised (the client then opens a second session,
        // which the idle sweeper closes).
        if (opens.size() >= MAX_OPEN_NONCES) return new Session.Claim(true, created.entry());
        OpenNonce actual = opens.compute(HexFormat.of().formatHex(nonce), (k, o) -> o == null || now - o.expires() > 0 ? created : o);
        return new Session.Claim(actual == created, actual.entry());
    }

    /** Removes and disposes a session (caller holds its lock or the session is otherwise idle). */
    void remove(Session s, String reason) {
        boolean removed = sessions.remove(s.key, s);
        if (removed) {
            release(s.clientAddress);
            LOG.info(() -> "DbProxy session " + s.diagnosticId() + " on target " + s.target.name + " closed (" + reason + ").");
        }
        try {
            s.dispose("closed by client".equals(reason));
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "Disposing session " + s.diagnosticId() + " failed", ex);
        }
        var ended = onEnded;
        if (removed && ended != null) {
            try {
                ended.accept(s, reason);
            } catch (RuntimeException ex) {
                LOG.log(Level.SEVERE, "A DbProxy SESSION_ENDED hook failed for session " + s.diagnosticId(), ex);
            }
        }
    }

    private void sweep() {
        long idle = TimeUnit.SECONDS.toNanos(Math.max(1, config.idleTimeoutSeconds));
        for (Session s : sessions.values()) {
            try {
                if (s.isIdleFor(idle) && s.lock.tryLock()) {
                    try {
                        if (s.isIdleFor(idle)) remove(s, "idle timeout");
                    } finally {
                        s.lock.unlock();
                    }
                }
            } catch (Throwable ex) {
                if (ex instanceof VirtualMachineError vme) throw vme;
                LOG.log(Level.WARNING, "Idle sweep of session " + s.diagnosticId() + " failed", ex);
            }
        }
        long now = System.nanoTime();
        try {
            opens.values().removeIf(o -> now - o.expires() > 0);
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "Pruning open nonces failed", ex);
        }
    }

    @Override
    public void close() {
        sweeper.shutdownNow();
        for (Session s : sessions.values()) {
            s.lock.lock();
            try {
                remove(s, "server shutdown");
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "Closing session " + s.diagnosticId() + " at shutdown failed", ex);
            } finally {
                s.lock.unlock();
            }
        }
    }
}
