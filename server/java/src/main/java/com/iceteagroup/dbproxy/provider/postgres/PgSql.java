// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.postgres;

import com.iceteagroup.dbproxy.provider.ParamSpec;
import com.iceteagroup.dbproxy.server.ProxyException;
import java.util.ArrayList;
import java.util.List;

/**
 * Npgsql's SQL rewriting for pgjdbc: named placeholders (@name, :name) that match a parameter become JDBC '?'
 * markers, positional $n markers (all parameters unnamed) become '?', literal '?' outside quotes is escaped as '??',
 * and the white space after a statement-separating ';' is dropped (Npgsql's statements start at their first token,
 * which is what PostgreSQL error positions count from).
 */
final class PgSql {
    private PgSql() {
    }

    record Rewritten(String sql, List<ParamSpec> bindings) {
    }

    static boolean isIdent(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c > 127;
    }

    static boolean isParamNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c > 127;
    }

    /** Finds a parameter by name the way NpgsqlParameterCollection does (prefix ignored, case-insensitive fallback). */
    static ParamSpec find(List<ParamSpec> params, String name) {
        for (ParamSpec p : params) if (p.bareName().equals(name)) return p;
        for (ParamSpec p : params) if (p.bareName().equalsIgnoreCase(name)) return p;
        return null;
    }

    static Rewritten rewrite(String sql, List<ParamSpec> params, boolean standardConformingStrings) throws ProxyException {
        boolean anyNamed = false;
        boolean anyPositional = false;
        for (ParamSpec p : params) {
            if (p.direction == ParamSpec.OUTPUT || p.direction == ParamSpec.RETURN_VALUE) continue;
            if (p.name.isEmpty()) anyPositional = true;
            else anyNamed = true;
        }
        if (anyNamed && anyPositional) {
            throw ProxyException.clr("System.NotSupportedException", "Mixing named and positional parameters isn't supported");
        }
        boolean positional = anyPositional;
        var out = new StringBuilder(sql.length() + 16);
        var bindings = new ArrayList<ParamSpec>();
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            char prev = i > 0 ? sql.charAt(i - 1) : '\0';
            if (c == '\'') {
                boolean escape = !standardConformingStrings || (i > 0 && (prev == 'E' || prev == 'e') && (i < 2 || !isIdent(sql.charAt(i - 2))));
                int j = i + 1;
                while (j < n) {
                    char d = sql.charAt(j);
                    if (escape && d == '\\') {
                        j += 2;
                        continue;
                    }
                    if (d == '\'') {
                        if (j + 1 < n && sql.charAt(j + 1) == '\'') {
                            j += 2;
                            continue;
                        }
                        j++;
                        break;
                    }
                    j++;
                }
                j = Math.min(j, n);
                out.append(sql, i, j);
                i = j;
            } else if (c == '"') {
                int j = i + 1;
                while (j < n) {
                    if (sql.charAt(j) == '"') {
                        if (j + 1 < n && sql.charAt(j + 1) == '"') {
                            j += 2;
                            continue;
                        }
                        j++;
                        break;
                    }
                    j++;
                }
                j = Math.min(j, n);
                out.append(sql, i, j);
                i = j;
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int j = sql.indexOf('\n', i);
                j = j < 0 ? n : j;
                out.append(sql, i, j);
                i = j;
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int depth = 1;
                int j = i + 2;
                while (j < n && depth > 0) {
                    if (sql.charAt(j) == '/' && j + 1 < n && sql.charAt(j + 1) == '*') {
                        depth++;
                        j += 2;
                    } else if (sql.charAt(j) == '*' && j + 1 < n && sql.charAt(j + 1) == '/') {
                        depth--;
                        j += 2;
                    } else {
                        j++;
                    }
                }
                out.append(sql, i, j);
                i = j;
            } else if (c == '$' && !isIdent(prev) && i + 1 < n && !Character.isDigit(sql.charAt(i + 1)) && dollarTagEnd(sql, i) > 0) {
                int tagEnd = dollarTagEnd(sql, i);
                String tag = sql.substring(i, tagEnd);
                int close = sql.indexOf(tag, tagEnd);
                int j = close < 0 ? n : close + tag.length();
                out.append(sql, i, j);
                i = j;
            } else if (c == '$' && positional && i + 1 < n && Character.isDigit(sql.charAt(i + 1)) && !isIdent(prev)) {
                int j = i + 1;
                while (j < n && Character.isDigit(sql.charAt(j))) j++;
                int index = Integer.parseInt(sql.substring(i + 1, Math.min(j, i + 9)));
                if (index >= 1 && index <= params.size()) {
                    out.append('?');
                    bindings.add(params.get(index - 1));
                } else {
                    out.append(sql, i, j);
                }
                i = j;
            } else if ((c == '@' || (c == ':' && prev != ':' && i + 1 < n && sql.charAt(i + 1) != ':')) && !positional && i + 1 < n
                    && isParamNameChar(sql.charAt(i + 1))) {
                int j = i + 1;
                while (j < n && isParamNameChar(sql.charAt(j))) j++;
                String name = sql.substring(i + 1, j);
                ParamSpec p = find(params, name);
                if (p != null && p.direction != ParamSpec.OUTPUT && p.direction != ParamSpec.RETURN_VALUE) {
                    out.append('?');
                    bindings.add(p);
                } else {
                    out.append(sql, i, j);
                }
                i = j;
            } else if (c == '?') {
                out.append("??");
                i++;
            } else if (c == ';') {
                out.append(';');
                i++;
                while (i < n && Character.isWhitespace(sql.charAt(i))) i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return new Rewritten(out.toString(), bindings);
    }

    /** End index (exclusive) of a dollar-quote tag starting at i ("$$" or "$tag$"), or -1. */
    static int dollarTagEnd(String sql, int i) {
        int j = i + 1;
        while (j < sql.length() && sql.charAt(j) != '$') {
            char d = sql.charAt(j);
            if (!(Character.isLetterOrDigit(d) || d == '_' || d > 127)) return -1;
            j++;
        }
        return j < sql.length() ? j + 1 : -1;
    }
}
