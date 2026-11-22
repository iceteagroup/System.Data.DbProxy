// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.ConnectionHandle;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.server.DbError;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A MariaDB Connector/J connection with MySqlConnector semantics. */
final class MyConnectionHandle extends ConnectionHandle {
    static final int E_FAIL = -2147467259;
    static final String EXCEPTION_TYPE = "MySqlConnector.MySqlException";
    /** MySqlErrorCode values MySqlException.IsTransient reports. */
    private static final Set<Integer> TRANSIENT = Set.of(1040, 1213, 1205, 1042, 1614);
    static final String OUT_SENTINEL = "\uE001\b\u000B";
    /** Rows Connector/J reads per round: 1, so that an error after some rows surfaces where MySqlConnector raises it. */
    static final int FETCH_SIZE = 1;
    static final int MORE_RESULTS_EXISTS = 8;
    private static final int NO_BACKSLASH_ESCAPES = 512;
    private static final int QUERY_INTERRUPTED = 1317;

    final String dataSource;
    final String serverVersion;
    final int[] version;
    final boolean mariaDb;
    final boolean allowUserVariables;
    final boolean treatTinyAsBoolean;
    final boolean convertZeroDateTime;
    private final Map<String, Optional<Procedure>> procedures = new HashMap<>();

    MyConnectionHandle(Connection c, String dataSource, boolean allowUserVariables, boolean treatTinyAsBoolean, boolean convertZeroDateTime) {
        super(c);
        this.dataSource = dataSource;
        this.allowUserVariables = allowUserVariables;
        this.treatTinyAsBoolean = treatTinyAsBoolean;
        this.convertZeroDateTime = convertZeroDateTime;
        var v = context().getVersion();
        this.mariaDb = v.isMariaDBServer();
        this.version = new int[] {v.getMajorVersion(), v.getMinorVersion(), v.getPatchVersion()};
        // MariaDB servers before 11.0 announce themselves as "5.5.5-<version>" in the handshake; MySqlConnector reports
        // that string unchanged, Connector/J strips the prefix.
        this.serverVersion = (mariaDb && version[0] < 11 ? "5.5.5-" : "") + v.getVersion();
    }

    org.mariadb.jdbc.client.Context context() {
        return ((org.mariadb.jdbc.Connection) connection).getContext();
    }

    org.mariadb.jdbc.client.impl.StandardClient client() {
        return (org.mariadb.jdbc.client.impl.StandardClient) ((org.mariadb.jdbc.Connection) connection).getClient();
    }

    /** The reader whose results the connection is still delivering (MySqlConnection's active reader). */
    MyReader active;

    /** ServerSession.StartQuerying: one command at a time per connection. */
    void checkIdle() throws ProxyException {
        if (active != null) throw ProxyException.invalidOperation("This MySqlConnection is already in use. See https://mysqlconnector.net/conn-reuse");
    }

    @Override
    public String serverVersion() {
        return serverVersion;
    }

    @Override
    public String database() throws Exception {
        String db = connection.getCatalog();
        return db == null ? "" : db;
    }

    @Override
    public String dataSource() {
        return dataSource;
    }

    boolean noBackslashEscapes() {
        return (context().getServerStatus() & NO_BACKSLASH_ESCAPES) != 0;
    }

    int warningCount() {
        return context().getWarning();
    }

    /**
     * Connector/J keeps the "more results" flag of the last EOF when a later statement of a multi-statement batch fails,
     * and would then wait for results that never come; clears it.
     */
    SQLException failed(SQLException ex) {
        var ctx = context();
        int status = ctx.getServerStatus();
        if ((status & MORE_RESULTS_EXISTS) != 0) ctx.setServerStatus(status & ~MORE_RESULTS_EXISTS);
        return ex;
    }

    // ------------------------------------------------------------------ errors

    static DbError mysqlException(int number, String sqlState, String message) {
        var e = new DbError(DbError.KIND_DATABASE, message);
        e.exceptionType = EXCEPTION_TYPE;
        e.errorCode = E_FAIL;
        e.number = number;
        e.sqlState = sqlState;
        e.isTransient = TRANSIENT.contains(number);
        return e;
    }

    private static final Pattern CONN_PREFIX = Pattern.compile("^\\(conn=\\d+\\) ");

    static String serverMessage(SQLException ex) {
        String m = ex.getMessage() == null ? "" : ex.getMessage();
        Matcher matcher = CONN_PREFIX.matcher(m);
        return matcher.find() ? m.substring(matcher.end()) : m;
    }

