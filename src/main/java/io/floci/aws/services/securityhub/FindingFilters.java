package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The conditions a request, an insight or an automation rule puts on findings. A finding meets them when it meets those
 * of every attribute.
 *
 * @see <a href="https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_StringFilter.html">StringFilter</a>
 * @see <a href="https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_MapFilter.html">MapFilter</a>
 */
final class FindingFilters {

    /** Who states the conditions, which decides the attributes, the operators and the sizes. */
    enum Use {
        GET_FINDINGS("AwsSecurityFindingFilters", 10, 20, false),
        INSIGHT("AwsSecurityFindingFilters", Integer.MAX_VALUE, Integer.MAX_VALUE, false),
        AUTOMATION_RULE("AutomationRulesFindingFilters", Integer.MAX_VALUE, 20, true);

        private final String shape;
        private final int maxAttributes;
        private final int maxValues;
        private final boolean contains;

        Use(String shape, int maxAttributes, int maxValues, boolean contains) {
            this.shape = shape;
            this.maxAttributes = maxAttributes;
            this.maxValues = maxValues;
            this.contains = contains;
        }

        private int maxValues(String attribute) {
            return this == AUTOMATION_RULE && HUNDRED_VALUES.contains(attribute) ? 100 : maxValues;
        }
    }

    private static final Set<String> HUNDRED_VALUES = Set.of("AwsAccountId", "GeneratorId", "Title", "ResourceId");
    private static final Set<String> GROUPED_KINDS = Set.of("StringFilterList", "NumberFilterList");
    private static final String KEYWORD = "Keyword";

    /** Where a finding holds an attribute that is neither at its top nor under one of {@link #PARENTS}. */
    private static final Map<String, String> PLACES = Map.ofEntries(
            Map.entry("Type", "Types"),
            Map.entry("RecommendationText", "Remediation.Recommendation.Text"),
            Map.entry("ComplianceAssociatedStandardsId", "Compliance.AssociatedStandards.StandardsId"),
            Map.entry("ComplianceSecurityControlParametersName", "Compliance.SecurityControlParameters.Name"),
            Map.entry("ComplianceSecurityControlParametersValue", "Compliance.SecurityControlParameters.Value"),
            Map.entry("FindingProviderFieldsRelatedFindingsId", "FindingProviderFields.RelatedFindings.Id"),
            Map.entry("FindingProviderFieldsRelatedFindingsProductArn",
                    "FindingProviderFields.RelatedFindings.ProductArn"),
            Map.entry("FindingProviderFieldsSeverityLabel", "FindingProviderFields.Severity.Label"),
            Map.entry("FindingProviderFieldsSeverityOriginal", "FindingProviderFields.Severity.Original"),
            Map.entry("ResourceDetailsOther", "Resources.Details.Other"),
            Map.entry("ResourceOwnerAccountId", "Resources.Owner.Account.Id"),
            Map.entry("ResourceOwnerOrgId", "Resources.Owner.Org.Id"),
            Map.entry("WorkflowState", "WorkflowState"),
            Map.entry("ProductFields", "ProductFields"));

    /** The structures whose members an attribute names by a prefix, the longer prefixes first. */
    private static final List<Map.Entry<String, String>> PARENTS = List.of(
            Map.entry("ResourceAwsEc2Instance", "Resources.Details.AwsEc2Instance."),
            Map.entry("ResourceAwsS3Bucket", "Resources.Details.AwsS3Bucket."),
            Map.entry("ResourceAwsIamAccessKey", "Resources.Details.AwsIamAccessKey."),
            Map.entry("ResourceAwsIamUser", "Resources.Details.AwsIamUser."),
            Map.entry("ResourceContainer", "Resources.Details.Container."),
            Map.entry("Resource", "Resources."),
            Map.entry("ThreatIntelIndicator", "ThreatIntelIndicators."),
            Map.entry("FindingProviderFields", "FindingProviderFields."),
            Map.entry("RelatedFindings", "RelatedFindings."),
            Map.entry("Vulnerabilities", "Vulnerabilities."),
            Map.entry("Compliance", "Compliance."),
            Map.entry("Severity", "Severity."),
            Map.entry("Workflow", "Workflow."),
            Map.entry("Malware", "Malware."),
            Map.entry("Network", "Network."),
            Map.entry("Process", "Process."),
            Map.entry("Note", "Note."));

