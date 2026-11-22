// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlserver;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.provider.sqlserver.MsConnectionHandle.MsFailure;
import com.iceteagroup.dbproxy.provider.sqlserver.MsParams.SqlType;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;

/**
 * The SqlDataReader of Microsoft.Data.SqlClient over a mssql-jdbc statement: statements without a result set are
 * skipped (their row counts go to RecordsAffected), HasRows is known when the result starts, an error raised while
 * producing the first row belongs to the first Read, output parameters are known once all results are consumed.
 */
final class MsReader implements ProxyReader {
    private final MsConnectionHandle conn;
    private final CommandSpec command;
    private final Statement statement;
    private final List<ParamSpec> outputs;
    private final List<SqlType> outputTypes;
    private final List<Integer> outputIndexes;
    private final boolean dmlInBatch;

    private ResultSet rs;
    private List<FieldInfo> fields = List.of();
    private String[] typeNames = new String[0];
    private List<MsSchema.ColMeta> meta = List.of();
    private boolean hasRows;
    private boolean pendingRow;
    private SQLException pendingError;
    private boolean done;
    private int rows;
    private int records = -1;
    private boolean finished;
    private boolean closed;
    private int resultCount;

    MsReader(MsConnectionHandle conn, CommandSpec command, Statement statement, List<ParamSpec> outputs, List<SqlType> outputTypes,
            List<Integer> outputIndexes) {
        this.conn = conn;
        this.command = command;
        this.statement = statement;
        this.outputs = outputs;
        this.outputTypes = outputTypes;
        this.outputIndexes = outputIndexes;
        this.dmlInBatch = containsDml(command.text) || command.commandType == CommandSpec.STORED_PROCEDURE;
    }

