package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.JsonNumberCoercion;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.cloudtrail.model.AdvancedEventSelector;
import io.floci.aws.services.cloudtrail.model.DataResource;
import io.floci.aws.services.cloudtrail.model.EventSelector;
import io.floci.aws.services.cloudtrail.model.Trail;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@ApplicationScoped
public class CloudTrailJsonHandler {

    /** {@code LookupEvents} returns at most 50 events a page, whatever {@code MaxResults} asks for. */
    private static final int MAX_LOOKUP_EVENTS = 50;
    private static final Set<String> READ_ONLY_VALUES = Set.of("true", "false");

    private final CloudTrailService service;
    private final ObjectMapper mapper;
    private final CloudTrailApiEvents events;

    @Inject
    public CloudTrailJsonHandler(CloudTrailService service, ObjectMapper mapper, CloudTrailApiEvents events) {
        this.service = service;
        this.mapper = mapper;
        this.events = events;
    }

    /** Runs the call and records it in the trails that select it, as answered or as failed. */
    public Response handle(String action, JsonNode request, String region, String authorization) throws Exception {
        long occurredAt = System.currentTimeMillis();
        Response response;
        try {
            response = handle(action, request, region);
        } catch (AwsException e) {
            events.record(action, request, region, authorization, occurredAt, null, e.getErrorCode(),
                    e.getMessage());
            throw e;
        }
        events.record(action, request, region, authorization, occurredAt, response, null, null);
        return response;
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        return switch (action) {
            case "CreateTrail" -> createTrail(request, region);
            case "DescribeTrails" -> describeTrails(request, region);
            case "GetTrail" -> getTrail(request, region);
            case "DeleteTrail" -> deleteTrail(request, region);
            case "UpdateTrail" -> updateTrail(request, region);
            case "PutEventSelectors" -> putEventSelectors(request, region);
            case "GetEventSelectors" -> getEventSelectors(request, region);
            case "StartLogging" -> startLogging(request, region);
            case "StopLogging" -> stopLogging(request, region);
            case "GetTrailStatus" -> getTrailStatus(request, region);
            case "LookupEvents" -> lookupEvents(request, region);
            case "ListTrails" -> listTrails(request, region);
            case "AddTags" -> addTags(request);
            case "RemoveTags" -> removeTags(request);
            case "ListTags" -> listTags(request);
            default -> throw new AwsException(
                    "InvalidAction", "Could not find operation " + action, 400);
        };
    }

    private Response createTrail(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("Name"), null);
        String s3BucketName = JsonNodes.asText(req.path("S3BucketName"), null);
        String s3KeyPrefix = req.has("S3KeyPrefix") ? JsonNodes.asText(req.path("S3KeyPrefix"), null) : null;
        String snsTopicArn = req.has("SnsTopicARN") ? JsonNodes.asText(req.path("SnsTopicARN"), null)
                : req.has("SnsTopicName") ? JsonNodes.asText(req.path("SnsTopicName"), null) : null;
        boolean includeGlobal = JsonNodes.asBoolean(req.path("IncludeGlobalServiceEvents"), true);
        boolean isMultiRegion = JsonNodes.asBoolean(req.path("IsMultiRegionTrail"), false);
        boolean enableLogFileValidation = JsonNodes.asBoolean(req.path("EnableLogFileValidation"), false);
        boolean isOrganizationTrail = JsonNodes.asBoolean(req.path("IsOrganizationTrail"), false);

        Map<String, String> tags = parseTagsList(req.path("TagsList"));

        Trail trail = service.createTrail(region, name, s3BucketName, s3KeyPrefix, snsTopicArn,
                includeGlobal, isMultiRegion, enableLogFileValidation, isOrganizationTrail, tags,
                textOrNull(req, "KmsKeyId"), textOrNull(req, "CloudWatchLogsLogGroupArn"),
                textOrNull(req, "CloudWatchLogsRoleArn"), recursiveLogging(req));

