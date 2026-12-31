package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.RoutineContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.redshift.proxy.RedshiftAggregateSqlRewriter.routineContext;

/**
 * Rewrites Redshift's {@code SELECT TOP n} into a {@code LIMIT n} at the end of the same query block, after its
 * {@code ORDER BY}. A branch of a set operation is put in parentheses, since a bare {@code LIMIT} there would apply to
 * the whole operation.
 *
 * <p>Only an integer literal is a {@code TOP} count. Anything else, and a block whose end is not found, is left as
 * written for PostgreSQL to reject. A block that also has a {@code LIMIT} ends up with two, which PostgreSQL rejects
 * as Redshift does.
 */
final class RedshiftTopSqlRewriter {

    private static final Set<String> SET_OPERATORS = Set.of("union", "intersect", "except");

    /** Clauses that belong to a whole set operation when they follow its last branch. */
    private static final Set<String> SET_OPERATION_TAIL = Set.of("order", "limit", "offset", "fetch", "for");

    /** Keywords after which {@code loop} names an expression rather than ending a {@code FOR ... IN} query. */
    private static final Set<String> LOOP_EXPR_PREV_KEYWORDS = Set.of(
            "select", "where", "and", "or", "by", "from", "on", "as");

    /** Keywords after {@code loop} that continue a query rather than starting a loop body. */
    private static final Set<String> LOOP_EXPR_NEXT_KEYWORDS = Set.of(
            "from", "where", "group", "having", "order", "limit", "offset",
            "union", "intersect", "except");

    /** Symbols that precede or follow {@code loop} as a column or expression name. */
    private static final Set<String> LOOP_EXPR_SYMBOLS = Set.of("=", "<", ">", "+", "-", "*", "/");

    /** An open query block with a {@code TOP}: its tokens and the depth of the parentheses around it. */
    private record TopBlock(int selectIndex, int depth, boolean followsSetOperator, boolean inForLoop) {
    }

    private RedshiftTopSqlRewriter() {
    }

    static String rewrite(String sql) {
        return rewrite(sql, 0);
    }

    private static String rewrite(String sql, int bodyDepth) {
        if (sql == null || !RedshiftDateSqlRewriter.containsIgnoreCase(sql, "top")) {
            return sql;
        }
        List<Token> tokens = RedshiftAuditSql.tokens(sql);
        if (tokens.stream().anyMatch(token -> token.kind() == Kind.INVALID)) {
            return sql;
        }

        List<Replacement> replacements = new ArrayList<>();
        Deque<TopBlock> open = new ArrayDeque<>();
        int depth = 0;
        boolean inForLoopQuery = false;
        RoutineContext routineContext = routineContext(tokens, 0);

        for (int i = 0; i < tokens.size(); i++) {
            Token tok = tokens.get(i);
            Token prev = i > 0 ? tokens.get(i - 1) : null;

            if (RedshiftDateSqlRewriter.isSymbol(tok, ";")) {
                closeBlock(sql, tokens, open, depth, i, false, replacements);
                open.clear();
                depth = 0;
                inForLoopQuery = false;
                routineContext = routineContext(tokens, i + 1);
            } else if (RedshiftDateSqlRewriter.isSymbol(tok, "(")) {
                depth++;
            } else if (RedshiftDateSqlRewriter.isSymbol(tok, ")")) {
                closeBlock(sql, tokens, open, depth, i, false, replacements);
                depth = Math.max(0, depth - 1);
            } else if (tok.kind() == Kind.STRING && depth == 0) {
                RedshiftDateSqlRewriter.maybeRewriteRoutineBody(tok, prev, routineContext, bodyDepth,
                        inner -> rewrite(inner, bodyDepth + 1), replacements);
            } else if (bodyDepth > 0 && depth == 0 && RedshiftDateSqlRewriter.isWord(tok, "for")
                    && isForLoopHeader(tokens, i)) {
                inForLoopQuery = true;
            } else if (RedshiftDateSqlRewriter.isWord(tok, "select")) {
                if (isOpenAt(open, depth)) {
                    open.pop();
                }
                if (hasTopCount(tokens, i + 1)) {
                    open.push(new TopBlock(i, depth,
                            RedshiftQualifySqlRewriter.isAfterSetOperator(tokens, i),
                            inForLoopQuery && depth == 0));
                }
            } else if (inForLoopQuery && depth == 0 && isForLoopEnd(tokens, i)) {
                if (isOpenAt(open, depth) && endsBlock(tokens, i, open.peek())) {
                    closeBlock(sql, tokens, open, depth, i, false, replacements);
                }
                inForLoopQuery = false;
            } else if (isOpenAt(open, depth) && endsBlock(tokens, i, open.peek())) {
                closeBlock(sql, tokens, open, depth, i, isKeyword(tok, SET_OPERATORS), replacements);
            }
        }
        closeBlock(sql, tokens, open, depth, tokens.size(), false, replacements);

        if (replacements.isEmpty()) {
            return sql;
        }
        // An inner block closes before the outer one, whose edits start earlier.
        replacements.sort(Comparator.comparingInt(Replacement::start));
        return RedshiftDateSqlRewriter.applyReplacements(sql, replacements);
    }

    private static boolean isOpenAt(Deque<TopBlock> open, int depth) {
        return !open.isEmpty() && open.peek().depth() == depth;
    }

