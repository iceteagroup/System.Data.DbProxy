// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

/** System.Data.IsolationLevel values, as the protocol carries them. */
public enum IsolationLevel {
    UNSPECIFIED(-1),
    CHAOS(16),
    READ_UNCOMMITTED(256),
    READ_COMMITTED(4096),
    REPEATABLE_READ(65536),
    SERIALIZABLE(1048576),
    SNAPSHOT(16777216);

    private final int value;

    IsolationLevel(int value) {
        this.value = value;
    }

    public int value() {
        return value;
    }

    /** The level of a protocol value, or null for a value outside the enumeration. */
    public static IsolationLevel of(int value) {
        for (IsolationLevel l : values()) if (l.value == value) return l;
        return null;
    }
}
