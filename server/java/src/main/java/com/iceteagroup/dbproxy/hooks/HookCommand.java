// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import java.util.ArrayList;
import java.util.List;

/**
 * The command of an Execute operation as hooks see it: the client's text, type, timeout and parameters. Before-handlers
 * may change all of it; the provider then builds the real JDBC statement from it with the reference driver's rules
 * (for example sp_executesql for SQL Server, client-side substitution for MySQL).
 */
public final class HookCommand {
    /** System.Data.CommandType values. */
    public static final int TEXT = CommandSpec.TEXT;
    public static final int STORED_PROCEDURE = CommandSpec.STORED_PROCEDURE;
    public static final int TABLE_DIRECT = CommandSpec.TABLE_DIRECT;

    private String text;
    private int commandType;
    private int timeoutSeconds;
    private final List<HookParameter> parameters = new ArrayList<>();
    private final boolean prepare;
    private final boolean inTransaction;
    private List<ParamSpec> built;

    public HookCommand(String text, int commandType, int timeoutSeconds, List<ParamSpec> parameters, boolean prepare, boolean inTransaction) {
        this.text = text;
        this.commandType = commandType;
        this.timeoutSeconds = timeoutSeconds;
        for (ParamSpec p : parameters) this.parameters.add(HookParameter.of(p));
        this.prepare = prepare;
        this.inTransaction = inTransaction;
    }

    public String text() {
        return text;
    }

    public HookCommand setText(String text) {
        this.text = text == null ? "" : text;
        return this;
    }

    /** System.Data.CommandType: 1 Text, 4 StoredProcedure, 512 TableDirect. */
    public int commandType() {
        return commandType;
    }

    public HookCommand setCommandType(int commandType) {
        this.commandType = commandType;
        return this;
    }

    /** Seconds (0 = no timeout), already capped by the server's maxCommandTimeoutSeconds. */
    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    public HookCommand setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = Math.max(0, timeoutSeconds);
        return this;
    }

    /** The parameters (mutable: change values, add or remove parameters). */
    public List<HookParameter> parameters() {
        return parameters;
    }

    /** The parameter with the given name (with or without its marker), or null. */
    public HookParameter parameter(String name) {
        String bare = ParamSpec.bare(name);
        for (HookParameter p : parameters) if (ParamSpec.bare(p.name()).equalsIgnoreCase(bare)) return p;
        return null;
    }

    public boolean prepare() {
        return prepare;
    }

    /** Whether the command runs in the session's transaction. */
    public boolean inTransaction() {
        return inTransaction;
    }

    /** Builds the provider-facing command (called by the service after the Before-handlers). */
    public CommandSpec toSpec(int mode, int behavior, int maxTimeoutSeconds) {
        built = new ArrayList<>();
        for (HookParameter p : parameters) built.add(p.toSpec());
        int timeout = timeoutSeconds;
        if (maxTimeoutSeconds > 0) timeout = timeout <= 0 ? maxTimeoutSeconds : Math.min(timeout, maxTimeoutSeconds);
        return new CommandSpec(text, commandType, timeout, built, mode, behavior, prepare, inTransaction);
    }

    /** The provider-facing parameters of the last {@link #toSpec} (their output values), or a fresh list. */
    public List<ParamSpec> builtParameters() {
        if (built == null) {
            built = new ArrayList<>();
            for (HookParameter p : parameters) built.add(p.toSpec());
        }
        return built;
    }
}
