// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * An Error Struct (PROTOCOL.md 8.1): what the client turns into the exception the application sees. Database errors
 * carry the reference .NET driver's exception type, message, error code and provider fields.
 */
public final class DbError {
    public static final String KIND_DATABASE = "database";
    public static final String KIND_EXCEPTION = "exception";
    public static final String KIND_CANCELED = "canceled";
    public static final String KIND_SESSION = "session";
    public static final String KIND_TARGET = "target";
    public static final String KIND_LIMIT = "limit";
    public static final String KIND_PROTOCOL = "protocol";
    public static final String KIND_SERVER = "server";
    /** A server-side hook refused the operation (docs/HOOKS.md). */
    public static final String KIND_REJECTED = "rejected";
    public static final String KIND_NOTICE = "notice";

    public String kind;
    public String message;
    public String exceptionType;
    public Integer errorCode;
    public String sqlState;
    public Integer number;
    public Integer state;
    public Integer errorClass;
    public String server;
    public String procedure;
    public Integer lineNumber;
    public boolean isTransient;
    public List<DbError> errors;
    public List<Map.Entry<String, Object>> properties;

    public DbError() {
    }

    public DbError(String kind, String message) {
        this.kind = kind;
        this.message = message;
    }

    /** A non-database exception of a BCL type (kind exception), e.g. System.InvalidOperationException. */
    public static DbError exception(String clrType, String message) {
        var e = new DbError(KIND_EXCEPTION, message);
        e.exceptionType = clrType;
        return e;
    }

    public DbError property(String name, Object value) {
        if (properties == null) properties = new ArrayList<>();
        properties.add(Map.entry(name, value));
        return this;
    }

    public Object propertyValue(String name) {
        if (properties == null) return null;
        for (var p : properties) if (p.getKey().equals(name)) return p.getValue();
        return null;
    }

    /** Writes this error as a Struct value. */
    public void write(WireWriter w) {
        w.beginStruct();
        writeFields(w, true);
        w.endStruct();
    }

    private void writeFields(WireWriter w, boolean top) {
        w.fieldString(F.ERR_KIND, kind);
        w.fieldString(F.ERR_MESSAGE, message == null ? "" : message);
        w.fieldString(F.ERR_EXCEPTION_TYPE, exceptionType);
        if (errorCode != null) w.fieldInt32(F.ERR_ERROR_CODE, errorCode);
        w.fieldString(F.ERR_SQL_STATE, sqlState);
        if (number != null) w.fieldInt32(F.ERR_NUMBER, number);
        if (state != null) w.fieldInt32(F.ERR_STATE, state);
        if (errorClass != null) w.fieldInt32(F.ERR_CLASS, errorClass);
        w.fieldString(F.ERR_SERVER, server);
        w.fieldString(F.ERR_PROCEDURE, procedure);
        if (lineNumber != null) w.fieldInt32(F.ERR_LINE_NUMBER, lineNumber);
        if (top && isTransient) w.fieldBool(F.ERR_IS_TRANSIENT, true);
        if (top && errors != null && !errors.isEmpty()) {
            w.field(F.ERR_ERRORS);
            w.beginList(errors.size());
            for (DbError e : errors) {
                w.beginStruct();
                e.writeFields(w, false);
                w.endStruct();
            }
        }
        if (properties != null && !properties.isEmpty()) {
            w.field(F.ERR_PROPERTIES);
            w.beginList(properties.size());
            for (var p : properties) {
                w.beginStruct();
                w.fieldString(F.KV_KEY, p.getKey());
                w.field(F.KV_VALUE);
                w.writeValue(p.getValue());
                w.endStruct();
            }
        }
    }

    @Override
    public String toString() {
        return kind + ": " + (exceptionType == null ? "" : exceptionType + ": ") + message;
    }
}
