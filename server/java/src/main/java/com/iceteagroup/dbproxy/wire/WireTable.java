// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.wire;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A DataTable as it travels on the wire (PROTOCOL.md 4.5): a name, columns with CLR type names, rows of data
 * values. Used for schema tables; values are those accepted by {@link WireWriter#writeValue(Object)}.
 */
public final class WireTable {
    public record Column(String name, String clrType) {
    }

    private final String name;
    private final List<Column> columns = new ArrayList<>();
    private final List<Object[]> rows = new ArrayList<>();

    public WireTable(String name) {
        this.name = name == null ? "" : name;
    }

    public String name() {
        return name;
    }

    public List<Column> columns() {
        return columns;
    }

    public List<Object[]> rows() {
        return rows;
    }

    public WireTable column(String name, String clrType) {
        columns.add(new Column(name, clrType));
        return this;
    }

    public int columnIndex(String name) {
        for (int i = 0; i < columns.size(); i++) if (columns.get(i).name().equals(name)) return i;
        return -1;
    }

    /** Adds a row; missing trailing values and nulls become Null. */
    public Object[] addRow(Object... values) {
        Object[] row = Arrays.copyOf(values, columns.size());
        for (int i = 0; i < row.length; i++) if (row[i] == null) row[i] = WireValues.DbNull.INSTANCE;
        rows.add(row);
        return row;
    }

    /** A new row of Nulls to fill by column name with {@link #set}. */
    public Object[] newRow() {
        Object[] row = new Object[columns.size()];
        Arrays.fill(row, WireValues.DbNull.INSTANCE);
        rows.add(row);
        return row;
    }

    public void set(Object[] row, String column, Object value) {
        int i = columnIndex(column);
        if (i < 0) throw new IllegalArgumentException("No column " + column + " in table " + name);
        row[i] = value == null ? WireValues.DbNull.INSTANCE : value;
    }
}
