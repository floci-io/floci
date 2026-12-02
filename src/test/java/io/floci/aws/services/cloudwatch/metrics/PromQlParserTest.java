package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Aggregate;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Binary;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Call;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Matching;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.MatrixSelector;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.NumberLiteral;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Paren;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.StringLiteral;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Subquery;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Unary;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.VectorSelector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromQlParserTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "23 | 23", "-2.43 | -2.43", "3.4e-9 | 3.4e-9", "0x8f | 143", "1_000_000 | 1000000", ".5 | 0.5",
            "1s | 1", "2m | 120", "1ms | 0.001", "1h30m | 5400", "12h34m56s | 45296", "54s321ms | 54.321",
            "1d | 86400", "1w | 604800", "1y | 31536000", "-2h | -7200"})
    void floatLiteralsAndDurationsAreNumbersOfSeconds(String query, double seconds) {
        assertEquals(seconds, ((NumberLiteral) PromQlParser.parse(query)).value(), 1e-12);
    }

    @Test
    void infAndNanAreNumbers() {
        assertEquals(Double.NEGATIVE_INFINITY, ((NumberLiteral) PromQlParser.parse("-Inf")).value());
        assertTrue(Double.isNaN(((NumberLiteral) PromQlParser.parse("NaN")).value()));
    }

    @Test
    void operatorsBindAsPrometheusRanksThem() {
        // 1 + 2 * 3 ^ 2 ^ 2: ^ binds tightest and to the right, then *, then +.
        Binary sum = (Binary) PromQlParser.parse("1 + 2 * 3 ^ 2 ^ 2");
        assertEquals("+", sum.op());
        Binary product = (Binary) sum.rhs();
        assertEquals("*", product.op());
        Binary power = (Binary) product.rhs();
        assertEquals("^", power.op());
        assertEquals("^", ((Binary) power.rhs()).op());
        // -2 ^ 2 is -(2 ^ 2), and or binds loosest.
        Unary negated = (Unary) PromQlParser.parse("-{\"m\"} ^ 2");
        assertTrue(negated.negate());
        assertInstanceOf(Binary.class, negated.expr());
        Binary or = (Binary) PromQlParser.parse("{\"a\"} and {\"b\"} or {\"c\"} unless {\"d\"}");
        assertEquals("or", or.op());
        assertEquals("and", ((Binary) or.lhs()).op());
        assertEquals("unless", ((Binary) or.rhs()).op());
        assertEquals("-", ((Binary) PromQlParser.parse("4 - 2 - 1")).op());
        assertEquals(1.0, ((NumberLiteral) ((Binary) PromQlParser.parse("4 - 2 - 1")).rhs()).value());
    }

    @Test
    void selectorsTakeRangesSubqueriesAndModifiers() {
        VectorSelector shifted = (VectorSelector) PromQlParser.parse(
                "{\"http.server.active_requests\"} offset 5m @ 100");
        assertEquals(300_000, shifted.offsetMillis());
        assertEquals(100_000, shifted.at().millis());
        MatrixSelector range = (MatrixSelector) PromQlParser.parse("up[5m] offset -1h");
        assertEquals(300_000, range.rangeMillis());
        assertEquals(-3_600_000, range.vector().offsetMillis());
        Subquery subquery = (Subquery) PromQlParser.parse("rate(up[5m])[30m:1m] @ end()");
        assertEquals(1_800_000, subquery.rangeMillis());
        assertEquals(60_000, subquery.stepMillis());
        assertTrue(subquery.at().end());
        assertEquals(0, ((Subquery) PromQlParser.parse("up[1h:]")).stepMillis());
        assertTrue(((VectorSelector) PromQlParser.parse("up @ start()")).at().start());
    }

    @Test
    void anAggregationsKeywordIsAMetricNameUnlessItsArgumentsOrGroupingFollow() {
        assertInstanceOf(VectorSelector.class, PromQlParser.parse("sum"));
        assertInstanceOf(VectorSelector.class, PromQlParser.parse("sum{job=\"api\"}"));
        assertInstanceOf(VectorSelector.class, PromQlParser.parse("count offset 5m"));
        assertInstanceOf(Binary.class, PromQlParser.parse("sum + avg"));
        assertInstanceOf(Aggregate.class, PromQlParser.parse("sum by (job) (sum)"));
        assertInstanceOf(Aggregate.class, PromQlParser.parse("sum without (job) (sum)"));
        assertInstanceOf(Aggregate.class, PromQlParser.parse("sum (sum)"));
        // As are the keywords Prometheus's metric_identifier takes, but not on, ignoring, bool or the groupings.
        assertInstanceOf(VectorSelector.class, PromQlParser.parse("by"));
        assertInstanceOf(VectorSelector.class, PromQlParser.parse("on:rate"));
        PromQlException on = assertThrows(PromQlException.class, () -> PromQlParser.selector("ignoring{job=\"a\"}"));
        assertEquals("1:1: parse error: unexpected <ignoring>", on.getMessage());
    }

    @Test
    void aggregationsTakeTheirGroupingBeforeOrAfterAndTheirParameter() {
        Aggregate before = (Aggregate) PromQlParser.parse("sum by (\"@resource.service.name\", job) ({\"m\"})");
        assertEquals(List.of("@resource.service.name", "job"), before.grouping());
        assertFalse(before.without());
        Aggregate after = (Aggregate) PromQlParser.parse("SUM({\"m\"}) WITHOUT (instance)");
        assertEquals("sum", after.op());
        assertTrue(after.without());
        Aggregate top = (Aggregate) PromQlParser.parse("topk(3, {\"m\"})");
        assertEquals(3.0, ((NumberLiteral) top.param()).value());
        Aggregate counted = (Aggregate) PromQlParser.parse("count_values(\"value\", {\"m\"})");
        assertEquals("value", ((StringLiteral) counted.param()).value());
        assertNull(((Aggregate) PromQlParser.parse("avg({\"m\"})")).param());
    }

    @Test
    void binaryOperationsTakeBoolAndVectorMatching() {
        Binary matched = (Binary) PromQlParser.parse(
                "{\"a\"} / on (job) group_left (\"team.name\") {\"b\"}");
        assertTrue(matched.matching().on());
        assertEquals(List.of("job"), matched.matching().labels());
        assertEquals(Matching.Card.MANY_TO_ONE, matched.matching().card());
        assertEquals(List.of("team.name"), matched.matching().include());
        Binary compared = (Binary) PromQlParser.parse("{\"a\"} > bool ignoring (instance) {\"b\"}");
        assertTrue(compared.returnBool());
        assertFalse(compared.matching().on());
        assertEquals(Matching.Card.MANY_TO_MANY,
                ((Binary) PromQlParser.parse("{\"a\"} and {\"b\"}")).matching().card());
        assertTrue(((Binary) PromQlParser.parse("1 == bool 2")).returnBool());
    }

    @Test
    void callsAreCheckedAgainstTheirSignatures() {
        Call rate = (Call) PromQlParser.parse("rate({\"m\"}[5m])");
        assertEquals("rate", rate.function().name());
        assertEquals(1, ((Call) PromQlParser.parse("round({\"m\"})")).args().size());
        assertEquals(2, ((Call) PromQlParser.parse("round({\"m\"}, 0.5)")).args().size());
        assertEquals(0, ((Call) PromQlParser.parse("day_of_week()")).args().size());
        assertEquals(5, ((Call) PromQlParser.parse("label_join({\"m\"}, \"d\", \",\", \"a\", \"b\")")).args().size());
        assertInstanceOf(Paren.class, PromQlParser.parse("(time()) # a comment"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "'' | no expression found",
            "rate({\"m\"}) | expected type range vector in call to function \"rate\", got instant vector",
            "rate({\"m\"}[5m], 1) | expected 1 argument(s) in call to \"rate\", got 2",
            "round() | expected at least 1 argument(s) in call to \"round\", got 0",
            "round({\"m\"}, 1, 2) | expected at most 2 argument(s) in call to \"round\", got 3",
            "label_join({\"m\"}, \"d\") | expected at least 3 argument(s) in call to \"label_join\", got 2",
            "nosuch({\"m\"}) | unknown function with name \"nosuch\"",
            "1 > 2 | comparisons between scalars must use BOOL modifier",
            "1 and {\"m\"} | set operator \"and\" not allowed in binary scalar expression",
            "1 + on (a) {\"m\"} | vector matching only allowed between instant vectors",
            "{\"a\"} and on (x) group_left {\"b\"} | no grouping allowed for \"and\" operation",
            "{\"a\"} / group_left {\"b\"} | 1:9: parse error: unexpected <group_left>",
            "Bool | 1:1: parse error: unexpected <Bool>",
            "atan2({\"m\"}) | 1:1: parse error: unexpected <op:atan2>",
            "{\"a\"} + bool {\"b\"} | bool modifier can only be used on comparisons",
            "{\"m\"}[5m] + 1 | binary expression must contain only scalar and instant vector types",
            "-{\"m\"}[5m] | unary expression only allowed on expressions of type scalar or instant vector",
            "rate({\"m\"}[5m])[5m] | ranges only allowed for vector selectors",
            "{\"m\"} offset 5m [5m] | no offset modifiers allowed before range",
            "{\"m\"}[0s] | range duration must be greater than 0",
            "{\"m\"}[1m30h] | not a valid duration string",
            "sum({\"m\"}[5m]) | expected type instant vector in aggregation expression, got range vector",
            "topk(\"a\", {\"m\"}) | expected type scalar in aggregation parameter, got string",
            "time() offset 5m | offset modifier must be preceded by an instant vector selector",
            "{\"m\"} offset 1m offset 2m | offset may not be set multiple times",
            "{\"m\"} == | unexpected end of input",
            "1_0m | bad number or duration syntax: \"1_0m\"",
            "{\"m\"}[1_0m] | bad number or duration syntax",
            "{\"m\"}[1m2] | 1:7: parse error: bad number or duration syntax: \"1m2\"",
            "{\"m\"}[1m2 | 1:7: parse error: bad number or duration syntax: \"1m2\"",
            "{\"m\"} {\"n\"} | unexpected character"})
    void aQueryPrometheusWouldRefuseIsBadData(String query, String message) {
        PromQlException error = assertThrows(PromQlException.class, () -> PromQlQueries.parse(query));
        assertEquals(400, error.status());
        assertEquals("bad_data", error.errorType());
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    @Test
    void anExpressionNestedDeeperThanTheParserAllowsIsRefused() {
        int depth = PromQlParser.MAX_DEPTH;
        PromQlParser.parse("(".repeat(depth - 1) + "1" + ")".repeat(depth - 1));
        PromQlException error = assertThrows(PromQlException.class,
                () -> PromQlParser.parse("(".repeat(depth) + "1" + ")".repeat(depth)));
        assertTrue(error.getMessage().contains("nested more than 256 levels deep"), error.getMessage());
        assertThrows(PromQlException.class, () -> PromQlParser.parse("-".repeat(depth + 1) + "1"));
        // Operators chained left to right deepen the tree as much as nesting does.
        PromQlParser.parse("1" + "+1".repeat(depth - 2));
        PromQlException chained = assertThrows(PromQlException.class,
                () -> PromQlParser.parse("1" + "+1".repeat(depth)));
        assertTrue(chained.getMessage().contains("nested more than 256 levels deep"), chained.getMessage());
    }

    @Test
    void aCallsArgumentsAndAnAggregationsParameterLoseTheirParentheses() {
        Call rate = (Call) PromQlParser.parse("rate((({\"m\"}[5m])))");
        assertInstanceOf(MatrixSelector.class, rate.args().getFirst());
        assertInstanceOf(NumberLiteral.class, ((Aggregate) PromQlParser.parse("topk((2), {\"m\"})")).param());
    }

    @Test
    void aStringLiteralOverFiveThousandBytesIsRefused() {
        PromQlParser.parse("\"" + "x".repeat(5_000) + "\"");
        PromQlException error = assertThrows(PromQlException.class,
                () -> PromQlParser.parse("\"" + "x".repeat(5_001) + "\""));
        assertEquals("string literal exceeds the maximum length of 5000 bytes", error.getMessage());
    }

    @Test
    void everySelectorOfAQueryMustNameAMetric() {
        PromQlQueries.parse("sum(rate({\"m\", job=\"a\"}[5m])) / scalar(up)");
        PromQlQueries.parse("vector(1) + time()");
        PromQlException error = assertThrows(PromQlException.class,
                () -> PromQlQueries.parse("rate({\"m\"}[5m]) / on () {job=\"a\"}"));
        assertTrue(error.getMessage().contains("must select a metric by name"), error.getMessage());
    }
}