        ObjectNode resp = mapper.createObjectNode();
        resp.put("Name", trail.name());
        resp.put("S3BucketName", trail.s3BucketName());
        if (trail.s3KeyPrefix() != null) resp.put("S3KeyPrefix", trail.s3KeyPrefix());
        if (trail.snsTopicArn() != null) {
            resp.put("SnsTopicARN", trail.snsTopicArn());
            resp.put("SnsTopicName", trail.snsTopicArn());
        }
        resp.put("IncludeGlobalServiceEvents", trail.includeGlobalServiceEvents());
        resp.put("IsMultiRegionTrail", trail.isMultiRegionTrail());
        resp.put("TrailARN", trail.trailArn());
        resp.put("LogFileValidationEnabled", trail.logFileValidationEnabled());
        resp.put("IsOrganizationTrail", trail.isOrganizationTrail());
        resp.put("RecursiveLogging", trail.recursiveLogging());
        putIfSet(resp, "KmsKeyId", trail.kmsKeyId());
        putIfSet(resp, "CloudWatchLogsLogGroupArn", trail.cloudWatchLogsLogGroupArn());
        putIfSet(resp, "CloudWatchLogsRoleArn", trail.cloudWatchLogsRoleArn());
        return Response.ok(resp).build();
    }

    private Response deleteTrail(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("Name"), null);
        service.deleteTrail(region, name);
        return Response.ok(mapper.createObjectNode()).build();
    }

    /**
     * RecursiveLogging when the request sets it, read before the trail is stored: a value that names no boolean is
     * refused as AWS's JSON deserializers refuse one, with a {@code SerializationException}.
     */
    private static Boolean recursiveLogging(JsonNode req) {
        return req.hasNonNull("RecursiveLogging") ? JsonBooleanCoercion.fromJson(req.get("RecursiveLogging"),
                "NUMBER_VALUE can not be converted to a Boolean") : null;
    }

    /** The member's text when present (an empty string included: UpdateTrail uses it to clear a setting). */
    private static String textOrNull(JsonNode req, String field) {
        return req.has(field) && !req.get(field).isNull() ? JsonNodes.asText(req.get(field)) : null;
    }

    private static void putIfSet(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    private Response updateTrail(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("Name"), null);
        String s3BucketName = req.has("S3BucketName") ? JsonNodes.asText(req.path("S3BucketName"), null) : null;
        String s3KeyPrefix = req.has("S3KeyPrefix") ? JsonNodes.asText(req.path("S3KeyPrefix"), null) : null;
        String snsTopicName = req.has("SnsTopicARN") ? JsonNodes.asText(req.path("SnsTopicARN"), null)
                : req.has("SnsTopicName") ? JsonNodes.asText(req.path("SnsTopicName"), null) : null;
        Boolean includeGlobal = req.has("IncludeGlobalServiceEvents")
                ? JsonNodes.asBoolean(req.path("IncludeGlobalServiceEvents"), false) : null;
        Boolean isMultiRegion = req.has("IsMultiRegionTrail")
                ? JsonNodes.asBoolean(req.path("IsMultiRegionTrail"), false) : null;
        Boolean enableLogFileValidation = req.has("EnableLogFileValidation")
                ? JsonNodes.asBoolean(req.path("EnableLogFileValidation"), false) : null;
        Boolean isOrganizationTrail = req.has("IsOrganizationTrail")
                ? JsonNodes.asBoolean(req.path("IsOrganizationTrail"), false) : null;

        Trail trail = service.updateTrail(region, name, s3BucketName, s3KeyPrefix, snsTopicName,
                includeGlobal, isMultiRegion, enableLogFileValidation, isOrganizationTrail,
                textOrNull(req, "KmsKeyId"), textOrNull(req, "CloudWatchLogsLogGroupArn"),
                textOrNull(req, "CloudWatchLogsRoleArn"), recursiveLogging(req));

        ObjectNode resp = mapper.createObjectNode();
        resp.put("Name", trail.name());
        resp.put("S3BucketName", trail.s3BucketName());
        if (trail.s3KeyPrefix() != null) resp.put("S3KeyPrefix", trail.s3KeyPrefix());
        if (trail.snsTopicArn() != null) {
            resp.put("SnsTopicARN", trail.snsTopicArn());
            resp.put("SnsTopicName", trail.snsTopicArn());
        }
        resp.put("IncludeGlobalServiceEvents", trail.includeGlobalServiceEvents());
        resp.put("IsMultiRegionTrail", trail.isMultiRegionTrail());
        resp.put("TrailARN", trail.trailArn());
        resp.put("LogFileValidationEnabled", trail.logFileValidationEnabled());
        resp.put("IsOrganizationTrail", trail.isOrganizationTrail());
        resp.put("RecursiveLogging", trail.recursiveLogging());
        putIfSet(resp, "KmsKeyId", trail.kmsKeyId());
        putIfSet(resp, "CloudWatchLogsLogGroupArn", trail.cloudWatchLogsLogGroupArn());
        putIfSet(resp, "CloudWatchLogsRoleArn", trail.cloudWatchLogsRoleArn());
        return Response.ok(resp).build();
    }

    private Response describeTrails(JsonNode req, String region) {
        List<String> nameList = extractStringList(req, "trailNameList");
        boolean includeShadowTrails = JsonNodes.asBoolean(req.path("includeShadowTrails"), true);
        List<Trail> trails = service.describeTrails(region, nameList, includeShadowTrails);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("trailList", mapper.valueToTree(trails));
        return Response.ok(resp).build();
    }

    private Response getTrail(JsonNode req, String region) {
        Trail trail = service.describeTrail(region, JsonNodes.asText(req.path("Name"), null));
        ObjectNode resp = mapper.createObjectNode();
        resp.set("Trail", mapper.valueToTree(trail));
        return Response.ok(resp).build();
    }

    private Response putEventSelectors(JsonNode req, String region) {
        String trailName = JsonNodes.asText(req.path("TrailName"), null);
        boolean hasBasic = req.has("EventSelectors") && req.path("EventSelectors").isArray()
                && !req.path("EventSelectors").isEmpty();
        boolean hasAdvanced = req.has("AdvancedEventSelectors") && req.path("AdvancedEventSelectors").isArray()
                && !req.path("AdvancedEventSelectors").isEmpty();
        if (hasBasic && hasAdvanced) {
            throw new AwsException("InvalidEventSelectorsException",
                    "EventSelectors and AdvancedEventSelectors are mutually exclusive on a single trail.", 400);
        }

        ObjectNode resp = mapper.createObjectNode();
        Trail trail = trailName != null ? firstTrail(service.describeTrails(region, List.of(trailName))) : null;
        if (trail != null) {
            resp.put("TrailARN", trail.trailArn());
        }

        if (hasAdvanced) {
            List<AdvancedEventSelector> advanced =
                    CloudTrailSelectorJson.parseAdvancedEventSelectors(req.path("AdvancedEventSelectors"));
            List<AdvancedEventSelector> stored = service.putAdvancedEventSelectors(region, trailName, advanced);
            resp.set("AdvancedEventSelectors", mapper.valueToTree(stored));
        } else {
            List<EventSelector> selectors = parseEventSelectors(req.path("EventSelectors"));
            List<EventSelector> stored = service.putEventSelectors(region, trailName, selectors);
            resp.set("EventSelectors", mapper.valueToTree(stored));
        }
        return Response.ok(resp).build();
    }

    private Response getEventSelectors(JsonNode req, String region) {
        String trailName = JsonNodes.asText(req.path("TrailName"), null);
        List<AdvancedEventSelector> advancedSelectors = service.getAdvancedEventSelectors(region, trailName);

        ObjectNode resp = mapper.createObjectNode();
        Trail trail = trailName != null ? firstTrail(service.describeTrails(region, List.of(trailName))) : null;
        if (trail != null) {
            resp.put("TrailARN", trail.trailArn());
        }
        if (!advancedSelectors.isEmpty()) {
            resp.set("AdvancedEventSelectors", mapper.valueToTree(advancedSelectors));
        } else {
            List<EventSelector> selectors = service.getEventSelectors(region, trailName);
            resp.set("EventSelectors", mapper.valueToTree(selectors));
        }
        return Response.ok(resp).build();
    }

    private Response listTrails(JsonNode req, String region) {
        List<CloudTrailService.TrailInfo> trails = service.listTrails(region);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("Trails", mapper.valueToTree(trails));
        return Response.ok(resp).build();
    }

    private Response startLogging(JsonNode req, String region) {
        String trailName = JsonNodes.asText(req.path("Name"), null);
        service.startLogging(region, trailName);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response stopLogging(JsonNode req, String region) {
        String trailName = JsonNodes.asText(req.path("Name"), null);
        service.stopLogging(region, trailName);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response getTrailStatus(JsonNode req, String region) {
        String trailName = JsonNodes.asText(req.path("Name"), null);
        CloudTrailService.TrailStatus status = service.getTrailStatus(region, trailName);

        ObjectNode resp = mapper.createObjectNode();
        resp.put("IsLogging", status.logging());
        if (status.startLoggingTime() != null) {
            resp.put("StartLoggingTime", EpochSeconds.fromMillis(status.startLoggingTime()));
        }
        if (status.latestDeliveryTime() != null) {
            resp.put("LatestDeliveryTime", EpochSeconds.fromMillis(status.latestDeliveryTime()));
        }
        if (status.latestDeliveryError() != null) {
            resp.put("LatestDeliveryError", status.latestDeliveryError());
        }
        if (status.stopLoggingTime() != null) {
            resp.put("StopLoggingTime", EpochSeconds.fromMillis(status.stopLoggingTime()));
        }
        return Response.ok(resp).build();
    }

    private Response lookupEvents(JsonNode req, String region) {
        Integer maxResults = validateMaxResults(req.path("MaxResults"));
        CloudTrailEventHistory.LookupAttribute attribute = lookupAttribute(req.path("LookupAttributes"));
        Instant startTime = AwsJsonTimestamp.epochSeconds(req, "StartTime", "SerializationException");
        Instant endTime = AwsJsonTimestamp.epochSeconds(req, "EndTime", "SerializationException");
        if (startTime != null && endTime != null && startTime.isAfter(endTime)) {
            throw new AwsException("InvalidTimeRangeException", "The start time precedes the end time.", 400);
        }
        boolean insights = insightCategory(req.path("EventCategory"));
        // Floci records no Insights events, so the insight category always holds none.
        PaginatedResult<CloudTrailEventHistory.HistoryEvent> page = Pagination.paginate(
                insights ? List.of() : service.lookupEvents(region, attribute, startTime, endTime),
                event -> String.format("%019d", Long.MAX_VALUE - event.sequence()),
                maxResults == null ? MAX_LOOKUP_EVENTS : Math.min(maxResults, MAX_LOOKUP_EVENTS),
                textOrNull(req, "NextToken"), lookupNamespace(region, attribute, startTime, endTime, insights),
                token -> new AwsException("InvalidNextTokenException", "Can't decrypt marker", 400));
        ObjectNode resp = mapper.createObjectNode();
        ArrayNode events = resp.putArray("Events");
        for (CloudTrailEventHistory.HistoryEvent event : page.items()) {
            ObjectNode record = event.record();
            ObjectNode out = events.addObject();
            out.put("EventId", JsonNodes.asText(record.path("eventID")));
            out.put("EventName", JsonNodes.asText(record.path("eventName")));
            out.put("ReadOnly", JsonNodes.asText(record.path("readOnly")));
            out.put("AccessKeyId", JsonNodes.asText(record.path("userIdentity").path("accessKeyId")));
            out.put("EventTime", EpochSeconds.fromMillis(event.eventTime().toEpochMilli()));
            out.put("EventSource", JsonNodes.asText(record.path("eventSource")));
            out.put("Username", JsonNodes.asText(record.path("userIdentity").path("userName")));
            out.putArray("Resources");
            out.put("CloudTrailEvent", record.toString());
        }
        if (page.nextToken() != null) {
            resp.put("NextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    /**
     * A token pages only the lookup that issued it: AWS requires the same parameters with it, and
     * a token reused for another filter, time range or region is refused rather than read as a
     * position in a different list.
     */
    private static String lookupNamespace(String region, CloudTrailEventHistory.LookupAttribute attribute,
                                          Instant startTime, Instant endTime, boolean insights) {
        return "lookup-events:" + Integer.toHexString(Objects.hash(region, attribute, startTime, endTime, insights));
    }

    /** {@code EventCategory} has one value, {@code insight}; omitted, the lookup reads management events. */
    private static boolean insightCategory(JsonNode category) {
        if (category.isMissingNode() || category.isNull()) {
            return false;
        }
        if (!category.isString()) {
            throw notConvertible(category, "a String");
        }
        if (!"insight".equals(JsonNodes.asText(category))) {
            throw new AwsException("InvalidEventCategoryException", "Invalid event category specified.", 400);
        }
        return true;
    }

    /** AWS takes at most one lookup attribute, keyed by one of the documented names. */
    private static CloudTrailEventHistory.LookupAttribute lookupAttribute(JsonNode attributes) {
        if (attributes.isMissingNode() || attributes.isNull()) {
            return null;
        }
        if (!attributes.isArray()) {
            throw notConvertible(attributes, "a list");
        }
        if (attributes.isEmpty()) {
            return null;
        }
        if (attributes.size() > 1) {
            throw new AwsException("InvalidLookupAttributesException",
                    "You cannot specify more than one lookup attribute.", 400);
        }
        JsonNode attribute = attributes.get(0);
        if (!attribute.isObject()) {
            throw notConvertible(attribute, "a structure");
        }
        JsonNode key = attribute.path("AttributeKey");
        JsonNode value = attribute.path("AttributeValue");
        if (!key.isString() || !CloudTrailEventHistory.LOOKUP_ATTRIBUTE_KEYS.contains(JsonNodes.asText(key))) {
            throw new AwsException("InvalidLookupAttributesException",
                    "Lookup attribute key cannot be null or empty.", 400);
        }
        if (!value.isString() || JsonNodes.asText(value).isEmpty()
                || "ReadOnly".equals(JsonNodes.asText(key)) && !READ_ONLY_VALUES.contains(JsonNodes.asText(value))) {
            throw new AwsException("InvalidLookupAttributesException", "Lookup attribute key is invalid", 400);
        }
        return new CloudTrailEventHistory.LookupAttribute(JsonNodes.asText(key), JsonNodes.asText(value));
    }

    /** The {@code SerializationException} AWS answers for a member of the wrong JSON type. */
    private static AwsException notConvertible(JsonNode node, String target) {
        if (node.isObject()) {
            return serialization("Start of structure or map found where not expected.");
        }
        if (node.isArray()) {
            return serialization("Start of list found where not expected");
        }
        String kind = node.isString() ? "STRING_VALUE" : node.isBoolean()
                ? (node.booleanValue() ? "TRUE_VALUE" : "FALSE_VALUE") : "NUMBER_VALUE";
        return serialization(kind + " can not be converted to " + target);
    }

    /** An omitted or null {@code MaxResults} is optional and takes the service default. */
    private static Integer validateMaxResults(JsonNode maxResults) {
        if (maxResults.isMissingNode() || maxResults.isNull()) {
            return null;
        }
        if (!maxResults.isNumber()) {
            throw notConvertible(maxResults, "an Integer");
        }
        int value = JsonNumberCoercion.truncateAndClampToInt(maxResults);
        if (value < 1) {
            throw invalidMaxResults(value);
        }
        return value;
    }

    private static AwsException invalidMaxResults(int value) {
        return new AwsException("InvalidMaxResultsException",
                "A max results value of " + value + " is invalid. Specify max results between 1 and 1000.", 400);
    }

    private static AwsException serialization(String message) {
        return new AwsException("SerializationException", message, 400);
    }

    private Response addTags(JsonNode req) {
        String resourceId = JsonNodes.asText(req.path("ResourceId"), null);
        service.addTags(resourceId, parseTagsList(req.path("TagsList")));
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response removeTags(JsonNode req) {
        String resourceId = JsonNodes.asText(req.path("ResourceId"), null);
        List<String> keys = new ArrayList<>(parseTagsList(req.path("TagsList")).keySet());
        service.removeTags(resourceId, keys);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response listTags(JsonNode req) {
        List<String> resourceIdList = extractStringList(req, "ResourceIdList");
        ObjectNode resp = mapper.createObjectNode();
        ArrayNode resourceTagList = resp.putArray("ResourceTagList");
        for (String resourceId : resourceIdList) {
            Map<String, String> tags = service.listTags(resourceId);
            ObjectNode entry = resourceTagList.addObject();
            entry.put("ResourceId", resourceId);
            ArrayNode tagsList = entry.putArray("TagsList");
            tags.forEach((k, v) -> {
                ObjectNode tag = tagsList.addObject().put("Key", k);
                if (v != null) {
                    tag.put("Value", v);
                }
            });
        }
        return Response.ok(resp).build();
    }

    // --- Helpers ---

    private Map<String, String> parseTagsList(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode != null && tagsNode.isArray()) {
            tagsNode.forEach(t -> {
                tags.put(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value"), null));
            });
        }
        return tags;
    }

    private List<EventSelector> parseEventSelectors(JsonNode selectorsNode) {
        List<EventSelector> result = new ArrayList<>();
        if (selectorsNode == null || !selectorsNode.isArray()) return result;
        for (JsonNode sel : selectorsNode) {
            String readWriteType = sel.has("ReadWriteType") ? JsonNodes.asText(sel.path("ReadWriteType")) : "All";
            Boolean includeManagement = sel.has("IncludeManagementEvents")
                    ? JsonNodes.asBoolean(sel.path("IncludeManagementEvents"), false) : null;
            List<String> excludeManagement = extractStringList(sel, "ExcludeManagementEventSources");
            List<DataResource> dataResources = new ArrayList<>();
            if (sel.has("DataResources")) {
                for (JsonNode dr : sel.path("DataResources")) {
                    String type = JsonNodes.asText(dr.path("Type"), null);
                    List<String> values = extractStringList(dr, "Values");
                    dataResources.add(new DataResource(type, values));
                }
            }
            result.add(new EventSelector(readWriteType, includeManagement, dataResources,
                    excludeManagement.isEmpty() ? null : excludeManagement));
        }
        return result;
    }

    private static Trail firstTrail(List<Trail> trails) {
        return trails.isEmpty() ? null : trails.get(0);
    }

    private List<String> extractStringList(JsonNode req, String fieldName) {
        List<String> result = new ArrayList<>();
        if (req != null && req.has(fieldName)) {
            req.path(fieldName).forEach(n -> result.add(JsonNodes.asText(n)));
        }
        return result;
    }
}