    /** Whether a batch contains INSERT/UPDATE/DELETE/MERGE (outside literals and comments). */
    static boolean containsDml(String sql) {
        String s = sql.toUpperCase(Locale.ROOT);
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\'' || c == '"' || c == '[') {
                char close = c == '[' ? ']' : c;
                i++;
                while (i < n && s.charAt(i) != close) i++;
                i++;
            } else if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
                while (i < n && s.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int e = s.indexOf("*/", i + 2);
                i = e < 0 ? n : e + 2;
            } else if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '@' || s.charAt(i) == '#')) i++;
                String w = s.substring(start, i);
                if (w.equals("INSERT") || w.equals("UPDATE") || w.equals("DELETE") || w.equals("MERGE")) return true;
            } else {
                i++;
            }
        }
        return false;
    }

    private SQLException fail(SQLException ex) {
        return new MsFailure(ex, conn.drainWarnings(statement, true));
    }

    /** ExecuteReader: runs the command and moves to the first result set. */
    void start() throws Exception {
        conn.current = statement;
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        try {
            boolean isRs;
            try {
                isRs = statement instanceof CallableStatement cs ? cs.execute() : statement.execute(command.text);
            } catch (SQLException ex) {
                throw fail(ex);
            }
            advance(isRs);
        } catch (Exception ex) {
            closeQuietly();
            throw ex;
        } finally {
            MsConnectionHandle.disarm(timer);
        }
        // SqlClient resets output parameters when ExecuteReader returns; their values arrive after the results.
        for (ParamSpec p : outputs) p.currentValue = null;
    }

    /** Skips update counts to the next result set; false when the command has no more results. */
    private boolean advance(boolean isRs) throws Exception {
        rs = null;
        fields = List.of();
        hasRows = false;
        pendingRow = false;
        pendingError = null;
        done = false;
        rows = 0;
        while (true) {
            conn.drainWarnings(statement, false);
            if (isRs) {
                rs = statement.getResultSet();
                if (command.has(CommandSpec.SINGLE_RESULT) && resultCount > 0) {
                    rs.close();
                    rs = null;
                    isRs = more();
                    continue;
                }
                resultCount++;
                describe();
                try {
                    hasRows = rs.next();
                    pendingRow = hasRows;
                    done = !hasRows;
                } catch (SQLException ex) {
                    pendingError = fail(ex);
                    hasRows = false;
                }
                return true;
            }
            int count;
            try {
                count = statement.getUpdateCount();
            } catch (SQLException ex) {
                throw fail(ex);
            }
            if (count == -1) {
                finish();
                return false;
            }
            if (count > 0 || dmlInBatch) records = (records < 0 ? 0 : records) + count;
            isRs = more();
        }
    }

    private boolean more() throws SQLException {
        try {
            return statement.getMoreResults();
        } catch (SQLException ex) {
            throw fail(ex);
        }
    }

    /** All results consumed: output parameter values are available. */
    private void finish() {
        if (finished) return;
        finished = true;
        conn.drainWarnings(statement, false);
        if (statement instanceof CallableStatement cs) {
            for (int i = 0; i < outputs.size(); i++) {
                try {
                    outputs.get(i).currentValue = outputValue(cs, outputIndexes.get(i), outputTypes.get(i));
                } catch (SQLException ex) {
                    outputs.get(i).currentValue = DbNull.INSTANCE;
                }
            }
        }
    }

    private static Object outputValue(CallableStatement cs, int index, SqlType t) throws SQLException {
        Object o = cs.getObject(index);
        if (o == null) return DbNull.INSTANCE;
        return switch (t) {
            case INT -> cs.getInt(index);
            case BIGINT -> cs.getLong(index);
            case SMALLINT -> cs.getShort(index);
            case TINYINT -> new UInt8(cs.getShort(index));
            case BIT -> cs.getBoolean(index);
            case REAL -> cs.getFloat(index);
            case FLOAT -> cs.getDouble(index);
            case DECIMAL, MONEY, SMALLMONEY -> cs.getBigDecimal(index);
            case UNIQUEIDENTIFIER -> UUID.fromString(cs.getString(index));
            case BINARY, VARBINARY, IMAGE, TIMESTAMP -> cs.getBytes(index);
            case DATE -> DateTimeValue.of(cs.getObject(index, LocalDate.class).atStartOfDay(), DateTimeValue.UNSPECIFIED);
            case DATETIME, DATETIME2, SMALLDATETIME -> DateTimeValue.of(cs.getObject(index, LocalDateTime.class), DateTimeValue.UNSPECIFIED);
            case TIME -> new TimeSpanValue(MsValues.parseTimeTicks(cs.getString(index)));
            case DATETIMEOFFSET -> MsValues.offset(cs.getObject(index, OffsetDateTime.class));
            case VARIANT -> MsValues.variant(o);
            default -> cs.getString(index);
        };
    }

    private void describe() throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        var list = new ArrayList<FieldInfo>(n);
        typeNames = new String[n];
        for (int i = 1; i <= n; i++) {
            String tn = md.getColumnTypeName(i);
            if (tn.endsWith(" identity")) tn = tn.substring(0, tn.length() - " identity".length());
            if (tn.equals("numeric")) tn = "decimal";
            typeNames[i - 1] = tn;
            list.add(new FieldInfo(md.getColumnLabel(i), tn, MsValues.clrType(tn)));
        }
        fields = list;
        meta = MsSchema.capture(rs, typeNames, command.has(CommandSpec.KEY_INFO));
    }

    @Override
    public int visibleFieldCount() {
        int n = 0;
        for (MsSchema.ColMeta c : meta) if (!c.hidden) n++;
        return meta.isEmpty() ? fields.size() : n;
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
            throw e;
        }
        if (command.has(CommandSpec.SCHEMA_ONLY)) {
            done = true;
            return false;
        }
        if (command.has(CommandSpec.SINGLE_ROW) && rows >= 1) {
            done = true;
            return false;
        }
        if (pendingRow) {
            pendingRow = false;
            rows++;
            return true;
        }
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        try {
            if (rs.next()) {
                rows++;
                return true;
            }
            done = true;
            return false;
        } catch (SQLException ex) {
            done = true;
            throw fail(ex);
        } finally {
            MsConnectionHandle.disarm(timer);
        }
    }

    @Override
    public void writeCell(WireWriter w, int ordinal) {
        w.writeValue(MsValues.read(rs, ordinal + 1, typeNames[ordinal]));
    }

    @Override
    public boolean nextResult() throws Exception {
        if (closed || finished) return false;
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        try {
            // SqlDataReader.NextResult reads the rows the application skipped: an error among them is raised here.
            if (pendingError != null) {
                SQLException e = pendingError;
                pendingError = null;
                done = true;
                throw e;
            }
            if (rs != null && !done && !command.has(CommandSpec.SCHEMA_ONLY)) {
                done = true;
                pendingRow = false;
                try {
                    while (rs.next()) {
                        // skipped rows are read and discarded
                    }
                } catch (SQLException ex) {
                    throw fail(ex);
                }
            }
            if (rs != null) rs.close();
            return advance(more());
        } finally {
            MsConnectionHandle.disarm(timer);
        }
    }

    @Override
    public int recordsAffected() {
        return records;
    }

    @Override
    public void close() throws Exception {
        if (closed) return;
        closed = true;
        try {
            while (!finished) {
                if (rs != null) rs.close();
                advance(more());
            }
        } finally {
            closeQuietly();
        }
    }

    private void closeQuietly() {
        if (command.has(CommandSpec.KEY_INFO)) conn.browseMode(false);
        try {
            statement.close();
        } catch (SQLException ignored) {
            // closing reports nothing useful
        }
        if (conn.current == statement) conn.current = null;
    }

    @Override
    public WireTable schemaTable() throws Exception {
        return rs == null && fields.isEmpty() ? null : MsSchema.schemaTable(meta, fields);
    }

    @Override
    public List<ColumnInfo> columnSchema() throws Exception {
        return MsSchema.columnSchema(meta, fields);
    }

    static Object bigDecimalOrNull(BigDecimal d) {
        return d == null ? DbNull.INSTANCE : d;
    }

    static DateTimeOffsetValue dto(OffsetDateTime o) {
        return new DateTimeOffsetValue(WireValues.ticksOf(o.toLocalDateTime()), o.getOffset().getTotalSeconds() / 60);
    }
}
