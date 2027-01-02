package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.ecs.container.EcsRequestShapes;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.CapacityProvider;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ClusterSetting;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerDependency;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.CreateClusterRequest;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EfsVolumeConfiguration;
import io.floci.aws.services.ecs.model.EnvironmentFile;
import io.floci.aws.services.ecs.model.EphemeralStorage;
import io.floci.aws.services.ecs.model.Failure;
import io.floci.aws.services.ecs.model.FirelensConfiguration;
import io.floci.aws.services.ecs.model.HealthCheck;
import io.floci.aws.services.ecs.model.KeyValuePair;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.ListTasksRequest;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.MountPoint;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.RuntimePlatform;
import io.floci.aws.services.ecs.model.Secret;
import io.floci.aws.services.ecs.model.ServiceDeployment;
import io.floci.aws.services.ecs.model.ServiceRevision;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskOverride;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import io.floci.aws.services.ecs.model.Volume;
import io.floci.aws.services.ecs.model.VolumeFrom;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;

@ApplicationScoped
public class EcsJsonHandler {

    private final EcsService service;
    private final EcsResponseWriter writer;
    private final ObjectMapper objectMapper;
    private final HostVolumePolicy hostVolumePolicy;

    @Inject
    public EcsJsonHandler(EcsService service, EcsResponseWriter writer, ObjectMapper objectMapper,
                          HostVolumePolicy hostVolumePolicy) {
        this.service = service;
        this.writer = writer;
        this.objectMapper = objectMapper;
        this.hostVolumePolicy = hostVolumePolicy;
    }

    /** Builds its own response writer, for callers that assemble the handler without CDI. */
    public EcsJsonHandler(EcsService service, ObjectMapper objectMapper, HostVolumePolicy hostVolumePolicy) {
        this(service, new EcsResponseWriter(service, objectMapper), objectMapper, hostVolumePolicy);
    }

    public Response handle(String action, JsonNode request, String region) {
        return handle(action, request, region, null);
    }

