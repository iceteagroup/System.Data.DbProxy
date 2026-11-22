// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.WireStruct;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;

/** A command parameter as the client sent it (PROTOCOL.md 6.8.1), plus its current (output) value. */
public final class ParamSpec {
    public static final int INPUT = 1;
    public static final int OUTPUT = 2;
    public static final int INPUT_OUTPUT = 3;
    public static final int RETURN_VALUE = 6;

    public final int index;
    public final String name;
    public final int direction;
    /** System.Data.DbType value, or null when the application never set it. */
    public final Integer dbType;
    public final int size;
    public final int precision;
    public final int scale;
    public final boolean isNullable;
    /** True when the client sent a value (absent = the parameter's Value is null, not DBNull). */
    public final boolean hasValue;
    /** The value: a wire value object, DbNull for DBNull; null when absent. */
    public final Object value;
    public final String dataTypeName;

    /** The parameter's Value as the application would see it now (outputs); null = absent. */
    public Object currentValue;

    public ParamSpec(int index, WireStruct s) {
        this.index = index;
        this.name = s.getString(F.PARAM_NAME) == null ? "" : s.getString(F.PARAM_NAME);
        this.direction = s.getInt32(F.PARAM_DIRECTION, INPUT);
        this.dbType = s.get(F.PARAM_DB_TYPE) instanceof Integer i ? i : null;
        this.size = s.getInt32(F.PARAM_SIZE, 0);
        this.precision = s.getInt32(F.PARAM_PRECISION, 0);
        this.scale = s.getInt32(F.PARAM_SCALE, 0);
        this.isNullable = s.getBool(F.PARAM_IS_NULLABLE);
        this.hasValue = s.has(F.PARAM_VALUE);
        this.value = s.get(F.PARAM_VALUE);
        String dtn = s.getString(F.PARAM_DATA_TYPE_NAME);
        this.dataTypeName = dtn == null || dtn.isEmpty() ? null : dtn;
        this.currentValue = value;
    }

    public ParamSpec(int index, String name, int direction, Integer dbType, int size, int precision, int scale, boolean isNullable, boolean hasValue,
            Object value, String dataTypeName) {
        this.index = index;
        this.name = name == null ? "" : name;
        this.direction = direction;
        this.dbType = dbType;
        this.size = size;
        this.precision = precision;
        this.scale = scale;
        this.isNullable = isNullable;
        this.hasValue = hasValue;
        this.value = hasValue ? value : null;
        this.dataTypeName = dataTypeName == null || dataTypeName.isEmpty() ? null : dataTypeName;
        this.currentValue = this.value;
    }

    public boolean isInput() {
        return direction == INPUT || direction == INPUT_OUTPUT;
    }

    public boolean isOutput() {
        return direction == OUTPUT || direction == INPUT_OUTPUT || direction == RETURN_VALUE;
    }

    public boolean isNullValue() {
        return value == null || value instanceof DbNull;
    }

    /** The name without a leading marker character (@, :, $, ?). */
    public String bareName() {
        return bare(name);
    }

    public static String bare(String n) {
        return !n.isEmpty() && "@:$?".indexOf(n.charAt(0)) >= 0 ? n.substring(1) : n;
    }

    @Override
    public String toString() {
        return name;
    }

    // System.Data.DbType values
    public static final int DB_ANSI_STRING = 0;
    public static final int DB_BINARY = 1;
    public static final int DB_BYTE = 2;
    public static final int DB_BOOLEAN = 3;
    public static final int DB_CURRENCY = 4;
    public static final int DB_DATE = 5;
    public static final int DB_DATETIME = 6;
    public static final int DB_DECIMAL = 7;
    public static final int DB_DOUBLE = 8;
    public static final int DB_GUID = 9;
    public static final int DB_INT16 = 10;
    public static final int DB_INT32 = 11;
    public static final int DB_INT64 = 12;
    public static final int DB_OBJECT = 13;
    public static final int DB_SBYTE = 14;
    public static final int DB_SINGLE = 15;
    public static final int DB_STRING = 16;
    public static final int DB_TIME = 17;
    public static final int DB_UINT16 = 18;
    public static final int DB_UINT32 = 19;
    public static final int DB_UINT64 = 20;
    public static final int DB_VARNUMERIC = 21;
    public static final int DB_ANSI_STRING_FIXED_LENGTH = 22;
    public static final int DB_STRING_FIXED_LENGTH = 23;
    public static final int DB_XML = 25;
    public static final int DB_DATETIME2 = 26;
    public static final int DB_DATETIMEOFFSET = 27;
}
