// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.provider.postgres.PgConnectionHandle.Collector.Res;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.postgresql.core.Field;
import org.postgresql.core.Tuple;

/**
 * The reader of Npgsql over the statement results of a command, pulled as the application reads: statements without
 * rows are skipped and add their INSERT/UPDATE/DELETE/MERGE/COPY/MOVE counts to RecordsAffected; the first row of a
 * result is read ahead (HasRows), so an error before it is raised by ExecuteReader/NextResult; an error after it is
 * raised by the Read that reaches it; NextResult and Close consume the rows left behind and raise the errors in them;
 * output parameters are filled from the first row of the first result.
 */
final class PgReader implements ProxyReader {
    /** The statement results of a command, in order (streamed from the connection or collected by pgjdbc). */
    interface Results {
        /** The next statement's result: fields (rows follow) or a command tag; null after the last. Errors are thrown when reached. */
        Res nextStatement() throws SQLException;

        /** The next row of a result with fields; null at its end (its tag is then set). Errors are thrown when reached. */
        Tuple nextRow(Res r) throws SQLException;

        /** Reads past whatever is left, ignoring errors (the reader is gone). */
        default void consume() {
        }

        /** The session ends: stop without reading the rest. */
        default void abandon() {
        }
    }

    /** The results pgjdbc's executor collected (the buffered path). */
    static final class Buffered implements Results {
        private final List<Res> results;
        private int next;
        private int row;

        Buffered(List<Res> results) {
            this.results = results;
        }

        @Override
        public Res nextStatement() throws SQLException {
            if (next >= results.size()) return null;
            Res r = results.get(next++);
            row = 0;
            if (r.error != null) {
                next = results.size();
                throw r.error;
            }
            return r;
        }

        @Override
        public Tuple nextRow(Res r) {
            return r.tuples != null && row < r.tuples.size() ? r.tuples.get(row++) : null;
        }
    }

    private final PgConnectionHandle conn;
    private final CommandSpec command;
    private final Results results;
    private Res current;
    private List<FieldInfo> fields = List.of();
    /** The current row (after a successful Read). */
    private Tuple row;
    /** The first row of the current result, read ahead for HasRows and not yet returned by Read. */
    private Tuple peeked;
    private boolean hasRows;
    /** The rows of the current result have all been read from the results. */
    private boolean rowsDone = true;
    private int rowsRead;
    /** No statement results are left (the last was reached, or an error ended the command). */
    private boolean finished;
    private Integer records;
    private boolean closed;
    private int resultCount;

    PgReader(PgConnectionHandle conn, CommandSpec command, Results results) {
        this.conn = conn;
        this.command = command;
        this.results = results;
    }

    void start() throws Exception {
        advance();
        if (current != null && peeked != null) populateOutputs(peeked);
    }

    private void count(String tag) {
        if (tag == null) return;
        String[] parts = tag.split(" ");
        switch (parts[0]) {
            case "INSERT", "UPDATE", "DELETE", "MERGE", "COPY", "MOVE" -> {
                try {
                    long n = Long.parseLong(parts[parts.length - 1]);
                    records = (records == null ? 0 : records) + (int) n;
                } catch (NumberFormatException ignored) {
                    // a tag without count
                }
            }
            default -> {
            }
        }
    }

    /** The next row of the current result from the results; null at its end. An error ends the command. */
    private Tuple pull() throws SQLException {
        if (rowsDone) return null;
        try {
            Tuple t = results.nextRow(current);
            if (t == null) rowsDone = true;
            return t;
        } catch (SQLException | RuntimeException ex) {
            rowsDone = true;
            finished = true;
            throw ex;
        }
    }

