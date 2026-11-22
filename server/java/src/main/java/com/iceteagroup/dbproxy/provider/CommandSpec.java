// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

import java.util.List;

/** An execute request (PROTOCOL.md 6.8) after validation. */
public final class CommandSpec {
    public static final int TEXT = 1;
    public static final int STORED_PROCEDURE = 4;
    public static final int TABLE_DIRECT = 512;

    public static final int MODE_NON_QUERY = 1;
    public static final int MODE_SCALAR = 2;
    public static final int MODE_READER = 3;

    // System.Data.CommandBehavior flags
    public static final int SINGLE_RESULT = 1;
    public static final int SCHEMA_ONLY = 2;
    public static final int KEY_INFO = 4;
    public static final int SINGLE_ROW = 8;
    public static final int SEQUENTIAL_ACCESS = 16;
    public static final int CLOSE_CONNECTION = 32;

    public final String text;
    public final int commandType;
    /** Seconds, 0 = infinite (already capped by the server limit). */
    public final int timeoutSeconds;
    public final List<ParamSpec> parameters;
    public final int mode;
    public final int behavior;
    public final boolean prepare;
    /** The command runs in the session's transaction (transactionId matched). */
    public final boolean inTransaction;

    public CommandSpec(String text, int commandType, int timeoutSeconds, List<ParamSpec> parameters, int mode, int behavior,
            boolean prepare, boolean inTransaction) {
        this.text = text;
        this.commandType = commandType;
        this.timeoutSeconds = timeoutSeconds;
        this.parameters = parameters;
        this.mode = mode;
        this.behavior = behavior;
        this.prepare = prepare;
        this.inTransaction = inTransaction;
    }

    public boolean has(int behaviorFlag) {
        return (behavior & behaviorFlag) != 0;
    }
}
