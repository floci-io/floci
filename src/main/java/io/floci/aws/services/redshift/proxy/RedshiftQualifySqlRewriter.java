package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.RoutineContext;
import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.TableRef;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner.quoteIdentifier;
import static io.floci.aws.services.redshift.proxy.RedshiftAggregateSqlRewriter.closingParen;
import static io.floci.aws.services.redshift.proxy.RedshiftAggregateSqlRewriter.routineContext;
import static io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.applyReplacements;
import static io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.isSymbol;

/**
 * Rewrites Redshift's {@code QUALIFY} clause into a derived table that PostgreSQL can execute.
 *
 * <p>PostgreSQL does not support {@code QUALIFY}. Each {@code SELECT} block that contains a
 * {@code QUALIFY} clause is wrapped from innermost to outermost so that the predicate (with
 * select-list alias references expanded) is evaluated in the inner query as a hidden boolean
 * column, filtered by an outer {@code WHERE}, and omitted from the outer projection.
 *
 * <p>Redshift inlines an alias, so a volatile expression runs again for each reference, and prefers a
 * {@code FROM} column of the same name to it. The columns of a table are not known here, so PostgreSQL's own
 * scoping makes that choice where it can, see {@link #resolveAlias}. An alias of a window function or an
 * aggregate, a constant, and any alias in a grouped block or over {@code JOIN ... USING} is taken for an alias
 * even when a table has a column of that name.
 *
 * <p>Tokenization is delegated to {@link RedshiftAuditSql#tokens(String)}. Statements with
 * unclosed quotes/comments, {@code SELECT *} over {@code NATURAL JOIN} / {@code JOIN ... USING},
 * or {@code SELECT *} over relations whose column names cannot be determined statically are left
 * unchanged so PostgreSQL reports the error directly.
 */
public final class RedshiftQualifySqlRewriter {

    private static final Pattern QUALIFY_PROBE = Pattern.compile("(?i)\\bqualify\\b");

    private static final Set<String> SET_OPERATORS = Set.of("UNION", "INTERSECT", "EXCEPT", "MINUS");

    private static final Set<String> TRAILING_CLAUSE_KEYWORDS = Set.of("LIMIT", "OFFSET", "FETCH", "FOR");

    private static final Set<String> SELECT_TERMINATING_CLAUSES = Set.of(
            "FROM", "WHERE", "GROUP", "HAVING", "WINDOW", "QUALIFY", "ORDER",
            "LIMIT", "OFFSET", "FETCH", "FOR", "UNION", "INTERSECT", "EXCEPT", "MINUS");

    private static final Set<String> JOIN_KEYWORDS = Set.of(
            "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "OUTER");

    private static final Set<String> NON_ALIAS_END_KEYWORDS = Set.of(
            "NULL", "TRUE", "FALSE", "END", "SYSDATE", "CURRENT_DATE", "CURRENT_TIME",
            "CURRENT_TIMESTAMP", "LOCALTIME", "LOCALTIMESTAMP", "CURRENT_USER", "SESSION_USER",
            "USER", "CURRENT_CATALOG", "CURRENT_SCHEMA", "CURRENT_ROLE", "DEFAULT",
            "SELECT", "FROM", "WHERE", "GROUP", "HAVING", "WINDOW", "QUALIFY",
            "ORDER", "LIMIT", "OFFSET", "FETCH", "FOR", "UNION", "INTERSECT", "EXCEPT", "MINUS");

    private static final Set<String> NON_ALIAS_PREV_KEYWORDS = Set.of(
            "AND", "OR", "NOT", "IS", "IN", "LIKE", "ILIKE", "SIMILAR", "TO", "BETWEEN",
            "SYMMETRIC", "ASYMMETRIC", "CASE", "WHEN", "THEN", "ELSE", "ESCAPE", "COLLATE",
            "OVER", "FILTER", "WITHIN", "AT", "ZONE", "DISTINCT", "ALL", "SELECT", "CAST",
            "ANY", "SOME", "ARRAY", "ROW", "EXISTS", "FROM", "INTERVAL");

    /** The words Redshift reserves that an expression may hold, none of which names a column unless quoted. */
    private static final Set<String> RESERVED_EXPRESSION_WORDS = Set.of(
            "AND", "OR", "NOT", "IS", "NULL", "TRUE", "FALSE", "IN", "BETWEEN", "LIKE", "ILIKE", "SIMILAR", "TO",
            "CASE", "WHEN", "THEN", "ELSE", "END", "PARTITION", "ORDER", "GROUP", "ASC", "DESC", "NULLS", "WHERE",
            "CAST", "AS", "DISTINCT", "ALL", "ANY", "SOME", "ARRAY", "COLLATE", "USING", "FROM", "FOR", "SELECT",
            "HAVING", "LIMIT", "OFFSET", "UNION", "INTERSECT", "EXCEPT", "MINUS", "WITH", "ON", "BOTH", "LEADING",
            "TRAILING", "PLACING", "OVERLAPS", "INTERVAL", "SYSDATE", "CURRENT_DATE", "CURRENT_TIME",
            "CURRENT_TIMESTAMP", "LOCALTIME", "LOCALTIMESTAMP", "CURRENT_USER", "SESSION_USER", "USER", "RESPECT",
            "IGNORE", "DEFAULT");

    /** The words an operand follows. After any other word, the next one continues or ends the expression. */
    private static final Set<String> OPERAND_INTRODUCERS = Set.of(
            "AND", "OR", "NOT", "IN", "LIKE", "ILIKE", "TO", "BETWEEN", "SYMMETRIC", "ASYMMETRIC", "ESCAPE", "CASE",
            "WHEN", "THEN", "ELSE", "BY", "DISTINCT", "ALL", "ANY", "SOME", "FROM", "FOR", "USING", "WHERE", "HAVING",
            "ON", "ZONE", "BOTH", "LEADING", "TRAILING", "PLACING", "OVERLAPS");

    /** Reserved words only: any other word may name a column that the clause before {@code QUALIFY} ends with. */
    private static final Set<String> QUALIFY_PREV_BLOCK_KEYWORDS = Set.of(
            "WHERE", "HAVING", "ON", "AND", "OR", "NOT", "IS", "IN", "BETWEEN", "LIKE",
            "ILIKE", "CASE", "WHEN", "THEN", "ELSE", "FROM", "JOIN", "INNER", "LEFT", "RIGHT",
            "FULL", "CROSS", "NATURAL", "OUTER", "USING", "SELECT", "DISTINCT", "ALL", "AS",
            "INTO", "COLLATE", "CAST", "ANY", "SOME", "GROUP", "ORDER");

    private static final Set<String> QUALIFY_NEXT_BLOCK_KEYWORDS = Set.of(
            "FROM", "WHERE", "GROUP", "HAVING", "WINDOW", "QUALIFY", "ORDER", "LIMIT",
            "OFFSET", "FETCH", "FOR", "UNION", "INTERSECT", "EXCEPT", "MINUS", "JOIN",
            "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "OUTER", "ON", "USING",
            "AND", "OR", "IS", "IN", "BETWEEN", "LIKE", "ILIKE", "THEN", "ELSE", "END",
            "ASC", "DESC", "NULLS", "AS");

    private static final Set<String> BINARY_SYMBOLS = Set.of(
            "+", "-", "*", "/", "%", "^", "=", "<", ">", "!", "&", "|", "~", "#", "@",
            "?", ":", ".", ",", "(", "[");

    private static final Set<String> QUALIFY_NEXT_BLOCK_SYMBOLS = Set.of(
            "=", "<", ">", "*", "/", "%", "^", "!", "&", "|", "~", ":", ".", ",", ")", ";");

    private static final Set<String> ORDINAL_EXPRESSION_STOP = Set.of(
            "ASC", "DESC", "USING", "NULLS");

    private static final Set<String> INTERVAL_UNITS = Set.of(
            "YEAR", "YEARS", "MONTH", "MONTHS", "DAY", "DAYS", "HOUR", "HOURS",
            "MINUTE", "MINUTES", "SECOND", "SECONDS");

    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
            "ANY_VALUE", "ARRAY_AGG", "AVG", "BIT_AND", "BIT_OR", "BOOL_AND", "BOOL_OR", "CORR", "COUNT", "COVAR_POP",
            "COVAR_SAMP", "EVERY", "LISTAGG", "MAX", "MEDIAN", "MIN", "MODE", "PERCENTILE_CONT", "PERCENTILE_DISC",
            "STDDEV", "STDDEV_POP", "STDDEV_SAMP", "STRING_AGG", "SUM", "VARIANCE", "VAR_POP", "VAR_SAMP");

    private static final Set<String> DATEPART_FUNCTIONS = Set.of("DATEADD", "DATEDIFF", "DATE_PART", "PGDATE_PART",
            "EXTRACT");