    static DbError fromSqlException(SQLException ex) {
        return mysqlException(ex.getErrorCode(), ex.getSQLState(), serverMessage(ex));
    }

    @Override
    public ProxyException translate(Throwable t) {
        if (t instanceof ProxyException pe) return pe;
        if (t instanceof SQLException sql) {
            if (sql.getErrorCode() == QUERY_INTERRUPTED) {
                // MySqlConnector: the KILL QUERY it sent for the command timeout or the cancellation token
                if (timedOut) return new ProxyException(mysqlException(-1, null, "The Command Timeout expired before the operation completed."));
                if (cancelByToken) return ProxyException.canceled(serverMessage(sql));
            }
            return new ProxyException(fromSqlException(sql));
        }
        throw new IllegalStateException("Unexpected failure", t);
    }

    // ------------------------------------------------------------------ commands

    @Override
    public void checkNotBusy(ProxyReader open, String openCommandText) throws ProxyException {
        throw ProxyException.invalidOperation("This MySqlConnection is already in use. See https://mysqlconnector.net/conn-reuse");
    }

    @Override
    public void checkTransactionAssociation(boolean commandHasTransaction, boolean sessionHasTransaction) throws ProxyException {
        if (sessionHasTransaction && !commandHasTransaction) {
            throw ProxyException.invalidOperation("The transaction associated with this command is not the connection's active transaction; see "
                    + "https://mysqlconnector.net/trans");
        }
    }

    /** An output parameter of a stored procedure call, with the DbType its value is converted to. */
    record OutParam(ParamSpec param, Integer dbType, boolean guid) {
    }

    @Override
    public ProxyReader execute(CommandSpec command) throws Exception {
        if (command.text == null || command.text.isBlank()) throw ProxyException.invalidOperation("CommandText must be specified");
        if (command.commandType != CommandSpec.TEXT && command.commandType != CommandSpec.STORED_PROCEDURE) {
            throw ProxyException.clr("System.ArgumentException", "CommandType must be Text or StoredProcedure. (Parameter 'value')");
        }
        boolean schemaOnly = command.has(CommandSpec.SCHEMA_ONLY);
        boolean singleRow = command.has(CommandSpec.SINGLE_ROW);
        var sql = new SqlOut();
        List<OutParam> outs = new ArrayList<>();
        ParamSpec returnParam = null;
        if (command.commandType == CommandSpec.STORED_PROCEDURE) {
            returnParam = procedureCall(command, sql, outs);
        } else {
            boolean perQuery = mariaDb && (version[0] > 10 || (version[0] == 10 && (version[1] > 1 || (version[1] == 1 && version[2] >= 2))));
            if (schemaOnly || singleRow) {
                if (perQuery) sql.append("SET STATEMENT sql_select_limit=").append(singleRow ? 1 : 0).append(" FOR ");
                else sql.append("SET sql_select_limit=").append(singleRow ? 1 : 0).append(";\n");
            }
            var options = new MySqlText.Options(allowUserVariables, false, noBackslashEscapes(), schemaOnly || singleRow);
            boolean complete = MySqlText.bind(command.text, command.parameters, options, sql);
            if ((schemaOnly || singleRow) && complete && !perQuery) sql.append("\nSET sql_select_limit=default;");
        }
        Statement statement = connection.createStatement();
        try {
            statement.setEscapeProcessing(false);
            statement.setFetchSize(FETCH_SIZE);
        } catch (SQLException ex) {
            statement.close();
            throw ex;
        }
        var reader = new MyReader(this, command, statement, sql.toBytes(), outs, returnParam);
        reader.start();
        return reader;
    }

