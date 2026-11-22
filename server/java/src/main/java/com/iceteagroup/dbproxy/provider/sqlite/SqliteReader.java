// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlite;

import com.iceteagroup.dbproxy.provider.ColumnInfo;
import com.iceteagroup.dbproxy.provider.CommandSpec;
import com.iceteagroup.dbproxy.provider.FieldInfo;
import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.provider.ProxyReader;
import com.iceteagroup.dbproxy.provider.SchemaColumns;
import com.iceteagroup.dbproxy.provider.sqlite.SqliteConnectionHandle.SqliteFailure;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTable;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.ArrayValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.Int8;
import com.iceteagroup.dbproxy.wire.WireValues.TimeOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.TypeRef;
import com.iceteagroup.dbproxy.wire.WireValues.UInt16;
import com.iceteagroup.dbproxy.wire.WireValues.UInt32;
import com.iceteagroup.dbproxy.wire.WireValues.UInt64;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import com.iceteagroup.dbproxy.wire.WireWriter;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.sqlite.core.SafeStmtPtr;

/**
 * The reader of Microsoft.Data.Sqlite: statements are prepared and run one at a time; statements without columns
 * run to completion and add their changes to RecordsAffected; the first step of each result happens when the result
 * starts (HasRows); Close runs the remaining statements.
 */
final class SqliteReader implements ProxyReader {
    private static final int T_INTEGER = 1;
    private static final int T_REAL = 2;
    private static final int T_TEXT = 3;
    private static final int T_BLOB = 4;

    private final SqliteConnectionHandle conn;
    private final SqliteNative nat;
    private final CommandSpec command;
    private final List<String> statements;
    private int nextStatement;
    private int recordsAffected = -1;

    private SafeStmtPtr stmt;
    private String stmtText;
    private List<FieldInfo> fields = List.of();
    private boolean hasRows;
    private boolean pendingRow;
    private boolean done;
    private boolean closed;

    SqliteReader(SqliteConnectionHandle conn, CommandSpec command) {
        this.conn = conn;
        this.nat = conn.nat;
        this.command = command;
        this.statements = SqliteSql.split(command.text);
    }

    /** ExecuteReader: runs statements up to the first one with columns. */
    void start() throws Exception {
        try {
            advance();
        } catch (Exception ex) {
            closeQuietly();
            throw ex;
        }
    }

    private void addChanges(long changes) {
        if (recordsAffected == -1) recordsAffected = (int) changes;
        else recordsAffected += (int) changes;
    }

    /** Moves to the next statement that has columns; false when none remains. */
    private boolean advance() throws Exception {
        finishCurrent();
        while (nextStatement < statements.size()) {
            String text = statements.get(nextStatement++);
            SafeStmtPtr s;
            try {
                s = nat.prepare(text);
            } catch (SQLException ex) {
                throw conn.failure(ex);
            }
            if (s == null) continue;
            try {
                bind(s, text);
                int rc = nat.step(s);
                if (rc != SqliteNative.SQLITE_ROW && rc != SqliteNative.SQLITE_DONE) throw stepFailure(rc);
                if (nat.columnCount(s) != 0) {
                    stmt = s;
                    stmtText = text;
                    hasRows = rc == SqliteNative.SQLITE_ROW;
                    pendingRow = hasRows;
                    done = !hasRows;
                    fields = describe(s);
                    if (done) onDone();
                    return true;
                }
                while (rc == SqliteNative.SQLITE_ROW) rc = nat.step(s);
                if (rc != SqliteNative.SQLITE_DONE) throw stepFailure(rc);
                addChanges(nat.changes());
            } finally {
                if (stmt != s) nat.close(s);
            }
        }
        fields = List.of();
        hasRows = false;
        return false;
    }

    private SqliteFailure stepFailure(int rc) {
        return new SqliteFailure(rc, nat.errmsg());
    }

