package io.floci.aws.services.redshift.proxy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Names the derived tables Redshift lets a query leave unnamed. Redshift accepts
 * {@code SELECT * FROM (SELECT ...)}, and the Spark Redshift connector wraps every UNLOAD query that way,
 * while the PostgreSQL 15 backing a cluster rejects it with "subquery in FROM must have an alias".
 *
 * <p>Only a parenthesis that opens a table gets a name: one right after {@code JOIN}, or after the
 * {@code FROM} of a {@code SELECT} at the same nesting level, holding a {@code SELECT} or {@code WITH} and
 * followed by no alias. A {@code FROM} inside an expression ({@code EXTRACT(year FROM ...)},
 * {@code x IS DISTINCT FROM (...)}) never opens a table, and a parenthesized join is left alone, since
 * naming it would hide the qualifiers of the tables inside it.
 */
final class DerivedTableAliases {

    private static final String ALIAS_PREFIX = "floci_derived_";

    /** Words that can follow an unnamed derived table, so none of them is its alias. */
    private static final Set<String> FOLLOWING_KEYWORDS = Set.of(
            "WHERE", "GROUP", "ORDER", "LIMIT", "OFFSET", "HAVING", "WINDOW", "QUALIFY", "FETCH", "FOR",
            "UNION", "INTERSECT", "EXCEPT", "MINUS",
            "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "ON", "USING");

    /** One parenthesis level: whether it opened a derived table, and whether a SELECT has begun in it. */
    private static final class Level {
        final boolean derivedTable;
        boolean selectSeen;

        Level(boolean derivedTable) {
            this.derivedTable = derivedTable;
        }
    }

    private DerivedTableAliases() {
    }

    static String nameUnnamed(String sql) {
        List<Integer> insertions = new ArrayList<>();
        Deque<Level> levels = new ArrayDeque<>();
        levels.push(new Level(false));
        String previousWord = "";
        String lastWord = "";
        boolean tableMayFollow = false;
        int length = sql.length();
        int i = 0;
        while (i < length) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                i = closingQuote(sql, i, c) + 1;
                previousWord = lastWord;
                lastWord = "";
                tableMayFollow = false;
            } else if (isWordChar(c)) {
                int end = i;
                while (end < length && isWordChar(sql.charAt(end))) {
                    end++;
                }
                previousWord = lastWord;
                lastWord = sql.substring(i, end).toUpperCase(Locale.ROOT);
                if (lastWord.equals("SELECT")) {
                    levels.peek().selectSeen = true;
                }
                tableMayFollow = lastWord.equals("JOIN")
                        || (lastWord.equals("FROM") && levels.peek().selectSeen && !previousWord.equals("DISTINCT"));
                i = end;
            } else if (c == '(') {
                levels.push(new Level(tableMayFollow && opensQuery(sql, i + 1)));
                previousWord = lastWord;
                lastWord = "";
                tableMayFollow = false;
                i++;
            } else if (c == ')') {
                if (levels.size() > 1 && levels.pop().derivedTable && !aliasFollows(sql, i + 1)) {
                    insertions.add(i + 1);
                }
                previousWord = lastWord;
                lastWord = "";
                tableMayFollow = false;
                i++;
            } else {
                if (!Character.isWhitespace(c)) {
                    previousWord = lastWord;
                    lastWord = "";
                    tableMayFollow = false;
                }
                i++;
            }
        }
        if (insertions.isEmpty()) {
            return sql;
        }
        StringBuilder named = new StringBuilder(sql);
        for (int n = insertions.size() - 1; n >= 0; n--) {
            named.insert(insertions.get(n), " AS \"" + ALIAS_PREFIX + (n + 1) + "\"");
        }
        return named.toString();
    }

    private static int closingQuote(String sql, int start, char quote) {
        int i = start + 1;
        while (i < sql.length()) {
            if (sql.charAt(i) == quote) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i;
            }
            i++;
        }
        return sql.length();
    }

    private static boolean opensQuery(String sql, int from) {
        String word = wordAt(sql, skipWhitespace(sql, from));
        return word.equals("SELECT") || word.equals("WITH");
    }

    private static boolean aliasFollows(String sql, int from) {
        int i = skipWhitespace(sql, from);
        if (i >= sql.length()) {
            return false;
        }
        if (sql.charAt(i) == '"') {
            return true;
        }
        String word = wordAt(sql, i);
        return !word.isEmpty() && !FOLLOWING_KEYWORDS.contains(word);
    }

    private static int skipWhitespace(String sql, int from) {
        int i = from;
        while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    private static String wordAt(String sql, int from) {
        int end = from;
        while (end < sql.length() && isWordChar(sql.charAt(end))) {
            end++;
        }
        return sql.substring(from, end).toUpperCase(Locale.ROOT);
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