    /** Whether {@code TOP n} is at {@code index}, with something to select after it. */
    private static boolean hasTopCount(List<Token> tokens, int index) {
        if (index + 2 >= tokens.size() || !RedshiftDateSqlRewriter.isWord(tokens.get(index), "top")) {
            return false;
        }
        Token count = tokens.get(index + 1);
        Token next = tokens.get(index + 2);
        return count.kind() == Kind.WORD
                && count.text().chars().allMatch(c -> c >= '0' && c <= '9')
                && !RedshiftDateSqlRewriter.isWord(next, "from")
                && !RedshiftDateSqlRewriter.isSymbol(next, ".")
                && !RedshiftDateSqlRewriter.isSymbol(next, ")")
                && !RedshiftDateSqlRewriter.isSymbol(next, ";");
    }

    private static boolean isForLoopHeader(List<Token> tokens, int forIdx) {
        for (int j = forIdx + 1; j < tokens.size(); j++) {
            Token t = tokens.get(j);
            if (RedshiftDateSqlRewriter.isSymbol(t, ";")
                    || RedshiftDateSqlRewriter.isSymbol(t, "(")
                    || RedshiftDateSqlRewriter.isSymbol(t, ")")
                    || isKeyword(t, Set.of("select", "with", "loop"))) {
                return false;
            }
            if (RedshiftDateSqlRewriter.isWord(t, "in")) {
                return j > forIdx + 1;
            }
        }
        return false;
    }

    private static boolean endsBlock(List<Token> tokens, int i, TopBlock block) {
        if (i <= block.selectIndex() + 3) {
            return false;
        }
        Token tok = tokens.get(i);
        Token prev = tokens.get(i - 1);
        if (RedshiftDateSqlRewriter.isSymbol(prev, ".") || RedshiftDateSqlRewriter.isWord(prev, "as")) {
            return false;
        }
        if (isKeyword(tok, SET_OPERATORS)
                || block.followsSetOperator() && isKeyword(tok, SET_OPERATION_TAIL)
                || block.inForLoop() && isForLoopEnd(tokens, i)) {
            return true;
        }
        // CREATE TABLE AS ... WITH [NO] DATA and CREATE VIEW ... WITH NO SCHEMA BINDING, but not WITH TIME ZONE.
        return RedshiftDateSqlRewriter.isWord(tok, "with") && i + 1 < tokens.size()
                && isKeyword(tokens.get(i + 1), Set.of("no", "data"));
    }

    private static boolean isForLoopEnd(List<Token> tokens, int i) {
        if (!RedshiftDateSqlRewriter.isWord(tokens.get(i), "loop")) {
            return false;
        }
        Token prev = tokens.get(i - 1);
        if (isKeyword(prev, LOOP_EXPR_PREV_KEYWORDS)
                || prev.kind() == Kind.SYMBOL && (",".equals(prev.text()) || "(".equals(prev.text())
                        || LOOP_EXPR_SYMBOLS.contains(prev.text()))) {
            return false;
        }
        if (i + 1 < tokens.size()) {
            Token next = tokens.get(i + 1);
            if (!isPlpgsqlLabel(tokens, i + 1)
                    && (isKeyword(next, LOOP_EXPR_NEXT_KEYWORDS)
                            || isSqlFetchClause(tokens, i + 1)
                            || next.kind() == Kind.SYMBOL && (",".equals(next.text()) || ")".equals(next.text())
                                    || ".".equals(next.text()) || LOOP_EXPR_SYMBOLS.contains(next.text())))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isPlpgsqlLabel(List<Token> tokens, int index) {
        if (index + 4 >= tokens.size()) {
            return false;
        }
        Token name = tokens.get(index + 2);
        boolean validName = name.kind() == Kind.IDENTIFIER
                || name.kind() == Kind.WORD && !Character.isDigit(name.text().charAt(0));
        return RedshiftDateSqlRewriter.isSymbol(tokens.get(index), "<")
                && RedshiftDateSqlRewriter.isSymbol(tokens.get(index + 1), "<")
                && validName
                && RedshiftDateSqlRewriter.isSymbol(tokens.get(index + 3), ">")
                && RedshiftDateSqlRewriter.isSymbol(tokens.get(index + 4), ">");
    }

    private static boolean isSqlFetchClause(List<Token> tokens, int fetchIdx) {
        return RedshiftDateSqlRewriter.isWord(tokens.get(fetchIdx), "fetch")
                && fetchIdx + 2 < tokens.size()
                && isKeyword(tokens.get(fetchIdx + 1), Set.of("first", "next"))
                && !isKeyword(tokens.get(fetchIdx + 2), Set.of("from", "in", "into"));
    }

    private static boolean isKeyword(Token tok, Set<String> keywords) {
        return tok.kind() == Kind.WORD && keywords.contains(RedshiftDateSqlRewriter.lower(tok));
    }

    /** Ends the block open at {@code depth}, if any, before the token at {@code endIndex}. */
    private static void closeBlock(String sql, List<Token> tokens, Deque<TopBlock> open, int depth, int endIndex,
            boolean beforeSetOperator, List<Replacement> replacements) {
        if (!isOpenAt(open, depth)) {
            return;
        }
        TopBlock block = open.pop();
        Token count = tokens.get(block.selectIndex() + 2);
        int topEnd = count.end();
        while (Character.isWhitespace(sql.charAt(topEnd))) {
            topEnd++;
        }
        int blockEnd = tokens.get(endIndex - 1).end();
        boolean branch = block.followsSetOperator() || beforeSetOperator;
        if (branch) {
            int blockStart = tokens.get(block.selectIndex()).start();
            replacements.add(new Replacement(blockStart, blockStart, "("));
        }
        replacements.add(new Replacement(tokens.get(block.selectIndex() + 1).start(), topEnd, ""));
        replacements.add(new Replacement(blockEnd, blockEnd, " LIMIT " + count.text() + (branch ? ")" : "")));
    }
}
