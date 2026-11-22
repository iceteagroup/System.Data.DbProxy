// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The registered hooks (docs/HOOKS.md). Handlers run in registration order: every Before-handler of an operation,
 * then the operation, then every After-handler.
 *
 * <pre>{@code
 * hooks.before(EnumSet.of(DbProxyOperation.EXECUTE), ctx -> {
 *         if (ctx.command().text().matches("(?is).*\\b(DROP|ALTER|TRUNCATE)\\b.*")) ctx.reject("No DDL here.", 50001, "42000");
 *     })
 *     .after(DbProxyOperation.ALL, ctx -> log.info(ctx.sessionId() + " " + ctx.operation() + (ctx.exception() == null ? " ok" : " failed")));
 * }</pre>
 */
public final class DbProxyHooks {
    private record Entry(Set<DbProxyOperation> operations, HookPhase phase, DbProxyHook handler) {
    }

    private final List<Entry> entries = new CopyOnWriteArrayList<>();

    /** Adds a handler that runs before the given operations. */
    public DbProxyHooks before(Set<DbProxyOperation> operations, DbProxyHook handler) {
        return add(operations, HookPhase.BEFORE, handler);
    }

    /** Adds a handler that runs before one operation. */
    public DbProxyHooks before(DbProxyOperation operation, DbProxyHook handler) {
        return add(EnumSet.of(operation), HookPhase.BEFORE, handler);
    }

    /** Adds a handler that runs after the given operations (for every outcome). */
    public DbProxyHooks after(Set<DbProxyOperation> operations, DbProxyHook handler) {
        return add(operations, HookPhase.AFTER, handler);
    }

    /** Adds a handler that runs after one operation (for every outcome). */
    public DbProxyHooks after(DbProxyOperation operation, DbProxyHook handler) {
        return add(EnumSet.of(operation), HookPhase.AFTER, handler);
    }

    /** Adds both phases of a hook object. */
    public DbProxyHooks add(DbProxyHookHandler hook) {
        Objects.requireNonNull(hook, "hook");
        Set<DbProxyOperation> ops = hook.operations();
        add(ops, HookPhase.BEFORE, hook::before);
        return add(ops, HookPhase.AFTER, hook::after);
    }

    private DbProxyHooks add(Set<DbProxyOperation> operations, HookPhase phase, DbProxyHook handler) {
        Objects.requireNonNull(operations, "operations");
        Objects.requireNonNull(handler, "handler");
        Set<DbProxyOperation> copy = operations.isEmpty() ? EnumSet.noneOf(DbProxyOperation.class) : EnumSet.copyOf(operations);
        entries.add(new Entry(copy, phase, handler));
        return this;
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Whether any handler is registered for the operation. */
    public boolean has(DbProxyOperation operation) {
        for (Entry e : entries) if (e.operations.contains(operation)) return true;
        return false;
    }

    /** The handlers of an operation and phase, in registration order. */
    public List<DbProxyHook> handlers(DbProxyOperation operation, HookPhase phase) {
        var list = new ArrayList<DbProxyHook>();
        for (Entry e : entries) if (e.phase == phase && e.operations.contains(operation)) list.add(e.handler);
        return list;
    }
}
