// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

/** A hook handler: inspects and may change the context of one operation (see {@link HookContext}). */
@FunctionalInterface
public interface DbProxyHook {
    void handle(HookContext context) throws Exception;
}
