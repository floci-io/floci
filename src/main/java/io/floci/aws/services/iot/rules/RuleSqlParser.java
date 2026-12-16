package io.floci.aws.services.iot.rules;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iot.rules.RuleSql.Aliased;
import io.floci.aws.services.iot.rules.RuleSql.ArrayLiteral;
import io.floci.aws.services.iot.rules.RuleSql.Call;
import io.floci.aws.services.iot.rules.RuleSql.Comparison;
import io.floci.aws.services.iot.rules.RuleSql.Conjunction;
import io.floci.aws.services.iot.rules.RuleSql.Disjunction;
import io.floci.aws.services.iot.rules.RuleSql.Expr;
import io.floci.aws.services.iot.rules.RuleSql.Literal;
import io.floci.aws.services.iot.rules.RuleSql.Membership;
import io.floci.aws.services.iot.rules.RuleSql.Negation;
import io.floci.aws.services.iot.rules.RuleSql.Operator;
import io.floci.aws.services.iot.rules.RuleSql.Path;
import io.floci.aws.services.iot.rules.RuleSql.Payload;
import io.floci.aws.services.iot.rules.RuleSql.Projection;
import io.floci.aws.services.iot.rules.RuleSql.SelectAll;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Recursive descent parser for the subset of the AWS IoT rules SQL dialect Floci evaluates:
 *
 * <pre>
 * statement  := SELECT item (',' item)* FROM string [WHERE expr]
 * item       := '*' [AS identifier] | operand [AS identifier]
 * expr       := term (OR term)*
 * term       := factor (AND factor)*
 * factor     := NOT factor | '(' expr ')' | operand [comparison operand | IN operand]
 * comparison := '=' | '<>' | '!=' | '<' | '<=' | '>' | '>='
 * operand    := path | literal | array | call
 * array      := '[' [operand (',' operand)*] ']'
 * call       := topic '(' [integer] ')' | (startswith | endswith) '(' operand ',' operand ')'
 *             | (clientid | timestamp | accountid | newuuid) '(' ')' | (isNull | isUndefined) '(' operand ')'
 *             | parse_time '(' string ',' operand ')'
 * path       := identifier ('.' identifier)*
 * literal    := 'string' | "string" | number | TRUE | FALSE | NULL
 * </pre>
 *
 * Keywords and function names are case insensitive, field names are case sensitive, and anything
 * outside the grammar raises {@link RuleSqlParseException} naming the offending token.
 */
public final class RuleSqlParser {

    private static final Set<String> KEYWORDS =
            Set.of("SELECT", "FROM", "WHERE", "AS", "AND", "OR", "NOT", "IN", "TRUE", "FALSE", "NULL");

    /**
     * Bounds the work one statement can cost, counting real tokens only: {@link #tokenize} appends
     * an end marker. Real rules are a few dozen tokens, so this only stops a pathological statement
     * from driving the recursive descent, or the equally recursive evaluation of the tree it
     * produces, into a stack overflow.
     */
    private static final int MAX_TOKENS = 1000;

    /** The supported functions by lower case name: the spelling AWS documents and the arguments each takes. */
    private static final Map<String, Signature> FUNCTIONS = Stream.of(
                    new Signature("topic", 0, 1), new Signature("startswith", 2, 2), new Signature("endswith", 2, 2),
                    new Signature("clientid", 0, 0), new Signature("timestamp", 0, 0), new Signature("accountid", 0, 0),
                    new Signature("newuuid", 0, 0), new Signature("isNull", 1, 1), new Signature("isUndefined", 1, 1),
                    new Signature("parse_time", 2, 2))
            .collect(Collectors.toMap(signature -> signature.name().toLowerCase(Locale.ROOT), Function.identity()));

    /** A {@code parse_time} pattern outside its quoted text: numeric date and time fields and plain separators. */
    private static final Pattern TIME_FIELDS = Pattern.compile("[yMdHhmsS0-9 :/.,_-]+");

    private final List<Token> tokens;
    private int index;

