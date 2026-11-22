// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.iceteagroup.dbproxy.provider.CommandSpec;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which PostgreSQL commands stream and which fall back to pgjdbc's collected results. */
class PgStreamResultsTest {
    private static List<PgStreamResults.Statement> statements(String... sql) {
        var list = new ArrayList<PgStreamResults.Statement>();
        for (String s : sql) list.add(new PgStreamResults.Statement(s, List.of()));
        return list;
    }

    private static boolean streams(String... sql) {
        return PgStreamResults.streams(0, statements(sql));
    }

    @Test
    void queriesAndDmlStream() {
        assertTrue(streams("SELECT g FROM generate_series(1, 10) g"));
        assertTrue(streams("INSERT INTO t SELECT g FROM generate_series(1, 10) g RETURNING id"));
        assertTrue(streams("INSERT INTO t VALUES (1)", "SELECT 1 / 0", "SELECT 9"));
        assertTrue(streams("WITH x AS (DELETE FROM t RETURNING *) SELECT * FROM x"));
    }

    /**
     * Statements that cannot run inside a transaction block stream too: nothing is added around a command, which runs
     * in the implicit transaction of its pipeline exactly as Npgsql's (and pgjdbc's) messages run it.
     */
    @Test
    void statementsThatCannotRunInATransactionBlockStream() {
        for (String sql : new String[] {"VACUUM", "VACUUM ANALYZE t", "CREATE DATABASE x", "DROP DATABASE x", "CREATE TABLESPACE ts LOCATION '/x'",
                "DROP TABLESPACE ts", "ALTER SYSTEM SET work_mem = '8MB'", "CREATE INDEX CONCURRENTLY i ON t (a)", "DROP INDEX CONCURRENTLY i",
                "REINDEX INDEX CONCURRENTLY i", "CLUSTER", "BEGIN", "START TRANSACTION", "COMMIT", "END", "ROLLBACK", "SAVEPOINT s",
                "RELEASE SAVEPOINT s", "PREPARE TRANSACTION 'x'", "COMMIT PREPARED 'x'", "ROLLBACK PREPARED 'x'", "CALL p(1)"}) {
            assertTrue(streams(sql), sql);
        }
    }

    @Test
    void schemaOnlyIsDescribedByPgjdbc() {
        assertFalse(PgStreamResults.streams(CommandSpec.SCHEMA_ONLY, statements("SELECT 1")));
        assertFalse(PgStreamResults.streams(CommandSpec.SCHEMA_ONLY | CommandSpec.KEY_INFO, statements("SELECT 1")));
        assertTrue(PgStreamResults.streams(CommandSpec.KEY_INFO | CommandSpec.SINGLE_ROW, statements("SELECT 1")));
    }

    @Test
    void copyIsLeftToPgjdbc() {
        assertFalse(streams("COPY t FROM STDIN"));
        assertFalse(streams("copy t to stdout"));
        assertFalse(streams("/* load */ -- data\n COPY t FROM STDIN"));
        assertFalse(streams("SELECT 1", "COPY t TO STDOUT"));
        assertTrue(streams("SELECT 'COPY'"));
    }

    @Test
    void largeMultiStatementCommandsAreCollected() {
        String big = "SELECT '" + "x".repeat(70_000) + "'";
        assertTrue(streams(big), "a statement is read whole by the server before it answers");
        assertTrue(streams(big, "SELECT 1"));
        assertFalse(streams("SELECT 1", big), "the server could block on the first statement's rows while the second is being sent");
        assertFalse(streams("SELECT 1", "SELECT '" + "é".repeat(33_000) + "'"), "sizes are UTF-8 bytes");
        assertTrue(streams("SELECT 1", "SELECT '" + "e".repeat(33_000) + "'"));
        var bytes = new byte[70_000];
        var withParameter = List.of(new PgStreamResults.Statement("SELECT 1", List.of()),
                new PgStreamResults.Statement("SELECT $1", List.of(new PgParams.Bound(17, null, bytes))));
        assertFalse(PgStreamResults.streams(0, withParameter));
    }

    @Test
    void firstKeywordSkipsCommentsAndParentheses() {
        assertEquals("SELECT", PgStreamResults.firstKeyword("  select 1"));
        assertEquals("COPY", PgStreamResults.firstKeyword("-- c\n/* a /* nested */ b */ (COPY t TO STDOUT)"));
        assertEquals("WITH", PgStreamResults.firstKeyword("WITH x AS (SELECT 1) SELECT * FROM x"));
        assertEquals("", PgStreamResults.firstKeyword("  -- only a comment"));
    }
}
