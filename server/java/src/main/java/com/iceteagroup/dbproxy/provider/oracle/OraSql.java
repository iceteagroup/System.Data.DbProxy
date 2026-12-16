// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.provider.oracle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SQL text analysis ODP.NET's behaviour depends on: statement kinds, placeholders and the select list of a query. */
final class OraSql {
    private OraSql() {
    }

    static final int SELECT = 1;
    static final int DML = 2;
    static final int PLSQL = 3;
    static final int DDL = 4;
    static final int OTHER = 5;

    private static final Pattern LEADING = Pattern.compile("^(\\s|--[^\\n]*\\n?|/\\*[\\s\\S]*?\\*/)*");
    private static final Pattern FIRST_WORD = Pattern.compile("^\\(*\\s*([A-Za-z]+)");
    private static final Set<String> DML_WORDS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE");
    private static final Set<String> PLSQL_WORDS = Set.of("BEGIN", "DECLARE", "CALL");
    private static final Set<String> DDL_WORDS = Set.of("CREATE", "DROP", "ALTER", "TRUNCATE", "GRANT", "REVOKE", "COMMENT", "RENAME",
            "ANALYZE", "AUDIT", "NOAUDIT", "PURGE", "FLASHBACK");

    /** Statement kind of SQL text (leading comments and whitespace skipped). */
    static int statementKind(String sql) {
        String s = LEADING.matcher(sql).replaceFirst("");
        Matcher m = FIRST_WORD.matcher(s);
        String w = m.find() ? m.group(1).toUpperCase(Locale.ROOT) : "";
        if (w.equals("SELECT") || w.equals("WITH")) return SELECT;
        if (DML_WORDS.contains(w)) return DML;
        if (PLSQL_WORDS.contains(w)) return PLSQL;
        if (DDL_WORDS.contains(w)) return DDL;
        return OTHER;
    }

    private static final Pattern PLACEHOLDER = Pattern.compile(
            "'(?:[^']|'')*'|\"(?:[^\"]|\"\")*\"|--[^\\n]*|/\\*[\\s\\S]*?\\*/|:(?:[A-Za-z_][A-Za-z0-9_$#]*|\\d+)");

    /** True when SQL text has a :name or :n placeholder outside literals, quoted identifiers and comments. */
    static boolean hasPlaceholder(String sql) {
        Matcher m = PLACEHOLDER.matcher(sql);
        while (m.find()) if (m.group().charAt(0) == ':') return true;
        return false;
    }

    // ------------------------------------------------------------------ select analysis

    record Token(char kind, String text, boolean quoted) {
        /** The upper-case word of an unquoted identifier, else null. */
        String word() {
            return kind == 'i' && !quoted ? text : null;
        }

        boolean is(String punctuation) {
            return kind == 'p' && text.equals(punctuation);
        }

        boolean isWord(String w) {
            return w.equals(word());
        }
    }

    private static final Pattern TOKEN = Pattern.compile("\\s+|--[^\\n]*|/\\*[\\s\\S]*?\\*/|\"((?:[^\"]|\"\")*)\"|([nNqQ]?'(?:[^']|'')*')"
            + "|(\\d+(?:\\.\\d*)?|\\.\\d+)|([A-Za-z_][A-Za-z0-9_$#]*)|(\\S)");

    static List<Token> tokenize(String sql) {
        var tokens = new ArrayList<Token>();
        Matcher m = TOKEN.matcher(sql);
        while (m.find()) {
            if (m.group(1) != null) tokens.add(new Token('i', m.group(1).replace("\"\"", "\""), true));
            else if (m.group(2) != null) tokens.add(new Token('s', m.group(2), false));
            else if (m.group(3) != null) tokens.add(new Token('n', m.group(3), false));
            else if (m.group(4) != null) tokens.add(new Token('i', m.group(4).toUpperCase(Locale.ROOT), false));
            else if (m.group(5) != null) tokens.add(new Token('p', m.group(5), false));
        }
        return tokens;
    }

    private static List<List<Token>> splitTop(List<Token> tokens) {
        var parts = new ArrayList<List<Token>>();
        var cur = new ArrayList<Token>();
        int depth = 0;
        for (Token t : tokens) {
            if (t.is("(")) depth++;
            if (t.is(")")) depth--;
            if (depth == 0 && t.is(",")) {
                parts.add(cur);
                cur = new ArrayList<>();
            } else {
                cur.add(t);
            }
        }
        parts.add(cur);
        return parts;
    }

    /** One item of a select list: its base column (null for expressions), alias, and whether it is * or ROWID. */
    record Item(String base, String alias, boolean expression, boolean star, boolean rowid) {
    }

