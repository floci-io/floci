package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.UsageLine;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Recursive evaluator for the AWS Cost Explorer {@code Expression} filter shape:
 * {@code {And, Or, Not, Dimensions, Tags, CostCategories}}.
 * <p>
 * MatchOptions supported:
 * <ul>
 *   <li>{@code EQUALS} — exact equality (default)</li>
 *   <li>{@code CASE_SENSITIVE} — paired with EQUALS, AWS treats it as the default</li>
 *   <li>{@code CASE_INSENSITIVE} — case-insensitive equality</li>
 * </ul>
 * Other AWS match options (e.g. {@code STARTS_WITH}, {@code GREATER_THAN_OR_EQUAL})
 * are accepted in the request but treated as EQUALS for now; full coverage can land
 * in a follow-up PR.
 */
final class FilterExpressionEvaluator {

    private static final String ABSENT = "ABSENT";

    /** Refuses a filter with a condition that lacks what it matches by, whether or not there is a cost to match. */
    static void check(JsonNode expression) {
        if (expression == null) {
            return;
        }
        expression.path("And").forEach(FilterExpressionEvaluator::check);
        expression.path("Or").forEach(FilterExpressionEvaluator::check);
        if (expression.path("Not").isObject()) {
            check(expression.get("Not"));
        }
        for (String keyed : List.of("Dimensions", "Tags")) {
            JsonNode condition = expression.path(keyed);
            if (!condition.isEmpty() && JsonNodes.asText(condition.path("Key"), "").isEmpty()) {
                throw new AwsException("ValidationException", keyed + " filter requires a Key.", 400);
            }
        }
        JsonNode costCategories = expression.path("CostCategories");
        if (costCategories.isEmpty()) {
            return;
        }
        boolean valued = !readValues(costCategories.path("Values")).isEmpty();
        boolean absent = readValues(costCategories.path("MatchOptions")).contains(ABSENT);
        if (absent && valued) {
            throw new AwsException("ValidationException",
                    "CostCategories filter must not specify Values with the ABSENT match option.", 400);
        }
        if (!absent && (!valued || JsonNodes.asText(costCategories.path("Key"), "").isEmpty())) {
            throw new AwsException("ValidationException", "CostCategories filter requires a Key and Values.", 400);
        }
    }

    /** Whether {@code line} meets a filter {@link #check} let through. */
    static boolean matches(JsonNode expression, UsageLine line, CostCategoryLookup categories) {
        if (expression == null || expression.isNull() || expression.isMissingNode()) {
            return true;
        }
        JsonNode and = expression.path("And");
        if (and.isArray() && !and.isEmpty()) {
            for (JsonNode child : and) {
                if (!matches(child, line, categories)) {
                    return false;
                }
            }
            return true;
        }
        JsonNode or = expression.path("Or");
        if (or.isArray() && !or.isEmpty()) {
            for (JsonNode child : or) {
                if (matches(child, line, categories)) {
                    return true;
                }
            }
            return false;
        }
        JsonNode not = expression.path("Not");
        if (not.isObject() && !not.isEmpty()) {
            return !matches(not, line, categories);
        }
        JsonNode dimensions = expression.path("Dimensions");
        if (dimensions.isObject() && !dimensions.isEmpty()) {
            return matchDimensions(dimensions, line);
        }
        JsonNode tags = expression.path("Tags");
        if (tags.isObject() && !tags.isEmpty()) {
            return matchTags(tags, line);
        }
        JsonNode costCategories = expression.path("CostCategories");
        if (costCategories.isObject() && !costCategories.isEmpty()) {
            return matchCostCategories(costCategories, line, categories);
        }
        JsonNode attributes = expression.path("ProductAttributes");
        if (attributes.isObject() && !attributes.isEmpty()) {
            // Floci's usage carries no product attributes.
            return readValues(attributes.path("MatchOptions")).contains(ABSENT);
        }
        return true;
    }

    private static boolean matchDimensions(JsonNode node, UsageLine line) {
        String key = JsonNodes.asText(node.path("Key"));
        Set<String> values = readValues(node.path("Values"));
        Set<String> matchOptions = readValues(node.path("MatchOptions"));
        String actual = dimensionValue(key, line);
        return valueMatches(actual, values, matchOptions);
    }

    private static boolean matchTags(JsonNode node, UsageLine line) {
        String key = JsonNodes.asText(node.path("Key"));
        Set<String> values = readValues(node.path("Values"));
        Set<String> matchOptions = readValues(node.path("MatchOptions"));
        String actual = line.tags() == null ? null : line.tags().get(key);
        return valueMatches(actual, values, matchOptions);
    }

    /**
     * {@code ABSENT} takes a category's name or, without one, matches what no category categorizes; every other match
     * needs both a name and values.
     */
    private static boolean matchCostCategories(JsonNode node, UsageLine line, CostCategoryLookup categories) {
        String key = JsonNodes.asText(node.path("Key"), "");
        Set<String> values = readValues(node.path("Values"));
        Set<String> matchOptions = readValues(node.path("MatchOptions"));
        if (key.isEmpty()) {
            return categories.categorizing(line).isEmpty();
        }
        return valueMatches(categories.value(key, line), values, matchOptions);
    }

    private static boolean valueMatches(String actual, Set<String> values, Set<String> matchOptions) {
        if (matchOptions.contains(ABSENT)) {
            return actual == null;
        }
        if (values.isEmpty()) {
            return actual != null;
        }
        if (actual == null) {
            return false;
        }
        boolean caseInsensitive = matchOptions.contains("CASE_INSENSITIVE");
        String text = caseInsensitive ? actual.toLowerCase(Locale.ROOT) : actual;
        BiPredicate<String, String> match = matchOptions.contains("CONTAINS") ? String::contains
                : matchOptions.contains("STARTS_WITH") ? String::startsWith
                : matchOptions.contains("ENDS_WITH") ? String::endsWith : String::equals;
        return values.stream().map(value -> caseInsensitive ? value.toLowerCase(Locale.ROOT) : value)
                .anyMatch(value -> match.test(text, value));
    }

    /** Maps a Cost Explorer dimension name to the equivalent {@link UsageLine} field. */
    static String dimensionValue(String dimension, UsageLine line) {
        return switch (dimension) {
            case "SERVICE", "SERVICE_CODE" -> line.service();
            case "REGION" -> line.region();
            case "USAGE_TYPE" -> line.usageType();
            case "OPERATION" -> line.operation();
            case "RECORD_TYPE" -> line.recordType();
            case "LINKED_ACCOUNT", "PAYER_ACCOUNT", "LINKED_ACCOUNT_NAME" -> line.linkedAccountId();
            case "RESOURCE_ID" -> line.resourceId();
            // Floci sells nothing of the Marketplace.
            case "BILLING_ENTITY" -> "AWS";
            default -> null;
        };
    }

    private static Set<String> readValues(JsonNode arr) {
        Set<String> out = new HashSet<>();
        if (arr.isArray()) {
            for (JsonNode v : arr) {
                if (!v.isNull() && !JsonNodes.asText(v).isEmpty()) {
                    out.add(JsonNodes.asText(v));
                }
            }
        }
        return out;
    }

    private FilterExpressionEvaluator() {}
}
