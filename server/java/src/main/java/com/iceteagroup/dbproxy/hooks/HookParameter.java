// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;

/**
 * A command parameter as hooks see it. Values are wire values: {@link Integer}, {@link Long}, {@link String},
 * {@link java.math.BigDecimal}, {@code byte[]}, the types of {@code WireValues} ({@code DbNull.INSTANCE} for DBNull),
 * …; a null value means the parameter's Value is null (not DBNull). Parameters added by a hook have index -1 and
 * produce no output for the client.
 */
public final class HookParameter {
    private final int index;
    private String name;
    private int direction;
    private Integer dbType;
    private int size;
    private int precision;
    private int scale;
    private boolean nullable;
    private Object value;
    private boolean hasValue;
    private String dataTypeName;
    private ParamSpec spec;

    /** A new input parameter (for a hook that adds parameters). */
    public HookParameter(String name, Object value) {
        this(-1, name, ParamSpec.INPUT, null, 0, 0, 0, false, value != null, value, null);
    }

    HookParameter(int index, String name, int direction, Integer dbType, int size, int precision, int scale, boolean nullable, boolean hasValue,
            Object value, String dataTypeName) {
        this.index = index;
        this.name = name;
        this.direction = direction;
        this.dbType = dbType;
        this.size = size;
        this.precision = precision;
        this.scale = scale;
        this.nullable = nullable;
        this.hasValue = hasValue;
        this.value = value;
        this.dataTypeName = dataTypeName;
    }

    static HookParameter of(ParamSpec p) {
        return new HookParameter(p.index, p.name, p.direction, p.dbType, p.size, p.precision, p.scale, p.isNullable, p.hasValue, p.value,
                p.dataTypeName);
    }

    ParamSpec toSpec() {
        spec = new ParamSpec(index, name, direction, dbType, size, precision, scale, nullable, hasValue, value, dataTypeName);
        return spec;
    }

    /** The position of the parameter in the client's command (-1 for parameters a hook added). */
    public int index() {
        return index;
    }

    public String name() {
        return name;
    }

    public HookParameter setName(String name) {
        this.name = name;
        return this;
    }

    /** System.Data.ParameterDirection: 1 Input, 2 Output, 3 InputOutput, 6 ReturnValue. */
    public int direction() {
        return direction;
    }

    public HookParameter setDirection(int direction) {
        this.direction = direction;
        return this;
    }

    /** System.Data.DbType value, or null when the application never set it. */
    public Integer dbType() {
        return dbType;
    }

    public HookParameter setDbType(Integer dbType) {
        this.dbType = dbType;
        return this;
    }

    public int size() {
        return size;
    }

    public HookParameter setSize(int size) {
        this.size = size;
        return this;
    }

    public int precision() {
        return precision;
    }

    public int scale() {
        return scale;
    }

    public boolean isNullable() {
        return nullable;
    }

    public String dataTypeName() {
        return dataTypeName;
    }

    /** The value (null = Value is null; {@code DbNull.INSTANCE} = DBNull). */
    public Object value() {
        return hasValue ? value : null;
    }

    public HookParameter setValue(Object value) {
        this.value = value;
        this.hasValue = value != null;
        return this;
    }

    public boolean isDbNull() {
        return value instanceof DbNull;
    }

    /** After the operation: the parameter's value as the application will see it (output parameters). */
    public Object outputValue() {
        return spec == null ? value() : spec.currentValue;
    }

    @Override
    public String toString() {
        return name;
    }
}
