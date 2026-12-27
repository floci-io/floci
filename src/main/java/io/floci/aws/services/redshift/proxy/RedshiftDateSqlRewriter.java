package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Rewrites Redshift date syntax that PostgreSQL cannot parse directly:
 * <ul>
 *   <li>Bare datepart keywords in {@code DATEADD(day, 1, ts)} and {@code DATEDIFF(day, a, b)}
 *       become lowercase single-quoted string literals so {@code pg_catalog.dateadd} and
 *       {@code pg_catalog.datediff} can resolve them.</li>
 *   <li>Bare {@code SYSDATE} becomes {@code pg_catalog.sysdate()} (or {@code sysdate()} when
 *       already qualified with {@code pg_catalog.}).</li>
 * </ul>
 * Tokenization is delegated to {@link RedshiftAuditSql#tokens(String)}, so string literals, escape
 * strings, dollar-quoted strings, line/block comments (including nested block comments), and quoted
 * identifiers are handled consistently.
 */
public final class RedshiftDateSqlRewriter {

    public static final Set<String> SUPPORTED_DATEPART_WORDS = Set.of(
            "millennium", "millennia", "mil", "mils",
            "century", "centuries", "c", "cent", "cents",
            "decade", "decades", "dec", "decs",
            "year", "years", "y", "yr", "yrs",
            "quarter", "quarters", "qtr", "qtrs",
            "month", "months", "mon", "mons",
            "week", "weeks", "w",
            "day", "days", "d",
            "hour", "hours", "h", "hr", "hrs",
            "minute", "minutes", "m", "min", "mins",
            "second", "seconds", "s", "sec", "secs",
            "millisecond", "milliseconds", "ms", "msec", "msecs", "msecond", "mseconds",
            "millisec", "millisecs", "millisecon",
            "microsecond", "microseconds", "microsec", "microsecs", "usecond", "useconds",
            "us", "usec", "usecs"
    );

    // EXTRACT / DATE_PART-only dateparts so DATEADD/DATEDIFF report unsupported datepart instead of missing column.
    private static final Set<String> EXTRACT_ONLY_DATEPART_WORDS = Set.of(
            "epoch", "dayofweek", "dow", "dw", "weekday",
            "dayofyear", "doy", "dy", "yearday",
            "timezone", "timezone_hour", "timezone_minute"
    );

    private static final Set<String> DECLARATION_PREV_KEYWORDS = Set.of(
            "as", "column", "table", "view", "schema", "index", "sequence", "database",
            "function", "procedure", "constraint", "trigger", "type", "domain", "role",
            "user", "drop", "rename", "with", "recursive", "into", "join"
    );

    private static final Set<String> EXPRESSION_LEADING_KEYWORDS = Set.of(
            "select", "distinct", "all", "where", "and", "or", "not",
            "case", "when", "then", "else", "having", "on", "return", "returning",
            "values", "default", "in", "between", "symmetric", "asymmetric", "is",
            "like", "ilike", "similar",
            "to", "by", "over", "filter", "limit", "offset", "fetch",
            "except", "intersect", "union", "set", "using", "at", "zone",
            "collate", "escape", "any", "some", "array", "row",
            "cast", "extract", "trim", "substring", "overlay", "position",
            "greatest", "least", "coalesce", "nullif", "check"
    );

    private static final Set<String> FROM_EXPRESSION_FUNCTIONS = Set.of(
            "extract", "trim", "substring"
    );

    private static final Set<String> INSERT_QUERY_STARTERS = Set.of(
            "select", "values", "with"
    );

    private static final Set<String> CREATE_TABLE_MODIFIERS = Set.of(
            "global", "local", "temp", "temporary", "unlogged"
    );

    private record Replacement(int start, int end, String text) {
    }

    private RedshiftDateSqlRewriter() {
    }

    static String rewrite(String sql) {
        if (sql == null || sql.isEmpty() || !mightContainDateSyntax(sql)) {
            return sql;
        }

        List<Token> tokens = RedshiftAuditSql.tokens(sql);
        List<Replacement> replacements = new ArrayList<>();

        int depth = 0;
        boolean inInsertInto = false;
        boolean sawInsertTableName = false;
        Deque<Integer> colNameListDepths = new ArrayDeque<>();
        Deque<Boolean> fromExprParenStack = new ArrayDeque<>();

        boolean inCreateTable = false;
        boolean sawCreate = false;
        boolean inUpdate = false;
        boolean inUpdateSet = false;
        boolean sawRename = false;
        int stmtEnd = findStatementEnd(tokens, 0);
        boolean pgCatalogTableAlias = hasPgCatalogTableAlias(tokens, 0, stmtEnd);

        for (int i = 0; i < tokens.size(); i++) {
            Token tok = tokens.get(i);
            Token prev = i > 0 ? tokens.get(i - 1) : null;
            Token prev2 = i > 1 ? tokens.get(i - 2) : null;
            Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;

            if (tok.kind() == Kind.INVALID) {
                continue;
            }

            if (isSymbol(tok, ";")) {
                depth = 0;
                inInsertInto = false;
                sawInsertTableName = false;
                colNameListDepths.clear();
                fromExprParenStack.clear();
                inCreateTable = false;
                sawCreate = false;
                inUpdate = false;
                inUpdateSet = false;
                sawRename = false;
                stmtEnd = findStatementEnd(tokens, i + 1);
                pgCatalogTableAlias = hasPgCatalogTableAlias(tokens, i + 1, stmtEnd);
                continue;
            }

            if (isSymbol(tok, "(")) {
                boolean isInsertColList = inInsertInto && sawInsertTableName && depth == 0
                        && !isSymbol(next, "(")
                        && !(next != null && next.kind() == Kind.WORD
                                && INSERT_QUERY_STARTERS.contains(lower(next)));
                boolean isUsingColList = isWord(prev, "using");
                boolean isOnConflictColList = isWord(prev, "conflict") && isWord(prev2, "on");
                boolean isUpdateTupleTarget = inUpdateSet && depth == 0
                        && (isWord(prev, "set") || isSymbol(prev, ","));
                if (isInsertColList) {
                    inInsertInto = false;
                }
                depth++;
                if (isInsertColList || isUsingColList || isOnConflictColList || isUpdateTupleTarget) {
                    colNameListDepths.push(depth);
                }
                fromExprParenStack.push(prev != null && prev.kind() == Kind.WORD
                        && FROM_EXPRESSION_FUNCTIONS.contains(lower(prev)));
                continue;
            }

            if (isSymbol(tok, ")")) {
                if (!colNameListDepths.isEmpty() && colNameListDepths.peek() == depth) {
                    colNameListDepths.pop();
                }
                if (!fromExprParenStack.isEmpty()) {
                    fromExprParenStack.pop();
                }
                if (depth > 0) {
                    depth--;
                }
                continue;
            }

            if (depth == 0 && tok.kind() == Kind.WORD) {
                String word = lower(tok);
                if (word.equals("insert")) {
                    inInsertInto = false;
                    sawInsertTableName = false;
                } else if (word.equals("into") && isWord(prev, "insert")) {
                    inInsertInto = true;
                    sawInsertTableName = false;
                } else if (inInsertInto) {
                    if (word.equals("values") || word.equals("select") || word.equals("default")) {
                        inInsertInto = false;
                        sawInsertTableName = false;
                    } else if (!word.equals("only") && prev != null && !isSymbol(prev, ".")) {
                        sawInsertTableName = true;
                    }
                }

                if (word.equals("create")) {
                    sawCreate = true;
                    inCreateTable = false;
                } else if (sawCreate && word.equals("table")) {
                    inCreateTable = true;
                    sawCreate = false;
                } else if (sawCreate && !CREATE_TABLE_MODIFIERS.contains(word)) {
                    sawCreate = false;
                } else if (inCreateTable && word.equals("as")) {
                    inCreateTable = false;
                }

                if (word.equals("update")
                        && (prev == null || isSymbol(prev, ";") || isSymbol(prev, ")") || isWord(prev, "do"))) {
                    inUpdate = true;
                    inUpdateSet = false;
                } else if (inUpdate && word.equals("set")) {
                    inUpdateSet = true;
                } else if (inUpdateSet && (word.equals("where") || word.equals("from") || word.equals("returning"))) {
                    inUpdateSet = false;
                    inUpdate = false;
                }

                if (word.equals("rename")) {
                    sawRename = true;
                }
            } else if (depth == 0 && inInsertInto && tok.kind() == Kind.IDENTIFIER) {
                if (prev != null && !isSymbol(prev, ".")) {
                    sawInsertTableName = true;
                }
            }

            if (tok.kind() != Kind.WORD) {
                continue;
            }

            String word = lower(tok);
            if (word.equals("dateadd") || word.equals("datediff")) {
                maybeRewriteDateFunction(tokens, i, replacements);
            } else if (word.equals("sysdate")) {
                boolean skipRenameTarget = sawRename && isWord(prev, "to");
                if (!skipRenameTarget) {
                    boolean inFromExpr = Boolean.TRUE.equals(fromExprParenStack.peek());
                    maybeRewriteSysdate(tokens, i, depth, !colNameListDepths.isEmpty(), inFromExpr,
                            inCreateTable, inUpdateSet, pgCatalogTableAlias, replacements);
                }
            }
        }

        if (replacements.isEmpty()) {
            return sql;
        }
        return applyReplacements(sql, replacements);
    }

    private static void maybeRewriteDateFunction(List<Token> tokens, int i, List<Replacement> replacements) {
        if (i + 3 >= tokens.size()) {
            return;
        }
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        if (prev != null) {
            if (isSymbol(prev, ".") && !isPgCatalogQualified(tokens, i)) {
                return;
            }
            if (isWord(prev, "function") || isWord(prev, "procedure")) {
                return;
            }
        }
        Token open = tokens.get(i + 1);
        Token part = tokens.get(i + 2);
        Token comma = tokens.get(i + 3);
        String partLower = lower(part);
        if (isSymbol(open, "(")
                && part.kind() == Kind.WORD
                && isSymbol(comma, ",")
                && (SUPPORTED_DATEPART_WORDS.contains(partLower)
                        || EXTRACT_ONLY_DATEPART_WORDS.contains(partLower))) {
            replacements.add(new Replacement(part.start(), part.end(), "'" + partLower + "'"));
        }
    }

    private static void maybeRewriteSysdate(
            List<Token> tokens,
            int i,
            int depth,
            boolean inColNameList,
            boolean inFromExpr,
            boolean inCreateTable,
            boolean inUpdateSet,
            boolean pgCatalogTableAlias,
            List<Replacement> replacements) {
        Token tok = tokens.get(i);
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        Token prev2 = i > 1 ? tokens.get(i - 2) : null;
        Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;

        if (isSymbol(next, "(") || isSymbol(next, ".")) {
            return;
        }
        if (inColNameList) {
            return;
        }

        boolean pgCatalogQualified = !pgCatalogTableAlias
                && isSymbol(prev, ".") && isPgCatalogQualified(tokens, i);
        if (prev != null) {
            if (isSymbol(prev, ":")) {
                return;
            }
            if (isSymbol(prev, ".") && !pgCatalogQualified) {
                return;
            }
        }

        if (inUpdateSet && depth == 0 && isSymbol(next, "=")
                && (isWord(prev, "set") || isSymbol(prev, ","))) {
            return;
        }

        if (inCreateTable && depth == 1
                && (isSymbol(prev, "(") || isSymbol(prev, ","))
                && next != null && (next.kind() == Kind.WORD || next.kind() == Kind.IDENTIFIER)) {
            return;
        }

        if (prev != null) {
            if (isWord(prev, "from")) {
                boolean allowedFromExpr = inFromExpr || isWord(prev2, "distinct");
                if (!allowedFromExpr) {
                    return;
                }
            } else {
                if (prev.kind() == Kind.WORD && DECLARATION_PREV_KEYWORDS.contains(lower(prev))) {
                    return;
                }
                // CTE name following a comma: , sysdate AS (...)
                if (isSymbol(prev, ",") && isWord(next, "as")
                        && i + 2 < tokens.size() && isSymbol(tokens.get(i + 2), "(")) {
                    return;
                }
                // Implicit column or table alias.
                if (isSymbol(prev, ")")
                        || isSymbol(prev, "]")
                        || prev.kind() == Kind.STRING
                        || prev.kind() == Kind.IDENTIFIER) {
                    return;
                }
                if (prev.kind() == Kind.WORD && !EXPRESSION_LEADING_KEYWORDS.contains(lower(prev))) {
                    return;
                }
            }
        }

        String replacement = pgCatalogQualified ? "sysdate()" : "pg_catalog.sysdate()";
        replacements.add(new Replacement(tok.start(), tok.end(), replacement));
    }

    private static boolean isPgCatalogQualified(List<Token> tokens, int i) {
        if (i < 2) {
            return false;
        }
        Token dot = tokens.get(i - 1);
        Token schema = tokens.get(i - 2);
        if (!isSymbol(dot, ".") || !isWord(schema, "pg_catalog")) {
            return false;
        }
        return i < 3 || !isSymbol(tokens.get(i - 3), ".");
    }

    private static int findStatementEnd(List<Token> tokens, int start) {
        for (int i = start; i < tokens.size(); i++) {
            if (isSymbol(tokens.get(i), ";")) {
                return i;
            }
        }
        return tokens.size();
    }

    private static boolean hasPgCatalogTableAlias(List<Token> tokens, int start, int end) {
        for (int i = start; i < end; i++) {
            Token tok = tokens.get(i);
            if (isWord(tok, "as") && i + 1 < end && isWord(tokens.get(i + 1), "pg_catalog")) {
                return true;
            }
            if ((isWord(tok, "from") || isWord(tok, "join")) && i + 1 < end) {
                int cursor = i + 1;
                if (isWord(tokens.get(cursor), "only")) {
                    cursor++;
                }
                if (cursor < end && isIdentToken(tokens.get(cursor))) {
                    cursor++;
                    while (cursor + 1 < end && isSymbol(tokens.get(cursor), ".")
                            && isIdentToken(tokens.get(cursor + 1))) {
                        cursor += 2;
                    }
                    if (cursor < end && isWord(tokens.get(cursor), "pg_catalog")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isIdentToken(Token tok) {
        return tok.kind() == Kind.WORD || tok.kind() == Kind.IDENTIFIER;
    }

    private static boolean isSymbol(Token tok, String expected) {
        return tok != null && tok.kind() == Kind.SYMBOL && expected.equals(tok.text());
    }

    private static boolean isWord(Token tok, String expectedLower) {
        return tok != null && tok.keyword(expectedLower);
    }

    private static String lower(Token tok) {
        return tok.text().toLowerCase(Locale.ROOT);
    }

    private static boolean mightContainDateSyntax(String sql) {
        return containsIgnoreCase(sql, "dateadd")
                || containsIgnoreCase(sql, "datediff")
                || containsIgnoreCase(sql, "sysdate");
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        int max = haystack.length() - needle.length();
        for (int i = 0; i <= max; i++) {
            if (haystack.regionMatches(true, i, needle, 0, needle.length())) {
                return true;
            }
        }
        return false;
    }

    private static String applyReplacements(String sql, List<Replacement> replacements) {
        StringBuilder sb = new StringBuilder(sql.length() + replacements.size() * 12);
        int cursor = 0;
        for (Replacement r : replacements) {
            sb.append(sql, cursor, r.start);
            sb.append(r.text);
            cursor = r.end;
        }
        sb.append(sql, cursor, sql.length());
        return sb.toString();
    }
}
