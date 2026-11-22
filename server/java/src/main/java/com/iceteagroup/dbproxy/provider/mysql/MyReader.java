// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.provider.mysql.MyConnectionHandle.OutParam;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import com.iceteagroup.dbproxy.wire.WireValues.ValueError;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import org.mariadb.jdbc.client.Completion;
import org.mariadb.jdbc.client.Context;
import org.mariadb.jdbc.client.socket.Writer;
import org.mariadb.jdbc.message.ClientMessage;
import org.mariadb.jdbc.message.server.OkPacket;

/**
 * MySqlConnector's MySqlDataReader over Connector/J's protocol client, read one server response at a time: OK packets
 * before a result set are merged (their row counts go to RecordsAffected), a command without any result set has one
 * field-less result, the out-parameter row of a stored procedure call is consumed, not exposed, and an error of a
 * later statement surfaces from NextResult (Connector/J's Statement would read ahead and lose the earlier results).
 */
final class MyReader implements ProxyReader {
    private final MyConnectionHandle conn;
    private final CommandSpec command;
    private final Statement statement;
    private final RawQuery message;
    private final List<OutParam> outs;
    private ParamSpec returnParam;

    private ResultSet rs;
    private List<MyColumn> columns = List.of();
    private List<FieldInfo> fields = List.of();
    private boolean hasRows;
    private boolean pendingRow;
    private SQLException pendingError;
    private boolean done;
    private byte[] row;
    private int[] spans;
    private Long records;
    /** The server announced more results after the current one. */
    private boolean more;
    private boolean finished;
    private boolean closed;
    private boolean failed;
    private boolean hasWarnings;

    MyReader(MyConnectionHandle conn, CommandSpec command, Statement statement, byte[] sql, List<OutParam> outs, ParamSpec returnParam) {
        this.conn = conn;
        this.command = command;
        this.statement = statement;
        this.message = new RawQuery(sql);
        this.outs = outs;
        this.returnParam = returnParam;
    }

    /** COM_QUERY with the exact bytes MySqlConnector would send (binary values are not UTF-8 text). */
    static final class RawQuery implements ClientMessage {
        private final byte[] sql;

        RawQuery(byte[] sql) {
            this.sql = sql;
        }

        @Override
        public int encode(Writer writer, Context context) throws IOException {
            writer.initPacket();
            writer.writeByte(0x03);
            writer.writeBytes(sql);
            writer.flush();
            return 1;
        }

        @Override
        public String description() {
            return null; // the SQL text is never logged
        }
    }

    /** ExecuteReader: sends the command and moves to its first result set. */
    void start() throws Exception {
        conn.current = statement;
        conn.active = this;
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        try {
            conn.client().sendQuery(message);
            more = true;
            advance();
        } catch (Exception ex) {
            failed = true;
            finished = true;
            closeQuietly();
            throw ex;
        } finally {
            MyConnectionHandle.disarm(timer);
        }
    }

    private Completion nextCompletion() throws SQLException {
        try {
            return conn.client().readPacket((org.mariadb.jdbc.Statement) statement, message, MyConnectionHandle.FETCH_SIZE, 0L,
                    ResultSet.CONCUR_READ_ONLY, ResultSet.TYPE_FORWARD_ONLY, false);
        } catch (SQLException ex) {
            more = false;
            throw conn.failed(ex);
        }
    }

    private boolean serverHasMore() {
        return (conn.context().getServerStatus() & MyConnectionHandle.MORE_RESULTS_EXISTS) != 0;
    }

    /** Reads the rest of the current result set (its rows and the EOF that tells whether more results follow). */
    private void finishCurrent() throws SQLException {
        if (rs == null) return;
        ResultSet r = rs;
        rs = null;
        try {
            r.close();
        } catch (SQLException ex) {
            more = false;
            throw conn.failed(ex);
        }
        more = serverHasMore();
    }

