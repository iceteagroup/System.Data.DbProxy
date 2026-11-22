// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import com.iceteagroup.dbproxy.config.TargetConfig;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProviderAdapter;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.HashMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One DbProxy session: one real connection, its transaction and its open readers (PROTOCOL.md 5.3). */
public final class Session {
    private static final Logger LOG = Logger.getLogger(Session.class.getName());

    final byte[] id;
    final String key;
    private final byte[] tokenHash;
    final String clientAddress;
    final TargetConfig target;
    final ProviderAdapter adapter;
    final ConnectionHandle handle;
    /** The database user that opened the session (hooks). */
    final String userName;
    /** State hooks keep for the life of the session. */
    final Map<String, Object> items;
    /** Numbered requests (capability "replay", PROTOCOL.md 5.4) were negotiated. */
    volatile boolean replay;
    private final TreeMap<Long, CompletableFuture<Response>> replayCache = new TreeMap<>();
    static final int MAX_REPLAY_ENTRIES = 8;
    /** Serialises operations in arrival order (cancel excepted). */
    final ReentrantLock lock = new ReentrantLock(true);

    private int nextId;
    int transactionId;
    final Map<Integer, ReaderState> readers = new LinkedHashMap<>();

    private final AtomicInteger busy = new AtomicInteger();
    private volatile long lastActivityNanos = System.nanoTime();
    private volatile boolean disposed;

    Session(byte[] id, byte[] token, String clientAddress, TargetConfig target, ProviderAdapter adapter, ConnectionHandle handle) {
        this(id, token, clientAddress, target, adapter, handle, null, null);
    }

    Session(byte[] id, byte[] token, String clientAddress, TargetConfig target, ProviderAdapter adapter, ConnectionHandle handle, String userName,
            Map<String, Object> items) {
        this.userName = userName;
        this.items = items != null ? items : Collections.synchronizedMap(new HashMap<>());
        this.id = id;
        this.key = HexFormat.of().formatHex(id);
        this.tokenHash = sha256(token);
        this.clientAddress = clientAddress;
        this.target = target;
        this.adapter = adapter;
        this.handle = handle;
    }

    /** First 4 bytes of the id in hex: the only part of it that is logged. */
    public String diagnosticId() {
        return key.substring(0, 8);
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Constant-time comparison of the token's hash with the stored hash. */
    boolean verifyToken(byte[] token) {
        if (token == null || token.length != 32) return false;
        return MessageDigest.isEqual(sha256(token), tokenHash);
    }

    /** A complete response (HTTP status and body), as the replay cache keeps it. */
    record Response(int status, byte[] body) {
    }

    /** A claim on a sequence number: the first request with it runs, resends wait for its response. */
    record Claim(boolean isNew, CompletableFuture<Response> entry) {
    }

    /** Claims a sequence number and discards the responses the client has acknowledged (PROTOCOL.md 5.4). */
    Claim claimSequence(long seq, long ack) {
        synchronized (replayCache) {
            replayCache.headMap(ack, true).clear();
            CompletableFuture<Response> existing = replayCache.get(seq);
            if (existing != null) return new Claim(false, existing);
            var entry = new CompletableFuture<Response>();
            replayCache.put(seq, entry);
            while (replayCache.size() > MAX_REPLAY_ENTRIES) replayCache.pollFirstEntry();
            return new Claim(true, entry);
        }
    }

    int nextId() {
        return ++nextId;
    }

    boolean inTransaction() {
        return transactionId != 0;
    }

    boolean isDisposed() {
        return disposed;
    }

    void touch() {
        lastActivityNanos = System.nanoTime();
    }

    void enterBusy() {
        busy.incrementAndGet();
        touch();
    }

    void exitBusy() {
        touch();
        busy.decrementAndGet();
    }

    boolean isIdleFor(long idleNanos) {
        return busy.get() == 0 && System.nanoTime() - lastActivityNanos > idleNanos;
    }

    /**
     * Closes readers, rolls back an open transaction and closes the real connection. Idempotent. When the client
     * closes the connection, open readers are closed as the drivers close them on Connection.Close (the remaining
     * results are consumed, so the rest of the command runs and its implicit transaction commits — measured with all
     * four reference drivers, StreamingTests.ConnectionClosedWithAReaderOpen); when the session ends otherwise (idle
     * timeout, shutdown) they are abandoned, so the database rolls back what the command has not completed.
     */
    void dispose(boolean closedByClient) {
        if (disposed) return;
        disposed = true;
        for (ReaderState r : new ArrayList<>(readers.values())) {
            try {
                if (closedByClient) r.reader.close();
                else r.reader.abandon();
            } catch (Exception ex) {
                LOG.log(Level.FINE, "Closing a reader of session " + diagnosticId() + " failed", ex);
            }
        }
        readers.clear();
        if (transactionId != 0) {
            try {
                handle.rollback();
            } catch (Exception ex) {
                LOG.log(Level.FINE, "Rolling back session " + diagnosticId() + " failed", ex);
            }
            transactionId = 0;
        }
        handle.close();
    }

    /** An open server-side reader. */
    static final class ReaderState {
        final int id;
        final ProxyReader reader;
        final List<ParamSpec> parameters;
        final String commandText;
        final int behavior;
        /** The command as hooks see it (FETCH, NEXT_RESULT, CLOSE_READER, READER_SCHEMA contexts). */
        final com.iceteagroup.dbproxy.hooks.HookCommand command;
        List<FieldInfo> fields = List.of();
        boolean endOfResult;
        DbError pendingError;

        ReaderState(int id, ProxyReader reader, List<ParamSpec> parameters, String commandText, int behavior,
                com.iceteagroup.dbproxy.hooks.HookCommand command) {
            this.command = command;
            this.id = id;
            this.reader = reader;
            this.parameters = parameters;
            this.commandText = commandText;
            this.behavior = behavior;
        }
    }
}
