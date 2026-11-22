// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import java.lang.reflect.Field;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A result column as MySqlConnector sees its column definition packet: names, protocol type, flags, length, decimals
 * and character set (read from MariaDB Connector/J's column decoder), with the MySqlDbType MySqlConnector derives.
 */
final class MyColumn {
    final String name;
    final String physicalName;
    final String table;
    final String physicalTable;
    final String schema;
    final int type;
    final int flags;
    final long length;
    final int decimals;
    final int charset;
    final int dbType;

    MyColumn(String name, String physicalName, String table, String physicalTable, String schema, int type, int flags, long length, int decimals,
            int charset, boolean treatTinyAsBoolean) {
        this.name = name;
        this.physicalName = physicalName;
        this.table = table;
        this.physicalTable = physicalTable;
        this.schema = schema;
        this.type = type;
        this.flags = flags;
        this.length = length;
        this.decimals = decimals;
        this.charset = charset;
        this.dbType = MyTypes.dbTypeOf(type, flags, length, charset, treatTinyAsBoolean);
    }

    boolean unsigned() {
        return (flags & MyTypes.F_UNSIGNED) != 0;
    }

    /** ResultSet.GetDataTypeName. */
    String dataTypeName() {
        if (dbType == MyTypes.STRING) return "CHAR(" + MyTypes.charLength(length, charset) + ")";
        MyTypes.Meta m = MyTypes.meta(dbType);
        return m == null ? "VARCHAR" : m.simple();
    }

    /** ResultSet.GetFieldType (CLR full name). */
    String clrType() {
        MyTypes.Meta m = MyTypes.meta(dbType);
        return m == null ? "System.String" : m.clrType();
    }

    FieldInfo field() {
        return new FieldInfo(name, dataTypeName(), clrType());
    }

    /** MySqlDbColumn. */
    ColumnInfo dbColumn(int ordinal) {
        var c = new ColumnInfo();
        String clr = clrType();
        long size = clr.equals("System.String") || clr.equals("System.Guid") ? MyTypes.charLength(length, charset)
                : type == MyTypes.T_VECTOR ? length / 4 : length;
        c.allowDBNull = (flags & MyTypes.F_NOT_NULL) == 0;
        c.baseCatalogName = null;
        c.baseColumnName = physicalName;
        c.baseSchemaName = schema;
        c.baseTableName = physicalTable;
        c.columnName = name;
        c.columnOrdinal = ordinal;
        c.columnSize = size > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) size;
        c.dataType = clr;
        String dtn = MyTypes.meta(dbType) == null ? "VARCHAR" : MyTypes.meta(dbType).simple();
        if (dbType == MyTypes.STRING) dtn += "(" + size + ")";
        c.dataTypeName = dtn;
        c.isAliased = !physicalName.equals(name);
        c.isAutoIncrement = (flags & MyTypes.F_AUTO_INCREMENT) != 0;
        c.isExpression = false;
        c.isHidden = false;
        c.isKey = (flags & MyTypes.F_PRIMARY_KEY) != 0;
        c.isLong = length > 255 && ((flags & MyTypes.F_BLOB) != 0 || type == MyTypes.T_TINY_BLOB || type == MyTypes.T_BLOB
                || type == MyTypes.T_MEDIUM_BLOB || type == MyTypes.T_LONG_BLOB);
        c.isReadOnly = false;
        c.isUnique = (flags & MyTypes.F_UNIQUE_KEY) != 0;
        if (type == MyTypes.T_DECIMAL || type == MyTypes.T_NEWDECIMAL) {
            int precision = (int) length;
            if (!unsigned()) precision--;
            if (decimals > 0) precision--;
            c.numericPrecision = precision;
        }
        c.numericScale = decimals;
        return c;
    }

    @Override
    public String toString() {
        return name + " " + dataTypeName();
    }

    // ------------------------------------------------------------------ reading Connector/J's column definitions

    private static final Field METADATA;
    private static final Field CHARSET;
    private static final Field ROW_BUF;

    static {
        try {
            METADATA = org.mariadb.jdbc.client.result.Result.class.getDeclaredField("metadataList");
            METADATA.setAccessible(true);
            CHARSET = org.mariadb.jdbc.message.server.ColumnDefinitionPacket.class.getDeclaredField("charset");
            CHARSET.setAccessible(true);
            ROW_BUF = org.mariadb.jdbc.client.result.Result.class.getDeclaredField("rowBuf");
            ROW_BUF.setAccessible(true);
        } catch (ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    /** The column definitions of a Connector/J result set. */
    static List<MyColumn> of(ResultSet rs, boolean treatTinyAsBoolean) throws ReflectiveOperationException {
        Object[] list = (Object[]) METADATA.get(rs);
        var columns = new ArrayList<MyColumn>(list.length);
        for (Object o : list) {
            var c = (org.mariadb.jdbc.client.Column) o;
            int charset = o instanceof org.mariadb.jdbc.message.server.ColumnDefinitionPacket ? CHARSET.getInt(o) : MyTypes.BINARY_CHARSET;
            columns.add(new MyColumn(nz(c.getColumnAlias()), nz(c.getColumnName()), nz(c.getTableAlias()), nz(c.getTable()), nz(c.getSchema()),
                    c.getType().get(), c.getFlags(), c.getColumnLength(), c.getDecimals() & 0xFF, charset, treatTinyAsBoolean));
        }
        return columns;
    }

    /** The raw text-protocol row of the current position (length-encoded column values). */
    static byte[] rowData(ResultSet rs) throws ReflectiveOperationException {
        return ((org.mariadb.jdbc.client.ReadableByteBuf) ROW_BUF.get(rs)).buf;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
