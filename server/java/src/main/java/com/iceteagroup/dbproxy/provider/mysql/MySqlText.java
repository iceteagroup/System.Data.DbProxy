// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.mysql;

import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.server.ProxyException;
import com.iceteagroup.dbproxy.wire.WireTag;
import com.iceteagroup.dbproxy.wire.WireValues;
import com.iceteagroup.dbproxy.wire.WireValues.ArrayValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeOffsetValue;
import com.iceteagroup.dbproxy.wire.WireValues.DateTimeValue;
import com.iceteagroup.dbproxy.wire.WireValues.DbNull;
import com.iceteagroup.dbproxy.wire.WireValues.Int8;
import com.iceteagroup.dbproxy.wire.WireValues.TimeOnlyValue;
import com.iceteagroup.dbproxy.wire.WireValues.TimeSpanValue;
import com.iceteagroup.dbproxy.wire.WireValues.UInt16;
import com.iceteagroup.dbproxy.wire.WireValues.UInt32;
import com.iceteagroup.dbproxy.wire.WireValues.UInt64;
import com.iceteagroup.dbproxy.wire.WireValues.UInt8;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * MySqlConnector's client-side SQL handling (Core/SqlParser.cs, Core/StatementPreparer.cs and
 * MySqlParameter.AppendSqlString; Copyright (c) 2016 Bradley Grainger, MIT License): finds {@code @name}, {@code ?name}
 * and {@code ?} parameters outside literals and comments and replaces them by SQL literals.
 */
final class MySqlText {
    private MySqlText() {
    }

    static final int COMPLETE = 1;
    static final int NEEDS_NEWLINE = 2;
    static final int NEEDS_SEMICOLON = 4;

    interface Listener {
        default void statementBegin(int index) {
        }

        default void positional(int index) throws ProxyException {
        }

        default void named(int index, int length) throws ProxyException {
        }

        default void statementEnd(int index) {
        }

        default void parsed(int states) {
        }
    }

    private enum State {
        BEGINNING, STATEMENT, SQ, SQ_BACKSLASH, SQ_QUOTE, DQ, DQ_BACKSLASH, DQ_QUOTE, BT, BT_QUOTE, EOL_COMMENT, HYPHEN, SECOND_HYPHEN,
        FORWARD_SLASH, C_COMMENT, C_COMMENT_ASTERISK, QUESTION_MARK, AT_SIGN, NAMED_PARAMETER
    }

    private static boolean isVariableName(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '$' || ch >= 0x80;
    }

    private static boolean isWhitespace(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n';
    }

    private static boolean isControlOrSpace(char ch) {
        return ch <= ' ' || ch == 0x7F;
    }