    /** A completed statement with columns that changes data (INSERT ... RETURNING) adds its changes. */
    private void onDone() throws SQLException {
        String kw = SqliteSql.firstKeyword(stmtText);
        if (kw.equals("INSERT") || kw.equals("UPDATE") || kw.equals("DELETE") || kw.equals("REPLACE")) addChanges(nat.changes());
    }

    private void finishCurrent() {
        if (stmt != null) {
            nat.close(stmt);
            stmt = null;
        }
    }

    // ------------------------------------------------------------------ parameters (SqliteParameter.Bind)

    private void bind(SafeStmtPtr s, String text) throws Exception {
        List<String> names = SqliteSql.parameterNames(text);
        int expected = nat.bindParameterCount(s);
        int bound = 0;
        for (ParamSpec p : command.parameters) {
            if (p.name.isEmpty()) throw ProxyException.invalidOperation("ParameterName must be set.");
            int index = names.indexOf(p.name) + 1;
            if (index == 0) index = findPrefixed(names, p.name);
            if (index == 0) continue;
            if (!p.hasValue) throw ProxyException.invalidOperation("Value must be set.");
            bindValue(s, index, p);
            bound++;
        }
        if (expected != bound) {
            var missing = new ArrayList<String>();
            for (int i = 0; i < expected; i++) {
                String n = i < names.size() ? names.get(i) : null;
                boolean has = false;
                for (ParamSpec p : command.parameters) if (p.name.equals(n)) has = true;
                if (!has) missing.add(n == null ? "" : n);
            }
            throw ProxyException.invalidOperation("Must add values for the following parameters: " + String.join(", ", missing));
        }
    }

    private static int findPrefixed(List<String> names, String name) throws ProxyException {
        int index = 0;
        for (char prefix : new char[] {'@', '$', ':'}) {
            if (name.charAt(0) == prefix) return 0;
            int next = names.indexOf(prefix + name) + 1;
            if (next == 0) continue;
            if (index != 0) {
                throw ProxyException.invalidOperation("Cannot bind the value for parameter '" + name + "' because multiple matching parameters were "
                        + "found in the command text. Specify the parameter name with the symbol prefix, e.g. '@" + name + "'.");
            }
            index = next;
        }
        return index;
    }

    /** SqliteType implied by an explicit DbType (null = inferred from the value). */
    private static Integer sqliteType(ParamSpec p) {
        if (p.dbType == null) return null;
        return switch (p.dbType) {
            case ParamSpec.DB_BINARY -> T_BLOB;
            case ParamSpec.DB_BOOLEAN, ParamSpec.DB_BYTE, ParamSpec.DB_INT16, ParamSpec.DB_INT32, ParamSpec.DB_INT64, ParamSpec.DB_SBYTE,
                    ParamSpec.DB_UINT16, ParamSpec.DB_UINT32, ParamSpec.DB_UINT64 -> T_INTEGER;
            case ParamSpec.DB_DOUBLE, ParamSpec.DB_SINGLE -> T_REAL;
            case ParamSpec.DB_OBJECT -> null;
            default -> T_TEXT;
        };
    }

