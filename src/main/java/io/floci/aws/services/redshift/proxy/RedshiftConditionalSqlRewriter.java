package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.RoutineContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Rewrites Redshift conditional expressions ({@code NVL}, {@code NVL2}, {@code DECODE}) into standard
 * PostgreSQL {@code COALESCE} and {@code CASE} expressions so native type resolution and short-circuit
 * evaluation of the results are preserved, while leaving PostgreSQL's built-in 2-argument
 * {@code decode(text, text)} untouched.
 *
 * <p>A {@code DECODE} with several search values looks up the match with {@code floci_internal.decode_index},
 * so its first argument is written and evaluated once however deeply calls are nested, and all values are compared as
 * one common type. Every search value is evaluated for that, so when one is more than a literal and the first argument
 * is a plain value, they are compared one after the other instead, up to the match.
 */
final class RedshiftConditionalSqlRewriter {

    private static final Set<String> OBJECT_NAME_KEYWORDS = Set.of(
            "function", "procedure", "aggregate", "table", "view", "into", "with", "recursive", "as");

    /** Calls nested deeper than this are left as written, so SQL input cannot exhaust the proxy's stack. */
    private static final int MAX_EXPRESSION_NESTING_DEPTH = 100;

    private static final Set<String> CHARACTER_TYPES = Set.of(
            "varchar", "char", "character", "nvarchar", "nchar", "bpchar", "text");

    private static final Pattern NUMBER = Pattern.compile("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?\\s*");

    private static final Set<String> SUBQUERY_KEYWORDS = Set.of("select", "with", "values", "table");

    /** A sign in front of a number, at the start of an expression or after a parenthesis. */
    private static final Pattern SIGN = Pattern.compile("(^|\\()\\s*[+-](?=\\s*\\.?\\d)");

    private static final Pattern PARENTHESES = Pattern.compile("[()]");

    /** The length, or precision and scale, of the type in a cast. */
    private static final Pattern TYPE_MODIFIER = Pattern.compile(
            "((?:::|\\bas\\b)\\s*[\\w.\"]+(?:\\s+varying)?)\\s*\\(\\s*\\d+\\s*(?:,\\s*\\d+\\s*)?\\)",
            Pattern.CASE_INSENSITIVE);

    record ParsedCall(int closeParenIndex, List<String> args) {
    }

    private RedshiftConditionalSqlRewriter() {
    }

    static String rewrite(String sql) {
        return rewrite(sql, 0, 0);
    }