    /**
     * The select list and single base table of a query. {@code table} is what ODP.NET reports as BaseTableName (the
     * last name of a simple FROM clause, which is the alias when there is one); {@code realSchema}/{@code realTable}
     * name the table itself, for data-dictionary lookups.
     */
    record Analysis(List<Item> items, String schema, String table, String realSchema, String realTable) {
    }

    private static final Set<String> PSEUDO = Set.of("ROWNUM", "LEVEL", "SYSDATE", "SYSTIMESTAMP", "USER", "NULL");
    private static final Set<String> CLAUSE_END = Set.of("WHERE", "GROUP", "ORDER", "HAVING", "CONNECT", "START", "UNION", "INTERSECT",
            "MINUS", "FETCH", "OFFSET", "FOR");

    static Analysis analyzeSelect(String sql) {
        List<Token> tokens = tokenize(sql);
        if (tokens.isEmpty() || !tokens.get(0).isWord("SELECT")) return null;
        int i = 1;
        if (i < tokens.size() && (tokens.get(i).isWord("DISTINCT") || tokens.get(i).isWord("UNIQUE") || tokens.get(i).isWord("ALL"))) i++;
        int depth = 0;
        int from = -1;
        for (int k = i; k < tokens.size(); k++) {
            Token t = tokens.get(k);
            if (t.is("(")) depth++;
            else if (t.is(")")) depth--;
            else if (depth == 0 && t.isWord("FROM")) {
                from = k;
                break;
            }
        }
        List<Token> listTokens = tokens.subList(i, from < 0 ? tokens.size() : from);
        var items = new ArrayList<Item>();
        for (List<Token> part : splitTop(listTokens)) items.add(item(part));
        String schema = null;
        String table = null;
        String realSchema = null;
        String realTable = null;
        if (from >= 0) {
            var rest = new ArrayList<Token>();
            depth = 0;
            for (int k = from + 1; k < tokens.size(); k++) {
                Token t = tokens.get(k);
                if (t.is("(")) depth++;
                if (t.is(")")) depth--;
                if (depth == 0 && t.word() != null && CLAUSE_END.contains(t.word())) break;
                rest.add(t);
            }
            boolean simple = !rest.isEmpty();
            for (Token t : rest) {
                if (!(t.kind() == 'i' || t.is("."))) simple = false;
                if (t.isWord("JOIN") || t.isWord("ON") || t.isWord("USING")) simple = false;
            }
            if (simple) {
                var ids = new ArrayList<Token>();
                for (Token t : rest) if (t.kind() == 'i') ids.add(t);
                table = ids.get(ids.size() - 1).text();
                boolean dotted = rest.size() >= 3 && rest.get(1).is(".");
                if (dotted && ids.size() == 2 && rest.size() == 3) schema = rest.get(0).text();
                if (dotted) {
                    realSchema = rest.get(0).text();
                    realTable = rest.get(2).text();
                } else {
                    realTable = rest.get(0).text();
                }
            }
        }
        return new Analysis(items, schema, table, realSchema, realTable);
    }

    private static Item item(List<Token> part) {
        if (part.size() == 1 && part.get(0).is("*")) return new Item(null, null, false, true, false);
        if (part.size() == 3 && part.get(0).kind() == 'i' && part.get(1).is(".") && part.get(2).is("*")) return new Item(null, null, false, true, false);
        String alias = null;
        List<Token> body = part;
        int n = part.size();
        if (n >= 3 && part.get(n - 2).isWord("AS") && part.get(n - 1).kind() == 'i') {
            alias = part.get(n - 1).text();
            body = part.subList(0, n - 2);
        } else if (n >= 2 && part.get(n - 1).kind() == 'i') {
            Token prev = part.get(n - 2);
            if (prev.kind() == 'i' || prev.kind() == 's' || prev.kind() == 'n' || prev.is(")")) {
                alias = part.get(n - 1).text();
                body = part.subList(0, n - 1);
            }
        }
        int b = body.size();
        boolean isRef = (b == 1 && body.get(0).kind() == 'i')
                || (b == 3 && body.get(0).kind() == 'i' && body.get(1).is(".") && body.get(2).kind() == 'i')
                || (b == 5 && body.get(0).kind() == 'i' && body.get(1).is(".") && body.get(2).kind() == 'i' && body.get(3).is(".")
                        && body.get(4).kind() == 'i');
        if (isRef) {
            String base = body.get(b - 1).text();
            if (base.equals("ROWID")) return new Item(base, alias, true, false, true);
            if (PSEUDO.contains(base)) return new Item(null, alias, true, false, false);
            return new Item(base, alias, false, false, false);
        }
        return new Item(null, alias, true, false, false);
    }
}
