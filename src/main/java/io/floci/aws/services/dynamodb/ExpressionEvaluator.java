package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Proper tokenizer/parser/evaluator for DynamoDB filter expressions and key condition expressions.
 * Replaces the regex-based splitting approach that breaks on compact formats like
 * {@code (#f0 = :v0)AND(#f1 BETWEEN :v1 AND :v2)}.
 */
final class ExpressionEvaluator {

    static final Set<String> CONDITION_FUNCTIONS = Set.of(
            "attribute_exists", "attribute_not_exists", "attribute_type", "begins_with", "contains", "size");

    private ExpressionEvaluator() {}

    // ── Token types ──

    enum TokenType {
        // Literals / identifiers
        IDENTIFIER,      // plain name like "pk", "info"
        NAME_REF,        // #name
        VALUE_REF,       // :value
        // Keywords
        AND, OR, NOT, IN, BETWEEN,
        // Comparators
        EQ,    // =
        NE,    // <>
        LT,    // <
        LE,    // <=
        GT,    // >
        GE,    // >=
        // Punctuation
        LPAREN, RPAREN, COMMA, DOT, LBRACKET, RBRACKET,
        NUMBER,          // list index digits
        UNKNOWN,         // any other character
        // End
        EOF
    }

    record Token(TokenType type, String value, int pos) {
        int end() {
            return pos + value.length();
        }
    }

    // ── Tokenizer ──

    static List<Token> tokenize(String expression) {
        ArrayList<Token> tokens = new ArrayList<>();
        int i = 0;
        int len = expression.length();

        while (i < len) {
            char c = expression.charAt(i);

            // Skip whitespace. DynamoDB skips only these characters.
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                i++;
                continue;
            }

            // Punctuation
            if (c == '(') { tokens.add(new Token(TokenType.LPAREN, "(", i)); i++; continue; }
            if (c == ')') { tokens.add(new Token(TokenType.RPAREN, ")", i)); i++; continue; }
            if (c == ',') { tokens.add(new Token(TokenType.COMMA, ",", i)); i++; continue; }
            if (c == '.') { tokens.add(new Token(TokenType.DOT, ".", i)); i++; continue; }
            if (c == '[') { tokens.add(new Token(TokenType.LBRACKET, "[", i)); i++; continue; }
            if (c == ']') { tokens.add(new Token(TokenType.RBRACKET, "]", i)); i++; continue; }

            if (isDigit(c)) {
                int start = i;
                i++;
                // DynamoDB reads a leading 0 as a number of its own, so a[01] fails on "1".
                while (c != '0' && i < len && isDigit(expression.charAt(i))) {
                    i++;
                }
                tokens.add(new Token(TokenType.NUMBER, expression.substring(start, i), start));
                continue;
            }

            // Comparators (must check <> and <= before <, >= before >)
            if (c == '<') {
                if (i + 1 < len && expression.charAt(i + 1) == '>') {
                    tokens.add(new Token(TokenType.NE, "<>", i)); i += 2;
                } else if (i + 1 < len && expression.charAt(i + 1) == '=') {
                    tokens.add(new Token(TokenType.LE, "<=", i)); i += 2;
                } else {
                    tokens.add(new Token(TokenType.LT, "<", i)); i++;
                }
                continue;
            }
            if (c == '>') {
                if (i + 1 < len && expression.charAt(i + 1) == '=') {
                    tokens.add(new Token(TokenType.GE, ">=", i)); i += 2;
                } else {
                    tokens.add(new Token(TokenType.GT, ">", i)); i++;
                }
                continue;
            }
            if (c == '=') { tokens.add(new Token(TokenType.EQ, "=", i)); i++; continue; }

            // Value reference :name
            if (c == ':' && i + 1 < len && isNameChar(expression.charAt(i + 1))) {
                int start = i;
                i++; // skip ':'
                while (i < len && isNameChar(expression.charAt(i))) i++;
                tokens.add(new Token(TokenType.VALUE_REF, expression.substring(start, i), start));
                continue;
            }

            // Name reference #name
            if (c == '#' && i + 1 < len && isNameChar(expression.charAt(i + 1))) {
                int start = i;
                i++; // skip '#'
                while (i < len && isNameChar(expression.charAt(i))) i++;
                tokens.add(new Token(TokenType.NAME_REF, expression.substring(start, i), start));
                continue;
            }

            // Identifier or keyword
            if (isNameStartChar(c)) {
                int start = i;
                while (i < len && isNameChar(expression.charAt(i))) i++;
                String word = expression.substring(start, i);

                String wordLower = word.toLowerCase();
                switch (wordLower) {
                    case "and" -> tokens.add(new Token(TokenType.AND, word, start));
                    case "or" -> tokens.add(new Token(TokenType.OR, word, start));
                    case "not" -> tokens.add(new Token(TokenType.NOT, word, start));
                    case "in" -> tokens.add(new Token(TokenType.IN, word, start));
                    case "between" -> tokens.add(new Token(TokenType.BETWEEN, word, start));
                    default -> tokens.add(new Token(TokenType.IDENTIFIER, word, start));
                }
                continue;
            }

            String unknown = Character.toString(expression.codePointAt(i));
            tokens.add(new Token(TokenType.UNKNOWN, unknown, i));
            i += unknown.length();
        }

        tokens.add(new Token(TokenType.EOF, "", len));
        return tokens;
    }

    private static boolean isNameStartChar(char c) {
        return ('a' <= c && c <= 'z') || ('A' <= c && c <= 'Z');
    }

    private static boolean isNameChar(char c) {
        return isNameStartChar(c) || isDigit(c) || c == '_';
    }

    private static boolean isDigit(char c) {
        return '0' <= c && c <= '9';
    }

    // ── AST nodes ──

    sealed interface Expr {}

    record AndExpr(List<Expr> operands) implements Expr {}
    record OrExpr(List<Expr> operands) implements Expr {}
    record NotExpr(Expr operand) implements Expr {}
    record CompareExpr(Operand left, TokenType op, Operand right) implements Expr {}
    record BetweenExpr(Operand value, Operand low, Operand high) implements Expr {}
    record InExpr(Operand value, List<Operand> candidates) implements Expr {}
    record FunctionCallExpr(String functionName, List<Operand> args) implements Expr {}

    sealed interface Operand {}
    record PathOperand(List<String> segments) implements Operand {}      // e.g. ["info", "#name"] or ["pk"]
    record PlaceholderOperand(String name) implements Operand {}         // e.g. ":val"
    record FunctionOperand(String functionName, List<Operand> args) implements Operand {} // e.g. size(path)

    // ── Parser ──

    static final class Parser {
        private final String expression;
        private final List<Token> tokens;
        private int pos;

        Parser(String expression, List<Token> tokens) {
            this.expression = expression;
            this.tokens = tokens;
            this.pos = 0;
        }

        private Token peek() { return tokens.get(pos); }
        private Token advance() { return tokens.get(pos++); }

        private Token expect(TokenType type) {
            if (peek().type() != type) {
                throw syntaxError();
            }
            return advance();
        }

        private IllegalArgumentException syntaxError() {
            return new IllegalArgumentException(syntaxErrorDetail(expression, tokens, pos));
        }

        Expr parseExpression() {
            Expr expr = parseOrExpr();
            // Don't require EOF here — caller may stop before consuming all tokens (e.g. splitKeyCondition)
            return expr;
        }

        private Expr parseOrExpr() {
            ArrayList<Expr> operands = new ArrayList<>();
            operands.add(parseAndExpr());
            while (peek().type() == TokenType.OR) {
                advance(); // consume OR
                operands.add(parseAndExpr());
            }
            return operands.size() == 1 ? operands.getFirst() : new OrExpr(operands);
        }

        private Expr parseAndExpr() {
            ArrayList<Expr> operands = new ArrayList<>();
            operands.add(parseNotExpr());
            while (peek().type() == TokenType.AND) {
                advance(); // consume AND
                operands.add(parseNotExpr());
            }
            return operands.size() == 1 ? operands.getFirst() : new AndExpr(operands);
        }

        private Expr parseNotExpr() {
            if (peek().type() == TokenType.NOT) {
                advance(); // consume NOT
                return new NotExpr(parseNotExpr());
            }
            return parsePrimary();
        }

        private Expr parsePrimary() {
            Token current = peek();

            // Parenthesized expression
            if (current.type() == TokenType.LPAREN) {
                advance(); // consume (
                Expr inner = parseOrExpr();
                expect(TokenType.RPAREN);
                return inner;
            }

            Operand left;
            if (atCall()) {
                FunctionOperand call = parseCall();
                TokenType following = peek().type();
                if (!isComparator(following) && following != TokenType.IN && following != TokenType.BETWEEN) {
                    return new FunctionCallExpr(call.functionName(), call.args());
                }
                left = call;
            } else {
                left = parseOperand();
            }

            Token next = peek();
            if (next.type() == TokenType.IN) {
                advance(); // consume IN
                expect(TokenType.LPAREN);
                List<Operand> candidates = parseOperandList();
                expect(TokenType.RPAREN);
                return new InExpr(left, candidates);
            }
            if (next.type() == TokenType.BETWEEN) {
                advance(); // consume BETWEEN
                Operand low = parseOperand();
                expect(TokenType.AND); // BETWEEN ... AND ...
                Operand high = parseOperand();
                return new BetweenExpr(left, low, high);
            }
            if (isComparator(next.type())) {
                TokenType op = advance().type();
                Operand right = parseOperand();
                return new CompareExpr(left, op, right);
            }

            throw syntaxError();
        }

        private Operand parseOperand() {
            Token current = peek();

            if (atCall()) {
                return parseCall();
            }

            // Placeholder :value
            if (current.type() == TokenType.VALUE_REF) {
                return new PlaceholderOperand(advance().value());
            }

            // Path: identifier or #name, possibly dotted with nested [n] list indices
            if (current.type() == TokenType.IDENTIFIER || current.type() == TokenType.NAME_REF) {
                ArrayList<String> segments = new ArrayList<>();
                segments.add(advance().value());
                // Consume any immediately-following list indices (no dot needed before [n])
                while (peek().type() == TokenType.LBRACKET) {
                    segments.add(parseListIndex());
                }
                // Consume .name and .name[n] sequences
                while (peek().type() == TokenType.DOT) {
                    advance(); // consume dot
                    Token seg = peek();
                    if (seg.type() == TokenType.IDENTIFIER || seg.type() == TokenType.NAME_REF) {
                        segments.add(advance().value());
                        while (peek().type() == TokenType.LBRACKET) {
                            segments.add(parseListIndex());
                        }
                    } else {
                        throw syntaxError();
                    }
                }
                return new PathOperand(segments);
            }

            throw syntaxError();
        }

        private boolean atCall() {
            return peek().type() == TokenType.IDENTIFIER && tokens.get(pos + 1).type() == TokenType.LPAREN;
        }

        private FunctionOperand parseCall() {
            String name = advance().value();
            expect(TokenType.LPAREN);
            List<Operand> args = parseOperandList();
            expect(TokenType.RPAREN);
            return new FunctionOperand(name, args);
        }

        private String parseListIndex() {
            advance(); // consume [
            String index = expect(TokenType.NUMBER).value();
            expect(TokenType.RBRACKET);
            return "[" + index + "]";
        }

        private List<Operand> parseOperandList() {
            ArrayList<Operand> list = new ArrayList<>();
            list.add(parseOperand());
            while (peek().type() == TokenType.COMMA) {
                advance(); // consume comma
                list.add(parseOperand());
            }
            return list;
        }

        private static boolean isComparator(TokenType type) {
            return type == TokenType.EQ || type == TokenType.NE ||
                   type == TokenType.LT || type == TokenType.LE ||
                   type == TokenType.GT || type == TokenType.GE;
        }
    }

    // DynamoDB quotes the text from the token before the failing one through the token after it.
    static String syntaxErrorDetail(String expression, List<Token> tokens, int pos) {
        Token token = tokens.get(pos);
        int from = pos > 0 ? tokens.get(pos - 1).pos() : 0;
        int to = pos + 1 < tokens.size() ? tokens.get(pos + 1).end() : expression.length();
        String text = token.type() == TokenType.EOF ? "<EOF>" : token.value();
        return "token: \"%s\", near: \"%s\"".formatted(text, expression.substring(from, to));
    }

    // ── Parse helper ──

    static Expr parse(String expression) {
        if (expression == null || expression.isBlank()) return null;
        return parse(expression, tokenize(expression));
    }

    private static Expr parse(String expression, List<Token> tokens) {
        Parser parser = new Parser(expression, tokens);
        Expr expr = parser.parseExpression();
        if (parser.peek().type() != TokenType.EOF) {
            throw parser.syntaxError();
        }
        return expr;
    }

    // ── Structural / semantic validation ──

    /**
     * Validates an expression for the structural and semantic errors that DynamoDB rejects
     * at parse time with a ValidationException, independent of the item being evaluated:
     *   - redundant parentheses, e.g. {@code ((a = b))}
     *   - {@code x = x} or {@code contains(x, x)} where another operand repeats the first attribute
     *   - IN with more than 100 values, or more than 300 operators in all
     *   - {@code begins_with(path, value)} where the value operand is not a string/binary
     *
     * {@code exprType} is the label used in the {@code "Invalid <exprType>: ..."} prefix
     * (e.g. "ConditionExpression", "FilterExpression", "KeyConditionExpression").
     */
    static void validateExpression(String expression, String exprType,
                                   JsonNode exprAttrNames, JsonNode exprAttrValues) {
        validateSyntax(expression, exprType);
        validateSemantics(expression, exprType, exprAttrNames, exprAttrValues, false);
    }

    /**
     * The tokenize/parse/redundant-parentheses half of {@link #validateExpression}, split out so
     * callers can run other checks between this and {@link #validateSemantics}.
     */
    static void validateSyntax(String expression, String exprType) {
        if (expression == null || expression.isEmpty()) {
            return;
        }
        try {
            List<Token> tokens = tokenize(expression);
            checkRedundantParentheses(tokens, exprType);
            parse(expression, tokens);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationException",
                "Invalid " + exprType + ": Syntax error; " + e.getMessage(), 400);
        }
    }

    /**
     * The semantic half of {@link #validateExpression}, which also refuses an undefined #name or
     * :value. DynamoDB checks the conditions in written order, and the names and values of a
     * condition before its other errors.
     */
    static void validateSemantics(String expression, String exprType,
                                   JsonNode exprAttrNames, JsonNode exprAttrValues) {
        validateSemantics(expression, exprType, exprAttrNames, exprAttrValues, true);
    }

    private static void validateSemantics(String expression, String exprType, JsonNode names, JsonNode values,
                                          boolean requireDefined) {
        Expr expr = parse(expression);
        if (expr == null) {
            return;
        }
        validateSemantics(expr, exprType, names, values, requireDefined);
        int operators = operatorCount(expr);
        if (MAX_OPERATORS < operators) {
            throw invalidExpression(exprType,
                    "The expression contains too many operators; operator count: " + operators);
        }
    }

    private static int operatorCount(Expr expr) {
        return switch (expr) {
            case AndExpr and -> operatorCount(and.operands());
            case OrExpr or -> operatorCount(or.operands());
            case NotExpr not -> 1 + operatorCount(not.operand());
            default -> 1 + functionCount(conditionOperands(expr));
        };
    }

    private static int operatorCount(List<Expr> joined) {
        return joined.size() - 1 + joined.stream().mapToInt(ExpressionEvaluator::operatorCount).sum();
    }

    private static int functionCount(List<Operand> operands) {
        int count = 0;
        for (Operand operand : operands) {
            if (operand instanceof FunctionOperand function) {
                count += 1 + functionCount(function.args());
            }
        }
        return count;
    }

    static AwsException undefinedName(String exprType, String name) {
        return new AwsException("ValidationException", "Invalid " + exprType
                + ": An expression attribute name used in the document path is not defined; attribute name: "
                + name, 400);
    }

    static AwsException undefinedValue(String exprType, String value) {
        return new AwsException("ValidationException", "Invalid " + exprType
                + ": An expression attribute value used in expression is not defined; attribute value: "
                + value, 400);
    }

    // A pair of parentheses is redundant when its entire content is itself a single
    // parenthesised group — i.e. "( ( ... ) )". Single wraps "(x)" and full wraps
    // "(a AND b)" are legal; only the doubled form is rejected.
    private static void checkRedundantParentheses(List<Token> tokens, String exprType) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).type() == TokenType.LPAREN
                    && tokens.get(i + 1).type() == TokenType.LPAREN) {
                int innerClose = matchingParen(tokens, i + 1);
                if (innerClose >= 0 && innerClose + 1 < tokens.size()
                        && tokens.get(innerClose + 1).type() == TokenType.RPAREN) {
                    throw new AwsException("ValidationException",
                            "Invalid " + exprType + ": The expression has redundant parentheses;", 400);
                }
            }
        }
    }

    // Index of the RPAREN that matches the LPAREN at openIdx (function-call parens included).
    private static int matchingParen(List<Token> tokens, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < tokens.size(); i++) {
            if (tokens.get(i).type() == TokenType.LPAREN) depth++;
            else if (tokens.get(i).type() == TokenType.RPAREN) {
                if (--depth == 0) return i;
            }
        }
        return -1;
    }

    private static final int MAX_OPERATORS = 300;

    private static final Map<TokenType, String> ORDERING_OPERATORS = Map.of(
            TokenType.LT, "<", TokenType.LE, "<=", TokenType.GT, ">", TokenType.GE, ">=");

    private static void validateSemantics(Expr expr, String exprType, JsonNode names, JsonNode values,
                                          boolean requireDefined) {
        conditionOperands(expr).forEach(operand -> checkOperand(operand, exprType, names, values, requireDefined));
        switch (expr) {
            case AndExpr a -> a.operands().forEach(o -> validateSemantics(o, exprType, names, values, requireDefined));
            case OrExpr o -> o.operands().forEach(x -> validateSemantics(x, exprType, names, values, requireDefined));
            case NotExpr n -> validateSemantics(n.operand(), exprType, names, values, requireDefined);
            case FunctionCallExpr f -> validateFunction(f, exprType, names, values);
            case CompareExpr c -> {
                String operator = ORDERING_OPERATORS.get(c.op());
                if (operator != null) {
                    requireOrderedOperands(operator, exprType, values, c.left(), c.right());
                } else {
                    operator = c.op() == TokenType.EQ ? "=" : "<>";
                }
                requireDistinct(operator, exprType, names, conditionOperands(c));
            }
            case BetweenExpr b -> {
                requireOrderedOperands("BETWEEN", exprType, values, b.value(), b.low(), b.high());
                requireDistinct("BETWEEN", exprType, names, conditionOperands(b));
                validateBetween(b, exprType, values);
            }
            case InExpr in -> {
                if (DynamoDbPartiQLParser.MAX_IN_OPERANDS < in.candidates().size()) {
                    throw invalidExpression(exprType,
                            DynamoDbPartiQLParser.tooManyInOperands(in.candidates().size()));
                }
                requireDistinct("IN", exprType, names, conditionOperands(in));
            }
        }
    }

    private static void requireDistinct(String operator, String exprType, JsonNode names, List<Operand> operands) {
        if (operands.isEmpty() || !(operands.getFirst() instanceof PathOperand first)) {
            return;
        }
        for (Operand operand : operands.subList(1, operands.size())) {
            if (operand instanceof PathOperand path && samePath(first, path, names)) {
                throw invalidExpression(exprType,
                        DynamoDbPartiQLParser.firstOperandRepeated(operator, displayPath(first, names)));
            }
        }
    }

    private static List<Operand> conditionOperands(Expr condition) {
        return switch (condition) {
            case CompareExpr c -> List.of(c.left(), c.right());
            case BetweenExpr b -> List.of(b.value(), b.low(), b.high());
            case InExpr in -> {
                List<Operand> operands = new ArrayList<>();
                operands.add(in.value());
                operands.addAll(in.candidates());
                yield operands;
            }
            case FunctionCallExpr f -> f.args();
            default -> List.of();
        };
    }

    private static void checkOperand(Operand operand, String exprType, JsonNode names, JsonNode values,
                                     boolean requireDefined) {
        if (operand instanceof PathOperand path) {
            path.segments().forEach(segment -> requireListIndexInRange(segment, exprType));
        }
        switch (operand) {
            case PathOperand path when requireDefined -> {
                for (String segment : path.segments()) {
                    if (segment.startsWith("#") && (names == null || !names.has(segment))) {
                        throw undefinedName(exprType, segment);
                    }
                    if (DynamoDbReservedWords.isReserved(segment)) {
                        throw DynamoDbReservedWords.reservedWord(exprType, segment);
                    }
                }
            }
            case PlaceholderOperand placeholder when requireDefined -> {
                if (values == null || !values.has(placeholder.name())) {
                    throw undefinedValue(exprType, placeholder.name());
                }
            }
            case FunctionOperand function -> {
                function.args().forEach(arg -> checkOperand(arg, exprType, names, values, requireDefined));
                requireKnownFunction(function.functionName(), exprType);
                if (!isSearchCondition(exprType)) {
                    if (!"size".equals(function.functionName())) {
                        throw functionNotAllowed(exprType, function.functionName());
                    }
                    validateSizeOperand(function, exprType, values);
                }
            }
            default -> {}
        }
    }

    // A search condition refuses these functions by name, in a later pass.
    private static boolean isSearchCondition(String exprType) {
        return "SearchConditionExpression".equals(exprType);
    }

    private static void requireListIndexInRange(String segment, String exprType) {
        if (isListIndex(segment)
                && new BigInteger(segment.substring(1, segment.length() - 1)).bitLength() >= Integer.SIZE) {
            throw invalidExpression(exprType, "List index is not within the allowable range; index: " + segment);
        }
    }

    private static void validateSizeOperand(FunctionOperand size, String exprType, JsonNode values) {
        requireOperandCount(size.functionName(), size.args(), 1, exprType);
        String type = operandValueType(size.args().getFirst(), values);
        if (type != null && DynamoDbPartiQLParser.TYPES_WITHOUT_SIZE.contains(type)) {
            throw incorrectOperandType(exprType, "size", type);
        }
    }

    private static void requireOperandCount(String function, List<Operand> args, int expected, String exprType) {
        if (args.size() != expected) {
            throw invalidExpression(exprType, DynamoDbPartiQLParser.incorrectOperandCount(function, args.size()));
        }
    }

    private static void requireKnownFunction(String name, String exprType) {
        if (!CONDITION_FUNCTIONS.contains(name)) {
            throw invalidExpression(exprType, DynamoDbPartiQLParser.invalidFunctionName(name));
        }
    }

    private static AwsException functionNotAllowed(String exprType, String function) {
        return invalidExpression(exprType,
                "The function is not allowed to be used this way in an expression; function: " + function);
    }

    private static void requireOrderedOperands(String operator, String exprType, JsonNode values,
                                               Operand... operands) {
        for (Operand operand : operands) {
            String type = operandValueType(operand, values);
            if (type != null && !DynamoDbPartiQLParser.ORDERED_TYPES.contains(type)) {
                throw incorrectOperandType(exprType, operator, type);
            }
        }
    }

    private static AwsException invalidExpression(String exprType, String message) {
        return new AwsException("ValidationException", "Invalid " + exprType + ": " + message, 400);
    }

    private static AwsException incorrectOperandType(String exprType, String operator, String type) {
        return invalidExpression(exprType, DynamoDbPartiQLParser.incorrectOperandType(operator, type));
    }

    // AWS rejects a BETWEEN with bounds of different types or the wrong way round when it parses
    // the expression, rather than letting the condition fail at evaluation time.
    private static void validateBetween(BetweenExpr between, String exprType, JsonNode values) {
        String message = betweenBoundsError(placeholderValue(between.low(), values),
                placeholderValue(between.high(), values), ExpressionEvaluator::displayAttributeValue);
        if (message != null) {
            throw invalidExpression(exprType, message);
        }
    }

    static String betweenBoundsError(JsonNode low, JsonNode high, Function<JsonNode, String> display) {
        if (low == null || high == null) {
            return null;
        }
        try {
            if (!low.propertyNames().iterator().next().equals(high.propertyNames().iterator().next())) {
                return DynamoDbPartiQLParser.betweenTypeMismatch(displayWrapped(low, display),
                        displayWrapped(high, display));
            }
            if (compareAttributeValues(low, high) > 0) {
                return DynamoDbPartiQLParser.betweenReversed(displayWrapped(low, display),
                        displayWrapped(high, display));
            }
        } catch (NumberFormatException ignored) {
            // Another check refuses a number that does not parse.
        }
        return null;
    }

    private static String displayWrapped(JsonNode value, Function<JsonNode, String> display) {
        return "AttributeValue: {" + value.propertyNames().iterator().next() + ":" + display.apply(value) + "}";
    }

    // A binary value that is not valid base64 never reaches a comparison, begins_with or size()
    // on AWS: the request fails to deserialize first, with a 400 SerializationException.
    private static byte[] decodeBinary(JsonNode value) {
        try {
            return Base64.getDecoder().decode(JsonNodes.asText(value.get("B")));
        } catch (IllegalArgumentException e) {
            throw new AwsException("SerializationException",
                    "Unexpected value type in payload", 400);
        }
    }

    private static JsonNode placeholderValue(Operand operand, JsonNode values) {
        if (operand instanceof PlaceholderOperand(String name) && values != null) {
            JsonNode value = values.get(name);
            if (value != null && value.isObject() && value.propertyNames().iterator().hasNext()) {
                return value;
            }
        }
        return null;
    }

    private static String displayAttributeValue(JsonNode value) {
        return JsonNodes.asText(value.get(value.propertyNames().iterator().next()));
    }

    private static void validateFunction(FunctionCallExpr f, String exprType,
                                         JsonNode names, JsonNode values) {
        requireKnownFunction(f.functionName(), exprType);
        String name = f.functionName().toLowerCase();
        boolean searchCondition = isSearchCondition(exprType);
        if (name.equals("size") && !searchCondition) {
            throw functionNotAllowed(exprType, f.functionName());
        }
        if (name.equals("attribute_exists") || name.equals("attribute_not_exists")) {
            requireOperandCount(f.functionName(), f.args(), 1, exprType);
            if (!(f.args().getFirst() instanceof PathOperand)) {
                throw invalidExpression(exprType, DynamoDbPartiQLParser.documentPathRequired(f.functionName()));
            }
        }
        boolean twoOperands = name.equals("begins_with") || name.equals("contains") || name.equals("attribute_type");
        if (twoOperands && !searchCondition) {
            requireOperandCount(f.functionName(), f.args(), 2, exprType);
            if (name.equals("attribute_type")) {
                requireAttributeTypeName(f.args().get(1), exprType, values);
            }
        }
        requireDistinct(f.functionName(), exprType, names, f.args());
        if (name.equals("begins_with") && f.args().size() >= 2) {
            String type = operandValueType(f.args().get(1), values);
            if (type != null && !type.equals("S") && !type.equals("B")) {
                throw incorrectOperandType(exprType, "begins_with", type);
            }
        }
    }

    private static void requireAttributeTypeName(Operand operand, String exprType, JsonNode values) {
        String type = operandValueType(operand, values);
        if (type != null && !type.equals("S")) {
            throw incorrectOperandType(exprType, "attribute_type", type);
        }
        JsonNode value = placeholderValue(operand, values);
        if (value == null) {
            return;
        }
        String typeName = JsonNodes.asText(value.get("S"));
        if (!DynamoDbPartiQLParser.ATTRIBUTE_TYPE_NAMES.contains(typeName)) {
            throw invalidExpression(exprType, DynamoDbPartiQLParser.invalidAttributeTypeName(typeName));
        }
    }

    // The DynamoDB type code (S, N, B, ...) of a value or size() operand, or null
    // when the operand is a document path whose type can only be known at runtime.
    private static String operandValueType(Operand operand, JsonNode values) {
        if (operand instanceof FunctionOperand function && "size".equals(function.functionName())) {
            return "N";
        }
        if (operand instanceof PlaceholderOperand p && values != null) {
            JsonNode v = values.get(p.name());
            if (v != null && v.isObject() && v.propertyNames().iterator().hasNext()) {
                return v.propertyNames().iterator().next();
            }
        }
        return null;
    }

    // Renders a path operand the way DynamoDB does in operand errors, e.g. "[data]" or "[a, b]".
    private static String displayPath(PathOperand path, JsonNode names) {
        return path.segments().stream()
                .map(segment -> isListIndex(segment) ? segment : resolveAttributeName(segment, names))
                .collect(Collectors.joining(", ", "[", "]"));
    }

    // ── Key condition splitting ──

    /**
     * Splits a key condition expression into [pkCondition, skCondition].
     * Finds the top-level AND that is NOT part of a BETWEEN...AND.
     * Returns a 2-element array; the second element is null if there is no SK condition.
     */
    static String[] splitKeyCondition(String expression) {
        if (expression == null || expression.isBlank()) return new String[]{expression, null};

        // Strip a single layer of outer parens when they wrap the entire expression,
        // e.g. "(pk = :pk AND sk = :sk)" → "pk = :pk AND sk = :sk"
        String stripped = expression.strip();
        if (stripped.startsWith("(") && stripped.endsWith(")")) {
            int depth = 0;
            boolean wrapsAll = true;
            for (int i = 0; i < stripped.length() - 1; i++) {
                if (stripped.charAt(i) == '(') depth++;
                else if (stripped.charAt(i) == ')') {
                    depth--;
                    if (depth == 0) { wrapsAll = false; break; }
                }
            }
            if (wrapsAll) {
                expression = stripped.substring(1, stripped.length() - 1).strip();
            }
        }

        List<Token> tokens = tokenize(expression.trim());
        // Find the top-level AND that separates PK from SK.
        // We need to skip AND tokens that are part of BETWEEN...AND.
        // Strategy: walk through tokens tracking parenthesis depth and BETWEEN state.

        int depth = 0;
        boolean inBetween = false;

        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            switch (t.type()) {
                case LPAREN -> depth++;
                case RPAREN -> depth--;
                case BETWEEN -> { if (depth == 0) inBetween = true; }
                case AND -> {
                    if (depth == 0) {
                        if (inBetween) {
                            // This AND belongs to BETWEEN...AND — skip it
                            inBetween = false;
                        } else {
                            // This is the top-level AND separating PK from SK
                            int splitCharPos = t.pos();
                            // Find end of AND keyword in source
                            String trimmed = expression.trim();
                            String pk = trimmed.substring(0, splitCharPos).trim();
                            // The AND keyword is at splitCharPos, length varies (could be "AND" = 3 chars)
                            // But we need to find the actual end in the original string.
                            // Token value is the literal text, and pos is position in original.
                            int andEnd = splitCharPos + t.value().length();
                            String sk = trimmed.substring(andEnd).trim();
                            return new String[]{pk, sk};
                        }
                    }
                }
                default -> {}
            }
        }

        // No top-level AND found — expression is PK-only
        return new String[]{expression.trim(), null};
    }

    // ── Evaluator ──

    /**
     * Evaluates a parsed expression against a DynamoDB item.
     *
     * @param expr           the parsed expression (may be null for "no filter")
     * @param item           the DynamoDB item (JsonNode map of attribute names to typed values)
     * @param exprAttrNames  expression attribute names mapping (#name -> actual name), may be null
     * @param exprAttrValues expression attribute values mapping (:val -> DynamoDB typed value), may be null
     * @return true if the item matches the expression
     */
    static boolean evaluate(Expr expr, JsonNode item, JsonNode exprAttrNames, JsonNode exprAttrValues) {
        if (expr == null) return true;

        return switch (expr) {
            case AndExpr and -> {
                for (Expr op : and.operands()) {
                    if (!evaluate(op, item, exprAttrNames, exprAttrValues)) yield false;
                }
                yield true;
            }
            case OrExpr or -> {
                for (Expr op : or.operands()) {
                    if (evaluate(op, item, exprAttrNames, exprAttrValues)) yield true;
                }
                yield false;
            }
            case NotExpr not -> !evaluate(not.operand(), item, exprAttrNames, exprAttrValues);

            case CompareExpr cmp -> evaluateComparison(cmp, item, exprAttrNames, exprAttrValues);
            case BetweenExpr bet -> evaluateBetween(bet, item, exprAttrNames, exprAttrValues);
            case InExpr in -> evaluateIn(in, item, exprAttrNames, exprAttrValues);
            case FunctionCallExpr func -> evaluateFunction(func, item, exprAttrNames, exprAttrValues);
        };
    }

    /**
     * Convenience: parse and evaluate in one call.
     */
    static boolean matches(String expression, JsonNode item, JsonNode exprAttrNames, JsonNode exprAttrValues) {
        return evaluate(parse(expression), item, exprAttrNames, exprAttrValues);
    }

    static boolean startsWith(byte[] bytes, byte[] prefix) {
        return prefix.length <= bytes.length && Arrays.equals(bytes, 0, prefix.length, prefix, 0, prefix.length);
    }

    // ── Comparison evaluation ──

    private static boolean evaluateComparison(CompareExpr cmp, JsonNode item,
                                               JsonNode exprAttrNames, JsonNode exprAttrValues) {
        // For EQ/NE, resolve full attribute values to support set comparison
        if (cmp.op() == TokenType.EQ || cmp.op() == TokenType.NE) {
            JsonNode leftNode = resolveAttributeValue(cmp.left(), item, exprAttrNames, exprAttrValues);
            JsonNode rightNode = resolveAttributeValue(cmp.right(), item, exprAttrNames, exprAttrValues);
            if (leftNode == null && cmp.op() == TokenType.NE) return true;
            if (rightNode == null && cmp.op() == TokenType.NE) return true;
            if (leftNode == null || rightNode == null) return false;
            boolean equal = attributeValuesEqual(leftNode, rightNode);
            return cmp.op() == TokenType.EQ ? equal : !equal;
        }

        JsonNode leftNode = resolveAttributeValue(cmp.left(), item, exprAttrNames, exprAttrValues);
        JsonNode rightNode = resolveAttributeValue(cmp.right(), item, exprAttrNames, exprAttrValues);
        if (leftNode == null || rightNode == null || !areOrdered(leftNode, rightNode)) return false;
        int cmpResult = compareAttributeValues(leftNode, rightNode);
        return switch (cmp.op()) {
            case LT -> cmpResult < 0;
            case LE -> cmpResult <= 0;
            case GT -> cmpResult > 0;
            case GE -> cmpResult >= 0;
            default -> false;
        };
    }

    private static boolean evaluateBetween(BetweenExpr bet, JsonNode item,
                                            JsonNode exprAttrNames, JsonNode exprAttrValues) {
        JsonNode val = resolveAttributeValue(bet.value(), item, exprAttrNames, exprAttrValues);
        JsonNode low = resolveAttributeValue(bet.low(), item, exprAttrNames, exprAttrValues);
        JsonNode high = resolveAttributeValue(bet.high(), item, exprAttrNames, exprAttrValues);
        if (val == null || low == null || high == null || !areOrdered(val, low) || !areOrdered(val, high)) return false;
        return compareAttributeValues(val, low) >= 0 && compareAttributeValues(val, high) <= 0;
    }

    static boolean areOrdered(JsonNode left, JsonNode right) {
        return (left.has("S") && right.has("S")) || (left.has("N") && right.has("N"))
                || (left.has("B") && right.has("B"));
    }

    private static boolean evaluateIn(InExpr in, JsonNode item,
                                       JsonNode exprAttrNames, JsonNode exprAttrValues) {
        // For IN, we use type-aware equality via the raw attribute value nodes
        JsonNode leftAttrValue = resolveAttributeValue(in.value(), item, exprAttrNames, exprAttrValues);
        if (leftAttrValue == null) return false;

        for (Operand candidate : in.candidates()) {
            JsonNode candidateValue = resolveAttributeValue(candidate, item, exprAttrNames, exprAttrValues);
            if (candidateValue != null && attributeValuesEqual(leftAttrValue, candidateValue)) {
                return true;
            }
        }
        return false;
    }

    private static boolean evaluateFunction(FunctionCallExpr func, JsonNode item,
                                             JsonNode exprAttrNames, JsonNode exprAttrValues) {
        String funcLower = func.functionName().toLowerCase();
        return switch (funcLower) {
            case "attribute_exists" -> {
                if (func.args().isEmpty()) yield false;
                yield resolveAttributeValue(func.args().getFirst(), item, exprAttrNames, exprAttrValues) != null;
            }
            case "attribute_not_exists" -> {
                if (func.args().isEmpty()) yield false;
                yield resolveAttributeValue(func.args().getFirst(), item, exprAttrNames, exprAttrValues) == null;
            }
            case "begins_with" -> {
                if (func.args().size() < 2) yield false;
                JsonNode attrNode = resolveAttributeValue(func.args().get(0), item, exprAttrNames, exprAttrValues);
                JsonNode prefixNode = resolveAttributeValue(func.args().get(1), item, exprAttrNames, exprAttrValues);
                if (attrNode == null || prefixNode == null) yield false;
                if (attrNode.has("B") && prefixNode.has("B")) {
                    yield startsWith(decodeBinary(attrNode), decodeBinary(prefixNode));
                }
                yield attrNode.has("S") && prefixNode.has("S")
                        && JsonNodes.asText(attrNode.get("S")).startsWith(JsonNodes.asText(prefixNode.get("S")));
            }
            case "contains" -> {
                if (func.args().size() < 2) yield false;
                yield evaluateContains(func.args().get(0), func.args().get(1),
                        item, exprAttrNames, exprAttrValues);
            }
            case "attribute_type" -> {
                if (func.args().size() < 2) yield false;
                JsonNode attrVal = resolveAttributeValue(func.args().get(0), item, exprAttrNames, exprAttrValues);
                JsonNode typeNode = resolveAttributeValue(func.args().get(1), item, exprAttrNames, exprAttrValues);
                if (attrVal == null || typeNode == null) yield false;
                String typeCode = typeNode.has("S") ? JsonNodes.asText(typeNode.get("S")) : JsonNodes.asText(typeNode);
                yield attrVal.has(typeCode);
            }
            default -> false;
        };
    }

    private static boolean evaluateContains(Operand pathOperand, Operand searchOperand,
                                             JsonNode item, JsonNode exprAttrNames, JsonNode exprAttrValues) {
        JsonNode attrNode = resolveAttributeValue(pathOperand, item, exprAttrNames, exprAttrValues);
        if (attrNode == null) return false;

        JsonNode searchAttrValue = resolveAttributeValue(searchOperand, item, exprAttrNames, exprAttrValues);
        if (searchAttrValue == null) return false;
        return contains(attrNode, searchAttrValue);
    }

    // Shared with the legacy CONTAINS and NOT_CONTAINS operators.
    static boolean contains(JsonNode attrNode, JsonNode searchAttrValue) {
        // List membership
        if (attrNode.has("L")) {
            for (JsonNode element : attrNode.get("L")) {
                if (attributeValuesEqual(element, searchAttrValue)) return true;
            }
            return false;
        }
        // String set
        if (attrNode.has("SS")) {
            if (!searchAttrValue.has("S")) return false;
            String target = JsonNodes.asText(searchAttrValue.get("S"));
            for (JsonNode element : attrNode.get("SS")) {
                if (target.equals(JsonNodes.asText(element))) return true;
            }
            return false;
        }
        // Number set
        if (attrNode.has("NS")) {
            if (!searchAttrValue.has("N")) return false;
            try {
                BigDecimal target = new BigDecimal(JsonNodes.asText(searchAttrValue.get("N")));
                for (JsonNode element : attrNode.get("NS")) {
                    if (target.compareTo(new BigDecimal(JsonNodes.asText(element))) == 0) return true;
                }
            } catch (NumberFormatException ignored) {}
            return false;
        }
        // Binary set
        if (attrNode.has("BS")) {
            if (!searchAttrValue.has("B")) return false;
            String target = JsonNodes.asText(searchAttrValue.get("B"));
            for (JsonNode element : attrNode.get("BS")) {
                if (target.equals(JsonNodes.asText(element))) return true;
            }
            return false;
        }
        if (attrNode.has("B") && searchAttrValue.has("B")) {
            return containsBytes(decodeBinary(attrNode), decodeBinary(searchAttrValue));
        }
        // String contains (substring)
        if (attrNode.has("S") && searchAttrValue.has("S")) {
            return JsonNodes.asText(attrNode.get("S")).contains(JsonNodes.asText(searchAttrValue.get("S")));
        }
        return false;
    }

    // Knuth-Morris-Pratt: both values come from the request or the item, so the search must stay linear.
    private static boolean containsBytes(byte[] bytes, byte[] part) {
        if (part.length == 0) {
            return true;
        }
        int[] fallback = new int[part.length];
        for (int i = 1, matched = 0; i < part.length; i++) {
            while (matched > 0 && part[i] != part[matched]) {
                matched = fallback[matched - 1];
            }
            if (part[i] == part[matched]) {
                matched++;
            }
            fallback[i] = matched;
        }
        for (int i = 0, matched = 0; i < bytes.length; i++) {
            while (matched > 0 && bytes[i] != part[matched]) {
                matched = fallback[matched - 1];
            }
            if (bytes[i] == part[matched] && ++matched == part.length) {
                return true;
            }
        }
        return false;
    }

    // ── Operand resolution ──

    /**
     * Resolves an operand to its raw DynamoDB attribute value node.
     */
    private static JsonNode resolveAttributeValue(Operand operand, JsonNode item,
                                                    JsonNode exprAttrNames, JsonNode exprAttrValues) {
        return switch (operand) {
            case PlaceholderOperand p -> exprAttrValues != null ? exprAttrValues.get(p.name()) : null;
            case PathOperand path -> resolvePath(path, item, exprAttrNames);
            case FunctionOperand func -> {
                if ("size".equalsIgnoreCase(func.functionName()) && !func.args().isEmpty()) {
                    JsonNode attrNode = resolveAttributeValue(func.args().getFirst(), item, exprAttrNames, exprAttrValues);
                    Integer size = attrNode == null ? null : computeSize(attrNode);
                    if (size != null) {
                        ObjectNode numNode = JsonNodeFactory.instance.objectNode();
                        numNode.put("N", String.valueOf(size));
                        yield numNode;
                    }
                }
                yield null;
            }
        };
    }

    // ── Attribute path resolution ──

    private static JsonNode resolvePath(PathOperand path, JsonNode item, JsonNode exprAttrNames) {
        JsonNode current = null;
        for (int i = 0; i < path.segments().size(); i++) {
            String segment = path.segments().get(i);
            boolean index = isListIndex(segment);
            JsonNode parent = i == 0 ? item : current.get(index ? "L" : "M");
            if (parent == null) {
                return null;
            }
            current = index
                    ? parent.get(Integer.parseInt(segment.substring(1, segment.length() - 1)))
                    : parent.get(resolveAttributeName(segment, exprAttrNames));
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private static boolean samePath(PathOperand a, PathOperand b, JsonNode exprAttrNames) {
        return a.segments().size() == b.segments().size()
                && IntStream.range(0, a.segments().size()).allMatch(i -> {
                    String left = a.segments().get(i);
                    String right = b.segments().get(i);
                    return isListIndex(left) == isListIndex(right)
                            && resolveAttributeName(left, exprAttrNames).equals(resolveAttributeName(right, exprAttrNames));
                });
    }

    private static boolean isListIndex(String segment) {
        return segment.startsWith("[");
    }

    // ── Helpers (self-contained, replicated from DynamoDbService) ──

    static String resolveAttributeName(String nameOrPlaceholder, JsonNode exprAttrNames) {
        if (nameOrPlaceholder.startsWith("#") && exprAttrNames != null) {
            JsonNode resolved = exprAttrNames.get(nameOrPlaceholder);
            if (resolved != null) {
                return JsonNodes.asText(resolved);
            }
        }
        return nameOrPlaceholder;
    }

    private static String extractScalarValue(JsonNode attrValue) {
        if (attrValue == null) return null;
        if (attrValue.has("S")) return JsonNodes.asText(attrValue.get("S"));
        if (attrValue.has("N")) return JsonNodes.asText(attrValue.get("N"));
        if (attrValue.has("B")) return JsonNodes.asText(attrValue.get("B"));
        if (attrValue.has("BOOL")) return JsonNodes.asText(attrValue.get("BOOL"));
        return JsonNodes.asText(attrValue);
    }

    static boolean attributeValuesEqual(JsonNode a, JsonNode b) {
        if (a == null || b == null) return a == b;
        for (String type : new String[]{"S", "B", "BOOL", "NULL"}) {
            if (a.has(type) && b.has(type)) {
                // A NULL flag can be written as a string in any case, and it is always true.
                return "NULL".equals(type) || JsonNodes.asText(a.get(type)).equals(JsonNodes.asText(b.get(type)));
            }
            if (a.has(type) || b.has(type)) return false;
        }
        if (a.has("N") && b.has("N")) {
            try {
                return new BigDecimal(JsonNodes.asText(a.get("N")))
                        .compareTo(new BigDecimal(JsonNodes.asText(b.get("N")))) == 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if (a.has("N") || b.has("N")) return false;
        if (a.has("M") && b.has("M")) {
            JsonNode aMap = a.get("M");
            JsonNode bMap = b.get("M");
            if (aMap.size() != bMap.size()) return false;
            Iterator<Map.Entry<String, JsonNode>> fields = aMap.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (!bMap.has(entry.getKey())) return false;
                if (!attributeValuesEqual(entry.getValue(), bMap.get(entry.getKey()))) return false;
            }
            return true;
        }
        if (a.has("L") && b.has("L")) {
            JsonNode aList = a.get("L");
            JsonNode bList = b.get("L");
            if (aList.size() != bList.size()) return false;
            for (int i = 0; i < aList.size(); i++) {
                if (!attributeValuesEqual(aList.get(i), bList.get(i))) return false;
            }
            return true;
        }
        // Set types: SS, NS, BS — order-independent comparison
        if (a.has("SS") && b.has("SS")) {
            JsonNode aArr = a.get("SS"), bArr = b.get("SS");
            if (aArr.size() != bArr.size()) return false;
            HashSet<String> aSet = new HashSet<>();
            aArr.forEach(e -> aSet.add(JsonNodes.asText(e)));
            for (JsonNode e : bArr) { if (!aSet.contains(JsonNodes.asText(e))) return false; }
            return true;
        }
        if (a.has("SS") || b.has("SS")) return false;
        if (a.has("BS") && b.has("BS")) {
            JsonNode aArr = a.get("BS"), bArr = b.get("BS");
            if (aArr.size() != bArr.size()) return false;
            HashSet<String> aSet = new HashSet<>();
            aArr.forEach(e -> aSet.add(JsonNodes.asText(e)));
            for (JsonNode e : bArr) { if (!aSet.contains(JsonNodes.asText(e))) return false; }
            return true;
        }
        if (a.has("BS") || b.has("BS")) return false;
        if (a.has("NS") && b.has("NS")) {
            JsonNode aArr = a.get("NS"), bArr = b.get("NS");
            if (aArr.size() != bArr.size()) return false;
            // TreeSet membership goes through compareTo, so 1 and 1.0 are the same member.
            // BigDecimal.equals() is scale-sensitive and would treat them as different.
            TreeSet<BigDecimal> aSet = new TreeSet<>();
            try {
                aArr.forEach(e -> aSet.add(new BigDecimal(JsonNodes.asText(e))));
                for (JsonNode e : bArr) { if (!aSet.contains(new BigDecimal(JsonNodes.asText(e)))) return false; }
            } catch (NumberFormatException ex) { return false; }
            return true;
        }
        if (a.has("NS") || b.has("NS")) return false;
        return false;
    }

    private static int compareValues(String a, String b) {
        try {
            return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    static int compareAttributeValues(JsonNode a, JsonNode b) {
        if (a.has("N") && b.has("N")) {
            try {
                return new BigDecimal(JsonNodes.asText(a.get("N")))
                        .compareTo(new BigDecimal(JsonNodes.asText(b.get("N"))));
            } catch (NumberFormatException e) {
                return JsonNodes.asText(a.get("N")).compareTo(JsonNodes.asText(b.get("N")));
            }
        }
        if (a.has("B") && b.has("B")) {
            byte[] aBytes = decodeBinary(a);
            byte[] bBytes = decodeBinary(b);
            int minLen = Math.min(aBytes.length, bBytes.length);
            for (int i = 0; i < minLen; i++) {
                int diff = (aBytes[i] & 0xFF) - (bBytes[i] & 0xFF);
                if (diff != 0) return diff;
            }
            return Integer.compare(aBytes.length, bBytes.length);
        }
        // DynamoDB orders strings by their UTF-8 bytes, which differs from Java's UTF-16 order above U+FFFF.
        if (a.has("S") && b.has("S")) {
            return Arrays.compareUnsigned(JsonNodes.asText(a.get("S")).getBytes(StandardCharsets.UTF_8),
                    JsonNodes.asText(b.get("S")).getBytes(StandardCharsets.UTF_8));
        }
        String aStr = a.has("S") ? JsonNodes.asText(a.get("S")) : extractScalarValue(a);
        String bStr = b.has("S") ? JsonNodes.asText(b.get("S")) : extractScalarValue(b);
        if (aStr == null) aStr = "";
        if (bStr == null) bStr = "";
        return aStr.compareTo(bStr);
    }

    private static Integer computeSize(JsonNode attrNode) {
        if (attrNode.has("S")) return JsonNodes.asText(attrNode.get("S")).length();
        if (attrNode.has("B")) return decodeBinary(attrNode).length;
        if (attrNode.has("L")) return attrNode.get("L").size();
        if (attrNode.has("M")) return attrNode.get("M").size();
        if (attrNode.has("SS")) return attrNode.get("SS").size();
        if (attrNode.has("NS")) return attrNode.get("NS").size();
        if (attrNode.has("BS")) return attrNode.get("BS").size();
        return null;
    }
}