    /** ReadResultSetHeader: skips OK packets to the next result set; false when the command has no more results. */
    private boolean advance() throws Exception {
        finishCurrent();
        columns = List.of();
        fields = List.of();
        hasRows = false;
        pendingRow = false;
        pendingError = null;
        done = false;
        row = null;
        boolean sawOk = false;
        int okWarnings = 0;
        while (true) {
            if (!more) {
                if (sawOk) hasWarnings = okWarnings != 0;
                finished = true;
                return false;
            }
            Completion c = nextCompletion();
            if (c instanceof ResultSet r) {
                List<MyColumn> cols = MyColumn.of(r, conn.treatTinyAsBoolean);
                if (!outs.isEmpty() && cols.size() == outs.size() + 1 && cols.get(0).name.equals(MyConnectionHandle.OUT_SENTINEL)) {
                    rs = r;
                    readOutParameters(r, cols);
                    finishCurrent();
                    continue;
                }
                rs = r;
                columns = cols;
                var list = new ArrayList<FieldInfo>(cols.size());
                for (MyColumn col : cols) list.add(col.field());
                fields = list;
                hasWarnings = false;
                try {
                    hasRows = rs.next();
                    pendingRow = hasRows;
                    done = !hasRows;
                    if (hasRows) capture();
                } catch (SQLException ex) {
                    more = false;
                    pendingError = conn.failed(ex);
                    hasRows = false;
                }
                return true;
            }
            if (c instanceof OkPacket ok) {
                sawOk = true;
                okWarnings = conn.warningCount();
                records = (records == null ? 0 : records) + ok.getAffectedRows();
            }
            more = serverHasMore();
        }
    }

    private void capture() throws ReflectiveOperationException {
        row = MyColumn.rowData(rs);
        spans = MyValues.split(row, columns.size());
    }

    /** ReadOutParametersAsync. */
    private void readOutParameters(ResultSet r, List<MyColumn> cols) throws Exception {
        if (!r.next()) throw ProxyException.invalidOperation("Expected out parameter values.");
        byte[] data = MyColumn.rowData(r);
        int[] s = MyValues.split(data, cols.size());
        for (int i = 0; i < outs.size(); i++) {
            OutParam out = outs.get(i);
            Object v = MyValues.value(data, s, i + 1, cols.get(i + 1), conn.treatTinyAsBoolean, conn.convertZeroDateTime);
            if (v instanceof ValueError e) throw ProxyException.clr(valueErrorType(e.kind()), e.message());
            if (out.dbType() != null && !(v instanceof DbNull)) {
                if (out.guid()) {
                    v = v instanceof UUID ? v : NetConvert.toGuid(v);
                } else if (out.dbType() != ParamSpec.DB_OBJECT) {
                    v = NetConvert.convert(v, out.dbType());
                }
            }
            out.param().currentValue = v;
        }
        if (r.next()) throw ProxyException.invalidOperation("Expected only one row.");
    }

    static String valueErrorType(int kind) {
        return switch (kind) {
            case WireValues.VE_INVALID_CAST -> "System.InvalidCastException";
            case WireValues.VE_OVERFLOW -> "System.OverflowException";
            case WireValues.VE_NOT_SUPPORTED -> "System.NotSupportedException";
            case WireValues.VE_ARGUMENT -> "System.ArgumentException";
            case WireValues.VE_INVALID_OPERATION -> "System.InvalidOperationException";
            default -> "System.FormatException";
        };
    }

    @Override
    public List<FieldInfo> fields() {
        return fields;
    }

    @Override
    public boolean hasRows() {
        return hasRows;
    }

    @Override
    public boolean read() throws Exception {
        if (rs == null || done) return false;
        if (pendingError != null) {
            SQLException e = pendingError;
            pendingError = null;
            done = true;
            failed = true;
            throw e;
        }
        if (pendingRow) {
            pendingRow = false;
            onRow();
            return true;
        }
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        try {
            if (rs.next()) {
                capture();
                onRow();
                return true;
            }
            done = true;
            return false;
        } catch (SQLException ex) {
            done = true;
            failed = true;
            more = false;
            throw conn.failed(ex);
        } finally {
            MyConnectionHandle.disarm(timer);
        }
    }

    /** ResultSet.ReadAsync: the first row read sets a stored function's return value. */
    private void onRow() {
        if (returnParam != null) {
            Object v = value(0);
            returnParam.currentValue = v instanceof ValueError ? DbNull.INSTANCE : v;
            returnParam = null;
        }
    }

    private Object value(int ordinal) {
        return MyValues.value(row, spans, ordinal, columns.get(ordinal), conn.treatTinyAsBoolean, conn.convertZeroDateTime);
    }

