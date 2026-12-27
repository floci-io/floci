package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.RoutineContext;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.RoutineKind;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Rewrites Redshift conditional expressions ({@code NVL}, {@code NVL2}, {@code DECODE}) into standard
 * PostgreSQL {@code COALESCE} and {@code CASE} expressions so native type resolution and short-circuit
 * evaluation are preserved, while leaving PostgreSQL's built-in 2-argument {@code decode(text, text)} untouched.
 */
final class RedshiftConditionalSqlRewriter {

    private static final Set<String> OBJECT_NAME_KEYWORDS = Set.of(
            "function", "procedure", "aggregate", "table", "view", "into", "with", "recursive", "as");

    private record ParsedCall(int closeParenIndex, List<String> args) {
    }

    private RedshiftConditionalSqlRewriter() {
    }

    static String rewrite(String sql) {
        return rewrite(sql, 0);
    }

    private static String rewrite(String sql, int bodyDepth) {
        if (sql == null || sql.isEmpty() || !mightContainConditionalSyntax(sql)) {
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
                if (bodyDepth < RedshiftDateSqlRewriter.MAX_ROUTINE_NESTING_DEPTH
                        && (routineContext.kind() == RoutineKind.DO_BLOCK
                                || (routineContext.kind() == RoutineKind.CREATE_ROUTINE
                                        && RedshiftDateSqlRewriter.isWord(prev, "as")))) {
                    String delimiter = RedshiftDateSqlRewriter.extractDollarDelimiter(tok.text());
                    if (delimiter != null) {
                        String inner = tok.text().substring(delimiter.length(),
                                tok.text().length() - delimiter.length());
                        String rewrittenInner = rewrite(inner, bodyDepth + 1);
                        if (!rewrittenInner.equals(inner)) {
                            replacements.add(new Replacement(
                                    tok.start() + delimiter.length(),
                                    tok.end() - delimiter.length(),
                                    rewrittenInner));
                        }
                    }
                }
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

            String replacement = rewriteCall(word, call.args(), bodyDepth);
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

    private static boolean isObjectNamePosition(List<Token> tokens, int nameStartIndex) {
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

    private static ParsedCall parseCall(String sql, List<Token> tokens, int openParenIndex) {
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

    private static String rewriteCall(String name, List<String> rawArgs, int bodyDepth) {
        return switch (name) {
            case "nvl" -> {
                if (rawArgs.size() < 2) {
                    yield null;
                }
                List<String> args = rewriteArgs(rawArgs, bodyDepth);
                yield "COALESCE(" + String.join(", ", args) + ")";
            }
            case "nvl2" -> {
                if (rawArgs.size() != 3) {
                    yield null;
                }
                List<String> args = rewriteArgs(rawArgs, bodyDepth);
                yield "(CASE WHEN (" + args.get(0) + ") IS NOT NULL THEN (" + args.get(1)
                        + ") ELSE (" + args.get(2) + ") END)";
            }
            case "decode" -> {
                if (rawArgs.size() < 3) {
                    yield null;
                }
                List<String> args = rewriteArgs(rawArgs, bodyDepth);
                String expr = args.get(0);
                StringBuilder sb = new StringBuilder("(CASE");
                int idx = 1;
                while (idx + 1 < args.size()) {
                    sb.append(" WHEN (").append(expr)
                            .append(") IS NOT DISTINCT FROM (").append(args.get(idx))
                            .append(") THEN (").append(args.get(idx + 1)).append(")");
                    idx += 2;
                }
                String defaultValue = idx < args.size() ? args.get(idx) : "NULL";
                sb.append(" ELSE (").append(defaultValue).append(") END)");
                yield sb.toString();
            }
            default -> null;
        };
    }

    private static List<String> rewriteArgs(List<String> rawArgs, int bodyDepth) {
        List<String> rewritten = new ArrayList<>(rawArgs.size());
        for (String arg : rawArgs) {
            rewritten.add(rewrite(arg, bodyDepth));
        }
        return rewritten;
    }

    private static boolean mightContainConditionalSyntax(String sql) {
        return RedshiftDateSqlRewriter.containsIgnoreCase(sql, "nvl")
                || RedshiftDateSqlRewriter.containsIgnoreCase(sql, "decode");
    }
}