    private static String rewrite(String sql, int bodyDepth, int expressionDepth) {
        if (sql == null || sql.isEmpty() || expressionDepth >= MAX_EXPRESSION_NESTING_DEPTH
                || !mightContainConditionalSyntax(sql)) {
            return sql;
        }

        List<Token> tokens = RedshiftAuditSql.tokens(sql);
        List<Replacement> replacements = new ArrayList<>();

        int depth = 0;
        int stmtEnd = RedshiftDateSqlRewriter.findStatementEnd(tokens, 0);
        RoutineContext routineContext = RedshiftDateSqlRewriter.detectRoutineContext(tokens, 0, stmtEnd);

        for (int i = 0; i < tokens.size(); i++) {
            Token tok = tokens.get(i);
            Token prev = i > 0 ? tokens.get(i - 1) : null;
            Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;

            if (tok.kind() == Kind.INVALID) {
                continue;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, ";")) {
                depth = 0;
                stmtEnd = RedshiftDateSqlRewriter.findStatementEnd(tokens, i + 1);
                routineContext = RedshiftDateSqlRewriter.detectRoutineContext(tokens, i + 1, stmtEnd);
                continue;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, "(")) {
                depth++;
                continue;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, ")")) {
                if (depth > 0) {
                    depth--;
                }
                continue;
            }

            if (depth == 0 && tok.kind() == Kind.STRING) {
                RedshiftDateSqlRewriter.maybeRewriteRoutineBody(tok, prev, routineContext, bodyDepth,
                        inner -> rewrite(inner, bodyDepth + 1, expressionDepth), replacements);
                continue;
            }

            if (tok.kind() != Kind.WORD || !RedshiftDateSqlRewriter.isSymbol(next, "(")) {
                continue;
            }

            String word = RedshiftDateSqlRewriter.lower(tok);
            if (!"nvl".equals(word) && !"nvl2".equals(word) && !"decode".equals(word)) {
                continue;
            }
            boolean pgCatalogQualified = RedshiftDateSqlRewriter.isPgCatalogQualified(tokens, i);
            if (RedshiftDateSqlRewriter.isSymbol(prev, ".") && !pgCatalogQualified) {
                continue;
            }
            int nameStartIndex = pgCatalogQualified ? i - 2 : i;
            if (isObjectNamePosition(tokens, nameStartIndex)) {
                continue;
            }

            ParsedCall call = parseCall(sql, tokens, i + 1);
            if (call == null) {
                continue;
            }

            String replacement = rewriteCall(word, call.args(), bodyDepth, expressionDepth);
            if (replacement == null) {
                continue;
            }

            int start = pgCatalogQualified ? tokens.get(i - 2).start() : tok.start();
            int end = tokens.get(call.closeParenIndex()).end();
            replacements.add(new Replacement(start, end, replacement));
            i = call.closeParenIndex();
        }

        if (replacements.isEmpty()) {
            return sql;
        }
        return RedshiftDateSqlRewriter.applyReplacements(sql, replacements);
    }

    static boolean isObjectNamePosition(List<Token> tokens, int nameStartIndex) {
        int cursor = nameStartIndex - 1;
        if (cursor < 0) {
            return false;
        }
        if (RedshiftDateSqlRewriter.isWord(tokens.get(cursor), "exists")) {
            if (cursor >= 2
                    && RedshiftDateSqlRewriter.isWord(tokens.get(cursor - 1), "not")
                    && RedshiftDateSqlRewriter.isWord(tokens.get(cursor - 2), "if")) {
                cursor -= 3;
            } else if (cursor >= 1 && RedshiftDateSqlRewriter.isWord(tokens.get(cursor - 1), "if")) {
                cursor -= 2;
            }
        }
        if (cursor < 0) {
            return false;
        }
        Token preceding = tokens.get(cursor);
        return preceding.kind() == Kind.WORD
                && OBJECT_NAME_KEYWORDS.contains(RedshiftDateSqlRewriter.lower(preceding));
    }

    static ParsedCall parseCall(String sql, List<Token> tokens, int openParenIndex) {
        List<String> args = new ArrayList<>();
        int depth = 1;
        int bracketDepth = 0;
        int argStart = tokens.get(openParenIndex).end();
        int argFirstTokenIndex = openParenIndex + 1;

        for (int j = openParenIndex + 1; j < tokens.size(); j++) {
            Token t = tokens.get(j);
            if (t.kind() == Kind.INVALID) {
                return null;
            }
            if (RedshiftDateSqlRewriter.isSymbol(t, "[")) {
                bracketDepth++;
            } else if (RedshiftDateSqlRewriter.isSymbol(t, "]")) {
                if (bracketDepth == 0) {
                    return null;
                }
                bracketDepth--;
            } else if (RedshiftDateSqlRewriter.isSymbol(t, "(")) {
                depth++;
            } else if (RedshiftDateSqlRewriter.isSymbol(t, ")")) {
                depth--;
                if (depth == 0) {
                    if (bracketDepth != 0) {
                        return null;
                    }
                    String arg = extractArg(sql, tokens, argStart, argFirstTokenIndex, j, t.start());
                    if (arg == null) {
                        return null;
                    }
                    args.add(arg);
                    return new ParsedCall(j, args);
                }
            } else if (depth == 1 && bracketDepth == 0 && RedshiftDateSqlRewriter.isSymbol(t, ";")) {
                return null;
            } else if (depth == 1 && bracketDepth == 0 && RedshiftDateSqlRewriter.isSymbol(t, ",")) {
                String arg = extractArg(sql, tokens, argStart, argFirstTokenIndex, j, t.start());
                if (arg == null) {
                    return null;
                }
                args.add(arg);
                argStart = t.end();
                argFirstTokenIndex = j + 1;
            }
        }
        return null;
    }

    private static String extractArg(String sql, List<Token> tokens, int argStart,
                                     int argFirstTokenIndex, int delimIndex, int delimStart) {
        String arg = sql.substring(argStart, delimStart).trim();
        if (arg.isEmpty()) {
            return null;
        }
        // Keep a trailing line comment from swallowing the delimiter or closing paren we emit next.
        if (delimIndex - 1 >= argFirstTokenIndex) {
            String trailingGap = sql.substring(tokens.get(delimIndex - 1).end(), delimStart);
            if (trailingGap.contains("--")) {
                return arg + "\n";
            }
        }
        return arg;
    }

    private static String rewriteCall(String name, List<String> rawArgs, int bodyDepth, int expressionDepth) {
        return switch (name) {
            case "nvl" -> {
                if (rawArgs.size() < 2) {
                    yield null;
                }
                List<String> args = rewriteArgs(rawArgs, bodyDepth, expressionDepth);
                yield "COALESCE(" + String.join(", ", args) + ")";
            }
            case "nvl2" -> {
                if (rawArgs.size() != 3) {
                    yield null;
                }
                List<String> args = rewriteArgs(rawArgs, bodyDepth, expressionDepth);
                String nullArm = needsCharacterCast(rawArgs.get(1), rawArgs.get(2))
                        ? "(" + args.get(2) + ")::varchar" : args.get(2);
                yield "(CASE WHEN (" + args.get(0) + ") IS NOT NULL THEN (" + args.get(1)
                        + ") ELSE (" + nullArm + ") END)";
            }
            case "decode" -> {
                if (rawArgs.size() < 3) {
                    yield null;
                }
                List<String> args = rewriteArgs(rawArgs, bodyDepth, expressionDepth);
                String defaultValue = args.size() % 2 == 0 ? args.getLast() : "NULL";
                yield "(CASE" + decodeBranches(args) + " ELSE (" + defaultValue + ") END)";
            }
            default -> null;
        };
    }

    private static String decodeBranches(List<String> args) {
        int pairs = (args.size() - 1) / 2;
        StringBuilder branches = new StringBuilder();
        if (pairs == 1 || comparesInOrder(args, pairs)) {
            for (int pair = 0; pair < pairs; pair++) {
                branches.append(" WHEN (").append(args.get(0)).append(") IS NOT DISTINCT FROM (")
                        .append(args.get(pair * 2 + 1)).append(") THEN (").append(args.get(pair * 2 + 2)).append(")");
            }
            return branches.toString();
        }
        StringBuilder candidates = new StringBuilder("(" + args.get(0) + ")");
        for (int pair = 0; pair < pairs; pair++) {
            candidates.append(", (").append(args.get(pair * 2 + 1)).append(")");
            // decode_index counts the first argument as element 1, so the first search value is element 2.
            branches.append(" WHEN ").append(pair + 2)
                    .append(" THEN (").append(args.get(pair * 2 + 2)).append(")");
        }
        return " floci_internal.decode_index(ARRAY[" + candidates + "])" + branches;
    }

    /**
     * Whether to compare the search values one after the other, which repeats the first argument. A string literal or a
     * parameter is not repeated: PostgreSQL gives it the type of what it is compared with, and refuses a parameter whose
     * first comparison does not tell. Parentheses around it do not change that.
     */
    private static boolean comparesInOrder(List<String> args, int pairs) {
        String ungrouped = PARENTHESES.matcher(args.get(0)).replaceAll(" ");
        return isPlainValue(args.get(0)) && !RedshiftAggregateSqlRewriter.isStringOrParameter(ungrouped)
                && IntStream.range(0, pairs).anyMatch(pair -> !isLiteral(args.get(pair * 2 + 1)));
    }

    /**
     * Whether an expression is a name, literal or parameter, maybe with a sign or casts: nothing that costs to evaluate
     * again. Parentheses may only group such a value or belong to a cast.
     */
    private static boolean isPlainValue(String expression) {
        String unsigned = SIGN.matcher(expression).replaceAll("$1");
        List<Token> tokens = RedshiftAuditSql.tokens(TYPE_MODIFIER.matcher(unsigned).replaceAll("$1"));
        return NUMBER.matcher(expression).matches()
                || IntStream.range(0, tokens.size()).allMatch(i -> tokens.get(i).kind() != Kind.SYMBOL
                        || List.of(".", ":", "$", ")").contains(tokens.get(i).text())
                        || opensPlainGroup(tokens, i));
    }

    private static boolean opensPlainGroup(List<Token> tokens, int i) {
        return RedshiftDateSqlRewriter.isSymbol(tokens.get(i), "(")
                && (i == 0 || RedshiftDateSqlRewriter.isSymbol(tokens.get(i - 1), "(")
                        || RedshiftDateSqlRewriter.isWord(tokens.get(i - 1), "cast"))
                && i + 1 < tokens.size()
                && !SUBQUERY_KEYWORDS.contains(RedshiftDateSqlRewriter.lower(tokens.get(i + 1)));
    }

    private static boolean isLiteral(String expression) {
        return NUMBER.matcher(expression).matches() || isStringOrNull(expression);
    }

    private static boolean isStringOrNull(String expression) {
        List<Token> tokens = RedshiftAuditSql.tokens(expression);
        return tokens.size() == 1
                && (tokens.getFirst().kind() == Kind.STRING || RedshiftDateSqlRewriter.isWord(tokens.getFirst(), "null"));
    }

    /**
     * Redshift gives {@code NVL2} the type of a character not-null arm and casts the null arm to it, where a
     * PostgreSQL {@code CASE} would convert a literal to the other arm's type. Only literals and explicit casts
     * reveal their type here; a column's type is unknown.
     */
    private static boolean needsCharacterCast(String notNullArm, String nullArm) {
        return !isStringOrNull(nullArm) && isCharacterExpression(RedshiftAuditSql.tokens(notNullArm));
    }

    private static boolean isCharacterExpression(List<Token> tokens) {
        if (tokens.isEmpty()) {
            return false;
        }
        Token first = tokens.getFirst();
        if (tokens.size() == 1) {
            return first.kind() == Kind.STRING;
        }
        if (RedshiftDateSqlRewriter.isWord(first, "cast") && RedshiftDateSqlRewriter.isSymbol(tokens.get(1), "(")) {
            return isCastToCharacterType(tokens);
        }
        // A literal or a possibly qualified name, directly followed by ::type.
        int cursor = 1;
        while (cursor + 1 < tokens.size() && RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor), ".")) {
            cursor += 2;
        }
        return first.kind() != Kind.SYMBOL
                && cursor + 2 < tokens.size()
                && RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor), ":")
                && RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor + 1), ":")
                && isCharacterType(tokens.subList(cursor + 2, tokens.size()));
    }

    private static boolean isCastToCharacterType(List<Token> tokens) {
        int depth = 0;
        int typeStart = -1;
        for (int i = 1; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (RedshiftDateSqlRewriter.isSymbol(token, "(")) {
                depth++;
            } else if (RedshiftDateSqlRewriter.isSymbol(token, ")")) {
                depth--;
                if (depth == 0) {
                    return i == tokens.size() - 1 && typeStart > 0 && isCharacterType(tokens.subList(typeStart, i));
                }
            } else if (depth == 1 && RedshiftDateSqlRewriter.isWord(token, "as")) {
                typeStart = i + 1;
            }
        }
        return false;
    }

    /** Whether the tokens are exactly a character type name with an optional length. */
    private static boolean isCharacterType(List<Token> tokens) {
        if (tokens.isEmpty() || tokens.getFirst().kind() != Kind.WORD
                || !CHARACTER_TYPES.contains(RedshiftDateSqlRewriter.lower(tokens.getFirst()))) {
            return false;
        }
        int cursor = tokens.size() > 1 && RedshiftDateSqlRewriter.isWord(tokens.get(1), "varying") ? 2 : 1;
        return cursor == tokens.size()
                || (tokens.size() == cursor + 3
                        && RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor), "(")
                        && RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor + 2), ")"));
    }

    private static List<String> rewriteArgs(List<String> rawArgs, int bodyDepth, int expressionDepth) {
        List<String> rewritten = new ArrayList<>(rawArgs.size());
        for (String arg : rawArgs) {
            rewritten.add(rewrite(arg, bodyDepth, expressionDepth + 1));
        }
        return rewritten;
    }

    private static boolean mightContainConditionalSyntax(String sql) {
        return RedshiftDateSqlRewriter.containsIgnoreCase(sql, "nvl")
                || RedshiftDateSqlRewriter.containsIgnoreCase(sql, "decode");
    }
}