    /** SqlParser.Parse. */
    static void parse(String sql, boolean noBackslashEscapes, Listener l) throws ProxyException {
        int parameterStart = -1;
        State state = State.BEGINNING;
        State beforeComment = State.BEGINNING;
        boolean isNamed = false;
        int n = sql.length();
        for (int index = 0; index < n; index++) {
            char ch = sql.charAt(index);
            switch (state) {
                case EOL_COMMENT -> {
                    if (ch == '\n') state = beforeComment;
                }
                case C_COMMENT -> {
                    if (ch == '*') state = State.C_COMMENT_ASTERISK;
                }
                case C_COMMENT_ASTERISK -> state = ch == '/' ? beforeComment : State.C_COMMENT;
                case SQ -> {
                    if (ch == '\'') state = State.SQ_QUOTE;
                    else if (ch == '\\' && !noBackslashEscapes) state = State.SQ_BACKSLASH;
                }
                case SQ_BACKSLASH -> state = State.SQ;
                case DQ -> {
                    if (ch == '"') state = State.DQ_QUOTE;
                    else if (ch == '\\' && !noBackslashEscapes) state = State.DQ_BACKSLASH;
                }
                case DQ_BACKSLASH -> state = State.DQ;
                case BT -> {
                    if (ch == '`') state = State.BT_QUOTE;
                }
                case SQ_QUOTE, DQ_QUOTE, BT_QUOTE -> {
                    char quote = state == State.SQ_QUOTE ? '\'' : state == State.DQ_QUOTE ? '"' : '`';
                    if (ch == quote) {
                        state = state == State.SQ_QUOTE ? State.SQ : state == State.DQ_QUOTE ? State.DQ : State.BT;
                    } else {
                        if (isNamed) {
                            l.named(parameterStart, index - parameterStart);
                            isNamed = false;
                        }
                        if (ch == ';') {
                            l.statementEnd(index);
                            state = State.BEGINNING;
                        } else {
                            state = State.STATEMENT;
                        }
                    }
                }
                case SECOND_HYPHEN -> state = isControlOrSpace(ch) ? State.EOL_COMMENT : State.STATEMENT;
                case HYPHEN -> state = ch == '-' ? State.SECOND_HYPHEN : State.STATEMENT;
                case FORWARD_SLASH -> state = ch == '*' ? State.C_COMMENT : State.STATEMENT;
                case QUESTION_MARK -> {
                    if (isVariableName(ch)) {
                        state = State.NAMED_PARAMETER;
                    } else {
                        l.positional(parameterStart);
                        if (ch == ';') {
                            l.statementEnd(index);
                            state = State.BEGINNING;
                        } else {
                            state = State.STATEMENT;
                        }
                    }
                }
                case AT_SIGN -> {
                    if (isVariableName(ch)) {
                        state = State.NAMED_PARAMETER;
                    } else if (ch == '`') {
                        state = State.BT;
                        isNamed = true;
                    } else if (ch == '"') {
                        state = State.DQ;
                        isNamed = true;
                    } else if (ch == '\'') {
                        state = State.SQ;
                        isNamed = true;
                    } else {
                        state = State.STATEMENT;
                    }
                }
                case NAMED_PARAMETER -> {
                    if (!isVariableName(ch)) {
                        l.named(parameterStart, index - parameterStart);
                        if (ch == ';') {
                            l.statementEnd(index);
                            state = State.BEGINNING;
                        } else {
                            state = State.STATEMENT;
                        }
                    }
                }
                default -> {
                    if (ch == '-' && index < n - 2 && sql.charAt(index + 1) == '-' && isControlOrSpace(sql.charAt(index + 2))) {
                        beforeComment = state;
                        state = State.HYPHEN;
                    } else if (ch == '/' && index < n - 1 && sql.charAt(index + 1) == '*') {
                        beforeComment = state;
                        state = State.FORWARD_SLASH;
                    } else if (ch == '\'') {
                        state = State.SQ;
                    } else if (ch == '"') {
                        state = State.DQ;
                    } else if (ch == '`') {
                        state = State.BT;
                    } else if (ch == '?') {
                        state = State.QUESTION_MARK;
                        parameterStart = index;
                    } else if (ch == '@') {
                        state = State.AT_SIGN;
                        parameterStart = index;
                    } else if (ch == '#') {
                        beforeComment = state;
                        state = State.EOL_COMMENT;
                    } else if (ch == ';') {
                        if (state != State.BEGINNING) l.statementEnd(index);
                        state = State.BEGINNING;
                    } else if (!isWhitespace(ch) && state == State.BEGINNING) {
                        state = State.STATEMENT;
                        l.statementBegin(index);
                    }
                }
            }
        }
        int states = 0;
        if (state == State.NAMED_PARAMETER) {
            l.named(parameterStart, n - parameterStart);
            state = State.STATEMENT;
        } else if (state == State.QUESTION_MARK) {
            l.positional(parameterStart);
            state = State.STATEMENT;
        } else if (state == State.EOL_COMMENT) {
            states |= NEEDS_NEWLINE;
            state = beforeComment;
        } else if (state == State.SQ_QUOTE || state == State.DQ_QUOTE || state == State.BT_QUOTE) {
            if (isNamed) l.named(parameterStart, n - parameterStart);
            state = State.STATEMENT;
        }
        if (state == State.STATEMENT) {
            l.statementEnd(n);
            states |= NEEDS_SEMICOLON;
            state = State.BEGINNING;
        }
        if (state == State.BEGINNING) states |= COMPLETE;
        l.parsed(states);
    }

    /** MySqlParameter.NormalizeParameterName. */
    static String normalize(String name) {
        String t = name.trim();
        if (t.length() >= 3 && (t.charAt(0) == '@' || t.charAt(0) == '?')) {
            char q = t.charAt(1);
            if ((q == '`' || q == '\'' || q == '"') && t.charAt(t.length() - 1) == q) {
                String middle = t.substring(2, t.length() - 1);
                return middle.replace(String.valueOf(q) + q, String.valueOf(q));
            }
        }
        if (!t.isEmpty() && (t.charAt(0) == '@' || t.charAt(0) == '?')) return t.substring(1);
        return t;
    }

