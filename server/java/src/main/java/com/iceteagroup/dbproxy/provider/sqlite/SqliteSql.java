// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.sqlite;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SQL text handling with SQLite's own lexical rules: splitting a command into the statements that
 * sqlite3_prepare_v2 would consume one after the other (the state machine of sqlite3_complete), and the parameter
 * numbering of sqlite3_bind_parameter_index.
 */
final class SqliteSql {
    private SqliteSql() {
    }

    private static final int SEMI = 0;
    private static final int WS = 1;
    private static final int OTHER = 2;
    private static final int EXPLAIN = 3;
    private static final int CREATE = 4;
    private static final int TEMP = 5;
    private static final int TRIGGER = 6;
    private static final int END = 7;

    /** sqlite3_complete transitions: [state][token] (states 0 INVALID, 1 START, 2 NORMAL, 3 EXPLAIN, 4 CREATE, 5 TRIGGER, 6 SEMI, 7 END). */
    private static final int[][] TRANS = {
        {1, 0, 2, 3, 4, 2, 2, 2},
        {1, 1, 2, 3, 4, 2, 2, 2},
        {1, 2, 2, 2, 2, 2, 2, 2},
        {1, 3, 3, 2, 4, 2, 2, 2},
        {1, 4, 2, 2, 2, 4, 5, 2},
        {6, 5, 5, 5, 5, 5, 5, 5},
        {6, 6, 5, 5, 5, 5, 5, 7},
        {1, 7, 5, 5, 5, 5, 5, 5},
    };

    static boolean isIdChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c >= 0x80;
    }

    /** One lexical token: [start, end) and its class for statement splitting. */
    private record Token(int start, int end, int kind) {
    }

    /** Scans tokens; unterminated strings and comments run to the end of the text, as SQLite reports them. */
    private static List<Token> tokens(String sql) {
        var list = new ArrayList<Token>();
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            int start = i;
            if (c == ';') {
                list.add(new Token(i, i + 1, SEMI));
                i++;
            } else if (Character.isWhitespace(c)) {
                while (i < n && Character.isWhitespace(sql.charAt(i))) i++;
                list.add(new Token(start, i, WS));
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') i++;
                list.add(new Token(start, i, WS));
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
                list.add(new Token(start, i, WS));
            } else if (c == '\'' || c == '"' || c == '`') {
                i = skipQuoted(sql, i, c);
                list.add(new Token(start, i, OTHER));
            } else if (c == '[') {
                int close = sql.indexOf(']', i + 1);
                i = close < 0 ? n : close + 1;
                list.add(new Token(start, i, OTHER));
            } else if (isIdChar(c)) {
                while (i < n && isIdChar(sql.charAt(i))) i++;
                String word = sql.substring(start, i).toUpperCase(Locale.ROOT);
                int kind = switch (word) {
                    case "EXPLAIN" -> EXPLAIN;
                    case "CREATE" -> CREATE;
                    case "TEMP", "TEMPORARY" -> TEMP;
                    case "TRIGGER" -> TRIGGER;
                    case "END" -> END;
                    default -> OTHER;
                };
                list.add(new Token(start, i, kind));
            } else {
                i++;
                list.add(new Token(start, i, OTHER));
            }
        }
        return list;
    }

    static int skipQuoted(String sql, int i, char quote) {
        int n = sql.length();
        i++;
        while (i < n) {
            if (sql.charAt(i) == quote) {
                if (i + 1 < n && sql.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    /**
     * Splits a command into statements as consecutive sqlite3_prepare_v2 calls would (each piece ends after the ';'
     * that completes it). Pieces holding only white space, comments and semicolons are dropped.
     */
    static List<String> split(String sql) {
        var pieces = new ArrayList<String>();
        int state = 0;
        int pieceStart = 0;
        boolean content = false;
        for (Token t : tokens(sql)) {
            if (t.kind != WS && t.kind != SEMI) content = true;
            int next = TRANS[state][t.kind];
            if (t.kind == SEMI && next == 1) {
                if (content) pieces.add(sql.substring(pieceStart, t.end));
                pieceStart = t.end;
                content = false;
            }
            state = next;
        }
        if (content && pieceStart < sql.length()) pieces.add(sql.substring(pieceStart));
        return pieces;
    }

    /**
     * Names of the parameters of one statement by index (element 0 = index 1); null for a nameless "?". Mirrors
     * SQLite: "?NNN" takes index NNN, "?" the next index, a named parameter its first index.
     */
    static List<String> parameterNames(String sql) {
        var names = new ArrayList<String>();
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                i = skipQuoted(sql, i, c);
            } else if (c == '[') {
                int close = sql.indexOf(']', i + 1);
                i = close < 0 ? n : close + 1;
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
            } else if ((c == 'x' || c == 'X') && i + 1 < n && sql.charAt(i + 1) == '\'') {
                i = skipQuoted(sql, i + 1, '\'');
            } else if (c == '?') {
                int j = i + 1;
                while (j < n && Character.isDigit(sql.charAt(j))) j++;
                if (j > i + 1) {
                    int index;
                    try {
                        index = Integer.parseInt(sql.substring(i + 1, j));
                    } catch (NumberFormatException ex) {
                        index = Integer.MAX_VALUE;
                    }
                    if (index > 0 && index <= 32766) {
                        while (names.size() < index) names.add(null);
                        if (names.get(index - 1) == null) names.set(index - 1, sql.substring(i, j));
                    }
                } else {
                    names.add(null);
                }
                i = j;
            } else if (c == ':' || c == '@' || c == '$' || c == '#') {
                int j = i + 1;
                while (j < n) {
                    char d = sql.charAt(j);
                    if (isIdChar(d)) {
                        j++;
                    } else if (c == '$' && d == ':' && j + 1 < n && sql.charAt(j + 1) == ':') {
                        j += 2;
                    } else if (c == '$' && d == '(' && j > i + 1) {
                        int close = sql.indexOf(')', j);
                        j = close < 0 ? n : close + 1;
                        break;
                    } else {
                        break;
                    }
                }
                if (j > i + 1) {
                    String name = sql.substring(i, j);
                    if (!names.contains(name)) names.add(name);
                }
                i = j;
            } else if (isIdChar(c)) {
                while (i < n && isIdChar(sql.charAt(i))) i++;
            } else {
                i++;
            }
        }
        return names;
    }

    /** First keyword of a statement (upper case), skipping white space and comments. */
    static String firstKeyword(String sql) {
        for (Token t : tokens(sql)) {
            if (t.kind == WS || t.kind == SEMI) continue;
            String s = sql.substring(t.start, t.end);
            return s.toUpperCase(Locale.ROOT);
        }
        return "";
    }
}
