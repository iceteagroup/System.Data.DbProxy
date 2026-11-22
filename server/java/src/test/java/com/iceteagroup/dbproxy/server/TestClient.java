// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import com.iceteagroup.dbproxy.wire.F;
import com.iceteagroup.dbproxy.wire.RowBlock;
import com.iceteagroup.dbproxy.wire.WireReader;
import com.iceteagroup.dbproxy.wire.WireStruct;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** A minimal DbProxy protocol client for the server's own tests (the conformance suite uses the .NET client). */
final class TestClient implements AutoCloseable {
    /** An Error Struct received from the service. */
    static final class ServiceError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String kind;
        final String exceptionType;
        final Integer number;
        final String sqlState;
        final int status;

        ServiceError(WireStruct e, int status) {
            super(e.getString(F.ERR_MESSAGE));
            this.kind = e.getString(F.ERR_KIND);
            this.exceptionType = e.getString(F.ERR_EXCEPTION_TYPE);
            this.number = e.get(F.ERR_NUMBER) instanceof Integer i ? i : null;
            this.sqlState = e.getString(F.ERR_SQL_STATE);
            this.status = status;
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final String base;
    private byte[] id;
    private byte[] token;
    String dataSource;
    String database;

    private TestClient(String base) {
        this.base = base;
    }

    static WireStruct post(String base, String op, byte[] body) {
        try {
            var request = HttpRequest.newBuilder(URI.create(base + "/v1/" + op)).header("Content-Type", DbProxyService.CONTENT_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            HttpResponse<byte[]> response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
            WireStruct s = WireReader.decodeBody(response.body());
            if (s.getStruct(F.ERROR) instanceof WireStruct e) throw new ServiceError(e, response.statusCode());
            return s;
        } catch (ServiceError e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static TestClient open(String base, String target, String user) {
        return open(base, target, user, null);
    }

    static TestClient open(String base, String target, String user, String password) {
        var w = new WireWriter(128);
        w.beginStruct();
        w.fieldString(F.OPEN_TARGET, target);
        w.fieldString(F.OPEN_USER, user);
        w.fieldString(F.OPEN_PASSWORD, password);
        w.fieldInt32(F.OPEN_PROTOCOL_VERSION, 0);
        w.endStruct();
        WireStruct r = post(base, "open", w.toByteArray());
        var c = new TestClient(base);
        c.id = r.getBinary(F.OPEN_R_CONNECTION_ID);
        c.token = r.getBinary(F.OPEN_R_TOKEN);
        c.dataSource = r.getString(F.OPEN_R_DATA_SOURCE);
        c.database = r.getString(F.OPEN_R_DATABASE);
        return c;
    }

    WireStruct call(String op, Consumer<WireWriter> fields) {
        var w = new WireWriter(256);
        w.beginStruct();
        w.fieldBinary(F.CONNECTION_ID, id);
        w.fieldBinary(F.TOKEN, token);
        fields.accept(w);
        w.endStruct();
        return post(base, op, w.toByteArray());
    }

    private WireStruct execute(String sql, int mode, int txId, Object[] params) {
        return call("execute", w -> {
            w.fieldString(F.EXEC_COMMAND_TEXT, sql);
            w.fieldInt32(F.EXEC_MODE, mode);
            if (txId != 0) w.fieldInt32(F.EXEC_TRANSACTION_ID, txId);
            if (params.length > 0) {
                w.field(F.EXEC_PARAMETERS);
                w.beginList(params.length / 2);
                for (int i = 0; i < params.length; i += 2) {
                    w.beginStruct();
                    w.fieldString(F.PARAM_NAME, (String) params[i]);
                    w.field(F.PARAM_VALUE);
                    w.writeValue(params[i + 1]);
                    w.endStruct();
                }
            }
        });
    }

    /** ExecuteScalar; params are name/value pairs. */
    Object scalar(String sql, Object... params) {
        return execute(sql, 2, 0, params).get(F.EXEC_R_SCALAR);
    }

    int nonQuery(String sql) {
        return execute(sql, 1, 0, new Object[0]).getInt32(F.EXEC_R_RECORDS_AFFECTED);
    }

    /** A reader's first result: field names and types, then every row; the reader is closed. */
    record Rows(List<String> names, List<String> types, List<Object[]> rows) {
    }

    Rows reader(String sql, int txId) {
        WireStruct r = execute(sql, 3, txId, new Object[0]);
        int readerId = r.getInt32(F.EXEC_R_READER_ID);
        WireStruct rs = r.getStruct(F.EXEC_R_RESULT);
        var names = new ArrayList<String>();
        var types = new ArrayList<String>();
        for (Object f : rs.getList(F.RS_FIELDS)) {
            names.add(((WireStruct) f).getString(F.FIELD_NAME));
            types.add(((WireStruct) f).getString(F.FIELD_TYPE));
        }
        var rows = new ArrayList<Object[]>();
        addRows(rows, (RowBlock) rs.get(F.RS_ROWS));
        boolean end = rs.getBool(F.RS_END_OF_RESULT);
        while (!end) {
            WireStruct f = call("fetch", w -> {
                w.fieldInt32(F.READER_ID, readerId);
                w.fieldInt32(F.FETCH_MAX_ROWS, 100);
            });
            addRows(rows, (RowBlock) f.get(F.FETCH_R_ROWS));
            end = f.getBool(F.FETCH_R_END_OF_RESULT);
        }
        call("close-reader", w -> w.fieldInt32(F.READER_ID, readerId));
        return new Rows(names, types, rows);
    }

    /** A block of rows as the service sends it: the rows, whether the result ended, and the error raised after them. */
    record Block(int readerId, List<Object[]> rows, boolean end, ServiceError pendingError) {
    }

    private static ServiceError pending(WireStruct s, int field) {
        return s.getStruct(field) instanceof WireStruct e ? new ServiceError(e, 200) : null;
    }

    private static Block block(int readerId, WireStruct s, int rowsField, int endField, int errorField) {
        var rows = new ArrayList<Object[]>();
        addRows(rows, (RowBlock) s.get(rowsField));
        return new Block(readerId, rows, s.getBool(endField), pending(s, errorField));
    }

    /** ExecuteReader with a command timeout: the reader id and its first block of at most maxRows rows. */
    Block openReader(String sql, int maxRows, int timeoutSeconds, int txId) {
        WireStruct r = call("execute", w -> {
            w.fieldString(F.EXEC_COMMAND_TEXT, sql);
            w.fieldInt32(F.EXEC_MODE, 3);
            w.fieldInt32(F.EXEC_COMMAND_TIMEOUT, timeoutSeconds);
            w.fieldInt32(F.EXEC_MAX_ROWS, maxRows);
            if (txId != 0) w.fieldInt32(F.EXEC_TRANSACTION_ID, txId);
        });
        return block(r.getInt32(F.EXEC_R_READER_ID), r.getStruct(F.EXEC_R_RESULT), F.RS_ROWS, F.RS_END_OF_RESULT, F.RS_PENDING_ERROR);
    }

    Block fetch(int readerId, int maxRows) {
        WireStruct f = call("fetch", w -> {
            w.fieldInt32(F.READER_ID, readerId);
            w.fieldInt32(F.FETCH_MAX_ROWS, maxRows);
        });
        return block(readerId, f, F.FETCH_R_ROWS, F.FETCH_R_END_OF_RESULT, F.FETCH_R_PENDING_ERROR);
    }

    /** NextResult: the next result's first block, or null when there is none (the reader is then closed). */
    Block nextResult(int readerId, int maxRows) {
        WireStruct n = call("next-result", w -> {
            w.fieldInt32(F.READER_ID, readerId);
            w.fieldInt32(F.FETCH_MAX_ROWS, maxRows);
        });
        if (!n.getBool(F.NEXT_R_HAS_RESULT)) return null;
        return block(readerId, n.getStruct(F.NEXT_R_RESULT), F.RS_ROWS, F.RS_END_OF_RESULT, F.RS_PENDING_ERROR);
    }

    /** Closes a reader; its RecordsAffected. */
    int closeReader(int readerId) {
        return call("close-reader", w -> w.fieldInt32(F.READER_ID, readerId)).getInt32(F.CLOSE_R_RECORDS_AFFECTED);
    }

    void cancel(int mode) {
        call("cancel", w -> w.fieldInt32(F.CANCEL_MODE, mode));
    }

    void rollback(int txId) {
        call("rollback", w -> w.fieldInt32(F.TX_ID, txId));
    }

    private static void addRows(List<Object[]> rows, RowBlock block) {
        if (block == null) return;
        for (int i = 0; i < block.rows(); i++) {
            var row = new Object[block.columns()];
            for (int c = 0; c < row.length; c++) row[c] = block.cell(i, c);
            rows.add(row);
        }
    }

    /** BeginTransaction: {transactionId, isolationLevel}. */
    int[] begin(int isolationLevel) {
        WireStruct r = call("begin", w -> w.fieldInt32(F.BEGIN_ISOLATION_LEVEL, isolationLevel));
        return new int[] {r.getInt32(F.BEGIN_R_TRANSACTION_ID), r.getInt32(F.BEGIN_R_ISOLATION_LEVEL)};
    }

    void commit(int txId) {
        call("commit", w -> w.fieldInt32(F.TX_ID, txId));
    }

    WireTable getSchema() {
        return (WireTable) call("get-schema", w -> {
        }).get(F.GET_SCHEMA_R_TABLE);
    }

    @Override
    public void close() {
        call("close", w -> {
        });
    }
}
