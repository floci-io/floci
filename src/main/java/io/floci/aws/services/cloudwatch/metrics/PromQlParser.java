package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Aggregate;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.At;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Binary;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Call;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Matching;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.MatrixSelector;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.NumberLiteral;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Paren;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.StringLiteral;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Subquery;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Type;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Unary;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.VectorSelector;
import io.floci.aws.services.cloudwatch.metrics.PromQlSelector.Matcher;
import io.floci.aws.services.cloudwatch.metrics.PromQlSelector.Op;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudwatch.metrics.PromQlParameters.quote;

/**
 * A PromQL parser following Prometheus 3.0's grammar and checks ({@code promql/parser}): literals, series selectors
 * with UTF-8 names in quotes, range selectors and subqueries, the {@code offset} and {@code @} modifiers, unary and
 * binary operators with vector matching, aggregations and function calls. A malformed query is refused as
 * {@code bad_data}, its message giving the line and column as Prometheus's do ({@code 1:5: parse error: ...}).
 */
final class PromQlParser {

    private static final Set<String> AGGREGATIONS = Set.of("sum", "avg", "count", "min", "max", "group", "stddev",
            "stdvar", "topk", "bottomk", "count_values", "quantile");
    /**
     * The keywords Prometheus's lexer reads that its grammar's {@code metric_identifier} does not take, so they are
     * never a metric's name; the other keywords and the aggregations' are.
     */
    private static final Set<String> NOT_METRIC_NAMES = Set.of("bool", "on", "ignoring", "group_left", "group_right");
    private static final Set<String> PARAMETERIZED = Set.of("topk", "bottomk", "count_values", "quantile");
    private static final Set<String> COMPARISONS = Set.of("==", "!=", "<=", "<", ">=", ">");
    private static final Set<String> SET_OPERATORS = Set.of("and", "or", "unless");
    private static final Map<String, Integer> PRECEDENCE = Map.ofEntries(
            Map.entry("or", 1), Map.entry("and", 2), Map.entry("unless", 2),
            Map.entry("==", 3), Map.entry("!=", 3), Map.entry("<=", 3), Map.entry("<", 3), Map.entry(">=", 3),
            Map.entry(">", 3), Map.entry("+", 4), Map.entry("-", 4), Map.entry("*", 5), Map.entry("/", 5),
            Map.entry("%", 5), Map.entry("atan2", 5), Map.entry("^", 6));
    private static final List<String> SYMBOL_OPERATORS = List.of("==", "!=", "<=", ">=", "<", ">", "+", "-", "*",
            "/", "%", "^");
    private static final int UNARY_PRECEDENCE = 5;
    private static final String[] UNITS = {"y", "w", "d", "h", "m", "s", "ms"};
    private static final long[] UNIT_MILLIS = {365L * 86_400_000, 7L * 86_400_000, 86_400_000, 3_600_000, 60_000,
            1000, 1};

    /**
     * How deep expressions may nest, which keeps the parser's and the engine's recursion well within a request thread's
     * stack: each level takes several frames of each.
     */
    static final int MAX_DEPTH = 256;

    private final String text;
    private int position;
    private int depth;

    private final PromQlRegex.Budget regexes;
    /** Where each expression starts in the text, which an annotation about it names. */
    private final Map<PromQlExpr, Integer> starts = new IdentityHashMap<>();

    /** A query parsed, with the text it was parsed from and where each of its expressions starts. */
    record Parsed(PromQlExpr expr, String text, Map<PromQlExpr, Integer> starts) {

        PromQlAnnotations annotations() {
            return new PromQlAnnotations(text, starts);
        }
    }

    private PromQlParser(String text, PromQlRegex.Budget regexes) {
        this.text = text;
        this.regexes = regexes;
    }

    /** A query: any expression, every series selector of which selects a metric by name. */
    static PromQlExpr parse(String text) {
        return parse(text, new PromQlRegex.Budget());
    }

    /** A query, its selectors' regular expressions compiled within the request's {@code regexes}. */
    static PromQlExpr parse(String text, PromQlRegex.Budget regexes) {
        return parsed(text, regexes).expr();
    }

    /** A query and where each of its expressions starts. */
    static Parsed parsed(String text, PromQlRegex.Budget regexes) {
        PromQlParser parser = new PromQlParser(text, regexes);
        PromQlExpr expr = parser.expression(0);
        parser.skipSpace();
        if (!parser.atEnd()) {
            throw parser.error("unexpected " + parser.describeNext());
        }
        return new Parsed(expr, text, parser.starts);
    }