    private static final Map<String, List<String>> PATHS = paths();

    private final Map<String, Condition> conditions = new TreeMap<>();
    private final StringBuilder scope = new StringBuilder();

    @FunctionalInterface
    private interface Condition {
        boolean matches(List<JsonNode> values, Instant now);
    }

    private FindingFilters() {
    }

    /** Reads {@code filters}, whose shape the request's check has let through. */
    static FindingFilters of(JsonNode filters, Use use) {
        FindingFilters read = new FindingFilters();
        if (filters == null || filters.isNull()) {
            return read;
        }
        if (!filters.isObject() || filters.size() > use.maxAttributes) {
            throw invalid("Filters must contain at most " + use.maxAttributes + " finding attributes.");
        }
        Map<String, JsonNode> attributes = new TreeMap<>();
        filters.properties().forEach(entry -> attributes.put(entry.getKey(), entry.getValue()));
        attributes.forEach((attribute, values) -> read.add(attribute, values, use));
        return read;
    }

    /** Whether findings can be grouped by {@code attribute}. */
    static boolean groups(String attribute) {
        String kind = SecurityHubRequestShapes.filterKinds(Use.INSIGHT.shape).get(attribute);
        return kind != null && !KEYWORD.equals(attribute) && GROUPED_KINDS.contains(kind);
    }

    /** The distinct values a finding has for {@code attribute}, each resource's among them. */
    static Set<String> values(JsonNode finding, String attribute) {
        Set<String> values = new HashSet<>();
        for (JsonNode node : nodes(finding, attribute)) {
            if (node.isString() || node.isNumber()) {
                values.add(JsonNodes.asText(node));
            }
        }
        return values;
    }

    boolean isEmpty() {
        return conditions.isEmpty();
    }

    /** The conditions as text, the same for the same conditions, which ties a page token to them. */
    String scope() {
        return scope.toString();
    }

    boolean matches(JsonNode finding, Instant now) {
        return conditions.entrySet().stream()
                .allMatch(entry -> entry.getValue().matches(nodes(finding, entry.getKey()), now));
    }

    private void add(String attribute, JsonNode values, Use use) {
        String kind = SecurityHubRequestShapes.filterKinds(use.shape).get(attribute);
        if (kind == null || KEYWORD.equals(attribute)) {
            throw invalid("Filter " + attribute + " is not supported.");
        }
        int most = use.maxValues(attribute);
        if (!values.isArray() || values.isEmpty() || values.size() > most) {
            throw invalid(attribute + " must contain " + (most == Integer.MAX_VALUE ? "at least 1 filter value."
                    : "between 1 and " + most + " filter values."));
        }
        conditions.put(attribute, switch (kind) {
            case "StringFilterList" -> strings(attribute, values, use);
            case "MapFilterList" -> maps(attribute, values, use);
            case "NumberFilterList" -> anyOf(values, value -> number(attribute, value));
            case "DateFilterList" -> anyOf(values, value -> date(attribute, value));
            case "IpFilterList" -> anyOf(values, value -> address(attribute, value));
            case "BooleanFilterList" -> anyOf(values, FindingFilters::flag);
            default -> throw invalid("Filter " + attribute + " is not supported.");
        });
        scope.append(':').append(attribute).append(':').append(values);
    }

    private static Condition strings(String attribute, JsonNode values, Use use) {
        List<TextPredicate> predicates = predicates(attribute, values, use);
        return (nodes, now) -> {
            List<String> texts = nodes.stream().filter(JsonNode::isString).map(JsonNodes::asText).toList();
            return !texts.isEmpty() && holds(predicates, predicate -> texts.stream().anyMatch(predicate::test));
        };
    }