    record Span(int start, int end) {
    }

    record BlockClauses(
            int selectStart,
            int blockEnd,
            int selectListStart,
            int selectListEnd,
            Span intoSpan,
            boolean isDistinct,
            boolean hasDistinctOn,
            Span distinctOnSpan,
            boolean isAll,
            Span fromSpan,
            int fromTokenStart,
            int fromTokenEnd,
            Span whereSpan,
            Span groupBySpan,
            Span havingSpan,
            Span windowSpan,
            Span qualifySpan,
            Span orderBySpan,
            Span trailingSpan) {
    }

    record ParsedItem(
            String rawExpr,
            String outputName,
            String normalizedOutputName,
            boolean hasExplicitAlias,
            String normalizedAlias,
            boolean isStar,
            boolean isQualifiedStar,
            String starQualifier,
            boolean starQualifierHasSchema) {
    }

    /**
     * A relation of {@code FROM}. A named one has its {@code table}, and a subquery the index of its first token as
     * {@code bodyStart}; a function has neither. {@code columnAliases} are the names after the alias.
     */
    record FromRelation(String alias, List<String> knownColumns, boolean wholeRowSafe, TableRef table, int bodyStart,
                        List<String> columnAliases) {

        boolean hasColumn(String name) {
            return knownColumns != null
                    && knownColumns.stream().anyMatch(column -> normalizeOutputName(column).equals(name));
        }
    }

    record FromClause(List<FromRelation> relations, boolean hasNaturalOrUsing) {
    }

    private RedshiftQualifySqlRewriter() {
    }

    /** Rewrites every supported {@code SELECT ... QUALIFY} block in {@code sql}. */
    public static String rewrite(String sql) {
        return rewrite(sql, 0);
    }

    private static String rewrite(String sql, int bodyDepth) {
        if (sql == null || sql.isEmpty() || !QUALIFY_PROBE.matcher(sql).find()) {
            return sql;
        }

        List<Token> initialTokens = RedshiftAuditSql.tokens(sql);
        if (hasInvalidOrUnclosedToken(sql, initialTokens)) {
            return sql;
        }

        String current = rewriteRoutineBodies(sql, initialTokens, bodyDepth);
        int maxPasses = 0;
        for (Token token : initialTokens) {
            if (token.keyword("QUALIFY")) {
                maxPasses++;
            }
        }
        int counter = 0;
        Set<Integer> skippedSelectStarts = new HashSet<>();

        for (int pass = 0; pass < maxPasses; pass++) {
            List<Token> tokens = RedshiftAuditSql.tokens(current);
            if (hasInvalidOrUnclosedToken(current, tokens)) {
                break;
            }
            boolean rewroteThisPass = false;
            int[] depths = computeDepths(tokens);
            for (int i = tokens.size() - 1; i >= 0; i--) {
                Token token = tokens.get(i);
                if (!token.keyword("SELECT") || skippedSelectStarts.contains(token.start())) {
                    continue;
                }
                BlockClauses block = parseSelectBlock(current, tokens, depths, i, bodyDepth > 0);
                if (block == null || block.qualifySpan() == null) {
                    continue;
                }
                Map<String, List<String>> cteColumns = collectVisibleCteColumns(current, tokens, depths, i);
                String rewritten = rewriteBlock(current, tokens, depths, block, cteColumns, ++counter);
                if (rewritten == null) {
                    skippedSelectStarts.add(token.start());
                    continue;
                }
                current = current.substring(0, block.selectStart())
                        + rewritten
                        + current.substring(block.blockEnd());
                skippedSelectStarts.clear();
                rewroteThisPass = true;
                break;
            }
            if (!rewroteThisPass) {
                break;
            }
        }

        return current;
    }

