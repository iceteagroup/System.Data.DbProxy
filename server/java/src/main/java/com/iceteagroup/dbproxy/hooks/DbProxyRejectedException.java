// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

/**
 * Thrown by a hook (directly or through {@link HookContext#reject}) to refuse an operation. The client receives a
 * DbProxyException with {@code Kind == "rejected"}, this message, number and SQL state.
 */
public final class DbProxyRejectedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final int number;
    private final String sqlState;

    public DbProxyRejectedException(String message) {
        this(message, 0, null);
    }

    public DbProxyRejectedException(String message, int number, String sqlState) {
        super(message, null, false, false);
        this.number = number;
        this.sqlState = sqlState;
    }

    public int number() {
        return number;
    }

    public String sqlState() {
        return sqlState;
    }
}