    /** {@code expr}, recorded as starting at {@code start} unless a place is recorded for it already. */
    private PromQlExpr started(int start, PromQlExpr expr) {
        starts.putIfAbsent(expr, start);
        return expr;
    }

    /** A series selector alone, as {@code match[]} gives one. */
    static PromQlSelector selector(String text) {
        return selector(text, new PromQlRegex.Budget());
    }

    /** A series selector alone, its regular expressions compiled within the request's {@code regexes}. */
    static PromQlSelector selector(String text, PromQlRegex.Budget regexes) {
        PromQlParser parser = new PromQlParser(text, regexes);
        parser.skipSpace();
        String name = null;
        if (!parser.atEnd() && isMetricNameStart(parser.peek())) {
            int start = parser.position;
            name = parser.identifier(true);
            parser.refuseKeyword(name, start);
            parser.skipSpace();
        }
        boolean braces = !parser.atEnd() && parser.peek() == '{';
        if (name == null && !braces) {
            throw parser.error(parser.atEnd() ? "unexpected end of input" : "unexpected " + parser.describeNext());
        }
        PromQlSelector selector = parser.selectorBody(name);
        parser.skipSpace();
        if (!parser.atEnd()) {
            throw parser.error("unexpected character: " + quote(String.valueOf(parser.peek())));
        }
        return selector;
    }

    // ---------------------------------------------------------------------------------------------- expressions

    private PromQlExpr expression(int minPrecedence) {
        if (++depth > MAX_DEPTH) {
            throw error("the expression is nested more than " + MAX_DEPTH + " levels deep");
        }
        try {
            return binaryExpression(minPrecedence);
        } finally {
            depth--;
        }
    }

    /**
     * Operators chained left to right, {@code 1 + 1 + 1}, each of which deepens the tree the parser builds without the
     * parser recursing, so each counts toward the nesting {@link #MAX_DEPTH} allows, as an operand in parentheses does.
     */
    private PromQlExpr binaryExpression(int minPrecedence) {
        int chained = 0;
        try {
            skipSpace();
            int lhsStart = position;
            PromQlExpr lhs = unary();
            while (true) {
                skipSpace();
                int start = position;
                String op = binaryOperator();
                if (op == null) {
                    return lhs;
                }
                int precedence = PRECEDENCE.get(op);
                if (precedence < minPrecedence) {
                    position = start;
                    return lhs;
                }
                chained++;
                if (++depth > MAX_DEPTH) {
                    throw errorAt(start, "the expression is nested more than " + MAX_DEPTH + " levels deep");
                }
                lhs = started(lhsStart, operation(op, lhs, precedence, start));
            }
        } finally {
            depth -= chained;
        }
    }

    private PromQlExpr operation(String op, PromQlExpr lhs, int precedence, int start) {
        boolean returnBool = false;
        skipSpace();
        if (keyword("bool")) {
            if (!COMPARISONS.contains(op)) {
                throw error("bool modifier can only be used on comparisons");
            }
            returnBool = true;
        }
        Matching matching = matching();
        // ^ is right-associative, every other operator left-associative.
        PromQlExpr rhs = expression("^".equals(op) ? precedence : precedence + 1);
        return binary(op, lhs, rhs, returnBool, matching, start);
    }

    private PromQlExpr unary() {
        skipSpace();
        int unaryStart = position;
        if (!atEnd() && (peek() == '-' || peek() == '+')) {
            boolean negate = peek() == '-';
            int start = position;
            position++;
            PromQlExpr operand = expression(UNARY_PRECEDENCE + 1);
            if (operand.type() != Type.SCALAR && operand.type() != Type.INSTANT_VECTOR) {
                position = start;
                throw error("unary expression only allowed on expressions of type scalar or instant vector, got "
                        + operand.type().text());
            }
            if (operand instanceof NumberLiteral number) {
                return started(unaryStart, new NumberLiteral(negate ? -number.value() : number.value()));
            }
            return started(unaryStart, new Unary(negate, operand));
        }
        return started(unaryStart, postfix(primary()));
    }