    /** SingleCommandPayloadCreator.WriteStoredProcedure. */
    private ParamSpec procedureCall(CommandSpec command, SqlOut sql, List<OutParam> outs) throws Exception {
        String[] name = normalizeName(command.text, database());
        Procedure proc = name == null ? null : procedure(name[0], name[1]);
        List<ParamSpec> params = new ArrayList<>(command.parameters);
        Map<ParamSpec, Procedure.Param> cached = new HashMap<>();
        if (proc != null) {
            var aligned = new ArrayList<ParamSpec>();
            ParamSpec ret = null;
            for (ParamSpec p : params) if (p.direction == ParamSpec.RETURN_VALUE && ret == null) ret = p;
            for (Procedure.Param cp : proc.params) {
                ParamSpec found;
                if (cp.direction == ParamSpec.RETURN_VALUE) {
                    if (ret == null) {
                        throw ProxyException.invalidOperation("Attempt to call stored function `" + name[0] + "`.`" + name[1]
                                + "` without specifying a return parameter");
                    }
                    found = ret;
                } else {
                    found = null;
                    String key = MySqlText.key(MySqlText.normalize(cp.name));
                    for (ParamSpec p : params) {
                        if (MySqlText.key(MySqlText.normalize(p.name)).equals(key)) {
                            found = p;
                            break;
                        }
                    }
                    if (found == null) throw ProxyException.clr("System.ArgumentException", "Parameter '" + cp.name + "' not found in the collection.");
                }
                aligned.add(found);
                cached.put(found, cp);
            }
            params = aligned;
        }
        ParamSpec returnParam = null;
        var inParams = new ArrayList<ParamSpec>();
        var args = new ArrayList<String>();
        var outNames = new ArrayList<String>();
        var setInOut = new StringBuilder();
        for (int i = 0; i < params.size(); i++) {
            ParamSpec p = params.get(i);
            Procedure.Param cp = cached.get(p);
            int direction = p.direction == ParamSpec.INPUT && cp != null ? cp.direction : p.direction;
            String inName = "@inParam" + i;
            String outName = "@outParam" + i;
            switch (direction) {
                case ParamSpec.INPUT, ParamSpec.INPUT_OUTPUT -> {
                    inParams.add(renamed(p, inName));
                    if (direction == ParamSpec.INPUT_OUTPUT) {
                        setInOut.append("SET ").append(outName).append('=').append(inName).append("; ");
                        addOut(p, cp, outName, args, outNames, outs);
                    } else {
                        args.add(inName);
                    }
                }
                case ParamSpec.OUTPUT -> addOut(p, cp, outName, args, outNames, outs);
                case ParamSpec.RETURN_VALUE -> returnParam = p;
                default -> {
                }
            }
        }
        String text = command.text + "(" + String.join(", ", args) + ");";
        if (returnParam == null) {
            text = setInOut + "CALL " + text;
            if (!outs.isEmpty() && !command.has(CommandSpec.SCHEMA_ONLY)) {
                text += "SELECT '" + OUT_SENTINEL + "' AS '" + OUT_SENTINEL + "', " + String.join(", ", outNames);
            }
        } else {
            text = "SELECT " + text;
            outs.clear();
        }
        var options = new MySqlText.Options(true, true, noBackslashEscapes(), false);
        MySqlText.bind(text, inParams, options, sql);
        return returnParam;
    }

    private static void addOut(ParamSpec p, Procedure.Param cp, String outName, List<String> args, List<String> outNames, List<OutParam> outs) {
        args.add(outName);
        Integer dbType = p.dbType;
        boolean guid = dbType != null && dbType == ParamSpec.DB_GUID;
        int size = p.size;
        if (dbType == null && cp != null) {
            dbType = cp.dbType;
            guid = cp.mySqlDbType == MyTypes.GUID;
            if (guid) size = cp.length;
        } else if (guid && cp != null) {
            size = cp.length;
        }
        if (guid && size == 16) outNames.add("CAST(" + outName + " AS BINARY(16))");
        else if (guid && size == 32) outNames.add("CAST(" + outName + " AS CHAR(32))");
        else if (guid && size == 36) outNames.add("CAST(" + outName + " AS CHAR(36))");
        else outNames.add(outName);
        outs.add(new OutParam(p, dbType, guid));
    }

    /** A parameter under the name the generated CALL uses (@inParamN). */
    private static ParamSpec renamed(ParamSpec p, String name) {
        var s = new com.iceteagroup.dbproxy.wire.WireStruct();
        s.add(com.iceteagroup.dbproxy.wire.F.PARAM_NAME, name);
        if (p.hasValue) s.add(com.iceteagroup.dbproxy.wire.F.PARAM_VALUE, p.value);
        return new ParamSpec(p.index, s);
    }

    private static final Pattern PROC_NAME = Pattern.compile("^\\s*(?:`((?:[^`]|``)+)`|([^\\.`]+))\\s*(?:\\.\\s*(?:`((?:[^`]|``)+)`|([^\\.`]+))\\s*)?$");

