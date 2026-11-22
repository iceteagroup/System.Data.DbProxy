// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

/**
 * Runs the Before chain, the operation and the After chain (docs/HOOKS.md). Used by the service; every exception of a
 * handler or of the operation ends up in {@link HookContext#exception()} and is rethrown at the end, so the service
 * answers it as an Error Struct.
 */
public final class HookRunner {
    private HookRunner() {
    }

    /** The operation proper. */
    @FunctionalInterface
    public interface Operation {
        Object run() throws Exception;
    }

    /**
     * Runs an operation through the hooks.
     *
     * @param canTakeOver false for operations that cannot be taken over (FETCH, NEXT_RESULT, CLOSE_READER, CLOSE):
     *     Handled then only ends the Before chain
     * @return the final result
     */
    public static Object run(DbProxyHooks hooks, HookContext ctx, Operation operation, boolean canTakeOver) throws Throwable {
        ctx.setPhase(HookPhase.BEFORE);
        for (DbProxyHook h : hooks.handlers(ctx.operation(), HookPhase.BEFORE)) {
            try {
                h.handle(ctx);
            } catch (Throwable t) {
                rethrowIfFatal(t);
                ctx.setException(t);
            }
            if (ctx.exception() != null || ctx.handled()) break;
        }
        Object produced = null;
        if (!canTakeOver) ctx.setHandled(false);
        if (ctx.exception() == null && !ctx.handled()) {
            try {
                produced = operation.run();
                ctx.setResult(produced);
            } catch (Throwable t) {
                rethrowIfFatal(t);
                ctx.setException(t);
            }
        }
        ctx.setPhase(HookPhase.AFTER);
        ctx.setHandled(false);
        for (DbProxyHook h : hooks.handlers(ctx.operation(), HookPhase.AFTER)) {
            try {
                h.handle(ctx);
            } catch (Throwable t) {
                rethrowIfFatal(t);
                ctx.setException(t);
            }
            if (ctx.handled()) break;
        }
        Throwable failure = ctx.exception();
        if (failure != null) {
            // A resource the operation produced is not handed out when the outcome is a failure.
            closeQuietly(produced);
            if (ctx.result() != produced) closeQuietly(ctx.result());
            throw failure;
        }
        return ctx.result();
    }

    /** Runs notification handlers (SESSION_ENDED): every handler runs; the first failure is returned, never thrown. */
    public static Throwable notify(DbProxyHooks hooks, HookContext ctx) {
        ctx.setPhase(HookPhase.AFTER);
        Throwable first = null;
        for (DbProxyHook h : hooks.handlers(ctx.operation(), HookPhase.AFTER)) {
            try {
                h.handle(ctx);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
                if (first == null) first = t;
            }
        }
        return first;
    }

    private static void rethrowIfFatal(Throwable t) {
        if (t instanceof VirtualMachineError vme) throw vme;
    }

    private static void closeQuietly(Object value) {
        if (value instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // the failure being reported matters more
            }
        }
    }
}
