// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.oracle;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import oracle.jdbc.OracleResultSet;

/**
 * ODP.NET's OracleDataReader over an ojdbc statement: rows arrive in a first block of 25 and then blocks of 1000 (an
 * error inside a block loses that block's rows, as with ODP.NET), PL/SQL implicit results (DBMS_SQL.RETURN_RESULT)
 * follow each other, RecordsAffected is only reported for DML, and output parameters are set after execution.
 */
final class OraReader implements ProxyReader {
    /** Rows ODP.NET receives with the execute round trip; later fetches bring larger blocks. */
    static final int FIRST_FETCH_ROWS = 25;
    static final int FETCH_ROWS = 1000;

    final OraConnectionHandle conn;
    final CommandSpec command;
    final String sql;
    private final List<ParamSpec> params;
    private final List<OraParams.Bound> bound = new ArrayList<>();
    private final boolean schemaOnly;
    private final boolean singleRow;
    private final boolean singleResult;

    private PreparedStatement statement;
    private int kind;
    private OracleResultSet rs;
    List<OraColumn> columns = List.of();
    private List<FieldInfo> fields = List.of();
    private boolean hasRows;
    private Object[] row;
    private Object[] pendingRow;
    private SQLException pendingError;
    private boolean exhausted;
    private int rowsRead;
    private int records = -1;
    private boolean finished;
    private boolean closed;

    OraReader(OraConnectionHandle conn, CommandSpec command, String sql, List<ParamSpec> params) {
        this.conn = conn;
        this.command = command;
        this.sql = sql;
        this.params = params;
        this.schemaOnly = command.has(CommandSpec.SCHEMA_ONLY);
        this.singleRow = command.has(CommandSpec.SINGLE_ROW);
        this.singleResult = command.has(CommandSpec.SINGLE_RESULT);
    }

    void start() throws Exception {
        kind = OraSql.statementKind(sql);
        var c = conn.connection();
        if (schemaOnly && kind == OraSql.SELECT) {
            // described without running it
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setEscapeProcessing(false);
                columns = OraColumn.of(ps.getMetaData());
                fields = fieldsOf(columns);
            }
            finished = true;
            return;
        }
        boolean anyOut = false;
        for (ParamSpec p : params) anyOut |= p.isOutput();
        statement = anyOut ? c.prepareCall(sql) : c.prepareStatement(sql);
        statement.setEscapeProcessing(false);
        statement.setFetchSize(FIRST_FETCH_ROWS);
        for (int i = 0; i < params.size(); i++) bound.add(OraParams.bind(statement, i + 1, params.get(i)));
        conn.current = statement;
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        boolean isResultSet;
        try {
            isResultSet = statement.execute();
        } finally {
            ConnectionHandle.disarm(timer);
        }
        conn.collectWarnings(statement);
        if (anyOut) applyOutputs((CallableStatement) statement);
        if (kind == OraSql.DML && !isResultSet) records = statement.getUpdateCount();
        if (isResultSet) {
            open(statement.getResultSet());
        } else if (kind == OraSql.PLSQL && statement.getMoreResults()) {
            open(statement.getResultSet());
        } else {
            finishResults();
        }
    }

    private void applyOutputs(CallableStatement cs) throws SQLException {
        for (int i = 0; i < bound.size(); i++) {
            OraParams.Bound b = bound.get(i);
            if (!b.param().isOutput()) continue;
            b.param().currentValue = OraParams.outValue(cs, i + 1, b.type());
        }
    }

    private static List<FieldInfo> fieldsOf(List<OraColumn> columns) {
        var list = new ArrayList<FieldInfo>(columns.size());
        for (OraColumn col : columns) list.add(col.field);
        return list;
    }

    private void open(ResultSet result) throws SQLException {
        rs = result.unwrap(OracleResultSet.class);
        columns = OraColumn.of(rs.getMetaData());
        fields = fieldsOf(columns);
        row = null;
        pendingRow = null;
        pendingError = null;
        exhausted = false;
        rowsRead = 0;
        hasRows = false;
        try {
            if (rs.next()) {
                pendingRow = materialize();
                hasRows = true;
            } else {
                exhausted = true;
            }
        } catch (SQLException ex) {
            // an error in the first block is raised by Read
            pendingError = ex;
            exhausted = true;
        }
        try {
            rs.setFetchSize(FETCH_ROWS);
        } catch (SQLException ignored) {
            // a closed result keeps its size
        }
    }

    private Object[] materialize() throws SQLException {
        var values = new Object[columns.size()];
        for (int i = 0; i < values.length; i++) values[i] = columns.get(i).read(rs, i + 1, conn);
        return values;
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
        if (closed || rs == null) return false;
        if (singleRow && rowsRead >= 1) return false;
        if (pendingRow != null) {
            row = pendingRow;
            pendingRow = null;
            rowsRead++;
            return true;
        }
        if (pendingError != null) {
            SQLException e = pendingError;
            pendingError = null;
            throw e;
        }
        if (exhausted) return false;
        conn.current = statement;
        ScheduledFuture<?> timer = conn.armTimeout(command.timeoutSeconds);
        try {
            if (rs.next()) {
                row = materialize();
                rowsRead++;
                return true;
            }
            exhausted = true;
            return false;
        } catch (SQLException ex) {
            exhausted = true;
            throw ex;
        } finally {
            ConnectionHandle.disarm(timer);
        }
    }

    @Override
    public void writeCell(WireWriter w, int ordinal) {
        w.writeValue(row[ordinal]);
    }

    @Override
    public boolean nextResult() throws Exception {
        if (closed || finished) return false;
        closeCurrent();
        if (singleResult || kind != OraSql.PLSQL || statement == null || !statement.getMoreResults()) {
            finishResults();
            fields = List.of();
            columns = List.of();
            return false;
        }
        open(statement.getResultSet());
        return true;
    }

    @Override
    public int recordsAffected() {
        return records;
    }

    private void closeCurrent() {
        OracleResultSet r = rs;
        rs = null;
        row = null;
        pendingRow = null;
        pendingError = null;
        if (r != null) {
            try {
                r.close();
            } catch (SQLException ignored) {
                // closing anyway
            }
        }
    }

    private void finishResults() {
        finished = true;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        closeCurrent();
        finished = true;
        if (statement != null) {
            try {
                statement.close();
            } catch (SQLException ignored) {
                // closing anyway
            }
            if (conn.current == statement) conn.current = null;
        }
        conn.removeReader(this);
    }

    void closeQuietly() {
        close();
    }

    // ------------------------------------------------------------------ schema

    boolean keyInfo() {
        return command.has(CommandSpec.KEY_INFO);
    }

    @Override
    public WireTable schemaTable() throws Exception {
        if (columns.isEmpty()) return null;
        return OraSchema.schemaTable(conn, this, keyInfo());
    }

    @Override
    public List<ColumnInfo> columnSchema() throws Exception {
        return OraSchema.columnSchema(conn, this);
    }
}
