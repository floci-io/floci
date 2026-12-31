package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules of a cost category that its request's shape does not state, as the {@code CostCategoryRule},
 * {@code CostCategorySplitChargeRule} and {@code Expression} pages of the Cost Explorer API give them.
 *
 * @see <a href="https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_CostCategoryRule.html">CostCategoryRule</a>
 * @see <a href="https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_CostCategorySplitChargeRule.html">CostCategorySplitChargeRule</a>
 */
final class CostCategoryRules {

    static final String INHERITED_VALUE = "INHERITED_VALUE";
    static final String LINKED_ACCOUNT_NAME = "LINKED_ACCOUNT_NAME";

    private static final List<String> LOGICAL = List.of("And", "Or", "Not");
    private static final List<String> LEAVES = List.of("Dimensions", "Tags", "CostCategories", "ProductAttributes");
    private static final Set<String> DIMENSIONS = Set.of("LINKED_ACCOUNT", LINKED_ACCOUNT_NAME, "SERVICE",
            "SERVICE_CODE", "RECORD_TYPE", "REGION", "USAGE_TYPE", "BILLING_ENTITY");
    /** The dimensions that take the partial match options as well as an exact match. */
    private static final Set<String> PARTIALLY_MATCHED = Set.of(LINKED_ACCOUNT_NAME, "SERVICE", "USAGE_TYPE");
    private static final Set<String> PARTIAL_MATCHES = Set.of("CONTAINS", "STARTS_WITH", "ENDS_WITH");
    private static final Set<String> EXACT_MATCHES = Set.of("EQUALS", "CASE_SENSITIVE");
    private static final BigDecimal WHOLE = BigDecimal.valueOf(100);
    /** A percentage in plain decimal notation, which keeps an exponent from sizing the sum. */
    private static final Pattern DECIMAL = Pattern.compile("\\d+(\\.\\d+)?");

    private CostCategoryRules() {
    }

    static void check(JsonNode rules, JsonNode splitChargeRules) {
        for (JsonNode rule : rules) {
            if (INHERITED_VALUE.equals(JsonNodes.asText(rule.path("Type"), ""))) {
                checkInherited(rule);
            } else {
                checkRegular(rule);
            }
        }
        checkSplitCharges(splitChargeRules);
    }

    private static void checkRegular(JsonNode rule) {
        if (!rule.hasNonNull("Value") || !rule.hasNonNull("Rule")) {
            throw invalid("A REGULAR rule must specify Value and Rule.");
        }
        if (rule.hasNonNull("InheritedValue")) {
            throw invalid("A REGULAR rule must not specify InheritedValue.");
        }
        checkExpression(rule.get("Rule"));
    }

    private static void checkInherited(JsonNode rule) {
        if (rule.hasNonNull("Value") || rule.hasNonNull("Rule")) {
            throw invalid("An INHERITED_VALUE rule must not specify Value or Rule.");
        }
        JsonNode inherited = rule.path("InheritedValue");
        String dimension = JsonNodes.asText(inherited.path("DimensionName"), null);
        if (dimension == null) {
            throw invalid("An INHERITED_VALUE rule must specify the DimensionName of its InheritedValue.");
        }
        String key = JsonNodes.asText(inherited.path("DimensionKey"), "");
        if (LINKED_ACCOUNT_NAME.equals(dimension)) {
            if (!key.isEmpty()) {
                throw invalid("DimensionKey must not be specified when DimensionName is LINKED_ACCOUNT_NAME.");
            }
        } else if (key.isEmpty() || key.length() > ResourceTags.MAX_KEY_LENGTH) {
            throw invalid("DimensionKey must be a tag key of at most " + ResourceTags.MAX_KEY_LENGTH
                    + " characters when DimensionName is TAG.");
        }
    }

