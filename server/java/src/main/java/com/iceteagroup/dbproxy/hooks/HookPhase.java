// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

/** When a handler runs: before the operation (it can change, take over or reject it) or after it. */
public enum HookPhase {
    BEFORE,
    AFTER
}
