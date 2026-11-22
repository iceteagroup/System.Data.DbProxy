// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.iceteagroup.dbproxy.config.ServerConfig;
import com.iceteagroup.dbproxy.hooks.DbProxyHooks;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * PostgreSQL readers stream (PgStreamResults): rows before an error arrive first, a command runs in the implicit
 * transaction of its pipeline (committed when its results are consumed, rolled back by an error, a cancel, or the end
 * of the session while the server is still producing rows), and statements that cannot run in a transaction block
 * still run. Needs a PostgreSQL server: DBPROXY_TEST_POSTGRES_URL (default the conformance database of the Java
 * server, jdbc:postgresql://127.0.0.1:5432/dbproxy_java), DBPROXY_TEST_POSTGRES_USER (postgres) and
 * DBPROXY_TEST_PASSWORD (default: conformance/conformance.json); skipped when it cannot be reached.
 */
class PostgresStreamingTest {
    private static String url;
    private static String user;
    private static String password;

    @BeforeAll
    static void connect() {
        url = env("DBPROXY_TEST_POSTGRES_URL", "jdbc:postgresql://127.0.0.1:5432/dbproxy_java");
        user = env("DBPROXY_TEST_POSTGRES_USER", "postgres");
        password = System.getenv("DBPROXY_TEST_PASSWORD");
        if (password == null) password = conformancePassword();
        DriverManager.setLoginTimeout(3);
        try (Connection c = jdbc()) {
            c.isValid(3);
        } catch (SQLException ex) {
            Assumptions.abort("PostgreSQL is not reachable at " + url + ": " + ex.getMessage());
        }
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? fallback : v;
    }

    private static String conformancePassword() {
        for (Path p : new Path[] {Path.of("../../conformance/conformance.json"), Path.of("conformance/conformance.json")}) {
            try {
                Matcher m = Pattern.compile("\"password\"\\s*:\\s*\"([^\"]*)\"").matcher(Files.readString(p));
                if (m.find()) return m.group(1);
            } catch (Exception ignored) {
                // try the next location
            }
        }
        return "";
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    private static long query(String sql) throws SQLException {
        try (Connection c = jdbc(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void run(String sql) throws SQLException {
        try (Connection c = jdbc(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Backends (other than the checking one) whose current statement contains the marker. */
    private static long backends(String marker) throws SQLException {
        return query("SELECT count(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND query LIKE '%" + marker + "%'");
    }

    private static void waitUntil(BooleanSupplier condition, long millis, String what) throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("Timed out waiting until " + what);
            Thread.sleep(100);
        }
    }

    private static boolean noBackend(String marker) {
        try {
            return backends(marker) == 0;
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record Server(StandaloneServer server, String base) implements AutoCloseable {
        @Override
        public void close() {
            server.close();
        }
    }

    private static Server start(int idleTimeoutSeconds) throws Exception {
        var config = ServerConfig.parse("""
                {"basePath": "/dbproxy", "listen": {"host": "127.0.0.1", "port": 0}, "allowInsecureLoopback": true,
                 "idleTimeoutSeconds": %d, "targets": {"pg": {"provider": "postgresql", "url": "%s"}}}
                """.formatted(idleTimeoutSeconds, url));
        StandaloneServer s = StandaloneServer.start(config, new DbProxyHooks());
        return new Server(s, "http://127.0.0.1:" + s.port() + "/dbproxy");
    }

    private static TestClient open(Server s) {
        return TestClient.open(s.base(), "pg", user, password);
    }

    private static void table(String name) throws SQLException {
        run("DROP TABLE IF EXISTS " + name + "; CREATE TABLE " + name + " (id int)");
    }

    /** A command that inserts a row and then streams far more rows than the socket buffers hold. */
    private static String insertThenMany(String table, String marker) {
        return "INSERT INTO " + table + " VALUES (1); SELECT g, md5(g::text) /* " + marker + " */ FROM generate_series(1, 5000000) g";
    }

    @Test
    void rowsBeforeAnErrorArriveFirstAndTheErrorRollsTheCommandBack() throws Exception {
        table("dbproxy_stream_err");
        try (var s = start(60); var c = open(s)) {
            TestClient.Block b = c.openReader("INSERT INTO dbproxy_stream_err VALUES (1); SELECT 1 / (50 - g) AS v FROM generate_series(1, 100) g", 10, 30, 0);
            int rows = b.rows().size();
            while (!b.end()) {
                b = c.fetch(b.readerId(), 10);
                rows += b.rows().size();
            }
            assertEquals(49, rows);
            assertNotNull(b.pendingError());
            assertEquals("22012", b.pendingError().sqlState);
            assertEquals(0, query("SELECT count(*) FROM dbproxy_stream_err"));
            c.closeReader(b.readerId());
            assertEquals(8L, ((Number) c.scalar("SELECT 8")).longValue());
        }
    }

    @Test
    void closingAReaderEarlyConsumesTheRestAndCommitsAsNpgsql() throws Exception {
        table("dbproxy_stream_ret");
        try (var s = start(60); var c = open(s)) {
            TestClient.Block b = c.openReader("INSERT INTO dbproxy_stream_ret SELECT g FROM generate_series(1, 200000) g RETURNING id", 10, 30, 0);
            assertEquals(10, b.rows().size());
            assertEquals(200000, c.closeReader(b.readerId()));
            assertEquals(200000, query("SELECT count(*) FROM dbproxy_stream_ret"));
        }
    }

    @Test
    void closingTheConnectionFinishesTheCommandAndCommitsAsNpgsql() throws Exception {
        // Npgsql's Connection.Close consumes the open reader's remaining results, so the command completes and its
        // implicit transaction commits (all four reference drivers do; StreamingTests.ConnectionClosedWithAReaderOpen).
        table("dbproxy_stream_close");
        try (var s = start(60)) {
            var c = open(s);
            TestClient.Block b = c.openReader("INSERT INTO dbproxy_stream_close VALUES (1); "
                + "SELECT g, md5(g::text) /* m_close */ FROM generate_series(1, 200000) g", 100, 30, 0);
            assertEquals(100, b.rows().size());
            assertEquals(1, backends("m_close")); // the server is still producing rows
            c.close();
            assertEquals(1, query("SELECT count(*) FROM dbproxy_stream_close"));
        }
    }

    @Test
    void idleTimeoutRollsBackTheCommandOfAnOpenReader() throws Exception {
        table("dbproxy_stream_idle");
        try (var s = start(2)) {
            var c = open(s);
            TestClient.Block b = c.openReader(insertThenMany("dbproxy_stream_idle", "m_idle"), 100, 30, 0);
            assertEquals(100, b.rows().size());
            waitUntil(() -> noBackend("m_idle"), 15_000, "the idle session has ended");
            assertEquals(0, query("SELECT count(*) FROM dbproxy_stream_idle"));
            var ex = assertThrows(TestClient.ServiceError.class, () -> c.fetch(b.readerId(), 10));
            assertEquals("session", ex.kind);
        }
    }

    @Test
    void serverShutdownRollsBackTheCommandOfAnOpenReader() throws Exception {
        table("dbproxy_stream_shutdown");
        var s = start(60);
        try {
            var c = open(s);
            c.openReader(insertThenMany("dbproxy_stream_shutdown", "m_shutdown"), 100, 30, 0);
        } finally {
            s.close();
        }
        waitUntil(() -> noBackend("m_shutdown"), 10_000, "the backend has ended");
        assertEquals(0, query("SELECT count(*) FROM dbproxy_stream_shutdown"));
    }

    @Test
    void cancelEndsTheCommandWithARollback() throws Exception {
        table("dbproxy_stream_cancel");
        try (var s = start(60); var c = open(s)) {
            TestClient.Block b = c.openReader(insertThenMany("dbproxy_stream_cancel", "m_cancel"), 100, 30, 0);
            c.cancel(1);
            // rows the server had sent before it saw the cancel come first, then the error (as with Npgsql)
            int fetches = 0;
            while (!b.end() && fetches++ < 10_000) b = c.fetch(b.readerId(), 10_000);
            assertNotNull(b.pendingError());
            assertEquals("canceled", b.pendingError().kind);
            assertEquals("Query was cancelled", b.pendingError().getMessage());
            c.closeReader(b.readerId());
            assertEquals(0, query("SELECT count(*) FROM dbproxy_stream_cancel"));
            assertEquals(8L, ((Number) c.scalar("SELECT 8")).longValue());
        }
    }

    @Test
    void theCommandTimeoutAppliesToEachRead() throws Exception {
        try (var s = start(60); var c = open(s)) {
            TestClient.Block b = c.openReader("SELECT 1; SELECT pg_sleep(5)", 10, 1, 0);
            assertEquals(1, b.rows().size());
            long t0 = System.nanoTime();
            var ex = assertThrows(TestClient.ServiceError.class, () -> c.nextResult(b.readerId(), 10));
            assertTrue(System.nanoTime() - t0 < 4_000_000_000L);
            assertEquals("Npgsql.NpgsqlException", ex.exceptionType);
            assertEquals("Exception while reading from stream", ex.getMessage());
            c.closeReader(b.readerId());
            assertEquals(8L, ((Number) c.scalar("SELECT 8")).longValue());
        }
    }

    @Test
    void insideAClientTransactionTheReaderHoldsTheConnectionUntilClosed() throws Exception {
        table("dbproxy_stream_tx");
        try (var s = start(60); var c = open(s)) {
            // the command is part of the client transaction: committed with it
            TestClient.Block open = c.openReader("SELECT g FROM generate_series(1, 300000) g", 10, 30, 0);
            var begin = assertThrows(TestClient.ServiceError.class, () -> c.begin(-1));
            assertEquals("Connection is busy", begin.getMessage());
            c.closeReader(open.readerId());
            int tx = c.begin(-1)[0];
            TestClient.Block b = c.openReader("INSERT INTO dbproxy_stream_tx VALUES (5); SELECT g FROM generate_series(1, 300000) g", 10, 30, tx);
            c.closeReader(b.readerId());
            assertEquals(0, query("SELECT count(*) FROM dbproxy_stream_tx"));
            c.commit(tx);
            assertEquals(1, query("SELECT count(*) FROM dbproxy_stream_tx"));

            // Commit while the reader is open fails as with Npgsql; the DbProxy transaction ends with the failed
            // Commit, so the database transaction is rolled back once the reader is done
            int tx2 = c.begin(-1)[0];
            b = c.openReader("INSERT INTO dbproxy_stream_tx VALUES (6); SELECT g FROM generate_series(1, 300000) g", 10, 30, tx2);
            var busy = assertThrows(TestClient.ServiceError.class, () -> c.commit(tx2));
            assertEquals("Npgsql.NpgsqlOperationInProgressException", busy.exceptionType);
            assertTrue(busy.getMessage().startsWith("A command is already in progress: INSERT INTO dbproxy_stream_tx"));
            c.closeReader(b.readerId());
            assertEquals(1, query("SELECT count(*) FROM dbproxy_stream_tx"));
            c.nonQuery("INSERT INTO dbproxy_stream_tx VALUES (7)"); // autocommit again
            assertEquals(2, query("SELECT count(*) FROM dbproxy_stream_tx"));
        }
    }

    @Test
    void statementsThatCannotRunInATransactionBlockStillRun() throws Exception {
        table("dbproxy_stream_ddl");
        run("DROP DATABASE IF EXISTS dbproxy_stream_tmp");
        try (var s = start(60); var c = open(s)) {
            c.nonQuery("VACUUM dbproxy_stream_ddl");
            c.nonQuery("CREATE INDEX CONCURRENTLY dbproxy_stream_ddl_ix ON dbproxy_stream_ddl (id)");
            c.nonQuery("REINDEX INDEX CONCURRENTLY dbproxy_stream_ddl_ix");
            c.nonQuery("DROP INDEX CONCURRENTLY dbproxy_stream_ddl_ix");
            c.nonQuery("CREATE DATABASE dbproxy_stream_tmp");
            c.nonQuery("DROP DATABASE dbproxy_stream_tmp");
            // explicit transaction statements in the command text are run as written
            c.nonQuery("BEGIN");
            c.nonQuery("INSERT INTO dbproxy_stream_ddl VALUES (1)");
            c.nonQuery("ROLLBACK");
            assertEquals(0, query("SELECT count(*) FROM dbproxy_stream_ddl"));
            TestClient.Rows rows = c.reader("SELECT 1 AS a", 0);
            assertEquals(1, rows.rows().size());
        }
        assertEquals(0, query("SELECT count(*) FROM pg_database WHERE datname = 'dbproxy_stream_tmp'"));
    }
}