    private PromQlExpr primary() {
        skipSpace();
        if (atEnd()) {
            throw error("unexpected end of input");
        }
        char c = peek();
        if (c == '(') {
            position++;
            PromQlExpr inner = expression(0);
            expect(')');
            return new Paren(inner);
        }
        if (c == '{') {
            return new VectorSelector(selectorBody(null), 0, null);
        }
        if (isQuote(c)) {
            String literal = string();
            checkLength("string literal", literal);
            return new StringLiteral(literal);
        }
        if (Character.isDigit(c) || (c == '.' && position + 1 < text.length()
                && Character.isDigit(text.charAt(position + 1)))) {
            return new NumberLiteral(number());
        }
        if (isMetricNameStart(c)) {
            int start = position;
            String name = identifier(true);
            refuseKeyword(name, start);
            String lower = name.toLowerCase(Locale.ROOT);
            if ("inf".equals(lower) || "nan".equals(lower)) {
                return new NumberLiteral("inf".equals(lower) ? Double.POSITIVE_INFINITY : Double.NaN);
            }
            skipSpace();
            // An aggregation's keyword is a metric name too, unless its arguments or grouping follow.
            if (AGGREGATIONS.contains(lower) && (!atEnd() && peek() == '(' || ahead("by") || ahead("without"))) {
                return aggregation(lower);
            }
            if (!atEnd() && peek() == '(') {
                return call(name, start);
            }
            return new VectorSelector(selectorBody(name), 0, null);
        }
        throw error("unexpected " + describeNext());
    }

    /** Range selectors, subqueries and the {@code offset} and {@code @} modifiers after an expression. */
    private PromQlExpr postfix(PromQlExpr expr) {
        PromQlExpr result = expr;
        while (true) {
            skipSpace();
            if (atEnd()) {
                return result;
            }
            int start = position;
            if (peek() == '[') {
                result = bracket(result);
            } else if (keyword("offset")) {
                result = offset(result, start);
            } else if (peek() == '@') {
                position++;
                result = at(result, start);
            } else {
                return result;
            }
        }
    }

    private PromQlExpr bracket(PromQlExpr expr) {
        int start = position;
        position++;
        long range = durationMillis("range");
        skipSpace();
        if (!atEnd() && peek() == ':') {
            position++;
            skipSpace();
            long step = !atEnd() && peek() == ']' ? 0 : durationMillis("step");
            expect(']');
            if (expr.type() != Type.INSTANT_VECTOR) {
                position = start;
                throw error("subquery is only allowed on instant vector, got " + expr.type().text());
            }
            return new Subquery(expr, range, step, 0, null);
        }
        expect(']');
        if (!(expr instanceof VectorSelector vector)) {
            position = start;
            throw error("ranges only allowed for vector selectors");
        }
        if (vector.offsetMillis() != 0) {
            position = start;
            throw error("no offset modifiers allowed before range");
        }
        if (vector.at() != null) {
            position = start;
            throw error("no @ modifiers allowed before range");
        }
        return new MatrixSelector(vector, range);
    }

    private PromQlExpr offset(PromQlExpr expr, int start) {
        skipSpace();
        boolean negative = false;
        if (!atEnd() && (peek() == '-' || peek() == '+')) {
            negative = peek() == '-';
            position++;
        }
        long millis = (negative ? -1 : 1) * durationValue();
        return switch (expr) {
            case VectorSelector vector when vector.offsetMillis() == 0 ->
                    new VectorSelector(vector.selector(), millis, vector.at());
            case MatrixSelector matrix when matrix.vector().offsetMillis() == 0 -> new MatrixSelector(
                    new VectorSelector(matrix.vector().selector(), millis, matrix.vector().at()), matrix.rangeMillis());
            case Subquery subquery when subquery.offsetMillis() == 0 -> new Subquery(subquery.expr(),
                    subquery.rangeMillis(), subquery.stepMillis(), millis, subquery.at());
            case VectorSelector ignored -> throw errorAt(start, "offset may not be set multiple times");
            case MatrixSelector ignored -> throw errorAt(start, "offset may not be set multiple times");
            case Subquery ignored -> throw errorAt(start, "offset may not be set multiple times");
            default -> throw errorAt(start, "offset modifier must be preceded by an instant vector selector or range "
                    + "vector selector or a subquery");
        };
    }