    /** A key a finding does not have meets the negative comparisons, which ask that it lacks the value. */
    private static Condition maps(String attribute, JsonNode values, Use use) {
        for (JsonNode value : values) {
            if (!value.hasNonNull("Key")) {
                throw invalid(attribute + " requires a Key.");
            }
        }
        List<TextPredicate> predicates = predicates(attribute, values, use);
        return (nodes, now) -> holds(predicates, predicate -> nodes.stream().map(node -> node.path(predicate.key()))
                .anyMatch(node -> node.isString() && predicate.test(JsonNodes.asText(node))));
    }

    /** One of the positive comparisons has to hold, and every negative one. */
    private static boolean holds(List<TextPredicate> predicates, Predicate<TextPredicate> found) {
        boolean positive = false;
        boolean matched = false;
        for (TextPredicate predicate : predicates) {
            if (predicate.negative()) {
                if (found.test(predicate)) {
                    return false;
                }
            } else {
                positive = true;
                matched |= found.test(predicate);
            }
        }
        return !positive || matched;
    }

    private static List<TextPredicate> predicates(String attribute, JsonNode values, Use use) {
        List<TextPredicate> predicates = new ArrayList<>();
        Set<String> comparisons = new HashSet<>();
        for (JsonNode value : values) {
            String text = JsonNodes.asText(value.path("Value"), "");
            String comparison = JsonNodes.asText(value.path("Comparison"), "EQUALS");
            if (text.isEmpty()) {
                throw invalid(attribute + " requires a nonempty Value.");
            }
            if ("CONTAINS_WORD".equals(comparison) || comparison.endsWith("CONTAINS") && !use.contains) {
                throw invalid(attribute + " does not support the comparison " + comparison + ".");
            }
            comparisons.add(comparison);
            predicates.add(new TextPredicate(JsonNodes.asText(value.path("Key"), ""), text, comparison));
        }
        for (String positive : List.of("CONTAINS", "NOT_CONTAINS")) {
            if (comparisons.contains(positive) && comparisons.size() > 1) {
                throw invalid(attribute + " can combine " + positive + " only with " + positive + ".");
            }
        }
        for (String negative : List.of("NOT_EQUALS", "PREFIX_NOT_EQUALS")) {
            if (comparisons.contains("EQUALS") && comparisons.contains(negative)) {
                throw invalid(attribute + " cannot combine EQUALS with " + negative + ".");
            }
        }
        return predicates;
    }

    private static Condition anyOf(JsonNode values, Function<JsonNode, Condition> read) {
        List<Condition> conditions = new ArrayList<>();
        values.forEach(value -> conditions.add(read.apply(value)));
        return (nodes, now) -> conditions.stream().anyMatch(condition -> condition.matches(nodes, now));
    }

    private static Condition number(String attribute, JsonNode filter) {
        List<Predicate<Double>> bounds = new ArrayList<>();
        filter.properties().forEach(bound -> {
            double limit = JsonNodes.asDouble(bound.getValue(), 0);
            bounds.add(switch (bound.getKey()) {
                case "Gte" -> value -> value >= limit;
                case "Lte" -> value -> value <= limit;
                case "Eq" -> value -> value == limit;
                case "Gt" -> value -> value > limit;
                case "Lt" -> value -> value < limit;
                default -> throw invalid(attribute + " does not support the comparison " + bound.getKey() + ".");
            });
        });
        if (bounds.isEmpty()) {
            throw invalid(attribute + " requires one of Gte, Lte, Eq, Gt and Lt.");
        }
        return (nodes, now) -> nodes.stream().filter(JsonNode::isNumber).map(node -> JsonNodes.asDouble(node, 0))
                .anyMatch(value -> bounds.stream().allMatch(bound -> bound.test(value)));
    }

