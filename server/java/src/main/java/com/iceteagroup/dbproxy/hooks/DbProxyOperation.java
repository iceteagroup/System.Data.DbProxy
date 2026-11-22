// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/** The operations a hook can attach to (docs/HOOKS.md). Combine them with {@link EnumSet}, or use {@link #ALL}. */
public enum DbProxyOperation {
    OPEN,
    CLOSE,
    PING,
    CHANGE_DATABASE,
    BEGIN_TRANSACTION,
    COMMIT,
    ROLLBACK,
    SAVEPOINT,
    EXECUTE,
    EXECUTE_BATCH,
    FETCH,
    NEXT_RESULT,
    CLOSE_READER,
    READER_SCHEMA,
    GET_SCHEMA,
    CANCEL,
    /** A session ended (closed by the client, idle timeout, server shutdown). After-handlers only; a notification. */
    SESSION_ENDED;

    /** Every operation. */
    public static final Set<DbProxyOperation> ALL = Collections.unmodifiableSet(EnumSet.allOf(DbProxyOperation.class));

    /** Every operation except {@link #SESSION_ENDED}. */
    public static Set<DbProxyOperation> allExceptSessionEnded() {
        return EnumSet.complementOf(EnumSet.of(SESSION_ENDED));
    }
}
