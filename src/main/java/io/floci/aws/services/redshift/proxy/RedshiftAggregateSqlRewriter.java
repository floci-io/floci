package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftConditionalSqlRewriter.ParsedCall;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.RoutineContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rewrites the aggregate syntax of Redshift that no PostgreSQL function can take, into the helpers of the bootstrap
 * script. Each helper has the name of the function it stands for, which keeps the name of the output column.
 *
 * <ul>
 *   <li>{@code LISTAGG(...) [WITHIN GROUP (ORDER BY ...)]} becomes {@code string_agg} with the same order, checked for
 *       size by {@code floci_internal.listagg}.</li>
 *   <li>With {@code DISTINCT} or {@code OVER} it becomes the aggregate {@code floci_internal.listagg}, which orders and
 *       deduplicates its rows itself, because PostgreSQL takes neither {@code ORDER BY} nor {@code DISTINCT} in a
 *       window aggregate. The {@code OVER} clause stays after it as written. A delimiter that is not a plain string or
 *       a bound parameter goes there too, because that aggregate refuses one that differs between rows.</li>
 *   <li>{@code RATIO_TO_REPORT(x) OVER (...)} passes {@code x} and {@code SUM(x) OVER (...)}, both as
 *       {@code DOUBLE PRECISION}, since a {@code SUM} of {@code REAL} would lose small values. When {@code x} calls
 *       {@code RANDOM}, which would give the two a different value, an aggregate returns the ratios of all rows and
 *       {@code row_number()} picks the one of the current row.</li>
 *   <li>{@code APPROXIMATE COUNT(DISTINCT x)} is counted exactly.</li>
 * </ul>
 *
 * <p>{@code MEDIAN} needs no rewrite: the bootstrap script defines it as an aggregate.
 */
final class RedshiftAggregateSqlRewriter {

    /** Calls nested deeper than this are left as written, so SQL input cannot exhaust the proxy's stack. */
    private static final int MAX_EXPRESSION_NESTING_DEPTH = 100;

    private static final Pattern BOUND_PARAMETER = Pattern.compile("\\$\\d+");

    private static final Set<String> NAMES = Set.of("listagg", "ratio_to_report", "approximate");

    /** What replaces the tokens up to and including {@code lastTokenIndex}. */
    private record Rewritten(int lastTokenIndex, String text) {
    }

    /** One {@code WITHIN GROUP} sort key. */
    private record SortKey(String expression, boolean descending) {
    }

    private RedshiftAggregateSqlRewriter() {
    }

    static String rewrite(String sql) {
        return rewrite(sql, 0, 0);
    }

