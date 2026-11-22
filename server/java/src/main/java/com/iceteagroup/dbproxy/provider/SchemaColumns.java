// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import java.util.ArrayList;
import java.util.List;

/**
 * GetColumnSchema for readers that do not implement IDbColumnSchemaGenerator: .NET's DbDataReaderExtensions builds
 * each DbColumn from the schema table, taking a value only when it has exactly the property's type.
 */
public final class SchemaColumns {
    private SchemaColumns() {
    }

    public static List<ColumnInfo> fromSchemaTable(WireTable table) {
        var list = new ArrayList<ColumnInfo>();
        if (table == null) return list;
        for (Object[] row : table.rows()) {
            var c = new ColumnInfo();
            c.allowDBNull = bool(table, row, "AllowDBNull");
            c.baseCatalogName = str(table, row, "BaseCatalogName");
            c.baseColumnName = str(table, row, "BaseColumnName");
            c.baseSchemaName = str(table, row, "BaseSchemaName");
            c.baseServerName = str(table, row, "BaseServerName");
            c.baseTableName = str(table, row, "BaseTableName");
            c.columnName = str(table, row, "ColumnName");
            c.columnOrdinal = integer(table, row, "ColumnOrdinal");
            c.columnSize = integer(table, row, "ColumnSize");
            c.isAliased = bool(table, row, "IsAliased");
            c.isAutoIncrement = bool(table, row, "IsAutoIncrement");
            c.isExpression = bool(table, row, "IsExpression");
            c.isHidden = bool(table, row, "IsHidden");
            c.isIdentity = bool(table, row, "IsIdentity");
            c.isKey = bool(table, row, "IsKey");
            c.isLong = bool(table, row, "IsLong");
            c.isReadOnly = bool(table, row, "IsReadOnly");
            c.isUnique = bool(table, row, "IsUnique");
            c.numericPrecision = integer(table, row, "NumericPrecision");
            c.numericScale = integer(table, row, "NumericScale");
            c.udtAssemblyQualifiedName = str(table, row, "UdtAssemblyQualifiedName");
            int dt = table.columnIndex("DataType");
            if (dt >= 0 && row[dt] instanceof TypeRef tr) c.dataType = tr.name();
            c.dataTypeName = str(table, row, "DataTypeName");
            if (c.columnName == null) c.columnName = "";
            list.add(c);
        }
        return list;
    }

    private static Object value(WireTable t, Object[] row, String column) {
        int i = t.columnIndex(column);
        return i < 0 ? null : row[i];
    }

    private static Boolean bool(WireTable t, Object[] row, String column) {
        return value(t, row, column) instanceof Boolean b ? b : null;
    }

    private static String str(WireTable t, Object[] row, String column) {
        return value(t, row, column) instanceof String s ? s : null;
    }

    private static Integer integer(WireTable t, Object[] row, String column) {
        return value(t, row, column) instanceof Integer i ? i : null;
    }
}
