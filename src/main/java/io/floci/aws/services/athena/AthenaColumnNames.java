package io.floci.aws.services.athena;

import io.floci.aws.services.athena.TrinoSqlCompatibility.Span;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

/**
 * Names the result columns a query leaves without one as Athena does: {@code _col} and the column's position among all
 * of the query's columns, from zero. DuckDB names them after their expression ({@code count_star()}).
 *
 * <p>An item of the select list has a name when it has an alias or is a column, qualified or not. Where its position
 * is known, an unnamed one gets its name as an alias. The position of an item after a {@code *} depends on what the
 * {@code *} stands for, a {@code *} can pass on an unnamed column of a subquery, more than once, and a query can use
 * the name itself for a table's column, which an alias would hide from its {@code ORDER BY}. The unnamed columns of such
 * a query get a placeholder, for the engine to describe the query with, and {@link #renamed} names the columns
 * from outside it.
 */
final class AthenaColumnNames {

    private static final String PREFIX = "_col";
    private static final String PLACEHOLDER = "floci_unnamed_";
    private static final Pattern REPEATED_NUMBER = Pattern.compile("\\d+([_:]\\d+)*");
    /** The words that end a select list without a {@code FROM}. */
    private static final Set<String> LIST_END = Set.of("WHERE", "GROUP", "HAVING", "ORDER", "UNION", "INTERSECT",
            "EXCEPT");
    /** Words that end a select list only before a count, being names otherwise. */
    private static final Set<String> COUNTED_LIST_END = Set.of("LIMIT", "OFFSET", "FETCH");
    private static final Set<String> COUNTS = Set.of("ALL", "FIRST", "NEXT");
    /** The reserved words an expression can end with, which are no alias and no column. */
    private static final Set<String> VALUE_KEYWORDS = Set.of("END", "NULL", "TRUE", "FALSE", "CURRENT_DATE",
            "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER", "CURRENT_CATALOG", "CURRENT_SCHEMA", "CURRENT_PATH",
            "LOCALTIME", "LOCALTIMESTAMP");
    /** The words an operand follows, so that a name after one is no alias. */
    private static final Set<String> BEFORE_OPERAND = Set.of("AND", "OR", "NOT", "IS", "IN", "LIKE", "ESCAPE",
            "BETWEEN", "FROM", "ZONE", "OVER", "TO", "ANY", "ALL", "SOME", "SELECT", "DISTINCT");
    private static final Set<String> INTERVAL_UNITS = Set.of("YEAR", "MONTH", "DAY", "HOUR", "MINUTE", "SECOND");

    private AthenaColumnNames() {
    }

    /**
     * A query with its unnamed columns named, when {@code placeholder} is null, or else to describe: its unnamed
     * columns are those named {@code placeholder} and a number.
     */
    record Named(String sql, String placeholder) {
    }

    private record SelectList(List<Span> unnamed, List<Integer> positions, boolean star) {
    }

    /** {@code sql} with its unnamed result columns named; as it is when it is no query with a select list. */
    static Named name(String sql) {
        List<Span> tokens = TrinoSqlCompatibility.tokens(sql, sql.length());
        int outer = outerSelect(sql, tokens);
        if (outer < 0) {
            return new Named(sql, null);
        }
        SelectList list = selectList(sql, tokens, outer);
        if (!list.star() && list.positions().stream().noneMatch(position -> sql.toLowerCase(Locale.ROOT)
                .contains(PREFIX + position))) {
            return new Named(aliased(sql, list.unnamed(), i -> PREFIX + list.positions().get(i)), null);
        }
        return marked(sql);
    }

