package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.model.AlertManagerDefinition;
import io.floci.aws.services.aps.model.LabelSetLimit;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.floci.aws.services.aps.model.RuleGroupsNamespace;
import io.floci.aws.services.aps.model.WorkspaceConfiguration;
import io.floci.aws.services.aps.model.WorkspacePolicy;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Amazon Managed Service for Prometheus (Smithy restJson1, SigV4 scope {@code aps}) — the
 * workspace lifecycle (create/describe/list/delete plus alias update), rule groups namespaces
 * (create/describe/list/put/delete), the alert manager definition (create/describe/put/delete),
 * the workspace configuration (describe/update), the logging and query logging configurations
 * (create/describe/update/delete) and the resource policy (put/describe/delete). Tagging goes through the shared
 * {@code /tags/{resourceArn}} dispatcher, which routes {@code arn:aws:aps:...} to
 * {@link ApsService}'s TagHandler implementation.
 *
 * <p>The literal {@code /workspaces} path segment takes JAX-RS precedence over S3's
 * {@code /{bucket}} template route, so these routes need no extra routing wiring (see
 * {@link io.floci.aws.services.controltower.ControlTowerController}).
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ApsController {

    private final ApsService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public ApsController(ApsService service, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/workspaces")
    public Response createWorkspace(@Context HttpHeaders headers, Map<String, Object> request) {
        Map<String, Object> body = request != null ? request : Map.of();
        String alias = asString(body.get("alias"), "alias");
        String kmsKeyArn = asString(body.get("kmsKeyArn"), "kmsKeyArn");
        Map<String, String> tags = asStringMap(body.get("tags"), "tags");
        String clientToken = asString(body.get("clientToken"), "clientToken");

        PrometheusWorkspace workspace =
                service.createWorkspace(regionResolver.resolveRegion(headers), alias, tags, kmsKeyArn, clientToken);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("workspaceId", workspace.getWorkspaceId());
        response.put("arn", workspace.getArn());
        response.set("status", statusNode(workspace));
        response.set("tags", objectMapper.valueToTree(workspace.getTags()));
        if (workspace.getKmsKeyArn() != null) {
            response.put("kmsKeyArn", workspace.getKmsKeyArn());
        }
        return Response.status(202).entity(response).build();
    }

    @GET
    @Path("/workspaces")
    public Response listWorkspaces(@Context HttpHeaders headers,
                                   @QueryParam("alias") String alias,
                                   @QueryParam("maxResults") String maxResultsParam,
                                   @QueryParam("nextToken") String nextToken) {
        PaginatedResult<PrometheusWorkspace> result = service.listWorkspaces(
                regionResolver.resolveRegion(headers), alias,
                Pagination.parseMaxResults(maxResultsParam, "ValidationException"), nextToken);

        Map<String, Object> response = new HashMap<>();
        response.put("workspaces", result.items().stream().map(this::toWorkspaceSummary).toList());
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}")
    public Response describeWorkspace(@Context HttpHeaders headers,
                                      @PathParam("workspaceId") String workspaceId) {
        PrometheusWorkspace workspace =
                service.describeWorkspace(regionResolver.resolveRegion(headers), workspaceId);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("workspace", toWorkspaceDescription(workspace));
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/workspaces/{workspaceId}")
    public Response deleteWorkspace(@Context HttpHeaders headers,
                                    @PathParam("workspaceId") String workspaceId) {
        service.deleteWorkspace(regionResolver.resolveRegion(headers), workspaceId);
        // The model documents "an HTTP 202 response with an empty HTTP body".
        return Response.status(202).build();
    }

    @POST
    @Path("/workspaces/{workspaceId}/alias")
    public Response updateWorkspaceAlias(@Context HttpHeaders headers,
                                         @PathParam("workspaceId") String workspaceId,
                                         Map<String, Object> request) {
        Map<String, Object> body = request != null ? request : Map.of();
        String alias = asString(body.get("alias"), "alias");
        service.updateWorkspaceAlias(regionResolver.resolveRegion(headers), workspaceId, alias);
        return Response.status(204).build();
    }

    @POST
    @Path("/workspaces/{workspaceId}/rulegroupsnamespaces")
    public Response createRuleGroupsNamespace(@Context HttpHeaders headers,
                                              @PathParam("workspaceId") String workspaceId,
                                              Map<String, Object> request) {
        Map<String, Object> body = request != null ? request : Map.of();
        RuleGroupsNamespace namespace = service.createRuleGroupsNamespace(
                regionResolver.resolveRegion(headers), workspaceId,
                asString(body.get("name"), "name"), asString(body.get("data"), "data"),
                asStringMap(body.get("tags"), "tags"));
        return Response.status(202).entity(toNamespaceMutationResponse(namespace)).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}/rulegroupsnamespaces")
    public Response listRuleGroupsNamespaces(@Context HttpHeaders headers,
                                             @PathParam("workspaceId") String workspaceId,
                                             @QueryParam("name") String name,
                                             @QueryParam("maxResults") String maxResultsParam,
                                             @QueryParam("nextToken") String nextToken) {
        PaginatedResult<RuleGroupsNamespace> result = service.listRuleGroupsNamespaces(
                regionResolver.resolveRegion(headers), workspaceId, name,
                Pagination.parseMaxResults(maxResultsParam, "ValidationException"), nextToken);

        Map<String, Object> response = new HashMap<>();
        response.put("ruleGroupsNamespaces", result.items().stream().map(this::toNamespaceSummary).toList());
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}")
    public Response describeRuleGroupsNamespace(@Context HttpHeaders headers,
                                                @PathParam("workspaceId") String workspaceId,
                                                @PathParam("name") String name) {
        RuleGroupsNamespace namespace = service.describeRuleGroupsNamespace(
                regionResolver.resolveRegion(headers), workspaceId, name);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode description = toNamespaceSummary(namespace);
        description.put("data", namespace.getEncodedData());
        response.set("ruleGroupsNamespace", description);
        return Response.ok(response).build();
    }

    @PUT
    @Path("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}")
    public Response putRuleGroupsNamespace(@Context HttpHeaders headers,
                                           @PathParam("workspaceId") String workspaceId,
                                           @PathParam("name") String name,
                                           Map<String, Object> request) {
        Map<String, Object> body = request != null ? request : Map.of();
        RuleGroupsNamespace namespace = service.putRuleGroupsNamespace(
                regionResolver.resolveRegion(headers), workspaceId, name,
                asString(body.get("data"), "data"));
        return Response.status(202).entity(toNamespaceMutationResponse(namespace)).build();
    }

    @DELETE
    @Path("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}")
    public Response deleteRuleGroupsNamespace(@Context HttpHeaders headers,
                                              @PathParam("workspaceId") String workspaceId,
                                              @PathParam("name") String name) {
        service.deleteRuleGroupsNamespace(regionResolver.resolveRegion(headers), workspaceId, name);
        return Response.status(202).build();
    }

    @POST
    @Path("/workspaces/{workspaceId}/alertmanager/definition")
    public Response createAlertManagerDefinition(@Context HttpHeaders headers,
                                                 @PathParam("workspaceId") String workspaceId,
                                                 Map<String, Object> request) {
        Map<String, Object> body = request != null ? request : Map.of();
        AlertManagerDefinition definition = service.createAlertManagerDefinition(
                regionResolver.resolveRegion(headers), workspaceId, asString(body.get("data"), "data"));
        return Response.status(202).entity(definitionStatusResponse(definition)).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}/alertmanager/definition")
    public Response describeAlertManagerDefinition(@Context HttpHeaders headers,
                                                   @PathParam("workspaceId") String workspaceId) {
        AlertManagerDefinition definition = service.describeAlertManagerDefinition(
                regionResolver.resolveRegion(headers), workspaceId);
        ObjectNode description = objectMapper.createObjectNode();
        description.set("status", statusNode(definition.getStatus(), definition.getStatusReason()));
        description.put("data", definition.getEncodedData());
        description.put("createdAt", EpochSeconds.fromInstant(definition.getCreatedAt()));
        description.put("modifiedAt", EpochSeconds.fromInstant(definition.getModifiedAt()));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("alertManagerDefinition", description);
        return Response.ok(response).build();
    }

    @PUT
    @Path("/workspaces/{workspaceId}/alertmanager/definition")
    public Response putAlertManagerDefinition(@Context HttpHeaders headers,
                                              @PathParam("workspaceId") String workspaceId,
                                              Map<String, Object> request) {
        Map<String, Object> body = request != null ? request : Map.of();
        AlertManagerDefinition definition = service.putAlertManagerDefinition(
                regionResolver.resolveRegion(headers), workspaceId, asString(body.get("data"), "data"));
        return Response.status(202).entity(definitionStatusResponse(definition)).build();
    }

    @DELETE
    @Path("/workspaces/{workspaceId}/alertmanager/definition")
    public Response deleteAlertManagerDefinition(@Context HttpHeaders headers,
                                                 @PathParam("workspaceId") String workspaceId) {
        service.deleteAlertManagerDefinition(regionResolver.resolveRegion(headers), workspaceId);
        return Response.status(202).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}/configuration")
    public Response describeWorkspaceConfiguration(@Context HttpHeaders headers,
                                                   @PathParam("workspaceId") String workspaceId) {
        WorkspaceConfiguration configuration = service.describeWorkspaceConfiguration(
                regionResolver.resolveRegion(headers), workspaceId);
        ObjectNode description = objectMapper.createObjectNode();
        description.set("status", statusNode("ACTIVE", null));
        List<ObjectNode> labelSets = new ArrayList<>();
        for (LabelSetLimit limit : configuration.getLimitsPerLabelSet()) {
            ObjectNode entry = objectMapper.createObjectNode();
            ObjectNode limits = entry.putObject("limits");
            if (limit.getMaxSeries() != null) {
                limits.put("maxSeries", limit.getMaxSeries());
            }
            entry.set("labelSet", objectMapper.valueToTree(limit.getLabelSet()));
            labelSets.add(entry);
        }
        description.set("limitsPerLabelSet", objectMapper.valueToTree(labelSets));
        description.put("retentionPeriodInDays", configuration.getRetentionPeriodInDays());
        description.put("outOfOrderTimeWindowInSeconds", configuration.getOutOfOrderTimeWindowInSeconds());
        description.put("ruleQueryOffsetInSeconds", configuration.getRuleQueryOffsetInSeconds());
        ObjectNode response = objectMapper.createObjectNode();
        response.set("workspaceConfiguration", description);
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/workspaces/{workspaceId}/configuration")
    public Response updateWorkspaceConfiguration(@Context HttpHeaders headers,
                                                 @PathParam("workspaceId") String workspaceId,
                                                 Map<String, Object> request) {
        Map<String, Object> body = request != null ? request : Map.of();
        service.updateWorkspaceConfiguration(regionResolver.resolveRegion(headers), workspaceId,
                asLabelSetLimits(body.get("limitsPerLabelSet")),
                asInteger(body.get("retentionPeriodInDays"), "retentionPeriodInDays"),
                asInteger(body.get("outOfOrderTimeWindowInSeconds"), "outOfOrderTimeWindowInSeconds"),
                asInteger(body.get("ruleQueryOffsetInSeconds"), "ruleQueryOffsetInSeconds"));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("status", statusNode("ACTIVE", null));
        return Response.status(202).entity(response).build();
    }

    @POST
    @Path("/workspaces/{workspaceId}/logging")
    public Response createLoggingConfiguration(@Context HttpHeaders headers,
                                               @PathParam("workspaceId") String workspaceId,
                                               Map<String, Object> request) {
        ObjectNode checked = checked("CreateLoggingConfiguration", workspaceId, request);
        LoggingConfiguration configuration = service.createLoggingConfiguration(regionResolver.resolveRegion(headers),
                workspaceId, checked.path("logGroupArn").asString(), textOrNull(checked, "clientToken"));
        return Response.status(202).entity(statusResponse(configuration.getStatus(),
                configuration.getStatusReason())).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}/logging")
    public Response describeLoggingConfiguration(@Context HttpHeaders headers,
                                                 @PathParam("workspaceId") String workspaceId) {
        checked("DescribeLoggingConfiguration", workspaceId, null);
        LoggingConfiguration configuration = service.describeLoggingConfiguration(
                regionResolver.resolveRegion(headers), workspaceId);
        ObjectNode description = objectMapper.createObjectNode();
        description.set("status", statusNode(configuration.getStatus(), configuration.getStatusReason()));
        description.put("workspace", configuration.getWorkspaceId());
        description.put("logGroupArn", configuration.getLogGroupArn());
        description.put("createdAt", EpochSeconds.fromInstant(configuration.getCreatedAt()));
        description.put("modifiedAt", EpochSeconds.fromInstant(configuration.getModifiedAt()));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("loggingConfiguration", description);
        return Response.ok(response).build();
    }

    @PUT
    @Path("/workspaces/{workspaceId}/logging")
    public Response updateLoggingConfiguration(@Context HttpHeaders headers,
                                               @PathParam("workspaceId") String workspaceId,
                                               Map<String, Object> request) {
        ObjectNode checked = checked("UpdateLoggingConfiguration", workspaceId, request);
        RequestReceipt answer = service.updateLoggingConfiguration(regionResolver.resolveRegion(headers),
                workspaceId, checked.path("logGroupArn").asString(), textOrNull(checked, "clientToken"));
        return Response.status(202).entity(statusResponse(answer.getStatus(), answer.getStatusReason())).build();
    }

    @DELETE
    @Path("/workspaces/{workspaceId}/logging")
    public Response deleteLoggingConfiguration(@Context HttpHeaders headers,
                                               @PathParam("workspaceId") String workspaceId,
                                               @QueryParam("clientToken") String clientToken) {
        checked("DeleteLoggingConfiguration", workspaceId, clientToken == null ? null
                : Map.of("clientToken", clientToken));
        service.deleteLoggingConfiguration(regionResolver.resolveRegion(headers), workspaceId, clientToken);
        return Response.status(202).build();
    }

    @POST
    @Path("/workspaces/{workspaceId}/logging/query")
    public Response createQueryLoggingConfiguration(@Context HttpHeaders headers,
                                                    @PathParam("workspaceId") String workspaceId,
                                                    Map<String, Object> request) {
        ObjectNode checked = checked("CreateQueryLoggingConfiguration", workspaceId, request);
        JsonNode destination = checked.path("destinations").path(0);
        QueryLoggingConfiguration configuration = service.createQueryLoggingConfiguration(
                regionResolver.resolveRegion(headers), workspaceId,
                destination.path("cloudWatchLogs").path("logGroupArn").asString(),
                destination.path("filters").path("qspThreshold").asLong(), textOrNull(checked, "clientToken"));
        return Response.status(202).entity(statusResponse(configuration.getStatus(),
                configuration.getStatusReason())).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}/logging/query")
    public Response describeQueryLoggingConfiguration(@Context HttpHeaders headers,
                                                      @PathParam("workspaceId") String workspaceId) {
        checked("DescribeQueryLoggingConfiguration", workspaceId, null);
        QueryLoggingConfiguration configuration = service.describeQueryLoggingConfiguration(
                regionResolver.resolveRegion(headers), workspaceId);
        ObjectNode description = objectMapper.createObjectNode();
        description.set("status", statusNode(configuration.getStatus(), configuration.getStatusReason()));
        description.put("workspace", configuration.getWorkspaceId());
        ObjectNode destination = description.putArray("destinations").addObject();
        destination.putObject("cloudWatchLogs").put("logGroupArn", configuration.getLogGroupArn());
        destination.putObject("filters").put("qspThreshold", configuration.getQspThreshold());
        description.put("createdAt", EpochSeconds.fromInstant(configuration.getCreatedAt()));
        description.put("modifiedAt", EpochSeconds.fromInstant(configuration.getModifiedAt()));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("queryLoggingConfiguration", description);
        return Response.ok(response).build();
    }

    @PUT
    @Path("/workspaces/{workspaceId}/logging/query")
    public Response updateQueryLoggingConfiguration(@Context HttpHeaders headers,
                                                    @PathParam("workspaceId") String workspaceId,
                                                    Map<String, Object> request) {
        ObjectNode checked = checked("UpdateQueryLoggingConfiguration", workspaceId, request);
        JsonNode destination = checked.path("destinations").path(0);
        RequestReceipt answer = service.updateQueryLoggingConfiguration(regionResolver.resolveRegion(headers),
                workspaceId, destination.path("cloudWatchLogs").path("logGroupArn").asString(),
                destination.path("filters").path("qspThreshold").asLong(), textOrNull(checked, "clientToken"));
        return Response.status(202).entity(statusResponse(answer.getStatus(), answer.getStatusReason())).build();
    }

    @DELETE
    @Path("/workspaces/{workspaceId}/logging/query")
    public Response deleteQueryLoggingConfiguration(@Context HttpHeaders headers,
                                                    @PathParam("workspaceId") String workspaceId,
                                                    @QueryParam("clientToken") String clientToken) {
        checked("DeleteQueryLoggingConfiguration", workspaceId, clientToken == null ? null
                : Map.of("clientToken", clientToken));
        service.deleteQueryLoggingConfiguration(regionResolver.resolveRegion(headers), workspaceId, clientToken);
        return Response.status(202).build();
    }

    @PUT
    @Path("/workspaces/{workspaceId}/policy")
    public Response putResourcePolicy(@Context HttpHeaders headers,
                                      @PathParam("workspaceId") String workspaceId,
                                      Map<String, Object> request) {
        ObjectNode checked = checked("PutResourcePolicy", workspaceId, request);
        RequestReceipt answer = service.putResourcePolicy(regionResolver.resolveRegion(headers), workspaceId,
                checked.path("policyDocument").asString(), textOrNull(checked, "revisionId"),
                textOrNull(checked, "clientToken"));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("policyStatus", answer.getStatus());
        response.put("revisionId", answer.getRevisionId());
        return Response.status(202).entity(response).build();
    }

    @GET
    @Path("/workspaces/{workspaceId}/policy")
    public Response describeResourcePolicy(@Context HttpHeaders headers,
                                           @PathParam("workspaceId") String workspaceId) {
        checked("DescribeResourcePolicy", workspaceId, null);
        WorkspacePolicy policy = service.describeResourcePolicy(regionResolver.resolveRegion(headers), workspaceId);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("policyDocument", policy.getPolicyDocument());
        response.put("policyStatus", policy.getStatus());
        response.put("revisionId", policy.getRevisionId());
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/workspaces/{workspaceId}/policy")
    public Response deleteResourcePolicy(@Context HttpHeaders headers,
                                         @PathParam("workspaceId") String workspaceId,
                                         @QueryParam("clientToken") String clientToken,
                                         @QueryParam("revisionId") String revisionId) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (clientToken != null) {
            query.put("clientToken", clientToken);
        }
        if (revisionId != null) {
            query.put("revisionId", revisionId);
        }
        checked("DeleteResourcePolicy", workspaceId, query);
        service.deleteResourcePolicy(regionResolver.resolveRegion(headers), workspaceId, revisionId, clientToken);
        return Response.status(202).build();
    }

    /**
     * The members of {@code operation}'s request, the body's or query string's {@code members} with the workspace ID
     * of its path, once they meet the model's constraints.
     */
    private ObjectNode checked(String operation, String workspaceId, Map<String, Object> members) {
        ObjectNode request = members == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(members);
        request.put("workspaceId", workspaceId);
        ApsRequestShapes.check(operation, request);
        return request;
    }

    private static String textOrNull(JsonNode request, String member) {
        JsonNode value = request.get(member);
        return value == null || value.isNull() ? null : value.asString();
    }

    private ObjectNode statusResponse(String statusCode, String statusReason) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("status", statusNode(statusCode, statusReason));
        return response;
    }

    private ObjectNode definitionStatusResponse(AlertManagerDefinition definition) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("status", statusNode(definition.getStatus(), definition.getStatusReason()));
        return response;
    }

    private ObjectNode statusNode(String statusCode, String statusReason) {
        ObjectNode status = objectMapper.createObjectNode();
        status.put("statusCode", statusCode);
        if (statusReason != null) {
            status.put("statusReason", statusReason);
        }
        return status;
    }

    private ObjectNode toNamespaceMutationResponse(RuleGroupsNamespace namespace) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", namespace.getName());
        node.put("arn", namespace.getArn());
        node.set("status", namespaceStatusNode(namespace));
        node.set("tags", objectMapper.valueToTree(namespace.getTags()));
        return node;
    }

    private ObjectNode toNamespaceSummary(RuleGroupsNamespace namespace) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("arn", namespace.getArn());
        node.put("name", namespace.getName());
        node.set("status", namespaceStatusNode(namespace));
        node.set("tags", objectMapper.valueToTree(namespace.getTags()));
        node.put("createdAt", EpochSeconds.fromInstant(namespace.getCreatedAt()));
        node.put("modifiedAt", EpochSeconds.fromInstant(namespace.getModifiedAt()));
        return node;
    }

    private ObjectNode namespaceStatusNode(RuleGroupsNamespace namespace) {
        return statusNode(namespace.getStatus(), namespace.getStatusReason());
    }

    private ObjectNode toWorkspaceDescription(PrometheusWorkspace workspace) {
        ObjectNode node = toWorkspaceSummary(workspace);
        node.put("prometheusEndpoint", workspace.getPrometheusEndpoint());
        return node;
    }

    // AWS's WorkspaceSummary shape (ListWorkspaces) carries every WorkspaceDescription member
    // except prometheusEndpoint.
    private ObjectNode toWorkspaceSummary(PrometheusWorkspace workspace) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("workspaceId", workspace.getWorkspaceId());
        if (workspace.getAlias() != null) {
            node.put("alias", workspace.getAlias());
        }
        node.put("arn", workspace.getArn());
        node.set("status", statusNode(workspace));
        // Smithy restJson1 timestamps with no timestampFormat trait are epoch-seconds; an ISO
        // string here fails deserialization inside the AWS SDKs.
        node.put("createdAt", EpochSeconds.fromInstant(workspace.getCreatedAt()));
        node.set("tags", objectMapper.valueToTree(workspace.getTags()));
        if (workspace.getKmsKeyArn() != null) {
            node.put("kmsKeyArn", workspace.getKmsKeyArn());
        }
        return node;
    }

    private ObjectNode statusNode(PrometheusWorkspace workspace) {
        ObjectNode status = objectMapper.createObjectNode();
        status.put("statusCode", workspace.getStatus());
        return status;
    }

    private String asString(Object value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String s)) {
            throw new AwsException("ValidationException", fieldName + " must be a string.", 400);
        }
        return s;
    }

    private Integer asInteger(Object value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Integer number)) {
            throw new AwsException("ValidationException", fieldName + " must be an integer.", 400);
        }
        return number;
    }

    private List<LabelSetLimit> asLabelSetLimits(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> entries)) {
            throw new AwsException("ValidationException", "limitsPerLabelSet must be a list.", 400);
        }
        List<LabelSetLimit> limits = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> members) || !(members.get("limits") instanceof Map<?, ?> limit)
                    || members.get("labelSet") == null) {
                throw new AwsException("ValidationException",
                        "Each entry of limitsPerLabelSet must have limits and a labelSet.", 400);
            }
            Long maxSeries = switch (limit.get("maxSeries")) {
                case null -> null;
                case Integer number -> number.longValue();
                case Long number -> number;
                default -> throw new AwsException("ValidationException", "maxSeries must be an integer.", 400);
            };
            limits.add(new LabelSetLimit(asStringMap(members.get("labelSet"), "labelSet"), maxSeries));
        }
        return limits;
    }

    private Map<String, String> asStringMap(Object value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> map)
                || map.entrySet().stream().anyMatch(e -> !(e.getKey() instanceof String) || !(e.getValue() instanceof String))) {
            throw new AwsException("ValidationException", fieldName + " must be a map of strings.", 400);
        }
        Map<String, String> result = new HashMap<>();
        map.forEach((k, v) -> result.put((String) k, (String) v));
        return result;
    }
}