    private void bindValue(SafeStmtPtr s, int index, ParamSpec p) throws Exception {
        Object v = p.value;
        Integer type = sqliteType(p);
        boolean real = type != null && type == T_REAL;
        int rc;
        switch (v) {
            case DbNull n -> rc = nat.bindNull(s, index);
            case Boolean b -> rc = nat.bindLong(s, index, b ? 1 : 0);
            case UInt8 b -> rc = nat.bindLong(s, index, b.value());
            case Int8 b -> rc = nat.bindLong(s, index, b.value());
            case Short x -> rc = nat.bindLong(s, index, x);
            case UInt16 x -> rc = nat.bindLong(s, index, x.value());
            case Integer x -> rc = nat.bindLong(s, index, x);
            case UInt32 x -> rc = nat.bindLong(s, index, x.value());
            case Long x -> rc = nat.bindLong(s, index, x);
            case UInt64 x -> rc = nat.bindLong(s, index, x.bits());
            case Float x -> rc = nat.bindDouble(s, index, x);
            case Double x -> rc = nat.bindDouble(s, index, x);
            case Character c -> rc = type != null && type == T_INTEGER ? nat.bindLong(s, index, c) : nat.bindText(s, index, truncate(String.valueOf(c), p.size));
            case String str -> rc = nat.bindText(s, index, truncate(str, p.size));
            case byte[] bytes -> rc = nat.bindBlob(s, index, truncate(bytes, p.size));
            case BigDecimal d -> rc = real ? nat.bindDouble(s, index, d.doubleValue()) : nat.bindText(s, index, truncate(decimalText(d), p.size));
            case UUID g -> rc = type != null && type == T_BLOB ? nat.bindBlob(s, index, dotNetGuidBytes(g))
                    : nat.bindText(s, index, truncate(g.toString().toUpperCase(Locale.ROOT), p.size));
            case DateTimeValue dt -> {
                LocalDateTime t = clockTime(dt);
                rc = real ? nat.bindDouble(s, index, julian(t)) : nat.bindText(s, index, truncate(dateTimeText(t), p.size));
            }
            case DateTimeOffsetValue dto -> {
                LocalDateTime t = dto.localDateTime();
                rc = real ? nat.bindDouble(s, index, julian(WireValues.localDateTimeOf(dto.ticks() - dto.offsetMinutes() * 600_000_000L)))
                        : nat.bindText(s, index, truncate(dateTimeText(t) + offsetText(dto.offsetMinutes()), p.size));
            }
            case DateOnlyValue d -> rc = real ? nat.bindDouble(s, index, julian(d.toLocalDate().atStartOfDay()))
                    : nat.bindText(s, index, truncate(d.toLocalDate().toString(), p.size));
            case TimeOnlyValue t -> rc = real ? nat.bindDouble(s, index, t.ticks() / (double) WireValues.TICKS_PER_DAY)
                    : nat.bindText(s, index, truncate(timeOnlyText(t.ticks()), p.size));
            case TimeSpanValue ts -> rc = real ? nat.bindDouble(s, index, ts.ticks() / (double) WireValues.TICKS_PER_DAY)
                    : nat.bindText(s, index, truncate(timeSpanText(ts.ticks()), p.size));
            case ArrayValue a -> throw ProxyException.invalidOperation("No mapping exists from object type " + arrayTypeName(a)
                    + " to a known managed provider native type.");
            default -> throw ProxyException.invalidOperation("No mapping exists from object type " + v.getClass().getSimpleName()
                    + " to a known managed provider native type.");
        }
        if (rc != SqliteNative.SQLITE_OK) throw new SqliteFailure(rc, nat.errmsg());
    }

    static String arrayTypeName(ArrayValue a) {
        String e = com.iceteagroup.dbproxy.wire.WireTag.clrName(a.elementTag());
        return (e == null ? "System.Object" : e) + "[]";
    }

    private static String truncate(String s, int size) {
        return size > 0 && s.length() > size ? s.substring(0, size) : s;
    }

    private static byte[] truncate(byte[] b, int size) {
        return size > 0 && b.length > size ? java.util.Arrays.copyOf(b, size) : b;
    }

    /** decimal.ToString("0.0###########################"). */
    static String decimalText(BigDecimal d) {
        BigDecimal v = d.setScale(Math.min(Math.max(d.scale(), 1), 28), java.math.RoundingMode.HALF_UP).stripTrailingZeros();
        String s = v.toPlainString();
        if (!s.contains(".")) s = s + ".0";
        return s;
    }