    /** NormalizedSchema: {schema, component}, or null when the name cannot be split. */
    static String[] normalizeName(String name, String defaultSchema) throws ProxyException {
        Matcher m = PROC_NAME.matcher(name);
        if (!m.matches()) throw ProxyException.clr("System.ArgumentException", "Could not determine function/procedure name (Parameter 'name')");
        String component = null;
        String schema = null;
        if (m.group(3) != null) component = m.group(3).replace("``", "`").trim();
        else if (m.group(4) != null) component = m.group(4).trim();
        String first = m.group(1) != null ? m.group(1).replace("``", "`").trim() : m.group(2) != null ? m.group(2).trim() : "";
        if (component == null) component = first.trim();
        else schema = first.trim();
        if (schema == null) schema = defaultSchema;
        if (schema == null || schema.isEmpty()) return null;
        return new String[] {schema, component};
    }

    /** CachedProcedure: the parameters of a stored procedure or function as the server declares them. */
    static final class Procedure {
        record Param(int position, int direction, String name, int mySqlDbType, Integer dbType, int length) {
        }

        final List<Param> params = new ArrayList<>();
    }

    private Procedure procedure(String schema, String component) throws Exception {
        String key = "`" + schema + "`.`" + component + "`";
        Optional<Procedure> cached = procedures.get(key);
        if (cached != null) return cached.orElse(null);
        Procedure result = null;
        var sql = new StringBuilder("SELECT COUNT(*) FROM information_schema.routines WHERE ROUTINE_SCHEMA = ");
        MySqlText.appendString(sql, schema, noBackslashEscapes());
        sql.append(" AND ROUTINE_NAME = ");
        MySqlText.appendString(sql, component, noBackslashEscapes());
        long count = 0;
        for (Object[] row : query(sql.toString())) count = ((Number) numeric(row[0])).longValue();
        if (count > 0) {
            result = new Procedure();
            var q = new StringBuilder("SELECT ORDINAL_POSITION, PARAMETER_MODE, PARAMETER_NAME, DTD_IDENTIFIER FROM information_schema.parameters "
                    + "WHERE SPECIFIC_SCHEMA = ");
            MySqlText.appendString(q, schema, noBackslashEscapes());
            q.append(" AND SPECIFIC_NAME = ");
            MySqlText.appendString(q, component, noBackslashEscapes());
            q.append(" ORDER BY ORDINAL_POSITION");
            for (Object[] row : query(q.toString())) {
                int position = ((Number) numeric(row[0])).intValue();
                String mode = row[1] instanceof String s ? s : null;
                String pname = row[2] instanceof String s ? s : "";
                String dtd = MyValues.bytesToText(row[3]);
                int[] parsed = parseDataType(dtd);
                int direction = position == 0 ? ParamSpec.RETURN_VALUE
                        : "inout".equalsIgnoreCase(mode) ? ParamSpec.INPUT_OUTPUT : "out".equalsIgnoreCase(mode) ? ParamSpec.OUTPUT : ParamSpec.INPUT;
                result.params.add(new Procedure.Param(position, direction, pname, parsed[0], dbTypeOf(parsed[0]), parsed[1]));
            }
        }
        procedures.put(key, Optional.ofNullable(result));
        return result;
    }

    private static Object numeric(Object o) {
        if (o instanceof Number) return o;
        if (o instanceof com.iceteagroup.dbproxy.wire.WireValues.UInt64 u) return u.bits();
        if (o instanceof com.iceteagroup.dbproxy.wire.WireValues.UInt32 u) return u.value();
        return 0;
    }

    private static final Map<String, String> TYPE_SYNONYMS = Map.ofEntries(Map.entry("BOOL", "TINYINT"), Map.entry("BOOLEAN", "TINYINT"),
            Map.entry("INTEGER", "INT"), Map.entry("NUMERIC", "DECIMAL"), Map.entry("FIXED", "DECIMAL"), Map.entry("REAL", "DOUBLE"),
            Map.entry("DOUBLE PRECISION", "DOUBLE"), Map.entry("NVARCHAR", "VARCHAR"), Map.entry("CHARACTER VARYING", "VARCHAR"),
            Map.entry("NATIONAL VARCHAR", "VARCHAR"), Map.entry("NCHAR", "CHAR"), Map.entry("CHARACTER", "CHAR"), Map.entry("NATIONAL CHAR", "CHAR"),
            Map.entry("CHAR BYTE", "BINARY"));

