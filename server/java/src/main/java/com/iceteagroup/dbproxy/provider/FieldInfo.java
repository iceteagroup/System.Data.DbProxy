// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

/**
 * A result column as the client sees it (PROTOCOL.md 7.2 Field): name, GetDataTypeName, GetFieldType (CLR full
 * name), whether the type is per value (SQLite), the error GetFieldType throws (Npgsql unmapped enums) and whether
 * GetDataTypeName follows each value's storage class (SQLite expressions), and the INTERVAL precisions Oracle's
 * GetString needs.
 */
public class FieldInfo {
    public final String name;
    public final String dataTypeName;
    public final String fieldType;
    public final boolean dynamicType;
    public final String fieldTypeError;
    public boolean dataTypeFromValue;
    /** Oracle INTERVAL columns: leading-field precision (Field 7). */
    public Integer precision;
    /** Oracle INTERVAL DAY TO SECOND columns: fractional-second precision (Field 8). */
    public Integer scale;

    public FieldInfo(String name, String dataTypeName, String fieldType) {
        this(name, dataTypeName, fieldType, false, null);
    }

    public FieldInfo(String name, String dataTypeName, String fieldType, boolean dynamicType, String fieldTypeError) {
        this.name = name;
        this.dataTypeName = dataTypeName;
        this.fieldType = fieldType;
        this.dynamicType = dynamicType;
        this.fieldTypeError = fieldTypeError;
    }

    @Override
    public String toString() {
        return name + " " + dataTypeName + " " + fieldType;
    }
}