    private static void checkExpression(JsonNode expression) {
        List<String> roots = new ArrayList<>();
        for (List<String> operators : List.of(LOGICAL, LEAVES)) {
            operators.stream().filter(expression::hasNonNull).forEach(roots::add);
        }
        if (roots.isEmpty()) {
            throw invalid("Expression must have one root operator.");
        }
        if (roots.size() > 1) {
            throw invalid("Expression has more than one roots. Only one root operator is allowed for each expression: "
                    + "And, Or, Not, Dimensions, Tags, CostCategories");
        }
        String root = roots.getFirst();
        JsonNode operand = expression.get(root);
        if ("Not".equals(root)) {
            checkExpression(operand);
        } else if (LOGICAL.contains(root)) {
            if (operand.isEmpty()) {
                throw invalid(root + " must contain at least one expression.");
            }
            operand.forEach(CostCategoryRules::checkExpression);
        } else {
            checkLeaf(root, operand);
        }
    }

    private static void checkLeaf(String root, JsonNode leaf) {
        String key = JsonNodes.asText(leaf.path("Key"), "");
        if (key.isEmpty()) {
            throw invalid(root + " must specify a Key.");
        }
        boolean dimension = "Dimensions".equals(root);
        if (dimension && !DIMENSIONS.contains(key)) {
            throw invalid("The dimension " + key + " is not supported in a cost category rule.");
        }
        boolean absent = false;
        for (JsonNode option : leaf.path("MatchOptions")) {
            String match = JsonNodes.asText(option, "");
            boolean absentTag = "ABSENT".equals(match) && "Tags".equals(root);
            boolean partial = PARTIAL_MATCHES.contains(match) && (!dimension || PARTIALLY_MATCHED.contains(key));
            if (!absentTag && !partial && !EXACT_MATCHES.contains(match)) {
                throw invalid("The match option " + match + " is not supported for " + (dimension ? key : root)
                        + " in a cost category rule.");
            }
            absent |= absentTag;
        }
        if (!absent && leaf.path("Values").isEmpty()) {
            throw invalid(root + " must specify Values.");
        }
    }

    private static void checkSplitCharges(JsonNode splitChargeRules) {
        Set<String> sources = new HashSet<>();
        Set<String> targets = new HashSet<>();
        for (JsonNode rule : splitChargeRules) {
            if (!sources.add(JsonNodes.asText(rule.path("Source"), ""))) {
                throw invalid("A cost category value can be the source of only one split charge rule.");
            }
            rule.path("Targets").forEach(target -> targets.add(JsonNodes.asText(target, "")));
            checkAllocation(rule);
        }
        if (sources.stream().anyMatch(targets::contains)) {
            throw invalid("A cost category value cannot be both the source and a target of split charge rules.");
        }
    }

    private static void checkAllocation(JsonNode rule) {
        JsonNode parameters = rule.path("Parameters");
        if (!"FIXED".equals(JsonNodes.asText(rule.path("Method"), ""))) {
            if (!parameters.isEmpty()) {
                throw invalid("ALLOCATION_PERCENTAGES can be specified only with the FIXED method.");
            }
            return;
        }
        JsonNode percentages = parameters.path(0).path("Values");
        if (parameters.size() != 1 || percentages.size() != rule.path("Targets").size()) {
            throw invalid(
                    "The FIXED method requires one ALLOCATION_PERCENTAGES parameter with one value for each target.");
        }
        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode percentage : percentages) {
            total = total.add(positive(JsonNodes.asText(percentage, "")));
        }
        if (total.compareTo(WHOLE) != 0) {
            throw invalid("The ALLOCATION_PERCENTAGES values must add up to 100.");
        }
    }

    private static BigDecimal positive(String text) {
        BigDecimal value = DECIMAL.matcher(text).matches() ? new BigDecimal(text) : BigDecimal.ZERO;
        if (value.signum() == 0) {
            throw invalid("Each ALLOCATION_PERCENTAGES value must be a positive number.");
        }
        return value;
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