    @Override
    public void writeCell(WireWriter w, int ordinal) {
        w.writeValue(value(ordinal));
    }

    @Override
    public boolean nextResult() throws Exception {
        if (closed || finished) return false;
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        try {
            // NextResult reads the rows the application skipped: an error among them is raised here.
            if (pendingError != null) {
                SQLException e = pendingError;
                pendingError = null;
                throw e;
            }
            boolean r = advance();
            // SingleResult and SingleRow: NextResult reads (and discards) every remaining result
            while (r && (command.has(CommandSpec.SINGLE_RESULT) || command.has(CommandSpec.SINGLE_ROW))) r = advance();
            return r;
        } catch (Exception ex) {
            failed = true;
            finished = true;
            throw ex;
        } finally {
            MyConnectionHandle.disarm(timer);
        }
    }

    @Override
    public int recordsAffected() {
        return records == null ? -1 : (int) Math.min(Integer.MAX_VALUE, records);
    }

    /**
     * Dispose consumes the remaining results and ignores database errors; ExecuteScalar reads them through
     * NextResult, so its errors surface.
     */
    @Override
    public void close() throws Exception {
        if (closed) return;
        closed = true;
        boolean propagate = command.mode == CommandSpec.MODE_SCALAR && !failed;
        try {
            if (!finished) {
                ScheduledFuture<?> timer = propagate ? conn.armTimeout(command.timeoutSeconds) : null;
                try {
                    while (!finished && advance()) {
                        // remaining results are read and discarded
                    }
                } catch (SQLException ex) {
                    if (propagate) throw ex;
                } finally {
                    MyConnectionHandle.disarm(timer);
                }
            }
        } finally {
            closeQuietly();
            conn.finishQuerying(hasWarnings);
        }
    }

    private void closeQuietly() {
        if (rs != null && !finished) {
            // an abandoned streaming result would leave rows on the connection
            try {
                finishCurrent();
            } catch (SQLException ignored) {
                // the connection reports the error on its next use
            }
        }
        try {
            statement.close();
        } catch (SQLException ignored) {
            // closing reports nothing useful
        }
        if (conn.current == statement) conn.current = null;
        if (conn.active == this) conn.active = null;
    }

    // ------------------------------------------------------------------ schema

    @Override
    public WireTable schemaTable() {
        if (columns.isEmpty() && rs == null) return null;
        var t = new WireTable("SchemaTable");
        t.column("ColumnName", "System.String").column("ColumnOrdinal", "System.Int32").column("ColumnSize", "System.Int32")
                .column("NumericPrecision", "System.Int32").column("NumericScale", "System.Int32").column("IsUnique", "System.Boolean")
                .column("IsKey", "System.Boolean").column("BaseCatalogName", "System.String").column("BaseColumnName", "System.String")
                .column("BaseSchemaName", "System.String").column("BaseTableName", "System.String").column("DataType", "System.Type")
                .column("AllowDBNull", "System.Boolean").column("ProviderType", "System.Int32").column("IsAliased", "System.Boolean")
                .column("IsExpression", "System.Boolean").column("IsIdentity", "System.Boolean").column("IsAutoIncrement", "System.Boolean")
                .column("IsRowVersion", "System.Boolean").column("IsHidden", "System.Boolean").column("IsLong", "System.Boolean")
                .column("IsReadOnly", "System.Boolean");
        for (int i = 0; i < columns.size(); i++) {
            MyColumn c = columns.get(i);
            ColumnInfo d = c.dbColumn(i);
            t.addRow(d.columnName, d.columnOrdinal, d.columnSize, d.numericPrecision == null ? 0 : d.numericPrecision, d.numericScale, false, d.isKey,
                    null, d.baseColumnName, d.baseSchemaName, d.baseTableName, new TypeRef(d.dataType), d.allowDBNull, c.dbType, null, null, null,
                    d.isAutoIncrement, false, null, d.isLong, d.isReadOnly);
        }
        return t;
    }

    @Override
    public List<ColumnInfo> columnSchema() {
        var list = new ArrayList<ColumnInfo>();
        for (int i = 0; i < columns.size(); i++) list.add(columns.get(i).dbColumn(i));
        return list;
    }
}