    private static Condition date(String attribute, JsonNode filter) {
        Instant start = bound(attribute, filter.path("Start"));
        Instant end = bound(attribute, filter.path("End"));
        JsonNode range = filter.path("DateRange");
        if (start == null && end == null && !range.isObject()) {
            throw invalid(attribute + " requires Start, End or DateRange.");
        }
        if (range.isObject() && (!range.hasNonNull("Value") || !range.hasNonNull("Unit"))) {
            throw invalid(attribute + " requires the Value and the Unit of its DateRange.");
        }
        Duration days = range.isObject() ? Duration.ofDays(JsonNodes.asInt(range.path("Value"), 0)) : null;
        boolean older = "OLDER_THAN".equals(JsonNodes.asText(range.path("Comparison"), "WITHIN"));
        return (nodes, now) -> nodes.stream().filter(JsonNode::isString).map(node -> instant(JsonNodes.asText(node)))
                .anyMatch(time -> time != null
                        && (start == null || !time.isBefore(start))
                        && (end == null || !time.isAfter(end))
                        && (days == null || time.isBefore(now.minus(days)) == older));
    }

    private static Instant bound(String attribute, JsonNode bound) {
        if (!bound.isString()) {
            return null;
        }
        Instant time = instant(JsonNodes.asText(bound));
        if (time == null) {
            throw invalid(attribute + " requires ISO 8601 timestamps.");
        }
        return time;
    }

    private static Instant instant(String text) {
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            return null; // a finding's own text need not be a timestamp, and then no date condition matches it
        }
    }

    private static Condition address(String attribute, JsonNode filter) {
        String cidr = JsonNodes.asText(filter.path("Cidr"), "");
        if (CidrCanonicalizer.canonicalize(cidr).isEmpty()) {
            throw invalid(attribute + " requires a Cidr that is a CIDR block.");
        }
        return (nodes, now) -> nodes.stream().filter(JsonNode::isString)
                .anyMatch(node -> CidrCanonicalizer.contains(cidr, JsonNodes.asText(node)));
    }

    /** A finding that does not say it is a sample is not one. */
    private static Condition flag(JsonNode filter) {
        boolean wanted = JsonNodes.asBoolean(filter.path("Value"), false);
        return (nodes, now) -> nodes.stream().anyMatch(node -> JsonNodes.asBoolean(node, false)) == wanted;
    }

    private static List<JsonNode> nodes(JsonNode finding, String attribute) {
        List<JsonNode> found = new ArrayList<>();
        collect(finding, PATHS.get(attribute), 0, found);
        return found;
    }

    private static void collect(JsonNode node, List<String> path, int index, List<JsonNode> found) {
        if (node.isArray()) {
            node.forEach(element -> collect(element, path, index, found));
        } else if (index < path.size()) {
            collect(node.path(path.get(index)), path, index + 1, found);
        } else if (!node.isMissingNode() && !node.isNull()) {
            found.add(node);
        }
    }

    private static Map<String, List<String>> paths() {
        Map<String, List<String>> paths = new HashMap<>();
        for (String attribute : SecurityHubRequestShapes.filterKinds(Use.INSIGHT.shape).keySet()) {
            String place = PLACES.get(attribute);
            if (place == null) {
                place = PARENTS.stream().filter(parent -> attribute.startsWith(parent.getKey())).findFirst()
                        .map(parent -> parent.getValue() + attribute.substring(parent.getKey().length()))
                        .orElse(attribute);
            }
            paths.put(attribute, List.of(place.split("\\.")));
        }
        return paths;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }

    private record TextPredicate(String key, String value, String comparison) {

        boolean negative() {
            return comparison.contains("NOT_");
        }

        /** Whether {@code text} is what the comparison names, which a negative one asks not to find. */
        boolean test(String text) {
            return switch (comparison) {
                case "PREFIX", "PREFIX_NOT_EQUALS" -> text.startsWith(value);
                case "CONTAINS", "NOT_CONTAINS" -> text.contains(value);
                default -> text.equals(value);
            };
        }
    }
}