    /** CachedProcedure.ParseDataType and TypeMapper.GetMySqlDbType: {MySqlDbType, length}. */
    static int[] parseDataType(String sql) {
        String s = sql.replaceAll("(?i) (CHARSET|CHARACTER SET) [A-Za-z0-9_]+", "").replaceAll("(?i) (COLLATE) [A-Za-z0-9_]+", "")
                .replaceAll("(?i)(ENUM|SET)\\s*\\([^)]+\\)", "$1");
        int length = 0;
        Matcher m = Pattern.compile("\\s*\\(\\s*([0-9]+)\\s*(?:,\\s*[0-9]+\\s*)?\\)").matcher(s);
        if (m.find()) {
            length = Integer.parseInt(m.group(1));
            s = m.replaceAll("");
        }
        String[] list = s.trim().split(" ");
        String type = null;
        if (list.length >= 2) type = TYPE_SYNONYMS.get((list[0] + " " + list[1]).toUpperCase(Locale.ROOT));
        if (type == null) {
            type = TYPE_SYNONYMS.get(list[0].toUpperCase(Locale.ROOT));
            if (type != null && list[0].toUpperCase(Locale.ROOT).startsWith("BOOL")) length = 1;
        }
        boolean unsigned = false;
        for (String x : list) if (x.equalsIgnoreCase("UNSIGNED")) unsigned = true;
        if (type == null) type = list[0];
        return new int[] {mySqlDbType(type.toUpperCase(Locale.ROOT), unsigned, length), length};
    }

    /** TypeMapper.GetColumnTypeMetadata(name, unsigned, length, Char36) with its fallbacks. */
    static int mySqlDbType(String name, boolean unsigned, int length) {
        MyTypes.Meta found = find(name, unsigned, length, "Char36");
        if (found == null) found = find(name, unsigned, length, null);
        if (found == null && length != 0) found = find(name, unsigned, 0, null);
        return found == null ? MyTypes.VARCHAR : found.dbType();
    }

    private static MyTypes.Meta find(String name, boolean unsigned, int length, String guid) {
        for (MyTypes.Meta m : MyTypes.METADATA) {
            String mg = m.guidFormat() == null ? null : m.guidFormat().equals("Binary16") ? "Binary16" : m.guidFormat();
            if (m.dataTypeName().equals(name) && m.unsigned() == unsigned && m.length() == length && java.util.Objects.equals(mg, guid)) return m;
        }
        return null;
    }

    /** TypeMapper.GetDbTypeForMySqlDbType. */
    static Integer dbTypeOf(int mySqlDbType) {
        return switch (mySqlDbType) {
            case MyTypes.BOOL -> ParamSpec.DB_BOOLEAN;
            case MyTypes.BYTE -> ParamSpec.DB_SBYTE;
            case MyTypes.UBYTE -> ParamSpec.DB_BYTE;
            case MyTypes.INT16 -> ParamSpec.DB_INT16;
            case MyTypes.UINT16 -> ParamSpec.DB_UINT16;
            case MyTypes.INT32, MyTypes.INT24, MyTypes.YEAR -> ParamSpec.DB_INT32;
            case MyTypes.UINT32, MyTypes.UINT24 -> ParamSpec.DB_UINT32;
            case MyTypes.INT64 -> ParamSpec.DB_INT64;
            case MyTypes.UINT64, MyTypes.BIT -> ParamSpec.DB_UINT64;
            case MyTypes.NEWDECIMAL, MyTypes.DECIMAL -> ParamSpec.DB_DECIMAL;
            case MyTypes.DOUBLE -> ParamSpec.DB_DOUBLE;
            case MyTypes.FLOAT -> ParamSpec.DB_SINGLE;
            case MyTypes.STRING -> ParamSpec.DB_STRING_FIXED_LENGTH;
            case MyTypes.BLOB, MyTypes.BINARY, MyTypes.VARBINARY, MyTypes.TINYBLOB, MyTypes.MEDIUMBLOB, MyTypes.LONGBLOB, MyTypes.GEOMETRY -> ParamSpec.DB_BINARY;
            case MyTypes.DATETIME, MyTypes.TIMESTAMP -> ParamSpec.DB_DATETIME;
            case MyTypes.DATE, MyTypes.NEWDATE -> ParamSpec.DB_DATE;
            case MyTypes.TIME -> ParamSpec.DB_TIME;
            case MyTypes.GUID -> ParamSpec.DB_GUID;
            case MyTypes.NULL, MyTypes.VECTOR -> ParamSpec.DB_OBJECT;
            default -> ParamSpec.DB_STRING;
        };
    }