    private PromQlExpr at(PromQlExpr expr, int start) {
        skipSpace();
        At at;
        if (keyword("start")) {
            parens();
            at = new At(null, true, false);
        } else if (keyword("end")) {
            parens();
            at = new At(null, false, true);
        } else {
            boolean negative = false;
            if (!atEnd() && (peek() == '-' || peek() == '+')) {
                negative = peek() == '-';
                position++;
            }
            double seconds = (negative ? -1 : 1) * number();
            if (!Double.isFinite(seconds) || Math.abs(seconds) >= Long.MAX_VALUE / 1000.0) {
                throw errorAt(start, "timestamp out of bounds for @ modifier: " + seconds);
            }
            at = new At(Math.round(seconds * 1000), false, false);
        }
        return switch (expr) {
            case VectorSelector vector when vector.at() == null ->
                    new VectorSelector(vector.selector(), vector.offsetMillis(), at);
            case MatrixSelector matrix when matrix.vector().at() == null -> new MatrixSelector(
                    new VectorSelector(matrix.vector().selector(), matrix.vector().offsetMillis(), at),
                    matrix.rangeMillis());
            case Subquery subquery when subquery.at() == null -> new Subquery(subquery.expr(), subquery.rangeMillis(),
                    subquery.stepMillis(), subquery.offsetMillis(), at);
            case VectorSelector ignored -> throw errorAt(start, "@ <timestamp> may not be set multiple times");
            case MatrixSelector ignored -> throw errorAt(start, "@ <timestamp> may not be set multiple times");
            case Subquery ignored -> throw errorAt(start, "@ <timestamp> may not be set multiple times");
            default -> throw errorAt(start, "@ modifier must be preceded by an instant vector selector or range vector "
                    + "selector or a subquery");
        };
    }

    private void parens() {
        skipSpace();
        expect('(');
        expect(')');
    }

    private PromQlExpr aggregation(String op) {
        List<String> grouping = List.of();
        boolean without = false;
        boolean grouped = false;
        if (keyword("by")) {
            grouping = labelList();
            grouped = true;
        } else if (keyword("without")) {
            without = true;
            grouping = labelList();
            grouped = true;
        }
        skipSpace();
        expect('(');
        PromQlExpr param = null;
        if (PARAMETERIZED.contains(op)) {
            param = unwrap(expression(0));
            skipSpace();
            expect(',');
        }
        PromQlExpr expr = expression(0);
        skipSpace();
        expect(')');
        skipSpace();
        if (!grouped && keyword("by")) {
            grouping = labelList();
        } else if (!grouped && keyword("without")) {
            without = true;
            grouping = labelList();
        }
        if (expr.type() != Type.INSTANT_VECTOR) {
            throw error("expected type instant vector in aggregation expression, got " + expr.type().text());
        }
        if (param != null) {
            Type expected = "count_values".equals(op) ? Type.STRING : Type.SCALAR;
            if (param.type() != expected) {
                throw error("expected type " + expected.text() + " in aggregation parameter, got "
                        + param.type().text());
            }
        }
        return new Aggregate(op, expr, param, grouping, without);
    }

    private PromQlExpr call(String name, int start) {
        PromQlFunctions.Function function = PromQlFunctions.named(name)
                .orElseThrow(() -> errorAt(start, "unknown function with name " + quote(name)));
        expect('(');
        List<PromQlExpr> args = new ArrayList<>();
        skipSpace();
        if (!atEnd() && peek() == ')') {
            position++;
        } else {
            while (true) {
                args.add(unwrap(expression(0)));
                skipSpace();
                if (!atEnd() && peek() == ',') {
                    position++;
                    skipSpace();
                    if (!atEnd() && peek() == ')') {
                        position++;
                        break;
                    }
                    continue;
                }
                expect(')');
                break;
            }
        }
        int expected = function.args().size();
        int least = function.variadic() ? expected - 1 : expected - function.optional();
        if (args.size() < least) {
            throw errorAt(start, "expected " + (least < expected ? "at least " : "") + least
                    + " argument(s) in call to " + quote(name) + ", got " + args.size());
        }
        if (!function.variadic() && args.size() > expected) {
            throw errorAt(start, "expected " + (least < expected ? "at most " : "") + expected
                    + " argument(s) in call to " + quote(name) + ", got " + args.size());
        }
        for (int i = 0; i < args.size(); i++) {
            Type want = function.args().get(Math.min(i, expected - 1));
            if (args.get(i).type() != want) {
                throw errorAt(start, "expected type " + want.text() + " in call to function " + quote(name) + ", got "
                        + args.get(i).type().text());
            }
        }
        return new Call(function, List.copyOf(args));
    }

