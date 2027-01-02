package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import static io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner.quoteIdentifier;
import static io.floci.aws.services.redshift.proxy.RedshiftAggregateSqlRewriter.closingParen;
import static io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.isSymbol;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.isIdentifierLike;

/**
 * The names PostgreSQL gives to select-list expressions that have no alias.
 *
 * <p>Follows {@code FigureColname} in PostgreSQL's {@code parse_target.c}: a column or a function gives a strong
 * name. A cast or a {@code CASE} gives a weak one, its type or {@code case}, and only when the expression inside
 * it has no strong name. Everything else, such as an operator or a constant, has no name.
 */
final class PostgresColumnNames {

    /** The name of a column whose expression gives none, as a quoted identifier. */
    static final String UNNAMED = "\"?column?\"";

    private static final Set<String> OPERATOR_WORDS = Set.of(
            "AND", "OR", "NOT", "IS", "ISNULL", "NOTNULL", "IN", "LIKE", "ILIKE", "SIMILAR", "BETWEEN");

    private static final int MAX_FLOAT4_PRECISION = 24;

    /** A name as SQL text, quoted unless it is copied from the statement. */
    private record Name(String sql, boolean strong) {

        static Name strong(String identifier) {
            return new Name(quoteIdentifier(identifier), true);
        }

        static Name weak(String identifier) {
            return new Name(quoteIdentifier(identifier), false);
        }
    }

    private PostgresColumnNames() {
    }

    /** The output column name of {@code expression}, as SQL text that can follow {@code AS}. */
    static String of(List<Token> expression) {
        Name name = infer(expression);
        return name == null ? UNNAMED : name.sql();
    }

    private static Name infer(List<Token> tokens) {
        if (tokens.isEmpty()) {
            return null;
        }
        int n = tokens.size();
        if (isSymbol(tokens.getFirst(), "(") && closingParen(tokens, 0, n) == n - 1) {
            return inferParenthesized(tokens.subList(1, n - 1));
        }
        boolean[] nested = nestedTokens(tokens);
        int suffixIdx = -1;
        int stringIdx = -1;
        boolean atTimeZone = false;
        for (int i = 0; i < n; i++) {
            Token token = tokens.get(i);
            if (nested[i] || isSymbol(token, ".") || (i > 0 && isSymbol(tokens.get(i - 1), "."))) {
                continue;
            }
            if (isCastOperator(tokens, i)) {
                suffixIdx = i++;
            } else if (token.kind() == Kind.SYMBOL
                    || (token.kind() == Kind.WORD && OPERATOR_WORDS.contains(upper(token)))) {
                return null;
            } else if (token.keyword("COLLATE")) {
                suffixIdx = i;
            } else if (token.keyword("AT") && i + 1 < n && tokens.get(i + 1).keyword("TIME")) {
                atTimeZone = true;
            } else if (token.kind() == Kind.STRING && stringIdx < 0) {
                stringIdx = i;
            }
        }
        if (atTimeZone) {
            return Name.strong("timezone");
        }
        if (suffixIdx > 0) {
            Name operand = infer(tokens.subList(0, suffixIdx));
            return tokens.get(suffixIdx).keyword("COLLATE")
                    ? operand : castName(operand, tokens.subList(suffixIdx + 2, n));
        }
        if (tokens.getFirst().keyword("CASE")) {
            return caseName(tokens);
        }
        if (stringIdx >= 0) {
            return castName(null, tokens.subList(0, stringIdx));
        }
        return inferOperand(tokens);
    }

    private static Name inferParenthesized(List<Token> inner) {
        if (inner.isEmpty()) {
            return null;
        }
        Token first = inner.getFirst();
        if (first.keyword("VALUES")) {
            return Name.strong("column1");
        }
        if (first.keyword("SELECT") || first.keyword("WITH")) {
            String column = RedshiftQualifySqlRewriter.firstColumnName(inner);
            return column == null ? null : new Name(column, true);
        }
        boolean[] nested = nestedTokens(inner);
        for (int i = 0; i < inner.size(); i++) {
            if (!nested[i] && isSymbol(inner.get(i), ",")) {
                return Name.strong("row");
            }
        }
        return infer(inner);
    }

    /** The name of an expression without operators: a column, a function call, an array, or a constant. */
    private static Name inferOperand(List<Token> tokens) {
        int n = tokens.size();
        Token first = tokens.getFirst();
        Token last = tokens.getLast();
        if (first.keyword("ARRAY") && n > 1) {
            return Name.strong("array");
        }
        if (first.keyword("APPROXIMATE") && n > 1 && isIdentifierLike(tokens.get(1))) {
            return inferOperand(tokens.subList(1, n));
        }
        if (isSymbol(last, "]")) {
            return infer(tokens.subList(0, openingBracket(tokens)));
        }
        if (n >= 3 && isIdentifierLike(last) && isSymbol(tokens.get(n - 2), ".")) {
            return new Name(last.text(), true);
        }
        int nameIdx = pathEnd(tokens);
        if (!isIdentifierLike(tokens.get(nameIdx))) {
            return null;
        }
        if (nameIdx + 1 < n && isSymbol(tokens.get(nameIdx + 1), "(")) {
            return functionName(tokens, nameIdx);
        }
        if (n > 1 || first.keyword("TRUE") || first.keyword("FALSE") || first.keyword("NULL")) {
            return null;
        }
        return new Name(first.text(), true);
    }