    static String key(String normalized) {
        return normalized.toUpperCase(Locale.ROOT);
    }

    /** Options of StatementPreparer. */
    record Options(boolean allowUserVariables, boolean allowOutputParameters, boolean noBackslashEscapes, boolean appendSemicolon) {
    }

    static ProxyException mysqlError(String message) {
        return new ProxyException(MyConnectionHandle.mysqlException(0, null, message));
    }

    /** StatementPreparer.ParseAndBindParameters: the text with parameters replaced; returns whether it is complete. */
    static boolean bind(String commandText, List<ParamSpec> parameters, Options options, SqlOut out) throws ProxyException {
        if (commandText.isBlank()) return true;
        Map<String, Integer> byName = new HashMap<>();
        for (int i = 0; i < parameters.size(); i++) {
            String norm = normalize(parameters.get(i).name);
            if (!norm.isEmpty()) byName.putIfAbsent(key(norm), i);
        }
        final int[] lastIndex = {0};
        final int[] currentParameter = {0};
        final int[] statementStart = {0};
        final boolean[] complete = {false};
        parse(commandText, options.noBackslashEscapes, new Listener() {
            @Override
            public void statementBegin(int index) {
                statementStart[0] = index;
            }

            @Override
            public void named(int index, int length) throws ProxyException {
                String name = commandText.substring(index, index + length);
                Integer p = byName.get(key(normalize(name)));
                if (p == null) {
                    if (!options.allowUserVariables && !isAccountManagementStatement(commandText, statementStart[0])) {
                        throw mysqlError("Parameter '" + name + "' must be defined. To use this as a variable, set 'Allow User Variables=true' in the connection string.");
                    }
                    return;
                }
                append(p, index, length);
            }

            @Override
            public void positional(int index) throws ProxyException {
                append(currentParameter[0], index, 1);
                currentParameter[0]++;
            }

            private void append(int parameterIndex, int textIndex, int textLength) throws ProxyException {
                out.append(commandText, lastIndex[0], textIndex);
                if (parameterIndex >= parameters.size()) {
                    int count = parameters.size();
                    throw mysqlError("Parameter index " + parameterIndex + " is invalid when only " + count + " parameter" + (count == 1 ? " is" : "s are")
                            + " defined.");
                }
                ParamSpec p = parameters.get(parameterIndex);
                if (p.direction != ParamSpec.INPUT && !options.allowOutputParameters) {
                    throw mysqlError("Only ParameterDirection.Input is supported when CommandType is Text (parameter name: " + p.name + ")");
                }
                appendSqlString(out, p, options.noBackslashEscapes);
                lastIndex[0] = textIndex + textLength;
            }

            @Override
            public void parsed(int states) {
                out.append(commandText, lastIndex[0], commandText.length());
                if ((states & NEEDS_NEWLINE) != 0) out.append('\n');
                if ((states & NEEDS_SEMICOLON) != 0 && options.appendSemicolon) out.append(';');
                complete[0] = (states & COMPLETE) != 0;
            }
        });
        return complete[0];
    }

    /** StatementPreparer.IsAccountManagementStatement. */
    static boolean isAccountManagementStatement(String sql, int start) {
        int[] pos = {start};
        String first = keyword(sql, pos);
        String second = keyword(sql, pos);
        return first.equals("GRANT") || first.equals("REVOKE")
                || ((first.equals("CREATE") || first.equals("DROP")) && (second.equals("USER") || second.equals("ROLE")))
                || ((first.equals("ALTER") || first.equals("RENAME")) && second.equals("USER"))
                || (first.equals("SET") && (second.equals("PASSWORD") || second.equals("ROLE") || second.equals("DEFAULT")))
                || (first.equals("SHOW") && (second.equals("GRANTS") || second.equals("CREATE")));
    }