    /** An argument without the parentheses around it, as Prometheus unwraps a call's arguments. */
    private static PromQlExpr unwrap(PromQlExpr expr) {
        PromQlExpr unwrapped = expr;
        while (unwrapped instanceof Paren paren) {
            unwrapped = paren.expr();
        }
        return unwrapped;
    }

    private Binary binary(String op, PromQlExpr lhs, PromQlExpr rhs, boolean returnBool, Matching matching,
                          int start) {
        for (PromQlExpr operand : List.of(lhs, rhs)) {
            if (operand.type() != Type.SCALAR && operand.type() != Type.INSTANT_VECTOR) {
                throw errorAt(start, "binary expression must contain only scalar and instant vector types");
            }
        }
        boolean anyScalar = lhs.type() == Type.SCALAR || rhs.type() == Type.SCALAR;
        if (matching != null && anyScalar) {
            throw errorAt(start, "vector matching only allowed between instant vectors");
        }
        Matching given = matching != null ? matching
                : new Matching(false, List.of(), Matching.Card.ONE_TO_ONE, List.of());
        if (SET_OPERATORS.contains(op)) {
            if (anyScalar) {
                throw errorAt(start, "set operator " + quote(op) + " not allowed in binary scalar expression");
            }
            if (given.card() != Matching.Card.ONE_TO_ONE) {
                throw errorAt(start, "no grouping allowed for " + quote(op) + " operation");
            }
            given = new Matching(given.on(), given.labels(), Matching.Card.MANY_TO_MANY, List.of());
        } else if (lhs.type() == Type.SCALAR && rhs.type() == Type.SCALAR && COMPARISONS.contains(op)
                && !returnBool) {
            throw errorAt(start, "comparisons between scalars must use BOOL modifier");
        }
        return new Binary(op, lhs, rhs, returnBool, given);
    }

    /** The {@code on} or {@code ignoring} clause of a binary operation and its group modifier; null without one. */
    private Matching matching() {
        boolean on = false;
        List<String> labels;
        Matching.Card card = Matching.Card.ONE_TO_ONE;
        List<String> include = List.of();
        skipSpace();
        if (keyword("on")) {
            on = true;
            labels = labelList();
        } else if (keyword("ignoring")) {
            labels = labelList();
        } else {
            return null;
        }
        skipSpace();
        if (keyword("group_left")) {
            card = Matching.Card.MANY_TO_ONE;
        } else if (keyword("group_right")) {
            card = Matching.Card.ONE_TO_MANY;
        }
        if (card != Matching.Card.ONE_TO_ONE) {
            skipSpace();
            if (!atEnd() && peek() == '(') {
                include = labelList();
            }
            for (String label : include) {
                if (on && labels.contains(label)) {
                    throw error("label " + quote(label) + " must not occur in ON and GROUP clause at once");
                }
            }
        }
        return new Matching(on, labels, card, include);
    }

    /** A parenthesized list of label names, bare or quoted. */
    private List<String> labelList() {
        skipSpace();
        expect('(');
        List<String> labels = new ArrayList<>();
        while (true) {
            skipSpace();
            if (atEnd()) {
                throw error("unexpected end of input in grouping");
            }
            if (peek() == ')') {
                position++;
                return List.copyOf(labels);
            }
            String label = isQuote(peek()) ? string() : identifier(false);
            if (label.isEmpty()) {
                throw error("unexpected " + describeNext() + " in grouping, expected label");
            }
            checkLength("label name", label);
            labels.add(label);
            skipSpace();
            if (!atEnd() && peek() == ',') {
                position++;
            } else if (atEnd() || peek() != ')') {
                throw error("unexpected " + describeNext() + " in grouping, expected \",\" or \")\"");
            }
        }
    }

