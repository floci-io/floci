package io.floci.aws.services.budgets;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The spend of a budget in its current period, for the budgets that follow what each principal spends. Floci has no
 * billing usage, so no principal ever has spend, and a budget's total is the actual spend stored with it.
 */
final class BudgetSpend {
    static final String IAM_PRINCIPAL = "IAM_PRINCIPAL";
    private static final Set<String> METRICS = Set.of("PublicOnDemandCost", "EstimatedContractedCost");
    private static final Set<String> ATTRIBUTIONS = Set.of("IDENTITY_CENTER_USER", IAM_PRINCIPAL);
    private static final int MAX_FILTER_PRINCIPALS = 20;
    /** The end AWS gives a budget that names none. */
    private static final long DEFAULT_END = Instant.parse("2087-06-15T00:00:00Z").toEpochMilli();
    private static final Pattern EPOCH_SECONDS = Pattern.compile("\\d{1,18}");
    private static final Pattern USER_ID = Pattern.compile(
            "^([0-9a-f]{10}-)?[A-Fa-f0-9]{8}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{12}$");
    private static final Pattern PRINCIPAL_ARN = Pattern.compile("^arn:" + AwsArnUtils.PARTITION_REGEX
            + ":(iam::[0-9]{12}:(root|(role|user)/([\\x21-\\x7E]{1,510}/)?[A-Za-z0-9+=,.@_-]{1,64})"
            + "|sts::[0-9]{12}:(assumed-role/[A-Za-z0-9+=,.@_-]{1,64}/[A-Za-z0-9+=,.@_-]{2,64}"
            + "|federated-user/[A-Za-z0-9+=,.@_-]{2,32}))$");

    private final ObjectMapper objectMapper;

