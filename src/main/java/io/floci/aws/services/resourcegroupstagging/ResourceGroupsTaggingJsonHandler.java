package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.TaggingApiMembers;
import io.floci.aws.services.resourcegroupstagging.model.ComplianceSummary;
import io.floci.aws.services.resourcegroupstagging.model.RequiredTag;
import io.floci.aws.services.resourcegroupstagging.model.ResourceTagMapping;
import io.floci.aws.services.resourcegroupstagging.model.TagCompliance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

@ApplicationScoped
public class ResourceGroupsTaggingJsonHandler {

    private final ResourceGroupsTaggingService service;
    private final TagPolicyService tagPolicies;
    private final TagComplianceReportService reports;
    private final ResourceGroupsTaggingAuthorizer authorizer;
    private final ObjectMapper objectMapper;

    @Inject
    public ResourceGroupsTaggingJsonHandler(ResourceGroupsTaggingService service, TagPolicyService tagPolicies,
                                            TagComplianceReportService reports,
                                            ResourceGroupsTaggingAuthorizer authorizer, ObjectMapper objectMapper) {
        this.service = service;
        this.tagPolicies = tagPolicies;
        this.reports = reports;
        this.authorizer = authorizer;
        this.objectMapper = objectMapper;
    }

    /**
     * @param authorization the caller's credential as {@code IamEnforcementFilter.requestAuthorization} reads it,
     *                      which the writes use to find the caller the filter verified and check the tagging
     *                      permission of the service owning each resource they name
     *                      ({@link ResourceGroupsTaggingAuthorizer})
     */
    public Response handle(String action, JsonNode request, String region, String authorization) {
        return switch (action) {
            case "GetResources"   -> handleGetResources(request, region);
            case "TagResources"   -> handleTagResources(request, region, authorization);
            case "UntagResources" -> handleUntagResources(request, region, authorization);
            case "GetTagKeys"     -> handleGetTagKeys(request, region);
            case "GetTagValues"   -> handleGetTagValues(request, region);
            case "ListRequiredTags" -> handleListRequiredTags(request);
            case "GetComplianceSummary" -> handleGetComplianceSummary(request, region);
            case "StartReportCreation" -> handleStartReportCreation(request, region);
            case "DescribeReportCreation" -> handleDescribeReportCreation(region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation",
                            "Operation " + action + " is not supported."))
                    .build();
        };
    }

    // ─── GetResources ──────────────────────────────────────────────────────────

    private Response handleGetResources(JsonNode request, String region) {
        List<String> arnList = toStringList(request.path("ResourceARNList"));
        if (request.has("ResourceARNList") && (arnList.isEmpty() || arnList.size() > 100)) {
            throw new AwsException("InvalidParameterException",
                    "ResourceARNList must contain between 1 and 100 ARNs.", 400);
        }
        List<ResourceGroupsTaggingService.TagFilter> tagFilters = parseTagFilters(request.path("TagFilters"));
        List<String> resourceTypeFilters = toStringList(request.path("ResourceTypeFilters"));
        String paginationToken = JsonNodes.asText(request.path("PaginationToken"), null);
        int resourcesPerPage = JsonNodes.asInt(request.path("ResourcesPerPage"), 0);

        boolean details = JsonNodes.asBoolean(request.path("IncludeComplianceDetails"), false);
        boolean noncompliantOnly = JsonNodes.asBoolean(request.path("ExcludeCompliantResources"), false);
        if (noncompliantOnly && !details) {
            throw new AwsException("InvalidParameterException",
                    "ExcludeCompliantResources can be used only with IncludeComplianceDetails.", 400);
        }
        Map<String, TagCompliance> compliance = new HashMap<>();
        Predicate<ResourceGroupsTaggingService.TaggedResource> included = resource -> true;
        if (details) {
            TagPolicy policy = tagPolicies.callersPolicy();
            included = resource -> {
                TagCompliance found = policy.check(resource.types(), resource.tags());
                compliance.put(resource.arn(), found);
                return !noncompliantOnly || !found.compliant();
            };
        }

        ResourceGroupsTaggingService.PageResult result = service.getResources(
                arnList, tagFilters, resourceTypeFilters, paginationToken, resourcesPerPage, region, included);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = objectMapper.createArrayNode();
        for (ResourceTagMapping mapping : result.items()) {
            ObjectNode item = objectMapper.createObjectNode();
            item.put("ResourceARN", mapping.getResourceArn());
            item.set("Tags", tagsToArray(mapping.getTags()));
            if (details) {
                item.set("ComplianceDetails", complianceDetails(compliance.get(mapping.getResourceArn())));
            }
            list.add(item);
        }
        response.set("ResourceTagMappingList", list);
        response.put("PaginationToken", result.nextPaginationToken() != null ? result.nextPaginationToken() : "");
        return Response.ok(response).build();
    }

    // ─── TagResources ──────────────────────────────────────────────────────────

    private Response handleTagResources(JsonNode request, String region, String authorization) {
        List<String> arns = toStringListOrNull(request.path("ResourceARNList"));
        Map<String, String> tags = toTagsOrNull(request.path("Tags"));

        Map<String, AwsException> failures = service.applyTags(arns, tags, region,
                authorizer.forTagging(authorization, tags));

        ObjectNode response = objectMapper.createObjectNode();
        response.set("FailedResourcesMap", failedResourcesMap(failures));
        return Response.ok(response).build();
    }

    // ─── UntagResources ────────────────────────────────────────────────────────

    private Response handleUntagResources(JsonNode request, String region, String authorization) {
        List<String> arns = toStringListOrNull(request.path("ResourceARNList"));
        List<String> tagKeys = toStringListOrNull(request.path("TagKeys"));

        Map<String, AwsException> failures = service.removeTags(arns, tagKeys, region,
                authorizer.forUntagging(authorization, tagKeys));

        ObjectNode response = objectMapper.createObjectNode();
        response.set("FailedResourcesMap", failedResourcesMap(failures));
        return Response.ok(response).build();
    }

    // ─── GetTagKeys ────────────────────────────────────────────────────────────

    private Response handleGetTagKeys(JsonNode request, String region) {
        String paginationToken = JsonNodes.asText(request.path("PaginationToken"), null);
        int maxResults = JsonNodes.asInt(request.path("MaxResults"), 0);

        ResourceGroupsTaggingService.PageResult result = service.getTagKeys(paginationToken, maxResults, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode keys = objectMapper.createArrayNode();
        result.items().forEach(m -> keys.add(m.getResourceArn()));  // ARN field repurposed for key string
        response.set("TagKeys", keys);
        response.put("PaginationToken", result.nextPaginationToken() != null ? result.nextPaginationToken() : "");
        return Response.ok(response).build();
    }

    // ─── GetTagValues ──────────────────────────────────────────────────────────

    private Response handleGetTagValues(JsonNode request, String region) {
        // An explicit JSON null is how the x-amz-json protocols send a member the caller left unset.
        String key = JsonNodes.asText(request.path("Key"), null);
        String paginationToken = JsonNodes.asText(request.path("PaginationToken"), null);
        int maxResults = JsonNodes.asInt(request.path("MaxResults"), 0);

        ResourceGroupsTaggingService.PageResult result = service.getTagValues(key, paginationToken, maxResults, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode values = objectMapper.createArrayNode();
        result.items().forEach(m -> values.add(m.getResourceArn()));  // ARN field repurposed for value string
        response.set("TagValues", values);
        response.put("PaginationToken", result.nextPaginationToken() != null ? result.nextPaginationToken() : "");
        return Response.ok(response).build();
    }

    // ─── ListRequiredTags ──────────────────────────────────────────────────────

    private Response handleListRequiredTags(JsonNode request) {
        PaginatedResult<RequiredTag> page = tagPolicies.listRequiredTags(request);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray("RequiredTags");
        for (RequiredTag tag : page.items()) {
            ObjectNode item = list.addObject().put("ResourceType", tag.resourceType());
            tag.cloudFormationResourceTypes().forEach(item.putArray("CloudFormationResourceTypes")::add);
            tag.reportingTagKeys().forEach(item.putArray("ReportingTagKeys")::add);
        }
        putGiven(response, "NextToken", page.nextToken());
        return Response.ok(response).build();
    }

    // ─── GetComplianceSummary ──────────────────────────────────────────────────

    private Response handleGetComplianceSummary(JsonNode request, String region) {
        PaginatedResult<ComplianceSummary> page = tagPolicies.getComplianceSummary(request, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray("SummaryList");
        for (ComplianceSummary summary : page.items()) {
            ObjectNode item = list.addObject().put("LastUpdated", summary.lastUpdated());
            putGiven(item, "TargetId", summary.targetId());
            putGiven(item, "TargetIdType", summary.targetIdType());
            putGiven(item, "Region", summary.region());
            putGiven(item, "ResourceType", summary.resourceType());
            item.put("NonCompliantResources", summary.nonCompliantResources());
        }
        putGiven(response, "PaginationToken", page.nextToken());
        return Response.ok(response).build();
    }

    // ─── Compliance reports ────────────────────────────────────────────────────

    private Response handleStartReportCreation(JsonNode request, String region) {
        reports.start(request, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeReportCreation(String region) {
        ObjectNode response = objectMapper.createObjectNode();
        reports.last(region).ifPresentOrElse(report -> {
            if (report.errorMessage() == null) {
                response.put("Status", "SUCCEEDED").put("S3Location", report.s3Location());
            } else {
                response.put("Status", "FAILED").put("ErrorMessage", report.errorMessage());
            }
        }, () -> response.put("Status", "NO REPORT"));
        return Response.ok(response).build();
    }

    // ─── Helpers ───────────────────────────────────────────────────────────────

    private static void putGiven(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }

    private ObjectNode complianceDetails(TagCompliance compliance) {
        ObjectNode details = objectMapper.createObjectNode();
        details.put("ComplianceStatus", compliance.compliant());
        compliance.keysWithNoncompliantValues().forEach(details.putArray("KeysWithNoncompliantValues")::add);
        compliance.noncompliantKeys().forEach(details.putArray("NoncompliantKeys")::add);
        compliance.missingTagKeys().forEach(details.putArray("MissingTagKeys")::add);
        return details;
    }

    // AWS reports the owning service's own error, although the model's ErrorCode enum names only two codes.
    private ObjectNode failedResourcesMap(Map<String, AwsException> failures) {
        ObjectNode map = objectMapper.createObjectNode();
        failures.forEach((arn, e) -> {
            ObjectNode info = map.putObject(arn);
            info.put("StatusCode", e.getHttpStatus());
            info.put("ErrorCode", e.getErrorCode());
            info.put("ErrorMessage", e.getMessage());
        });
        return map;
    }

    /** A collection member the body did not carry stays null, so the write can answer it as a missing member. */
    private List<String> toStringListOrNull(JsonNode node) {
        return TaggingApiMembers.stringsOrNull(node);
    }

    /** The tags as the role path's checks read them too ({@link TaggingApiMembers}). */
    private Map<String, String> toTagsOrNull(JsonNode node) {
        return TaggingApiMembers.tagsOrNull(node);
    }

    /** As {@link #toStringListOrNull}, a member that is missing or no array naming nothing. */
    private List<String> toStringList(JsonNode node) {
        List<String> strings = TaggingApiMembers.stringsOrNull(node);
        return strings == null ? List.of() : strings;
    }

    private List<ResourceGroupsTaggingService.TagFilter> parseTagFilters(JsonNode node) {
        List<ResourceGroupsTaggingService.TagFilter> result = new ArrayList<>();
        if (node == null || !node.isArray()) return result;
        for (JsonNode filter : node) {
            String key = JsonNodes.asText(filter.path("Key"));
            List<String> values = toStringList(filter.path("Values"));
            result.add(new ResourceGroupsTaggingService.TagFilter(key, values));
        }
        return result;
    }

    private ArrayNode tagsToArray(Map<String, String> tags) {
        ArrayNode arr = objectMapper.createArrayNode();
        tags.forEach((k, v) -> {
            ObjectNode tag = objectMapper.createObjectNode();
            tag.put("Key", k);
            tag.put("Value", v);
            arr.add(tag);
        });
        return arr;
    }
}