    private static String rewriteRoutineBodies(String sql, List<Token> tokens, int bodyDepth) {
        List<Replacement> replacements = new ArrayList<>();
        int[] depths = computeDepths(tokens);
        RoutineContext routineContext = routineContext(tokens, 0);
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (isSymbol(token, ";")) {
                routineContext = routineContext(tokens, i + 1);
            } else if (depths[i] == 0 && token.kind() == Kind.STRING) {
                RedshiftDateSqlRewriter.maybeRewriteRoutineBody(token, i > 0 ? tokens.get(i - 1) : null,
                        routineContext, bodyDepth, inner -> rewrite(inner, bodyDepth + 1), replacements);
            }
        }
        return replacements.isEmpty() ? sql : applyReplacements(sql, replacements);
    }

    static boolean hasInvalidOrUnclosedToken(String sql, List<Token> tokens) {
        for (Token token : tokens) {
            if (token.kind() == Kind.INVALID) {
                return true;
            }
            if (token.kind() == Kind.IDENTIFIER && !isProperlyClosed(token.text(), '"', false)) {
                return true;
            }
            if (token.kind() == Kind.STRING) {
                String text = token.text();
                if (text.startsWith("$")) {
                    String delimiter = RedshiftAuditSql.dollarDelimiter(sql, token.start());
                    if (delimiter == null || text.length() < delimiter.length() * 2 || !text.endsWith(delimiter)) {
                        return true;
                    }
                } else {
                    int quoteIdx = text.indexOf('\'');
                    if (quoteIdx < 0) {
                        return true;
                    }
                    boolean escapeString = quoteIdx == 1
                            && (text.charAt(0) == 'e' || text.charAt(0) == 'E');
                    if (!isProperlyClosed(text.substring(quoteIdx), '\'', escapeString)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isProperlyClosed(String text, char quote, boolean escapeBackslash) {
        if (text.length() < 2 || text.charAt(0) != quote) {
            return false;
        }
        int i = 1;
        while (i < text.length()) {
            char c = text.charAt(i++);
            if (escapeBackslash && c == '\\' && i < text.length()) {
                i++;
            } else if (c == quote) {
                if (i < text.length() && text.charAt(i) == quote) {
                    i++;
                } else {
                    return i == text.length();
                }
            }
        }
        return false;
    }

    static int[] computeDepths(List<Token> tokens) {
        int[] depths = new int[tokens.size()];
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, ")")) {
                depth--;
            }
            depths[i] = depth;
            if (isSymbol(t, "(")) {
                depth++;
            }
        }
        return depths;
    }

    static BlockClauses parseSelectBlock(String sql, List<Token> tokens, int[] depths, int selectIdx,
                                         boolean inRoutineBody) {
        int baseDepth = depths[selectIdx];
        int selectStart = tokens.get(selectIdx).start();
        boolean afterSetOp = isAfterSetOperator(tokens, selectIdx);

        int blockEndIdx = tokens.size();
        for (int i = selectIdx + 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (depths[i] < baseDepth) {
                blockEndIdx = i;
                break;
            }
            if (depths[i] != baseDepth) {
                continue;
            }
            // LOOP ends the query of a PL/pgSQL FOR statement
            if (isSymbol(t, ";") || (inRoutineBody && t.keyword("LOOP"))) {
                blockEndIdx = i;
                break;
            }
            if (t.kind() == Kind.WORD && SET_OPERATORS.contains(upper(t.text()))) {
                blockEndIdx = i;
                break;
            }
        }

        if (blockEndIdx <= selectIdx + 1) {
            return null;
        }

        int cursor = selectIdx + 1;
        Span intoSpan = null;
        if (tokens.get(cursor).keyword("INTO")) {
            int targetEnd = leadingIntoTargetEnd(tokens, cursor + 1, blockEndIdx);
            intoSpan = new Span(tokens.get(cursor).start(), tokens.get(targetEnd - 1).end());
            cursor = targetEnd;
        }
        boolean isDistinct = false;
        boolean hasDistinctOn = false;
        boolean isAll = false;
        Span distinctOnSpan = null;

        if (cursor < blockEndIdx && depths[cursor] == baseDepth) {
            if (tokens.get(cursor).keyword("DISTINCT")) {
                isDistinct = true;
                cursor++;
                if (cursor < blockEndIdx && depths[cursor] == baseDepth && tokens.get(cursor).keyword("ON")) {
                    int onParen = cursor + 1;
                    if (onParen < blockEndIdx && isSymbol(tokens.get(onParen), "(")) {
                        int closeParen = closingParen(tokens, onParen, blockEndIdx);
                        if (closeParen < 0) {
                            return null;
                        }
                        hasDistinctOn = true;
                        distinctOnSpan = new Span(tokens.get(onParen).end(), tokens.get(closeParen).start());
                        cursor = closeParen + 1;
                    }
                }
            } else if (tokens.get(cursor).keyword("ALL")) {
                isAll = true;
                cursor++;
            }
        }

        if (cursor >= blockEndIdx) {
            return null;
        }

        int selectListStart = tokens.get(cursor).start();

        int fromIdx = -1;
        int whereIdx = -1;
        int groupIdx = -1;
        int havingIdx = -1;
        int windowIdx = -1;
        int qualifyIdx = -1;
        int orderIdx = -1;
        int trailingIdx = -1;

        for (int i = cursor; i < blockEndIdx; i++) {
            if (depths[i] != baseDepth) {
                continue;
            }
            Token t = tokens.get(i);
            if (t.kind() != Kind.WORD) {
                continue;
            }
            String upper = upper(t.text());
            if (!SELECT_TERMINATING_CLAUSES.contains(upper) || isUnreservedName(tokens, i)) {
                continue;
            }
            if ("FROM".equals(upper) && fromIdx < 0 && whereIdx < 0 && groupIdx < 0
                    && havingIdx < 0 && windowIdx < 0 && qualifyIdx < 0 && orderIdx < 0 && trailingIdx < 0
                    && !(i > cursor && tokens.get(i - 1).keyword("DISTINCT"))) {
                fromIdx = i;
            } else if ("WHERE".equals(upper) && whereIdx < 0 && groupIdx < 0
                    && havingIdx < 0 && windowIdx < 0 && qualifyIdx < 0 && orderIdx < 0 && trailingIdx < 0) {
                whereIdx = i;
            } else if ("GROUP".equals(upper) && i + 1 < blockEndIdx && tokens.get(i + 1).keyword("BY")
                    && groupIdx < 0 && havingIdx < 0 && windowIdx < 0 && qualifyIdx < 0
                    && orderIdx < 0 && trailingIdx < 0) {
                groupIdx = i;
            } else if ("HAVING".equals(upper) && havingIdx < 0 && windowIdx < 0
                    && qualifyIdx < 0 && orderIdx < 0 && trailingIdx < 0) {
                havingIdx = i;
            } else if ("WINDOW".equals(upper) && windowIdx < 0 && qualifyIdx < 0
                    && orderIdx < 0 && trailingIdx < 0) {
                windowIdx = i;
            } else if ("QUALIFY".equals(upper) && qualifyIdx < 0 && orderIdx < 0 && trailingIdx < 0
                    && isQualifyClausePosition(tokens, i, blockEndIdx)) {
                qualifyIdx = i;
            } else if ("ORDER".equals(upper) && i + 1 < blockEndIdx && tokens.get(i + 1).keyword("BY")
                    && orderIdx < 0 && trailingIdx < 0) {
                orderIdx = i;
            } else if (TRAILING_CLAUSE_KEYWORDS.contains(upper) && trailingIdx < 0) {
                trailingIdx = i;
            }
        }

        if (afterSetOp) {
            int compoundTail = firstPositive(orderIdx, trailingIdx);
            if (compoundTail >= 0) {
                blockEndIdx = compoundTail;
                orderIdx = -1;
                trailingIdx = -1;
            }
        }

        int blockEnd = tokens.get(blockEndIdx - 1).end();

        int firstClauseAfterSelect = firstPositive(fromIdx, whereIdx, groupIdx, havingIdx, windowIdx, qualifyIdx);
        if (firstClauseAfterSelect < 0) {
            firstClauseAfterSelect = endIdx(blockEndIdx, orderIdx, trailingIdx);
        }
        int selectListEndIdx = firstClauseAfterSelect;
        for (int i = cursor + 1; intoSpan == null && i < firstClauseAfterSelect; i++) {
            if (depths[i] == baseDepth && tokens.get(i).keyword("INTO")
                    && !tokens.get(i - 1).keyword("AS") && !isSymbol(tokens.get(i - 1), ".")) {
                intoSpan = new Span(tokens.get(i).start(), tokens.get(firstClauseAfterSelect - 1).end());
                selectListEndIdx = i;
            }
        }
        int selectListEnd = tokens.get(selectListEndIdx - 1).end();

        Span fromSpan = fromIdx >= 0
                ? spanUntil(tokens, fromIdx + 1, blockEndIdx,
                        whereIdx, groupIdx, havingIdx, windowIdx, qualifyIdx, orderIdx, trailingIdx)
                : null;
        int fromTokenEnd = fromIdx >= 0 ? endIdx(blockEndIdx,
                whereIdx, groupIdx, havingIdx, windowIdx, qualifyIdx, orderIdx, trailingIdx) : -1;

        Span whereSpan = whereIdx >= 0
                ? spanUntil(tokens, whereIdx + 1, blockEndIdx,
                        groupIdx, havingIdx, windowIdx, qualifyIdx, orderIdx, trailingIdx)
                : null;
        Span groupBySpan = groupIdx >= 0
                ? spanUntil(tokens, groupIdx + 2, blockEndIdx,
                        havingIdx, windowIdx, qualifyIdx, orderIdx, trailingIdx)
                : null;
        Span havingSpan = havingIdx >= 0
                ? spanUntil(tokens, havingIdx + 1, blockEndIdx,
                        windowIdx, qualifyIdx, orderIdx, trailingIdx)
                : null;
        Span windowSpan = windowIdx >= 0
                ? spanUntil(tokens, windowIdx + 1, blockEndIdx,
                        qualifyIdx, orderIdx, trailingIdx)
                : null;
        Span qualifySpan = qualifyIdx >= 0
                ? spanUntil(tokens, qualifyIdx + 1, blockEndIdx, orderIdx, trailingIdx)
                : null;
        if (qualifySpan != null && sql.substring(qualifySpan.start(), qualifySpan.end()).isBlank()) {
            return null;
        }

        Span orderBySpan = orderIdx >= 0
                ? spanUntil(tokens, orderIdx + 2, blockEndIdx, trailingIdx)
                : null;

        Span trailingSpan = trailingIdx >= 0
                ? new Span(tokens.get(trailingIdx).start(), blockEnd)
                : null;

        return new BlockClauses(
                selectStart,
                blockEnd,
                selectListStart,
                selectListEnd,
                intoSpan,
                isDistinct,
                hasDistinctOn,
                distinctOnSpan,
                isAll,
                fromSpan,
                fromIdx >= 0 ? fromIdx + 1 : -1,
                fromTokenEnd,
                whereSpan,
                groupBySpan,
                havingSpan,
                windowSpan,
                qualifySpan,
                orderBySpan,
                trailingSpan);
    }

    /** Where the target of a PL/pgSQL {@code SELECT INTO a, b expressions} ends. */
    private static int leadingIntoTargetEnd(List<Token> tokens, int start, int end) {
        int i = start;
        if (i + 1 < end && tokens.get(i).keyword("STRICT")) {
            i++;
        }
        while (i + 2 < end && (isSymbol(tokens.get(i + 1), ".") || isSymbol(tokens.get(i + 1), ","))) {
            i += 2;
        }
        return Math.min(i + 1, end);
    }

    /** Whether a {@code WINDOW} or {@code FETCH}, which Redshift does not reserve, is a name and opens no clause. */
    private static boolean isUnreservedName(List<Token> tokens, int i) {
        if (tokens.get(i).keyword("WINDOW")) {
            return i + 3 >= tokens.size() || !tokens.get(i + 2).keyword("AS") || !isSymbol(tokens.get(i + 3), "(");
        }
        return tokens.get(i).keyword("FETCH") && (i + 1 >= tokens.size()
                || !(tokens.get(i + 1).keyword("FIRST") || tokens.get(i + 1).keyword("NEXT")));
    }

    static boolean isAfterSetOperator(List<Token> tokens, int selectIdx) {
        int i = selectIdx - 1;
        while (i >= 0) {
            Token t = tokens.get(i);
            if (t.keyword("ALL") || t.keyword("DISTINCT")) {
                i--;
                continue;
            }
            return t.kind() == Kind.WORD && SET_OPERATORS.contains(upper(t.text()));
        }
        return false;
    }

    private static boolean isQualifyClausePosition(List<Token> tokens, int idx, int blockEndIdx) {
        if (idx <= 0 || idx + 1 >= blockEndIdx) {
            return false;
        }
        Token prev = tokens.get(idx - 1);
        if (prev.kind() == Kind.SYMBOL && BINARY_SYMBOLS.contains(prev.text())) {
            return false;
        }
        if (prev.kind() == Kind.WORD && QUALIFY_PREV_BLOCK_KEYWORDS.contains(upper(prev.text()))) {
            return false;
        }
        if (prev.keyword("BY") && idx >= 2
                && (tokens.get(idx - 2).keyword("GROUP") || tokens.get(idx - 2).keyword("ORDER"))) {
            return false;
        }
        Token next = tokens.get(idx + 1);
        if (next.kind() == Kind.SYMBOL && QUALIFY_NEXT_BLOCK_SYMBOLS.contains(next.text())) {
            return false;
        }
        // so `FROM t qualify WHERE ...` has a table alias
        return next.kind() != Kind.WORD || !QUALIFY_NEXT_BLOCK_KEYWORDS.contains(upper(next.text()))
                || isUnreservedName(tokens, idx + 1)
                || isLeftOrRightFunction(tokens, idx + 1, blockEndIdx);
    }

    private static boolean isLeftOrRightFunction(List<Token> tokens, int i, int end) {
        Token t = tokens.get(i);
        return (t.keyword("LEFT") || t.keyword("RIGHT"))
                && i + 1 < end && isSymbol(tokens.get(i + 1), "(");
    }

    private static boolean isJoinKeyword(List<Token> tokens, int i, int end) {
        Token t = tokens.get(i);
        return t.kind() == Kind.WORD && JOIN_KEYWORDS.contains(upper(t.text()))
                && !isLeftOrRightFunction(tokens, i, end);
    }

    private static Map<String, List<String>> collectVisibleCteColumns(String sql, List<Token> tokens,
                                                                      int[] depths, int selectIdx) {
        Map<String, List<String>> cteColumns = new HashMap<>();
        int baseDepth = depths[selectIdx];
        int withIdx = -1;
        for (int i = selectIdx - 1; i >= 0; i--) {
            if (depths[i] < baseDepth || isSymbol(tokens.get(i), ";")) {
                break;
            }
            if (depths[i] == baseDepth && tokens.get(i).keyword("WITH")) {
                withIdx = i;
                break;
            }
        }
        if (withIdx < 0) {
            return cteColumns;
        }

        int i = withIdx + 1;
        if (i < selectIdx && depths[i] == baseDepth && tokens.get(i).keyword("RECURSIVE")) {
            i++;
        }
        while (i < selectIdx && depths[i] == baseDepth) {
            Token nameToken = tokens.get(i);
            if (!isIdentifierLike(nameToken)) {
                break;
            }
            String cteName = nameToken.identifier();
            i++;

            List<String> explicitCols = null;
            if (i < selectIdx && isSymbol(tokens.get(i), "(")) {
                int closeParen = closingParen(tokens, i, selectIdx);
                if (closeParen < 0) {
                    break;
                }
                explicitCols = parseIdentifierList(tokens.subList(i + 1, closeParen));
                i = closeParen + 1;
            }

            if (i < selectIdx && tokens.get(i).keyword("AS")) {
                i++;
            } else {
                break;
            }
            if (i < selectIdx && (tokens.get(i).keyword("NOT") || tokens.get(i).keyword("MATERIALIZED"))) {
                while (i < selectIdx && !isSymbol(tokens.get(i), "(")) {
                    i++;
                }
            }
            if (i >= selectIdx || !isSymbol(tokens.get(i), "(")) {
                break;
            }
            int closeBody = closingParen(tokens, i, selectIdx);
            if (closeBody < 0) {
                break;
            }
            String bodySql = sql.substring(tokens.get(i).end(), tokens.get(closeBody).start());
            List<String> bodyCols = extractStaticSelectColumns(bodySql);
            if (explicitCols != null && !explicitCols.isEmpty()) {
                cteColumns.put(cteName, applyColumnAliases(bodyCols, explicitCols));
            } else {
                cteColumns.put(cteName, bodyCols);
            }
            i = closeBody + 1;
            if (i < selectIdx && isSymbol(tokens.get(i), ",")) {
                i++;
            } else {
                break;
            }
        }
        return cteColumns;
    }

    private static List<String> extractStaticSelectColumns(String querySql) {
        List<Token> tokens = RedshiftAuditSql.tokens(querySql);
        if (tokens.isEmpty()) {
            return null;
        }
        if (tokens.getFirst().keyword("VALUES")) {
            return extractValuesColumns(tokens);
        }
        List<List<Token>> rawItems = selectListItems(tokens);
        if (rawItems == null) {
            return null;
        }
        List<String> cols = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (List<Token> itemTokens : rawItems) {
            if (itemTokens.isEmpty()) {
                return null;
            }
            ParsedItem parsed = parseSelectItem(querySql, itemTokens);
            if (parsed == null || parsed.isStar() || parsed.isQualifiedStar()
                    || PostgresColumnNames.UNNAMED.equals(parsed.outputName())
                    || parsed.normalizedOutputName() == null
                    || !seen.add(parsed.normalizedOutputName())) {
                return null;
            }
            cols.add(parsed.outputName());
        }
        return cols.isEmpty() ? null : cols;
    }

    /** The name of the first column of a {@code SELECT}, or {@code null} when it is a {@code *}. */
    static String firstColumnName(List<Token> query) {
        int[] depths = computeDepths(query);
        for (int i = 0; i < query.size(); i++) {
            if (depths[i] == 0 && query.get(i).keyword("SELECT")) {
                List<List<Token>> items = selectListItems(query.subList(i, query.size()));
                if (items == null || items.getFirst().isEmpty() || isSymbol(items.getFirst().getLast(), "*")) {
                    return null;
                }
                List<Token> item = items.getFirst();
                return aliasStart(item) < item.size() ? item.getLast().text() : PostgresColumnNames.of(item);
            }
        }
        return null;
    }

    private static List<List<Token>> selectListItems(List<Token> tokens) {
        if (!tokens.getFirst().keyword("SELECT")) {
            return null;
        }
        int cursor = 1;
        if (cursor < tokens.size() && tokens.get(cursor).keyword("DISTINCT")) {
            cursor++;
            if (cursor < tokens.size() && tokens.get(cursor).keyword("ON")
                    && cursor + 1 < tokens.size() && isSymbol(tokens.get(cursor + 1), "(")) {
                int closeParen = closingParen(tokens, cursor + 1, tokens.size());
                if (closeParen < 0) {
                    return null;
                }
                cursor = closeParen + 1;
            }
        } else if (cursor < tokens.size() && tokens.get(cursor).keyword("ALL")) {
            cursor++;
        }

        int[] depths = computeDepths(tokens);
        int endIdx = tokens.size();
        for (int i = cursor; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (depths[i] == 0 && t.kind() == Kind.WORD) {
                String u = upper(t.text());
                if (SELECT_TERMINATING_CLAUSES.contains(u) && !isUnreservedName(tokens, i)
                        && !("FROM".equals(u) && i > cursor && tokens.get(i - 1).keyword("DISTINCT"))
                        && !("GROUP".equals(u) && (i + 1 >= tokens.size() || !tokens.get(i + 1).keyword("BY")))) {
                    endIdx = i;
                    break;
                }
            }
        }
        if (endIdx <= cursor) {
            return null;
        }

        return splitTopLevelCommas(tokens.subList(cursor, endIdx));
    }

    private static List<String> extractValuesColumns(List<Token> tokens) {
        int[] depths = computeDepths(tokens);
        int openIdx = -1;
        for (int i = 1; i < tokens.size(); i++) {
            if (depths[i] == 0 && isSymbol(tokens.get(i), "(")) {
                openIdx = i;
                break;
            }
        }
        if (openIdx < 0) {
            return null;
        }
        int closeIdx = closingParen(tokens, openIdx, tokens.size());
        if (closeIdx <= openIdx + 1) {
            return null;
        }
        List<List<Token>> items = splitTopLevelCommas(tokens.subList(openIdx + 1, closeIdx));
        if (items.isEmpty()) {
            return null;
        }
        List<String> cols = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).isEmpty()) {
                return null;
            }
            cols.add("column" + (i + 1));
        }
        return cols;
    }

    private static List<String> applyColumnAliases(List<String> baseCols, List<String> explicitAliases) {
        if (baseCols == null || explicitAliases == null || explicitAliases.isEmpty()
                || explicitAliases.size() > baseCols.size()) {
            return null;
        }
        List<String> merged = new ArrayList<>(baseCols.size());
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < baseCols.size(); i++) {
            String col = i < explicitAliases.size() ? explicitAliases.get(i) : baseCols.get(i);
            String norm = normalizeOutputName(col);
            if (norm == null || !seen.add(norm)) {
                return null;
            }
            merged.add(col);
        }
        return merged;
    }

    static List<String> parseIdentifierList(List<Token> tokens) {
        List<List<Token>> parts = splitTopLevelCommas(tokens);
        List<String> names = new ArrayList<>();
        for (List<Token> part : parts) {
            if (part.size() != 1 || !isIdentifierLike(part.getFirst())) {
                return null;
            }
            names.add(part.getFirst().text());
        }
        return names;
    }

    private static String rewriteBlock(String sql, List<Token> tokens, int[] depths,
                                       BlockClauses block, Map<String, List<String>> cteColumns,
                                       int counter) {
        String subAlias = "__floci_q_" + counter;
        String predAlias = "__floci_qpred_" + counter;

        String selectListSql = sql.substring(block.selectListStart(), block.selectListEnd());
        List<Token> selectTokens = RedshiftAuditSql.tokens(selectListSql);
        List<List<Token>> rawItems = splitTopLevelCommas(selectTokens);
        if (rawItems.isEmpty()) {
            return null;
        }

        FromClause fromClause = null;
        List<ParsedItem> items = new ArrayList<>();
        for (List<Token> itemTokens : rawItems) {
            if (itemTokens.isEmpty()) {
                return null;
            }
            ParsedItem parsed = parseSelectItem(selectListSql, itemTokens);
            if (parsed == null) {
                return null;
            }
            if (parsed.isStar() || parsed.isQualifiedStar()) {
                if (fromClause == null) {
                    fromClause = extractFromRelations(sql, tokens, depths, block, cteColumns);
                }
                if (parsed.isStar() && (fromClause == null || fromClause.relations().isEmpty()
                        || fromClause.hasNaturalOrUsing())) {
                    return null;
                }
            }
            items.add(parsed);
        }

        List<String> innerItems = new ArrayList<>();
        List<String> outerItems = new ArrayList<>();
        Map<String, String> aliasExprs = new HashMap<>();
        String groupBySql = block.groupBySpan() == null ? "" : sliceTrimmed(sql, block.groupBySpan());
        List<Token> groupByNames = groupByNames(RedshiftAuditSql.tokens(groupBySql));
        List<Replacement> groupByAliases = new ArrayList<>();
        boolean grouped = block.groupBySpan() != null || block.havingSpan() != null;
        if (fromClause == null && items.stream().anyMatch(ParsedItem::hasExplicitAlias)) {
            fromClause = extractFromRelations(sql, tokens, depths, block, cteColumns);
        }
        Map<String, Integer> outputNameCounts = new HashMap<>();
        Map<String, String> selectExprToOuter = new HashMap<>();
        int colIdx = 0;
        int starIdx = 0;

        for (ParsedItem item : items) {
            if (item.isStar()) {
                for (FromRelation rel : fromClause.relations()) {
                    if (!appendStarExpansion(rel, subAlias, counter, innerItems, outerItems,
                            outputNameCounts, colIdx, starIdx)) {
                        return null;
                    }
                    if (rel.wholeRowSafe()) {
                        starIdx++;
                    } else {
                        colIdx += rel.knownColumns().size();
                    }
                }
            } else if (item.isQualifiedStar()) {
                FromRelation matched = findFromRelation(
                        fromClause == null ? null : fromClause.relations(), item.starQualifier());
                if (matched != null && !matched.wholeRowSafe()) {
                    if (matched.knownColumns() == null || matched.knownColumns().isEmpty()) {
                        return null;
                    }
                    for (String col : matched.knownColumns()) {
                        String colAlias = "__floci_qcol_" + counter + "_" + (++colIdx);
                        innerItems.add(matched.alias() + "." + col + " AS " + colAlias);
                        outerItems.add(subAlias + "." + colAlias + " AS " + col);
                        outputNameCounts.merge(normalizeOutputName(col), 1, Integer::sum);
                    }
                } else if (matched != null || item.starQualifierHasSchema()) {
                    String starAlias = "__floci_qstar_" + counter + "_" + (++starIdx);
                    String target = matched != null ? matched.alias() : item.starQualifier();
                    innerItems.add(target + " AS " + starAlias);
                    outerItems.add("(" + subAlias + "." + starAlias + ").*");
                } else {
                    return null;
                }
            } else {
                String colAlias = "__floci_qcol_" + counter + "_" + (++colIdx);
                for (Token name : groupByNames) {
                    if (item.hasExplicitAlias() && name.identifier().equals(item.normalizedAlias())) {
                        // PostgreSQL looks for a FROM column of that name first, then for this alias
                        colAlias = quoteIdentifier(item.normalizedAlias());
                        groupByAliases.add(new Replacement(name.start(), name.end(), colAlias));
                    }
                }
                innerItems.add(item.rawExpr() + " AS " + colAlias);
                String outerRef = subAlias + "." + colAlias;
                outerItems.add(outerRef + " AS " + item.outputName());
                if (item.normalizedOutputName() != null) {
                    outputNameCounts.merge(item.normalizedOutputName(), 1, Integer::sum);
                }
                String normExpr = normalizeExprKey(item.rawExpr());
                if (normExpr != null) {
                    selectExprToOuter.putIfAbsent(normExpr, outerRef);
                }
                if (item.hasExplicitAlias() && item.normalizedAlias() != null) {
                    List<FromRelation> aliasRelations = fromClause == null || fromClause.hasNaturalOrUsing()
                            ? List.of() : fromClause.relations();
                    String resolved = resolveAlias(item, aliasRelations, grouped);
                    if (resolved != null) {
                        aliasExprs.put(item.normalizedAlias(), resolved);
                    }
                }
            }
        }

        String qualifySql = sql.substring(block.qualifySpan().start(), block.qualifySpan().end()).trim();
        String resolvedQualify = expandAliases(qualifySql, aliasExprs);
        innerItems.add("(" + resolvedQualify + ") AS " + predAlias);

        String distinctClause = "";
        Map<String, String> distinctOnExprToOuter = new HashMap<>();
        if (block.isDistinct()) {
            if (block.hasDistinctOn()) {
                String distinctOnSql = sql.substring(block.distinctOnSpan().start(), block.distinctOnSpan().end());
                String rewrittenDistinctOn = rewriteDistinctOn(
                        distinctOnSql, aliasExprs, outputNameCounts, selectExprToOuter,
                        distinctOnExprToOuter, innerItems, subAlias, counter);
                distinctClause = "DISTINCT ON (" + rewrittenDistinctOn + ") ";
            } else {
                distinctClause = "DISTINCT ";
            }
        } else if (block.isAll()) {
            distinctClause = "ALL ";
        }

        String orderByClause = null;
        if (block.orderBySpan() != null) {
            String orderBySql = sql.substring(block.orderBySpan().start(), block.orderBySpan().end()).trim();
            orderByClause = rewriteOrderBy(
                    orderBySql, block.isDistinct(), block.hasDistinctOn(), aliasExprs,
                    outputNameCounts, selectExprToOuter, distinctOnExprToOuter,
                    innerItems, subAlias, counter);
        }

        StringBuilder inner = new StringBuilder();
        inner.append("SELECT ").append(String.join(", ", innerItems));
        if (block.fromSpan() != null) {
            inner.append(" FROM ").append(sliceTrimmed(sql, block.fromSpan()));
        }
        if (block.whereSpan() != null) {
            inner.append(" WHERE ").append(sliceTrimmed(sql, block.whereSpan()));
        }
        if (block.groupBySpan() != null) {
            groupByAliases.sort(Comparator.comparingInt(Replacement::start));
            inner.append(" GROUP BY ").append(applyReplacements(groupBySql, groupByAliases));
        }
        if (block.havingSpan() != null) {
            inner.append(" HAVING ").append(sliceTrimmed(sql, block.havingSpan()));
        }
        if (block.windowSpan() != null) {
            inner.append(" WINDOW ").append(sliceTrimmed(sql, block.windowSpan()));
        }

        StringBuilder outer = new StringBuilder();
        outer.append("SELECT ").append(distinctClause).append(String.join(", ", outerItems));
        if (block.intoSpan() != null) {
            outer.append(' ').append(sliceTrimmed(sql, block.intoSpan()));
        }
        outer.append(" FROM (").append(inner).append(") AS ").append(subAlias);
        outer.append(" WHERE ").append(subAlias).append(".").append(predAlias);
        if (orderByClause != null && !orderByClause.isEmpty()) {
            outer.append(" ORDER BY ").append(orderByClause);
        }
        if (block.trailingSpan() != null) {
            outer.append(' ').append(sliceTrimmed(sql, block.trailingSpan()));
        }
        return outer.toString();
    }

    private static boolean appendStarExpansion(FromRelation rel, String subAlias, int counter,
                                               List<String> innerItems, List<String> outerItems,
                                               Map<String, Integer> outputNameCounts,
                                               int colIdx, int starIdx) {
        if (rel.wholeRowSafe()) {
            String starAlias = "__floci_qstar_" + counter + "_" + (starIdx + 1);
            innerItems.add(rel.alias() + " AS " + starAlias);
            outerItems.add("(" + subAlias + "." + starAlias + ").*");
            return true;
        }
        if (rel.knownColumns() == null || rel.knownColumns().isEmpty()) {
            return false;
        }
        int next = colIdx;
        for (String col : rel.knownColumns()) {
            String colAlias = "__floci_qcol_" + counter + "_" + (++next);
            innerItems.add(rel.alias() + "." + col + " AS " + colAlias);
            outerItems.add(subAlias + "." + colAlias + " AS " + col);
            outputNameCounts.merge(normalizeOutputName(col), 1, Integer::sum);
        }
        return true;
    }

    private static FromRelation findFromRelation(List<FromRelation> relations, String qualifier) {
        if (relations == null) {
            return null;
        }
        String norm = normalizeOutputName(qualifier);
        for (FromRelation rel : relations) {
            if (normalizeOutputName(rel.alias()).equals(norm)) {
                return rel;
            }
        }
        return null;
    }

    static ParsedItem parseSelectItem(String selectListSql, List<Token> tokens) {
        if (tokens.size() == 1 && isSymbol(tokens.getFirst(), "*")) {
            return new ParsedItem("*", null, null, false, null, true, false, null, false);
        }
        if (tokens.size() >= 3 && isSymbol(tokens.getLast(), "*")
                && isSymbol(tokens.get(tokens.size() - 2), ".")) {
            Token qualifier = tokens.get(tokens.size() - 3);
            if (isIdentifierLike(qualifier)) {
                boolean hasSchema = tokens.size() == 5 && isSymbol(tokens.get(1), ".")
                        && isIdentifierLike(tokens.getFirst());
                if (tokens.size() == 3 || hasSchema) {
                    return new ParsedItem(
                            selectListSql.substring(tokens.getFirst().start(), tokens.getLast().end()).trim(),
                            null, null, false, null, false, true, qualifier.text(), hasSchema);
                }
                return null;
            }
        }

        Token last = tokens.getLast();
        int exprEndIdx = aliasStart(tokens);
        boolean hasExplicitAlias = exprEndIdx < tokens.size();
        String outputName = hasExplicitAlias ? last.text() : PostgresColumnNames.of(tokens);
        String normalizedAlias = hasExplicitAlias ? last.identifier() : null;

        if (exprEndIdx <= 0) {
            return null;
        }
        String rawExpr = selectListSql.substring(tokens.getFirst().start(), tokens.get(exprEndIdx - 1).end()).trim();
        String normalizedOutputName = normalizeOutputName(outputName);
        return new ParsedItem(rawExpr, outputName, normalizedOutputName, hasExplicitAlias,
                normalizedAlias, false, false, null, false);
    }

    /** The index at which the alias of a select-list item starts, with its {@code AS}, or the item's size. */
    static int aliasStart(List<Token> item) {
        int n = item.size();
        if (n >= 3 && item.get(n - 2).keyword("AS") && isIdentifierLike(item.getLast())) {
            return n - 2;
        }
        return n >= 2 && isImplicitAlias(item, n - 1) ? n - 1 : n;
    }

    private static boolean isImplicitAlias(List<Token> tokens, int aliasIdx) {
        Token candidate = tokens.get(aliasIdx);
        Token prev = tokens.get(aliasIdx - 1);
        if (prev.kind() == Kind.SYMBOL && BINARY_SYMBOLS.contains(prev.text())) {
            return false;
        }
        if (prev.kind() == Kind.WORD && NON_ALIAS_PREV_KEYWORDS.contains(upper(prev.text()))
                && !(prev.keyword("ZONE") && isMultiWordCastTypeSuffix(tokens, aliasIdx - 1))) {
            return false;
        }
        if (candidate.kind() == Kind.IDENTIFIER) {
            return true;
        }
        if (candidate.kind() != Kind.WORD || !isWordIdentifier(candidate)) {
            return false;
        }
        if (NON_ALIAS_END_KEYWORDS.contains(upper(candidate.text()))) {
            return false;
        }
        if (isIntervalUnitSuffix(tokens, aliasIdx)) {
            return false;
        }
        if (isMultiWordCastTypeSuffix(tokens, aliasIdx)) {
            return false;
        }
        return true;
    }

    private static boolean isIntervalUnitSuffix(List<Token> tokens, int aliasIdx) {
        return aliasIdx >= 2
                && tokens.get(aliasIdx - 2).keyword("INTERVAL")
                && tokens.get(aliasIdx - 1).kind() == Kind.STRING
                && INTERVAL_UNITS.contains(upper(tokens.get(aliasIdx).text()));
    }

    private static boolean isMultiWordCastTypeSuffix(List<Token> tokens, int aliasIdx) {
        if (aliasIdx < 1) {
            return false;
        }
        String last = upper(tokens.get(aliasIdx).text());
        String prev = upper(tokens.get(aliasIdx - 1).text());
        if ("PRECISION".equals(last) && "DOUBLE".equals(prev)) {
            return hasCastPrefixBefore(tokens, aliasIdx - 1);
        }
        if ("VARYING".equals(last) && ("CHARACTER".equals(prev) || "BIT".equals(prev))) {
            return hasCastPrefixBefore(tokens, aliasIdx - 1);
        }
        if ("ZONE".equals(last) && "TIME".equals(prev) && aliasIdx >= 2) {
            int idx = aliasIdx - 2;
            String mod = upper(tokens.get(idx).text());
            if ("WITH".equals(mod) || "WITHOUT".equals(mod)) {
                idx--;
            }
            if (idx >= 0 && isSymbol(tokens.get(idx), ")")) {
                idx = findMatchingOpenParen(tokens, idx) - 1;
            }
            if (idx >= 0) {
                String base = upper(tokens.get(idx).text());
                if ("TIMESTAMP".equals(base) || "TIME".equals(base)) {
                    return hasCastPrefixBefore(tokens, idx);
                }
            }
        }
        return false;
    }

    private static boolean hasCastPrefixBefore(List<Token> tokens, int typeStartIdx) {
        if (typeStartIdx >= 2 && isSymbol(tokens.get(typeStartIdx - 1), ":")
                && isSymbol(tokens.get(typeStartIdx - 2), ":")) {
            return true;
        }
        return typeStartIdx >= 1 && tokens.get(typeStartIdx - 1).keyword("AS");
    }

    static String normalizeOutputName(String outputName) {
        if (outputName == null) {
            return null;
        }
        if (outputName.startsWith("\"") && outputName.endsWith("\"") && outputName.length() >= 2) {
            return outputName.substring(1, outputName.length() - 1).replace("\"\"", "\"");
        }
        return outputName.toLowerCase(Locale.ROOT);
    }

    private static String normalizeExprKey(String exprSql) {
        List<Token> tokens = RedshiftAuditSql.tokens(exprSql);
        if (tokens.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (i > 0) {
                sb.append(' ');
            }
            if (t.kind() == Kind.WORD) {
                sb.append(t.text().toLowerCase(Locale.ROOT));
            } else {
                sb.append(t.text());
            }
        }
        return sb.toString();
    }

    static FromClause extractFromRelations(String sql, List<Token> tokens, int[] depths, BlockClauses block,
                                           Map<String, List<String>> cteColumns) {
        if (block.fromSpan() == null || block.fromTokenStart() < 0) {
            return null;
        }
        int baseDepth = depths[block.fromTokenStart() - 1];
        int end = block.fromTokenEnd();
        List<FromRelation> relations = new ArrayList<>();
        boolean hasNaturalOrUsing = false;
        int i = block.fromTokenStart();

        while (i < end) {
            if (depths[i] != baseDepth) {
                i++;
                continue;
            }
            Token t = tokens.get(i);
            if (t.keyword("NATURAL")) {
                hasNaturalOrUsing = true;
                i++;
                continue;
            }
            if (t.keyword("USING")) {
                hasNaturalOrUsing = true;
                i++;
                if (i < end && depths[i] == baseDepth && isSymbol(tokens.get(i), "(")) {
                    int closeParen = closingParen(tokens, i, end);
                    if (closeParen < 0) {
                        return null;
                    }
                    i = closeParen + 1;
                }
                if (i + 1 < end && depths[i] == baseDepth && tokens.get(i).keyword("AS")
                        && isIdentifierLike(tokens.get(i + 1))) {
                    i += 2;
                }
                continue;
            }
            if (isSymbol(t, ",") || isJoinKeyword(tokens, i, end)) {
                i++;
                continue;
            }
            if (t.keyword("ON")) {
                i++;
                while (i < end) {
                    if (depths[i] == baseDepth) {
                        Token nt = tokens.get(i);
                        if (isSymbol(nt, ",") || isJoinKeyword(tokens, i, end)) {
                            break;
                        }
                    }
                    i++;
                }
                continue;
            }
            if (t.keyword("LATERAL") || t.keyword("ONLY")) {
                i++;
                continue;
            }

            String refName = null;
            String schemaName = null;
            int bodyStart = -1;
            boolean hasSchema = false;
            boolean isSubqueryOrValues = false;
            boolean isSrf = false;
            List<String> derivedCols = null;

            if (isSymbol(t, "(")) {
                int closeParen = closingParen(tokens, i, end);
                if (closeParen < 0) {
                    return null;
                }
                String bodySql = sql.substring(t.end(), tokens.get(closeParen).start());
                isSubqueryOrValues = true;
                bodyStart = i + 1;
                derivedCols = extractStaticSelectColumns(bodySql);
                i = closeParen + 1;
            } else if (isIdentifierLike(t)) {
                refName = t.text();
                i++;
                while (i + 1 < end && depths[i] == baseDepth && isSymbol(tokens.get(i), ".")
                        && isIdentifierLike(tokens.get(i + 1))) {
                    hasSchema = true;
                    schemaName = tokens.get(i - 1).identifier();
                    refName = tokens.get(i + 1).text();
                    i += 2;
                }
                if (i < end && depths[i] == baseDepth && isSymbol(tokens.get(i), "(")) {
                    int closeParen = closingParen(tokens, i, end);
                    if (closeParen < 0) {
                        return null;
                    }
                    isSrf = true;
                    i = closeParen + 1;
                }
            } else {
                return null;
            }

            if (i + 1 < end && depths[i] == baseDepth && tokens.get(i).keyword("WITH")
                    && tokens.get(i + 1).keyword("ORDINALITY")) {
                isSrf = true;
                i += 2;
            }

            String alias = null;
            if (i < end && depths[i] == baseDepth) {
                Token next = tokens.get(i);
                if (next.keyword("AS") && i + 1 < end && isIdentifierLike(tokens.get(i + 1))) {
                    alias = tokens.get(i + 1).text();
                    i += 2;
                } else if (isIdentifierLike(next) && (next.kind() == Kind.IDENTIFIER
                        || !TableAliasKeywords.isKeyword(next.text()))) {
                    alias = next.text();
                    i++;
                }
            }

            List<String> explicitColAliases = null;
            if (i < end && depths[i] == baseDepth && isSymbol(tokens.get(i), "(")) {
                int closeParen = closingParen(tokens, i, end);
                if (closeParen < 0) {
                    return null;
                }
                explicitColAliases = parseIdentifierList(tokens.subList(i + 1, closeParen));
                i = closeParen + 1;
            }

            if (i < end && depths[i] == baseDepth && tokens.get(i).keyword("TABLESAMPLE")) {
                i++;
                while (i < end) {
                    if (depths[i] == baseDepth) {
                        Token nt = tokens.get(i);
                        if (isSymbol(nt, ",") || nt.keyword("ON") || nt.keyword("USING")
                                || isJoinKeyword(tokens, i, end)) {
                            break;
                        }
                    }
                    i++;
                }
            }

            String effective = alias != null ? alias : refName;
            if (effective == null) {
                return null;
            }

            TableRef table = refName == null || isSrf ? null : new TableRef(schemaName, normalizeOutputName(refName));
            if (isSubqueryOrValues) {
                List<String> cols = explicitColAliases != null
                        ? applyColumnAliases(derivedCols, explicitColAliases)
                        : derivedCols;
                relations.add(new FromRelation(effective, cols, false, null, bodyStart, explicitColAliases));
            } else if (isSrf) {
                relations.add(new FromRelation(effective, explicitColAliases, false, null, -1, explicitColAliases));
            } else if (!hasSchema && cteColumns.containsKey(normalizeOutputName(refName))) {
                List<String> baseCols = cteColumns.get(normalizeOutputName(refName));
                List<String> cols = explicitColAliases != null
                        ? applyColumnAliases(baseCols, explicitColAliases)
                        : baseCols;
                relations.add(new FromRelation(effective, cols, false, table, -1, explicitColAliases));
            } else {
                relations.add(new FromRelation(effective, null, explicitColAliases == null, table, -1,
                        explicitColAliases));
            }
        }
        return new FromClause(relations, hasNaturalOrUsing);
    }

    private static String expandAliases(String exprSql, Map<String, String> aliasExprs) {
        if (aliasExprs.isEmpty()) {
            return exprSql;
        }
        List<Token> tokens = RedshiftAuditSql.tokens(exprSql);
        List<Replacement> replacements = new ArrayList<>();
        for (int i : columnReferences(tokens)) {
            if (i == 0 || !isSymbol(tokens.get(i - 1), ".")) {
                Token token = tokens.get(i);
                String expression = aliasExprs.get(token.identifier());
                if (expression != null) {
                    replacements.add(new Replacement(token.start(), token.end(), expression));
                }
            }
        }
        return replacements.isEmpty() ? exprSql : applyReplacements(exprSql, replacements);
    }

    /**
     * What a reference to an alias stands for, or {@code null} when it names a {@code FROM} column. When only
     * PostgreSQL knows whether there is such a column, this is a subquery that has the columns of {@code FROM} in its
     * inner scope and the alias in the one around it, so that the column hides the alias.
     */
    private static String resolveAlias(ParsedItem item, List<FromRelation> fromRelations, boolean grouped) {
        String expression = item.rawExpr();
        String name = item.normalizedAlias();
        List<Token> tokens = RedshiftAuditSql.tokens(expression);
        List<Integer> columns = columnReferences(tokens);
        List<FromRelation> relations = fromRelations == null ? List.of() : fromRelations;
        if (columns.stream().anyMatch(i -> tokens.get(i).identifier().equals(name))
                || relations.stream().anyMatch(relation -> relation.hasColumn(name))) {
            return null;
        }
        boolean allColumnsKnown = relations.stream().allMatch(relation -> relation.knownColumns() != null);
        if (grouped || allColumnsKnown || columns.isEmpty() || hasWindowOrAggregate(tokens)) {
            return "(" + expression + ")";
        }
        String columnsOfFrom = relations.stream().map(relation -> relation.alias() + ".*")
                .collect(Collectors.joining(", "));
        String column = quoteIdentifier(name);
        return "(SELECT (SELECT " + column + " FROM (SELECT " + columnsOfFrom + ") AS __floci_qfrom)"
                + " FROM (SELECT " + expression + " AS " + column + ") AS __floci_qalias)";
    }

    private static boolean hasWindowOrAggregate(List<Token> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.keyword("OVER") || (isSymbol(tokens.get(i + 1), "(") && isIdentifierLike(token)
                    && AGGREGATE_FUNCTIONS.contains(upper(token.identifier())))) {
                return true;
            }
        }
        return false;
    }

    /** The names that are a grouping element by themselves: inside an expression, a name is always a column's. */
    private static List<Token> groupByNames(List<Token> tokens) {
        List<Token> names = new ArrayList<>();
        for (List<Token> item : splitTopLevelCommas(tokens)) {
            if (item.size() == 1 && isIdentifierLike(item.getFirst())) {
                names.add(item.getFirst());
                continue;
            }
            int open = groupingListStart(item);
            if (open >= 0 && closingParen(item, open, item.size()) == item.size() - 1) {
                names.addAll(groupByNames(item.subList(open + 1, item.size() - 1)));
            }
        }
        return names;
    }

    /** Where the list of {@code (...)}, {@code ROLLUP}, {@code CUBE} or {@code GROUPING SETS} opens, or -1. */
    private static int groupingListStart(List<Token> item) {
        int open = 0;
        if (item.size() > 1 && (item.getFirst().keyword("ROLLUP") || item.getFirst().keyword("CUBE"))) {
            open = 1;
        } else if (item.size() > 2 && item.getFirst().keyword("GROUPING") && item.get(1).keyword("SETS")) {
            open = 2;
        }
        return open < item.size() && isSymbol(item.get(open), "(") ? open : -1;
    }

    /**
     * The indexes of the tokens that name a column, qualified or not, outside subqueries. Names of types, functions,
     * windows and dateparts are left out.
     */
    static List<Integer> columnReferences(List<Token> tokens) {
        List<Integer> references = new ArrayList<>();
        int i = 0;
        while (i < tokens.size()) {
            if (isSymbol(tokens.get(i), "(") && i + 1 < tokens.size()
                    && (tokens.get(i + 1).keyword("SELECT") || tokens.get(i + 1).keyword("WITH"))) {
                int closeParen = closingParen(tokens, i, tokens.size());
                i = closeParen < 0 ? tokens.size() : closeParen + 1;
                continue;
            }
            if (isColumnReference(tokens, i)) {
                references.add(i);
            }
            i++;
        }
        return references;
    }

    /** Most keywords are not reserved, so whether a word is one or names a column is decided by where it stands. */
    private static boolean isColumnReference(List<Token> tokens, int i) {
        Token token = tokens.get(i);
        if (!isIdentifierLike(token)
                || (token.kind() == Kind.WORD && RESERVED_EXPRESSION_WORDS.contains(upper(token.text())))) {
            return false;
        }
        if (i > 0 && (isSymbol(tokens.get(i - 1), ":") || endsOperand(tokens, i - 1))) {
            return false;
        }
        if (i >= 2 && isSymbol(tokens.get(i - 1), "(")) {
            Token caller = tokens.get(i - 2);
            // a window definition opens with the name of another window or with a keyword
            if (caller.keyword("OVER")
                    || (caller.kind() == Kind.WORD && DATEPART_FUNCTIONS.contains(upper(caller.text()))
                    && (i == 2 || !isSymbol(tokens.get(i - 3), ".")
                    || RedshiftDateSqlRewriter.isPgCatalogQualified(tokens, i - 2)))) {
                return false;
            }
        }
        if (i + 1 == tokens.size()) {
            return true;
        }
        Token next = tokens.get(i + 1);
        // before a string, as in DATE '2025-01-01', the word is a type
        if (isSymbol(next, "(") || isSymbol(next, ".") || next.kind() == Kind.STRING) {
            return false;
        }
        return !isFrameBound(token, next) && !isBetweenModifier(tokens, i);
    }

    /** Whether the token at {@code i} ends an operand or belongs to a keyword phrase, so that no operand follows it. */
    private static boolean endsOperand(List<Token> tokens, int i) {
        Token token = tokens.get(i);
        if (token.kind() == Kind.SYMBOL) {
            return isSymbol(token, ")") || isSymbol(token, "]");
        }
        return token.kind() != Kind.WORD || !OPERAND_INTRODUCERS.contains(upper(token.text()))
                || isColumnReference(tokens, i);
    }

    private static boolean isFrameBound(Token token, Token next) {
        return (token.keyword("UNBOUNDED") && (next.keyword("PRECEDING") || next.keyword("FOLLOWING")))
                || (token.keyword("CURRENT") && next.keyword("ROW"));
    }

    /** Whether the token is the {@code SYMMETRIC} of {@code BETWEEN SYMMETRIC a AND b}, not of {@code BETWEEN symmetric AND b}. */
    private static boolean isBetweenModifier(List<Token> tokens, int i) {
        return (tokens.get(i).keyword("SYMMETRIC") || tokens.get(i).keyword("ASYMMETRIC"))
                && i > 0 && tokens.get(i - 1).keyword("BETWEEN") && !tokens.get(i + 1).keyword("AND");
    }

    private static String rewriteDistinctOn(String distinctOnSql, Map<String, String> aliasExprs,
                                              Map<String, Integer> outputNameCounts,
                                              Map<String, String> selectExprToOuter,
                                              Map<String, String> distinctOnExprToOuter,
                                              List<String> innerItems, String subAlias, int counter) {
        List<Token> tokens = RedshiftAuditSql.tokens(distinctOnSql);
        List<List<Token>> items = splitTopLevelCommas(tokens);
        List<String> result = new ArrayList<>();
        int distIdx = 0;
        for (List<Token> itemTokens : items) {
            String raw = distinctOnSql.substring(itemTokens.getFirst().start(), itemTokens.getLast().end()).trim();
            String normRaw = normalizeExprKey(raw);
            String outerExpr;
            if (isUniqueOuterColumn(itemTokens, outputNameCounts)) {
                outerExpr = raw;
            } else if (normRaw != null && selectExprToOuter.containsKey(normRaw)) {
                outerExpr = selectExprToOuter.get(normRaw);
            } else {
                String resolved = expandAliases(raw, aliasExprs);
                String alias = "__floci_qdist_" + counter + "_" + (++distIdx);
                innerItems.add(resolved + " AS " + alias);
                outerExpr = subAlias + "." + alias;
            }
            if (normRaw != null) {
                distinctOnExprToOuter.putIfAbsent(normRaw, outerExpr);
            }
            result.add(outerExpr);
        }
        return String.join(", ", result);
    }

    private static String rewriteOrderBy(String orderBySql, boolean isDistinct, boolean hasDistinctOn,
                                         Map<String, String> aliasExprs,
                                         Map<String, Integer> outputNameCounts,
                                         Map<String, String> selectExprToOuter,
                                         Map<String, String> distinctOnExprToOuter,
                                         List<String> innerItems, String subAlias, int counter) {
        List<Token> tokens = RedshiftAuditSql.tokens(orderBySql);
        List<List<Token>> items = splitTopLevelCommas(tokens);
        List<String> result = new ArrayList<>();
        int ordIdx = 0;
        for (List<Token> itemTokens : items) {
            int exprEnd = findOrderByExprEnd(itemTokens);
            if (exprEnd <= 0) {
                result.add(orderBySql.substring(itemTokens.getFirst().start(), itemTokens.getLast().end()).trim());
                continue;
            }
            String expr = orderBySql.substring(itemTokens.getFirst().start(),
                    itemTokens.get(exprEnd - 1).end()).trim();
            String suffix = exprEnd < itemTokens.size()
                    ? " " + orderBySql.substring(itemTokens.get(exprEnd).start(),
                            itemTokens.getLast().end()).trim()
                    : "";
            List<Token> exprTokens = itemTokens.subList(0, exprEnd);
            String normExpr = normalizeExprKey(expr);

            if (hasDistinctOn && normExpr != null && distinctOnExprToOuter.containsKey(normExpr)) {
                result.add(distinctOnExprToOuter.get(normExpr) + suffix);
            } else if (isPositiveIntegerLiteral(exprTokens)
                    || isUniqueOuterColumn(exprTokens, outputNameCounts)) {
                result.add(expr + suffix);
            } else if (normExpr != null && selectExprToOuter.containsKey(normExpr)) {
                result.add(selectExprToOuter.get(normExpr) + suffix);
            } else if (isDistinct && !hasDistinctOn) {
                result.add(expr + suffix);
            } else {
                String resolved = expandAliases(expr, aliasExprs);
                String ordAlias = "__floci_qord_" + counter + "_" + (++ordIdx);
                innerItems.add(resolved + " AS " + ordAlias);
                result.add(subAlias + "." + ordAlias + suffix);
            }
        }
        return String.join(", ", result);
    }

    private static int findOrderByExprEnd(List<Token> itemTokens) {
        int[] depths = computeDepths(itemTokens);
        for (int i = 0; i < itemTokens.size(); i++) {
            Token t = itemTokens.get(i);
            if (depths[i] == 0 && t.kind() == Kind.WORD && ORDINAL_EXPRESSION_STOP.contains(upper(t.text()))) {
                return i;
            }
        }
        return itemTokens.size();
    }

    private static boolean isPositiveIntegerLiteral(List<Token> tokens) {
        if (tokens.size() != 1 || tokens.getFirst().kind() != Kind.WORD) {
            return false;
        }
        String text = tokens.getFirst().text();
        if (text.isEmpty() || text.length() > 10) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            return Integer.parseInt(text) > 0;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private static boolean isUniqueOuterColumn(List<Token> exprTokens, Map<String, Integer> outputNameCounts) {
        if (exprTokens.size() != 1 || !isIdentifierLike(exprTokens.getFirst())) {
            return false;
        }
        return outputNameCounts.getOrDefault(exprTokens.getFirst().identifier(), 0) == 1;
    }

    static List<List<Token>> splitTopLevelCommas(List<Token> tokens) {
        List<List<Token>> items = new ArrayList<>();
        List<Token> current = new ArrayList<>();
        int[] depths = computeDepths(tokens);
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (depths[i] == 0 && isSymbol(t, ",")) {
                items.add(current);
                current = new ArrayList<>();
            } else {
                current.add(t);
            }
        }
        if (!current.isEmpty() || !items.isEmpty()) {
            items.add(current);
        }
        return items;
    }

    private static int findMatchingOpenParen(List<Token> tokens, int closeIdx) {
        int depth = 0;
        for (int i = closeIdx; i >= 0; i--) {
            Token t = tokens.get(i);
            if (isSymbol(t, ")")) {
                depth++;
            } else if (isSymbol(t, "(")) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static Span spanUntil(List<Token> tokens, int startIdx, int blockEndIdx, int... candidates) {
        int endTokenIdx = endIdx(blockEndIdx, candidates);
        if (startIdx >= endTokenIdx) {
            return null;
        }
        return new Span(tokens.get(startIdx).start(), tokens.get(endTokenIdx - 1).end());
    }

    private static int endIdx(int blockEndIdx, int... candidates) {
        int end = blockEndIdx;
        for (int c : candidates) {
            if (c >= 0 && c < end) {
                end = c;
            }
        }
        return end;
    }

    static int firstPositive(int... candidates) {
        int best = -1;
        for (int c : candidates) {
            if (c >= 0 && (best < 0 || c < best)) {
                best = c;
            }
        }
        return best;
    }

    private static String sliceTrimmed(String sql, Span span) {
        return sql.substring(span.start(), span.end()).trim();
    }

    static boolean isIdentifierLike(Token token) {
        return token.kind() == Kind.IDENTIFIER || isWordIdentifier(token);
    }

    private static boolean isWordIdentifier(Token token) {
        if (token.kind() != Kind.WORD || token.text().isEmpty()) {
            return false;
        }
        char first = token.text().charAt(0);
        return Character.isLetter(first) || first == '_';
    }

    private static String upper(String text) {
        return text.toUpperCase(Locale.ROOT);
    }
}