    BudgetSpend(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Whether AWS reports spend for the budget: a COST budget with one of the two on-demand cost metrics. */
    static boolean isReported(JsonNode budget) {
        String metric = text(budget.path("Metrics").path(0));
        return metric != null && METRICS.contains(metric) && "COST".equals(text(budget, "BudgetType"));
    }

    /** The kind of principal whose spend counts toward the budget, null when it names none. */
    static String attribution(JsonNode budget) {
        return text(budget.path("SpendAttributions").path(0));
    }

    static void validateBudget(JsonNode budget) {
        JsonNode attributions = budget.path("SpendAttributions");
        if (isSet(attributions) && (!attributions.isArray() || attributions.size() != 1
                || attribution(budget) == null || !ATTRIBUTIONS.contains(attribution(budget)))) {
            throw BudgetsService.invalid("SpendAttributions must contain exactly one of IDENTITY_CENTER_USER or IAM_PRINCIPAL.");
        }
        JsonNode dimensions = budget.path("BudgetLimitDimensions");
        if (isSet(dimensions)) {
            if (!dimensions.isArray() || dimensions.size() > 1) {
                throw BudgetsService.invalid("BudgetLimitDimensions must contain at most one dimension.");
            }
            if (!dimensions.isEmpty()) {
                requireAttributionKey(budget, dimensions.get(0), "BudgetLimitDimensions");
            }
        }
    }

    /** What DescribeBudgetSpend answers, without the rows. */
    ObjectNode describe(JsonNode budget, JsonNode request, Instant now) {
        if (!isReported(budget)) {
            throw BudgetsService.invalid("Budget spend is available only for COST budgets that use the PublicOnDemandCost or "
                    + "EstimatedContractedCost metric.");
        }
        JsonNode groupBy = groupBy(budget, request.path("GroupBy"));
        checkFilter(budget, request.path("FilterExpression"));
        ObjectNode response = objectMapper.createObjectNode();
        addBudgetMembers(response, budget, now);
        response.set("GroupDefinitions", groupBy.deepCopy());
        return response;
    }

    /**
     * The rows of a described spend: the total of a budget with a single limit, none for a budget of principals. A
     * request that filters by principal totals only theirs, which is nothing.
     */
    ArrayNode rows(JsonNode budget, JsonNode described, JsonNode request) {
        ArrayNode rows = objectMapper.createArrayNode();
        if (described.path("GroupDefinitions").isEmpty()) {
            ObjectNode row = rows.addObject();
            row.putArray("Keys");
            JsonNode spend = isSet(request.path("FilterExpression")) ? noSpend(budget) : totalSpend(budget);
            row.set("Spend", spend);
            row.put("LimitStatus", limitStatus(spend, described.path("BudgetLimit")));
        }
        return rows;
    }

    /** One principal's spend in one budget. */
    ObjectNode describeForPrincipal(JsonNode budget, String principalId, Instant now) {
        ObjectNode item = objectMapper.createObjectNode();
        item.put("BudgetName", text(budget, "BudgetName"));
        addBudgetMembers(item, budget, now);
        ArrayNode keys = item.putArray("Keys");
        if (!budget.path("BudgetLimitDimensions").isEmpty()) {
            keys.add(principalId);
        }
        JsonNode spend = noSpend(budget);
        item.set("Spend", spend);
        item.put("LimitStatus", limitStatus(spend, item.path("BudgetLimit")));
        return item;
    }

    /** The budget as the describe operations return it: AWS adds a summary to the budgets it reports spend for. */
    JsonNode withSummary(JsonNode budget) {
        if (!isReported(budget)) {
            return budget;
        }
        ObjectNode result = (ObjectNode) budget.deepCopy();
        ObjectNode summary = result.putObject("SpendSummary");
        summary.set("TotalSpend", totalSpend(budget));
        if (budget.has("LastUpdatedTime")) {
            summary.set("LastUpdatedTime", budget.get("LastUpdatedTime"));
        }
        if (!budget.path("BudgetLimitDimensions").isEmpty()) {
            summary.put("LimitsReached", 0);
            summary.put("PrincipalsWithSpend", 0);
        }
        return result;
    }

    static String requirePrincipalType(JsonNode principal) {
        String type = text(principal, "Type");
        if (type == null || !ATTRIBUTIONS.contains(type)) {
            throw BudgetsService.invalid("Principal Type must be IDENTITY_CENTER_USER or IAM_PRINCIPAL.");
        }
        return type;
    }

    static String requirePrincipalId(JsonNode principal, String type) {
        String id = text(principal, "Id");
        Pattern pattern = IAM_PRINCIPAL.equals(type) ? PRINCIPAL_ARN : USER_ID;
        if (id == null || id.length() > 2048 || !pattern.matcher(id).matches()) {
            throw BudgetsService.invalid("Principal Id is invalid for the principal type " + type + ".");
        }
        return id;
    }

    /**
     * The budget's period that holds {@code now}, in calendar units of UTC, cut to the budget's own start and end. A
     * budget that has not started has its first period, one that has ended its last. A CUSTOM budget has one period.
     */
    ObjectNode currentPeriod(JsonNode budget, Instant now) {
        Long start = millis(budget.path("TimePeriod").path("Start"));
        long end = end(budget);
        ObjectNode result = objectMapper.createObjectNode();
        String unit = text(budget, "TimeUnit");
        if ("CUSTOM".equals(unit)) {
            if (start != null) {
                putTimestamp(result, "Start", start);
            }
            putTimestamp(result, "End", end);
            return result;
        }
        LocalDate day = Instant.ofEpochMilli(currentMoment(budget, now)).atOffset(ZoneOffset.UTC).toLocalDate();
        LocalDate first = switch (unit) {
            case "DAILY" -> day;
            case "QUARTERLY" -> LocalDate.of(day.getYear(), day.getMonth().firstMonthOfQuarter(), 1);
            case "ANNUALLY" -> day.withDayOfYear(1);
            default -> day.withDayOfMonth(1);
        };
        LocalDate next = switch (unit) {
            case "DAILY" -> first.plusDays(1);
            case "QUARTERLY" -> first.plusMonths(3);
            case "ANNUALLY" -> first.plusYears(1);
            default -> first.plusMonths(1);
        };
        long from = startOf(first);
        putTimestamp(result, "Start", start == null ? from : Math.max(from, start));
        putTimestamp(result, "End", Math.min(startOf(next), end));
        return result;
    }

    /** Now, held within the budget's own start and end, in epoch milliseconds. */
    private static long currentMoment(JsonNode budget, Instant now) {
        Long start = millis(budget.path("TimePeriod").path("Start"));
        long moment = Math.min(now.toEpochMilli(), end(budget) - 1);
        return start == null ? moment : Math.max(moment, start);
    }

    private static long end(JsonNode budget) {
        Long end = millis(budget.path("TimePeriod").path("End"));
        return end == null ? DEFAULT_END : end;
    }

    private void addBudgetMembers(ObjectNode target, JsonNode budget, Instant now) {
        JsonNode limit = currentLimit(budget, now);
        if (limit != null) {
            target.set("BudgetLimit", limit.deepCopy());
        }
        JsonNode dimensions = budget.path("BudgetLimitDimensions");
        if (!dimensions.isEmpty()) {
            target.set("BudgetLimitDimensions", dimensions.deepCopy());
        }
        target.set("TimePeriod", currentPeriod(budget, now));
        if (budget.has("LastUpdatedTime")) {
            target.set("LastUpdatedTime", budget.get("LastUpdatedTime"));
        }
    }

    /** The fixed limit, or the planned one of the current period: the latest begun, the first when none has. */
    private static JsonNode currentLimit(JsonNode budget, Instant now) {
        JsonNode fixed = budget.path("BudgetLimit");
        if (fixed.isObject()) {
            return fixed;
        }
        NavigableMap<Long, JsonNode> planned = new TreeMap<>();
        for (Map.Entry<String, JsonNode> limit : budget.path("PlannedBudgetLimits").properties()) {
            if (EPOCH_SECONDS.matcher(limit.getKey()).matches()) {
                planned.put(Long.parseLong(limit.getKey()), limit.getValue());
            }
        }
        if (planned.isEmpty()) {
            return null;
        }
        Map.Entry<Long, JsonNode> begun = planned.floorEntry(Math.floorDiv(currentMoment(budget, now), 1000L));
        return (begun == null ? planned.firstEntry() : begun).getValue();
    }

    private JsonNode groupBy(JsonNode budget, JsonNode groupBy) {
        if (!isSet(groupBy) || groupBy.isArray() && groupBy.isEmpty()) {
            JsonNode dimensions = budget.path("BudgetLimitDimensions");
            return dimensions.isArray() ? dimensions : objectMapper.createArrayNode();
        }
        if (!groupBy.isArray() || groupBy.size() > 1) {
            throw BudgetsService.invalid("GroupBy must contain at most one entry.");
        }
        requireAttributionKey(budget, groupBy.get(0), "GroupBy");
        return groupBy;
    }

    private static void checkFilter(JsonNode budget, JsonNode filter) {
        if (!isSet(filter)) {
            return;
        }
        JsonNode dimensions = filter.path("Dimensions");
        if (!dimensions.isObject() || filter.size() != 1) {
            throw BudgetsService.invalid("FilterExpression must contain one Dimensions clause.");
        }
        String attribution = attribution(budget);
        if (attribution == null || !attribution.equals(text(dimensions, "Key"))) {
            throw BudgetsService.invalid("The FilterExpression key must be the budget's SpendAttributions value.");
        }
        JsonNode options = dimensions.path("MatchOptions");
        if (isSet(options) && (options.size() != 1 || !"EQUALS".equals(text(options.path(0))))) {
            throw BudgetsService.invalid("FilterExpression supports only the EQUALS match option.");
        }
        JsonNode values = dimensions.path("Values");
        if (!values.isArray() || values.isEmpty() || values.size() > MAX_FILTER_PRINCIPALS) {
            throw BudgetsService.invalid("FilterExpression must contain 1 to " + MAX_FILTER_PRINCIPALS + " principal IDs.");
        }
        for (JsonNode value : values) {
            if (text(value) == null) {
                throw BudgetsService.invalid("FilterExpression values must be strings.");
            }
        }
    }

    private static void requireAttributionKey(JsonNode budget, JsonNode definition, String field) {
        String attribution = attribution(budget);
        if (!"DIMENSION".equals(text(definition, "Type"))) {
            throw BudgetsService.invalid(field + " Type must be DIMENSION.");
        }
        if (attribution == null || !attribution.equals(text(definition, "Key"))) {
            throw BudgetsService.invalid("The " + field + " key must be the budget's SpendAttributions value.");
        }
    }

    private JsonNode totalSpend(JsonNode budget) {
        JsonNode actual = budget.path("CalculatedSpend").path("ActualSpend");
        return actual.isObject() ? actual.deepCopy() : noSpend(budget);
    }

    private ObjectNode noSpend(JsonNode budget) {
        String unit = text(budget.path("CalculatedSpend").path("ActualSpend"), "Unit");
        return objectMapper.createObjectNode().put("Amount", "0").put("Unit", unit == null ? "USD" : unit);
    }

    private static String limitStatus(JsonNode spend, JsonNode limit) {
        BigDecimal amount = amount(limit);
        return amount != null && amount(spend) != null && amount(spend).compareTo(amount) >= 0
                ? "LIMIT_REACHED" : "WITHIN_LIMIT";
    }

    private static BigDecimal amount(JsonNode spend) {
        String amount = text(spend, "Amount");
        try {
            return amount == null ? null : new BigDecimal(amount);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long millis(JsonNode timestamp) {
        return timestamp.isNumber() ? Math.round(JsonNodes.asDouble(timestamp, 0.0) * 1000) : null;
    }

    /** Writes epoch seconds, with a fraction only when the time has one. */
    private static void putTimestamp(ObjectNode target, String field, long millis) {
        if (millis % 1000 == 0) {
            target.put(field, millis / 1000);
        } else {
            target.put(field, millis / 1000.0);
        }
    }

    private static long startOf(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    }

    private static boolean isSet(JsonNode node) {
        return !node.isMissingNode() && !node.isNull();
    }

    private static String text(JsonNode node, String field) {
        return text(node.path(field));
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.stringValue(null) : null;
    }
}
