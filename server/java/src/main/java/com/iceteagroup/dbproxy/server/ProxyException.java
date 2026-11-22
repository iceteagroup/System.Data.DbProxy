// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

/** An exception that travels to the client as an Error Struct (PROTOCOL.md 8), with the HTTP status to use. */
public class ProxyException extends Exception {
    private static final long serialVersionUID = 1L;

    public static final String SESSION_MESSAGE = "The DbProxy session does not exist or has expired.";

    private final transient DbError error;
    private final int httpStatus;

    public ProxyException(DbError error) {
        this(error, 200, null);
    }

    public ProxyException(DbError error, int httpStatus, Throwable cause) {
        super(error.message, cause, false, false);
        this.error = error;
        this.httpStatus = httpStatus;
    }

    public DbError error() {
        return error;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public static ProxyException session() {
        return new ProxyException(new DbError(DbError.KIND_SESSION, SESSION_MESSAGE));
    }

    public static ProxyException target(String message) {
        return new ProxyException(new DbError(DbError.KIND_TARGET, message));
    }

    public static ProxyException limit(String message, int httpStatus) {
        return new ProxyException(new DbError(DbError.KIND_LIMIT, message), httpStatus, null);
    }

    public static ProxyException protocol(String message) {
        return new ProxyException(new DbError(DbError.KIND_PROTOCOL, message), 400, null);
    }

    /** A BCL exception the reference driver (or ADO.NET) would throw, e.g. System.InvalidOperationException. */
    public static ProxyException clr(String clrType, String message) {
        return new ProxyException(DbError.exception(clrType, message));
    }

    public static ProxyException invalidOperation(String message) {
        return clr("System.InvalidOperationException", message);
    }

    public static ProxyException canceled(String message) {
        return new ProxyException(new DbError(DbError.KIND_CANCELED, message));
    }
}
