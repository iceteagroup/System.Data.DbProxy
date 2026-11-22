// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.iceteagroup.dbproxy.config.ServerConfig;
import com.iceteagroup.dbproxy.hooks.DbProxyHookHandler;
import com.iceteagroup.dbproxy.hooks.DbProxyHooks;
import com.iceteagroup.dbproxy.hooks.DbProxyOperation;
import com.iceteagroup.dbproxy.hooks.ExecuteMode;
import com.iceteagroup.dbproxy.hooks.IsolationLevel;
import com.iceteagroup.dbproxy.hooks.SyntheticReader;
import com.iceteagroup.dbproxy.wire.WireTable;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Hooks (docs/HOOKS.md): before/after every operation, take over, reject, override, chain; exceptions reach the
 * client. Mirrors server/aspnet/tests/DbProxy.Server.Tests/HookTests.cs over HTTP against an in-memory SQLite target.
 */
class HookTest {
    private static ServerConfig config(boolean hideDetails) {
        return ServerConfig.parse("""
                {"basePath": "/dbproxy", "listen": {"host": "127.0.0.1", "port": 0}, "allowInsecureLoopback": true,
                 "hideServerErrorDetails": %s,
                 "targets": {"lite": {"provider": "sqlite", "url": "jdbc:sqlite::memory:"},
                             "other": {"provider": "sqlite", "url": "jdbc:sqlite::memory:"}}}
                """.formatted(hideDetails));
    }

    /** A running server with the given hooks; the client base URL. */
    private record Server(StandaloneServer server, String url) implements AutoCloseable {
        @Override
        public void close() {
            server.close();
        }
    }

    private static Server start(Consumer<DbProxyHooks> configure) throws Exception {
        return start(configure, false);
    }

    private static Server start(Consumer<DbProxyHooks> configure, boolean hideDetails) throws Exception {
        var hooks = new DbProxyHooks();
        configure.accept(hooks);
        StandaloneServer s = StandaloneServer.start(config(hideDetails), hooks);
        return new Server(s, "http://127.0.0.1:" + s.port() + "/dbproxy");
    }

    private static TestClient open(Server s) {
        return TestClient.open(s.url(), "lite", null);
    }

    @Test
    void beforeCanRejectWithMessageNumberAndSqlState() throws Exception {
        try (var s = start(h -> h.before(DbProxyOperation.EXECUTE, ctx -> {
            if (ctx.command().text().toUpperCase().contains("DROP")) ctx.reject("DDL is not allowed here.", 50001, "42000");
        })); var c = open(s)) {
            assertEquals(1L, c.scalar("SELECT 1"));
            var ex = assertThrows(TestClient.ServiceError.class, () -> c.scalar("DROP TABLE x"));
            assertEquals("rejected", ex.kind);
            assertEquals("DDL is not allowed here.", ex.getMessage());
            assertEquals(50001, ex.number);
            assertEquals("42000", ex.sqlState);
            assertEquals(1L, c.scalar("SELECT 1")); // the session is still usable
        }
    }

    @Test
    void beforeCanChangeTheCommandAndItsParameters() throws Exception {
        try (var s = start(h -> h.before(DbProxyOperation.EXECUTE, ctx -> {
            ctx.command().setText(ctx.command().text().replace("@x", "@x * 10"));
            ctx.command().parameter("@y").setValue(5);
        })); var c = open(s)) {
            assertEquals(45L, c.scalar("SELECT @x + @y", "@x", 4, "@y", 100));
        }
    }

