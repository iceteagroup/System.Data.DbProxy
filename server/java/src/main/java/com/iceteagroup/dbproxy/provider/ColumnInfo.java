// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.WireWriter;

/** One DbColumn of GetColumnSchema (PROTOCOL.md 13.2); null = the reference driver's property is null. */
public final class ColumnInfo {
    public String columnName;
    public Integer columnOrdinal;
    public Integer columnSize;
    public Integer numericPrecision;
    public Integer numericScale;
    /** CLR full name of DataType. */
    public String dataType;
    public String dataTypeName;
    public Boolean allowDBNull;
    public String baseCatalogName;
    public String baseColumnName;
    public String baseSchemaName;
    public String baseServerName;
    public String baseTableName;
    public Boolean isAliased;
    public Boolean isAutoIncrement;
    public Boolean isExpression;
    public Boolean isHidden;
    public Boolean isIdentity;
    public Boolean isKey;
    public Boolean isLong;
    public Boolean isReadOnly;
    public Boolean isUnique;
    public String udtAssemblyQualifiedName;

    public void write(WireWriter w) {
        w.beginStruct();
        w.fieldString(F.COL_COLUMN_NAME, columnName == null ? "" : columnName);
        if (columnOrdinal != null) w.fieldInt32(F.COL_COLUMN_ORDINAL, columnOrdinal);
        if (columnSize != null) w.fieldInt32(F.COL_COLUMN_SIZE, columnSize);
        if (numericPrecision != null) w.fieldInt32(F.COL_NUMERIC_PRECISION, numericPrecision);
        if (numericScale != null) w.fieldInt32(F.COL_NUMERIC_SCALE, numericScale);
        if (dataType != null) {
            w.field(F.COL_DATA_TYPE);
            w.writeTypeRef(dataType);
        }
        w.fieldString(F.COL_DATA_TYPE_NAME, dataTypeName);
        bool(w, F.COL_ALLOW_DB_NULL, allowDBNull);
        w.fieldString(F.COL_BASE_CATALOG_NAME, baseCatalogName);
        w.fieldString(F.COL_BASE_COLUMN_NAME, baseColumnName);
        w.fieldString(F.COL_BASE_SCHEMA_NAME, baseSchemaName);
        w.fieldString(F.COL_BASE_SERVER_NAME, baseServerName);
        w.fieldString(F.COL_BASE_TABLE_NAME, baseTableName);
        bool(w, F.COL_IS_ALIASED, isAliased);
        bool(w, F.COL_IS_AUTO_INCREMENT, isAutoIncrement);
        bool(w, F.COL_IS_EXPRESSION, isExpression);
        bool(w, F.COL_IS_HIDDEN, isHidden);
        bool(w, F.COL_IS_IDENTITY, isIdentity);
        bool(w, F.COL_IS_KEY, isKey);
        bool(w, F.COL_IS_LONG, isLong);
        bool(w, F.COL_IS_READ_ONLY, isReadOnly);
        bool(w, F.COL_IS_UNIQUE, isUnique);
        w.fieldString(F.COL_UDT_ASSEMBLY_QUALIFIED_NAME, udtAssemblyQualifiedName);
        w.endStruct();
    }

    private static void bool(WireWriter w, int id, Boolean b) {
        if (b != null) w.fieldBool(id, b);
    }
}
