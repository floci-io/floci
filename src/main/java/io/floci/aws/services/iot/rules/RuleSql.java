package io.floci.aws.services.iot.rules;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

import java.math.BigDecimal;
import java.util.List;

/**
 * A parsed AWS IoT topic rule statement: the {@code SELECT} list, the {@code FROM} topic
 * filter, and the optional {@code WHERE} predicate. Produced by {@link RuleSqlParser} and
 * consumed by {@link RuleSqlEvaluator}.
 */
public record RuleSql(List<Projection> projections, String topicFilter, Expr where) {

    public RuleSql {
        projections = List.copyOf(projections);
    }

    /**
     * True when {@code *} is the only select item. Such a rule forwards the published bytes
     * unchanged instead of rebuilding a document, so the payload keeps its exact formatting
     * and, unless its {@code WHERE} reads the payload, does not have to be JSON at all.
     */
    public boolean isSelectAllOnly() {
        return projections.size() == 1 && projections.getFirst() instanceof SelectAll;
    }

    /**
     * True when the statement uses something from the payload: a field, {@code * AS alias}, or {@code *}
     * beside other select items. As on AWS, only such a statement needs a JSON object or array payload.
     */
    public boolean readsPayload() {
        if (isSelectAllOnly()) {
            return reads(where);
        }
        return reads(where) || projections.stream().anyMatch(RuleSql::reads);
    }

    private static boolean reads(Projection projection) {
        return switch (projection) {
            case SelectAll ignored -> true;
            case Aliased aliased -> reads(aliased.expression());
        };
    }

    private static boolean reads(Expr expression) {
        return switch (expression) {
            case null -> false;
            case Payload ignored -> true;
            case Path ignored -> true;
            case Literal ignored -> false;
            case Call call -> call.arguments().stream().anyMatch(RuleSql::reads);
            case ArrayLiteral array -> array.elements().stream().anyMatch(RuleSql::reads);
            case Comparison comparison -> reads(comparison.left()) || reads(comparison.right());
            case Membership membership -> reads(membership.element()) || reads(membership.array());
            case Conjunction conjunction -> reads(conjunction.left()) || reads(conjunction.right());
            case Disjunction disjunction -> reads(disjunction.left()) || reads(disjunction.right());
            case Negation negation -> reads(negation.operand());
        };
    }

    /**
     * The result of parsing a rule's SQL once. {@code query} is null when the statement is
     * outside the subset Floci evaluates. Such a rule keeps the behaviour it had before this
     * parser existed: it fires on every publish matching its topic filter and its actions
     * receive the whole payload.
     */
    public record Compilation(RuleSql query) {

        public static final Compilation PASSTHROUGH = new Compilation(null);

        public static Compilation of(RuleSql query) {
            return new Compilation(query);
        }
    }

    public sealed interface Projection permits SelectAll, Aliased {
    }

    /** The {@code *} select item: every field of the payload. */
    public record SelectAll() implements Projection {
    }

    /** A select item written under {@code alias} in the projected document. */
    public record Aliased(Expr expression, String alias) implements Projection {
    }

    public sealed interface Expr
            permits Payload, Path, Literal, Call, ArrayLiteral, Comparison, Membership, Conjunction, Disjunction, Negation {
    }

    /** The whole payload document, which {@code * AS alias} writes under its alias. */
    public record Payload() implements Expr {
    }

    /** A dotted field path such as {@code state.reported.temperature}. */
    public record Path(List<String> segments) implements Expr {
        public Path {
            segments = List.copyOf(segments);
        }
    }

    public record Literal(JsonNode value) implements Expr {
    }

    /** A supported function call under the name AWS documents, such as {@code topic} or {@code isNull}. */
    public record Call(String function, List<Expr> arguments) implements Expr {
        public Call {
            arguments = List.copyOf(arguments);
        }
    }

    /** A JSON array written in the statement, such as {@code [lat, long]}. */
    public record ArrayLiteral(List<Expr> elements) implements Expr {
        public ArrayLiteral {
            elements = List.copyOf(elements);
        }
    }

    public record Comparison(Expr left, Operator operator, Expr right) implements Expr {
    }

    /** {@code element IN array}: true when the array holds a value equal to the element. */
    public record Membership(Expr element, Expr array) implements Expr {
    }

    public record Conjunction(Expr left, Expr right) implements Expr {
    }

    public record Disjunction(Expr left, Expr right) implements Expr {
    }

    public record Negation(Expr operand) implements Expr {
    }

    public enum Operator {
        EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL
    }

    public static Literal text(String value) {
        return new Literal(StringNode.valueOf(value));
    }

    public static Literal number(long value) {
        return new Literal(LongNode.valueOf(value));
    }

    /** Kept as a {@code BigDecimal} so a literal a double cannot hold exactly still compares exactly. */
    public static Literal decimal(BigDecimal value) {
        return new Literal(DecimalNode.valueOf(value));
    }

    public static Literal bool(boolean value) {
        return new Literal(BooleanNode.valueOf(value));
    }

    public static Literal nullValue() {
        return new Literal(NullNode.getInstance());
    }
}