    @Test
    void beforeCanTakeOverWithASyntheticReaderScalarOrCount() throws Exception {
        try (var s = start(h -> h.before(DbProxyOperation.EXECUTE, ctx -> {
            if (!ctx.command().text().equals("virtual")) return;
            ctx.setHandled(true);
            switch (ctx.executeMode()) {
                case NON_QUERY -> ctx.setResult(7);
                case SCALAR -> ctx.setResult("from hook");
                case READER -> ctx.setResult(SyntheticReader.builder().column("id", "System.Int32").column("name", "System.String")
                        .row(1, "alpha").row(2, "beta").build());
            }
        })); var c = open(s)) {
            assertEquals(7, c.nonQuery("virtual"));
            assertEquals("from hook", c.scalar("virtual"));
            TestClient.Rows r = c.reader("virtual", 0);
            assertEquals(List.of("id", "name"), r.names());
            assertEquals("System.Int32", r.types().get(0));
            assertEquals(2, r.rows().size());
            assertEquals(1, r.rows().get(0)[0]);
            assertEquals("beta", r.rows().get(1)[1]);
        }
    }

    @Test
    void afterCanOverrideCancelOrRecover() throws Exception {
        try (var s = start(h -> h.after(DbProxyOperation.EXECUTE, ctx -> {
            String sql = ctx.command().text();
            if (sql.equals("SELECT 2")) ctx.setResult(20L); // override a result
            if (sql.equals("SELECT 3")) ctx.reject("Cancelled after execution."); // cancel a success
            if (sql.equals("SELEC 4") && ctx.exception() != null) { // recover from a failure
                ctx.setException(null);
                ctx.setResult(4L);
            }
        })); var c = open(s)) {
            assertEquals(20L, c.scalar("SELECT 2"));
            var ex = assertThrows(TestClient.ServiceError.class, () -> c.scalar("SELECT 3"));
            assertEquals("rejected", ex.kind);
            assertEquals(4L, c.scalar("SELEC 4"));
            var native_ = assertThrows(TestClient.ServiceError.class, () -> c.scalar("SELEC 5"));
            assertEquals("database", native_.kind); // unhandled failures still carry the database's own error
        }
    }

    @Test
    void afterHandlersSeeTheTranslatedDatabaseError() throws Exception {
        var seen = new ArrayList<String>();
        try (var s = start(h -> h.after(DbProxyOperation.EXECUTE, ctx -> {
            if (ctx.exception() instanceof ProxyException pe) seen.add(pe.error().kind + ":" + pe.error().exceptionType + ":" + pe.error().number);
        })); var c = open(s)) {
            assertThrows(TestClient.ServiceError.class, () -> c.scalar("SELEC 1"));
            assertEquals(List.of("database:Microsoft.Data.Sqlite.SqliteException:1"), seen);
        }
    }

    @Test
    void handlersChainInOrderAndTheFirstTakeOverWins() throws Exception {
        var log = new ConcurrentLinkedQueue<String>();
        try (var s = start(h -> h
                .before(DbProxyOperation.EXECUTE, ctx -> log.add("before1"))
                .before(DbProxyOperation.EXECUTE, ctx -> {
                    log.add("before2");
                    ctx.setHandled(true);
                    ctx.setResult(99L);
                })
                .before(DbProxyOperation.EXECUTE, ctx -> log.add("before3"))
                .after(DbProxyOperation.EXECUTE, ctx -> {
                    log.add("after1:" + ctx.result());
                    ctx.setResult((Long) ctx.result() + 1);
                })
                .after(DbProxyOperation.EXECUTE, ctx -> log.add("after2:" + ctx.result()))); var c = open(s)) {
            assertEquals(100L, c.scalar("SELECT 1"));
            assertEquals(List.of("before1", "before2", "after1:99", "after2:100"), List.copyOf(log));
        }
    }

