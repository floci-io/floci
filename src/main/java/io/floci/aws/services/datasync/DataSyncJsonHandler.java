package io.floci.aws.services.datasync;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.datasync.model.DataSyncAgent;
import io.floci.aws.services.datasync.model.DataSyncLocation;
import io.floci.aws.services.datasync.model.DataSyncLocationType;
import io.floci.aws.services.datasync.model.DataSyncPhase;
import io.floci.aws.services.datasync.model.DataSyncTask;
import io.floci.aws.services.datasync.model.DataSyncTaskExecution;
import io.floci.aws.services.datasync.model.DataSyncTransferCounters;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Translates the DataSync JSON wire protocol ({@code X-Amz-Target: FmrsService.<Action>})
 * to and from {@link DataSyncService} and {@link DataSyncTaskExecutions}.
 *
 * <p>Every location action is spelled out as its own switch label rather than matched by
 * prefix: the action tables in {@code docs/services/datasync.md} are generated from these
 * labels, and a prefix match would document none of them.
 */
@ApplicationScoped
public class DataSyncJsonHandler {

    private static final String CREATE_LOCATION = "CreateLocation";
    private static final String DESCRIBE_LOCATION = "DescribeLocation";
    private static final String UPDATE_LOCATION = "UpdateLocation";

    private final DataSyncService dataSyncService;
    private final DataSyncTaskExecutions taskExecutions;
    private final ObjectMapper mapper;