    /** {@code sql} to describe, whatever its columns: each it leaves unnamed gets a placeholder. */
    static Named marked(String sql) {
        List<Span> tokens = TrinoSqlCompatibility.tokens(sql, sql.length());
        List<Span> unnamed = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (isWord(sql, tokens, i, "SELECT")) {
                unnamed.addAll(selectList(sql, tokens, i).unnamed());
            }
        }
        if (unnamed.isEmpty()) {
            return new Named(sql, null);
        }
        unnamed.sort(Comparator.comparingInt(Span::end));
        String placeholder = PLACEHOLDER;
        while (sql.toLowerCase(Locale.ROOT).contains(placeholder)) {
            placeholder += "_";
        }
        String prefix = placeholder;
        return new Named(aliased(sql, unnamed, i -> prefix + i), prefix);
    }

    /** {@code sql} with each of {@code items}, in order, given the alias {@code name} has for its index. */
    private static String aliased(String sql, List<Span> items, IntFunction<String> name) {
        StringBuilder out = new StringBuilder(sql.length());
        int from = 0;
        for (int i = 0; i < items.size(); i++) {
            int end = items.get(i).end();
            out.append(sql, from, end).append(" AS \"").append(name.apply(i)).append('"');
            from = end;
        }
        return out.append(sql, from, sql.length()).toString();
    }

    /** Whether {@code column}, as described for a {@link Named} with {@code placeholder}, is one it left unnamed. */
    static boolean isUnnamed(String column, String placeholder) {
        // DuckDB numbers the repeats of a name: floci_unnamed_0, floci_unnamed_0_1.
        return placeholder != null && column.startsWith(placeholder)
                && REPEATED_NUMBER.matcher(column.substring(placeholder.length())).matches();
    }

    /**
     * {@code query}, in DuckDB's syntax, with its columns named {@code columns}, as described for its {@link Named},
     * and each unnamed one by its position. DuckDB keeps the order of a subquery's rows.
     */
    static String renamed(String query, List<String> columns, String placeholder) {
        StringBuilder out = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.size(); i++) {
            String column = isUnnamed(columns.get(i), placeholder) ? PREFIX + i : columns.get(i);
            out.append(i == 0 ? "" : ", ").append('#').append(i + 1).append(" AS ")
                    .append(GlueViewDdlBuilder.quote(column));
        }
        // A line break ends a comment on the query's last line.
        return out.append(" FROM (").append(query).append("\n)").toString();
    }

    /** Index of the {@code SELECT} whose list names the query's columns, the first of a set operation; -1 for none. */
    private static int outerSelect(String sql, List<Span> tokens) {
        int i = 0;
        while (i < tokens.size() && first(sql, tokens, i) == '(') {
            i++;
        }
        if (isWord(sql, tokens, i, "SELECT")) {
            return i;
        }
        if (!isWord(sql, tokens, i, "WITH")) {
            return -1;
        }
        int depth = 0;
        for (; i < tokens.size() && depth >= 0; i++) {
            depth += nesting(sql, tokens, i);
            if (depth == 0 && isWord(sql, tokens, i, "SELECT")) {
                return i;
            }
        }
        return -1;
    }

    /** The unnamed items of the {@code SELECT} at the token {@code select}, and whether its list has a {@code *}. */
    private static SelectList selectList(String sql, List<Span> tokens, int select) {
        List<Span> unnamed = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        boolean star = false;
        int first = select + 1;
        if (isWord(sql, tokens, first, "DISTINCT") || isWord(sql, tokens, first, "ALL")) {
            first++;
        }
        int depth = 0;
        int position = 0;
        for (int i = first; i <= tokens.size(); i++) {
            int nesting = i == tokens.size() ? 0 : nesting(sql, tokens, i);
            boolean last = i == tokens.size() || depth + nesting < 0 || depth == 0 && endsList(sql, tokens, first, i);
            if (last || depth == 0 && first(sql, tokens, i) == ',') {
                if (i > first) {
                    if (isStar(sql, tokens, first, i)) {
                        star = true;
                    } else if (!isNamed(sql, tokens, first, i)) {
                        unnamed.add(tokens.get(i - 1));
                        positions.add(position);
                    }
                }
                position++;
                first = i + 1;
            }
            if (last) {
                break;
            }
            depth += nesting;
        }
        return new SelectList(unnamed, positions, star);
    }

    private static boolean endsList(String sql, List<Span> tokens, int first, int i) {
        String word = TrinoSqlCompatibility.word(sql, tokens.get(i));
        if (i == first || first(sql, tokens, i) == ';') {
            return i > first;
        }
        if ("FROM".equals(word)) {
            return !isWord(sql, tokens, i - 1, "DISTINCT");
        }
        if ("WINDOW".equals(word)) {
            return isWord(sql, tokens, i + 2, "AS");
        }
        return LIST_END.contains(word) || COUNTED_LIST_END.contains(word) && i + 1 < tokens.size()
                && (Character.isDigit(first(sql, tokens, i + 1))
                        || COUNTS.contains(TrinoSqlCompatibility.word(sql, tokens.get(i + 1))));
    }

    /** Whether the item is {@code *}, {@code t.*} or {@code r.* AS (a, b)}. */
    private static boolean isStar(String sql, List<Span> tokens, int first, int end) {
        for (int i = first; i < end; i++) {
            if (first(sql, tokens, i) == '*' && (i == first || first(sql, tokens, i - 1) == '.')
                    && (i == end - 1 || isWord(sql, tokens, i + 1, "AS"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNamed(String sql, List<Span> tokens, int first, int end) {
        Span last = tokens.get(end - 1);
        String lastWord = TrinoSqlCompatibility.word(sql, last);
        if (!TrinoSqlCompatibility.isName(sql, last) || VALUE_KEYWORDS.contains(lastWord)) {
            return false;
        }
        if (isColumn(sql, tokens, first, end)) {
            return true;
        }
        Span before = tokens.get(end - 2);
        char c = sql.charAt(before.start());
        if (INTERVAL_UNITS.contains(lastWord) && c == '\'' && endsInterval(sql, tokens, first, end - 2)) {
            return false;
        }
        String word = TrinoSqlCompatibility.word(sql, before);
        return "AS".equals(word) || c == ')' || c == ']' || c == '\'' || Character.isDigit(c)
                || TrinoSqlCompatibility.isName(sql, before) && !BEFORE_OPERAND.contains(word);
    }

    /** Whether the string at the token {@code value} is an {@code INTERVAL}'s, its sign aside. */
    private static boolean endsInterval(String sql, List<Span> tokens, int first, int value) {
        int i = value - 1;
        if (i > first && (first(sql, tokens, i) == '-' || first(sql, tokens, i) == '+')) {
            i--;
        }
        return i >= first && isWord(sql, tokens, i, "INTERVAL");
    }

    /** Whether the item is names joined by dots. */
    private static boolean isColumn(String sql, List<Span> tokens, int first, int end) {
        for (int i = first; i < end; i++) {
            boolean name = (i - first) % 2 == 0;
            if (name ? !TrinoSqlCompatibility.isName(sql, tokens.get(i)) : first(sql, tokens, i) != '.') {
                return false;
            }
        }
        return true;
    }

    private static int nesting(String sql, List<Span> tokens, int i) {
        return switch (first(sql, tokens, i)) {
            case '(', '[' -> 1;
            case ')', ']' -> -1;
            default -> 0;
        };
    }

    private static char first(String sql, List<Span> tokens, int i) {
        return sql.charAt(tokens.get(i).start());
    }

    private static boolean isWord(String sql, List<Span> tokens, int i, String word) {
        return i < tokens.size() && word.equals(TrinoSqlCompatibility.word(sql, tokens.get(i)));
    }
}