    // ------------------------------------------------------------------ internal queries

    /** Runs an internal query and returns its rows as MySqlConnector's GetValues would. */
    List<Object[]> query(String sql) throws SQLException, ProxyException {
        checkIdle();
        var rows = new ArrayList<Object[]>();
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            ResultSet rs;
            try {
                rs = s.executeQuery(sql);
            } catch (SQLException ex) {
                throw failed(ex);
            }
            List<MyColumn> columns;
            try {
                columns = MyColumn.of(rs, treatTinyAsBoolean);
            } catch (ReflectiveOperationException ex) {
                throw new SQLException(ex);
            }
            try {
                while (rs.next()) {
                    byte[] data = MyColumn.rowData(rs);
                    int[] spans = MyValues.split(data, columns.size());
                    var row = new Object[columns.size()];
                    for (int i = 0; i < row.length; i++) row[i] = MyValues.value(data, spans, i, columns.get(i), treatTinyAsBoolean, convertZeroDateTime);
                    rows.add(row);
                }
            } catch (ReflectiveOperationException ex) {
                throw new SQLException(ex);
            } catch (SQLException ex) {
                throw failed(ex);
            }
        }
        return rows;
    }

    List<MyColumn> queryColumns(String sql) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            try (ResultSet rs = s.executeQuery(sql)) {
                return MyColumn.of(rs, treatTinyAsBoolean);
            } catch (ReflectiveOperationException ex) {
                throw new SQLException(ex);
            }
        }
    }

    /** Runs a statement without results (transactions, savepoints). */
    void exec(String sql) throws SQLException, ProxyException {
        checkIdle();
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            try {
                s.execute(sql);
            } catch (SQLException ex) {
                throw failed(ex);
            }
        }
    }

    /** MySqlConnection.FinishQuerying: when the last result reported warnings, SHOW WARNINGS raises InfoMessage. */
    void finishQuerying(boolean hasWarnings) {
        if (!hasWarnings) return;
        try {
            for (Object[] row : query("SHOW WARNINGS;")) {
                var d = new DbError(DbError.KIND_NOTICE, row[2] instanceof String s ? s : MyValues.bytesToText(row[2]));
                Object code = numeric(row[1]);
                d.number = ((Number) code).intValue();
                addNotice(d);
            }
        } catch (SQLException | ProxyException ignored) {
            // the command itself succeeded; its warnings are lost
        }
    }

    // ------------------------------------------------------------------ transactions

    @Override
    public TxInfo begin(int isolationLevel) throws Exception {
        String level = switch (isolationLevel) {
            case 256 -> "read uncommitted";
            case 4096 -> "read committed";
            case 1048576 -> "serializable";
            case 65536, 16777216, -1 -> "repeatable read";
            default -> throw ProxyException.clr("System.NotSupportedException", "IsolationLevel." + isolationLevelName(isolationLevel) + " is not supported.");
        };
        exec("set session transaction isolation level " + level + ";");
        exec(isolationLevel == 16777216 ? "start transaction with consistent snapshot" : "start transaction");
        return new TxInfo(isolationLevel, true);
    }

    private static String isolationLevelName(int level) {
        return switch (level) {
            case 16 -> "Chaos";
            default -> Integer.toString(level);
        };
    }

    @Override
    public void commit() throws Exception {
        exec("commit");
    }

    @Override
    public void rollback() throws Exception {
        exec("rollback");
    }

    @Override
    public void rollbackTo(String savepoint) throws Exception {
        exec("rollback to savepoint " + MySqlText.quoteIdentifier(savepoint));
    }

    @Override
    public void save(String savepoint) throws Exception {
        exec("savepoint " + MySqlText.quoteIdentifier(savepoint));
    }

    @Override
    public void release(String savepoint) throws Exception {
        exec("release savepoint " + MySqlText.quoteIdentifier(savepoint));
    }

    @Override
    public String changeDatabase(String database) throws Exception {
        checkIdle();
        if (database == null || database.isBlank()) throw ProxyException.clr("System.ArgumentException", "Database name is not valid. (Parameter 'databaseName')");
        try {
            connection.setCatalog(database);
        } catch (SQLException ex) {
            throw failed(ex);
        }
        return database;
    }

    @Override
    public WireTable getSchema(String collection, List<String> restrictions) throws Exception {
        return MySchema.getSchema(this, collection, restrictions);
    }
}
