package io.floci.aws.services.backup;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.backup.BackupRestoreTestingService.PlanSettings;
import io.floci.aws.services.backup.BackupRestoreTestingService.SelectionSettings;
import io.floci.aws.services.backup.model.ProtectedResourceConditions;
import io.floci.aws.services.backup.model.RecoveryPointSelection;
import io.floci.aws.services.backup.model.RegionSettings;
import io.floci.aws.services.backup.model.RestoreTestingPlan;
import io.floci.aws.services.backup.model.RestoreTestingSelection;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The AWS Backup operations on restore testing plans, their selections and the Region settings. */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class BackupRestoreTestingController {

    private static final int MAX_PAGE = 1000;

    private final BackupRestoreTestingService service;
    private final BackupRegionSettingsService regionSettings;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public BackupRestoreTestingController(BackupRestoreTestingService service,
                                          BackupRegionSettingsService regionSettings, RegionResolver regionResolver,
                                          ObjectMapper objectMapper) {
        this.service = service;
        this.regionSettings = regionSettings;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    // ── Plans ──────────────────────────────────────────────────────────────────

    @PUT
    @Path("/restore-testing/plans")
    public Response createPlan(@Context HttpHeaders headers, String body) throws IOException {
        JsonNode req = readBody("CreateRestoreTestingPlan", body);
        JsonNode sent = req.path("RestoreTestingPlan");
        Map<String, String> tags = mapOrNull(req.path("Tags"));
        RestoreTestingPlan plan = service.createPlan(textOrNull(sent, "RestoreTestingPlanName"), planSettings(sent),
                tags == null ? Map.of() : tags, textOrNull(req, "CreatorRequestId"),
                regionResolver.resolveRegion(headers));
        return Response.status(201).entity(planSummary(plan)).build();
    }

    @GET
    @Path("/restore-testing/plans/{planName}")
    public Response getPlan(@Context HttpHeaders headers, @PathParam("planName") String name) {
        RestoreTestingPlan plan = service.getPlan(name, regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        ObjectNode node = out.putObject("RestoreTestingPlan");
        node.put("CreatorRequestId", plan.getCreatorRequestId());
        node.set("RecoveryPointSelection", objectMapper.valueToTree(plan.getRecoveryPointSelection()));
        putPlan(node, plan);
        return Response.ok(out).build();
    }

    @PUT
    @Path("/restore-testing/plans/{planName}")
    public Response updatePlan(@Context HttpHeaders headers, @PathParam("planName") String name, String body)
            throws IOException {
        JsonNode req = readBody("UpdateRestoreTestingPlan", body);
        RestoreTestingPlan plan = service.updatePlan(name, planSettings(req.path("RestoreTestingPlan")),
                regionResolver.resolveRegion(headers));
        ObjectNode out = planSummary(plan);
        out.put("UpdateTime", EpochSeconds.fromMillis(plan.getLastUpdateTimeMillis()));
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/restore-testing/plans/{planName}")
    public Response deletePlan(@Context HttpHeaders headers, @PathParam("planName") String name) {
        service.deletePlan(name, regionResolver.resolveRegion(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/restore-testing/plans")
    public Response listPlans(@Context HttpHeaders headers, @QueryParam("MaxResults") String maxResults,
                              @QueryParam("NextToken") String nextToken) {
        PaginatedResult<RestoreTestingPlan> page = service.listPlans(
                pageSize(maxResults), nextToken,
                regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        out.put("NextToken", page.nextToken());
        ArrayNode list = out.putArray("RestoreTestingPlans");
        page.items().forEach(plan -> putPlan(list.addObject(), plan));
        return Response.ok(out).build();
    }

    private ObjectNode planSummary(RestoreTestingPlan plan) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("CreationTime", EpochSeconds.fromMillis(plan.getCreationTimeMillis()));
        out.put("RestoreTestingPlanArn", plan.getRestoreTestingPlanArn());
        out.put("RestoreTestingPlanName", plan.getRestoreTestingPlanName());
        return out;
    }

    /** The members Get and List both answer. Floci runs no plan, so the execution and schedule members stay null. */
    private static void putPlan(ObjectNode node, RestoreTestingPlan plan) {
        node.put("CreationTime", EpochSeconds.fromMillis(plan.getCreationTimeMillis()));
        node.putNull("LastExecutionTime");
        node.putNull("LastScheduleStatusUpdateTime");
        node.put("LastUpdateTime", EpochSeconds.fromMillis(plan.getLastUpdateTimeMillis()));
        node.put("RestoreTestingPlanArn", plan.getRestoreTestingPlanArn());
        node.put("RestoreTestingPlanName", plan.getRestoreTestingPlanName());
        node.put("ScheduleExpression", plan.getScheduleExpression());
        node.put("ScheduleExpressionTimezone", plan.getScheduleExpressionTimezone());
        node.putNull("ScheduleStatus");
        node.put("StartWindowHours", plan.getStartWindowHours());
    }

    private static PlanSettings planSettings(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        JsonNode selection = node.path("RecoveryPointSelection");
        return new PlanSettings(selection.isObject() ? new RecoveryPointSelection(textOrNull(selection, "Algorithm"),
                listOrNull(selection.path("ExcludeVaults")), listOrNull(selection.path("IncludeVaults")),
                listOrNull(selection.path("RecoveryPointTypes")), intOrNull(selection, "SelectionWindowDays")) : null,
                textOrNull(node, "ScheduleExpression"), textOrNull(node, "ScheduleExpressionTimezone"),
                intOrNull(node, "StartWindowHours"));
    }

    // ── Selections ─────────────────────────────────────────────────────────────

    @PUT
    @Path("/restore-testing/plans/{planName}/selections")
    public Response createSelection(@Context HttpHeaders headers, @PathParam("planName") String planName, String body)
            throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = readBody("CreateRestoreTestingSelection", body);
        JsonNode sent = req.path("RestoreTestingSelection");
        RestoreTestingSelection selection = service.createSelection(planName,
                textOrNull(sent, "RestoreTestingSelectionName"), textOrNull(sent, "ProtectedResourceType"),
                selectionSettings(sent), textOrNull(req, "CreatorRequestId"), region);
        return Response.status(201).entity(selectionSummary(selection, region)).build();
    }

    @GET
    @Path("/restore-testing/plans/{planName}/selections/{selectionName}")
    public Response getSelection(@Context HttpHeaders headers, @PathParam("planName") String planName,
                                 @PathParam("selectionName") String name) {
        RestoreTestingSelection selection = service.getSelection(planName, name, regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        ObjectNode node = out.putObject("RestoreTestingSelection");
        node.put("CreatorRequestId", selection.getCreatorRequestId());
        node.set("ProtectedResourceArns", objectMapper.valueToTree(selection.getProtectedResourceArns()));
        node.set("ProtectedResourceConditions", objectMapper.valueToTree(selection.getProtectedResourceConditions()));
        node.set("RestoreMetadataOverrides", objectMapper.valueToTree(selection.getRestoreMetadataOverrides()));
        putSelection(node, selection);
        return Response.ok(out).build();
    }

    @PUT
    @Path("/restore-testing/plans/{planName}/selections/{selectionName}")
    public Response updateSelection(@Context HttpHeaders headers, @PathParam("planName") String planName,
                                    @PathParam("selectionName") String name, String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = readBody("UpdateRestoreTestingSelection", body);
        RestoreTestingSelection selection = service.updateSelection(planName, name,
                selectionSettings(req.path("RestoreTestingSelection")), region);
        ObjectNode out = selectionSummary(selection, region);
        out.put("UpdateTime", EpochSeconds.fromMillis(selection.getLastUpdateTimeMillis()));
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/restore-testing/plans/{planName}/selections/{selectionName}")
    public Response deleteSelection(@Context HttpHeaders headers, @PathParam("planName") String planName,
                                    @PathParam("selectionName") String name) {
        service.deleteSelection(planName, name, regionResolver.resolveRegion(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/restore-testing/plans/{planName}/selections")
    public Response listSelections(@Context HttpHeaders headers, @PathParam("planName") String planName,
                                   @QueryParam("MaxResults") String maxResults,
                                   @QueryParam("NextToken") String nextToken) {
        PaginatedResult<RestoreTestingSelection> page = service.listSelections(planName,
                pageSize(maxResults), nextToken,
                regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        out.put("NextToken", page.nextToken());
        ArrayNode list = out.putArray("RestoreTestingSelections");
        page.items().forEach(selection -> putSelection(list.addObject(), selection));
        return Response.ok(out).build();
    }

    private ObjectNode selectionSummary(RestoreTestingSelection selection, String region) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("CreationTime", EpochSeconds.fromMillis(selection.getCreationTimeMillis()));
        out.put("RestoreTestingPlanArn",
                service.getPlan(selection.getRestoreTestingPlanName(), region).getRestoreTestingPlanArn());
        out.put("RestoreTestingPlanName", selection.getRestoreTestingPlanName());
        out.put("RestoreTestingSelectionName", selection.getRestoreTestingSelectionName());
        return out;
    }

    /** The members Get and List both answer. */
    private static void putSelection(ObjectNode node, RestoreTestingSelection selection) {
        node.put("CreationTime", EpochSeconds.fromMillis(selection.getCreationTimeMillis()));
        node.put("IamRoleArn", selection.getIamRoleArn());
        node.put("ProtectedResourceType", selection.getProtectedResourceType());
        node.put("RestoreTestingPlanName", selection.getRestoreTestingPlanName());
        node.put("RestoreTestingSelectionName", selection.getRestoreTestingSelectionName());
        node.put("ValidationWindowHours", selection.getValidationWindowHours());
    }

    private static SelectionSettings selectionSettings(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        JsonNode conditions = node.path("ProtectedResourceConditions");
        return new SelectionSettings(textOrNull(node, "IamRoleArn"), listOrNull(node.path("ProtectedResourceArns")),
                conditions.isObject() ? new ProtectedResourceConditions(keyValues(conditions.path("StringEquals")),
                        keyValues(conditions.path("StringNotEquals"))) : null,
                mapOrNull(node.path("RestoreMetadataOverrides")), intOrNull(node, "ValidationWindowHours"));
    }

    private static List<ProtectedResourceConditions.KeyValue> keyValues(JsonNode node) {
        if (!node.isArray()) {
            return null;
        }
        List<ProtectedResourceConditions.KeyValue> result = new ArrayList<>();
        node.forEach(pair -> result.add(new ProtectedResourceConditions.KeyValue(textOrNull(pair, "Key"),
                textOrNull(pair, "Value"))));
        return result;
    }

    // ── Region settings ────────────────────────────────────────────────────────

    @GET
    @Path("/account-settings")
    public Response describeRegionSettings(@Context HttpHeaders headers) {
        RegionSettings settings = regionSettings.describe(regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        out.set("ResourceTypeManagementPreference",
                objectMapper.valueToTree(settings.getResourceTypeManagementPreference()));
        out.set("ResourceTypeOptInIncremental", objectMapper.valueToTree(settings.getResourceTypeOptInIncremental()));
        out.set("ResourceTypeOptInPreference", objectMapper.valueToTree(settings.getResourceTypeOptInPreference()));
        return Response.ok(out).build();
    }

    @PUT
    @Path("/account-settings")
    public Response updateRegionSettings(@Context HttpHeaders headers, String body) throws IOException {
        JsonNode req = readBody("UpdateRegionSettings", body);
        regionSettings.update(flagsOrNull(req.path("ResourceTypeOptInPreference")),
                flagsOrNull(req.path("ResourceTypeManagementPreference")),
                flagsOrNull(req.path("ResourceTypeOptInIncremental")), regionResolver.resolveRegion(headers));
        return Response.ok().build();
    }

    private static Map<String, Boolean> flagsOrNull(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        Map<String, Boolean> result = new LinkedHashMap<>();
        node.properties().stream().filter(entry -> !entry.getValue().isNull()).forEach(entry -> result.put(
                entry.getKey(), Boolean.parseBoolean(JsonNodes.asText(entry.getValue()))));
        return result;
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** The request, its member types checked against the operation's shape. */
    private JsonNode readBody(String operation, String body) throws IOException {
        JsonNode req = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        BackupRequestShapes.checkEveryScalar(operation, req);
        return req;
    }

    private static Integer pageSize(String maxResults) {
        Integer size = Pagination.parseMaxResults(maxResults, "MaxResults", "InvalidParameterValueException");
        String violation = size == null ? null : SmithyValidationErrors.outOfRange("maxResults", size, 1, MAX_PAGE);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
        return size;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        return n.isMissingNode() || n.isNull() ? null : JsonNodes.asText(n);
    }

    private static Integer intOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        if (n.isMissingNode() || n.isNull()) {
            return null;
        }
        if (!n.isIntegralNumber() || !n.canConvertToInt()) {
            throw new BackupRestoreTestingException("InvalidParameterValueException", field + " must be an integer",
                    null);
        }
        return n.intValue();
    }

    private static List<String> listOrNull(JsonNode node) {
        if (!node.isArray()) {
            return null;
        }
        List<String> result = new ArrayList<>();
        node.forEach(element -> result.add(element.isNull() ? null : JsonNodes.asText(element)));
        return result;
    }

    private static Map<String, String> mapOrNull(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        node.properties().forEach(entry -> result.put(entry.getKey(),
                entry.getValue().isNull() ? null : JsonNodes.asText(entry.getValue())));
        return result;
    }
}