    @Test
    void openHooksCanRejectRouteAndKeepSessionState() throws Exception {
        try (var s = start(h -> h
                .before(DbProxyOperation.OPEN, ctx -> {
                    if ("mallory".equals(ctx.openRequest().userName())) ctx.reject("User not allowed.");
                    if (ctx.openRequest().targetName().equals("alias")) ctx.openRequest().setTargetName("other"); // routing
                    ctx.sessionItems().put("tenant", "acme");
                })
                .before(DbProxyOperation.EXECUTE, ctx -> ctx.command().setText("SELECT '" + ctx.sessionItems().get("tenant") + ":" + ctx.targetName() + "'")))) {
            var ex = assertThrows(TestClient.ServiceError.class, () -> TestClient.open(s.url(), "lite", "mallory"));
            assertEquals("rejected", ex.kind);
            try (var c = TestClient.open(s.url(), "alias", null)) {
                assertEquals("acme:other", c.scalar("SELECT 1"));
                assertEquals("other", c.dataSource);
            }
        }
    }

    @Test
    void openCanBeTakenOverWithAConnection() throws Exception {
        try (var s = start(h -> h.before(DbProxyOperation.OPEN, ctx -> {
            var connection = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
            try (var st = connection.createStatement()) {
                st.execute("CREATE TABLE prepared (v TEXT)");
                st.execute("INSERT INTO prepared VALUES ('ready')");
            }
            ctx.setResult(connection);
            ctx.setHandled(true);
        })); var c = open(s)) {
            assertEquals("ready", c.scalar("SELECT v FROM prepared"));
        }
    }

    @Test
    void everyOperationIsVisibleAndSessionEndIsNotified() throws Exception {
        var log = new ConcurrentLinkedQueue<String>();
        var ended = new CompletableFuture<String>();
        try (var s = start(h -> h
                .after(DbProxyOperation.allExceptSessionEnded(), ctx -> log.add(ctx.operation() + (ctx.exception() == null ? "" : "!")))
                .after(DbProxyOperation.SESSION_ENDED, ctx -> ended.complete(ctx.sessionEndReason())))) {
            var c = open(s);
            int[] tx = c.begin(-1);
            c.reader("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 500) SELECT i FROM n", tx[0]);
            c.commit(tx[0]);
            c.close();
            assertEquals("closed by client", ended.get(10, TimeUnit.SECONDS));
            var ops = new ArrayList<>(log);
            assertEquals(List.of("OPEN", "BEGIN_TRANSACTION", "EXECUTE"), ops.subList(0, 3));
            assertTrue(ops.subList(3, ops.size() - 3).stream().allMatch("FETCH"::equals), ops.toString());
            assertEquals(List.of("CLOSE_READER", "COMMIT", "CLOSE"), ops.subList(ops.size() - 3, ops.size()));
        }
    }

    @Test
    void exceptionsThrownByHooksReachTheClient() throws Exception {
        try (var s = start(h -> h.before(DbProxyOperation.EXECUTE, ctx -> {
            switch (ctx.command().text()) {
                case "boom" -> throw new java.io.UncheckedIOException(new java.io.IOException("custom failure in a hook"));
                case "checked" -> throw new Exception("a checked failure");
                case "invalid" -> throw new IllegalStateException("not now");
                default -> {
                }
            }
        })); var c = open(s)) {
            var server = assertThrows(TestClient.ServiceError.class, () -> c.scalar("boom"));
            assertEquals("server", server.kind);
            assertEquals("java.io.IOException: custom failure in a hook", server.getMessage());
            assertEquals("java.io.UncheckedIOException", server.exceptionType);
            var checked = assertThrows(TestClient.ServiceError.class, () -> c.scalar("checked"));
            assertEquals("server", checked.kind);
            assertEquals("java.lang.Exception", checked.exceptionType);
            var invalid = assertThrows(TestClient.ServiceError.class, () -> c.scalar("invalid"));
            assertEquals("exception", invalid.kind);
            assertEquals("System.InvalidOperationException", invalid.exceptionType);
            assertEquals(1L, c.scalar("SELECT 1"));
        }
    }

    @Test
    void serverErrorDetailsCanBeHidden() throws Exception {
        try (var s = start(h -> h.before(DbProxyOperation.EXECUTE, ctx -> {
            throw new RuntimeException("secret detail");
        }), true); var c = open(s)) {
            var ex = assertThrows(TestClient.ServiceError.class, () -> c.scalar("SELECT 1"));
            assertEquals("server", ex.kind);
            assertFalse(ex.getMessage().contains("secret"));
            assertNull(ex.exceptionType);
        }
    }