    private boolean advance() throws Exception {
        if (current != null) {
            peeked = null;
            row = null;
            while (pull() != null) {
                // the rows left behind are consumed; an error in them is raised here
            }
            count(current.tag);
            current = null;
        }
        fields = List.of();
        row = null;
        peeked = null;
        hasRows = false;
        rowsDone = true;
        while (!finished) {
            Res r;
            try {
                r = results.nextStatement();
            } catch (SQLException | RuntimeException ex) {
                finished = true;
                throw ex;
            }
            if (r == null) {
                finished = true;
                break;
            }
            if (r.fields == null) {
                count(r.tag);
                continue;
            }
            current = r;
            rowsDone = false;
            if (command.has(CommandSpec.SINGLE_RESULT) && resultCount > 0) {
                while (pull() != null) {
                    // SingleResult: later results are consumed
                }
                count(r.tag);
                current = null;
                continue;
            }
            resultCount++;
            rowsRead = 0;
            fields = describe(r.fields);
            peeked = pull();
            hasRows = peeked != null;
            return true;
        }
        return false;
    }

    private List<FieldInfo> describe(Field[] fs) {
        var list = new ArrayList<FieldInfo>(fs.length);
        for (Field f : fs) {
            String dtn = conn.types.dataTypeName(f.getOID(), f.getMod());
            String clr = conn.types.clrType(f.getOID(), f.getMod());
            if (clr == null) {
                list.add(new FieldInfo(f.getColumnLabel(), dtn, "System.Object", false,
                        "Reading as 'System.Object' is not supported for fields having DataTypeName '" + dtn + "'"));
            } else {
                list.add(new FieldInfo(f.getColumnLabel(), dtn, clr));
            }
        }
        return list;
    }

    /** Npgsql's PopulateOutputParameters: by column name first, then the remaining columns in order. */
    private void populateOutputs(Tuple first) {
        boolean any = false;
        for (ParamSpec p : command.parameters) if (p.isOutput()) any = true;
        if (!any) return;
        var taken = new ArrayList<ParamSpec>();
        var pending = new ArrayList<Object>();
        for (int i = 0; i < fields.size(); i++) {
            ParamSpec p = PgSql.find(command.parameters, fields.get(i).name);
            Object v = value(first, i);
            if (p != null && p.isOutput()) {
                p.currentValue = v;
                taken.add(p);
            } else {
                pending.add(v);
            }
        }
        for (ParamSpec p : command.parameters) {
            if (!p.isOutput() || taken.contains(p)) continue;
            if (pending.isEmpty()) break;
            p.currentValue = pending.remove(0);
        }
    }

    private Object value(Tuple t, int i) {
        byte[] raw = t.get(i);
        if (raw == null) return DbNull.INSTANCE;
        Field f = current.fields[i];
        return PgValues.decode(conn.types, f.getOID(), f.getMod(), raw);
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
        row = null;
        if (current == null || closed) return false;
        if (command.has(CommandSpec.SINGLE_ROW) && rowsRead >= 1) return false;
        Tuple t;
        if (peeked != null) {
            t = peeked;
            peeked = null;
        } else {
            t = pull();
        }
        if (t == null) return false;
        row = t;
        rowsRead++;
        return true;
    }

    @Override
    public void writeCell(WireWriter w, int ordinal) {
        FieldInfo f = fields.get(ordinal);
        if (f.fieldTypeError != null && row.get(ordinal) != null) {
            // Npgsql cannot read a value of an unknown type: every access fails (the client also checks the field).
            w.writeValueError(com.iceteagroup.dbproxy.wire.WireValues.VE_INVALID_CAST, f.fieldTypeError);
            return;
        }
        w.writeValue(value(row, ordinal));
    }

    @Override
    public boolean nextResult() throws Exception {
        if (closed) return false;
        return advance();
    }

    @Override
    public int recordsAffected() {
        return records == null ? -1 : records;
    }

    @Override
    public void close() throws Exception {
        if (closed) return;
        closed = true;
        try {
            while (advance()) {
                // consume the remaining results; a later error is raised here, as Npgsql raises it on Close
            }
        } finally {
            results.consume();
        }
    }

    @Override
    public void abandon() {
        if (closed) return;
        closed = true;
        current = null;
        finished = true;
        results.abandon();
    }

    @Override
    public WireTable schemaTable() throws Exception {
        return current == null ? null : PgSchema.schemaTable(conn, current.fields, fields, command.has(CommandSpec.KEY_INFO));
    }

    @Override
    public List<ColumnInfo> columnSchema() throws Exception {
        return current == null ? List.of() : PgSchema.columnSchema(conn, current.fields, fields, command.has(CommandSpec.KEY_INFO));
    }
}
