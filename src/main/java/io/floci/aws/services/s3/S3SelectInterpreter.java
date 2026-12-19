package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.s3.S3SelectSql.AllOf;
import io.floci.aws.services.s3.S3SelectSql.Between;
import io.floci.aws.services.s3.S3SelectSql.Call;
import io.floci.aws.services.s3.S3SelectSql.Case;
import io.floci.aws.services.s3.S3SelectSql.Cast;
import io.floci.aws.services.s3.S3SelectSql.Chain;
import io.floci.aws.services.s3.S3SelectSql.Compare;
import io.floci.aws.services.s3.S3SelectSql.Constant;
import io.floci.aws.services.s3.S3SelectSql.CountAll;
import io.floci.aws.services.s3.S3SelectSql.Expr;
import io.floci.aws.services.s3.S3SelectSql.Extract;
import io.floci.aws.services.s3.S3SelectSql.In;
import io.floci.aws.services.s3.S3SelectSql.IsNull;
import io.floci.aws.services.s3.S3SelectSql.Item;
import io.floci.aws.services.s3.S3SelectSql.Like;
import io.floci.aws.services.s3.S3SelectSql.NumberLiteral;
import io.floci.aws.services.s3.S3SelectSql.Path;
import io.floci.aws.services.s3.S3SelectSql.Prefix;
import io.floci.aws.services.s3.S3SelectSql.Query;
import io.floci.aws.services.s3.S3SelectSql.Step;
import io.floci.aws.services.s3.S3SelectSql.StringLiteral;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Runs a statement {@link S3SelectSql} parsed over an object's records, one at a time, for the objects Floci reads
 * itself rather than through floci-duck. A value is null, {@link Absent#MISSING} for a field a record does not have,
 * a {@code String}, {@code Boolean}, {@code Long}, {@code BigDecimal} or {@code Double}, or a JSON object or array.
 * Text that reads as a number computes as that number and compares as one with a number, so a CSV field, which is
 * always a string, compares with {@code 30} as the number it holds; two strings compare as text. A decimal holds at
 * most S3 Select's 38 digits; a number with more, read or computed, is a float, as floci-duck reads a literal or a
 * column of them. Division follows floci-duck's: {@code /} divides as floating point, and a division or remainder by
 * zero is null. Timestamps are not evaluated here.
 */
final class S3SelectInterpreter {

    /** A field a record does not have, which S3 Select tells apart from one that is null. */
    enum Absent { MISSING }

    /** A record a statement reads. */
    interface Record {

        /** The value at {@code path}, which starts at the record itself, or {@link Absent#MISSING}. */
        Object at(List<Step> path);

        /** The record's fields in order, for {@code *} written as CSV. */
        List<Object> values();

        /** The record's fields by name, for {@code *} written as JSON. */
        Map<String, Object> fields();
    }

    /** No record: what an aggregate statement's SELECT list is read against once every record is counted. */
    static final Record NO_RECORD = new Record() {
        @Override
        public Object at(List<Step> path) {
            return Absent.MISSING;
        }

        @Override
        public List<Object> values() {
            return List.of();
        }

        @Override
        public Map<String, Object> fields() {
            return Map.of();
        }
    };

    private static final Set<String> AGGREGATES = Set.of("avg", "count", "max", "min", "sum");
    private static final Pattern NUMERIC = Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");
    private static final Pattern INTEGER = Pattern.compile("[+-]?\\d+");
    // S3 Select's decimal holds up to 38 digits; an average of integers is one.
    private static final int DECIMAL_DIGITS = 38;
    private static final MathContext DECIMAL = new MathContext(DECIMAL_DIGITS, RoundingMode.HALF_UP);
    private static final BigDecimal LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    // The literal 9223372036854775808, an integer only once a minus sign makes it the smallest one.
    private static final BigDecimal LONG_MIN_MAGNITUDE = LONG_MIN.negate();
    // DuckDB's DECIMAL with no width given, which floci-duck casts to.
    private static final int DEFAULT_PRECISION = 18;
    private static final int DEFAULT_SCALE = 3;
    // A compiled LIKE pattern holds its characters, with this standing for its _.
    private static final int ANY_CHARACTER = -1;

    private final Query query;
    // The aggregate functions of the SELECT list, each counting the records selected so far.
    private final Map<Expr, Aggregate> aggregates = new LinkedHashMap<>();
    // The LIKE pattern last compiled, kept while the pattern and escape a record gives stay the same.
    private String likeText;
    private String likeEscape;
    private CompiledLike likePattern;

    S3SelectInterpreter(Query query) {
        this.query = query;
        if (query.items() != null) {
            for (Item item : query.items()) {
                collectAggregates(item.expr());
            }
        }
    }

    // A timestamp is refused before any of the object is read; the refusals inside evaluation are never reached then.
    private static AwsException timestampsRefused() {
        return S3SelectSql.notImplemented("timestamps in a query floci-duck does not run");
    }

    /** Refuses, before any of the object is read, a statement this interpreter does not run. */
    static void check(Query query) {
        if (query.timestamps()) {
            throw timestampsRefused();
        }
        if (query.where() != null && hasAggregate(query.where())) {
            throw S3SelectSql.notImplemented("an aggregate function in the WHERE clause");
        }
        if (query.items() == null) {
            return;
        }
        boolean aggregate = false;
        for (Item item : query.items()) {
            aggregate |= hasAggregate(item.expr());
        }
        if (!aggregate) {
            return;
        }
        for (Item item : query.items()) {
            if (item.expr() instanceof AllOf || readsOutsideAggregate(item.expr())) {
                throw S3SelectSql.notImplemented("a SELECT list that mixes aggregate functions with other values");
            }
        }
    }

    /** Whether the statement has aggregate functions, which read every selected record before writing one. */
    boolean aggregates() {
        return !aggregates.isEmpty();
    }

    /** Whether {@code record} is selected: there is no WHERE clause, or it is true for the record. */
    boolean selects(Record record) {
        return query.where() == null || Boolean.TRUE.equals(truth(evaluate(query.where(), record)));
    }

    /** Counts a selected record into each aggregate function. */
    void accumulate(Record record) {
        for (Aggregate aggregate : aggregates.values()) {
            aggregate.add(record);
        }
    }

    /** A value read from a JSON record. */
    static Object fromJson(JsonNode node) {
        if (node.isMissingNode()) {
            return Absent.MISSING;
        }
        if (node.isNull()) {
            return null;
        }
        if (node.isString()) {
            return node.stringValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber()) {
            return node.canConvertToLong() ? node.longValue() : bounded(new BigDecimal(node.bigIntegerValue()));
        }
        if (node.isBigDecimal()) {
            return bounded(node.decimalValue());
        }
        if (node.isNumber()) {
            return node.doubleValue();
        }
        return node;
    }

    /** A value as text, as CSV output writes it; null and missing are empty. */
    static String text(Object value) {
        return switch (value) {
            case null -> "";
            case Absent absent -> "";
            case String string -> string;
            case BigDecimal decimal -> decimal.toPlainString();
            case JsonNode node -> JsonNodes.asText(node, "");
            default -> value.toString();
        };
    }

    // ── Statement structure ────────────────────────────────────────────────

    private static boolean isAggregate(Expr expr) {
        return expr instanceof CountAll || expr instanceof Call(String function, List<Expr> arguments)
                && AGGREGATES.contains(function);
    }

    private static boolean hasAggregate(Expr expr) {
        if (isAggregate(expr)) {
            return true;
        }
        for (Expr child : children(expr)) {
            if (hasAggregate(child)) {
                return true;
            }
        }
        return false;
    }

    private static boolean readsOutsideAggregate(Expr expr) {
        if (isAggregate(expr)) {
            for (Expr argument : children(expr)) {
                if (hasAggregate(argument)) {
                    throw S3SelectSql.notImplemented("an aggregate function inside another");
                }
            }
            return false;
        }
        if (expr instanceof Path) {
            return true;
        }
        for (Expr child : children(expr)) {
            if (readsOutsideAggregate(child)) {
                return true;
            }
        }
        return false;
    }

    private void collectAggregates(Expr expr) {
        if (isAggregate(expr)) {
            aggregates.putIfAbsent(expr, new Aggregate(expr));
            return;
        }
        for (Expr child : children(expr)) {
            collectAggregates(child);
        }
    }

    private static List<Expr> children(Expr expr) {
        List<Expr> children = new ArrayList<>();
        switch (expr) {
            case Prefix(var operator, var times, var operand) -> children.add(operand);
            case Chain(var first, var operators, var operands) -> {
                children.add(first);
                children.addAll(operands);
            }
            case Compare(var left, var operator, var right) -> {
                children.add(left);
                children.add(right);
            }
            case Between(var value, var low, var high, var negated) -> {
                children.add(value);
                children.add(low);
                children.add(high);
            }
            case In(var value, var items, var negated) -> {
                children.add(value);
                children.addAll(items);
            }
            case Like(var value, var pattern, var escape, var negated) -> {
                children.add(value);
                children.add(pattern);
                children.add(escape);
            }
            case IsNull(var value, var negated) -> children.add(value);
            case Case(var operand, var conditions, var results, var otherwise) -> {
                children.add(operand);
                children.addAll(conditions);
                children.addAll(results);
                children.add(otherwise);
            }
            case Cast(var value, var type) -> children.add(value);
            case Call(var function, var arguments) -> children.addAll(arguments);
            case Extract(var part, var value) -> children.add(value);
            default -> {
                // A literal, a path, * or COUNT(*): nothing nested.
            }
        }
        children.removeIf(Objects::isNull);
        return children;
    }

    // ── Evaluation ─────────────────────────────────────────────────────────

    /** The value of {@code expr} for {@code record}; an aggregate function's is its value over the records counted. */
    Object evaluate(Expr expr, Record record) {
        return switch (expr) {
            case NumberLiteral(var text) -> number(text);
            case StringLiteral(var value) -> value;
            case Constant(var keyword) -> switch (keyword) {
                case "TRUE" -> Boolean.TRUE;
                case "FALSE" -> Boolean.FALSE;
                default -> null;
            };
            case Path(var steps) -> record.at(S3SelectSql.isAlias(query.alias(), steps.get(0))
                    ? steps.subList(1, steps.size()) : steps);
            case AllOf(var owner) -> throw new IllegalStateException("* is not a value");
            case Prefix(var operator, var times, var operand) -> prefix(operator, times, evaluate(operand, record));
            case Chain(var first, var operators, var operands) -> chain(first, operators, operands, record);
            case Compare(var left, var operator, var right) ->
                    compare(evaluate(left, record), operator, evaluate(right, record));
            case Between(var value, var low, var high, var negated) -> {
                Object subject = evaluate(value, record);
                Boolean between = and(compare(subject, ">=", evaluate(low, record)),
                        compare(subject, "<=", evaluate(high, record)));
                yield negated ? not(between) : between;
            }
            case In(var value, var items, var negated) -> {
                Boolean in = in(evaluate(value, record), items, record);
                yield negated ? not(in) : in;
            }
            case Like(var value, var pattern, var escape, var negated) -> {
                Boolean matches = like(evaluate(value, record), evaluate(pattern, record),
                        escape == null ? null : evaluate(escape, record), escape != null);
                yield negated ? not(matches) : matches;
            }
            case IsNull(var value, var negated) -> isNull(evaluate(value, record)) != negated;
            case Case(var operand, var conditions, var results, var otherwise) ->
                    caseValue(operand, conditions, results, otherwise, record);
            case Cast(var value, var type) -> cast(evaluate(value, record), type);
            case Call(var function, var arguments) -> AGGREGATES.contains(function)
                    ? aggregates.get(expr).result() : call(function, arguments, record);
            case CountAll() -> aggregates.get(expr).result();
            case Extract(var part, var value) ->
                    throw timestampsRefused();
        };
    }

    private static boolean isNull(Object value) {
        return value == null || value == Absent.MISSING;
    }

    /** A value as a truth value: null where it is unknown, or is not a truth value at all. */
    private static Boolean truth(Object value) {
        if (value instanceof Boolean truth) {
            return truth;
        }
        if (value instanceof String text) {
            if (text.equalsIgnoreCase("true")) {
                return true;
            }
            if (text.equalsIgnoreCase("false")) {
                return false;
            }
        }
        return null;
    }

    private static Boolean and(Boolean left, Boolean right) {
        if (Boolean.FALSE.equals(left) || Boolean.FALSE.equals(right)) {
            return false;
        }
        return left == null || right == null ? null : true;
    }

    private static Boolean or(Boolean left, Boolean right) {
        if (Boolean.TRUE.equals(left) || Boolean.TRUE.equals(right)) {
            return true;
        }
        return left == null || right == null ? null : false;
    }

    private static Boolean not(Boolean value) {
        return value == null ? null : !value;
    }

    private Object chain(Expr first, List<String> operators, List<Expr> operands, Record record) {
        String operator = operators.get(0);
        if (operator.equals("AND") || operator.equals("OR")) {
            boolean or = operator.equals("OR");
            Boolean result = truth(evaluate(first, record));
            for (Expr operand : operands) {
                // TRUE decides an OR and FALSE an AND, whatever follows.
                if (Boolean.valueOf(or).equals(result)) {
                    return result;
                }
                Boolean next = truth(evaluate(operand, record));
                result = or ? or(result, next) : and(result, next);
            }
            return result;
        }
        Object result = evaluate(first, record);
        for (int i = 0; i < operators.size(); i++) {
            result = arithmetic(result, operators.get(i), evaluate(operands.get(i), record));
        }
        return result;
    }

    private static Object prefix(String operator, int times, Object operand) {
        if (operator.equals("NOT")) {
            Boolean value = truth(operand);
            return times % 2 == 0 ? value : not(value);
        }
        Object value = operand;
        for (int i = 0; i < times; i++) {
            value = negate(value);
        }
        return value;
    }

    private Boolean in(Object value, List<Expr> items, Record record) {
        Boolean found = false;
        for (Expr item : items) {
            found = or(found, compare(value, "=", evaluate(item, record)));
            if (Boolean.TRUE.equals(found)) {
                return true;
            }
        }
        return found;
    }

    private Object caseValue(Expr operand, List<Expr> conditions, List<Expr> results, Expr otherwise,
                             Record record) {
        Object subject = operand == null ? null : evaluate(operand, record);
        for (int i = 0; i < conditions.size(); i++) {
            Object condition = evaluate(conditions.get(i), record);
            Boolean matches = operand == null ? truth(condition) : compare(subject, "=", condition);
            if (Boolean.TRUE.equals(matches)) {
                return evaluate(results.get(i), record);
            }
        }
        return otherwise == null ? null : evaluate(otherwise, record);
    }

    // ── Comparison ─────────────────────────────────────────────────────────

    private static Boolean compare(Object left, String operator, Object right) {
        Integer order = order(left, right);
        if (order == null) {
            return null;
        }
        return switch (operator) {
            case "=" -> order == 0;
            case "<>" -> order != 0;
            case "<" -> order < 0;
            case ">" -> order > 0;
            case "<=" -> order <= 0;
            case ">=" -> order >= 0;
            default -> throw new IllegalStateException("Not a comparison: " + operator);
        };
    }

    /** How {@code left} orders against {@code right}, or null when either is null or missing. */
    private static Integer order(Object left, Object right) {
        if (isNull(left) || isNull(right)) {
            return null;
        }
        if (left instanceof Boolean a && right instanceof Boolean b) {
            return a.compareTo(b);
        }
        Number a = numeric(left);
        Number b = numeric(right);
        if (a != null && b != null && (left instanceof Number || right instanceof Number)) {
            return compareNumbers(a, b);
        }
        return text(left).compareTo(text(right));
    }

    private static int compareNumbers(Number a, Number b) {
        if (!finite(a) || !finite(b)) {
            return Double.compare(a.doubleValue(), b.doubleValue());
        }
        return decimal(a).compareTo(decimal(b));
    }

    private static boolean finite(Number number) {
        return !(number instanceof Double value) || Double.isFinite(value);
    }

    // ── Numbers ────────────────────────────────────────────────────────────

    /**
     * A number literal: an integer, a decimal with a point, or a float with an exponent. One with more digits than a
     * decimal holds is a float, which also keeps a long one from being read digit by digit: that takes time growing
     * with the square of its length.
     */
    private static Number number(String text) {
        if (text.indexOf('e') >= 0 || text.indexOf('E') >= 0 || digits(text) > DECIMAL_DIGITS) {
            return Double.parseDouble(text);
        }
        BigDecimal value = new BigDecimal(text);
        return INTEGER.matcher(text).matches() ? integral(value) : value;
    }

    // The digits a decimal needs for a number written without an exponent: all of them but leading zeroes.
    private static int digits(String text) {
        int digits = 0;
        boolean fraction = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '.') {
                fraction = true;
            } else if (Character.isDigit(c) && (fraction || digits > 0 || c != '0')) {
                digits++;
            }
        }
        return digits;
    }

    // The digits a decimal needs for a value: those of its unscaled value, or of its scale where that is more, with
    // the zeroes a negative scale stands for.
    private static int digits(BigDecimal value) {
        return value.scale() <= 0 ? value.precision() - value.scale() : Math.max(value.precision(), value.scale());
    }

    /** A decimal, or a float where it has more digits than a decimal holds. */
    private static Number bounded(BigDecimal value) {
        return digits(value) > DECIMAL_DIGITS ? value.doubleValue() : value;
    }

    /** An integer as a {@code Long} where it fits in one. */
    private static Number integral(BigDecimal integer) {
        return integer.compareTo(LONG_MIN) >= 0 && integer.compareTo(LONG_MAX) <= 0 ? integer.longValueExact() : integer;
    }

    /** A value as a number: a number, or text that reads as one; otherwise null. */
    private static Number numeric(Object value) {
        if (value instanceof Number number) {
            return number;
        }
        if (value instanceof String text) {
            String stripped = text.strip();
            if (NUMERIC.matcher(stripped).matches()) {
                return number(stripped);
            }
        }
        return null;
    }

    private static BigDecimal decimal(Number number) {
        return switch (number) {
            case BigDecimal decimal -> decimal;
            case Long integer -> BigDecimal.valueOf(integer);
            default -> BigDecimal.valueOf(number.doubleValue());
        };
    }

    private static Object arithmetic(Object left, String operator, Object right) {
        Number a = numeric(left);
        Number b = numeric(right);
        if (a == null || b == null) {
            return null;
        }
        if (operator.equals("/")) {
            double divisor = b.doubleValue();
            return divisor == 0 ? null : a.doubleValue() / divisor;
        }
        if (a instanceof Double || b instanceof Double) {
            double x = a.doubleValue();
            double y = b.doubleValue();
            return switch (operator) {
                case "+" -> x + y;
                case "-" -> x - y;
                case "*" -> x * y;
                default -> y == 0 ? null : x % y;
            };
        }
        if (a instanceof Long x && b instanceof Long y) {
            try {
                return switch (operator) {
                    case "+" -> Math.addExact(x, y);
                    case "-" -> Math.subtractExact(x, y);
                    case "*" -> Math.multiplyExact(x, y);
                    default -> y == 0 ? null : x % y;
                };
            } catch (ArithmeticException e) {
                throw S3SelectSql.error("IntegerOverflow");
            }
        }
        // Each operand holds at most 38 digits, so the exact result is small; it stays a decimal while it fits one.
        BigDecimal x = decimal(a);
        BigDecimal y = decimal(b);
        return switch (operator) {
            case "+" -> bounded(x.add(y));
            case "-" -> bounded(x.subtract(y));
            case "*" -> bounded(x.multiply(y));
            default -> y.signum() == 0 ? null : bounded(x.remainder(y));
        };
    }

    private static Object negate(Object value) {
        return switch (numeric(value)) {
            case null -> null;
            case Long integer -> {
                try {
                    yield Math.negateExact(integer);
                } catch (ArithmeticException e) {
                    throw S3SelectSql.error("IntegerOverflow");
                }
            }
            case BigDecimal decimal when decimal.equals(LONG_MIN_MAGNITUDE) -> Long.MIN_VALUE;
            case BigDecimal decimal -> decimal.negate();
            case Number number -> -number.doubleValue();
        };
    }

    // ── CAST ───────────────────────────────────────────────────────────────

    private static Object cast(Object value, String type) {
        if (isNull(value)) {
            return null;
        }
        try {
            if (type.startsWith("DECIMAL")) {
                return toDecimal(value, type);
            }
            return switch (type) {
                case "VARCHAR" -> text(value);
                case "BOOLEAN" -> toBoolean(value);
                case "BIGINT" -> toLong(value);
                case "DOUBLE" -> toNumber(value).doubleValue();
                default -> throw timestampsRefused();
            };
        } catch (ArithmeticException e) {
            throw S3SelectSql.error("CastFailed");
        }
    }

    private static Number toNumber(Object value) {
        if (value instanceof Boolean truth) {
            return truth ? 1L : 0L;
        }
        Number number = numeric(value);
        if (number == null) {
            throw S3SelectSql.error("CastFailed");
        }
        return number;
    }

    // A number is true unless it is zero; an infinity and NaN are not zero, as floci-duck's cast also has it.
    private static Boolean toBoolean(Object value) {
        if (value instanceof Double number) {
            return number != 0;
        }
        if (value instanceof Number number) {
            return decimal(number).signum() != 0;
        }
        Boolean truth = truth(value instanceof String text ? text.strip() : value);
        if (truth == null) {
            throw S3SelectSql.error("CastFailed");
        }
        return truth;
    }

    // A fraction rounds to the nearest integer as floci-duck's cast does: a float half to even, a decimal half away
    // from zero.
    private static Long toLong(Object value) {
        Number number = toNumber(value);
        if (number instanceof Long integer) {
            return integer;
        }
        if (!finite(number)) {
            throw S3SelectSql.error("CastFailed");
        }
        RoundingMode rounding = number instanceof Double ? RoundingMode.HALF_EVEN : RoundingMode.HALF_UP;
        return decimal(number).setScale(0, rounding).longValueExact();
    }

    private static BigDecimal toDecimal(Object value, String type) {
        int precision = DEFAULT_PRECISION;
        int scale = DEFAULT_SCALE;
        int open = type.indexOf('(');
        if (open >= 0) {
            String[] parameters = type.substring(open + 1, type.length() - 1).split(",");
            precision = Integer.parseInt(parameters[0].strip());
            scale = parameters.length > 1 ? Integer.parseInt(parameters[1].strip()) : 0;
        }
        Number number = toNumber(value);
        if (!finite(number)) {
            throw S3SelectSql.error("CastFailed");
        }
        BigDecimal rounded = decimal(number).setScale(scale, RoundingMode.HALF_UP);
        if (rounded.precision() - rounded.scale() > precision - scale) {
            throw S3SelectSql.error("CastFailed");
        }
        return rounded;
    }

    // ── Functions ──────────────────────────────────────────────────────────

    private Object call(String function, List<Expr> arguments, Record record) {
        List<Object> values = new ArrayList<>();
        for (Expr argument : arguments) {
            Object value = evaluate(argument, record);
            if (function.equals("coalesce") && !isNull(value)) {
                return value;
            }
            values.add(value);
        }
        Object first = values.get(0);
        return switch (function) {
            case "coalesce" -> null;
            case "nullif" -> Boolean.TRUE.equals(compare(first, "=", values.get(1))) ? null : first;
            case "char_length", "character_length" -> isNull(first) ? null : text(first).codePoints().count();
            case "lower" -> isNull(first) ? null : text(first).toLowerCase(Locale.ROOT);
            case "upper" -> isNull(first) ? null : text(first).toUpperCase(Locale.ROOT);
            case "substring" -> substring(values);
            case "trim", "ltrim", "rtrim" -> trim(function, first, values.get(1));
            default -> throw timestampsRefused();
        };
    }

    // S3 Select counts from 1; a start below 1 still counts the length from there, so less of it is returned.
    private static String substring(List<Object> values) {
        for (Object value : values) {
            if (isNull(value)) {
                return null;
            }
        }
        int[] characters = text(values.get(0)).codePoints().toArray();
        long start = integerArgument(values.get(1));
        long end = values.size() > 2 ? start + integerArgument(values.get(2)) : characters.length + 1L;
        long from = Math.min(Math.max(start, 1), characters.length + 1L);
        long to = Math.min(end, characters.length + 1L);
        return to <= from ? "" : new String(characters, (int) from - 1, (int) (to - from));
    }

    private static long integerArgument(Object value) {
        Number number = numeric(value);
        if (number == null || !finite(number)) {
            throw S3SelectSql.error("IncorrectSqlFunctionArgumentType");
        }
        BigDecimal integer = decimal(number).setScale(0, RoundingMode.DOWN);
        return integer.max(BigDecimal.valueOf(Integer.MIN_VALUE)).min(BigDecimal.valueOf(Integer.MAX_VALUE))
                .longValue();
    }

    private static String trim(String function, Object value, Object characters) {
        if (isNull(value) || isNull(characters)) {
            return null;
        }
        String text = text(value);
        String trimmed = text(characters);
        int start = 0;
        int end = text.length();
        if (!function.equals("rtrim")) {
            while (start < end && trimmed.indexOf(text.codePointAt(start)) >= 0) {
                start += Character.charCount(text.codePointAt(start));
            }
        }
        if (!function.equals("ltrim")) {
            while (end > start && trimmed.indexOf(text.codePointBefore(end)) >= 0) {
                end -= Character.charCount(text.codePointBefore(end));
            }
        }
        return text.substring(start, end);
    }

    private Boolean like(Object value, Object pattern, Object escape, boolean escaped) {
        if (isNull(value) || isNull(pattern) || escaped && isNull(escape)) {
            return null;
        }
        String escapeText = escaped ? text(escape) : null;
        if (escapeText != null && escapeText.codePointCount(0, escapeText.length()) != 1) {
            throw S3SelectSql.error("LikeInvalidInputs");
        }
        String patternText = text(pattern);
        if (likePattern == null || !patternText.equals(likeText) || !Objects.equals(escapeText, likeEscape)) {
            likePattern = new CompiledLike(patternText, escapeText);
            likeText = patternText;
            likeEscape = escapeText;
        }
        return likePattern.matches(text(value).codePoints().toArray());
    }

    /**
     * A LIKE pattern, split at its {@code %} into pieces. The first piece must start the text and the last end it;
     * each piece between is placed at its first fit after the one before, since a later fit only leaves less room
     * for the pieces after it. A piece of plain characters is found with Knuth-Morris-Pratt, never looking at a
     * character twice, so a pattern without {@code _} is matched in time linear in the text and the pattern. A piece
     * holding {@code _} is tried at each position in turn, at most its length in steps for each.
     */
    private static final class CompiledLike {

        private final List<int[]> pieces = new ArrayList<>();
        // Each piece's Knuth-Morris-Pratt failure table, or null for a piece with _.
        private final List<int[]> failures = new ArrayList<>();
        private boolean anySequence;

        CompiledLike(String pattern, String escape) {
            int escapeCharacter = escape == null ? -1 : escape.codePointAt(0);
            List<Integer> piece = new ArrayList<>();
            int i = 0;
            while (i < pattern.length()) {
                int c = pattern.codePointAt(i);
                i += Character.charCount(c);
                if (c == escapeCharacter) {
                    if (i >= pattern.length()) {
                        throw S3SelectSql.error("LikeInvalidInputs");
                    }
                    int escaped = pattern.codePointAt(i);
                    i += Character.charCount(escaped);
                    piece.add(escaped);
                } else if (c == '%') {
                    anySequence = true;
                    addPiece(piece);
                    piece.clear();
                } else {
                    piece.add(c == '_' ? ANY_CHARACTER : c);
                }
            }
            addPiece(piece);
        }

        private void addPiece(List<Integer> characters) {
            int[] piece = characters.stream().mapToInt(Integer::intValue).toArray();
            pieces.add(piece);
            failures.add(characters.contains(ANY_CHARACTER) ? null : failureTable(piece));
        }

        private static int[] failureTable(int[] piece) {
            int[] failure = new int[piece.length];
            int matched = 0;
            for (int i = 1; i < piece.length; i++) {
                while (matched > 0 && piece[i] != piece[matched]) {
                    matched = failure[matched - 1];
                }
                if (piece[i] == piece[matched]) {
                    matched++;
                }
                failure[i] = matched;
            }
            return failure;
        }

        boolean matches(int[] text) {
            int[] first = pieces.get(0);
            if (!anySequence) {
                return first.length == text.length && matchesAt(text, 0, first);
            }
            int[] last = pieces.get(pieces.size() - 1);
            if (first.length + last.length > text.length || !matchesAt(text, 0, first)
                    || !matchesAt(text, text.length - last.length, last)) {
                return false;
            }
            int from = first.length;
            int end = text.length - last.length;
            for (int i = 1; i < pieces.size() - 1; i++) {
                int at = find(text, from, end, i);
                if (at < 0) {
                    return false;
                }
                from = at + pieces.get(i).length;
            }
            return true;
        }

        // Where piece i first fits wholly in text[from, end), or -1.
        private int find(int[] text, int from, int end, int i) {
            int[] piece = pieces.get(i);
            int[] failure = failures.get(i);
            if (piece.length == 0) {
                return from;
            }
            if (failure == null) {
                for (int at = from; at + piece.length <= end; at++) {
                    if (matchesAt(text, at, piece)) {
                        return at;
                    }
                }
                return -1;
            }
            int matched = 0;
            for (int t = from; t < end; t++) {
                while (matched > 0 && piece[matched] != text[t]) {
                    matched = failure[matched - 1];
                }
                if (piece[matched] == text[t]) {
                    matched++;
                }
                if (matched == piece.length) {
                    return t - piece.length + 1;
                }
            }
            return -1;
        }

        private static boolean matchesAt(int[] text, int at, int[] piece) {
            for (int i = 0; i < piece.length; i++) {
                if (piece[i] != ANY_CHARACTER && piece[i] != text[at + i]) {
                    return false;
                }
            }
            return true;
        }
    }

    // ── Aggregates ─────────────────────────────────────────────────────────

    /**
     * An aggregate function over the records selected. S3 Select's SUM of integers is an integer and of floats a
     * float; its AVG of integers or decimals is a decimal and of floats a float.
     */
    private final class Aggregate {

        private final String function;
        // Null for COUNT(*).
        private final Expr argument;
        private long count;
        private BigDecimal sum = BigDecimal.ZERO;
        private double floatSum;
        private boolean floating;
        private boolean integral = true;
        private Object extreme;

        Aggregate(Expr expr) {
            if (expr instanceof Call(var name, var arguments)) {
                function = name;
                argument = arguments.get(0);
            } else {
                function = "count";
                argument = null;
            }
        }

        void add(Record record) {
            if (argument == null) {
                count++;
                return;
            }
            Object value = evaluate(argument, record);
            if (isNull(value)) {
                return;
            }
            count++;
            switch (function) {
                case "count" -> {
                    // Counted above.
                }
                case "min" -> extreme = extreme == null || order(value, extreme) < 0 ? value : extreme;
                case "max" -> extreme = extreme == null || order(value, extreme) > 0 ? value : extreme;
                default -> {
                    Number number = numeric(value);
                    if (number == null) {
                        throw S3SelectSql.error("IncorrectSqlFunctionArgumentType");
                    }
                    floatSum += number.doubleValue();
                    if (number instanceof Double) {
                        floating = true;
                    } else {
                        integral &= number instanceof Long;
                        sum = sum.add(decimal(number), DECIMAL);
                    }
                }
            }
        }

        Object result() {
            if (function.equals("count")) {
                return count;
            }
            if (count == 0) {
                return null;
            }
            return switch (function) {
                case "min", "max" -> extreme;
                case "sum" -> floating ? floatSum : integral ? longSum() : sum;
                default -> floating ? floatSum / count : sum.divide(BigDecimal.valueOf(count), DECIMAL);
            };
        }

        private Object longSum() {
            try {
                return sum.longValueExact();
            } catch (ArithmeticException e) {
                throw S3SelectSql.error("IntegerOverflow");
            }
        }
    }
}
