package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Checks the body of a Contributor Insights rule against its documented syntax
 * (https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/ContributorInsights-RuleSyntax.html). AWS's answers
 * are recorded for a body it cannot parse and for a missing key. The words for a key with a value the syntax does not
 * allow follow those.
 */
final class InsightRuleDefinition {

    private static final String SCHEMA_NAME = "CloudWatchLogRule";
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_KEYS = 4;
    private static final int MAX_FILTERS = 4;
    private static final int MAX_FILTER_VALUES = 10;
    private static final Predicate<JsonNode> STRINGS = value -> isTextList(value, MAX_FILTER_VALUES);
    private static final Map<String, Predicate<JsonNode>> OPERATORS = Map.of(
            "In", STRINGS, "NotIn", STRINGS, "StartsWith", STRINGS,
            "GreaterThan", JsonNode::isNumber, "LessThan", JsonNode::isNumber,
            "EqualTo", JsonNode::isNumber, "NotEqualTo", JsonNode::isNumber,
            "IsPresent", JsonNode::isBoolean);

    private InsightRuleDefinition() {
    }

    /** The schema of {@code definition} as DescribeInsightRules names it, {@code CloudWatchLogRule/1}. */
    static String schemaOf(String definition) {
        if (definition == null) {
            throw CloudWatchMetricsException.missingParameterMessage(
                    "MISSING_RULE_BODY: The RuleBody parameter must be present.");
        }
        JsonNode body = parsed(definition);
        JsonNode schema = body.path("Schema");
        if (!schema.path("Name").isString() || !SCHEMA_NAME.equals(schema.path("Name").stringValue())
                || !schema.path("Version").isInt() || schema.path("Version").intValue() != SCHEMA_VERSION) {
            throw unparsable();
        }
        JsonNode contribution = required(body, "Contribution", JsonNode::isObject);
        required(contribution, "Keys", keys -> isTextList(keys, MAX_KEYS));
        required(contribution, "Filters", InsightRuleDefinition::isFilterList);
        JsonNode aggregateOn = required(body, "AggregateOn", value -> isOneOf(value, Set.of("Count", "Sum")));
        // A sum is of the values of this field.
        if (contribution.has("ValueOf") || "Sum".equals(aggregateOn.stringValue())) {
            required(contribution, "ValueOf", value -> value.isString() && !value.stringValue().isBlank());
        }
        required(body, "LogFormat", value -> isOneOf(value, Set.of("JSON", "CLF")));
        checkLogGroups(body);
        return SCHEMA_NAME + "/" + SCHEMA_VERSION;
    }

    private static JsonNode parsed(String definition) {
        try {
            JsonNode body = JacksonConfig.jsonMapper().readTree(definition);
            if (body.isObject()) {
                return body;
            }
        } catch (JacksonException malformed) {
            throw unparsable();
        }
        throw unparsable();
    }

    private static void checkLogGroups(JsonNode body) {
        String key = body.has("LogGroupARNs") ? "LogGroupARNs" : "LogGroupNames";
        required(body, key, groups -> isTextList(groups, Integer.MAX_VALUE)
                && !(body.has("LogGroupARNs") && body.has("LogGroupNames")));
    }

    private static JsonNode required(JsonNode parent, String key, Predicate<JsonNode> allowed) {
        JsonNode value = parent.get(key);
        if (value == null) {
            throw invalid("MissingKey encountered at " + key + " in the RuleBody.");
        }
        if (!allowed.test(value)) {
            throw invalid("InvalidValue encountered at " + key + " in the RuleBody.");
        }
        return value;
    }

    private static boolean isTextList(JsonNode node, int max) {
        return node.isArray() && !node.isEmpty() && node.size() <= max
                && node.valueStream().allMatch(JsonNode::isString);
    }

    private static boolean isOneOf(JsonNode node, Set<String> values) {
        return node.isString() && values.contains(node.stringValue());
    }

    private static boolean isFilterList(JsonNode node) {
        return node.isArray() && node.size() <= MAX_FILTERS
                && node.valueStream().allMatch(InsightRuleDefinition::isFilter);
    }

    /** A field to look at and the one operator to look at it with. */
    private static boolean isFilter(JsonNode node) {
        return node.isObject() && node.size() == 2 && node.path("Match").isString()
                && OPERATORS.entrySet().stream()
                .anyMatch(operator -> node.has(operator.getKey())
                        && operator.getValue().test(node.get(operator.getKey())));
    }

    private static CloudWatchMetricsException unparsable() {
        return invalid("The RuleBody could not be parsed.");
    }

    private static CloudWatchMetricsException invalid(String message) {
        return CloudWatchMetricsException.invalidParameterValue("INVALID_RULE_BODY: " + message);
    }
}
