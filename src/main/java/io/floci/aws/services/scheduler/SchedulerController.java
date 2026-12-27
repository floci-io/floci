package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.scheduler.model.AwsVpcConfiguration;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.EventBridgeParameters;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.EventBridgePutRawEventsParameters;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.KinesisParameters;
import io.floci.aws.services.scheduler.model.NetworkConfiguration;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.SageMakerPipelineParameters;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleGroup;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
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
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * AWS EventBridge Scheduler REST endpoints.
 * Paths mirror the AWS SDK v2 SchedulerClient (e.g. {@code POST /schedule-groups/{Name}}).
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SchedulerController {

    private final SchedulerService schedulerService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SchedulerController(SchedulerService schedulerService,
                               RegionResolver regionResolver,
                               ObjectMapper objectMapper) {
        this.schedulerService = schedulerService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    // ──────────────────────────── CreateScheduleGroup ────────────────────────────

    @POST
    @Path("/schedule-groups/{name}")
    public Response createScheduleGroup(@Context HttpHeaders headers,
                                        @PathParam("name") String name,
                                        String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            Map<String, String> tags = parseTags(body);
            ScheduleGroup group = schedulerService.createScheduleGroup(name, tags, region);
            ObjectNode response = objectMapper.createObjectNode();
            response.put("ScheduleGroupArn", group.getArn());
            return Response.ok(response).build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── GetScheduleGroup ────────────────────────────

    @GET
    @Path("/schedule-groups/{name}")
    public Response getScheduleGroup(@Context HttpHeaders headers,
                                     @PathParam("name") String name) {
        String region = regionResolver.resolveRegion(headers);
        ScheduleGroup group = schedulerService.getScheduleGroup(name, region);
        Map<String, Object> response = buildGroupResponse(group);
        if (SchedulerService.DEFAULT_GROUP.equals(group.getName())) {
            // AWS lists the default group with its Arn and reads it with none.
            response.remove("Arn");
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── DeleteScheduleGroup ────────────────────────────

    @DELETE
    @Path("/schedule-groups/{name}")
    public Response deleteScheduleGroup(@Context HttpHeaders headers,
                                        @PathParam("name") String name) {
        String region = regionResolver.resolveRegion(headers);
        schedulerService.deleteScheduleGroup(name, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ──────────────────────────── ListScheduleGroups ────────────────────────────

    @GET
    @Path("/schedule-groups")
    public Response listScheduleGroups(@Context HttpHeaders headers,
                                       @QueryParam("NamePrefix") String namePrefix,
                                       @QueryParam("MaxResults") String maxResults,
                                       @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<ScheduleGroup> page = schedulerService.listScheduleGroups(namePrefix,
                Pagination.parseMaxResults(maxResults, "ValidationException"), Pagination.rawQueryToken(uriInfo, "NextToken"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("ScheduleGroups");
        for (ScheduleGroup group : page.items()) {
            items.add(objectMapper.valueToTree(buildGroupResponse(group)));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── CreateSchedule ────────────────────────────

    @POST
    @Path("/schedules/{name}")
    public Response createSchedule(@Context HttpHeaders headers,
                                   @PathParam("name") String name,
                                   String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode node = objectMapper.readTree(body != null ? body : "{}");
            ScheduleRequest req = parseScheduleRequest(node);
            req.setName(name);
            Schedule schedule = schedulerService.createSchedule(req, region);
            ObjectNode response = objectMapper.createObjectNode();
            response.put("ScheduleArn", schedule.getArn());
            return Response.ok(response).build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── GetSchedule ────────────────────────────

    @GET
    @Path("/schedules/{name}")
    public Response getSchedule(@Context HttpHeaders headers,
                                @PathParam("name") String name,
                                @QueryParam("groupName") String groupName) {
        String region = regionResolver.resolveRegion(headers);
        Schedule schedule = schedulerService.getSchedule(name, groupName, region);
        return Response.ok(buildScheduleResponse(schedule)).build();
    }

    // ──────────────────────────── UpdateSchedule ────────────────────────────

    @PUT
    @Path("/schedules/{name}")
    public Response updateSchedule(@Context HttpHeaders headers,
                                   @PathParam("name") String name,
                                   String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode node = objectMapper.readTree(body != null ? body : "{}");
            ScheduleRequest req = parseScheduleRequest(node);
            req.setName(name);
            Schedule schedule = schedulerService.updateSchedule(req, region);
            ObjectNode response = objectMapper.createObjectNode();
            response.put("ScheduleArn", schedule.getArn());
            return Response.ok(response).build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── DeleteSchedule ────────────────────────────

    @DELETE
    @Path("/schedules/{name}")
    public Response deleteSchedule(@Context HttpHeaders headers,
                                   @PathParam("name") String name,
                                   @QueryParam("groupName") String groupName) {
        String region = regionResolver.resolveRegion(headers);
        schedulerService.deleteSchedule(name, groupName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ──────────────────────────── ListSchedules ────────────────────────────

    @GET
    @Path("/schedules")
    public Response listSchedules(@Context HttpHeaders headers,
                                  @QueryParam("ScheduleGroup") String groupName,
                                  @QueryParam("NamePrefix") String namePrefix,
                                  @QueryParam("State") String state,
                                  @QueryParam("MaxResults") String maxResults,
                                  @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<Schedule> page = schedulerService.listSchedules(groupName, namePrefix, state,
                Pagination.parseMaxResults(maxResults, "ValidationException"), Pagination.rawQueryToken(uriInfo, "NextToken"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Schedules");
        for (Schedule schedule : page.items()) {
            items.add(objectMapper.valueToTree(buildScheduleSummary(schedule)));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private Map<String, Object> buildGroupResponse(ScheduleGroup group) {
        Map<String, Object> response = new HashMap<>();
        response.put("Name", group.getName());
        response.put("Arn", group.getArn());
        response.put("State", group.getState());
        // AWS gives the default group no dates.
        boolean dated = !SchedulerService.DEFAULT_GROUP.equals(group.getName());
        if (dated && group.getCreationDate() != null) {
            response.put("CreationDate", EpochSeconds.fromInstant(group.getCreationDate()));
        }
        if (dated && group.getLastModificationDate() != null) {
            response.put("LastModificationDate", EpochSeconds.fromInstant(group.getLastModificationDate()));
        }
        return response;
    }

    private Map<String, Object> buildScheduleResponse(Schedule s) {
        Map<String, Object> r = new HashMap<>();
        r.put("Name", s.getName());
        r.put("Arn", s.getArn());
        r.put("GroupName", s.getGroupName());
        r.put("State", s.getState());
        r.put("ScheduleExpression", s.getScheduleExpression());
        r.put("ScheduleExpressionTimezone", Objects.requireNonNullElse(s.getScheduleExpressionTimezone(), "UTC"));
        if (s.getFlexibleTimeWindow() != null) {
            Map<String, Object> ftw = new HashMap<>();
            ftw.put("Mode", s.getFlexibleTimeWindow().getMode());
            if (s.getFlexibleTimeWindow().getMaximumWindowInMinutes() != null) {
                ftw.put("MaximumWindowInMinutes", s.getFlexibleTimeWindow().getMaximumWindowInMinutes());
            }
            r.put("FlexibleTimeWindow", ftw);
        }
        if (s.getTarget() != null) {
            Map<String, Object> t = new HashMap<>();
            t.put("Arn", s.getTarget().getArn());
            t.put("RoleArn", s.getTarget().getRoleArn());
            if (s.getTarget().getInput() != null) {
                t.put("Input", s.getTarget().getInput());
            }
            Map<String, Object> rp = new HashMap<>();
            rp.put("MaximumEventAgeInSeconds", ScheduleDispatcher.maximumEventAgeSeconds(s));
            rp.put("MaximumRetryAttempts", ScheduleDispatcher.maximumRetryAttempts(s));
            t.put("RetryPolicy", rp);
            if (s.getTarget().getDeadLetterConfig() != null) {
                Map<String, Object> dlc = new HashMap<>();
                dlc.put("Arn", s.getTarget().getDeadLetterConfig().getArn());
                t.put("DeadLetterConfig", dlc);
            }
            if (s.getTarget().getSqsParameters() != null
                    && s.getTarget().getSqsParameters().getMessageGroupId() != null) {
                Map<String, Object> sp = new HashMap<>();
                sp.put("MessageGroupId", s.getTarget().getSqsParameters().getMessageGroupId());
                t.put("SqsParameters", sp);
            }
            if (s.getTarget().getEcsParameters() != null) {
                Map<String, Object> ep = buildEcsParametersResponse(s.getTarget().getEcsParameters());
                if (!ep.isEmpty()) {
                    t.put("EcsParameters", ep);
                }
            }
            if (s.getTarget().getKinesisParameters() != null) {
                t.put("KinesisParameters",
                        Map.of("PartitionKey", s.getTarget().getKinesisParameters().getPartitionKey()));
            }
            if (s.getTarget().getSageMakerPipelineParameters() != null) {
                t.put("SageMakerPipelineParameters",
                        buildPipelineParametersResponse(s.getTarget().getSageMakerPipelineParameters()));
            }
            if (s.getTarget().getEventBridgeParameters() != null) {
                EventBridgeParameters ebp = s.getTarget().getEventBridgeParameters();
                Map<String, Object> eb = new HashMap<>();
                if (ebp.getDetailType() != null) {
                    eb.put("DetailType", ebp.getDetailType());
                }
                if (ebp.getSource() != null) {
                    eb.put("Source", ebp.getSource());
                }
                if (!eb.isEmpty()) {
                    t.put("EventBridgeParameters", eb);
                }
            }
            if (s.getTarget().getEventBridgePutEventsV2Parameters() != null) {
                Map<String, Object> parameters = new HashMap<>();
                parameters.put("DetailType", s.getTarget().getEventBridgePutEventsV2Parameters().detailType());
                parameters.put("Source", s.getTarget().getEventBridgePutEventsV2Parameters().source());
                t.put("EventBridgePutEventsV2Parameters", parameters);
            }
            if (s.getTarget().getEventBridgePutRawEventsParameters() != null) {
                t.put("EventBridgePutRawEventsParameters",
                        Map.of("Metadata", s.getTarget().getEventBridgePutRawEventsParameters().metadata()));
            }
            r.put("Target", t);
        }
        if (s.getDescription() != null) {
            r.put("Description", s.getDescription());
        }
        r.put("ActionAfterCompletion", Objects.requireNonNullElse(s.getActionAfterCompletion(), "NONE"));
        if (s.getStartDate() != null) {
            r.put("StartDate", EpochSeconds.fromInstant(s.getStartDate()));
        }
        if (s.getEndDate() != null) {
            r.put("EndDate", EpochSeconds.fromInstant(s.getEndDate()));
        }
        if (s.getKmsKeyArn() != null) {
            r.put("KmsKeyArn", s.getKmsKeyArn());
        }
        if (s.getCreationDate() != null) {
            r.put("CreationDate", EpochSeconds.fromInstant(s.getCreationDate()));
        }
        if (s.getLastModificationDate() != null) {
            r.put("LastModificationDate", EpochSeconds.fromInstant(s.getLastModificationDate()));
        }
        return r;
    }

    private Map<String, Object> buildScheduleSummary(Schedule s) {
        Map<String, Object> r = new HashMap<>();
        r.put("Name", s.getName());
        r.put("Arn", s.getArn());
        r.put("GroupName", s.getGroupName());
        r.put("State", s.getState());
        if (s.getCreationDate() != null) {
            r.put("CreationDate", EpochSeconds.fromInstant(s.getCreationDate()));
        }
        if (s.getLastModificationDate() != null) {
            r.put("LastModificationDate", EpochSeconds.fromInstant(s.getLastModificationDate()));
        }
        if (s.getTarget() != null) {
            Map<String, Object> t = new HashMap<>();
            t.put("Arn", s.getTarget().getArn());
            r.put("Target", t);
        }
        return r;
    }

    private String textField(JsonNode node, String field) {
        JsonNode f = node.get(field);
        return (f != null && !f.isNull()) ? JsonNodes.asText(f) : null;
    }

    private Instant instantField(JsonNode node, String field) {
        JsonNode f = node.get(field);
        if (f != null && !f.isNull() && f.isNumber()) {
            long millis = Math.round(f.doubleValue() * 1_000);
            return Instant.ofEpochMilli(millis);
        }
        return null;
    }

    /**
     * Reads the PascalCase CreateSchedule / UpdateSchedule body. The Step Functions
     * {@code aws-sdk:scheduler:*} Task integrations pass the same shape as {@code Arguments},
     * so they parse it here instead of restating the mapping.
     */
    public ScheduleRequest parseScheduleRequest(JsonNode node) {
        ScheduleRequest req = new ScheduleRequest();
        req.setGroupName(textField(node, "GroupName"));
        req.setScheduleExpression(textField(node, "ScheduleExpression"));
        req.setScheduleExpressionTimezone(textField(node, "ScheduleExpressionTimezone"));
        req.setFlexibleTimeWindow(parseFlexibleTimeWindow(node.get("FlexibleTimeWindow")));
        req.setTarget(parseTarget(node.get("Target")));
        req.setDescription(textField(node, "Description"));
        req.setState(textField(node, "State"));
        req.setActionAfterCompletion(textField(node, "ActionAfterCompletion"));
        req.setStartDate(instantField(node, "StartDate"));
        req.setEndDate(instantField(node, "EndDate"));
        req.setKmsKeyArn(textField(node, "KmsKeyArn"));
        return req;
    }

    private FlexibleTimeWindow parseFlexibleTimeWindow(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        FlexibleTimeWindow ftw = new FlexibleTimeWindow();
        if (node.has("Mode")) {
            ftw.setMode(JsonNodes.asText(node.get("Mode")));
        }
        if (node.has("MaximumWindowInMinutes") && !node.get("MaximumWindowInMinutes").isNull()) {
            ftw.setMaximumWindowInMinutes(JsonNodes.asInt(node.get("MaximumWindowInMinutes"), 0));
        }
        return ftw;
    }

    private Target parseTarget(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        Target target = new Target();
        if (node.has("Arn")) {
            target.setArn(JsonNodes.asText(node.get("Arn")));
        }
        if (node.has("RoleArn")) {
            target.setRoleArn(JsonNodes.asText(node.get("RoleArn")));
        }
        if (node.has("Input") && !node.get("Input").isNull()) {
            target.setInput(JsonNodes.asText(node.get("Input")));
        }
        if (node.has("RetryPolicy") && !node.get("RetryPolicy").isNull()) {
            JsonNode rpNode = node.get("RetryPolicy");
            RetryPolicy rp = new RetryPolicy();
            if (rpNode.has("MaximumEventAgeInSeconds") && !rpNode.get("MaximumEventAgeInSeconds").isNull()) {
                rp.setMaximumEventAgeInSeconds(JsonNodes.asInt(rpNode.get("MaximumEventAgeInSeconds"), 0));
            }
            if (rpNode.has("MaximumRetryAttempts") && !rpNode.get("MaximumRetryAttempts").isNull()) {
                rp.setMaximumRetryAttempts(JsonNodes.asInt(rpNode.get("MaximumRetryAttempts"), 0));
            }
            target.setRetryPolicy(rp);
        }
        if (node.has("DeadLetterConfig") && !node.get("DeadLetterConfig").isNull()) {
            JsonNode dlcNode = node.get("DeadLetterConfig");
            DeadLetterConfig dlc = new DeadLetterConfig();
            if (dlcNode.has("Arn") && !dlcNode.get("Arn").isNull()) {
                dlc.setArn(JsonNodes.asText(dlcNode.get("Arn")));
            }
            target.setDeadLetterConfig(dlc);
        }
        if (node.has("SqsParameters") && !node.get("SqsParameters").isNull()) {
            JsonNode spNode = node.get("SqsParameters");
            SqsParameters sp = new SqsParameters();
            if (spNode.has("MessageGroupId") && !spNode.get("MessageGroupId").isNull()) {
                sp.setMessageGroupId(JsonNodes.asText(spNode.get("MessageGroupId")));
            }
            target.setSqsParameters(sp);
        }
        if (node.has("EcsParameters") && !node.get("EcsParameters").isNull()) {
            target.setEcsParameters(parseEcsParameters(node.get("EcsParameters")));
        }
        if (node.has("KinesisParameters") && !node.get("KinesisParameters").isNull()) {
            target.setKinesisParameters(
                    new KinesisParameters(JsonNodes.asText(node.get("KinesisParameters").path("PartitionKey"), null)));
        }
        if (node.hasNonNull("SageMakerPipelineParameters")) {
            target.setSageMakerPipelineParameters(parsePipelineParameters(node.get("SageMakerPipelineParameters")));
        }
        if (node.path("EventBridgePutEventsV2Parameters").isObject()) {
            JsonNode parameters = node.get("EventBridgePutEventsV2Parameters");
            target.setEventBridgePutEventsV2Parameters(new EventBridgePutEventsV2Parameters(
                    JsonNodes.asText(parameters.path("DetailType"), null),
                    JsonNodes.asText(parameters.path("Source"), null)));
        }
        if (node.path("EventBridgePutRawEventsParameters").isObject()) {
            Map<String, String> metadata = new HashMap<>();
            for (Map.Entry<String, JsonNode> entry
                    : node.get("EventBridgePutRawEventsParameters").path("Metadata").properties()) {
                metadata.put(entry.getKey(), JsonNodes.asText(entry.getValue(), null));
            }
            target.setEventBridgePutRawEventsParameters(new EventBridgePutRawEventsParameters(metadata));
        }
        if (node.has("EventBridgeParameters") && !node.get("EventBridgeParameters").isNull()) {
            JsonNode ebNode = node.get("EventBridgeParameters");
            EventBridgeParameters ebp = new EventBridgeParameters();
            if (
                ebNode.has("DetailType") &&
                !ebNode.get("DetailType").isNull() &&
                !JsonNodes.asText(ebNode.get("DetailType")).isBlank()
            ) {
                ebp.setDetailType(JsonNodes.asText(ebNode.get("DetailType")));
            }
            if (
                ebNode.has("Source") &&
                !ebNode.get("Source").isNull() &&
                !JsonNodes.asText(ebNode.get("Source")).isBlank()
            ) {
                ebp.setSource(JsonNodes.asText(ebNode.get("Source")));
            }
            if (ebp.getDetailType() == null || ebp.getSource() == null) {
                 throw new AwsException("ValidationException",
                    "EventBridgeParameters requires both DetailType and Source.", 400);
            }

            if(ebp.getDetailType().length() > 128) {
                throw new AwsException("ValidationException",
                    "EventBridgeParameters DetailType must be less than or equal to 128 characters.", 400);
            }
            if(ebp.getSource().length() > 256) {
                throw new AwsException("ValidationException",
                    "EventBridgeParameters Source must be less than or equal to 256 characters.", 400);
            }

            if(ebp.getSource().startsWith("aws.") || ebp.getSource().startsWith("aws:")) {
                throw new AwsException("ValidationException",
                    "EventBridgeParameters Source cannot start with 'aws.' or 'aws:'.", 400);
            }

            target.setEventBridgeParameters(ebp);
        }
        return target;
    }

    private static SageMakerPipelineParameters parsePipelineParameters(JsonNode node) {
        SchedulerRequestShapes.checkTypes("SageMakerPipelineParameters", node);
        if (!node.hasNonNull("PipelineParameterList")) {
            return new SageMakerPipelineParameters(null);
        }
        List<SageMakerPipelineParameters.Parameter> parameters = new ArrayList<>();
        for (JsonNode parameter : node.get("PipelineParameterList")) {
            parameters.add(parameter.isNull() ? null : new SageMakerPipelineParameters.Parameter(
                    JsonNodes.asText(parameter.path("Name"), null), JsonNodes.asText(parameter.path("Value"), null)));
        }
        return new SageMakerPipelineParameters(parameters);
    }

    private static Map<String, Object> buildPipelineParametersResponse(SageMakerPipelineParameters parameters) {
        if (parameters.pipelineParameterList() == null) {
            return Map.of();
        }
        return Map.of("PipelineParameterList", parameters.pipelineParameterList().stream()
                .map(parameter -> Map.of("Name", parameter.name(), "Value", parameter.value()))
                .toList());
    }

    private EcsParameters parseEcsParameters(JsonNode node) {
        EcsParameters ecs = new EcsParameters();
        if (node.has("CapacityProviderStrategy") && !node.get("CapacityProviderStrategy").isNull()) {
            ecs.setCapacityProviderStrategy(mapList("CapacityProviderStrategy", node.get("CapacityProviderStrategy")));
        }
        if (node.has("EnableECSManagedTags") && !node.get("EnableECSManagedTags").isNull()) {
            ecs.setEnableECSManagedTags(JsonNodes.asBoolean(node.get("EnableECSManagedTags"), false));
        }
        if (node.has("EnableExecuteCommand") && !node.get("EnableExecuteCommand").isNull()) {
            ecs.setEnableExecuteCommand(JsonNodes.asBoolean(node.get("EnableExecuteCommand"), false));
        }
        if (node.has("Group") && !node.get("Group").isNull()) {
            ecs.setGroup(JsonNodes.asText(node.get("Group")));
        }
        if (node.has("TaskDefinitionArn") && !node.get("TaskDefinitionArn").isNull()) {
            ecs.setTaskDefinitionArn(JsonNodes.asText(node.get("TaskDefinitionArn")));
        }
        if (node.has("LaunchType") && !node.get("LaunchType").isNull()) {
            ecs.setLaunchType(JsonNodes.asText(node.get("LaunchType")));
        }
        if (node.has("PlacementConstraints") && !node.get("PlacementConstraints").isNull()) {
            ecs.setPlacementConstraints(mapList("PlacementConstraints", node.get("PlacementConstraints")));
        }
        if (node.has("PlacementStrategy") && !node.get("PlacementStrategy").isNull()) {
            ecs.setPlacementStrategy(mapList("PlacementStrategy", node.get("PlacementStrategy")));
        }
        if (node.has("TaskCount") && !node.get("TaskCount").isNull()) {
            ecs.setTaskCount(JsonNodes.asInt(node.get("TaskCount"), 0));
        }
        if (node.has("PlatformVersion") && !node.get("PlatformVersion").isNull()) {
            ecs.setPlatformVersion(JsonNodes.asText(node.get("PlatformVersion")));
        }
        if (node.has("PropagateTags") && !node.get("PropagateTags").isNull()) {
            ecs.setPropagateTags(JsonNodes.asText(node.get("PropagateTags")));
        }
        if (node.has("ReferenceId") && !node.get("ReferenceId").isNull()) {
            ecs.setReferenceId(JsonNodes.asText(node.get("ReferenceId")));
        }
        if (node.has("Tags") && !node.get("Tags").isNull()) {
            ecs.setTags(mapList("Tags", node.get("Tags")));
        }
        if (node.has("NetworkConfiguration") && !node.get("NetworkConfiguration").isNull()) {
            ecs.setNetworkConfiguration(parseNetworkConfiguration(node.get("NetworkConfiguration")));
        }
        return ecs;
    }

    /**
     * Reads one of the {@code EcsParameters} lists of objects. An element that is not an object is a
     * malformed body, which AWS answers with 400 {@code SerializationException}, so the conversion
     * failure is named here instead of escaping as a server error.
     */
    private List<Map<String, Object>> mapList(String field, JsonNode node) {
        if (!node.isArray()) {
            throw malformedList(field, "objects");
        }
        try {
            return objectMapper.convertValue(node,
                    objectMapper.getTypeFactory().constructCollectionType(List.class,
                            objectMapper.getTypeFactory().constructMapType(Map.class, String.class, Object.class)));
        } catch (IllegalArgumentException | JacksonException e) {
            throw malformedList(field, "objects");
        }
    }

    /**
     * {@link #mapList(String, JsonNode)} for the {@code awsvpcConfiguration} lists of strings.
     * A number or a boolean is checked before the conversion because Jackson writes it out as a
     * string rather than refusing it, which would store a value AWS never accepts.
     */
    private List<String> stringList(String field, JsonNode node) {
        if (!node.isArray()) {
            throw malformedList(field, "strings");
        }
        for (JsonNode element : node) {
            if (!element.isString()) {
                throw malformedList(field, "strings");
            }
        }
        try {
            return objectMapper.convertValue(node,
                    objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (IllegalArgumentException | JacksonException e) {
            throw malformedList(field, "strings");
        }
    }

    private AwsException malformedList(String field, String elementType) {
        return new AwsException("SerializationException",
                "EcsParameters " + field + " must be a list of " + elementType + ".", 400);
    }

    private NetworkConfiguration parseNetworkConfiguration(JsonNode node) {
        NetworkConfiguration network = new NetworkConfiguration();
        if (node.has("awsvpcConfiguration") && !node.get("awsvpcConfiguration").isNull()) {
            network.setAwsvpcConfiguration(parseAwsVpcConfiguration(node.get("awsvpcConfiguration")));
        }
        return network;
    }

    private AwsVpcConfiguration parseAwsVpcConfiguration(JsonNode node) {
        AwsVpcConfiguration vpc = new AwsVpcConfiguration();
        if (node.has("Subnets") && !node.get("Subnets").isNull()) {
            vpc.setSubnets(stringList("Subnets", node.get("Subnets")));
        }
        if (node.has("SecurityGroups") && !node.get("SecurityGroups").isNull()) {
            vpc.setSecurityGroups(stringList("SecurityGroups", node.get("SecurityGroups")));
        }
        if (node.has("AssignPublicIp") && !node.get("AssignPublicIp").isNull()) {
            vpc.setAssignPublicIp(JsonNodes.asText(node.get("AssignPublicIp")));
        }
        return vpc;
    }

    private Map<String, Object> buildEcsParametersResponse(EcsParameters ecs) {
        Map<String, Object> ep = new HashMap<>();
        if (ecs.getCapacityProviderStrategy() != null && !ecs.getCapacityProviderStrategy().isEmpty()) {
            ep.put("CapacityProviderStrategy", ecs.getCapacityProviderStrategy());
        }
        if (ecs.getEnableECSManagedTags() != null) {
            ep.put("EnableECSManagedTags", ecs.getEnableECSManagedTags());
        }
        if (ecs.getEnableExecuteCommand() != null) {
            ep.put("EnableExecuteCommand", ecs.getEnableExecuteCommand());
        }
        if (ecs.getGroup() != null) {
            ep.put("Group", ecs.getGroup());
        }
        if (ecs.getTaskDefinitionArn() != null) {
            ep.put("TaskDefinitionArn", ecs.getTaskDefinitionArn());
        }
        if (ecs.getLaunchType() != null) {
            ep.put("LaunchType", ecs.getLaunchType());
        }
        if (ecs.getPlacementConstraints() != null && !ecs.getPlacementConstraints().isEmpty()) {
            ep.put("PlacementConstraints", ecs.getPlacementConstraints());
        }
        if (ecs.getPlacementStrategy() != null && !ecs.getPlacementStrategy().isEmpty()) {
            ep.put("PlacementStrategy", ecs.getPlacementStrategy());
        }
        if (ecs.getTaskCount() != null) {
            ep.put("TaskCount", ecs.getTaskCount());
        }
        if (ecs.getPlatformVersion() != null) {
            ep.put("PlatformVersion", ecs.getPlatformVersion());
        }
        if (ecs.getPropagateTags() != null) {
            ep.put("PropagateTags", ecs.getPropagateTags());
        }
        if (ecs.getReferenceId() != null) {
            ep.put("ReferenceId", ecs.getReferenceId());
        }
        if (ecs.getTags() != null && !ecs.getTags().isEmpty()) {
            ep.put("Tags", ecs.getTags());
        }
        if (ecs.getNetworkConfiguration() != null) {
            Map<String, Object> network = buildNetworkConfigurationResponse(ecs.getNetworkConfiguration());
            if (!network.isEmpty()) {
                ep.put("NetworkConfiguration", network);
            }
        }
        return ep;
    }

    private Map<String, Object> buildNetworkConfigurationResponse(NetworkConfiguration network) {
        Map<String, Object> result = new HashMap<>();
        if (network.getAwsvpcConfiguration() != null) {
            AwsVpcConfiguration vpc = network.getAwsvpcConfiguration();
            Map<String, Object> awsvpc = new HashMap<>();
            if (vpc.getSubnets() != null && !vpc.getSubnets().isEmpty()) {
                awsvpc.put("Subnets", vpc.getSubnets());
            }
            if (vpc.getSecurityGroups() != null && !vpc.getSecurityGroups().isEmpty()) {
                awsvpc.put("SecurityGroups", vpc.getSecurityGroups());
            }
            if (vpc.getAssignPublicIp() != null) {
                awsvpc.put("AssignPublicIp", vpc.getAssignPublicIp());
            }
            result.put("awsvpcConfiguration", awsvpc);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> parseTags(String body) {
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        Map<String, Object> parsed = objectMapper.readValue(body, Map.class);
        Object tagsObj = parsed.get("Tags");
        if (!(tagsObj instanceof List<?> tagList)) {
            return Map.of();
        }
        Map<String, String> tags = new HashMap<>();
        for (Object entry : tagList) {
            if (entry instanceof Map<?, ?> tagMap) {
                Object key = tagMap.get("Key");
                Object value = tagMap.get("Value");
                if (key != null && value != null) {
                    tags.put(key.toString(), value.toString());
                }
            }
        }
        return tags;
    }
}
