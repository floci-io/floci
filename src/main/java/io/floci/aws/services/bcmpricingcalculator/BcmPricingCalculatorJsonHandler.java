package io.floci.aws.services.bcmpricingcalculator;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.bcmpricingcalculator.model.RateTypePreferences;
import io.floci.aws.services.bcmpricingcalculator.model.WorkloadEstimate;
import io.floci.aws.services.bcmpricingcalculator.model.WorkloadEstimateUsage;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class BcmPricingCalculatorJsonHandler {
    private static final String SERIALIZATION_EXCEPTION = "SerializationException";

    private final BcmPricingCalculatorService service;
    private final ObjectMapper objectMapper;

    @Inject
    public BcmPricingCalculatorJsonHandler(BcmPricingCalculatorService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "CreateWorkloadEstimate" -> create(checked(action, request));
            case "GetWorkloadEstimate" -> get(checked(action, request));
            case "ListWorkloadEstimates" -> list(checked(action, request));
            case "UpdateWorkloadEstimate" -> update(checked(action, request));
            case "DeleteWorkloadEstimate" -> delete(checked(action, request));
            case "BatchCreateWorkloadEstimateUsage" -> batchCreateUsage(checked(action, request));
            case "BatchUpdateWorkloadEstimateUsage" -> batchUpdateUsage(checked(action, request));
            case "BatchDeleteWorkloadEstimateUsage" -> batchDeleteUsage(checked(action, request));
            case "ListWorkloadEstimateUsage" -> listUsage(checked(action, request));
            case "GetPreferences" -> getPreferences(checked(action, request));
            case "UpdatePreferences" -> updatePreferences(checked(action, request));
            case "TagResource" -> tag(checked(action, request));
            case "UntagResource" -> untag(checked(action, request));
            case "ListTagsForResource" -> listTags(checked(action, request));
            default -> Response.status(400).entity(new AwsErrorResponse(
                    "UnknownOperationException", "Unknown operation: AWSBCMPricingCalculator." + action)).build();
        };
    }

    private static JsonNode checked(String action, JsonNode request) {
        BcmPricingCalculatorRequestShapes.check(action, request);
        return request;
    }

    private Response create(JsonNode request) {
        WorkloadEstimate estimate = service.create(text(request, "name"), text(request, "clientToken"),
                text(request, "rateType"), JsonNodes.asTextMap(request.path("tags")));
        return Response.ok(estimateNode(estimate)).build();
    }

    private Response get(JsonNode request) {
        return Response.ok(estimateNode(service.get(text(request, "identifier")))).build();
    }

    private Response list(JsonNode request) {
        PaginatedResult<WorkloadEstimate> page = service.list(period(request, "createdAtFilter"),
                period(request, "expiresAtFilter"), filters(request), maxResults(request), text(request, "nextToken"));
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode items = out.putArray("items");
        page.items().forEach(estimate -> items.add(estimateNode(estimate)));
        return Response.ok(withNextToken(out, page)).build();
    }

    private Response update(JsonNode request) {
        return Response.ok(estimateNode(service.update(text(request, "identifier"), text(request, "name"),
                AwsJsonTimestamp.epochSeconds(request, "expiresAt", SERIALIZATION_EXCEPTION)))).build();
    }

    private Response delete(JsonNode request) {
        service.delete(text(request, "identifier"));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response batchCreateUsage(JsonNode request) {
        List<BcmPricingCalculatorService.UsageInput> entries = new ArrayList<>();
        for (JsonNode item : request.path("usage")) {
            entries.add(new BcmPricingCalculatorService.UsageInput(
                    text(item, "serviceCode"), text(item, "usageType"), text(item, "operation"),
                    text(item, "key"), text(item, "usageAccountId"), text(item, "group"),
                    JsonNodes.doubleValue(item.path("amount")), historicalUsage(item)));
        }
        BcmPricingCalculatorService.UsageBatchResult result = service.batchCreateUsage(
                text(request, "workloadEstimateId"), entries);
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode items = out.putArray("items");
        // The key pairs an entry with its answer here, and no other operation returns it.
        result.items().forEach(item -> items.add(usageNode(item).put("key", item.getKey())));
        return Response.ok(withErrors(out, "key", result.errors())).build();
    }

    private Response batchUpdateUsage(JsonNode request) {
        List<BcmPricingCalculatorService.UsageUpdate> entries = new ArrayList<>();
        for (JsonNode item : request.path("usage")) {
            entries.add(new BcmPricingCalculatorService.UsageUpdate(text(item, "id"), text(item, "group"),
                    item.hasNonNull("amount") ? JsonNodes.doubleValue(item.path("amount")) : null));
        }
        BcmPricingCalculatorService.UsageBatchResult result = service.batchUpdateUsage(
                text(request, "workloadEstimateId"), entries);
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode items = out.putArray("items");
        result.items().forEach(item -> items.add(usageNode(item)));
        return Response.ok(withErrors(out, "id", result.errors())).build();
    }

    private Response batchDeleteUsage(JsonNode request) {
        List<BcmPricingCalculatorService.UsageError> errors = service.batchDeleteUsage(
                text(request, "workloadEstimateId"), JsonNodes.asTexts(request.path("ids")));
        return Response.ok(withErrors(objectMapper.createObjectNode(), "id", errors)).build();
    }

    private Response listUsage(JsonNode request) {
        PaginatedResult<WorkloadEstimateUsage> page = service.listUsage(text(request, "workloadEstimateId"),
                filters(request), maxResults(request), text(request, "nextToken"));
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode items = out.putArray("items");
        page.items().forEach(usage -> items.add(usageNode(usage)));
        return Response.ok(withNextToken(out, page)).build();
    }

    private Response getPreferences(JsonNode request) {
        return Response.ok(preferencesNode(service.preferences())).build();
    }

    private Response updatePreferences(JsonNode request) {
        return Response.ok(preferencesNode(service.updatePreferences(new RateTypePreferences(
                texts(request, "managementAccountRateTypeSelections"),
                texts(request, "memberAccountRateTypeSelections"),
                texts(request, "standaloneAccountRateTypeSelections"))))).build();
    }

    private Response tag(JsonNode request) {
        service.tag(text(request, "arn"), JsonNodes.asTextMap(request.path("tags")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response untag(JsonNode request) {
        service.untag(text(request, "arn"), JsonNodes.asTexts(request.path("tagKeys")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response listTags(JsonNode request) {
        ObjectNode out = objectMapper.createObjectNode();
        ObjectNode tags = out.putObject("tags");
        service.tags(text(request, "arn")).forEach(tags::put);
        return Response.ok(out).build();
    }

    private static ObjectNode withErrors(ObjectNode out, String member,
                                         List<BcmPricingCalculatorService.UsageError> failed) {
        ArrayNode errors = out.putArray("errors");
        failed.forEach(error -> errors.addObject().put(member, error.entry()).put("errorCode", error.errorCode())
                .put("errorMessage", error.errorMessage()));
        return out;
    }

    private static ObjectNode withNextToken(ObjectNode out, PaginatedResult<?> page) {
        if (page.nextToken() != null) {
            out.put("nextToken", page.nextToken());
        }
        return out;
    }

    private static List<ListFilter> filters(JsonNode request) {
        List<ListFilter> filters = new ArrayList<>();
        for (JsonNode filter : request.path("filters")) {
            filters.add(new ListFilter(text(filter, "name"), JsonNodes.asTexts(filter.path("values")),
                    text(filter, "matchOption")));
        }
        return filters;
    }

    private static BcmPricingCalculatorService.Period period(JsonNode request, String field) {
        JsonNode filter = request.path(field);
        return new BcmPricingCalculatorService.Period(
                AwsJsonTimestamp.epochSeconds(filter, "afterTimestamp", SERIALIZATION_EXCEPTION),
                AwsJsonTimestamp.epochSeconds(filter, "beforeTimestamp", SERIALIZATION_EXCEPTION));
    }

    private static Integer maxResults(JsonNode request) {
        return request.hasNonNull("maxResults") ? JsonNodes.intValue(request.path("maxResults")) : null;
    }

    private Map<String, Object> historicalUsage(JsonNode item) {
        return item.hasNonNull("historicalUsage")
                ? objectMapper.convertValue(item.path("historicalUsage"), new TypeReference<Map<String, Object>>() {})
                : null;
    }

    private ObjectNode preferencesNode(RateTypePreferences preferences) {
        ObjectNode out = objectMapper.createObjectNode();
        putTexts(out, "managementAccountRateTypeSelections", preferences.managementAccount());
        putTexts(out, "memberAccountRateTypeSelections", preferences.memberAccount());
        putTexts(out, "standaloneAccountRateTypeSelections", preferences.standaloneAccount());
        return out;
    }

    private static void putTexts(ObjectNode out, String field, List<String> values) {
        if (values != null) {
            ArrayNode array = out.putArray(field);
            values.forEach(array::add);
        }
    }

    private static List<String> texts(JsonNode request, String field) {
        return request.hasNonNull(field) ? JsonNodes.asTexts(request.path(field)) : null;
    }

    private ObjectNode estimateNode(WorkloadEstimate e) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("id", e.getId());
        out.put("name", e.getName());
        out.put("createdAt", EpochSeconds.fromInstant(e.getCreatedAt()));
        out.put("expiresAt", EpochSeconds.fromInstant(e.getExpiresAt()));
        out.put("rateType", e.getRateType());
        out.put("rateTimestamp", EpochSeconds.fromInstant(e.getRateTimestamp()));
        out.put("status", e.getStatus());
        out.put("totalCost", e.getTotalCost());
        out.put("costCurrency", e.getCostCurrency());
        return out;
    }

    private ObjectNode usageNode(WorkloadEstimateUsage u) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("serviceCode", u.getServiceCode());
        out.put("usageType", u.getUsageType());
        out.put("operation", u.getOperation());
        if (u.getLocation() != null) out.put("location", u.getLocation());
        out.put("id", u.getId());
        out.put("usageAccountId", u.getUsageAccountId());
        if (u.getGroup() != null) out.put("group", u.getGroup());
        ObjectNode quantity = out.putObject("quantity");
        quantity.put("unit", u.getUnit());
        quantity.put("amount", u.getAmount());
        out.put("cost", u.getCost());
        out.put("currency", u.getCurrency());
        out.put("status", u.getStatus());
        if (u.getHistoricalUsage() != null) {
            out.set("historicalUsage", objectMapper.valueToTree(u.getHistoricalUsage()));
        }
        return out;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