    @Inject
    public DataSyncJsonHandler(DataSyncService dataSyncService, DataSyncTaskExecutions taskExecutions,
                               ObjectMapper mapper) {
        this.dataSyncService = dataSyncService;
        this.taskExecutions = taskExecutions;
        this.mapper = mapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "CreateAgent" -> {
                DataSyncAgent agent = dataSyncService.createAgent(request, region);
                yield ok(mapper.createObjectNode().put("AgentArn", agent.getAgentArn()));
            }
            case "DescribeAgent" -> ok(describeAgent(dataSyncService.getAgent(text(request, "AgentArn"))));
            case "UpdateAgent" -> {
                dataSyncService.updateAgent(text(request, "AgentArn"), text(request, "Name"));
                yield ok(mapper.createObjectNode());
            }
            case "DeleteAgent" -> {
                dataSyncService.deleteAgent(text(request, "AgentArn"));
                yield ok(mapper.createObjectNode());
            }
            case "ListAgents" -> {
                DataSyncService.Page<DataSyncAgent> page = dataSyncService.listAgents(text(request, "NextToken"),
                        JsonNodes.asInt(request.path("MaxResults"), 0));
                ObjectNode response = mapper.createObjectNode();
                ArrayNode entries = response.putArray("Agents");
                for (DataSyncAgent agent : page.items()) {
                    ObjectNode entry = entries.addObject();
                    entry.put("AgentArn", agent.getAgentArn());
                    entry.put("Name", agent.getName() != null ? agent.getName() : "");
                    entry.put("Status", agent.getStatus());
                    entry.putObject("Platform").put("Version", agent.getPlatformVersion());
                }
                putNextToken(response, page.nextToken());
                yield ok(response);
            }

            case "CreateLocationAzureBlob", "CreateLocationEfs", "CreateLocationFsxLustre",
                 "CreateLocationFsxOntap", "CreateLocationFsxOpenZfs", "CreateLocationFsxWindows",
                 "CreateLocationHdfs", "CreateLocationNfs", "CreateLocationObjectStorage",
                 "CreateLocationS3", "CreateLocationSmb" -> {
                DataSyncLocation location = dataSyncService.createLocation(
                        locationType(action, CREATE_LOCATION), request, region);
                yield ok(mapper.createObjectNode().put("LocationArn", location.getLocationArn()));
            }
            case "DescribeLocationAzureBlob", "DescribeLocationEfs", "DescribeLocationFsxLustre",
                 "DescribeLocationFsxOntap", "DescribeLocationFsxOpenZfs", "DescribeLocationFsxWindows",
                 "DescribeLocationHdfs", "DescribeLocationNfs", "DescribeLocationObjectStorage",
                 "DescribeLocationS3", "DescribeLocationSmb" -> ok(describeLocation(dataSyncService.getLocation(
                        text(request, "LocationArn"), locationType(action, DESCRIBE_LOCATION))));
            case "UpdateLocationAzureBlob", "UpdateLocationEfs", "UpdateLocationFsxLustre",
                 "UpdateLocationFsxOntap", "UpdateLocationFsxOpenZfs", "UpdateLocationFsxWindows",
                 "UpdateLocationHdfs", "UpdateLocationNfs", "UpdateLocationObjectStorage",
                 "UpdateLocationS3", "UpdateLocationSmb" -> {
                dataSyncService.updateLocation(locationType(action, UPDATE_LOCATION), request);
                yield ok(mapper.createObjectNode());
            }
            case "ListLocations" -> {
                DataSyncService.Page<DataSyncLocation> page = dataSyncService.listLocations(request.get("Filters"),
                        text(request, "NextToken"), JsonNodes.asInt(request.path("MaxResults"), 0));
                ObjectNode response = mapper.createObjectNode();
                ArrayNode entries = response.putArray("Locations");
                for (DataSyncLocation location : page.items()) {
                    ObjectNode entry = entries.addObject();
                    entry.put("LocationArn", location.getLocationArn());
                    entry.put("LocationUri", location.getLocationUri());
                }
                putNextToken(response, page.nextToken());
                yield ok(response);
            }
            case "DeleteLocation" -> {
                dataSyncService.deleteLocation(text(request, "LocationArn"));
                yield ok(mapper.createObjectNode());
            }

            case "CreateTask" -> {
                DataSyncTask task = dataSyncService.createTask(request, region);
                yield ok(mapper.createObjectNode().put("TaskArn", task.getTaskArn()));
            }
            case "DescribeTask" -> ok(describeTask(dataSyncService.getTask(text(request, "TaskArn"))));
            case "UpdateTask" -> {
                dataSyncService.updateTask(request);
                yield ok(mapper.createObjectNode());
            }
            case "DeleteTask" -> {
                taskExecutions.deleteTask(text(request, "TaskArn"));
                yield ok(mapper.createObjectNode());
            }
            case "ListTasks" -> {
                DataSyncService.Page<DataSyncTask> page = dataSyncService.listTasks(request.get("Filters"),
                        text(request, "NextToken"), JsonNodes.asInt(request.path("MaxResults"), 0));
                ObjectNode response = mapper.createObjectNode();
                ArrayNode entries = response.putArray("Tasks");
                for (DataSyncTask task : page.items()) {
                    ObjectNode entry = entries.addObject();
                    entry.put("TaskArn", task.getTaskArn());
                    entry.put("Status", taskExecutions.taskStatus(task));
                    entry.put("Name", task.getName() != null ? task.getName() : "");
                    entry.put("TaskMode", task.getTaskMode());
                }
                putNextToken(response, page.nextToken());
                yield ok(response);
            }

            case "StartTaskExecution" -> ok(mapper.createObjectNode()
                    .put("TaskExecutionArn", taskExecutions.start(request).getTaskExecutionArn()));
            case "DescribeTaskExecution" -> ok(taskExecutions.describe(text(request, "TaskExecutionArn"),
                    this::describeTaskExecution));
            case "UpdateTaskExecution" -> {
                taskExecutions.update(text(request, "TaskExecutionArn"), request.get("Options"));
                yield ok(mapper.createObjectNode());
            }
            case "CancelTaskExecution" -> {
                taskExecutions.cancel(text(request, "TaskExecutionArn"));
                yield ok(mapper.createObjectNode());
            }
            case "ListTaskExecutions" -> {
                DataSyncService.Page<DataSyncTaskExecution> page = taskExecutions.list(text(request, "TaskArn"),
                        text(request, "NextToken"), JsonNodes.asInt(request.path("MaxResults"), 0));
                ObjectNode response = mapper.createObjectNode();
                ArrayNode entries = response.putArray("TaskExecutions");
                for (DataSyncTaskExecution execution : page.items()) {
                    ObjectNode entry = entries.addObject();
                    entry.put("TaskExecutionArn", execution.getTaskExecutionArn());
                    entry.put("Status", execution.getStatus());
                    entry.put("TaskMode", execution.getTaskMode());
                }
                putNextToken(response, page.nextToken());
                yield ok(response);
            }

            case "TagResource" -> {
                dataSyncService.tagResource(text(request, "ResourceArn"),
                        DataSyncService.tagsOf(request.path("Tags")));
                yield ok(mapper.createObjectNode());
            }
            case "UntagResource" -> {
                dataSyncService.untagResource(text(request, "ResourceArn"),
                        DataSyncService.stringList(request.path("Keys")));
                yield ok(mapper.createObjectNode());
            }
            case "ListTagsForResource" -> {
                Map<String, String> tags = dataSyncService.listTagsForResource(text(request, "ResourceArn"));
                ObjectNode response = mapper.createObjectNode();
                ArrayNode entries = response.putArray("Tags");
                tags.forEach((key, value) -> entries.addObject().put("Key", key).put("Value", value));
                yield ok(response);
            }

            default -> throw new AwsException("UnknownOperationException",
                    "Operation " + action + " is not supported by floci", 400);
        };
    }

    private static DataSyncLocationType locationType(String action, String operationPrefix) {
        String suffix = action.substring(operationPrefix.length());
        return DataSyncLocationType.fromOperationSuffix(suffix)
                .orElseThrow(() -> new AwsException("UnknownOperationException",
                        "Operation " + action + " is not supported by floci", 400));
    }

    private ObjectNode describeAgent(DataSyncAgent agent) {
        ObjectNode response = mapper.createObjectNode();
        response.put("AgentArn", agent.getAgentArn());
        response.put("Name", agent.getName() != null ? agent.getName() : "");
        response.put("Status", agent.getStatus());
        response.put("CreationTime", epochSeconds(agent.getCreationTime()));
        response.put("LastConnectionTime", epochSeconds(agent.getLastConnectionTime()));
        response.put("EndpointType", agent.getEndpointType());
        response.putObject("Platform").put("Version", agent.getPlatformVersion());
        if (agent.getVpcEndpointId() != null) {
            ObjectNode privateLink = response.putObject("PrivateLinkConfig");
            privateLink.put("VpcEndpointId", agent.getVpcEndpointId());
            putStrings(privateLink, "SubnetArns", agent.getSubnetArns());
            putStrings(privateLink, "SecurityGroupArns", agent.getSecurityGroupArns());
        }
        return response;
    }

    private ObjectNode describeLocation(DataSyncLocation location) {
        ObjectNode response = mapper.createObjectNode();
        response.put("LocationArn", location.getLocationArn());
        response.put("LocationUri", location.getLocationUri());
        JsonNode configuration = location.getConfiguration();
        for (String member : location.getLocationType().describeMembers()) {
            JsonNode value = configuration.get(member);
            if (value != null && !value.isNull()) {
                response.set(member, value.deepCopy());
            }
        }
        response.put("CreationTime", epochSeconds(location.getCreationTime()));
        return response;
    }

    private ObjectNode describeTask(DataSyncTask task) {
        ObjectNode response = mapper.createObjectNode();
        response.put("TaskArn", task.getTaskArn());
        response.put("Status", taskExecutions.taskStatus(task));
        taskExecutions.currentExecutionArn(task.getTaskArn())
                .ifPresent(executionArn -> response.put("CurrentTaskExecutionArn", executionArn));
        response.put("Name", task.getName() != null ? task.getName() : "");
        response.put("TaskMode", task.getTaskMode());
        response.put("SourceLocationArn", task.getSourceLocationArn());
        response.put("DestinationLocationArn", task.getDestinationLocationArn());
        if (task.getCloudWatchLogGroupArn() != null) {
            response.put("CloudWatchLogGroupArn", task.getCloudWatchLogGroupArn());
        }
        response.putArray("SourceNetworkInterfaceArns");
        response.putArray("DestinationNetworkInterfaceArns");
        response.set("Options", task.getOptions() != null
                ? task.getOptions().deepCopy() : mapper.createObjectNode());
        response.set("Excludes", task.getExcludes() != null
                ? task.getExcludes().deepCopy() : mapper.createArrayNode());
        response.set("Includes", task.getIncludes() != null
                ? task.getIncludes().deepCopy() : mapper.createArrayNode());
        if (task.getSchedule() != null) {
            response.set("Schedule", task.getSchedule().deepCopy());
        }
        if (task.getManifestConfig() != null) {
            response.set("ManifestConfig", task.getManifestConfig().deepCopy());
        }
        if (task.getTaskReportConfig() != null) {
            response.set("TaskReportConfig", task.getTaskReportConfig().deepCopy());
        }
        response.put("CreationTime", epochSeconds(task.getCreationTime()));
        return response;
    }

    private ObjectNode describeTaskExecution(DataSyncTaskExecution execution) {
        ObjectNode response = mapper.createObjectNode();
        response.put("TaskExecutionArn", execution.getTaskExecutionArn());
        response.put("Status", execution.getStatus());
        response.put("TaskMode", execution.getTaskMode());
        response.set("Options", execution.getOptions().deepCopy());
        response.set("Excludes", execution.getExcludes().deepCopy());
        response.set("Includes", execution.getIncludes().deepCopy());
        response.put("StartTime", epochSeconds(execution.getStartTime()));
        if (execution.getLaunchTime() != null) {
            response.put("LaunchTime", epochSeconds(execution.getLaunchTime()));
        }
        DataSyncTransferCounters counters = execution.getCounters();
        response.put("EstimatedFilesToTransfer", counters.estimatedFilesToTransfer());
        response.put("EstimatedBytesToTransfer", counters.estimatedBytesToTransfer());
        response.put("EstimatedFilesToDelete", counters.estimatedFilesToDelete());
        response.put("FilesPrepared", counters.filesPrepared());
        response.put("FilesTransferred", counters.filesTransferred());
        response.put("BytesTransferred", counters.bytesTransferred());
        response.put("BytesWritten", counters.bytesTransferred());
        response.put("BytesCompressed", counters.bytesTransferred());
        response.put("FilesSkipped", counters.filesSkipped());
        response.put("FilesDeleted", counters.filesDeleted());
        response.put("FilesVerified", counters.filesVerified());
        ObjectNode result = response.putObject("Result");
        putPhase(result, "Prepare", execution.getPrepare());
        putPhase(result, "Transfer", execution.getTransfer());
        putPhase(result, "Verify", execution.getVerify());
        if (execution.getEndTime() != null) {
            response.put("EndTime", epochSeconds(execution.getEndTime()));
            result.put("TotalDuration",
                    Duration.between(execution.getStartTime(), execution.getEndTime()).toMillis());
        }
        if (execution.getErrorCode() != null && execution.isFinished()) {
            result.put("ErrorCode", execution.getErrorCode());
            result.put("ErrorDetail", execution.getErrorDetail());
        }
        return response;
    }

    private static void putPhase(ObjectNode result, String name, DataSyncPhase phase) {
        result.put(name + "Status", phase.status());
        if (phase.durationMillis() != null) {
            result.put(name + "Duration", phase.durationMillis());
        }
    }

    private static void putStrings(ObjectNode parent, String member, List<String> values) {
        ArrayNode array = parent.putArray(member);
        values.forEach(array::add);
    }

    private static void putNextToken(ObjectNode response, String nextToken) {
        if (nextToken != null) {
            response.put("NextToken", nextToken);
        }
    }

    private static double epochSeconds(Instant instant) {
        return EpochSeconds.fromInstant((instant != null ? instant : Instant.EPOCH));
    }

    private static String text(JsonNode request, String member) {
        return request.hasNonNull(member) ? JsonNodes.asText(request.get(member)) : null;
    }

    private static Response ok(ObjectNode body) {
        return Response.ok(body).build();
    }
}