    private static String keyword(String sql, int[] pos) {
        int p = pos[0];
        while (p < sql.length() && Character.isWhitespace(sql.charAt(p))) p++;
        int s = p;
        while (p < sql.length()) {
            char ch = sql.charAt(p);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_') p++;
            else break;
        }
        pos[0] = p;
        return sql.substring(s, p).toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ literals

    /** MySqlParameter.AppendSqlString for the wire value of a parameter. */
    static void appendSqlString(SqlOut w, ParamSpec p, boolean noBackslashEscapes) throws ProxyException {
        appendValue(w, p.value, noBackslashEscapes);
    }

    static void appendValue(SqlOut w, Object value, boolean noBackslashEscapes) throws ProxyException {
        switch (value) {
            case null -> w.append("NULL");
            case DbNull n -> w.append("NULL");
            case String s -> {
                var sb = new StringBuilder(s.length() + 2);
                appendString(sb, s, noBackslashEscapes);
                w.append(sb);
            }
            case Character ch -> {
                w.append('\'');
                char c = ch;
                if (c == '\0' && !noBackslashEscapes) w.append("\\0");
                else if (c == '\'') w.append("''");
                else if (c == '\\' && !noBackslashEscapes) w.append("\\\\");
                else w.append(c);
                w.append('\'');
            }
            case UInt8 b -> w.append(b.value());
            case Int8 b -> w.append(b.value());
            case BigDecimal d -> w.append(d.toPlainString());
            case Short s -> w.append(s);
            case UInt16 s -> w.append(s.value());
            case Integer i -> w.append(i);
            case UInt32 i -> w.append(i.value());
            case Long l -> w.append(l);
            case UInt64 l -> w.append(Long.toUnsignedString(l.bits()));
            case byte[] b -> {
                // WriteBinaryLiteral: the raw bytes, escaping ' (and NUL and \ unless NO_BACKSLASH_ESCAPES)
                w.append("_binary'");
                for (byte x : b) {
                    if (x == 0 && !noBackslashEscapes) {
                        w.raw('\\').raw('0');
                    } else {
                        if (x == '\'' || (x == '\\' && !noBackslashEscapes)) w.raw(x);
                        w.raw(x);
                    }
                }
                w.append('\'');
            }
            case Boolean b -> w.append(b ? "true" : "false");
            case Float f -> w.append(NetFormat.roundTrip(f));
            case Double d -> w.append(NetFormat.roundTrip(d));
            case BigInteger b -> w.append(b);
            case DateOnlyValue d -> w.append("timestamp('").append(LocalDate.of(1, 1, 1).plusDays(d.dayNumber())).append("')");
            case DateTimeValue d -> w.append("timestamp('").append(NetFormat.dateTime(d.ticks())).append("')");
            case DateTimeOffsetValue d -> w.append("timestamp('").append(NetFormat.dateTime(d.ticks() - d.offsetMinutes() * 600_000_000L)).append("')");
            case TimeOnlyValue t -> w.append("time '").append(NetFormat.timeOfDay(t.ticks())).append('\'');
            case TimeSpanValue t -> w.append("time '").append(NetFormat.timeSpan(t.ticks())).append('\'');
            case UUID g -> w.append('\'').append(g).append('\'');
            case ArrayValue a -> throw ProxyException.clr("System.NotSupportedException", "Parameter type " + clrArrayName(a)
                    + " is not supported; see https://mysqlconnector.net/param-type. Value: System." + clrArrayName(a));
            default -> throw ProxyException.clr("System.NotSupportedException", "Parameter type " + value.getClass().getSimpleName()
                    + " is not supported; see https://mysqlconnector.net/param-type. Value: " + value);
        }
    }

    private static String clrArrayName(ArrayValue a) {
        String element = WireTag.clrName(a.elementTag());
        if (element.startsWith("System.")) element = element.substring(7);
        return element + "[]";
    }

    /** WriteString: quotes and escapes NUL, ' and \ (the backslash only without NO_BACKSLASH_ESCAPES). */
    static void appendString(StringBuilder w, String s, boolean noBackslashEscapes) {
        w.append('\'');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') w.append(noBackslashEscapes ? "\\" : "\\\\");
            else if (c == '\'') w.append("''");
            else if (c == '\0') w.append(noBackslashEscapes ? "\0" : "\\0");
            else w.append(c);
        }
        w.append('\'');
    }

    /** QuoteIdentifier of MySqlTransaction (backticks). */
    static String quoteIdentifier(String name) {
        return "`" + name.replace("`", "``") + "`";
    }

    static boolean isWireNull(Object v) {
        return v == null || v instanceof DbNull;
    }

    static long ticksPerSecond() {
        return WireValues.TICKS_PER_SECOND;
    }
}