    private RuleSqlParser(List<Token> tokens) {
        this.tokens = tokens;
    }

    public static RuleSql parse(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new RuleSqlParseException("Empty topic rule SQL statement", "", 0);
        }
        List<Token> tokens = tokenize(sql);
        if (tokens.size() - 1 > MAX_TOKENS) {
            Token beyondLimit = tokens.get(MAX_TOKENS);
            throw new RuleSqlParseException("Statement has more than " + MAX_TOKENS + " tokens",
                    beyondLimit.text(), beyondLimit.position());
        }
        return new RuleSqlParser(tokens).statement();
    }

    private RuleSql statement() {
        expectKeyword("SELECT");
        List<Projection> projections = new ArrayList<>();
        projections.add(projection());
        while (matchSymbol(",")) {
            projections.add(projection());
        }
        expectKeyword("FROM");
        Token filter = peek();
        if (filter.kind() != Kind.STRING || filter.text().isBlank()) {
            throw fail("Expected a quoted topic filter after FROM", filter);
        }
        advance();
        Expr where = matchKeyword("WHERE") ? expression() : null;
        Token trailing = peek();
        if (trailing.kind() != Kind.END) {
            throw fail("Unsupported trailing input", trailing);
        }
        return new RuleSql(projections, filter.text(), where);
    }

    private Projection projection() {
        if (matchSymbol("*")) {
            return matchKeyword("AS") ? new Aliased(new Payload(), alias()) : new SelectAll();
        }
        Token start = peek();
        Expr expression = operand();
        return new Aliased(expression, matchKeyword("AS") ? alias() : defaultAlias(expression, start));
    }

    private String alias() {
        Token token = peek();
        if (token.kind() != Kind.IDENTIFIER) {
            throw fail("Expected an alias after AS", token);
        }
        advance();
        return token.text();
    }

    private String defaultAlias(Expr expression, Token start) {
        return switch (expression) {
            case Path path -> path.segments().getLast();
            case Call call -> call.function();
            default -> throw fail("Select item needs an AS alias", start);
        };
    }

    private Expr expression() {
        Expr left = term();
        while (matchKeyword("OR")) {
            left = new Disjunction(left, term());
        }
        return left;
    }

    private Expr term() {
        Expr left = factor();
        while (matchKeyword("AND")) {
            left = new Conjunction(left, factor());
        }
        return left;
    }

    private Expr factor() {
        if (matchKeyword("NOT")) {
            return new Negation(factor());
        }
        if (matchSymbol("(")) {
            Expr grouped = expression();
            expectSymbol(")");
            return grouped;
        }
        Expr left = operand();
        if (matchKeyword("IN")) {
            return new Membership(left, operand());
        }
        Operator operator = comparisonOperator();
        return operator == null ? left : new Comparison(left, operator, operand());
    }

    private Operator comparisonOperator() {
        Token token = peek();
        if (token.kind() != Kind.SYMBOL) {
            return null;
        }
        Operator operator = switch (token.text()) {
            case "=" -> Operator.EQUAL;
            case "<>", "!=" -> Operator.NOT_EQUAL;
            case "<" -> Operator.LESS;
            case "<=" -> Operator.LESS_OR_EQUAL;
            case ">" -> Operator.GREATER;
            case ">=" -> Operator.GREATER_OR_EQUAL;
            default -> null;
        };
        if (operator != null) {
            advance();
        }
        return operator;
    }

    private Expr operand() {
        Token token = peek();
        switch (token.kind()) {
            case STRING -> {
                advance();
                return RuleSql.text(token.text());
            }
            case NUMBER -> {
                advance();
                return numberLiteral(token);
            }
            case KEYWORD -> {
                String keyword = token.text().toUpperCase(Locale.ROOT);
                if (keyword.equals("TRUE") || keyword.equals("FALSE")) {
                    advance();
                    return RuleSql.bool(keyword.equals("TRUE"));
                }
                if (keyword.equals("NULL")) {
                    advance();
                    return RuleSql.nullValue();
                }
                throw fail("Unexpected keyword", token);
            }
            case IDENTIFIER -> {
                advance();
                return peekIsSymbol("(") ? call(token) : path(token);
            }
            default -> {
                if (matchSymbol("[")) {
                    return arrayLiteral();
                }
                throw fail("Expected a field, literal, array or function", token);
            }
        }
    }

    private Expr arrayLiteral() {
        List<Expr> elements = new ArrayList<>();
        if (!matchSymbol("]")) {
            elements.add(operand());
            while (matchSymbol(",")) {
                elements.add(operand());
            }
            expectSymbol("]");
        }
        return new ArrayLiteral(elements);
    }

    /** Only an exponent that a {@code BigDecimal} cannot hold, such as {@code 1e99999999999}, is out of range. */
    private Literal numberLiteral(Token token) {
        try {
            String text = token.text();
            BigDecimal value = new BigDecimal(text);
            boolean integer = text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0;
            return integer && value.unscaledValue().bitLength() < 64
                    ? RuleSql.number(value.longValue())
                    : RuleSql.decimal(value);
        } catch (NumberFormatException e) {
            throw fail("Number is out of range", token);
        }
    }

    private Expr path(Token first) {
        List<String> segments = new ArrayList<>();
        segments.add(first.text());
        while (matchSymbol(".")) {
            Token segment = peek();
            if (segment.kind() != Kind.IDENTIFIER) {
                throw fail("Expected a field name after '.'", segment);
            }
            advance();
            segments.add(segment.text());
        }
        return new Path(segments);
    }

    private Expr call(Token name) {
        Signature signature = FUNCTIONS.get(name.text().toLowerCase(Locale.ROOT));
        if (signature == null) {
            throw fail("Unsupported function", name);
        }
        expectSymbol("(");
        List<Expr> arguments = new ArrayList<>();
        if (!peekIsSymbol(")")) {
            arguments.add(operand());
            while (matchSymbol(",")) {
                arguments.add(operand());
            }
        }
        expectSymbol(")");
        if (arguments.size() < signature.minArguments() || arguments.size() > signature.maxArguments()) {
            throw fail("Function " + signature.name() + " does not take " + arguments.size() + " arguments", name);
        }
        if (signature.name().equals("topic") && !arguments.isEmpty()) {
            validateTopicSegment(arguments.getFirst(), name);
        }
        if (signature.name().equals("parse_time")) {
            validateTimePattern(arguments.getFirst(), name);
        }
        return new Call(signature.name(), arguments);
    }

    private void validateTopicSegment(Expr argument, Token name) {
        if (!(argument instanceof Literal literal) || !literal.value().isIntegralNumber() || JsonNodes.asLong(literal.value(), 0L) < 1) {
            throw fail("topic() takes no argument or a segment number starting at 1", name);
        }
    }

    private void validateTimePattern(Expr argument, Token name) {
        String reason = "parse_time() takes a string pattern of the numeric fields y, M, d, H, h, m, s and S";
        String pattern = argument instanceof Literal literal && literal.value().isString()
                ? literal.value().stringValue(null)
                : "";
        String fields = pattern.replaceAll("'[^']*'", " ");
        if (!TIME_FIELDS.matcher(fields).matches() || fields.contains("MMM")) {
            throw fail(reason, name);
        }
        try {
            DateTimeFormatter.ofPattern(pattern, Locale.ROOT);
        } catch (IllegalArgumentException e) {
            throw fail(reason, name);
        }
    }

    private Token peek() {
        return tokens.get(index);
    }

    private void advance() {
        if (peek().kind() != Kind.END) {
            index++;
        }
    }

    private boolean peekIsSymbol(String symbol) {
        return peek().kind() == Kind.SYMBOL && peek().text().equals(symbol);
    }

    private boolean matchSymbol(String symbol) {
        if (!peekIsSymbol(symbol)) {
            return false;
        }
        advance();
        return true;
    }

    private void expectSymbol(String symbol) {
        if (!matchSymbol(symbol)) {
            throw fail("Expected '" + symbol + "'", peek());
        }
    }

    private boolean matchKeyword(String keyword) {
        if (peek().kind() != Kind.KEYWORD || !peek().text().equalsIgnoreCase(keyword)) {
            return false;
        }
        advance();
        return true;
    }

    private void expectKeyword(String keyword) {
        if (!matchKeyword(keyword)) {
            throw fail("Expected " + keyword, peek());
        }
    }

    private RuleSqlParseException fail(String reason, Token token) {
        return new RuleSqlParseException(reason, token.text(), token.position());
    }

    private static List<Token> tokenize(String sql) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '\'' || c == '"') {
                i = readString(sql, i, tokens);
            } else if (isNumberStart(sql, i)) {
                i = readNumber(sql, i, tokens);
            } else if (Character.isLetter(c) || c == '_') {
                i = readWord(sql, i, tokens);
            } else {
                i = readSymbol(sql, i, tokens);
            }
        }
        tokens.add(new Token(Kind.END, "", sql.length()));
        return tokens;
    }

    private static boolean isNumberStart(String sql, int i) {
        char c = sql.charAt(i);
        return Character.isDigit(c) || (c == '-' && i + 1 < sql.length() && Character.isDigit(sql.charAt(i + 1)));
    }

    /** A string in single or double quotes, as AWS's own examples use both; the quote is doubled to escape it. */
    private static int readString(String sql, int start, List<Token> tokens) {
        char quote = sql.charAt(start);
        StringBuilder value = new StringBuilder();
        int i = start + 1;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c != quote) {
                value.append(c);
                i++;
            } else if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                value.append(quote);
                i += 2;
            } else {
                tokens.add(new Token(Kind.STRING, value.toString(), start));
                return i + 1;
            }
        }
        throw new RuleSqlParseException("Unterminated string literal", String.valueOf(quote), start);
    }

    private static int readNumber(String sql, int start, List<Token> tokens) {
        int i = start + 1;
        boolean decimalPoint = false;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isDigit(c)) {
                i++;
            } else if (c == '.' && !decimalPoint && i + 1 < sql.length() && Character.isDigit(sql.charAt(i + 1))) {
                decimalPoint = true;
                i++;
            } else {
                break;
            }
        }
        if (i + 1 < sql.length() && (sql.charAt(i) == 'e' || sql.charAt(i) == 'E')) {
            int digit = sql.charAt(i + 1) == '+' || sql.charAt(i + 1) == '-' ? i + 2 : i + 1;
            if (digit < sql.length() && Character.isDigit(sql.charAt(digit))) {
                i = digit + 1;
                while (i < sql.length() && Character.isDigit(sql.charAt(i))) {
                    i++;
                }
            }
        }
        tokens.add(new Token(Kind.NUMBER, sql.substring(start, i), start));
        return i;
    }

    private static int readWord(String sql, int start, List<Token> tokens) {
        int i = start;
        while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
            i++;
        }
        String word = sql.substring(start, i);
        Kind kind = KEYWORDS.contains(word.toUpperCase(Locale.ROOT)) ? Kind.KEYWORD : Kind.IDENTIFIER;
        tokens.add(new Token(kind, word, start));
        return i;
    }

    private static int readSymbol(String sql, int start, List<Token> tokens) {
        String two = start + 1 < sql.length() ? sql.substring(start, start + 2) : "";
        if (two.equals("<>") || two.equals("<=") || two.equals(">=") || two.equals("!=")) {
            tokens.add(new Token(Kind.SYMBOL, two, start));
            return start + 2;
        }
        String one = sql.substring(start, start + 1);
        if (!",.()[]*=<>".contains(one)) {
            throw new RuleSqlParseException("Unsupported character", one, start);
        }
        tokens.add(new Token(Kind.SYMBOL, one, start));
        return start + 1;
    }

    private enum Kind {
        IDENTIFIER, KEYWORD, STRING, NUMBER, SYMBOL, END
    }

    private record Token(Kind kind, String text, int position) {
    }

    private record Signature(String name, int minArguments, int maxArguments) {
    }
}