    /** Handles {@code sent} without its nulls: a null member is one the caller left out. */
    public Response handle(String action, JsonNode sent, String region, URI requestBaseUri) {
        JsonNode request = JsonNodes.withoutNulls(sent);
        return switch (action) {
            // Clusters
            case "CreateCluster" -> handleCreateCluster(request, region);
            case "DescribeClusters" -> handleDescribeClusters(request, region);
            case "ListClusters" -> handleListClusters(request, region);
            case "DeleteCluster" -> handleDeleteCluster(request, region);
            case "UpdateCluster" -> handleUpdateCluster(request, region);
            case "UpdateClusterSettings" -> handleUpdateClusterSettings(request, region);
            case "PutClusterCapacityProviders" -> handlePutClusterCapacityProviders(request, region);

            case "RegisterTaskDefinition" -> handleRegisterTaskDefinition(request, region);
            case "DescribeTaskDefinition" -> handleDescribeTaskDefinition(request, region);
            case "ListTaskDefinitions" -> handleListTaskDefinitions(request, region);
            case "ListTaskDefinitionFamilies" -> handleListTaskDefinitionFamilies(request, region);
            case "DeregisterTaskDefinition" -> handleDeregisterTaskDefinition(request, region);
            case "DeleteTaskDefinitions" -> handleDeleteTaskDefinitions(request, region);

            case "RunTask" -> handleRunTask(request, region);
            case "StartTask" -> handleStartTask(request, region);
            case "StopTask" -> handleStopTask(request, region);
            case "DescribeTasks" -> handleDescribeTasks(request, region);
            case "ListTasks" -> handleListTasks(request, region);
            case "UpdateTaskProtection" -> handleUpdateTaskProtection(request, region);
            case "GetTaskProtection" -> handleGetTaskProtection(request, region);
            case "ExecuteCommand" -> handleExecuteCommand(request, region, requestBaseUri);

            case "CreateService" -> handleCreateService(request, region);
            case "UpdateService" -> handleUpdateService(request, region);
            case "DeleteService" -> handleDeleteService(request, region);
            case "DescribeServices" -> handleDescribeServices(request, region);
            case "ListServices" -> handleListServices(request, region);
            case "ListServicesByNamespace" -> handleListServicesByNamespace(request, region);

            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "ListTagsForResource" -> handleListTagsForResource(request, region);

            case "PutAccountSetting" -> handlePutAccountSetting(request, region);
            case "PutAccountSettingDefault" -> handlePutAccountSettingDefault(request, region);
            case "DeleteAccountSetting" -> handleDeleteAccountSetting(request, region);
            case "ListAccountSettings" -> handleListAccountSettings(request, region);

            case "PutAttributes" -> handlePutAttributes(request, region);
            case "DeleteAttributes" -> handleDeleteAttributes(request, region);
            case "ListAttributes" -> handleListAttributes(request, region);

            case "RegisterContainerInstance" -> handleRegisterContainerInstance(request, region);
            case "DeregisterContainerInstance" -> handleDeregisterContainerInstance(request, region);
            case "DescribeContainerInstances" -> handleDescribeContainerInstances(request, region);
            case "ListContainerInstances" -> handleListContainerInstances(request, region);
            case "UpdateContainerAgent" -> handleUpdateContainerAgent(request, region);
            case "UpdateContainerInstancesState" -> handleUpdateContainerInstancesState(request, region);

            case "CreateCapacityProvider" -> handleCreateCapacityProvider(request, region);
            case "UpdateCapacityProvider" -> handleUpdateCapacityProvider(request, region);
            case "DeleteCapacityProvider" -> handleDeleteCapacityProvider(request, region);
            case "DescribeCapacityProviders" -> handleDescribeCapacityProviders(request, region);

            case "CreateTaskSet" -> handleCreateTaskSet(request, region);
            case "UpdateTaskSet" -> handleUpdateTaskSet(request, region);
            case "DeleteTaskSet" -> handleDeleteTaskSet(request, region);
            case "DescribeTaskSets" -> handleDescribeTaskSets(request, region);
            case "UpdateServicePrimaryTaskSet" -> handleUpdateServicePrimaryTaskSet(request, region);

            case "DescribeServiceDeployments" -> handleDescribeServiceDeployments(request, region);
            case "ListServiceDeployments" -> handleListServiceDeployments(request, region);
            case "DescribeServiceRevisions" -> handleDescribeServiceRevisions(request, region);

            case "SubmitTaskStateChange" -> handleSubmitTaskStateChange(request, region);
            case "SubmitContainerStateChange" -> handleSubmitContainerStateChange(request, region);
            case "SubmitAttachmentStateChanges" -> handleSubmitAttachmentStateChanges(request, region);
            case "DiscoverPollEndpoint" -> handleDiscoverPollEndpoint(request, region);

            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation",
                            "Operation " + action + " is not supported."))
                    .build();
        };
    }

    // ── Clusters ──────────────────────────────────────────────────────────────

    private Response handleCreateCluster(JsonNode req, String region) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName(req.has("clusterName") ? JsonNodes.asText(req.path("clusterName")) : null);
        request.setTags(parseTagMap(req.path("tags")));
        request.setSettings(parseClusterSettings(req.path("settings")));
        request.setConfiguration(parseRawObject(req.path("configuration")));
        request.setServiceConnectDefaults(parseRawObject(req.path("serviceConnectDefaults")));
        if (req.has("capacityProviders")) {
            request.setCapacityProviders(jsonArrayToList(req.path("capacityProviders")));
        }
        if (req.has("defaultCapacityProviderStrategy")) {
            request.setDefaultCapacityProviderStrategy(
                    parseRawObjectList(req.path("defaultCapacityProviderStrategy")));
        }
        EcsCluster cluster = service.createCluster(request, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("cluster", writer.clusterNode(cluster));
        return Response.ok(resp).build();
    }

    private Response handleDescribeClusters(JsonNode req, String region) {
        List<String> clusterIds = jsonArrayToList(req.path("clusters"));
        Set<String> include = parseClusterIncludes(req.path("include"));
        EcsService.DescribeClustersResult found = service.describeClustersDetailed(clusterIds, region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        found.clusters().forEach(c -> arr.add(writer.clusterNode(c, include)));
        resp.set("clusters", arr);
        ArrayNode failures = objectMapper.createArrayNode();
        found.failures().forEach(f -> failures.add(writer.failureNode(f)));
        resp.set("failures", failures);
        return Response.ok(resp).build();
    }

    /** Rejects an unknown include the way ECS does, rather than silently returning less. */
    private Set<String> parseClusterIncludes(JsonNode node) {
        List<String> requested = jsonArrayToList(node);
        validateIncludes(requested, EcsResponseWriter.ALL_CLUSTER_INCLUDES);
        return Set.copyOf(requested);
    }

    /** The two fields DescribeContainerInstances withholds unless the request asks for them. */
    private static final Set<String> CONTAINER_INSTANCE_INCLUDES =
            Set.of("TAGS", "CONTAINER_INSTANCE_HEALTH");

    private static void validateIncludes(List<String> requested, Set<String> allowed) {
        for (String value : requested) {
            if (!allowed.contains(value)) {
                throw new AwsException("InvalidParameterException",
                        "Invalid include value: " + value, 400);
            }
        }
    }

    private Response handleListClusters(JsonNode req, String region) {
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null;
        String nextToken = req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null;
        EcsService.ListPage page = service.listClusters(maxResults, nextToken, region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.arns().forEach(arr::add);
        resp.set("clusterArns", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private Response handleDeleteCluster(JsonNode req, String region) {
        String clusterId = JsonNodes.asText(req.path("cluster"));
        EcsCluster cluster = service.deleteCluster(clusterId, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("cluster", writer.clusterNode(cluster));
        return Response.ok(resp).build();
    }

    private Response handleUpdateCluster(JsonNode req, String region) {
        String clusterId = JsonNodes.asText(req.path("cluster"));
        List<ClusterSetting> settings = parseClusterSettings(req.path("settings"));
        EcsCluster cluster = service.updateCluster(clusterId, settings,
                parseRawObject(req.path("configuration")),
                parseRawObject(req.path("serviceConnectDefaults")), region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("cluster", writer.clusterNode(cluster));
        return Response.ok(resp).build();
    }

    private Response handleUpdateClusterSettings(JsonNode req, String region) {
        String clusterId = JsonNodes.asText(req.path("cluster"));
        List<ClusterSetting> settings = parseClusterSettings(req.path("settings"));
        EcsCluster cluster = service.updateClusterSettings(clusterId, settings, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("cluster", writer.clusterNode(cluster));
        return Response.ok(resp).build();
    }

    private Response handlePutClusterCapacityProviders(JsonNode req, String region) {
        String clusterId = JsonNodes.asText(req.path("cluster"));
        List<String> providers = jsonArrayToList(req.path("capacityProviders"));
        List<Map<String, Object>> defaultStrategy = parseRawObjectList(req.path("defaultCapacityProviderStrategy"));
        EcsCluster cluster = service.putClusterCapacityProviders(clusterId, providers, defaultStrategy, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("cluster", writer.clusterNode(cluster));
        return Response.ok(resp).build();
    }

    // ── Task definitions ──────────────────────────────────────────────────────

    /** Members of RegisterTaskDefinition the parser consumes; the rest round-trips verbatim. */
    private static final Set<String> TASK_DEFINITION_CONSUMED = Set.of(
            "family", "containerDefinitions", "networkMode", "cpu", "memory", "taskRoleArn",
            "executionRoleArn", "requiresCompatibilities", "volumes", "runtimePlatform",
            "ephemeralStorage", "pidMode", "ipcMode", "tags");

    private Response handleRegisterTaskDefinition(JsonNode req, String region) {
        RegisterTaskDefinitionRequest request = new RegisterTaskDefinitionRequest();
        request.setFamily(JsonNodes.asText(req.path("family")));
        request.setContainerDefinitions(parseContainerDefinitions(req.path("containerDefinitions")));
        request.setNetworkMode(parseEnum(req, "networkMode", NetworkMode.class));
        request.setCpu(req.has("cpu") ? JsonNodes.asText(req.path("cpu")) : null);
        request.setMemory(req.has("memory") ? JsonNodes.asText(req.path("memory")) : null);
        request.setTaskRoleArn(req.hasNonNull("taskRoleArn") ? JsonNodes.asText(req.path("taskRoleArn")) : null);
        request.setExecutionRoleArn(req.hasNonNull("executionRoleArn")
                ? JsonNodes.asText(req.path("executionRoleArn")) : null);
        request.setRequiresCompatibilities(parseCompatibilities(req.path("requiresCompatibilities")));
        request.setVolumes(parseVolumes(req.path("volumes")));
        validateMountSources(request.getContainerDefinitions(), request.getVolumes());
        request.setRuntimePlatform(parseRuntimePlatform(req.path("runtimePlatform")));
        request.setEphemeralStorage(parseEphemeralStorage(req.path("ephemeralStorage")));
        request.setPidMode(parseChoice(req, "pidMode", PID_MODES));
        request.setIpcMode(parseChoice(req, "ipcMode", IPC_MODES));
        request.setTags(parseTagMap(req.path("tags")));
        request.setUnparsed(EcsJsonPassthrough.capture(req, objectMapper, TASK_DEFINITION_CONSUMED));

        TaskDefinition td = service.registerTaskDefinition(request, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("taskDefinition", writer.taskDefinitionNode(td));
        if (td.getTags() != null && !td.getTags().isEmpty()) {
            resp.set("tags", writer.tagsNode(td.getTags()));
        }
        return Response.ok(resp).build();
    }

    private Response handleDescribeTaskDefinition(JsonNode req, String region) {
        String tdRef = JsonNodes.asText(req.path("taskDefinition"));
        TaskDefinition td = service.describeTaskDefinition(tdRef, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("taskDefinition", writer.taskDefinitionNode(td));
        // DescribeTaskDefinition reports tags at the top level, and only when asked for them.
        if (jsonArrayToList(req.path("include")).contains("TAGS")
                && td.getTags() != null && !td.getTags().isEmpty()) {
            resp.set("tags", writer.tagsNode(td.getTags()));
        }
        return Response.ok(resp).build();
    }

    private Response handleListTaskDefinitions(JsonNode req, String region) {
        String familyPrefix = req.has("familyPrefix") ? JsonNodes.asText(req.path("familyPrefix")) : null;
        String status = parseChoice(req, "status", TASK_DEFINITION_STATUSES);
        String sort = parseChoice(req, "sort", SORT_ORDERS);
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null;
        String nextToken = req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null;

        EcsService.ListPage page = service.listTaskDefinitions(region, familyPrefix, status, sort,
                maxResults, nextToken);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.arns().forEach(arr::add);
        resp.set("taskDefinitionArns", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private Response handleListTaskDefinitionFamilies(JsonNode req, String region) {
        String familyPrefix = req.has("familyPrefix") ? JsonNodes.asText(req.path("familyPrefix")) : null;
        String status = parseChoice(req, "status", FAMILY_STATUSES);
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null;
        String nextToken = req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null;

        EcsService.ListPage page = service.listTaskDefinitionFamilies(region, familyPrefix, status,
                maxResults, nextToken);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.arns().forEach(arr::add);
        resp.set("families", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private Response handleDeregisterTaskDefinition(JsonNode req, String region) {
        String tdRef = JsonNodes.asText(req.path("taskDefinition"));
        TaskDefinition td = service.deregisterTaskDefinition(tdRef, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("taskDefinition", writer.taskDefinitionNode(td));
        return Response.ok(resp).build();
    }

    private Response handleDeleteTaskDefinitions(JsonNode req, String region) {
        List<String> refs = jsonArrayToList(req.path("taskDefinitions"));
        List<TaskDefinition> deleted = service.deleteTaskDefinitions(refs, region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        deleted.forEach(td -> arr.add(writer.taskDefinitionNode(td)));
        resp.set("taskDefinitions", arr);
        resp.set("failures", objectMapper.createArrayNode());
        return Response.ok(resp).build();
    }

    // ── Tasks ─────────────────────────────────────────────────────────────────

    private Response handleRunTask(JsonNode req, String region) {
        RunTaskRequest request = parseRunTaskRequest(req);
        List<EcsTask> launched = service.runTask(request, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        launched.forEach(t -> arr.add(writer.taskNode(t)));
        resp.set("tasks", arr);
        resp.set("failures", objectMapper.createArrayNode());
        return Response.ok(resp).build();
    }

    private Response handleStartTask(JsonNode req, String region) {
        RunTaskRequest request = parseRunTaskRequest(req);
        request.setContainerInstances(jsonArrayToList(req.path("containerInstances")));
        List<EcsTask> launched = service.startTask(request, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        launched.forEach(t -> arr.add(writer.taskNode(t)));
        resp.set("tasks", arr);
        resp.set("failures", objectMapper.createArrayNode());
        return Response.ok(resp).build();
    }

    /** Parses a RunTask request. Reused by Scheduler's ECS targets. */
    public RunTaskRequest parseRunTaskRequest(JsonNode req) {
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null);
        request.setTaskDefinition(JsonNodes.asText(req.path("taskDefinition")));
        request.setCount(JsonNodes.asInt(req.path("count"), 1));
        request.setLaunchType(parseEnum(req, "launchType", LaunchType.class));
        request.setCapacityProviderStrategy(parseCapacityProviderStrategy(req.path("capacityProviderStrategy")));
        request.setGroup(req.has("group") ? JsonNodes.asText(req.path("group")) : null);
        request.setStartedBy(req.has("startedBy") ? JsonNodes.asText(req.path("startedBy")) : null);
        request.setOverrides(parseTaskOverride(req.path("overrides")));
        request.setNetworkConfiguration(parseNetworkConfiguration(req.path("networkConfiguration")));
        request.setPlatformVersion(req.hasNonNull("platformVersion")
                ? JsonNodes.asText(req.path("platformVersion")) : null);
        request.setEnableExecuteCommand(JsonNodes.asBoolean(req.path("enableExecuteCommand"), false));
        request.setReferenceId(req.has("referenceId") ? JsonNodes.asText(req.path("referenceId")) : null);
        readRunTaskTagging(req, request);
        return request;
    }

    /**
     * Reads the members of a RunTask request that tag the tasks it launches, {@code tags}, {@code propagateTags} and
     * {@code enableECSManagedTags}, into {@code request}, as a direct RunTask reads them: a Step Functions
     * {@code ecs:runTask} task, whose tags are authorized as a direct RunTask's are, tags its tasks the same way.
     */
    public void readRunTaskTagging(JsonNode req, RunTaskRequest request) {
        request.setEnableECSManagedTags(JsonNodes.asBoolean(req.path("enableECSManagedTags"), false));
        request.setPropagateTags(parseChoice(req, "propagateTags", PROPAGATE_TAGS));
        request.setTags(parseTagMap(req.path("tags")));
    }

    /**
     * {@code request} as the body of the RunTask request {@link #parseRunTaskRequest} reads it from: each member it
     * holds under its own name, its tags a list of {@code key} and {@code value} pairs. A service launching tasks for
     * a caller has that request authorized as the same request made directly.
     */
    public ObjectNode runTaskRequestNode(RunTaskRequest request) {
        ObjectNode node = objectMapper.valueToTree(request);
        withoutNulls(node);
        node.remove("tags");
        if (request.getTags() != null && !request.getTags().isEmpty()) {
            ArrayNode tags = node.putArray("tags");
            request.getTags().forEach((key, value) -> tags.addObject().put("key", key).put("value", value));
        }
        return node;
    }

    private static void withoutNulls(JsonNode node) {
        if (node instanceof ObjectNode object) {
            List<String> empty = new ArrayList<>();
            object.properties().forEach(member -> {
                if (member.getValue().isNull()) {
                    empty.add(member.getKey());
                } else {
                    withoutNulls(member.getValue());
                }
            });
            empty.forEach(object::remove);
        } else if (node instanceof ArrayNode array) {
            array.forEach(EcsJsonHandler::withoutNulls);
        }
    }

    private Response handleStopTask(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String task = JsonNodes.asText(req.path("task"));
        String reason = req.has("reason") ? JsonNodes.asText(req.path("reason")) : null;

        EcsTask stopped = service.stopTask(cluster, task, reason, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("task", writer.taskNode(stopped));
        return Response.ok(resp).build();
    }

    private Response handleDescribeTasks(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<String> taskRefs = jsonArrayToList(req.path("tasks"));
        boolean includeTags = jsonArrayToList(req.path("include")).contains("TAGS");
        EcsService.DescribeTasksResult found = service.describeTasksDetailed(cluster, taskRefs, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        found.tasks().forEach(t -> arr.add(writer.taskNode(t, includeTags)));
        resp.set("tasks", arr);
        ArrayNode failures = objectMapper.createArrayNode();
        found.failures().forEach(f -> failures.add(writer.failureNode(f)));
        resp.set("failures", failures);
        return Response.ok(resp).build();
    }

    private Response handleListTasks(JsonNode req, String region) {
        ListTasksRequest request = new ListTasksRequest();
        request.setCluster(req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null);
        request.setContainerInstance(req.hasNonNull("containerInstance")
                ? JsonNodes.asText(req.path("containerInstance")) : null);
        request.setDesiredStatus(parseChoice(req, "desiredStatus", DESIRED_STATUSES));
        request.setFamily(req.has("family") ? JsonNodes.asText(req.path("family")) : null);
        request.setLaunchType(parseEnum(req, "launchType", LaunchType.class));
        request.setServiceName(req.has("serviceName") ? JsonNodes.asText(req.path("serviceName")) : null);
        request.setStartedBy(req.hasNonNull("startedBy") ? JsonNodes.asText(req.path("startedBy")) : null);
        request.setMaxResults(req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null);
        request.setNextToken(req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null);

        EcsService.ListPage result = service.listTasks(request, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        result.arns().forEach(arr::add);
        resp.set("taskArns", arr);
        if (result.nextToken() != null) {
            resp.put("nextToken", result.nextToken());
        }
        return Response.ok(resp).build();
    }

    private Response handleUpdateTaskProtection(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<String> taskRefs = jsonArrayToList(req.path("tasks"));
        boolean protectionEnabled = JsonNodes.asBoolean(req.path("protectionEnabled"), false);
        Integer expiresInMinutes = req.has("expiresInMinutes") ? JsonNodes.asInt(req.path("expiresInMinutes"), 0) : null;

        return taskProtection(service.updateTaskProtection(cluster, taskRefs, protectionEnabled, expiresInMinutes,
                region));
    }

    private Response handleGetTaskProtection(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<String> taskRefs = jsonArrayToList(req.path("tasks"));

        return taskProtection(service.getTaskProtection(cluster, taskRefs, region));
    }

    private Response taskProtection(EcsService.TaskProtectionResult result) {
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = resp.putArray("protectedTasks");
        result.protectedTasks().forEach(task -> arr.add(writer.protectedTaskNode(task)));
        ArrayNode failures = resp.putArray("failures");
        result.failures().forEach(failure -> failures.add(writer.failureNode(failure)));
        return Response.ok(resp).build();
    }

    private Response handleExecuteCommand(JsonNode req, String region, URI requestBaseUri) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String task = JsonNodes.asText(req.path("task"));
        String container = req.hasNonNull("container") ? JsonNodes.asText(req.path("container")) : null;
        String command = JsonNodes.asText(req.path("command"), null);
        boolean interactive = JsonNodes.asBoolean(req.path("interactive"), false);

        EcsService.ExecuteCommandResult result =
                service.executeCommand(cluster, task, container, command, interactive, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("clusterArn", result.task().getClusterArn());
        resp.put("taskArn", result.task().getTaskArn());
        resp.put("containerName", result.container().getName());
        if (result.container().getContainerArn() != null) {
            resp.put("containerArn", result.container().getContainerArn());
        }
        resp.put("interactive", interactive);
        ObjectNode session = resp.putObject("session");
        session.put("sessionId", result.session().sessionId());
        session.put("streamUrl", service.execStreamUrl(result.session(), requestBaseUri));
        session.put("tokenValue", result.session().tokenValue());
        return Response.ok(resp).build();
    }

    // ── Services ──────────────────────────────────────────────────────────────

    /**
     * Members of CreateService the parser consumes. {@code clientToken} is deliberately not
     * round-tripped: it is a request-only member and has no place on the Service shape.
     */
    private static final Set<String> SERVICE_CONSUMED = Set.of(
            "cluster", "serviceName", "taskDefinition", "service", "desiredCount", "launchType",
            "capacityProviderStrategy", "platformVersion", "loadBalancers", "serviceRegistries",
            "networkConfiguration", "tags", "schedulingStrategy", "deploymentController",
            "availabilityZoneRebalancing", "serviceConnectConfiguration", "deploymentConfiguration",
            "enableExecuteCommand", "enableECSManagedTags", "propagateTags",
            "healthCheckGracePeriodSeconds", "role", "clientToken", "forceNewDeployment");

    private Response handleCreateService(JsonNode req, String region) {
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster(req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null);
        request.setServiceName(JsonNodes.asText(req.path("serviceName")));
        request.setTaskDefinition(JsonNodes.asText(req.path("taskDefinition")));
        request.setDesiredCount(JsonNodes.asInt(req.path("desiredCount"), 1));
        request.setLaunchType(parseEnum(req, "launchType", LaunchType.class));
        request.setCapacityProviderStrategy(parseCapacityProviderStrategy(req.path("capacityProviderStrategy")));
        request.setPlatformVersion(req.hasNonNull("platformVersion")
                ? JsonNodes.asText(req.path("platformVersion")) : null);
        request.setLoadBalancers(parseLoadBalancers(req.path("loadBalancers")));
        request.setServiceRegistries(parseRawObjectList(req.path("serviceRegistries")));
        request.setNetworkConfiguration(parseNetworkConfiguration(req.path("networkConfiguration")));
        request.setTags(parseTagMap(req.path("tags")));
        request.setSchedulingStrategy(parseChoice(req, "schedulingStrategy", SCHEDULING_STRATEGIES));
        request.setDeploymentControllerType(parseChoice(req.path("deploymentController"), "type",
                "deploymentController.type", DEPLOYMENT_CONTROLLER_TYPES));
        request.setAvailabilityZoneRebalancing(parseChoice(req, "availabilityZoneRebalancing", AZ_REBALANCING));
        request.setServiceConnectConfiguration(parseRawObject(req.path("serviceConnectConfiguration")));
        request.setDeploymentConfiguration(parseRawObject(req.path("deploymentConfiguration")));
        request.setEnableExecuteCommand(JsonNodes.asBoolean(req.path("enableExecuteCommand"), false));
        request.setEnableECSManagedTags(JsonNodes.asBoolean(req.path("enableECSManagedTags"), false));
        request.setPropagateTags(parseChoice(req, "propagateTags", PROPAGATE_TAGS));
        request.setHealthCheckGracePeriodSeconds(req.hasNonNull("healthCheckGracePeriodSeconds")
                ? JsonNodes.asInt(req.path("healthCheckGracePeriodSeconds"), 0) : null);
        request.setRoleArn(req.hasNonNull("role") ? JsonNodes.asText(req.path("role")) : null);
        request.setUnparsed(EcsJsonPassthrough.capture(req, objectMapper, SERVICE_CONSUMED));

        EcsServiceModel svc = service.createService(request, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("service", writer.serviceNode(svc));
        return Response.ok(resp).build();
    }

    private Response handleUpdateService(JsonNode req, String region) {
        UpdateServiceRequest request = new UpdateServiceRequest();
        request.setCluster(req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null);
        request.setService(JsonNodes.asText(req.path("service")));
        request.setTaskDefinition(req.has("taskDefinition") ? JsonNodes.asText(req.path("taskDefinition")) : null);
        request.setDesiredCount(req.has("desiredCount") ? JsonNodes.asInt(req.path("desiredCount"), 0) : null);
        request.setNetworkConfiguration(parseNetworkConfiguration(req.path("networkConfiguration")));
        request.setAvailabilityZoneRebalancing(parseChoice(req, "availabilityZoneRebalancing", AZ_REBALANCING));
        request.setForceNewDeployment(JsonNodes.asBoolean(req.path("forceNewDeployment"), false));
        request.setServiceConnectConfiguration(parseRawObject(req.path("serviceConnectConfiguration")));
        request.setCapacityProviderStrategy(parseCapacityProviderStrategy(req.path("capacityProviderStrategy")));
        request.setPlatformVersion(req.hasNonNull("platformVersion")
                ? JsonNodes.asText(req.path("platformVersion")) : null);
        request.setEnableExecuteCommand(req.hasNonNull("enableExecuteCommand")
                ? JsonNodes.asBoolean(req.path("enableExecuteCommand"), false) : null);
        request.setEnableECSManagedTags(req.hasNonNull("enableECSManagedTags")
                ? JsonNodes.asBoolean(req.path("enableECSManagedTags"), false) : null);
        request.setPropagateTags(parseChoice(req, "propagateTags", PROPAGATE_TAGS));
        request.setHealthCheckGracePeriodSeconds(req.hasNonNull("healthCheckGracePeriodSeconds")
                ? JsonNodes.asInt(req.path("healthCheckGracePeriodSeconds"), 0) : null);
        request.setDeploymentConfiguration(parseRawObject(req.path("deploymentConfiguration")));
        if (req.has("loadBalancers")) {
            request.setLoadBalancers(parseLoadBalancers(req.path("loadBalancers")));
        }
        if (req.has("serviceRegistries")) {
            request.setServiceRegistries(parseRawObjectList(req.path("serviceRegistries")));
        }
        request.setUnparsed(EcsJsonPassthrough.capture(req, objectMapper, SERVICE_CONSUMED));

        EcsServiceModel svc = service.updateService(request, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("service", writer.serviceNode(svc));
        return Response.ok(resp).build();
    }

    private List<EcsLoadBalancer> parseLoadBalancers(JsonNode node) {
        List<EcsLoadBalancer> result = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return result;
        }
        for (JsonNode lb : node) {
            String targetGroupArn = lb.hasNonNull("targetGroupArn")
                    ? JsonNodes.asText(lb.path("targetGroupArn")) : null;
            String loadBalancerName = lb.hasNonNull("loadBalancerName")
                    ? JsonNodes.asText(lb.path("loadBalancerName")) : null;
            String containerName = lb.hasNonNull("containerName")
                    ? JsonNodes.asText(lb.path("containerName")) : null;
            Integer containerPort = lb.hasNonNull("containerPort")
                    ? JsonNodes.asInt(lb.path("containerPort"), 0) : null;

            // AWS rejects malformed loadBalancers entries with InvalidParameterException.
            // containerName + containerPort are always required; an entry must target
            // either a target group (ALB/NLB) or a classic load balancer by name.
            if (containerName == null || containerName.isBlank()) {
                throw new AwsException("InvalidParameterException",
                        "loadBalancers entry is missing the required containerName.", 400);
            }
            if (containerPort == null) {
                throw new AwsException("InvalidParameterException",
                        "loadBalancers entry is missing the required containerPort.", 400);
            }
            boolean hasTargetGroup = targetGroupArn != null && !targetGroupArn.isBlank();
            boolean hasLoadBalancerName = loadBalancerName != null && !loadBalancerName.isBlank();
            if (!hasTargetGroup && !hasLoadBalancerName) {
                throw new AwsException("InvalidParameterException",
                        "loadBalancers entry must specify either targetGroupArn or loadBalancerName.", 400);
            }

            EcsLoadBalancer m = new EcsLoadBalancer();
            m.setTargetGroupArn(targetGroupArn);
            m.setLoadBalancerName(loadBalancerName);
            m.setContainerName(containerName);
            m.setContainerPort(containerPort);
            // The blue/green listener and alternate target group wiring, kept raw: Floci shifts no
            // traffic, but a service created with it has to read back with it.
            m.setAdvancedConfiguration(parseRawObject(lb.path("advancedConfiguration")));
            result.add(m);
        }
        return result;
    }

    /** Parse an ECS {@code networkConfiguration} node (camelCase, as the data-plane API uses).
     *  Public so the Step Functions ecs:runTask integration can reuse it after recasing its
     *  PascalCase input, rather than duplicating the awsvpc parsing. */
    public NetworkConfiguration parseNetworkConfiguration(JsonNode node) {
        if (node == null || !node.isObject() || !node.hasNonNull("awsvpcConfiguration")) {
            return null;
        }
        JsonNode awsvpc = node.path("awsvpcConfiguration");
        AwsVpcConfiguration awsvpcConfig = new AwsVpcConfiguration();
        awsvpcConfig.setSubnets(networkIds(awsvpc.path("subnets")));
        awsvpcConfig.setSecurityGroups(networkIds(awsvpc.path("securityGroups")));
        if (awsvpc.hasNonNull("assignPublicIp")) {
            awsvpcConfig.setAssignPublicIp(JsonNodes.asText(awsvpc.path("assignPublicIp")));
        }
        NetworkConfiguration networkConfiguration = new NetworkConfiguration();
        networkConfiguration.setAwsvpcConfiguration(awsvpcConfig);
        return networkConfiguration;
    }

    /** Keeps a null element, which RunTask refuses. */
    private static List<String> networkIds(JsonNode node) {
        List<String> ids = new ArrayList<>();
        node.forEach(id -> ids.add(JsonNodes.asText(id, null)));
        return ids;
    }

    private Response handleDeleteService(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String serviceName = JsonNodes.asText(req.path("service"));
        boolean force = JsonNodes.asBoolean(req.path("force"), false);

        EcsServiceModel svc = service.deleteService(cluster, serviceName, force, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("service", writer.serviceNode(svc));
        return Response.ok(resp).build();
    }

    private Response handleDescribeServices(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<String> serviceIds = jsonArrayToList(req.path("services"));

        boolean includeTags = jsonArrayToList(req.path("include")).contains("TAGS");
        EcsService.DescribeServicesResult found =
                service.describeServicesDetailed(cluster, serviceIds, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        found.services().forEach(s -> arr.add(writer.serviceNode(s, includeTags)));
        resp.set("services", arr);
        ArrayNode failures = objectMapper.createArrayNode();
        found.failures().forEach(f -> failures.add(writer.failureNode(f)));
        resp.set("failures", failures);
        return Response.ok(resp).build();
    }

    private Response handleListServices(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        LaunchType launchType = parseEnum(req, "launchType", LaunchType.class);
        String schedulingStrategy = parseChoice(req, "schedulingStrategy", SCHEDULING_STRATEGIES);
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null;
        String nextToken = req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null;

        EcsService.ListPage page = service.listServices(cluster, launchType, schedulingStrategy,
                maxResults, nextToken, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.arns().forEach(arr::add);
        resp.set("serviceArns", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private Response handleListServicesByNamespace(JsonNode req, String region) {
        String namespace = req.hasNonNull("namespace") ? JsonNodes.asText(req.path("namespace")) : null;
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null;
        String nextToken = req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null;
        EcsService.ListPage page = service.listServicesByNamespace(namespace, maxResults, nextToken, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.arns().forEach(arr::add);
        resp.set("serviceArns", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    private Response handleTagResource(JsonNode req, String region) {
        String resourceArn = JsonNodes.asText(req.path("resourceArn"));
        Map<String, String> tags = parseTagMap(req.path("tags"));
        service.tagResource(resourceArn, tags);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode req, String region) {
        String resourceArn = JsonNodes.asText(req.path("resourceArn"));
        List<String> tagKeys = jsonArrayToList(req.path("tagKeys"));
        tagKeys.forEach(key -> refuseReservedPrefix("keys", key));
        service.untagResource(resourceArn, tagKeys);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode req, String region) {
        String resourceArn = JsonNodes.asText(req.path("resourceArn"));
        Map<String, String> tags = service.listTagsForResource(resourceArn);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("tags", writer.tagsNode(tags));
        return Response.ok(resp).build();
    }

    // ── Account Settings ──────────────────────────────────────────────────────

    private Response handlePutAccountSetting(JsonNode req, String region) {
        EcsService.AccountSetting setting = service.putAccountSetting(
                JsonNodes.asText(req.path("name")), JsonNodes.asText(req.path("value")), principalArn(req), region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("setting", writer.settingNode(setting));
        return Response.ok(resp).build();
    }

    private Response handlePutAccountSettingDefault(JsonNode req, String region) {
        EcsService.AccountSetting setting = service.putAccountSettingDefault(
                JsonNodes.asText(req.path("name")), JsonNodes.asText(req.path("value")), region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("setting", writer.settingNode(setting));
        return Response.ok(resp).build();
    }

    private Response handleDeleteAccountSetting(JsonNode req, String region) {
        EcsService.AccountSetting setting =
                service.deleteAccountSetting(JsonNodes.asText(req.path("name")), principalArn(req), region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("setting", writer.settingNode(setting));
        return Response.ok(resp).build();
    }

    private Response handleListAccountSettings(JsonNode req, String region) {
        EcsService.AccountSettingPage page = service.listAccountSettings(
                req.hasNonNull("name") ? JsonNodes.asText(req.path("name")) : null,
                req.hasNonNull("value") ? JsonNodes.asText(req.path("value")) : null,
                principalArn(req),
                JsonNodes.asBoolean(req.path("effectiveSettings"), false),
                req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null,
                req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null,
                region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.settings().forEach(s -> arr.add(writer.settingNode(s)));
        resp.set("settings", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private static String principalArn(JsonNode req) {
        return req.hasNonNull("principalArn") ? JsonNodes.asText(req.path("principalArn")) : null;
    }

    // ── Attributes ────────────────────────────────────────────────────────────

    private Response handlePutAttributes(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<Attribute> attrs = parseAttributes(req.path("attributes"));
        List<Attribute> stored = service.putAttributes(cluster, attrs, region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        stored.forEach(a -> arr.add(writer.attributeNode(a)));
        resp.set("attributes", arr);
        return Response.ok(resp).build();
    }

    private Response handleDeleteAttributes(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<Attribute> attrs = parseAttributes(req.path("attributes"));
        List<Attribute> deleted = service.deleteAttributes(cluster, attrs, region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        deleted.forEach(a -> arr.add(writer.attributeNode(a)));
        resp.set("attributes", arr);
        return Response.ok(resp).build();
    }

    private Response handleListAttributes(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String targetType = req.hasNonNull("targetType") ? JsonNodes.asText(req.path("targetType")) : null;
        String attributeName = req.hasNonNull("attributeName") ? JsonNodes.asText(req.path("attributeName")) : null;
        String attributeValue = req.hasNonNull("attributeValue") ? JsonNodes.asText(req.path("attributeValue")) : null;
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null;
        String nextToken = req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null;

        EcsService.ListAttributesPage page = service.listAttributes(cluster, targetType,
                attributeName, attributeValue, maxResults, nextToken, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.attributes().forEach(a -> arr.add(writer.attributeNode(a)));
        resp.set("attributes", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    // ── Container Instances ───────────────────────────────────────────────────

    private Response handleRegisterContainerInstance(JsonNode req, String region) {
        RegisterContainerInstanceRequest request = new RegisterContainerInstanceRequest();
        request.setCluster(req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null);
        request.setContainerInstanceArn(req.hasNonNull("containerInstanceArn")
                ? JsonNodes.asText(req.path("containerInstanceArn")) : null);
        request.setInstanceIdentityDocument(req.hasNonNull("instanceIdentityDocument")
                ? JsonNodes.asText(req.path("instanceIdentityDocument")) : null);
        request.setAttributes(parseAttributes(req.path("attributes")));
        if (req.has("totalResources")) {
            request.setTotalResources(parseRawObjectList(req.path("totalResources")));
        }
        request.setVersionInfo(parseRawObject(req.path("versionInfo")));
        if (req.has("platformDevices")) {
            request.setPlatformDevices(parseRawObjectList(req.path("platformDevices")));
        }
        request.setTags(parseTagMap(req.path("tags")));
        ContainerInstance instance = service.registerContainerInstance(request, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("containerInstance", writer.containerInstanceNode(instance, request.getCluster(), region));
        return Response.ok(resp).build();
    }

    private Response handleDeregisterContainerInstance(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String containerInstance = JsonNodes.asText(req.path("containerInstance"));
        boolean force = JsonNodes.asBoolean(req.path("force"), false);
        ContainerInstance instance = service.deregisterContainerInstance(cluster, containerInstance, force, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("containerInstance", writer.containerInstanceNode(instance, cluster, region));
        return Response.ok(resp).build();
    }

    private Response handleDescribeContainerInstances(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<String> instanceRefs = jsonArrayToList(req.path("containerInstances"));
        List<String> include = jsonArrayToList(req.path("include"));
        validateIncludes(include, CONTAINER_INSTANCE_INCLUDES);
        boolean includeTags = include.contains("TAGS");
        boolean includeHealth = include.contains("CONTAINER_INSTANCE_HEALTH");
        EcsService.DescribeContainerInstancesResult found =
                service.describeContainerInstancesDetailed(cluster, instanceRefs, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("containerInstances", writer.containerInstanceNodes(
                found.instances(), cluster, region, includeTags, includeHealth));
        ArrayNode failures = objectMapper.createArrayNode();
        found.failures().forEach(f -> failures.add(writer.failureNode(f)));
        resp.set("failures", failures);
        return Response.ok(resp).build();
    }

    private Response handleListContainerInstances(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String status = parseChoice(req, "status", CONTAINER_INSTANCE_STATUSES);
        String filter = req.hasNonNull("filter") ? JsonNodes.asText(req.path("filter")) : null;
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.path("maxResults"), 0) : null;
        String nextToken = req.hasNonNull("nextToken") ? JsonNodes.asText(req.path("nextToken")) : null;
        EcsService.ListPage page =
                service.listContainerInstances(cluster, status, filter, maxResults, nextToken, region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        page.arns().forEach(arr::add);
        resp.set("containerInstanceArns", arr);
        if (page.nextToken() != null) {
            resp.put("nextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private Response handleUpdateContainerAgent(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String containerInstance = JsonNodes.asText(req.path("containerInstance"));
        ContainerInstance instance = service.updateContainerAgent(cluster, containerInstance, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("containerInstance", writer.containerInstanceNode(instance, cluster, region));
        return Response.ok(resp).build();
    }

    private Response handleUpdateContainerInstancesState(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<String> instanceRefs = jsonArrayToList(req.path("containerInstances"));
        String status = JsonNodes.asText(req.path("status"));
        EcsService.UpdateContainerInstancesStateResult updated =
                service.updateContainerInstancesState(cluster, instanceRefs, status, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("containerInstances", writer.containerInstanceNodes(
                updated.instances(), cluster, region, true, true));
        ArrayNode failures = objectMapper.createArrayNode();
        updated.failures().forEach(f -> failures.add(writer.failureNode(f)));
        resp.set("failures", failures);
        return Response.ok(resp).build();
    }

    // ── Capacity Providers ────────────────────────────────────────────────────

    private Response handleCreateCapacityProvider(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("name"));
        Map<String, Object> asgProvider = parseRawObject(req.path("autoScalingGroupProvider"));
        Map<String, String> tags = parseTagMap(req.path("tags"));
        CapacityProvider cp = service.createCapacityProvider(name, asgProvider, tags, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("capacityProvider", writer.capacityProviderNode(cp));
        return Response.ok(resp).build();
    }

    private Response handleUpdateCapacityProvider(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("name"));
        Map<String, Object> asgProvider = parseRawObject(req.path("autoScalingGroupProvider"));
        CapacityProvider cp = service.updateCapacityProvider(name, asgProvider, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("capacityProvider", writer.capacityProviderNode(cp));
        return Response.ok(resp).build();
    }

    private Response handleDeleteCapacityProvider(JsonNode req, String region) {
        String nameOrArn = JsonNodes.asText(req.path("capacityProvider"));
        CapacityProvider cp = service.deleteCapacityProvider(nameOrArn, region);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("capacityProvider", writer.capacityProviderNode(cp));
        return Response.ok(resp).build();
    }

    private Response handleDescribeCapacityProviders(JsonNode req, String region) {
        List<String> providers = req.has("capacityProviders") ? jsonArrayToList(req.path("capacityProviders")) : null;
        boolean includeTags = jsonArrayToList(req.path("include")).contains("TAGS");
        EcsService.DescribeCapacityProvidersResult result =
                service.describeCapacityProvidersDetailed(providers, region);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        result.capacityProviders().forEach(cp -> arr.add(writer.capacityProviderNode(cp, includeTags)));
        resp.set("capacityProviders", arr);
        ArrayNode failures = objectMapper.createArrayNode();
        result.failures().forEach(f -> failures.add(writer.failureNode(f)));
        resp.set("failures", failures);
        return Response.ok(resp).build();
    }

    // ── Task Sets ─────────────────────────────────────────────────────────────

    private Response handleCreateTaskSet(JsonNode req, String region) {
        CreateTaskSetRequest request = new CreateTaskSetRequest();
        request.setCluster(req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null);
        request.setService(JsonNodes.asText(req.path("service")));
        request.setTaskDefinition(JsonNodes.asText(req.path("taskDefinition")));
        request.setLaunchType(parseEnum(req, "launchType", LaunchType.class));
        request.setCapacityProviderStrategy(
                parseCapacityProviderStrategy(req.path("capacityProviderStrategy")));
        request.setPlatformVersion(req.hasNonNull("platformVersion")
                ? JsonNodes.asText(req.path("platformVersion")) : null);
        if (req.hasNonNull("scale")) {
            request.setScaleValue(JsonNodes.asDouble(req.path("scale").path("value"), 100.0));
            request.setScaleUnit(req.path("scale").hasNonNull("unit")
                    ? JsonNodes.asText(req.path("scale").path("unit")) : null);
        }
        request.setExternalId(req.has("externalId") ? JsonNodes.asText(req.path("externalId")) : null);
        request.setNetworkConfiguration(parseNetworkConfiguration(req.path("networkConfiguration")));
        request.setLoadBalancers(parseLoadBalancers(req.path("loadBalancers")));
        request.setServiceRegistries(req.has("serviceRegistries")
                ? parseRawObjectList(req.path("serviceRegistries")) : null);
        request.setTags(parseTagMap(req.path("tags")));

        TaskSet ts = service.createTaskSet(request, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("taskSet", writer.taskSetNode(ts));
        return Response.ok(resp).build();
    }

    private Response handleUpdateTaskSet(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String svc = JsonNodes.asText(req.path("service"));
        String taskSet = JsonNodes.asText(req.path("taskSet"));
        double scaleValue = JsonNodes.asDouble(req.path("scale").path("value"), 100.0);
        String scaleUnit = req.path("scale").hasNonNull("unit")
                ? JsonNodes.asText(req.path("scale").path("unit")) : null;

        TaskSet ts = service.updateTaskSet(cluster, svc, taskSet, scaleValue, scaleUnit, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("taskSet", writer.taskSetNode(ts));
        return Response.ok(resp).build();
    }

    private Response handleDeleteTaskSet(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String svc = JsonNodes.asText(req.path("service"));
        String taskSet = JsonNodes.asText(req.path("taskSet"));
        boolean force = JsonNodes.asBoolean(req.path("force"), false);

        TaskSet ts = service.deleteTaskSet(cluster, svc, taskSet, force, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("taskSet", writer.taskSetNode(ts));
        return Response.ok(resp).build();
    }

    private Response handleDescribeTaskSets(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String svc = JsonNodes.asText(req.path("service"));
        List<String> taskSetRefs = req.has("taskSets") ? jsonArrayToList(req.path("taskSets")) : null;
        boolean includeTags = jsonArrayToList(req.path("include")).contains("TAGS");

        EcsService.DescribeTaskSetsResult found =
                service.describeTaskSetsDetailed(cluster, svc, taskSetRefs, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        found.taskSets().forEach(ts -> arr.add(writer.taskSetNode(ts, includeTags)));
        resp.set("taskSets", arr);
        ArrayNode failures = objectMapper.createArrayNode();
        found.failures().forEach(f -> failures.add(writer.failureNode(f)));
        resp.set("failures", failures);
        return Response.ok(resp).build();
    }

    private Response handleUpdateServicePrimaryTaskSet(JsonNode req, String region) {
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        String svc = JsonNodes.asText(req.path("service"));
        String primaryTaskSet = JsonNodes.asText(req.path("primaryTaskSet"));

        TaskSet ts = service.updateServicePrimaryTaskSet(cluster, svc, primaryTaskSet, region);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("taskSet", writer.taskSetNode(ts));
        return Response.ok(resp).build();
    }

    // ── Service Deployments & Revisions ───────────────────────────────────────

    private Response handleDescribeServiceDeployments(JsonNode req, String region) {
        List<String> arns = jsonArrayToList(req.path("serviceDeploymentArns"));
        List<ServiceDeployment> found = service.describeServiceDeployments(arns);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        found.forEach(d -> arr.add(writer.serviceDeploymentNode(d)));
        resp.set("serviceDeployments", arr);
        resp.set("failures", missingFailures(arns,
                found.stream().map(ServiceDeployment::getServiceDeploymentArn).toList()));
        return Response.ok(resp).build();
    }

    /** The references that resolved to nothing, reported as ECS reports them rather than dropped. */
    private ArrayNode missingFailures(List<String> requested, List<String> resolved) {
        ArrayNode failures = objectMapper.createArrayNode();
        requested.stream()
                .filter(arn -> !resolved.contains(arn))
                .forEach(arn -> failures.add(writer.failureNode(Failure.missing(arn))));
        return failures;
    }

    private Response handleListServiceDeployments(JsonNode req, String region) {
        String svc = JsonNodes.asText(req.path("service"));
        String cluster = req.has("cluster") ? JsonNodes.asText(req.path("cluster")) : null;
        List<String> statusFilter = req.has("status") ? jsonArrayToList(req.path("status")) : null;

        List<ServiceDeployment> deployments = service.listServiceDeploymentsDetailed(svc, cluster, statusFilter, region);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        deployments.forEach(d -> {
            ObjectNode brief = objectMapper.createObjectNode();
            brief.put("serviceDeploymentArn", d.getServiceDeploymentArn());
            brief.put("serviceArn", d.getServiceArn());
            brief.put("clusterArn", d.getClusterArn());
            brief.put("status", d.getStatus());
            if (d.getCreatedAt() != null) { brief.put("createdAt", EpochSeconds.fromInstant(d.getCreatedAt())); }
            if (d.getStartedAt() != null) { brief.put("startedAt", EpochSeconds.fromInstant(d.getStartedAt())); }
            if (d.getFinishedAt() != null) { brief.put("finishedAt", EpochSeconds.fromInstant(d.getFinishedAt())); }
            if (d.getTargetServiceRevisionArn() != null) {
                brief.put("targetServiceRevisionArn", d.getTargetServiceRevisionArn());
            }
            arr.add(brief);
        });
        resp.set("serviceDeployments", arr);
        return Response.ok(resp).build();
    }

    private Response handleDescribeServiceRevisions(JsonNode req, String region) {
        List<String> arns = jsonArrayToList(req.path("serviceRevisionArns"));
        List<ServiceRevision> found = service.describeServiceRevisions(arns);
        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        found.forEach(r -> arr.add(writer.serviceRevisionNode(r)));
        resp.set("serviceRevisions", arr);
        resp.set("failures", missingFailures(arns,
                found.stream().map(ServiceRevision::getServiceRevisionArn).toList()));
        return Response.ok(resp).build();
    }

    // ── Stubs ─────────────────────────────────────────────────────────────────

    private Response handleSubmitTaskStateChange(JsonNode req, String region) {
        String ack = service.submitTaskStateChange();
        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("acknowledgment", ack);
        return Response.ok(resp).build();
    }

    private Response handleSubmitContainerStateChange(JsonNode req, String region) {
        String ack = service.submitContainerStateChange();
        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("acknowledgment", ack);
        return Response.ok(resp).build();
    }

    private Response handleSubmitAttachmentStateChanges(JsonNode req, String region) {
        String ack = service.submitAttachmentStateChanges();
        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("acknowledgment", ack);
        return Response.ok(resp).build();
    }

    private Response handleDiscoverPollEndpoint(JsonNode req, String region) {
        String baseUrl = service.getBaseUrl();
        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("endpoint", baseUrl);
        resp.put("telemetryEndpoint", baseUrl);
        resp.put("serviceConnectEndpoint", baseUrl);
        return Response.ok(resp).build();
    }

    /** Renders an ECS task to its data-plane JSON shape, for the Step Functions ecs:runTask
     *  integration ({@link io.floci.aws.services.stepfunctions.AslExecutor}). */
    public ObjectNode taskNode(EcsTask task) {
        return writer.taskNode(task);
    }

    // ── Parsing helpers ───────────────────────────────────────────────────────

    /** Members of a container definition the parser consumes; the rest round-trips verbatim. */
    private static final Set<String> CONTAINER_DEFINITION_CONSUMED = Set.of(
            "name", "image", "essential", "cpu", "memory", "memoryReservation", "portMappings",
            "environment", "environmentFiles", "secrets", "mountPoints", "volumesFrom", "dependsOn",
            "logConfiguration", "firelensConfiguration", "healthCheck", "command", "entryPoint",
            "startTimeout", "stopTimeout", "user", "workingDirectory", "hostname",
            "readonlyRootFilesystem", "privileged", "disableNetworking", "interactive",
            "pseudoTerminal", "links", "dnsServers", "dnsSearchDomains", "dockerSecurityOptions",
            "dockerLabels", "repositoryCredentials");

    private List<ContainerDefinition> parseContainerDefinitions(JsonNode node) {
        if (!node.isMissingNode() && !node.isNull()) {
            EcsRequestShapes.checkContainerDefinitions(node);
        }
        List<ContainerDefinition> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            ContainerDefinition def = new ContainerDefinition();
            def.setName(JsonNodes.asText(item.path("name")));
            def.setImage(JsonNodes.asText(item.path("image")));
            def.setEssential(deserializedBoolean(item.path("essential"), true));
            if (item.has("cpu")) { def.setCpu(JsonNodes.asInt(item.path("cpu"), 0)); }
            if (item.has("memory")) { def.setMemory(JsonNodes.asInt(item.path("memory"), 0)); }
            if (item.has("memoryReservation")) { def.setMemoryReservation(JsonNodes.asInt(item.path("memoryReservation"), 0)); }

            def.setPortMappings(parsePortMappings(item.path("portMappings")));
            def.setEnvironment(parseKeyValuePairs(item.path("environment")));
            if (item.has("environmentFiles")) {
                def.setEnvironmentFiles(parseEnvironmentFiles(item.path("environmentFiles")));
            }
            if (item.has("secrets")) {
                def.setSecrets(parseSecrets(item.path("secrets")));
            }
            def.setMountPoints(parseMountPoints(item.path("mountPoints"), EcsJsonHandler::deserializedBoolean));
            def.setVolumesFrom(parseVolumesFrom(item.path("volumesFrom")));
            if (item.has("dependsOn")) {
                def.setDependsOn(parseDependsOn(item.path("dependsOn"), def.getName()));
            }
            def.setLogConfiguration(parseLogConfiguration(item.path("logConfiguration")));
            def.setFirelensConfiguration(parseFirelensConfiguration(
                    item.path("firelensConfiguration"), result.size() + 1));
            if (item.has("healthCheck")) {
                def.setHealthCheck(parseHealthCheck(item.path("healthCheck")));
            }

            if (item.has("command") && item.path("command").isArray()) {
                def.setCommand(jsonArrayToList(item.path("command")));
            }
            if (item.has("entryPoint") && item.path("entryPoint").isArray()) {
                def.setEntryPoint(jsonArrayToList(item.path("entryPoint")));
            }

            if (item.hasNonNull("startTimeout")) { def.setStartTimeout(JsonNodes.asInt(item.path("startTimeout"), 0)); }
            if (item.hasNonNull("stopTimeout")) { def.setStopTimeout(JsonNodes.asInt(item.path("stopTimeout"), 0)); }
            if (item.hasNonNull("user")) { def.setUser(JsonNodes.asText(item.path("user"))); }
            if (item.hasNonNull("workingDirectory")) {
                def.setWorkingDirectory(JsonNodes.asText(item.path("workingDirectory")));
            }
            if (item.hasNonNull("hostname")) { def.setHostname(JsonNodes.asText(item.path("hostname"))); }
            if (item.hasNonNull("readonlyRootFilesystem")) {
                def.setReadonlyRootFilesystem(deserializedBoolean(item.path("readonlyRootFilesystem"), false));
            }
            if (item.hasNonNull("privileged")) {
                def.setPrivileged(deserializedBoolean(item.path("privileged"), false));
            }
            if (item.hasNonNull("disableNetworking")) {
                def.setDisableNetworking(deserializedBoolean(item.path("disableNetworking"), false));
            }
            if (item.hasNonNull("interactive")) {
                def.setInteractive(deserializedBoolean(item.path("interactive"), false));
            }
            if (item.hasNonNull("pseudoTerminal")) {
                def.setPseudoTerminal(deserializedBoolean(item.path("pseudoTerminal"), false));
            }
            if (item.has("links")) { def.setLinks(jsonArrayToList(item.path("links"))); }
            if (item.has("dnsServers")) { def.setDnsServers(jsonArrayToList(item.path("dnsServers"))); }
            if (item.has("dnsSearchDomains")) {
                def.setDnsSearchDomains(jsonArrayToList(item.path("dnsSearchDomains")));
            }
            if (item.has("dockerSecurityOptions")) {
                def.setDockerSecurityOptions(jsonArrayToList(item.path("dockerSecurityOptions")));
            }
            if (item.path("dockerLabels").isObject()) {
                Map<String, String> labels = new LinkedHashMap<>();
                item.path("dockerLabels").properties().iterator()
                        .forEachRemaining(entry -> labels.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
                def.setDockerLabels(labels);
            }
            if (item.path("repositoryCredentials").hasNonNull("credentialsParameter")) {
                def.setRepositoryCredentialsParameter(
                        JsonNodes.asText(item.path("repositoryCredentials").path("credentialsParameter")));
            }
            def.setUnparsed(EcsJsonPassthrough.capture(item, objectMapper, CONTAINER_DEFINITION_CONSUMED));

            result.add(def);
        }
        return result;
    }

    /**
     * A container definition's boolean member as ECS's deserializer reads it, once {@link EcsRequestShapes} has refused
     * any other JSON type: a JSON boolean, or {@code true} or {@code false} as text in any case, as IAM reads it for
     * {@code ecs:privileged}; {@code defaultValue} where it is absent or null.
     */
    private static boolean deserializedBoolean(JsonNode node, boolean defaultValue) {
        Boolean read = JsonBooleanCoercion.deserialized(node);
        return read == null ? defaultValue : read;
    }

    private List<PortMapping> parsePortMappings(JsonNode node) {
        List<PortMapping> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            int containerPort = JsonNodes.asInt(item.path("containerPort"), 0);
            int hostPort = JsonNodes.asInt(item.path("hostPort"), 0);
            String protocol = JsonNodes.asText(item.path("protocol"), "tcp");
            String name = item.hasNonNull("name") ? JsonNodes.asText(item.path("name")) : null;
            String appProtocol = item.hasNonNull("appProtocol") ? JsonNodes.asText(item.path("appProtocol")) : null;
            String containerPortRange = item.hasNonNull("containerPortRange")
                    ? JsonNodes.asText(item.path("containerPortRange")) : null;
            result.add(new PortMapping(containerPort, hostPort, protocol, name, appProtocol,
                    containerPortRange));
        }
        return result;
    }

    private List<KeyValuePair> parseKeyValuePairs(JsonNode node) {
        List<KeyValuePair> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new KeyValuePair(JsonNodes.asText(item.path("name")), JsonNodes.asText(item.path("value"))));
        }
        return result;
    }

    private List<EnvironmentFile> parseEnvironmentFiles(JsonNode node) {
        List<EnvironmentFile> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new EnvironmentFile(JsonNodes.asText(item.path("value")), JsonNodes.asText(item.path("type"), "s3")));
        }
        return result;
    }

    /**
     * Parses {@code dependsOn}, rejecting a condition ECS does not define. An unknown condition
     * would otherwise silently become a plain start-ordering edge.
     */
    private List<ContainerDependency> parseDependsOn(JsonNode node, String containerName) {
        List<ContainerDependency> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            String condition = JsonNodes.asText(item.path("condition"));
            if (!DEPENDENCY_CONDITIONS.contains(condition)) {
                throw new AwsException("ClientException",
                        "Container '" + containerName + "' depends on container '"
                                + JsonNodes.asText(item.path("containerName")) + "' with an invalid condition: "
                                + condition + ". Valid values: "
                                + String.join(", ", new TreeSet<>(DEPENDENCY_CONDITIONS)) + ".", 400);
            }
            result.add(new ContainerDependency(JsonNodes.asText(item.path("containerName")), condition));
        }
        return result;
    }

    private List<Secret> parseSecrets(JsonNode node) {
        List<Secret> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new Secret(JsonNodes.asText(item.path("name")), JsonNodes.asText(item.path("valueFrom"))));
        }
        return result;
    }

    private List<VolumeFrom> parseVolumesFrom(JsonNode node) {
        List<VolumeFrom> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new VolumeFrom(
                    JsonNodes.asText(item.path("sourceContainer")),
                    item.hasNonNull("readOnly") ? deserializedBoolean(item.get("readOnly"), false) : null));
        }
        return result;
    }

    private RuntimePlatform parseRuntimePlatform(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String cpuArchitecture = JsonNodes.asText(node.path("cpuArchitecture"), null);
        String operatingSystemFamily = JsonNodes.asText(node.path("operatingSystemFamily"), null);
        if (cpuArchitecture == null && operatingSystemFamily == null) {
            return null;
        }
        return new RuntimePlatform(cpuArchitecture, operatingSystemFamily);
    }

    private EphemeralStorage parseEphemeralStorage(JsonNode node) {
        if (node == null || !node.isObject() || !node.hasNonNull("sizeInGiB")) {
            return null;
        }
        return new EphemeralStorage(JsonNodes.asInt(node.path("sizeInGiB"), 0));
    }

    /** Parses a {@code capacityProviderStrategy} member. Reused by EventBridge's ECS targets. */
    public static List<CapacityProviderStrategyItem> parseCapacityProviderStrategy(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return null;
        }
        List<CapacityProviderStrategyItem> result = new ArrayList<>();
        for (JsonNode item : node) {
            result.add(new CapacityProviderStrategyItem(
                    JsonNodes.asText(item.path("capacityProvider")),
                    JsonNodes.asInt(item.path("weight"), 0),
                    JsonNodes.asInt(item.path("base"), 0)));
        }
        return result;
    }

    private TaskOverride parseTaskOverride(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        TaskOverride overrides = new TaskOverride();
        overrides.setContainerOverrides(parseContainerOverrides(node.path("containerOverrides")));
        if (node.hasNonNull("cpu")) { overrides.setCpu(JsonNodes.asText(node.path("cpu"))); }
        if (node.hasNonNull("memory")) { overrides.setMemory(JsonNodes.asText(node.path("memory"))); }
        if (node.hasNonNull("taskRoleArn")) { overrides.setTaskRoleArn(JsonNodes.asText(node.path("taskRoleArn"))); }
        if (node.hasNonNull("executionRoleArn")) {
            overrides.setExecutionRoleArn(JsonNodes.asText(node.path("executionRoleArn")));
        }
        overrides.setEphemeralStorage(parseEphemeralStorage(node.path("ephemeralStorage")));
        return overrides.isEmpty() ? null : overrides;
    }

    private LogConfiguration parseLogConfiguration(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String logDriver = JsonNodes.asText(node.path("logDriver"), null);
        if (logDriver == null) {
            return null;
        }
        Map<String, String> options = null;
        if (node.path("options").isObject()) {
            Map<String, String> parsed = new LinkedHashMap<>();
            node.path("options").properties().iterator()
                    .forEachRemaining(entry -> parsed.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
            options = parsed;
        }
        List<Secret> secretOptions = node.has("secretOptions") ? parseSecrets(node.path("secretOptions")) : null;
        return new LogConfiguration(logDriver, options, secretOptions);
    }

    private FirelensConfiguration parseFirelensConfiguration(JsonNode node, int containerIndex) {
        if (node == null || !node.isObject()) {
            return null;
        }
        if (!node.hasNonNull("type")) {
            throw SmithyValidationErrors.exception("ClientException",
                    SmithyValidationErrors.notNull("containerDefinitions." + containerIndex
                            + ".member.firelensConfiguration.type"));
        }
        String type = JsonNodes.asText(node.path("type"));
        if (!"fluentd".equals(type) && !"fluentbit".equals(type)) {
            throw SmithyValidationErrors.exception("ClientException",
                    "Value '" + type + "' at 'containerDefinitions." + containerIndex
                            + ".member.firelensConfiguration.type' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: [fluentd, fluentbit]");
        }
        Map<String, String> options = null;
        if (node.path("options").isObject()) {
            LinkedHashMap<String, String> parsed = new LinkedHashMap<>();
            node.path("options").properties().iterator()
                    .forEachRemaining(entry -> parsed.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
            options = parsed;
        }
        return new FirelensConfiguration(type, options);
    }

    private HealthCheck parseHealthCheck(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        List<String> command = jsonArrayToList(node.path("command"));
        Integer interval = node.has("interval") ? JsonNodes.asInt(node.path("interval"), 0) : null;
        Integer timeout = node.has("timeout") ? JsonNodes.asInt(node.path("timeout"), 0) : null;
        Integer retries = node.has("retries") ? JsonNodes.asInt(node.path("retries"), 0) : null;
        Integer startPeriod = node.has("startPeriod") ? JsonNodes.asInt(node.path("startPeriod"), 0) : null;
        return new HealthCheck(command, interval, timeout, retries, startPeriod);
    }

    public List<Volume> parseVolumes(JsonNode node) {
        List<Volume> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            validateVolume(item);
            String hostSourcePath = JsonNodes.asText(item.path("host").path("sourcePath"), null);
            if (hostSourcePath != null && !hostSourcePath.isBlank()) {
                hostVolumePolicy.validate(hostSourcePath);
            }
            EfsVolumeConfiguration efs = parseEfsVolumeConfiguration(item.path("efsVolumeConfiguration"));
            // "host" stays out of the consumed set so that a volume declaring an empty one reads
            // back with it; a host that did carry a sourcePath is written from the typed field and
            // the passthrough leaves it alone.
            result.add(new Volume(JsonNodes.asText(item.path("name")), hostSourcePath, efs,
                    EcsJsonPassthrough.capture(item, objectMapper, VOLUME_CONSUMED)));
        }
        return result;
    }

    private static void validateVolume(JsonNode item) {
        if (!item.isObject()) {
            return;
        }
        JsonNode efs = item.path("efsVolumeConfiguration");
        String name = JsonNodes.asText(item.path("name"), null);
        if ((efs.isObject() || item.path("s3filesVolumeConfiguration").isObject()
                || JsonNodes.asBoolean(item.path("configuredAtLaunch"), false))
                && (name == null || name.isBlank())) {
            throw new AwsException("InvalidParameterException",
                    "EFS, S3 Files, and configured-at-launch volumes require a name.", 400);
        }
        if (efs.isObject()) {
            JsonNode authorization = efs.path("authorizationConfig");
            String accessPointId = JsonNodes.asText(authorization.path("accessPointId"), null);
            String transitEncryption = JsonNodes.asText(efs.path("transitEncryption"), null);
            String iam = JsonNodes.asText(authorization.path("iam"), null);
            if (((accessPointId != null && !accessPointId.isBlank()) || "ENABLED".equals(iam))
                    && !"ENABLED".equals(transitEncryption)) {
                throw new AwsException("InvalidParameterException",
                        "Transit encryption must be ENABLED when EFS access point or IAM authorization is used.", 400);
            }
        }
        int configurationCount = efs.isObject() ? 1 : 0;
        for (String member : List.of("host", "dockerVolumeConfiguration",
                "fsxWindowsFileServerVolumeConfiguration", "s3filesVolumeConfiguration", "configuredAtLaunch")) {
            if (item.hasNonNull(member) && (!"configuredAtLaunch".equals(member) || JsonNodes.asBoolean(item.path(member), false))) {
                configurationCount++;
            }
        }
        if (configurationCount > 1) {
            throw new AwsException("InvalidParameterException",
                    "A task definition volume can specify only one volume configuration.", 400);
        }
    }

    public static void validateMountSources(List<ContainerDefinition> containers, List<Volume> volumes) {
        if (containers == null) {
            return;
        }
        for (ContainerDefinition container : containers) {
            if (container.getMountPoints() == null) {
                continue;
            }
            for (MountPoint mount : container.getMountPoints()) {
                String source = mount.sourceVolume();
                if (source != null && !source.isBlank()
                        && (volumes == null || volumes.stream().noneMatch(volume -> source.equals(volume.name())))) {
                    throw new AwsException("InvalidParameterException",
                            "Mount point sourceVolume must reference a task definition volume: " + source, 400);
                }
            }
        }
    }

    /** Volume members the parser consumes; the rest round-trips verbatim. */
    private static final Set<String> VOLUME_CONSUMED = Set.of("name", "efsVolumeConfiguration");

    private EfsVolumeConfiguration parseEfsVolumeConfiguration(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new AwsException("InvalidParameterException", "EFS volume configuration must be an object.", 400);
        }
        String fileSystemId = JsonNodes.asText(node.path("fileSystemId"), null);
        if (fileSystemId == null || fileSystemId.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "EFS volume configuration requires a fileSystemId.", 400);
        }
        Integer transitEncryptionPort = node.path("transitEncryptionPort").isNumber()
                ? JsonNodes.asInt(node.path("transitEncryptionPort"), 0) : null;
        JsonNode auth = node.path("authorizationConfig");
        String rootDirectory = JsonNodes.asText(node.path("rootDirectory"), null);
        String accessPointId = JsonNodes.asText(auth.path("accessPointId"), null);
        if (accessPointId != null && !accessPointId.isBlank()
                && rootDirectory != null && !rootDirectory.isBlank() && !"/".equals(rootDirectory)) {
            throw new AwsException("InvalidParameterException",
                    "Root directory must either be omitted or set to '/' when an EFS access point "
                            + "is specified in authorizationConfig.accessPointId.", 400);
        }
        return new EfsVolumeConfiguration(
                fileSystemId,
                rootDirectory,
                JsonNodes.asText(node.path("transitEncryption"), null),
                transitEncryptionPort,
                accessPointId,
                JsonNodes.asText(auth.path("iam"), null));
    }

    public List<MountPoint> parseMountPoints(JsonNode node) {
        return parseMountPoints(node, JsonNodes::asBoolean);
    }

    /** The mount points, each {@code readOnly} read by {@code readOnly}, false where it holds no boolean. */
    private static List<MountPoint> parseMountPoints(JsonNode node, BiFunction<JsonNode, Boolean, Boolean> readOnly) {
        List<MountPoint> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new MountPoint(
                    JsonNodes.asText(item.path("sourceVolume")),
                    JsonNodes.asText(item.path("containerPath")),
                    item.hasNonNull("readOnly") ? readOnly.apply(item.get("readOnly"), false) : null));
        }
        return result;
    }

    /** Parses ECS container overrides from data-plane JSON. Reused by the Step Functions
     *  ecs:runTask integration ({@link io.floci.aws.services.stepfunctions.AslExecutor}). */
    public List<ContainerOverride> parseContainerOverrides(JsonNode node) {
        List<ContainerOverride> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            ContainerOverride co = new ContainerOverride();
            co.setName(JsonNodes.asText(item.path("name")));
            if (item.has("command") && item.path("command").isArray()) {
                co.setCommand(jsonArrayToList(item.path("command")));
            }
            co.setEnvironment(parseKeyValuePairs(item.path("environment")));
            if (item.has("environmentFiles")) {
                co.setEnvironmentFiles(parseEnvironmentFiles(item.path("environmentFiles")));
            }
            if (item.hasNonNull("cpu")) { co.setCpu(JsonNodes.asInt(item.path("cpu"), 0)); }
            if (item.hasNonNull("memory")) { co.setMemory(JsonNodes.asInt(item.path("memory"), 0)); }
            if (item.hasNonNull("memoryReservation")) {
                co.setMemoryReservation(JsonNodes.asInt(item.path("memoryReservation"), 0));
            }
            result.add(co);
        }
        return result;
    }

    private List<ClusterSetting> parseClusterSettings(JsonNode node) {
        List<ClusterSetting> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new ClusterSetting(JsonNodes.asText(item.path("name")), JsonNodes.asText(item.path("value"))));
        }
        return result;
    }

    private List<Attribute> parseAttributes(JsonNode node) {
        List<Attribute> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new Attribute(
                    JsonNodes.asText(item.path("name")),
                    item.has("value") ? JsonNodes.asText(item.path("value")) : null,
                    item.has("targetType") ? JsonNodes.asText(item.path("targetType")) : null,
                    item.has("targetId") ? JsonNodes.asText(item.path("targetId")) : null
            ));
        }
        return result;
    }

    /**
     * Parses a {@code tags} list, holding it to the limits ECS documents for every operation that
     * takes one: at most 50 tags, a key of 1 to 128 characters and a value of up to 256. The count
     * is taken from the request rather than the parsed map, so 51 entries that collapse to fewer
     * distinct keys are still rejected.
     */
    private Map<String, String> parseTagMap(JsonNode node) {
        return parseTagMap(node, "key", "value");
    }

    /** As above, for a list whose members have other names. Reused by EventBridge's ECS targets. */
    public static Map<String, String> parseTagMap(JsonNode node, String keyMember, String valueMember) {
        Map<String, String> result = new HashMap<>();
        if (node == null || !node.isArray()) {
            return result;
        }
        requireTagCount(node.size());
        for (JsonNode item : node) {
            String key = JsonNodes.asText(item.path(keyMember));
            String value = JsonNodes.asText(item.path(valueMember));
            requireTag(key, value);
            result.put(key, value);
        }
        return result;
    }

    /** The tags a CloudFormation stack declares, refused as the ECS API refuses a request's own. */
    public static Map<String, String> requireTags(Map<String, String> tags) {
        requireTagCount(tags.size());
        tags.forEach(EcsJsonHandler::requireTag);
        return tags;
    }

    /** ECS reserves {@code aws:}, in any case, as a prefix of a tag's key and of its value. */
    private static void refuseReservedPrefix(String part, String text) {
        if (text.toLowerCase(Locale.ROOT).startsWith("aws:")) {
            throw new AwsException("InvalidParameterException",
                    "Tag " + part + " cannot start with aws:, which is reserved for AWS use.", 400);
        }
    }

    private static void requireTagCount(int count) {
        if (count > MAX_TAGS_PER_RESOURCE) {
            throw new AwsException("InvalidParameterException",
                    "Too many tags specified. A resource takes at most "
                            + MAX_TAGS_PER_RESOURCE + " tags.", 400);
        }
    }

    private static void requireTag(String key, String value) {
        refuseReservedPrefix("keys", key);
        refuseReservedPrefix("values", value);
        if (key.isEmpty() || key.length() > MAX_TAG_KEY_LENGTH) {
            throw new AwsException("InvalidParameterException",
                    "Tag keys must be between 1 and " + MAX_TAG_KEY_LENGTH
                            + " characters long.", 400);
        }
        if (value.length() > MAX_TAG_VALUE_LENGTH) {
            throw new AwsException("InvalidParameterException",
                    "Tag values can be up to " + MAX_TAG_VALUE_LENGTH
                            + " characters long.", 400);
        }
    }

    private static final int MAX_TAGS_PER_RESOURCE = EcsService.MAX_TAGS_PER_RESOURCE;
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final int MAX_TAG_VALUE_LENGTH = 256;

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseRawObject(JsonNode node) {
        if (node == null || node.isMissingNode() || !node.isObject()) {
            return null;
        }
        return objectMapper.convertValue(node, Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseRawObjectList(JsonNode node) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (!node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(objectMapper.convertValue(item, Map.class));
        }
        return result;
    }

    private List<String> jsonArrayToList(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(n -> result.add(JsonNodes.asText(n)));
        }
        return result;
    }

    /**
     * Parses an enum-typed member, rejecting a value the enum does not have. Treating an
     * unrecognised value as absent is worse than it sounds: a {@code launchType} of {@code "EC22"}
     * would silently fall through to Floci's default and place the task on Fargate, which is not
     * what the caller asked for and not what AWS answers.
     */
    private <T extends Enum<T>> T parseEnum(JsonNode req, String field, Class<T> enumClass) {
        if (!req.hasNonNull(field)) {
            return null;
        }
        String val = JsonNodes.asText(req.path(field));
        try {
            return Enum.valueOf(enumClass, val);
        } catch (IllegalArgumentException e) {
            List<String> valid = Arrays.stream(enumClass.getEnumConstants()).map(Enum::name).toList();
            throw new AwsException("InvalidParameterException",
                    "Invalid " + field + ": " + val + ". Valid values: "
                            + String.join(", ", valid) + ".", 400);
        }
    }

    /** Rejects a compatibility the enum does not have, rather than carrying it into the model. */
    private List<String> parseCompatibilities(JsonNode node) {
        List<String> requested = jsonArrayToList(node);
        for (String value : requested) {
            if (!COMPATIBILITIES.contains(value)) {
                throw new AwsException("InvalidParameterException",
                        "Invalid requiresCompatibilities value: " + value + ". Valid values: "
                                + String.join(", ", new TreeSet<>(COMPATIBILITIES)) + ".", 400);
            }
        }
        return requested;
    }

    private static final Set<String> COMPATIBILITIES =
            Set.of("EC2", "FARGATE", "EXTERNAL", "MANAGED_INSTANCES");
    private static final Set<String> PID_MODES = Set.of("host", "task");
    private static final Set<String> IPC_MODES = Set.of("host", "task", "none");
    private static final Set<String> CONTAINER_INSTANCE_STATUSES =
            Set.of("ACTIVE", "DRAINING", "REGISTERING", "DEREGISTERING", "REGISTRATION_FAILED");
    private static final Set<String> SCHEDULING_STRATEGIES = Set.of("REPLICA", "DAEMON");
    private static final Set<String> DEPLOYMENT_CONTROLLER_TYPES = Set.of("ECS", "CODE_DEPLOY", "EXTERNAL");
    private static final Set<String> AZ_REBALANCING = Set.of("ENABLED", "DISABLED");
    private static final Set<String> PROPAGATE_TAGS = Set.of("TASK_DEFINITION", "SERVICE", "NONE");
    private static final Set<String> DESIRED_STATUSES = Set.of("RUNNING", "PENDING", "STOPPED");
    private static final Set<String> TASK_DEFINITION_STATUSES =
            Set.of("ACTIVE", "INACTIVE", "DELETE_IN_PROGRESS");
    private static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    private static final Set<String> FAMILY_STATUSES = Set.of("ACTIVE", "INACTIVE", "ALL");
    private static final Set<String> DEPENDENCY_CONDITIONS = Set.of(
            ContainerDependency.START, ContainerDependency.COMPLETE,
            ContainerDependency.SUCCESS, ContainerDependency.HEALTHY);

    /** Optional enum-valued string field: absent → {@code null}; present but not in {@code allowed} → 400. */
    private static String parseChoice(JsonNode node, String field, Set<String> allowed) {
        return parseChoice(node, field, field, allowed);
    }

    private static String parseChoice(JsonNode node, String field, String displayName, Set<String> allowed) {
        if (node == null || node.isMissingNode() || !node.hasNonNull(field)) {
            return null;
        }
        String value = JsonNodes.asText(node.path(field));
        if (!allowed.contains(value)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid " + displayName + ": " + value + ". Valid values: "
                            + String.join(", ", new TreeSet<>(allowed)) + ".", 400);
        }
        return value;
    }
}
