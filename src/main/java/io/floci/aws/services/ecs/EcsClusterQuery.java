package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.ContainerInstance;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * A {@code memberOf} placement constraint's expression in the ECS cluster query language, over the subjects
 * that describe a container instance: {@code agentConnected}, {@code agentVersion}, {@code attribute:<name>},
 * {@code ec2InstanceId}, {@code registeredAt}, {@code runningTasksCount} and {@code task:group}. Each subject
 * takes the operators the guide lists for it, literal operands may be quoted, {@code in} takes a bracketed list,
 * and compound expressions join them with {@code and}, {@code or}, {@code not} and parentheses. Anything outside
 * the language is refused with {@code InvalidParameterException} rather than read as matching every instance.
 */
final class EcsClusterQuery {

    private static final Pattern INTEGER = Pattern.compile("-?\\d+");
    private static final Pattern VERSION = Pattern.compile("\\d+(\\.\\d+)*");

    private final Predicate<QueryContext> predicate;

    private EcsClusterQuery(Predicate<QueryContext> predicate) {
        this.predicate = predicate;
    }

    static EcsClusterQuery parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw invalid(expression);
        }
        Parser parser = new Parser(expression, tokenize(expression));
        Predicate<QueryContext> predicate = parser.disjunction();
        if (!parser.atEnd()) {
            throw invalid(expression);
        }
        return new EcsClusterQuery(predicate);
    }

    boolean matches(ContainerInstance instance) {
        return matches(instance, 0, List.of());
    }

    boolean matches(ContainerInstance instance, long runningTasksCount, Collection<String> taskGroups) {
        List<String> groups = taskGroups.stream().filter(group -> group != null).toList();
        return predicate.test(new QueryContext(instance, runningTasksCount, groups));
    }

    private static AwsException invalid(String expression) {
        return new AwsException("InvalidParameterException",
                "Invalid memberOf placement constraint expression: " + expression, 400);
    }

    private enum TokenKind { WORD, STRING, SYMBOL }

    private record Token(TokenKind kind, String text, int start, int end) {
    }

    private enum Operator { EQ, NE, GT, GE, LT, LE, EXISTS, NOT_EXISTS, IN, NOT_IN, MATCH, NOT_MATCH }

    private enum SubjectKind { STRING, BOOLEAN, VERSION, DATE, NUMBER, TASK_GROUP }

    private record Subject(SubjectKind kind, Function<QueryContext, List<String>> values) {
    }

    private record QueryContext(ContainerInstance instance, long runningTasksCount, List<String> taskGroups) {
    }

    private static List<Token> tokenize(String expression) {
        List<Token> tokens = new ArrayList<>();
        int at = 0;
        while (at < expression.length()) {
            char current = expression.charAt(at);
            if (Character.isWhitespace(current)) {
                at++;
                continue;
            }
            if (current == '\'' || current == '"') {
                int start = at;
                int end = closingQuote(expression, at);
                tokens.add(new Token(TokenKind.STRING, unescape(expression.substring(at + 1, end), expression),
                        start, end + 1));
                at = end + 1;
                continue;
            }
            String pair = at + 1 < expression.length() ? expression.substring(at, at + 2) : "";
            if (List.of("==", "!=", "<=", ">=", "=~", "!~", "&&", "||").contains(pair)) {
                tokens.add(new Token(TokenKind.SYMBOL, pair, at, at + 2));
                at += 2;
                continue;
            }
            if ("()[],=!~<>&|".indexOf(current) >= 0) {
                tokens.add(new Token(TokenKind.SYMBOL, String.valueOf(current), at, at + 1));
                at++;
                continue;
            }
            int start = at;
            while (at < expression.length()
                    && !Character.isWhitespace(expression.charAt(at))
                    && "()[],=!~<>&|'\"".indexOf(expression.charAt(at)) < 0) {
                at++;
            }
            tokens.add(new Token(TokenKind.WORD, expression.substring(start, at), start, at));
        }
        return tokens;
    }

    private static int closingQuote(String expression, int open) {
        char quote = expression.charAt(open);
        for (int at = open + 1; at < expression.length(); at++) {
            char current = expression.charAt(at);
            if (current == '\\') {
                at++;
            } else if (current == quote) {
                return at;
            }
        }
        throw invalid(expression);
    }

    private static String unescape(String literal, String expression) {
        StringBuilder text = new StringBuilder();
        for (int at = 0; at < literal.length(); at++) {
            char current = literal.charAt(at);
            if (current == '\\') {
                if (at + 1 >= literal.length()) {
                    throw invalid(expression);
                }
                text.append(literal.charAt(++at));
            } else {
                text.append(current);
            }
        }
        return text.toString();
    }

    private static final class Parser {
        private final String expression;
        private final List<Token> tokens;
        private int position;

        Parser(String expression, List<Token> tokens) {
            this.expression = expression;
            this.tokens = tokens;
        }

        boolean atEnd() {
            return position >= tokens.size();
        }

        Predicate<QueryContext> disjunction() {
            Predicate<QueryContext> result = conjunction();
            while (acceptWord("or") || acceptSymbol("||")) {
                result = result.or(conjunction());
            }
            return result;
        }

        private Predicate<QueryContext> conjunction() {
            Predicate<QueryContext> result = unary();
            while (acceptWord("and") || acceptSymbol("&&")) {
                result = result.and(unary());
            }
            return result;
        }

        private Predicate<QueryContext> unary() {
            if (acceptWord("not") || acceptSymbol("!")) {
                return unary().negate();
            }
            if (acceptSymbol("(")) {
                Predicate<QueryContext> inner = disjunction();
                expectSymbol(")");
                return inner;
            }
            return comparison();
        }

        private Predicate<QueryContext> comparison() {
            Token subjectToken = next();
            if (subjectToken.kind() != TokenKind.WORD) {
                throw invalid(expression);
            }
            Subject subject = subject(subjectToken.text());
            Operator operator = operator();
            if (!allowed(subject.kind(), operator)) {
                throw invalid(expression);
            }
            return switch (operator) {
                case EXISTS -> context -> !subject.values().apply(context).isEmpty();
                case NOT_EXISTS -> context -> subject.values().apply(context).isEmpty();
                case IN -> in(subject, list(subject.kind()));
                case NOT_IN -> in(subject, list(subject.kind())).negate();
                case MATCH -> matching(subject, regexOperand());
                case NOT_MATCH -> matching(subject, regexOperand()).negate();
                default -> comparison(subject, operator, literal());
            };
        }

        private Operator operator() {
            Token token = next();
            if (token.kind() == TokenKind.SYMBOL && "!".equals(token.text())) {
                Token following = next();
                if (following.kind() != TokenKind.WORD) {
                    throw invalid(expression);
                }
                return switch (following.text().toLowerCase(Locale.ROOT)) {
                    case "exists" -> Operator.NOT_EXISTS;
                    case "in" -> Operator.NOT_IN;
                    default -> throw invalid(expression);
                };
            }
            String text = token.text().toLowerCase(Locale.ROOT);
            return switch (text) {
                case "==", "equals" -> Operator.EQ;
                case "!=", "not_equals" -> Operator.NE;
                case ">", "greater_than" -> Operator.GT;
                case ">=", "greater_than_equal" -> Operator.GE;
                case "<", "less_than" -> Operator.LT;
                case "<=", "less_than_equal" -> Operator.LE;
                case "exists" -> Operator.EXISTS;
                case "not_exists" -> Operator.NOT_EXISTS;
                case "in" -> Operator.IN;
                case "not_in" -> Operator.NOT_IN;
                case "=~", "matches" -> Operator.MATCH;
                case "!~", "not_matches" -> Operator.NOT_MATCH;
                default -> throw invalid(expression);
            };
        }

        private static boolean allowed(SubjectKind kind, Operator operator) {
            return switch (kind) {
                case STRING, TASK_GROUP -> operator != Operator.GT && operator != Operator.GE
                        && operator != Operator.LT && operator != Operator.LE;
                case BOOLEAN -> operator == Operator.EQ || operator == Operator.NE
                        || operator == Operator.IN || operator == Operator.NOT_IN
                        || operator == Operator.MATCH || operator == Operator.NOT_MATCH;
                case VERSION, DATE, NUMBER -> operator == Operator.EQ || operator == Operator.NE
                        || operator == Operator.GT || operator == Operator.GE
                        || operator == Operator.LT || operator == Operator.LE;
            };
        }

        private Subject subject(String token) {
            if (token.startsWith("attribute:") && token.length() > "attribute:".length()) {
                String name = token.substring("attribute:".length());
                return new Subject(SubjectKind.STRING, context -> attributeValue(context.instance(), name)
                        .map(List::of).orElse(List.of()));
            }
            return switch (token) {
                case "ec2InstanceId" -> new Subject(SubjectKind.STRING, context -> {
                    String value = context.instance().getEc2InstanceId();
                    return value == null ? List.of() : List.of(value);
                });
                case "agentConnected" -> new Subject(SubjectKind.BOOLEAN,
                        context -> List.of(context.instance().isAgentConnected() ? "true" : "false"));
                case "agentVersion" -> new Subject(SubjectKind.VERSION, context -> {
                    if (context.instance().getVersionInfo() == null) {
                        return List.of();
                    }
                    Object value = context.instance().getVersionInfo().get("agentVersion");
                    return value == null ? List.of() : List.of(value.toString());
                });
                case "registeredAt" -> new Subject(SubjectKind.DATE, context -> context.instance().getRegisteredAt()
                        == null ? List.of() : List.of(context.instance().getRegisteredAt().toString()));
                case "runningTasksCount" -> new Subject(SubjectKind.NUMBER,
                        context -> List.of(Long.toString(context.runningTasksCount())));
                case "task:group" -> new Subject(SubjectKind.TASK_GROUP, QueryContext::taskGroups);
                default -> throw invalid(expression);
            };
        }

        private static Optional<String> attributeValue(ContainerInstance instance, String name) {
            if (instance.getAttributes() == null) {
                return Optional.empty();
            }
            return instance.getAttributes().stream()
                    .filter(attribute -> name.equals(attribute.name()))
                    .map(Attribute::value)
                    .map(value -> value == null ? "" : value)
                    .findFirst();
        }

        private Predicate<QueryContext> in(Subject subject, List<String> operands) {
            return context -> subject.values().apply(context).stream().anyMatch(value -> operands.stream()
                    .anyMatch(operand -> equalOperand(subject.kind(), value, operand)));
        }

        private Predicate<QueryContext> matching(Subject subject, String regex) {
            Pattern pattern;
            try {
                pattern = Pattern.compile(regex);
            } catch (PatternSyntaxException e) {
                throw invalid(expression);
            }
            return context -> subject.values().apply(context).stream()
                    .anyMatch(value -> pattern.matcher(value).matches());
        }

        private Predicate<QueryContext> comparison(Subject subject, Operator operator, String operand) {
            return switch (subject.kind()) {
                case STRING, BOOLEAN, TASK_GROUP -> context -> {
                    boolean anyEqual = subject.values().apply(context).stream()
                            .anyMatch(value -> equalOperand(subject.kind(), value, operand));
                    return switch (operator) {
                        case EQ -> anyEqual;
                        case NE -> !anyEqual;
                        default -> throw invalid(expression);
                    };
                };
                case NUMBER -> {
                    long expected = parseInteger(operand);
                    yield context -> compareNumbers(subject, context, operator, expected);
                }
                case VERSION -> {
                    String expected = parseVersion(operand);
                    yield context -> subject.values().apply(context).stream().anyMatch(value -> {
                        String actual = parseVersion(value);
                        int order = compareVersions(actual, expected);
                        return ordered(order, operator);
                    });
                }
                case DATE -> {
                    Instant expected = parseDate(operand);
                    yield context -> subject.values().apply(context).stream().anyMatch(value -> {
                        Instant actual = Instant.parse(value);
                        int order = actual.compareTo(expected);
                        return ordered(order, operator);
                    });
                }
            };
        }

        private boolean compareNumbers(Subject subject, QueryContext context, Operator operator, long expected) {
            return subject.values().apply(context).stream().anyMatch(value -> {
                int order = Long.compare(Long.parseLong(value), expected);
                return ordered(order, operator);
            });
        }

        private static boolean ordered(int order, Operator operator) {
            return switch (operator) {
                case EQ -> order == 0;
                case NE -> order != 0;
                case GT -> order > 0;
                case GE -> order >= 0;
                case LT -> order < 0;
                case LE -> order <= 0;
                default -> false;
            };
        }

        private boolean equalOperand(SubjectKind kind, String value, String operand) {
            return switch (kind) {
                case BOOLEAN -> value.equalsIgnoreCase(operand);
                case NUMBER -> Long.parseLong(value) == parseInteger(operand);
                case VERSION -> compareVersions(parseVersion(value), parseVersion(operand)) == 0;
                case DATE -> Instant.parse(value).compareTo(parseDate(operand)) == 0;
                case STRING, TASK_GROUP -> value.equals(operand);
            };
        }

        private List<String> list(SubjectKind kind) {
            expectSymbol("[");
            List<String> operands = new ArrayList<>();
            operands.add(operandLiteral(kind));
            while (acceptSymbol(",")) {
                operands.add(operandLiteral(kind));
            }
            expectSymbol("]");
            return operands;
        }

        private String literal() {
            Token token = next();
            if (token.kind() == TokenKind.SYMBOL) {
                throw invalid(expression);
            }
            return token.text();
        }

        private String regexOperand() {
            Token first = next();
            int start = first.start();
            int end = regexEnd(expression, start);
            char opening = expression.charAt(start);
            String regex = opening == '\'' || opening == '"'
                    ? expression.substring(start + 1, end - 1)
                    : expression.substring(start, end);
            while (!atEnd() && tokens.get(position).start() < end) {
                position++;
            }
            return regex;
        }

        private static int regexEnd(String expression, int start) {
            char opening = expression.charAt(start);
            if (opening == '\'' || opening == '"') {
                return closingQuote(expression, start) + 1;
            }
            int at = start;
            int depth = 0;
            boolean inClass = false;
            while (at < expression.length()) {
                char current = expression.charAt(at);
                if (current == '\\') {
                    at += Math.min(2, expression.length() - at);
                    continue;
                }
                if (inClass) {
                    if (current == ']') {
                        inClass = false;
                    }
                    at++;
                    continue;
                }
                if (current == '[') {
                    inClass = true;
                    at++;
                    continue;
                }
                if (Character.isWhitespace(current)) {
                    break;
                }
                if (current == '(') {
                    depth++;
                    at++;
                    continue;
                }
                if (current == ')') {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                    at++;
                    continue;
                }
                at++;
            }
            return at;
        }

        private String operandLiteral(SubjectKind kind) {
            String operand = literal();
            switch (kind) {
                case NUMBER -> parseInteger(operand);
                case VERSION -> parseVersion(operand);
                case DATE -> parseDate(operand);
                default -> {
                    return operand;
                }
            }
            return operand;
        }

        private long parseInteger(String value) {
            if (!INTEGER.matcher(value).matches()) {
                throw invalid(expression);
            }
            return Long.parseLong(value);
        }

        private String parseVersion(String value) {
            if (!VERSION.matcher(value).matches()) {
                throw invalid(expression);
            }
            return value;
        }

        private static int compareVersions(String left, String right) {
            String[] leftParts = left.split("\\.");
            String[] rightParts = right.split("\\.");
            int length = Math.max(leftParts.length, rightParts.length);
            for (int index = 0; index < length; index++) {
                long leftValue = index < leftParts.length ? Long.parseLong(leftParts[index]) : 0;
                long rightValue = index < rightParts.length ? Long.parseLong(rightParts[index]) : 0;
                int order = Long.compare(leftValue, rightValue);
                if (order != 0) {
                    return order;
                }
            }
            return 0;
        }

        private Instant parseDate(String value) {
            try {
                if (value.length() == 10 && value.charAt(4) == '-' && value.charAt(7) == '-') {
                    return LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant();
                }
                if (value.endsWith("Z")) {
                    return Instant.parse(value);
                }
                if (value.matches(".*[+-]\\d{2}:\\d{2}$")) {
                    return OffsetDateTime.parse(value).toInstant();
                }
                return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException e) {
                throw invalid(expression);
            }
        }

        private Token next() {
            if (atEnd()) {
                throw invalid(expression);
            }
            return tokens.get(position++);
        }

        private boolean acceptSymbol(String symbol) {
            if (!atEnd() && tokens.get(position).kind() == TokenKind.SYMBOL
                    && tokens.get(position).text().equals(symbol)) {
                position++;
                return true;
            }
            return false;
        }

        private boolean acceptWord(String word) {
            if (!atEnd() && tokens.get(position).kind() == TokenKind.WORD
                    && tokens.get(position).text().equalsIgnoreCase(word)) {
                position++;
                return true;
            }
            return false;
        }

        private void expectSymbol(String symbol) {
            if (!acceptSymbol(symbol)) {
                throw invalid(expression);
            }
        }
    }
}