    private static String rewrite(String sql, int bodyDepth, int expressionDepth) {
        if (sql == null || expressionDepth >= MAX_EXPRESSION_NESTING_DEPTH
                || NAMES.stream().noneMatch(name -> RedshiftDateSqlRewriter.containsIgnoreCase(sql, name))) {
            return sql;
        }
        List<Token> tokens = RedshiftAuditSql.tokens(sql);
        List<Replacement> replacements = new ArrayList<>();
        int depth = 0;
        RoutineContext routineContext = routineContext(tokens, 0);

        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (RedshiftDateSqlRewriter.isSymbol(token, ";")) {
                depth = 0;
                routineContext = routineContext(tokens, i + 1);
            } else if (RedshiftDateSqlRewriter.isSymbol(token, "(")) {
                depth++;
            } else if (RedshiftDateSqlRewriter.isSymbol(token, ")")) {
                depth = Math.max(0, depth - 1);
            } else if (depth == 0 && token.kind() == Kind.STRING) {
                RedshiftDateSqlRewriter.maybeRewriteRoutineBody(token, i > 0 ? tokens.get(i - 1) : null,
                        routineContext, bodyDepth, inner -> rewrite(inner, bodyDepth + 1, expressionDepth),
                        replacements);
            } else if (isApproximateCount(tokens, i)) {
                replacements.add(new Replacement(token.start(), tokens.get(i + 1).start(), ""));
            } else if (token.kind() == Kind.WORD && isSymbolAt(tokens, i + 1, "(")) {
                int nameStart = RedshiftDateSqlRewriter.isPgCatalogQualified(tokens, i) ? i - 2 : i;
                if ((nameStart == i && isSymbolAt(tokens, i - 1, "."))
                        || RedshiftConditionalSqlRewriter.isObjectNamePosition(tokens, nameStart)) {
                    continue;
                }
                Rewritten call = switch (RedshiftDateSqlRewriter.lower(token)) {
                    case "listagg" -> rewriteListagg(sql, tokens, i, bodyDepth, expressionDepth);
                    case "ratio_to_report" -> rewriteRatioToReport(sql, tokens, i, bodyDepth, expressionDepth);
                    default -> null;
                };
                if (call != null) {
                    replacements.add(new Replacement(tokens.get(nameStart).start(),
                            tokens.get(call.lastTokenIndex()).end(), call.text()));
                    i = call.lastTokenIndex();
                }
            }
        }
        return replacements.isEmpty() ? sql : RedshiftDateSqlRewriter.applyReplacements(sql, replacements);
    }

    static RoutineContext routineContext(List<Token> tokens, int start) {
        return RedshiftDateSqlRewriter.detectRoutineContext(tokens, start,
                RedshiftDateSqlRewriter.findStatementEnd(tokens, start));
    }

    private static boolean isApproximateCount(List<Token> tokens, int i) {
        return isWordAt(tokens, i, "approximate") && isWordAt(tokens, i + 1, "count")
                && isSymbolAt(tokens, i + 2, "(") && isWordAt(tokens, i + 3, "distinct");
    }

    private static Rewritten rewriteListagg(String sql, List<Token> tokens, int name, int bodyDepth,
                                            int expressionDepth) {
        ParsedCall call = RedshiftConditionalSqlRewriter.parseCall(sql, tokens, name + 1);
        if (call == null || call.args().size() > 2 || isCteName(tokens, call.closeParenIndex())) {
            return null;
        }
        String value = call.args().getFirst();
        List<Token> valueTokens = RedshiftAuditSql.tokens(value);
        boolean distinct = isWordAt(valueTokens, 0, "distinct");
        if (distinct || isWordAt(valueTokens, 0, "all")) {
            if (valueTokens.size() == 1) {
                return null;
            }
            value = value.substring(valueTokens.get(1).start());
        }

        int last = call.closeParenIndex();
        String orderBy = "";
        List<SortKey> keys = new ArrayList<>();
        if (isWordAt(tokens, last + 1, "within") && isWordAt(tokens, last + 2, "group")
                && isSymbolAt(tokens, last + 3, "(")) {
            ParsedCall order = RedshiftConditionalSqlRewriter.parseCall(sql, tokens, last + 3);
            if (order == null || !addSortKeys(order.args(), keys)) {
                return null;
            }
            orderBy = " " + rewrite(String.join(", ", order.args()), bodyDepth, expressionDepth + 1);
            last = order.closeParenIndex();
        }

        String rewrittenValue = "(" + rewrite(value, bodyDepth, expressionDepth + 1) + ")";
        String delimiter = call.args().size() == 2
                ? "(" + rewrite(call.args().get(1), bodyDepth, expressionDepth + 1) + ")" : "NULL";
        boolean fixedDelimiter = call.args().size() < 2 || isStringOrParameter(call.args().get(1));
        if (!distinct && fixedDelimiter && !isWordAt(tokens, last + 1, "over")) {
            return new Rewritten(last, "floci_internal.listagg(string_agg(NULLIF(" + rewrittenValue + "::text, ''), "
                    + delimiter + "::text" + orderBy + "))");
        }
        List<String> expressions = keys.stream().map(key -> "floci_internal.listagg_key("
                + rewrite(key.expression(), bodyDepth, expressionDepth + 1) + ")").toList();
        List<String> directions = keys.stream().map(key -> String.valueOf(key.descending())).toList();
        return new Rewritten(last, "floci_internal.listagg(ROW(" + rewrittenValue + ", " + delimiter + ", "
                + distinct + ", " + array(expressions) + ", " + array(directions) + ")::floci_internal.listagg_item)");
    }

    /** Whether an expression is a string literal or a parameter without a cast, which PostgreSQL gives no type of its own. */
    static boolean isStringOrParameter(String expression) {
        List<Token> tokens = RedshiftAuditSql.tokens(expression);
        return tokens.size() == 1 && tokens.getFirst().kind() == Kind.STRING
                || BOUND_PARAMETER.matcher(expression.strip()).matches();
    }

    /** Whether what looks like a call is the name and column list of a common table expression. */
    private static boolean isCteName(List<Token> tokens, int closeParen) {
        return isWordAt(tokens, closeParen + 1, "as") && (isSymbolAt(tokens, closeParen + 2, "(")
                || isWordAt(tokens, closeParen + 2, "materialized") || isWordAt(tokens, closeParen + 2, "not"));
    }

    private static String array(List<String> elements) {
        return elements.isEmpty() ? "'{}'" : "ARRAY[" + String.join(", ", elements) + "]";
    }

    /** Reads {@code ORDER BY key [ASC | DESC] [NULLS FIRST | LAST], ...}, or returns false when it is not one. */
    private static boolean addSortKeys(List<String> items, List<SortKey> keys) {
        for (int i = 0; i < items.size(); i++) {
            String item = items.get(i);
            List<Token> tokens = RedshiftAuditSql.tokens(item);
            int first = 0;
            if (i == 0) {
                if (!isWordAt(tokens, 0, "order") || !isWordAt(tokens, 1, "by")) {
                    return false;
                }
                first = 2;
            }
            int end = tokens.size();
            Boolean nullsFirst = null;
            if (isWordAt(tokens, end - 2, "nulls")
                    && (isWordAt(tokens, end - 1, "first") || isWordAt(tokens, end - 1, "last"))) {
                nullsFirst = isWordAt(tokens, end - 1, "first");
                end -= 2;
            }
            boolean descending = isWordAt(tokens, end - 1, "desc");
            if (descending || isWordAt(tokens, end - 1, "asc")) {
                end--;
            }
            if (end <= first) {
                return false;
            }
            String expression = item.substring(tokens.get(first).start(), tokens.get(end - 1).end());
            // NULLs sort as the highest value, so only the opposite placement needs a key of its own.
            if (nullsFirst != null && nullsFirst != descending) {
                keys.add(new SortKey("(" + expression + ") IS NULL", nullsFirst));
            }
            keys.add(new SortKey(expression, descending));
        }
        return true;
    }

    private static Rewritten rewriteRatioToReport(String sql, List<Token> tokens, int name, int bodyDepth,
                                                  int expressionDepth) {
        ParsedCall call = RedshiftConditionalSqlRewriter.parseCall(sql, tokens, name + 1);
        // The argument is written twice, so a nested call, which no window function takes, would grow exponentially.
        if (call == null || call.args().size() != 1 || hasCall(call.args().getFirst(), "ratio_to_report")) {
            return null;
        }
        int over = call.closeParenIndex() + 1;
        if (!isWordAt(tokens, over, "over") || over + 1 >= tokens.size()) {
            return null;
        }
        int last = isSymbolAt(tokens, over + 1, "(") ? closingParen(tokens, over + 1, tokens.size()) : over + 1;
        if (last < 0) {
            return null;
        }
        String value = "(" + rewrite(call.args().getFirst(), bodyDepth, expressionDepth + 1) + ")::float8";
        String window = rewrite(sql.substring(tokens.get(over).start(), tokens.get(last).end()), bodyDepth,
                expressionDepth + 1);
        if (hasCall(call.args().getFirst(), "random")) {
            // Only here, because the array of ratios is slow to carry through a query with several windows.
            return new Rewritten(last, "(floci_internal.ratio_to_report(" + value + ") " + window
                    + ")[row_number() " + window + "]");
        }
        return new Rewritten(last, "floci_internal.ratio_to_report(" + value + ", SUM(" + value + ") " + window + ")");
    }

    private static boolean hasCall(String sql, String function) {
        List<Token> tokens = RedshiftAuditSql.tokens(sql);
        for (int i = 0; i < tokens.size(); i++) {
            if (isWordAt(tokens, i, function) && isSymbolAt(tokens, i + 1, "(")) {
                return true;
            }
        }
        return false;
    }

    /** The index of the parenthesis closing the one at {@code open}, or -1 when the statement, or {@code end}, comes before it. */
    static int closingParen(List<Token> tokens, int open, int end) {
        int depth = 0;
        for (int i = open; i < end; i++) {
            Token token = tokens.get(i);
            if (token.kind() == Kind.INVALID || RedshiftDateSqlRewriter.isSymbol(token, ";")) {
                return -1;
            }
            if (RedshiftDateSqlRewriter.isSymbol(token, "(")) {
                depth++;
            } else if (RedshiftDateSqlRewriter.isSymbol(token, ")") && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isWordAt(List<Token> tokens, int index, String word) {
        return index >= 0 && index < tokens.size() && RedshiftDateSqlRewriter.isWord(tokens.get(index), word);
    }

    private static boolean isSymbolAt(List<Token> tokens, int index, String symbol) {
        return index >= 0 && index < tokens.size() && RedshiftDateSqlRewriter.isSymbol(tokens.get(index), symbol);
    }
}