    private static Name functionName(List<Token> tokens, int nameIdx) {
        if (RedshiftDateSqlRewriter.isDatePartCall(tokens, nameIdx)) {
            return Name.strong(RedshiftDateSqlRewriter.PGDATE_PART);
        }
        Token function = tokens.get(nameIdx);
        int close = closingParen(tokens, nameIdx + 1, tokens.size());
        if (nameIdx == 0 && function.kind() == Kind.WORD && close > 0) {
            List<Token> arguments = tokens.subList(2, close);
            switch (upper(function)) {
                case "CAST" -> {
                    return castFunctionName(arguments);
                }
                case "ROW", "EXISTS" -> {
                    return Name.strong(function.identifier());
                }
                case "TRIM" -> {
                    return Name.strong(trimFunction(arguments));
                }
                default -> {
                }
            }
        }
        return new Name(function.text(), true);
    }

    private static Name castFunctionName(List<Token> arguments) {
        boolean[] nested = nestedTokens(arguments);
        for (int i = arguments.size() - 1; i > 0; i--) {
            if (!nested[i] && arguments.get(i).keyword("AS")) {
                return castName(infer(arguments.subList(0, i)), arguments.subList(i + 1, arguments.size()));
            }
        }
        return null;
    }

    private static String trimFunction(List<Token> arguments) {
        if (!arguments.isEmpty() && arguments.getFirst().keyword("LEADING")) {
            return "ltrim";
        }
        return !arguments.isEmpty() && arguments.getFirst().keyword("TRAILING") ? "rtrim" : "btrim";
    }

    private static Name caseName(List<Token> tokens) {
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.keyword("CASE")) {
                depth++;
            } else if (token.keyword("END")) {
                depth--;
            } else if (depth == 1 && token.keyword("ELSE")) {
                Name name = infer(tokens.subList(i + 1, tokens.size() - 1));
                return name != null && name.strong() ? name : Name.weak("case");
            }
        }
        return Name.weak("case");
    }

    private static Name castName(Name operand, List<Token> type) {
        if (operand != null && operand.strong()) {
            return operand;
        }
        String typeName = typeName(type);
        return typeName == null ? operand : Name.weak(typeName);
    }

    /** The {@code pg_type} name behind the SQL spelling of a type. */
    private static String typeName(List<Token> type) {
        if (type.isEmpty()) {
            return null;
        }
        int nameIdx = pathEnd(type);
        Token name = type.get(nameIdx);
        if (!isIdentifierLike(name)) {
            return null;
        }
        if (nameIdx > 0 || name.kind() == Kind.IDENTIFIER) {
            return name.identifier();
        }
        boolean varying = type.size() > 1 && type.get(1).keyword("VARYING");
        return switch (upper(name)) {
            case "INT", "INTEGER" -> "int4";
            case "BIGINT" -> "int8";
            case "SMALLINT" -> "int2";
            case "REAL" -> "float4";
            case "DOUBLE" -> "float8";
            case "FLOAT" -> isSinglePrecision(type) ? "float4" : "float8";
            case "DECIMAL", "DEC" -> "numeric";
            case "BOOLEAN" -> "bool";
            case "CHAR", "CHARACTER", "NCHAR" -> varying ? "varchar" : "bpchar";
            case "NATIONAL" -> typeName(type.subList(1, type.size()));
            case "BIT" -> varying ? "varbit" : "bit";
            case "TIME", "TIMESTAMP" -> type.stream().anyMatch(token -> token.keyword("WITH"))
                    ? name.identifier() + "tz" : name.identifier();
            default -> name.identifier();
        };
    }

    private static boolean isSinglePrecision(List<Token> floatType) {
        return floatType.size() > 2 && isSymbol(floatType.get(1), "(")
                && floatType.get(2).text().matches("\\d{1,2}")
                && Integer.parseInt(floatType.get(2).text()) <= MAX_FLOAT4_PRECISION;
    }

    /** Marks the tokens in parentheses, brackets, or a {@code CASE}, with the ones that open and close these. */
    private static boolean[] nestedTokens(List<Token> tokens) {
        boolean[] nested = new boolean[tokens.size()];
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            boolean opens = isSymbol(token, "(") || isSymbol(token, "[") || token.keyword("CASE");
            boolean closes = isSymbol(token, ")") || isSymbol(token, "]") || token.keyword("END");
            if (opens) {
                depth++;
            }
            nested[i] = depth > 0;
            if (closes && depth > 0) {
                depth--;
            }
        }
        return nested;
    }

    private static boolean isCastOperator(List<Token> tokens, int i) {
        return isSymbol(tokens.get(i), ":") && i + 1 < tokens.size() && isSymbol(tokens.get(i + 1), ":");
    }

    /** The index of the last name in the dotted path that {@code tokens} start with. */
    private static int pathEnd(List<Token> tokens) {
        int i = 0;
        while (i + 2 < tokens.size() && isIdentifierLike(tokens.get(i)) && isSymbol(tokens.get(i + 1), ".")
                && isIdentifierLike(tokens.get(i + 2))) {
            i += 2;
        }
        return i;
    }

    private static int openingBracket(List<Token> tokens) {
        int depth = 0;
        for (int i = tokens.size() - 1; i > 0; i--) {
            if (isSymbol(tokens.get(i), "]")) {
                depth++;
            } else if (isSymbol(tokens.get(i), "[") && --depth == 0) {
                return i;
            }
        }
        return 0;
    }

    private static String upper(Token token) {
        return token.text().toUpperCase(Locale.ROOT);
    }
}