    /** A hook class, as registered with DbProxyHooks.add (or found through ServiceLoader). */
    static final class AuditHook implements DbProxyHookHandler {
        final List<String> log = new ArrayList<>();

        @Override
        public Set<DbProxyOperation> operations() {
            return EnumSet.of(DbProxyOperation.EXECUTE, DbProxyOperation.GET_SCHEMA);
        }

        @Override
        public void before(com.iceteagroup.dbproxy.hooks.HookContext context) {
            log.add("before " + context.operation());
        }

        @Override
        public void after(com.iceteagroup.dbproxy.hooks.HookContext context) {
            if (context.operation() == DbProxyOperation.GET_SCHEMA && context.result() instanceof WireTable t) {
                var audited = new WireTable("audited");
                for (var col : t.columns()) audited.column(col.name(), col.clrType());
                for (Object[] row : t.rows()) audited.addRow(row);
                context.setResult(audited);
            }
            log.add("after " + context.operation());
        }
    }

    @Test
    void hookClassesCanBeRegistered() throws Exception {
        var audit = new AuditHook();
        try (var s = start(h -> h.add(audit)); var c = open(s)) {
            c.scalar("SELECT 1");
            assertEquals("audited", c.getSchema().name());
            assertEquals(List.of("before EXECUTE", "after EXECUTE", "before GET_SCHEMA", "after GET_SCHEMA"), audit.log);
        }
    }

    @Test
    void transactionHooksCanChangeTheIsolationLevelOrBlockCommits() throws Exception {
        try (var s = start(h -> h
                .before(DbProxyOperation.BEGIN_TRANSACTION, ctx -> ctx.setIsolationLevel(IsolationLevel.SERIALIZABLE))
                .before(DbProxyOperation.COMMIT, ctx -> ctx.reject("Read-only service: commits are refused."))); var c = open(s)) {
            int[] tx = c.begin(IsolationLevel.READ_UNCOMMITTED.value());
            assertEquals(IsolationLevel.SERIALIZABLE.value(), tx[1]);
            var ex = assertThrows(TestClient.ServiceError.class, () -> c.commit(tx[0]));
            assertEquals("rejected", ex.kind);
        }
    }

    @Test
    void readerHooksSeeTheCommandAndCannotTakeOverFetches() throws Exception {
        var texts = new ConcurrentLinkedQueue<String>();
        try (var s = start(h -> h
                .before(EnumSet.of(DbProxyOperation.FETCH, DbProxyOperation.CLOSE_READER), ctx -> {
                    texts.add(ctx.operation() + ":" + ctx.command().text() + ":" + (ctx.reader() != null));
                    ctx.setHandled(true); // ends the Before chain only
                })); var c = open(s)) {
            TestClient.Rows r = c.reader("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 300) SELECT i FROM n", 0);
            assertEquals(300, r.rows().size());
            assertTrue(texts.stream().anyMatch(t -> t.startsWith("FETCH:WITH RECURSIVE") && t.endsWith(":true")));
            assertTrue(texts.stream().anyMatch(t -> t.startsWith("CLOSE_READER:")));
        }
    }

    @Test
    void executeModeIsVisible() throws Exception {
        var modes = new ConcurrentLinkedQueue<ExecuteMode>();
        try (var s = start(h -> h.before(DbProxyOperation.EXECUTE, ctx -> modes.add(ctx.executeMode()))); var c = open(s)) {
            c.nonQuery("SELECT 1");
            c.scalar("SELECT 1");
            c.reader("SELECT 1", 0);
            assertEquals(List.of(ExecuteMode.NON_QUERY, ExecuteMode.SCALAR, ExecuteMode.READER), List.copyOf(modes));
        }
    }
}