    /** Guid.ToByteArray(): the first three groups little-endian. */
    static byte[] dotNetGuidBytes(UUID g) {
        byte[] b = new byte[16];
        long msb = g.getMostSignificantBits();
        long lsb = g.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) b[i] = (byte) (msb >>> (56 - 8 * i));
        for (int i = 0; i < 8; i++) b[8 + i] = (byte) (lsb >>> (56 - 8 * i));
        byte[] r = b.clone();
        r[0] = b[3];
        r[1] = b[2];
        r[2] = b[1];
        r[3] = b[0];
        r[4] = b[5];
        r[5] = b[4];
        r[6] = b[7];
        r[7] = b[6];
        return r;
    }

    /** The clock value a DateTime parameter has (Local: the server's local time, a documented deviation). */
    static LocalDateTime clockTime(DateTimeValue dt) {
        if (dt.kind() == DateTimeValue.LOCAL) {
            return LocalDateTime.ofInstant(WireValues.instantOf(dt.ticks()), ZoneId.systemDefault());
        }
        return dt.toLocalDateTime();
    }

    /** Seven-digit fraction with trailing zeros removed (.NET "FFFFFFF"), "" when zero. */
    static String fractionF(long ticksOfSecond) {
        if (ticksOfSecond == 0) return "";
        String f = String.format("%07d", ticksOfSecond);
        int end = f.length();
        while (end > 0 && f.charAt(end - 1) == '0') end--;
        return "." + f.substring(0, end);
    }

    /** "yyyy-MM-dd HH:mm:ss.FFFFFFF". */
    static String dateTimeText(LocalDateTime t) {
        long ticks = WireValues.ticksOf(t);
        return String.format("%04d-%02d-%02d %02d:%02d:%02d", t.getYear(), t.getMonthValue(), t.getDayOfMonth(), t.getHour(), t.getMinute(),
                t.getSecond()) + fractionF(Math.floorMod(ticks, WireValues.TICKS_PER_SECOND));
    }

    static String offsetText(int minutes) {
        int a = Math.abs(minutes);
        return (minutes < 0 ? "-" : "+") + String.format("%02d:%02d", a / 60, a % 60);
    }

    /** TimeOnly "HH:mm:ss.FFFFFFF". */
    static String timeOnlyText(long ticks) {
        long s = ticks / WireValues.TICKS_PER_SECOND;
        return String.format("%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60) + fractionF(ticks % WireValues.TICKS_PER_SECOND);
    }

    /** TimeSpan.ToString("c"): [-][d.]hh:mm:ss[.fffffff]. */
    static String timeSpanText(long ticks) {
        var sb = new StringBuilder();
        java.math.BigInteger big = java.math.BigInteger.valueOf(ticks).abs();
        long t = big.min(java.math.BigInteger.valueOf(Long.MAX_VALUE)).longValue();
        if (ticks < 0) sb.append('-');
        long days = t / WireValues.TICKS_PER_DAY;
        long rest = t % WireValues.TICKS_PER_DAY;
        if (days != 0) sb.append(days).append('.');
        long s = rest / WireValues.TICKS_PER_SECOND;
        sb.append(String.format("%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60));
        long frac = rest % WireValues.TICKS_PER_SECOND;
        if (frac != 0) sb.append(String.format(".%07d", frac));
        return sb.toString();
    }

    /** DateTime.ToOADate() + 2415018.5. */
    static double julian(LocalDateTime t) {
        long ticks = WireValues.ticksOf(t);
        long oaEpoch = WireValues.ticksOf(LocalDateTime.of(1899, 12, 30, 0, 0));
        double days = (ticks - oaEpoch) / (double) WireValues.TICKS_PER_DAY;
        return days + 2415018.5;
    }

    // ------------------------------------------------------------------ fields and values

    static String storageName(int type) {
        return switch (type) {
            case SqliteNative.SQLITE_INTEGER -> "INTEGER";
            case SqliteNative.SQLITE_FLOAT -> "REAL";
            case SqliteNative.SQLITE_TEXT -> "TEXT";
            default -> "BLOB";
        };
    }

    static String clrOfStorage(int type) {
        return switch (type) {
            case SqliteNative.SQLITE_INTEGER -> "System.Int64";
            case SqliteNative.SQLITE_FLOAT -> "System.Double";
            case SqliteNative.SQLITE_TEXT -> "System.String";
            default -> "System.Byte[]";
        };
    }

    /** Sqlite3AffinityType of Microsoft.Data.Sqlite. */
    static int affinity(String dataTypeName) {
        if (dataTypeName == null) return SqliteNative.SQLITE_TEXT;
        String t = dataTypeName.toUpperCase(Locale.ROOT);
        if (t.contains("INT")) return SqliteNative.SQLITE_INTEGER;
        if (t.contains("CHAR") || t.contains("CLOB") || t.contains("TEXT")) return SqliteNative.SQLITE_TEXT;
        if (t.contains("BLOB")) return SqliteNative.SQLITE_BLOB;
        if (t.contains("REAL") || t.contains("FLOA") || t.contains("DOUB")) return SqliteNative.SQLITE_FLOAT;
        return SqliteNative.SQLITE_TEXT;
    }

    private List<FieldInfo> describe(SafeStmtPtr s) throws SQLException {
        int n = nat.columnCount(s);
        var list = new ArrayList<FieldInfo>(n);
        for (int i = 0; i < n; i++) {
            String name = nat.columnName(s, i);
            String decl = nat.columnDecltype(s, i);
            int type = nat.columnType(s, i);
            String dtn;
            if (decl != null && !decl.isEmpty()) {
                int p = decl.indexOf('(');
                dtn = p < 0 ? decl : decl.substring(0, p);
            } else {
                dtn = storageName(type);
            }
            String fieldType = type != SqliteNative.SQLITE_NULL ? clrOfStorage(type) : clrOfStorage(affinity(dtn));
            var f = new FieldInfo(name == null ? "" : name, dtn, fieldType, true, null);
            f.dataTypeFromValue = decl == null || decl.isEmpty();
            list.add(f);
        }
        return list;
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
        if (stmt == null || done) return false;
        if (pendingRow) {
            pendingRow = false;
            return true;
        }
        int rc = nat.step(stmt);
        if (rc == SqliteNative.SQLITE_ROW) return true;
        if (rc == SqliteNative.SQLITE_DONE) {
            done = true;
            onDone();
            return false;
        }
        done = true;
        throw stepFailure(rc);
    }

    @Override
    public void writeCell(WireWriter w, int ordinal) {
        try {
            switch (nat.columnType(stmt, ordinal)) {
                case SqliteNative.SQLITE_INTEGER -> w.writeInt64(nat.columnLong(stmt, ordinal));
                case SqliteNative.SQLITE_FLOAT -> w.writeDouble(nat.columnDouble(stmt, ordinal));
                case SqliteNative.SQLITE_TEXT -> {
                    String t = nat.columnText(stmt, ordinal);
                    w.writeString(t == null ? "" : t);
                }
                case SqliteNative.SQLITE_BLOB -> {
                    byte[] b = nat.columnBlob(stmt, ordinal);
                    w.writeBinary(b == null ? new byte[0] : b);
                }
                default -> w.writeNull();
            }
        } catch (SQLException ex) {
            w.writeValueError(WireValues.VE_INVALID_OPERATION, ex.getMessage());
        }
    }

    @Override
    public boolean nextResult() throws Exception {
        if (closed) return false;
        return advance();
    }

    @Override
    public int recordsAffected() {
        return recordsAffected;
    }

    @Override
    public void close() throws Exception {
        if (closed) return;
        try {
            while (advance()) {
                // Microsoft.Data.Sqlite runs the remaining statements when the reader is closed
            }
        } finally {
            closed = true;
            finishCurrent();
        }
    }

    private void closeQuietly() {
        closed = true;
        finishCurrent();
    }

    // ------------------------------------------------------------------ schema (SqliteDataReader.GetSchemaTable)

    @Override
    public WireTable schemaTable() throws Exception {
        var t = new WireTable("SchemaTable");
        t.column("ColumnName", "System.String").column("ColumnOrdinal", "System.Int32").column("ColumnSize", "System.Int32")
                .column("NumericPrecision", "System.Int16").column("NumericScale", "System.Int16").column("IsUnique", "System.Boolean")
                .column("IsKey", "System.Boolean").column("BaseServerName", "System.String").column("BaseCatalogName", "System.String")
                .column("BaseColumnName", "System.String").column("BaseSchemaName", "System.String").column("BaseTableName", "System.String")
                .column("DataType", "System.Type").column("DataTypeName", "System.String").column("AllowDBNull", "System.Boolean")
                .column("IsAliased", "System.Boolean").column("IsExpression", "System.Boolean").column("IsAutoIncrement", "System.Boolean")
                .column("IsLong", "System.Boolean");
        if (stmt == null) return t;
        Map<Integer, String> origins = origins();
        boolean[][] meta = nat.columnMetadata(stmt);
        for (int i = 0; i < fields.size(); i++) {
            FieldInfo f = fields.get(i);
            Object[] row = t.newRow();
            String table = nat.columnTableName(stmt, i);
            String origin = table == null ? null : origins.getOrDefault(i, f.name);
            t.set(row, "ColumnName", f.name);
            t.set(row, "ColumnOrdinal", i);
            t.set(row, "ColumnSize", -1);
            t.set(row, "BaseServerName", conn.dataSource);
            t.set(row, "BaseCatalogName", table == null ? null : catalogOf(table));
            t.set(row, "BaseColumnName", origin);
            t.set(row, "BaseTableName", table);
            t.set(row, "DataType", new TypeRef(f.fieldType));
            t.set(row, "DataTypeName", f.dataTypeName);
            t.set(row, "IsAliased", origin == null || !origin.equals(f.name));
            t.set(row, "IsExpression", origin == null);
            if (table != null && origin != null) {
                t.set(row, "IsUnique", scalarLong(uniqueSql(table, f.name)) != 0);
                String type = scalarText(typeofSql(table, f.name));
                t.set(row, "DataType", new TypeRef(type != null ? clrOfTypeof(type) : clrOfStorage(affinity(f.dataTypeName))));
                boolean[] m = meta != null && i < meta.length ? meta[i] : new boolean[3];
                t.set(row, "IsKey", m[1]);
                t.set(row, "AllowDBNull", !m[0]);
                t.set(row, "IsAutoIncrement", m[2]);
            }
        }
        return t;
    }

    @Override
    public List<ColumnInfo> columnSchema() throws Exception {
        return SchemaColumns.fromSchemaTable(schemaTable());
    }

    private static String clrOfTypeof(String type) {
        return switch (type) {
            case "integer" -> "System.Int64";
            case "real" -> "System.Double";
            case "text" -> "System.String";
            default -> "System.Byte[]";
        };
    }

    private String catalogOf(String table) {
        try {
            Long main = scalarLongOrNull("SELECT 1 FROM main.sqlite_schema WHERE type IN ('table','view') AND name = " + literal(table));
            if (main == null) {
                Long temp = scalarLongOrNull("SELECT 1 FROM temp.sqlite_schema WHERE type IN ('table','view') AND name = " + literal(table));
                if (temp != null) return "temp";
            }
        } catch (SQLException ignored) {
            // fall back to main
        }
        return "main";
    }

    private static String quoteId(String id) {
        return "\"" + id.replace("\"", "\"\"") + "\"";
    }

    private static String literal(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    private static String uniqueSql(String table, String column) {
        return "SELECT COUNT(*) FROM pragma_index_list(" + literal(table) + ") i, pragma_index_info(i.name) c WHERE \"unique\" = 1 AND c.name = "
                + literal(column) + " AND NOT EXISTS (SELECT * FROM pragma_index_info(i.name) c2 WHERE c2.name != c.name);";
    }

    private static String typeofSql(String table, String column) {
        String columnType = "typeof(" + quoteId(column) + ")";
        return "SELECT " + columnType + " FROM " + quoteId(table) + " WHERE " + columnType + " != 'null' GROUP BY " + columnType
                + " ORDER BY count() DESC LIMIT 1;";
    }

    private long scalarLong(String sql) throws SQLException {
        Long v = scalarLongOrNull(sql);
        return v == null ? 0 : v;
    }

    private Long scalarLongOrNull(String sql) throws SQLException {
        SafeStmtPtr s = nat.prepare(sql);
        try {
            int rc = nat.step(s);
            if (rc == SqliteNative.SQLITE_ROW) return nat.columnLong(s, 0);
            if (rc != SqliteNative.SQLITE_DONE) throw stepFailure(rc);
            return null;
        } finally {
            nat.close(s);
        }
    }

    private String scalarText(String sql) {
        try {
            SafeStmtPtr s = nat.prepare(sql);
            try {
                return nat.step(s) == SqliteNative.SQLITE_ROW ? nat.columnText(s, 0) : null;
            } finally {
                nat.close(s);
            }
        } catch (SQLException ex) {
            return null;
        }
    }

    /**
     * sqlite3_column_origin_name, which sqlite-jdbc does not expose: derived from the statement's bytecode
     * (EXPLAIN): the Column/Rowid instruction that fills each register of the first ResultRow.
     */
    private Map<Integer, String> origins() {
        var result = new HashMap<Integer, String>();
        try {
            SafeStmtPtr s = nat.prepare("EXPLAIN " + stmtText);
            if (s == null) return result;
            var cursorRoot = new HashMap<Long, long[]>(); // cursor -> {root page, db}
            var regSource = new HashMap<Long, long[]>(); // register -> {cursor, column (-1 = rowid)}
            try {
                while (nat.step(s) == SqliteNative.SQLITE_ROW) {
                    String op = nat.columnText(s, 1);
                    long p1 = nat.columnLong(s, 2);
                    long p2 = nat.columnLong(s, 3);
                    long p3 = nat.columnLong(s, 4);
                    switch (op) {
                        case "OpenRead", "OpenWrite", "ReopenIdx" -> cursorRoot.put(p1, new long[] {p2, p3});
                        case "Column" -> regSource.put(p3, new long[] {p1, p2});
                        case "Rowid" -> regSource.put(p2, new long[] {p1, -1});
                        case "Copy", "SCopy", "IntCopy" -> {
                            long[] src = regSource.get(p1);
                            if (src != null) regSource.put(p2, src);
                            else regSource.remove(p2);
                        }
                        case "ResultRow" -> {
                            for (int i = 0; i < p2; i++) {
                                long[] src = regSource.get(p1 + i);
                                if (src == null) continue;
                                long[] root = cursorRoot.get(src[0]);
                                if (root == null) continue;
                                String name = columnOfRoot(root[0], root[1], (int) src[1]);
                                if (name != null) result.put(i, name);
                            }
                            return result;
                        }
                        default -> {
                        }
                    }
                }
            } finally {
                nat.close(s);
            }
        } catch (SQLException ignored) {
            // origins stay unknown
        }
        return result;
    }

    private String columnOfRoot(long root, long db, int column) throws SQLException {
        String schema = db == 1 ? "temp" : "main";
        SafeStmtPtr s = nat.prepare("SELECT type, name, tbl_name FROM " + schema + ".sqlite_schema WHERE rootpage = " + root);
        String type;
        String name;
        String table;
        try {
            if (nat.step(s) != SqliteNative.SQLITE_ROW) return null;
            type = nat.columnText(s, 0);
            name = nat.columnText(s, 1);
            table = nat.columnText(s, 2);
        } finally {
            nat.close(s);
        }
        if ("index".equals(type)) {
            if (column < 0) return rowidColumn(schema, table);
            String q = "SELECT name FROM pragma_index_xinfo(" + literal(name) + ", " + literal(schema) + ") WHERE seqno = " + column;
            return scalarText(q);
        }
        if (column < 0) return rowidColumn(schema, table);
        return scalarText("SELECT name FROM pragma_table_info(" + literal(table) + ", " + literal(schema) + ") WHERE cid = " + column);
    }

    private String rowidColumn(String schema, String table) {
        String q = "SELECT name FROM pragma_table_info(" + literal(table) + ", " + literal(schema) + ") WHERE pk = 1 AND upper(type) = 'INTEGER'"
                + " AND (SELECT count(*) FROM pragma_table_info(" + literal(table) + ", " + literal(schema) + ") WHERE pk > 0) = 1";
        String n = scalarText(q);
        return n != null ? n : "rowid";
    }
}
