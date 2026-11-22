// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import java.util.Set;

/**
 * A hook as a class with both phases, registered with {@link DbProxyHooks#add(DbProxyHookHandler)} (or, for the
 * standalone server and the filter, through {@link java.util.ServiceLoader}).
 */
public interface DbProxyHookHandler {
    /** The operations this hook wants to see. */
    Set<DbProxyOperation> operations();

    /** Runs before the operation. */
    default void before(HookContext context) throws Exception {
    }

    /** Runs after the operation (also after a failure or a rejection; see {@link HookContext#exception()}). */
    default void after(HookContext context) throws Exception {
    }
}