    private String binaryOperator() {
        if (atEnd()) {
            return null;
        }
        for (String symbol : SYMBOL_OPERATORS) {
            if (text.startsWith(symbol, position)) {
                position += symbol.length();
                return symbol;
            }
        }
        for (String word : List.of("and", "or", "unless", "atan2")) {
            if (keyword(word)) {
                return word;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------------- selectors

    /**
     * The braces of a series selector, if any, after its metric name, if any; a selector all of whose matchers
     * match the empty string is refused, as it would select every series.
     */
    private PromQlSelector selectorBody(String name) {
        String metricName = name;
        List<Matcher> matchers = new ArrayList<>();
        skipSpace();
        if (!atEnd() && peek() == '{') {
            position++;
            while (true) {
                skipSpace();
                if (atEnd()) {
                    throw error("unexpected end of input inside braces");
                }
                char next = peek();
                if (next == '}') {
                    position++;
                    break;
                }
                if (isQuote(next)) {
                    String quoted = string();
                    skipSpace();
                    if (atMatcherOperator()) {
                        matchers.add(matcher(quoted));
                    } else {
                        metricName = setMetricName(metricName, quoted);
                    }
                } else if (isLabelNameStart(next)) {
                    String label = identifier(false);
                    skipSpace();
                    if (!atMatcherOperator()) {
                        throw error("unexpected character after label name " + quote(label));
                    }
                    matchers.add(matcher(label));
                } else {
                    throw error("unexpected character inside braces: " + quote(String.valueOf(next)));
                }
                skipSpace();
                if (atEnd()) {
                    throw error("unexpected end of input inside braces");
                }
                if (peek() == ',') {
                    position++;
                } else if (peek() != '}') {
                    throw error("expected comma or closing brace inside braces");
                }
            }
        }
        if (metricName != null) {
            checkLength("metric name", metricName);
            for (Matcher matcher : matchers) {
                if (PromQlSeries.NAME.equals(matcher.name())) {
                    throw error("metric name must not be set twice: " + quote(metricName) + " or "
                            + quote(matcher.value()));
                }
            }
            matchers.add(Matcher.of(PromQlSeries.NAME, Op.EQUAL, metricName));
        }
        if (matchers.stream().allMatch(matcher -> matcher.matches(""))) {
            throw error("vector selector must contain at least one non-empty matcher");
        }
        return new PromQlSelector(matchers);
    }

    private String setMetricName(String current, String name) {
        if (current != null) {
            throw error("metric name must not be set twice: " + quote(current) + " or " + quote(name));
        }
        return name;
    }

    private Matcher matcher(String name) {
        Op op = null;
        for (Op candidate : List.of(Op.MATCH, Op.NOT_MATCH, Op.NOT_EQUAL, Op.EQUAL)) {
            if (text.startsWith(candidate.text(), position)) {
                position += candidate.text().length();
                op = candidate;
                break;
            }
        }
        skipSpace();
        if (atEnd() || !isQuote(peek())) {
            throw error("expected a quoted string as the value of label " + quote(name));
        }
        String value = string();
        checkLength("label name", name);
        checkLength("label matcher value", value);
        return Matcher.of(name, op, value, regexes);
    }

    private boolean atMatcherOperator() {
        return !atEnd() && (peek() == '=' || text.startsWith("!=", position) || text.startsWith("!~", position));
    }

    private static void checkLength(String what, String value) {
        PromQlSelector.checkLength(what, value);
    }

    // ---------------------------------------------------------------------------------------------- tokens

    /** A float literal: decimal, hexadecimal, {@code NaN} or {@code Inf}, or a duration in seconds. */
    private double number() {
        skipSpace();
        int start = position;
        if (!atEnd() && isMetricNameStart(peek())) {
            String word = identifier(false).toLowerCase(Locale.ROOT);
            if ("inf".equals(word)) {
                return Double.POSITIVE_INFINITY;
            }
            if ("nan".equals(word)) {
                return Double.NaN;
            }
            throw errorAt(start, "unexpected " + quote(word) + ", expected number");
        }
        if (text.startsWith("0x", position) || text.startsWith("0X", position)) {
            position += 2;
            int digits = position;
            while (!atEnd() && (Character.digit(peek(), 16) >= 0 || peek() == '_')) {
                position++;
            }
            String hex = text.substring(digits, position).replace("_", "");
            if (hex.isEmpty()) {
                throw errorAt(start, "bad number or duration syntax: " + quote(text.substring(start, position)));
            }
            endOfNumber(start);
            return new BigInteger(hex, 16).doubleValue();
        }
        int digits = position;
        while (!atEnd() && (Character.isDigit(peek()) || peek() == '_')) {
            position++;
        }
        if (!atEnd() && isUnitStart(peek()) && position > digits) {
            if (text.substring(digits, position).indexOf('_') >= 0) {
                // A duration's numbers take no underscores.
                endOfNumber(start);
            }
            position = start;
            return durationValue() / 1000.0;
        }
        if (!atEnd() && peek() == '.') {
            position++;
            while (!atEnd() && (Character.isDigit(peek()) || peek() == '_')) {
                position++;
            }
        }
        if (!atEnd() && (peek() == 'e' || peek() == 'E')) {
            int exponent = position;
            position++;
            if (!atEnd() && (peek() == '+' || peek() == '-')) {
                position++;
            }
            if (atEnd() || !Character.isDigit(peek())) {
                position = exponent;
            } else {
                while (!atEnd() && Character.isDigit(peek())) {
                    position++;
                }
            }
        }
        String literal = text.substring(start, position).replace("_", "");
        endOfNumber(start);
        try {
            return Double.parseDouble(literal);
        } catch (NumberFormatException e) {
            throw errorAt(start, "bad number or duration syntax: " + quote(text.substring(start, position)));
        }
    }

    private void endOfNumber(int start) {
        if (!atEnd() && (Character.isLetterOrDigit(peek()) || peek() == '_' || peek() == '.')) {
            while (!atEnd() && (Character.isLetterOrDigit(peek()) || peek() == '_' || peek() == '.')) {
                position++;
            }
            throw errorAt(start, "bad number or duration syntax: " + quote(text.substring(start, position)));
        }
    }

    /** A duration in milliseconds: integers each followed by a unit, longest unit first, or a number of seconds. */
    private long durationValue() {
        skipSpace();
        int start = position;
        int scan = position;
        while (scan < text.length() && Character.isDigit(text.charAt(scan))) {
            scan++;
        }
        if (scan == position || scan >= text.length() || !isUnitStart(text.charAt(scan))) {
            double seconds = number();
            if (!Double.isFinite(seconds) || Math.abs(seconds) >= Long.MAX_VALUE / 1000.0) {
                throw errorAt(start, "duration out of range");
            }
            return Math.round(seconds * 1000);
        }
        long millis = 0;
        int lastUnit = -1;
        while (!atEnd() && Character.isDigit(peek())) {
            int digits = position;
            while (!atEnd() && Character.isDigit(peek())) {
                position++;
            }
            long amount;
            try {
                amount = Long.parseLong(text.substring(digits, position));
            } catch (NumberFormatException e) {
                throw errorAt(start, "duration out of range");
            }
            int unit = -1;
            for (int i = UNITS.length - 1; i >= 0; i--) {
                if (text.startsWith(UNITS[i], position)
                        && (UNITS[i].length() == 2 || !text.startsWith("ms", position))) {
                    unit = i;
                    break;
                }
            }
            if (unit < 0) {
                // Digits with no unit after them, as Prometheus's lexer refuses them.
                throw errorAt(start, "bad number or duration syntax: " + quote(text.substring(start, position)));
            }
            if (unit <= lastUnit) {
                throw errorAt(start, "not a valid duration string: " + quote(text.substring(start,
                        position + UNITS[unit].length())));
            }
            position += UNITS[unit].length();
            lastUnit = unit;
            try {
                millis = Math.addExact(millis, Math.multiplyExact(amount, UNIT_MILLIS[unit]));
            } catch (ArithmeticException e) {
                throw errorAt(start, "duration out of range");
            }
        }
        endOfNumber(start);
        return millis;
    }

    /** A range or step in brackets, which must be positive. */
    private long durationMillis(String what) {
        skipSpace();
        int start = position;
        long millis = durationValue();
        if (millis <= 0) {
            throw errorAt(start, what + " duration must be greater than 0");
        }
        return millis;
    }

    private String identifier(boolean metric) {
        int start = position;
        while (!atEnd()) {
            char c = peek();
            if (!(isLabelNameStart(c) || Character.isDigit(c) && c < 128 || (metric && c == ':'))) {
                break;
            }
            position++;
        }
        return text.substring(start, position);
    }

    /**
     * A quoted string: Go's escapes in double or single quotes, none in backticks. A hexadecimal or octal escape is
     * one byte of the string's UTF-8, as in Go, so the octal escapes of bytes 303 and 251 spell {@code é}.
     */
    private String string() {
        char quote = text.charAt(position++);
        ByteArrayOutputStream value = new ByteArrayOutputStream();
        int start = position;
        while (true) {
            if (atEnd()) {
                throw error("unterminated quoted string");
            }
            char c = peek();
            if (c == quote || (quote != '`' && c == '\\')) {
                value.writeBytes(text.substring(start, position).getBytes(StandardCharsets.UTF_8));
                position++;
                if (c == quote) {
                    return value.toString(StandardCharsets.UTF_8);
                }
                escape(quote, value);
                start = position;
                continue;
            }
            if (quote != '`' && c == '\n') {
                throw error("unterminated quoted string");
            }
            position++;
        }
    }

    private void escape(char quote, ByteArrayOutputStream value) {
        if (atEnd()) {
            throw error("unterminated quoted string");
        }
        char c = text.charAt(position++);
        switch (c) {
            case 'a' -> value.write(0x07);
            case 'b' -> value.write('\b');
            case 'f' -> value.write('\f');
            case 'n' -> value.write('\n');
            case 'r' -> value.write('\r');
            case 't' -> value.write('\t');
            case 'v' -> value.write(0x0b);
            case '\\' -> value.write('\\');
            case 'x' -> value.write(digits(2, 16));
            case 'u' -> value.writeBytes(Character.toString(codePoint(digits(4, 16))).getBytes(StandardCharsets.UTF_8));
            case 'U' -> value.writeBytes(Character.toString(codePoint(digits(8, 16))).getBytes(StandardCharsets.UTF_8));
            default -> {
                if (c == quote) {
                    value.write(c);
                } else if (c >= '0' && c <= '7') {
                    position--;
                    int octal = digits(3, 8);
                    if (octal > 255) {
                        throw error("octal escape value > 255: " + octal);
                    }
                    value.write(octal);
                } else {
                    throw error("unknown escape sequence " + quote("\\" + c));
                }
            }
        }
    }

    private int digits(int count, int radix) {
        if (position + count > text.length()) {
            throw error("unterminated escape sequence");
        }
        try {
            int parsed = Integer.parseUnsignedInt(text.substring(position, position + count), radix);
            position += count;
            return parsed;
        } catch (NumberFormatException e) {
            throw error("illegal character in escape sequence");
        }
    }

    private int codePoint(int value) {
        if (!Character.isValidCodePoint(value) || (value >= 0xD800 && value <= 0xDFFF)) {
            throw error("escape sequence is an invalid Unicode code point");
        }
        return value;
    }

    /** Whether a case-insensitive keyword stands at the position, followed by no identifier character, and takes it. */
    private boolean keyword(String word) {
        skipSpace();
        if (!text.regionMatches(true, position, word, 0, word.length())) {
            return false;
        }
        int end = position + word.length();
        if (end < text.length() && (isLabelNameStart(text.charAt(end)) || Character.isDigit(text.charAt(end))
                || text.charAt(end) == ':')) {
            return false;
        }
        position = end;
        return true;
    }

    /**
     * Refuses a name Prometheus's lexer reads as a keyword, or the {@code atan2} operator, that its grammar does not
     * take where a name stands, as its parser does when no other rule takes the token: "unexpected" and the token.
     */
    private void refuseKeyword(String name, int start) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (NOT_METRIC_NAMES.contains(lower)) {
            throw errorAt(start, "unexpected <" + name + ">");
        }
        if ("atan2".equals(lower)) {
            throw errorAt(start, "unexpected <op:" + name + ">");
        }
    }

    /** Whether a case-insensitive keyword stands at the position, without taking it. */
    private boolean ahead(String word) {
        int start = position;
        boolean found = keyword(word);
        position = start;
        return found;
    }

    private void expect(char c) {
        skipSpace();
        if (atEnd() || peek() != c) {
            throw error("unexpected " + describeNext() + ", expected " + quote(String.valueOf(c)));
        }
        position++;
    }

    private void skipSpace() {
        while (!atEnd()) {
            char c = peek();
            if (c == '#') {
                while (!atEnd() && peek() != '\n') {
                    position++;
                }
            } else if (Character.isWhitespace(c)) {
                position++;
            } else {
                return;
            }
        }
    }

    private boolean atEnd() {
        return position >= text.length();
    }

    private char peek() {
        return text.charAt(position);
    }

    private String describeNext() {
        return atEnd() ? "end of input" : "character " + quote(String.valueOf(peek()));
    }

    private PromQlException error(String message) {
        return errorAt(position, message);
    }

    private PromQlException errorAt(int at, String message) {
        return PromQlException.badData("1:" + (at + 1) + ": parse error: " + message);
    }

    private static boolean isQuote(char c) {
        return c == '"' || c == '\'' || c == '`';
    }

    private static boolean isLabelNameStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isMetricNameStart(char c) {
        return isLabelNameStart(c) || c == ':';
    }

    private static boolean isUnitStart(char c) {
        return c == 'y' || c == 'w' || c == 'd' || c == 'h' || c == 'm' || c == 's';
    }
}
