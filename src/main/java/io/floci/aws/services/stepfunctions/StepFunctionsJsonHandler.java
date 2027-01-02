package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.ActivityTask;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.MapRun;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

@ApplicationScoped
public class StepFunctionsJsonHandler {

    private static final Duration HISTORY_TOKEN_LIFETIME = Duration.ofHours(24);
    private static final Duration LIST_TOKEN_LIFETIME = Duration.ofHours(24);

    private final StepFunctionsService service;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final StepFunctionsKeyAuthorizer keyAuthorizer;
    private final SignedMarkers historyTokens = new SignedMarkers();
    private final SignedMarkers listTokens = new SignedMarkers();

    @Inject
    public StepFunctionsJsonHandler(StepFunctionsService service, ObjectMapper objectMapper, Clock clock,
                                    StepFunctionsKeyAuthorizer keyAuthorizer) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.keyAuthorizer = keyAuthorizer;
    }

    public Response handle(String action, JsonNode request, String region) {
        return handle(action, request, region, (String) null);
    }

    /**
     * @param authorization the caller's credential as {@link IamEnforcementFilter#requestAuthorization} reads it, whose
     *                      access to the customer managed key of a state machine, execution or activity is checked
     *                      where the operation reads or writes its data; null for a call no credential signs
     */
    public Response handle(String action, JsonNode request, String region, String authorization) {
        return handle(action, request, region, key -> keyAuthorizer.authorize(action, request, authorization, key));
    }

    /**
     * As {@link #handle(String, JsonNode, String, String)}, for an operation another service calls as the role
     * {@code roleArn}, whose access to the key is checked in place of a signer's.
     */
    public Response handleAsRole(String action, JsonNode request, String region, String roleArn) {
        return handle(action, request, region,
                key -> keyAuthorizer.authorizeCallingRole(action, request, roleArn, key));
    }

    private Response handle(String action, JsonNode request, String region, Consumer<EncryptionKey> keyCheck) {
        return switch (action) {
            case "CreateStateMachine" -> handleCreateStateMachine(request, region, keyCheck);
            case "UpdateStateMachine" -> handleUpdateStateMachine(request, keyCheck);
            case "DescribeStateMachine" -> handleDescribeStateMachine(request, keyCheck);
            case "ListStateMachines" -> handleListStateMachines(request, region);
            case "DeleteStateMachine" -> handleDeleteStateMachine(request);
            case "PublishStateMachineVersion" -> handlePublishStateMachineVersion(request);
            case "ListStateMachineVersions" -> handleListStateMachineVersions(request);
            case "DeleteStateMachineVersion" -> handleDeleteStateMachineVersion(request);
            case "CreateStateMachineAlias" -> handleCreateStateMachineAlias(request);
            case "DescribeStateMachineAlias" -> handleDescribeStateMachineAlias(request);
            case "ListStateMachineAliases" -> handleListStateMachineAliases(request);
            case "UpdateStateMachineAlias" -> handleUpdateStateMachineAlias(request);
            case "DeleteStateMachineAlias" -> handleDeleteStateMachineAlias(request);
            case "ValidateStateMachineDefinition" -> handleValidateStateMachineDefinition(request);
            case "TestState" -> Response.ok(service.testState(request, region)).build();
            case "StartExecution" -> handleStartExecution(request, region);
            case "StartSyncExecution" -> handleStartSyncExecution(request, region, keyCheck);
            case "DescribeExecution" -> handleDescribeExecution(request, keyCheck);
            case "DescribeStateMachineForExecution" -> handleDescribeStateMachineForExecution(request, keyCheck);
            case "ListExecutions" -> handleListExecutions(request);
            case "StopExecution" -> handleStopExecution(request);
            case "RedriveExecution" -> handleRedriveExecution(request);
            case "GetExecutionHistory" -> handleGetExecutionHistory(request, keyCheck);
            case "DescribeMapRun" -> handleDescribeMapRun(request);
            case "ListMapRuns" -> handleListMapRuns(request);
            case "UpdateMapRun" -> handleUpdateMapRun(request);
            case "SendTaskSuccess" -> handleSendTaskSuccess(request);
            case "SendTaskFailure" -> handleSendTaskFailure(request);
            case "SendTaskHeartbeat" -> handleSendTaskHeartbeat(request);
            case "CreateActivity" -> handleCreateActivity(request, region, keyCheck);
            case "DeleteActivity" -> handleDeleteActivity(request);
            case "DescribeActivity" -> handleDescribeActivity(request);
            case "ListActivities" -> handleListActivities(request, region);
            case "GetActivityTask" -> handleGetActivityTask(request, keyCheck);
            case "ListTagsForResource" -> handleListTagsForResource(request);
            case "TagResource" -> handleTagResource(request);
            case "UntagResource" -> handleUntagResource(request);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleCreateStateMachine(JsonNode request, String region, Consumer<EncryptionKey> keyCheck) {
        boolean publish = parseOptionalBoolean(request, "publish", false);
        StepFunctionsService.CreateStateMachineResult result = service.createStateMachine(
                requiredText(request, "name"),
                requiredText(request, "definition"),
                requiredText(request, "roleArn"),
                optionalText(request, "type"),
                region,
                parseTagsArray(request.path("tags")),
                request.get("loggingConfiguration"),
                request.get("tracingConfiguration"),
                request.get("encryptionConfiguration"),
                publish,
                optionalText(request, "versionDescription"),
                keyCheck
        );
        StateMachine sm = result.stateMachine();
        ObjectNode response = objectMapper.createObjectNode();
        response.put("stateMachineArn", sm.getStateMachineArn());
        response.put("creationDate", sm.getCreationDate());
        if (result.version() != null) {
            response.put(
                    "stateMachineVersionArn",
                    result.version().getStateMachineVersionArn());
        } else {
            response.putNull("stateMachineVersionArn");
        }
        return Response.ok(response).build();
    }

    private Response handleUpdateStateMachine(JsonNode request, Consumer<EncryptionKey> keyCheck) {
        String stateMachineArn = requiredText(request, "stateMachineArn");
        String definition = optionalText(request, "definition");
        String roleArn = optionalText(request, "roleArn");
        // AWS requires at least one updatable field; a bare stateMachineArn returns MissingRequiredParameter.
        if (definition == null && roleArn == null) {
            throw new AwsException("MissingRequiredParameter",
                    "Either the definition or the roleArn must be specified.", 400);
        }
        boolean publish = parseOptionalBoolean(request, "publish", false);
        StepFunctionsService.UpdateStateMachineResult result = service.updateStateMachine(
                stateMachineArn,
                new StepFunctionsService.UpdateStateMachineRequest(
                        definition,
                        roleArn,
                        request.get("loggingConfiguration"), request.has("loggingConfiguration"),
                        request.get("tracingConfiguration"), request.has("tracingConfiguration"),
                        request.get("encryptionConfiguration"), request.has("encryptionConfiguration"),
                        publish,
                        optionalText(request, "versionDescription")),
                keyCheck);
        StateMachine sm = result.stateMachine();
        ObjectNode response = objectMapper.createObjectNode();
        response.put("updateDate", sm.getUpdateDate());
        response.put("revisionId", sm.getRevisionId());
        if (result.version() != null) {
            response.put("stateMachineVersionArn", result.version().getStateMachineVersionArn());
        } else {
            response.putNull("stateMachineVersionArn");
        }
        return Response.ok(response).build();
    }

    private Response handlePublishStateMachineVersion(JsonNode request) {
        StateMachineVersion version = service.publishStateMachineVersion(
                requiredText(request, "stateMachineArn"),
                optionalText(request, "revisionId"),
                optionalText(request, "description"));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("stateMachineVersionArn", version.getStateMachineVersionArn());
        response.put("creationDate", version.getCreationDate());
        return Response.ok(response).build();
    }

    private Response handleListStateMachineVersions(JsonNode request) {
        Integer maxResults = parseOptionalInt(request, "maxResults");
        String nextToken = optionalText(request, "nextToken");
        PaginatedResult<StateMachineVersion> page = service.listStateMachineVersions(
                JsonNodes.asText(request.path("stateMachineArn")), maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("stateMachineVersions");
        for (StateMachineVersion v : page.items()) {
            ObjectNode item = array.addObject();
            item.put("stateMachineVersionArn", v.getStateMachineVersionArn());
            item.put("creationDate", v.getCreationDate());
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteStateMachineVersion(JsonNode request) {
        service.deleteStateMachineVersion(JsonNodes.asText(request.path("stateMachineVersionArn")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleCreateStateMachineAlias(JsonNode request) {
        StateMachineAlias alias = service.createStateMachineAlias(
                requiredText(request, "name"),
                optionalText(request, "description"),
                parseRoutingConfiguration(request, true));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("stateMachineAliasArn", alias.getStateMachineAliasArn());
        response.put("creationDate", alias.getCreationDate());
        return Response.ok(response).build();
    }

    private Response handleDescribeStateMachineAlias(JsonNode request) {
        StateMachineAlias alias = service.describeStateMachineAlias(
                requiredText(request, "stateMachineAliasArn"));
        return Response.ok(aliasResponse(alias)).build();
    }

    private Response handleListStateMachineAliases(JsonNode request) {
        Integer maxResults = request.hasNonNull("maxResults")
                ? JsonNodes.asInt(request.path("maxResults"), 0) : null;
        PaginatedResult<StateMachineAlias> page = service.listStateMachineAliases(
                requiredText(request, "stateMachineArn"),
                maxResults,
                optionalText(request, "nextToken"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("stateMachineAliases");
        for (StateMachineAlias alias : page.items()) {
            ObjectNode item = array.addObject();
            item.put("stateMachineAliasArn", alias.getStateMachineAliasArn());
            item.put("creationDate", alias.getCreationDate());
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleUpdateStateMachineAlias(JsonNode request) {
        boolean descriptionProvided = request.has("description");
        StateMachineAlias alias = service.updateStateMachineAlias(
                requiredText(request, "stateMachineAliasArn"),
                optionalText(request, "description"),
                descriptionProvided,
                parseRoutingConfiguration(request, false));
        return Response.ok(objectMapper.createObjectNode()
                .put("updateDate", alias.getUpdateDate())).build();
    }

    private Response handleDeleteStateMachineAlias(JsonNode request) {
        service.deleteStateMachineAlias(requiredText(request, "stateMachineAliasArn"));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode aliasResponse(StateMachineAlias alias) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("stateMachineAliasArn", alias.getStateMachineAliasArn());
        response.put("name", alias.getName());
        if (alias.getDescription() != null) {
            response.put("description", alias.getDescription());
        }
        ArrayNode routing = response.putArray("routingConfiguration");
        for (RoutingConfiguration route : alias.getRoutingConfiguration()) {
            ObjectNode item = routing.addObject();
            item.put("stateMachineVersionArn", route.getStateMachineVersionArn());
            item.put("weight", route.getWeight());
        }
        response.put("creationDate", alias.getCreationDate());
        response.put("updateDate", alias.getUpdateDate());
        return response;
    }

    private Response handleDescribeStateMachine(JsonNode request, Consumer<EncryptionKey> keyCheck) {
        boolean metadataOnly = metadataOnly(request);
        StateMachine sm = service.describeStateMachine(
                requiredText(request, "stateMachineArn"));
        service.encryptionKey(sm).ifPresent(keyCheck);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("stateMachineArn", sm.getStateMachineArn());
        response.put("name", sm.getName());
        response.put("type", sm.getType());
        response.put("status", sm.getStatus());
        response.put("creationDate", sm.getCreationDate());
        if (sm.getDescription() != null) {
            response.put("description", sm.getDescription());
        }
        putConfiguration(response, sm, metadataOnly);
        return Response.ok(response).build();
    }

    private Response handleDescribeStateMachineForExecution(JsonNode request, Consumer<EncryptionKey> keyCheck) {
        boolean metadataOnly = metadataOnly(request);
        StateMachine sm = service.describeStateMachineForExecution(requiredText(request, "executionArn"));
        service.encryptionKey(sm).ifPresent(keyCheck);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("stateMachineArn", sm.getStateMachineArn());
        response.put("name", sm.getName());
        response.put("updateDate", sm.getUpdateDate());
        putConfiguration(response, sm, metadataOnly);
        return Response.ok(response).build();
    }

    static boolean metadataOnly(JsonNode request) {
        String includedData = optionalText(request, "includedData");
        if (includedData != null
                && !"ALL_DATA".equals(includedData)
                && !"METADATA_ONLY".equals(includedData)) {
            throw new AwsException(
                    "ValidationException",
                    "includedData must be ALL_DATA or METADATA_ONLY.", 400);
        }
        return "METADATA_ONLY".equals(includedData);
    }

    /** The definition, role and settings DescribeStateMachine and DescribeStateMachineForExecution share. */
    private static void putConfiguration(ObjectNode response, StateMachine sm, boolean metadataOnly) {
        response.put("definition", metadataOnly ? "{}" : sm.getDefinition());
        response.put("roleArn", sm.getRoleArn());
        if (sm.getLoggingConfiguration() != null) {
            response.set("loggingConfiguration", sm.getLoggingConfiguration());
        }
        if (sm.getTracingConfiguration() != null) {
            response.set("tracingConfiguration", sm.getTracingConfiguration());
        }
        if (sm.getEncryptionConfiguration() != null) {
            response.set("encryptionConfiguration", sm.getEncryptionConfiguration());
        }
        String revisionId = StepFunctionsService.assignedRevisionId(sm);
        if (revisionId != null) {
            response.put("revisionId", revisionId);
        }
    }

    private Response handleListStateMachines(JsonNode request, String region) {
        Integer maxResults = parseOptionalInt(request, "maxResults");
        String nextToken = optionalText(request, "nextToken");
        StepFunctionsPaging.pageSize(maxResults, nextToken);
        PaginatedResult<StateMachine> page = service.listStateMachines(region, maxResults,
                nextToken == null ? null : listTokenPosition(nextToken, region));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("stateMachines");
        for (StateMachine sm : page.items()) {
            ObjectNode item = array.addObject();
            item.put("stateMachineArn", sm.getStateMachineArn());
            item.put("name", sm.getName());
            item.put("type", sm.getType());
            item.put("creationDate", sm.getCreationDate());
        }
        if (page.nextToken() != null) {
            response.put("nextToken", listTokens.issue(
                    clock.millis() + ":" + Digests.sha256Hex(region) + ":" + page.nextToken()));
        }
        return Response.ok(response).build();
    }

    private String listTokenPosition(String nextToken, String region) {
        String issued = listTokens.cursorOf(nextToken);
        if (issued == null) {
            throw new AwsException("InvalidToken", "The provided token is not valid.", 400);
        }
        String[] fields = issued.split(":", 3);
        long now = clock.millis();
        long issuedAt;
        try {
            issuedAt = Long.parseLong(fields[0]);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidToken", "The provided token is not valid.", 400);
        }
        if (fields.length != 3 || !fields[1].equals(Digests.sha256Hex(region))
                || issuedAt > now || now - issuedAt > LIST_TOKEN_LIFETIME.toMillis()) {
            throw new AwsException("InvalidToken", "The provided token is not valid.", 400);
        }
        return fields[2];
    }

    private Response handleDeleteStateMachine(JsonNode request) {
        service.deleteStateMachine(JsonNodes.asText(request.path("stateMachineArn")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleValidateStateMachineDefinition(JsonNode request) {
        String definition = JsonNodes.asText(request.path("definition"), null);
        String type = JsonNodes.asText(request.path("type"), null);
        String severity = JsonNodes.asText(request.path("severity"), null);
        Integer maxResults = parseOptionalInt(request, "maxResults");

        StepFunctionsService.ValidationResult result =
                service.validateStateMachineDefinition(definition, type, severity, maxResults);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("result", result.valid() ? "OK" : "FAIL");
        ArrayNode diags = response.putArray("diagnostics");
        for (StepFunctionsService.Diagnostic d : result.diagnostics()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("severity", d.severity());
            node.put("code", d.code());
            node.put("message", d.message());
            if (d.location() != null) {
                node.put("location", d.location());
            }
            diags.add(node);
        }
        response.put("truncated", result.truncated());
        return Response.ok(response).build();
    }

    private Response handleStartExecution(JsonNode request, String region) {
        Execution exec = service.startExecution(
                JsonNodes.asText(request.path("stateMachineArn"), null),
                JsonNodes.asText(request.path("name"), null),
                JsonNodes.asText(request.path("input"), null),
                region
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.put("executionArn", exec.getExecutionArn());
        response.put("startDate", exec.getStartDate());
        return Response.ok(response).build();
    }

    private Response handleStartSyncExecution(JsonNode request, String region, Consumer<EncryptionKey> keyCheck) {
        boolean metadataOnly = metadataOnly(request);
        Execution exec = service.startSyncExecution(
                JsonNodes.asText(request.path("stateMachineArn"), null),
                JsonNodes.asText(request.path("name"), null),
                JsonNodes.asText(request.path("input"), null),
                region,
                keyCheck
        );
        return Response.ok(executionResponse(exec, metadataOnly)).build();
    }

    private Response handleDescribeExecution(JsonNode request, Consumer<EncryptionKey> keyCheck) {
        boolean metadataOnly = metadataOnly(request);
        Execution exec = service.describeExecution(JsonNodes.asText(request.path("executionArn")));
        service.encryptionKey(exec).ifPresent(keyCheck);
        ObjectNode response = executionResponse(exec, metadataOnly);
        if (StepFunctionsEventPublisher.isStandard(exec)) {
            putRedrive(response, exec);
        }
        return Response.ok(response).build();
    }

    /** AWS names a reason only for an execution that cannot be redriven. */
    private void putRedrive(ObjectNode response, Execution exec) {
        response.put("redriveCount", exec.getRedriveCount());
        if (exec.getRedriveDate() != null) {
            response.put("redriveDate", exec.getRedriveDate());
        }
        String problem = service.redriveProblem(exec).orElse(null);
        response.put("redriveStatus", RedriveEligibility.status(problem));
        if (problem != null) {
            response.put("redriveStatusReason", problem);
        }
    }

    /**
     * The execution DescribeExecution and StartSyncExecution answer with. {@code METADATA_ONLY} leaves out its data,
     * which botocore marks sensitive and Step Functions stores encrypted: its input and output, and the error and
     * cause it ended with.
     */
    private ObjectNode executionResponse(Execution exec, boolean metadataOnly) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("executionArn", exec.getExecutionArn());
        response.put("stateMachineArn", exec.getStateMachineArn());
        if (exec.getStateMachineVersionArn() != null) {
            response.put("stateMachineVersionArn", exec.getStateMachineVersionArn());
        }
        if (exec.getStateMachineAliasArn() != null) {
            response.put("stateMachineAliasArn", exec.getStateMachineAliasArn());
        }
        response.put("name", exec.getName());
        response.put("status", exec.getStatus());
        response.put("startDate", exec.getStartDate());
        if (exec.getStopDate() != null) {
            response.put("stopDate", exec.getStopDate());
        }
        if (metadataOnly) {
            return response;
        }
        if (exec.getInput() != null) {
            response.put("input", exec.getInput());
        }
        if (exec.getOutput() != null) {
            response.put("output", exec.getOutput());
        }
        if (exec.getError() != null) {
            response.put("error", exec.getError());
        }
        if (exec.getCause() != null) {
            response.put("cause", exec.getCause());
        }
        return response;
    }

    private Response handleDescribeMapRun(JsonNode request) {
        MapRun mapRun = service.describeMapRun(requiredText(request, "mapRunArn"));
        return Response.ok(describeMapRunResponse(objectMapper, mapRun)).build();
    }

    private Response handleListMapRuns(JsonNode request) {
        StepFunctionsRequestShapes.check("ListMapRuns", request);
        PaginatedResult<MapRun> page = service.listMapRuns(requiredText(request, "executionArn"),
                parseOptionalInt(request, "maxResults"), optionalText(request, "nextToken"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode mapRuns = response.putArray("mapRuns");
        for (MapRun mapRun : page.items()) {
            ObjectNode item = mapRuns.addObject();
            item.put("executionArn", mapRun.getExecutionArn());
            item.put("mapRunArn", mapRun.getMapRunArn());
            item.put("stateMachineArn", mapRun.stateMachineArn());
            item.put("startDate", mapRun.getStartDate());
            putStopDate(item, mapRun);
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleUpdateMapRun(JsonNode request) {
        StepFunctionsRequestShapes.check("UpdateMapRun", request);
        JsonNode count = request.get("toleratedFailureCount");
        JsonNode percentage = request.get("toleratedFailurePercentage");
        service.updateMapRun(requiredText(request, "mapRunArn"), parseOptionalInt(request, "maxConcurrency"),
                count == null || count.isNull() ? null : JsonNodes.longValue(count),
                percentage == null || percentage.isNull() ? null : JsonNodes.decimalValue(percentage));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** A run in progress has no stop date. */
    private static void putStopDate(ObjectNode node, MapRun mapRun) {
        if (!ActiveMapRun.RUNNING.equals(mapRun.getStatus())) {
            node.put("stopDate", mapRun.getStopDate());
        }
    }

    /**
     * The wire response of {@code DescribeMapRun}, measured against us-east-1. The
     * {@code arn:aws:states:::aws-sdk:sfn:describeMapRun} Task integration renders the same node in
     * PascalCase, so this is the one place the response is described.
     *
     * <p>The tolerances are the ones the Map state declared or {@code UpdateMapRun} set, and default to zero.
     * {@code redriveDate} is absent until the run is redriven.
     */
    static ObjectNode describeMapRunResponse(ObjectMapper objectMapper, MapRun mapRun) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("mapRunArn", mapRun.getMapRunArn());
        response.put("executionArn", mapRun.getExecutionArn());
        response.put("status", mapRun.getStatus());
        response.put("startDate", mapRun.getStartDate());
        putStopDate(response, mapRun);
        response.put("maxConcurrency", mapRun.getMaxConcurrency());
        response.put("toleratedFailurePercentage", mapRun.getToleratedFailurePercentage());
        response.put("toleratedFailureCount", mapRun.getToleratedFailureCount());
        boolean running = ActiveMapRun.RUNNING.equals(mapRun.getStatus());
        putMapRunCounts(response.putObject("itemCounts"), running, mapRun.getItemCount(),
                mapRun.getRunningCount(), mapRun.getSucceededCount(), mapRun.getFailedCount(),
                mapRun.getPendingRedriveCount());
        // An ItemBatcher run has one execution per batch, so the two blocks differ there.
        putMapRunCounts(response.putObject("executionCounts"), running, mapRun.getExecutionCount(),
                mapRun.getRunningExecutionCount(), mapRun.getSucceededExecutionCount(),
                mapRun.getFailedExecutionCount(), mapRun.getPendingRedriveExecutionCount());
        response.put("redriveCount", mapRun.getRedriveCount());
        if (mapRun.getRedriveDate() != null) {
            response.put("redriveDate", mapRun.getRedriveDate());
        }
        return response;
    }

    /**
     * A failed item's result counts as written, as on AWS. What has not ended is pending or running while the run is
     * in progress, and was aborted once it is over.
     */
    private static void putMapRunCounts(ObjectNode counts, boolean inProgress, int total, int running,
                                        int succeeded, int failed, int pendingRedrive) {
        int unfinished = total - succeeded - failed;
        counts.put("pending", inProgress ? unfinished - running - pendingRedrive : 0);
        counts.put("running", inProgress ? running : 0);
        counts.put("succeeded", succeeded);
        counts.put("failed", failed);
        counts.put("timedOut", 0);
        counts.put("aborted", inProgress ? 0 : unfinished);
        counts.put("total", total);
        counts.put("resultsWritten", succeeded + failed);
        counts.put("failuresNotRedrivable", 0);
        counts.put("pendingRedrive", inProgress ? pendingRedrive : 0);
    }

    private Response handleListExecutions(JsonNode request) {
        String statusFilter = optionalText(request, "statusFilter");
        if (statusFilter != null && !EXECUTION_STATUSES.contains(statusFilter)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(statusFilter, "statusFilter", EXECUTION_STATUSES));
        }
        if ("PENDING_REDRIVE".equals(statusFilter)) {
            throw new AwsException("ValidationException",
                    "PENDING_REDRIVE execution listing is not supported.", 400);
        }
        String stateMachineArn = optionalText(request, "stateMachineArn");
        Integer maxResults = parseOptionalInt(request, "maxResults");
        String nextToken = optionalText(request, "nextToken");
        PaginatedResult<StepFunctionsService.ExecutionSnapshot> page = service.listExecutions(
                stateMachineArn, statusFilter, request.hasNonNull("redriveFilter"), maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("executions");
        for (StepFunctionsService.ExecutionSnapshot snapshot : page.items()) {
            Execution e = snapshot.execution();
            ObjectNode item = array.addObject();
            item.put("executionArn", e.getExecutionArn());
            item.put("stateMachineArn", e.getStateMachineArn());
            if (e.getStateMachineVersionArn() != null) {
                item.put("stateMachineVersionArn", e.getStateMachineVersionArn());
            }
            if (e.getStateMachineAliasArn() != null) {
                item.put("stateMachineAliasArn", e.getStateMachineAliasArn());
            }
            item.put("name", e.getName());
            item.put("status", snapshot.status());
            item.put("startDate", e.getStartDate());
            if (e.getStopDate() != null) item.put("stopDate", e.getStopDate());
            item.put("redriveCount", e.getRedriveCount());
            if (e.getRedriveDate() != null) {
                item.put("redriveDate", e.getRedriveDate());
            }
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleRedriveExecution(JsonNode request) {
        StepFunctionsRequestShapes.check("RedriveExecution", request);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("redriveDate", service.redriveExecution(requiredText(request, "executionArn"),
                optionalText(request, "clientToken")));
        return Response.ok(response).build();
    }

    private Response handleStopExecution(JsonNode request) {
        service.stopExecution(
                JsonNodes.asText(request.path("executionArn")),
                JsonNodes.asText(request.path("cause"), null),
                JsonNodes.asText(request.path("error"), null)
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.put("stopDate", EpochSeconds.fromMillis(System.currentTimeMillis()));
        return Response.ok(response).build();
    }

    private Response handleGetExecutionHistory(JsonNode request, Consumer<EncryptionKey> keyCheck) {
        String arn = JsonNodes.asText(request.path("executionArn"));
        boolean includeExecutionData = JsonNodes.asBoolean(request.path("includeExecutionData"), true);
        boolean reverseOrder = parseOptionalBoolean(request, "reverseOrder", false);
        Integer maxResults = parseOptionalInt(request, "maxResults");
        String nextToken = optionalText(request, "nextToken");
        int pageSize = StepFunctionsPaging.pageSize(maxResults, nextToken);

        PaginatedResult<HistoryEvent> page = Pagination.paginateExpiring(() -> {
            // The stored history is decrypted whether or not the response carries its data.
            service.encryptionKey(service.describeExecution(arn)).ifPresent(keyCheck);
            List<HistoryEvent> live = service.getExecutionHistory(arn);
            // Branch and iteration threads append under the history's own monitor while a client reads.
            synchronized (live) {
                return new ArrayList<>(live);
            }
        },
                event -> historyEventCursor(event, reverseOrder), pageSize, nextToken,
                historyTokenScope(arn, reverseOrder), clock, HISTORY_TOKEN_LIFETIME, historyTokens,
                token -> invalidHistoryToken());
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("events");
        for (HistoryEvent e : page.items()) {
            ObjectNode item = array.addObject();
            item.put("id", e.getId());
            item.put("timestamp", e.getTimestamp());
            item.put("type", e.getType());
            if (e.getPreviousEventId() != null) item.put("previousEventId", e.getPreviousEventId());
            if (e.getDetails() != null) {
                Map<String, Object> details = e.getDetails();
                if (!includeExecutionData) {
                    LinkedHashMap<String, Object> filtered = new LinkedHashMap<>(details);
                    filtered.keySet().removeAll(EXECUTION_DATA_FIELDS);
                    details = filtered;
                }
                item.set(historyEventDetailsField(e.getType()), objectMapper.valueToTree(details));
            }
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static String historyEventCursor(HistoryEvent event, boolean reverseOrder) {
        long position = reverseOrder ? Long.MAX_VALUE - event.getId() : event.getId();
        return String.format("%019d", position);
    }

    private static String historyTokenScope(String arn, boolean reverseOrder) {
        return Digests.sha256Hex(arn) + (reverseOrder ? "-reverse" : "-forward");
    }

    private static AwsException invalidHistoryToken() {
        return new AwsException("InvalidToken", "The provided token is not valid.", 400);
    }

    private static final Set<String> EXECUTION_DATA_FIELDS =
            Set.of("input", "inputDetails", "output", "outputDetails");
    private static final List<String> EXECUTION_STATUSES =
            List.of("SUCCEEDED", "TIMED_OUT", "PENDING_REDRIVE", "ABORTED", "FAILED", "RUNNING");

    static String historyEventDetailsField(String type) {
        if (type.endsWith("StateEntered")) {
            return "stateEnteredEventDetails";
        }
        if (type.endsWith("StateExited")) {
            return "stateExitedEventDetails";
        }
        return Character.toLowerCase(type.charAt(0)) + type.substring(1) + "EventDetails";
    }

    private Response handleSendTaskSuccess(JsonNode request) {
        service.sendTaskSuccess(JsonNodes.asText(request.path("taskToken")), JsonNodes.asText(request.path("output")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleSendTaskFailure(JsonNode request) {
        service.sendTaskFailure(
                JsonNodes.asText(request.path("taskToken")),
                // A SendTaskFailure that names no cause fails the task with an empty one, not with
                // a missing key.
                JsonNodes.asText(request.path("cause"), ""),
                JsonNodes.asText(request.path("error"), null)
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleSendTaskHeartbeat(JsonNode request) {
        service.sendTaskHeartbeat(JsonNodes.asText(request.path("taskToken")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleCreateActivity(JsonNode request, String region, Consumer<EncryptionKey> keyCheck) {
        Activity activity = service.createActivity(JsonNodes.asText(request.path("name")), region,
                parseTagsArray(request.path("tags")),
                request.hasNonNull("encryptionConfiguration") ? request.get("encryptionConfiguration") : null,
                keyCheck);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("activityArn", activity.getActivityArn());
        response.put("creationDate", activity.getCreationDate());
        return Response.ok(response).build();
    }

    private Response handleDeleteActivity(JsonNode request) {
        service.deleteActivity(JsonNodes.asText(request.path("activityArn")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeActivity(JsonNode request) {
        Activity activity = service.describeActivity(JsonNodes.asText(request.path("activityArn")));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("activityArn", activity.getActivityArn());
        response.put("name", activity.getName());
        response.put("creationDate", activity.getCreationDate());
        if (activity.getEncryptionConfiguration() != null) {
            response.set("encryptionConfiguration", activity.getEncryptionConfiguration());
        }
        return Response.ok(response).build();
    }

    private Response handleListActivities(JsonNode request, String region) {
        PaginatedResult<Activity> page = service.listActivities(region,
                parseOptionalInt(request, "maxResults"), optionalText(request, "nextToken"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("activities");
        for (Activity a : page.items()) {
            ObjectNode item = array.addObject();
            item.put("activityArn", a.getActivityArn());
            item.put("name", a.getName());
            item.put("creationDate", a.getCreationDate());
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleGetActivityTask(JsonNode request, Consumer<EncryptionKey> keyCheck) {
        String activityArn = JsonNodes.asText(request.path("activityArn"));
        String workerName = JsonNodes.asText(request.path("workerName"), null);
        ActivityTask task = service.getActivityTask(activityArn, workerName, keyCheck);
        ObjectNode response = objectMapper.createObjectNode();
        if (task != null) {
            response.put("taskToken", task.getTaskToken());
            response.put("input", task.getInput());
        }
        return Response.ok(response).build();
    }

    private Response handleListTagsForResource(JsonNode request) {
        java.util.Map<String, String> tags = service.listTags(JsonNodes.asText(request.path("resourceArn")));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("tags");
        tags.forEach((k, v) -> {
            ObjectNode entry = array.addObject();
            entry.put("key", k);
            entry.put("value", v);
        });
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request) {
        String arn = JsonNodes.asText(request.path("resourceArn"));
        JsonNode tagsNode = request.path("tags");
        if (!tagsNode.isArray()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("ValidationException", "Parameter 'tags' must be a list"))
                    .build();
        }
        service.tagResource(arn, parseTagsArray(tagsNode));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request) {
        String arn = JsonNodes.asText(request.path("resourceArn"));
        JsonNode keysNode = request.path("tagKeys");
        if (!keysNode.isArray()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("ValidationException", "Parameter 'tagKeys' must be a list"))
                    .build();
        }
        java.util.List<String> tagKeys = new java.util.ArrayList<>();
        for (JsonNode key : keysNode) {
            tagKeys.add(JsonNodes.asText(key));
        }
        service.untagResource(arn, tagKeys);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Map<String, String> parseTagsArray(JsonNode tagsNode) {
        Map<String, String> tags = new HashMap<>();
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode entry : tagsNode) {
                tags.put(JsonNodes.asText(entry.path("key")), JsonNodes.asText(entry.path("value")));
            }
        }
        return tags;
    }

    private List<RoutingConfiguration> parseRoutingConfiguration(
            JsonNode request, boolean required) {
        JsonNode routingNode = request.get("routingConfiguration");
        if (routingNode == null || routingNode.isNull()) {
            if (required) {
                throw new AwsException(
                        "MissingRequiredParameter", "routingConfiguration is required.", 400);
            }
            return null;
        }
        if (!routingNode.isArray()) {
            throw new AwsException(
                    "ValidationException", "routingConfiguration must be a list.", 400);
        }
        List<RoutingConfiguration> routing = new ArrayList<>();
        for (JsonNode item : routingNode) {
            if (!item.isObject()) {
                throw new AwsException(
                        "ValidationException",
                        "routingConfiguration entries must be objects.", 400);
            }
            String versionArn = requiredText(item, "stateMachineVersionArn");
            JsonNode weightNode = item.get("weight");
            if (weightNode == null || weightNode.isNull()) {
                throw new AwsException("MissingRequiredParameter", "weight is required.", 400);
            }
            if (!weightNode.isIntegralNumber()) {
                throw new AwsException("ValidationException", "weight must be an integer.", 400);
            }
            routing.add(new RoutingConfiguration(versionArn, JsonNodes.intValue(weightNode)));
        }
        return routing;
    }

    private static String requiredText(JsonNode request, String fieldName) {
        JsonNode node = request.get(fieldName);
        if (node == null || node.isNull()) {
            throw new AwsException("MissingRequiredParameter", fieldName + " is required.", 400);
        }
        if (!node.isString()) {
            throw new AwsException("ValidationException", fieldName + " must be a string.", 400);
        }
        return JsonNodes.asText(node);
    }

    private static String optionalText(JsonNode request, String fieldName) {
        JsonNode node = request.get(fieldName);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw new AwsException("ValidationException", fieldName + " must be a string.", 400);
        }
        return JsonNodes.asText(node);
    }

    private static boolean parseOptionalBoolean(
            JsonNode request, String fieldName, boolean defaultValue) {
        JsonNode node = request.get(fieldName);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        if (!node.isBoolean()) {
            throw new AwsException("ValidationException", fieldName + " must be a boolean.", 400);
        }
        return JsonNodes.asBoolean(node, false);
    }

    /**
     * Reads an optional integer field from the JSON request, rejecting wrong types
     * with a typed ValidationException. JsonNode.intValue() silently truncates
     * out-of-range integers, while asInt() also coerces wrong types to 0; either
     * can make an invalid value look like "use default" to the service.
     * Returns null when the field is absent or explicitly null in the JSON.
     */
    private static Integer parseOptionalInt(JsonNode request, String fieldName) {
        JsonNode node = request.get(fieldName);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            throw new AwsException("ValidationException",
                    "Value '" + node + "' at '" + fieldName
                            + "' failed to satisfy constraint: Member must be an integer.", 400);
        }
        return JsonNodes.intValue(node);
    }

}
