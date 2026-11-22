// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.hooks;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.provider.SchemaColumns;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A reader over rows a hook supplies (the Java counterpart of a DataTableReader): one or more result sets with
 * columns declared by name and CLR type, values as wire values ({@link Integer} for System.Int32, {@link Long},
 * {@link String}, {@link java.math.BigDecimal}, {@code byte[]}, the types of {@code WireValues}; null or
 * {@code DbNull.INSTANCE} for DBNull).
 *
 * <pre>{@code
 * ctx.setResult(SyntheticReader.builder()
 *         .column("id", "System.Int32").column("name", "System.String")
 *         .row(1, "alpha").row(2, "beta")
 *         .build());
 * ctx.setHandled(true);
 * }</pre>
 */
public final class SyntheticReader implements ProxyReader {
    private record Column(String name, String clrType, String dataTypeName) {
    }

    private record Result(List<Column> columns, List<Object[]> rows) {
    }

    private final List<Result> results;
    private final int recordsAffected;
    private int current;
    private int row = -1;
    private boolean closed;

    private SyntheticReader(List<Result> results, int recordsAffected) {
        this.results = results;
        this.recordsAffected = recordsAffected;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builds a SyntheticReader. */
    public static final class Builder {
        private final List<Result> results = new ArrayList<>();
        private List<Column> columns = new ArrayList<>();
        private List<Object[]> rows = new ArrayList<>();
        private int recordsAffected = -1;

        /** Adds a column; GetDataTypeName is the CLR type's short name (as DataTableReader reports it). */
        public Builder column(String name, String clrType) {
            String simple = clrType.substring(clrType.lastIndexOf('.') + 1);
            return column(name, clrType, simple);
        }

        public Builder column(String name, String clrType, String dataTypeName) {
            columns.add(new Column(name, clrType, dataTypeName));
            return this;
        }

        public Builder row(Object... values) {
            if (values.length != columns.size()) {
                throw new IllegalArgumentException("A row of " + values.length + " values for " + columns.size() + " columns.");
            }
            rows.add(values.clone());
            return this;
        }

        /** Starts the next result set (NextResult). */
        public Builder nextResult() {
            results.add(new Result(columns, rows));
            columns = new ArrayList<>();
            rows = new ArrayList<>();
            return this;
        }

        public Builder recordsAffected(int recordsAffected) {
            this.recordsAffected = recordsAffected;
            return this;
        }

        public SyntheticReader build() {
            var all = new ArrayList<>(results);
            all.add(new Result(columns, rows));
            return new SyntheticReader(all, recordsAffected);
        }
    }

    private Result result() {
        return current < results.size() ? results.get(current) : null;
    }

    @Override
    public List<FieldInfo> fields() {
        Result r = result();
        if (r == null) return List.of();
        var list = new ArrayList<FieldInfo>();
        for (Column c : r.columns) list.add(new FieldInfo(c.name, c.dataTypeName, c.clrType));
        return list;
    }

    @Override
    public boolean hasRows() {
        Result r = result();
        return r != null && !r.rows.isEmpty();
    }

    @Override
    public boolean read() {
        Result r = result();
        if (closed || r == null || row + 1 >= r.rows.size()) {
            if (r != null) row = r.rows.size();
            return false;
        }
        row++;
        return true;
    }

    @Override
    public void writeCell(WireWriter w, int ordinal) {
        Object v = result().rows.get(row)[ordinal];
        w.writeValue(v == null ? DbNull.INSTANCE : v);
    }

    @Override
    public boolean nextResult() {
        if (closed || current >= results.size()) return false;
        current++;
        row = -1;
        return current < results.size();
    }

    @Override
    public int recordsAffected() {
        return recordsAffected;
    }

    @Override
    public WireTable schemaTable() {
        Result r = result();
        if (r == null) return null;
        var t = new WireTable("SchemaTable");
        t.column("ColumnName", "System.String").column("ColumnOrdinal", "System.Int32").column("ColumnSize", "System.Int32")
                .column("NumericPrecision", "System.Int16").column("NumericScale", "System.Int16").column("DataType", "System.Type")
                .column("ProviderType", "System.Int32").column("IsLong", "System.Boolean").column("AllowDBNull", "System.Boolean")
                .column("IsReadOnly", "System.Boolean").column("IsRowVersion", "System.Boolean").column("IsUnique", "System.Boolean")
                .column("IsKey", "System.Boolean").column("IsAutoIncrement", "System.Boolean").column("BaseCatalogName", "System.String")
                .column("BaseSchemaName", "System.String").column("BaseTableName", "System.String").column("BaseColumnName", "System.String");
        for (int i = 0; i < r.columns.size(); i++) {
            Column c = r.columns.get(i);
            t.addRow(c.name, i, -1, null, null, new TypeRef(c.clrType), null, false, true, false, false, false, false, false, null, null, null, c.name);
        }
        return t;
    }

    @Override
    public List<ColumnInfo> columnSchema() {
        return SchemaColumns.fromSchemaTable(schemaTable());
    }

    @Override
    public void close() {
        closed = true;
    }

    @Override
    public String toString() {
        Result r = result();
        return "SyntheticReader" + (r == null ? "[]" : Arrays.toString(r.columns.stream().map(Column::name).toArray()));
    }
}
