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
 * <p>Only a parenthesis that follows {@code FROM} or {@code JOIN}, holds a {@code SELECT} or {@code WITH},
 * and is followed by no alias gets one. A parenthesized join is left alone: naming it would hide the
 * qualifiers of the tables inside it.
 */
final class DerivedTableAliases {

    private static final String ALIAS_PREFIX = "floci_derived_";

    /** Words that can follow an unnamed derived table, so none of them is its alias. */
    private static final Set<String> FOLLOWING_KEYWORDS = Set.of(
            "WHERE", "GROUP", "ORDER", "LIMIT", "OFFSET", "HAVING", "WINDOW", "QUALIFY", "FETCH", "FOR",
            "UNION", "INTERSECT", "EXCEPT", "MINUS",
            "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "ON", "USING");

    private DerivedTableAliases() {
    }

    static String nameUnnamed(String sql) {
        List<Integer> insertions = new ArrayList<>();
        Deque<Boolean> open = new ArrayDeque<>();
        int length = sql.length();
        for (int i = 0; i < length; i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i = closingQuote(sql, i, '\'');
            } else if (c == '"') {
                i = closingQuote(sql, i, '"');
            } else if (c == '(') {
                open.push(followsFromOrJoin(sql, i) && opensQuery(sql, i + 1));
            } else if (c == ')' && !open.isEmpty() && open.pop() && !aliasFollows(sql, i + 1)) {
                insertions.add(i + 1);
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

    private static boolean followsFromOrJoin(String sql, int paren) {
        int end = paren;
        while (end > 0 && Character.isWhitespace(sql.charAt(end - 1))) {
            end--;
        }
        int start = end;
        while (start > 0 && isWordChar(sql.charAt(start - 1))) {
            start--;
        }
        String word = sql.substring(start, end).toUpperCase(Locale.ROOT);
        return word.equals("FROM") || word.equals("JOIN");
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
