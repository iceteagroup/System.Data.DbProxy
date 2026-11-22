// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider;

import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.util.List;

/**
 * The server-side data reader of one command, with the result-set semantics of the reference .NET driver: which
 * statements produce result sets, HasRows, RecordsAffected, the fields and the values of the current row.
 * The service reads rows in blocks from it (PROTOCOL.md 7).
 */
public interface ProxyReader extends AutoCloseable {
    /** Fields of the current result set; empty when the command produced no result set. */
    List<FieldInfo> fields();

    /** DbDataReader.HasRows of the current result set. */
    boolean hasRows();

    default int visibleFieldCount() {
        return fields().size();
    }

    /** Moves to the next row of the current result set; false at its end. Errors are those of DbDataReader.Read. */
    boolean read() throws Exception;

    /** Writes the value of a column of the current row; value-level failures are written as ValueError. */
    void writeCell(WireWriter w, int ordinal);

    /** Moves to the next result set; false when there is none (the reader is then finished). */
    boolean nextResult() throws Exception;

    /** DbDataReader.RecordsAffected at this point. */
    int recordsAffected();

    /** GetSchemaTable() of the current result set (null when the reference driver returns null). */
    WireTable schemaTable() throws Exception;

    /** GetColumnSchema() of the current result set. */
    List<ColumnInfo> columnSchema() throws Exception;

    /** Closes the reader (consuming what the reference driver consumes on Close). Idempotent. */
    @Override
    void close() throws Exception;

    /**
     * Ends the reader because its session ends (close, idle timeout, shutdown) and the connection is closed next.
     * A reader that streams from the connection stops without reading on, so that the database rolls back what the
     * command has not completed; by default the reader is closed.
     */
    default void abandon() throws Exception {
        close();
    }
}
