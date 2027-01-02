package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJson11Controller;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchiveState;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.ConnectionState;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.HttpParameters;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.ReplayState;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.SqsParameters;
import io.floci.aws.services.eventbridge.model.Target;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * EventBridge JSON handler. Not a JAX-RS resource; dispatched from {@link AwsJson11Controller}.
 */
@ApplicationScoped
public class EventBridgeHandler {

    private static final Logger LOG = Logger.getLogger(EventBridgeHandler.class);

    private final EventBridgeService eventBridgeService;
    private final ObjectMapper objectMapper;

    @Inject
    public EventBridgeHandler(EventBridgeService eventBridgeService, ObjectMapper objectMapper) {
        this.eventBridgeService = eventBridgeService;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("EventBridge action: {0}", action);

        try {
            return switch (action) {
                case "CreateEventBus" -> handleCreateEventBus(request, region);
                case "DeleteEventBus" -> handleDeleteEventBus(request, region);
                case "DescribeEventBus" -> handleDescribeEventBus(request, region);
                case "UpdateEventBus" -> handleUpdateEventBus(request, region);
                case "ListEventBuses" -> handleListEventBuses(request, region);
                case "PutRule" -> handlePutRule(request, region);
                case "DeleteRule" -> handleDeleteRule(request, region);
                case "DescribeRule" -> handleDescribeRule(request, region);
                case "ListRules" -> handleListRules(request, region);
                case "EnableRule" -> handleEnableRule(request, region);
                case "DisableRule" -> handleDisableRule(request, region);
                case "PutTargets" -> handlePutTargets(request, region);
                case "RemoveTargets" -> handleRemoveTargets(request, region);
                case "ListTargetsByRule" -> handleListTargetsByRule(request, region);
                case "ListRuleNamesByTarget" -> handleListRuleNamesByTarget(request, region);
                case "PutEvents" -> handlePutEvents(request, region);
                case "TestEventPattern" -> handleTestEventPattern(request);
                case "ListTagsForResource" -> handleListTagsForResource(request, region);
                case "TagResource" -> handleTagResource(request, region);
                case "UntagResource" -> handleUntagResource(request, region);
                case "PutPermission" -> handlePutPermission(request, region);
                case "RemovePermission" -> handleRemovePermission(request, region);
                case "CreateArchive" -> handleCreateArchive(request, region);
                case "DescribeArchive" -> handleDescribeArchive(request, region);
                case "UpdateArchive" -> handleUpdateArchive(request, region);
                case "DeleteArchive" -> handleDeleteArchive(request, region);
                case "ListArchives" -> handleListArchives(request, region);
                case "CreateConnection" -> handleCreateConnection(request, region);
                case "DescribeConnection" -> handleDescribeConnection(request, region);
                case "UpdateConnection" -> handleUpdateConnection(request, region);
                case "DeleteConnection" -> handleDeleteConnection(request, region);
                case "ListConnections" -> handleListConnections(request, region);
                case "CreateApiDestination" -> handleCreateApiDestination(request, region);
                case "DescribeApiDestination" -> handleDescribeApiDestination(request, region);
                case "UpdateApiDestination" -> handleUpdateApiDestination(request, region);
                case "DeleteApiDestination" -> handleDeleteApiDestination(request, region);
                case "ListApiDestinations" -> handleListApiDestinations(request, region);
                case "StartReplay" -> handleStartReplay(request, region);
                case "DescribeReplay" -> handleDescribeReplay(request, region);
                case "CancelReplay" -> handleCancelReplay(request, region);
                case "ListReplays" -> handleListReplays(request, region);
                default -> Response.status(400)
                        .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                        .build();
            };
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus())
                    .entity(new AwsErrorResponse(e.getErrorCode(), e.getMessage()))
                    .build();
        } catch (Exception e) {
            LOG.errorv("EventBridge error processing action {0}: {1}", action, e.getMessage());
            return Response.status(500)
                    .entity(new AwsErrorResponse("InternalFailure", e.getMessage()))
                    .build();
        }
    }

    private Response handleCreateEventBus(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String eventSourceName = JsonNodes.asText(request.path("EventSourceName"), null);
        String description = JsonNodes.asText(request.path("Description"), null);
        String kmsKey = JsonNodes.asText(request.path("KmsKeyIdentifier"), null);
        Map<String, String> tags = parseTagsArray(request.path("Tags"));
        EventBus bus = eventBridgeService.createEventBus(name, eventSourceName, description, kmsKey,
                configJson(request.path("DeadLetterConfig")), configJson(request.path("LogConfig")), tags, region);
        // CreateEventBus answers with the bus's ARN and the configuration it was given.
        ObjectNode configuration = buildBusNode(bus);
        configuration.remove(List.of("Name", "Arn", "CreationTime", "Policy"));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("EventBusArn", bus.getArn());
        response.setAll(configuration);
        return Response.ok(response).build();
    }

    private Response handleDeleteEventBus(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        eventBridgeService.deleteEventBus(name, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeEventBus(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        EventBus bus = eventBridgeService.describeEventBus(name, region);
        return Response.ok(buildBusNode(bus)).build();
    }

    private Response handleUpdateEventBus(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String description = JsonNodes.asText(request.path("Description"), null);
        String kmsKey = JsonNodes.asText(request.path("KmsKeyIdentifier"), null);
        // Empty {} is treated as "no change", matching how omitted/null inputs flow.
        // Only a populated object triggers a write to the bus's nested config field.
        EventBus bus = eventBridgeService.updateEventBus(name, description, kmsKey,
                configJson(request.path("DeadLetterConfig")), configJson(request.path("LogConfig")), region);
        return Response.ok(buildBusNode(bus)).build();
    }

    /** A nested configuration object as its JSON; empty {} or absent means not given. */
    private static String configJson(JsonNode node) {
        return node.isObject() && !node.isEmpty() ? node.toString() : null;
    }

    private Response handleListEventBuses(JsonNode request, String region) {
        String namePrefix = JsonNodes.asText(request.path("NamePrefix"), null);
        PaginatedResult<EventBus> page = eventBridgeService.listEventBuses(namePrefix,
                readLimit(request.path("Limit")),
                Pagination.parseNextToken(request, "NextToken", "SerializationException"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode busesArray = response.putArray("EventBuses");
        for (EventBus bus : page.items()) {
            busesArray.add(buildBusNode(bus));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handlePutRule(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        String eventPattern = JsonNodes.asText(request.path("EventPattern"), null);
        String scheduleExpression = JsonNodes.asText(request.path("ScheduleExpression"), null);
        RuleState state = parseRuleState(JsonNodes.asText(request.path("State"), null));
        String description = JsonNodes.asText(request.path("Description"), null);
        String roleArn = JsonNodes.asText(request.path("RoleArn"), null);
        Map<String, String> tags = parseTagsArray(request.path("Tags"));
        Rule rule = eventBridgeService.putRule(name, busName, eventPattern, scheduleExpression,
                state, description, roleArn, tags, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("RuleArn", rule.getArn());
        return Response.ok(response).build();
    }

    private Response handleDeleteRule(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        eventBridgeService.deleteRule(name, busName, JsonNodes.asBoolean(request.path("Force"), false), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeRule(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        Rule rule = eventBridgeService.describeRule(name, busName, region);
        return Response.ok(buildRuleNode(rule)).build();
    }

    private Response handleListRules(JsonNode request, String region) {
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        String namePrefix = JsonNodes.asText(request.path("NamePrefix"), null);
        Integer limit = readLimit(request.path("Limit"));
        String nextToken = JsonNodes.asText(request.path("NextToken"), null);
        PaginatedResult<Rule> page = eventBridgeService.listRules(busName, namePrefix, limit, nextToken, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode rulesArray = response.putArray("Rules");
        for (Rule rule : page.items()) {
            rulesArray.add(buildRuleNode(rule));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    /**
     * Reads an integer {@code Limit} without coercion: a string, boolean or fractional value is
     * a SerializationException, and an integral value wider than an int fails the range check
     * instead of being truncated into it.
     */
    private static Integer readLimit(JsonNode limit) {
        if (limit.isMissingNode() || limit.isNull()) {
            return null;
        }
        if (!limit.isIntegralNumber()) {
            throw new AwsException("SerializationException",
                    "'" + JsonNodes.asText(limit) + "' can not be converted to Integer", 400);
        }
        if (!JsonNodes.canConvertToInt(limit)) {
            throw EventBridgeService.limitOutOfRange(JsonNodes.asText(limit), limit.bigIntegerValue().signum() < 0);
        }
        return JsonNodes.intValue(limit);
    }

    private Response handleEnableRule(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        eventBridgeService.enableRule(name, busName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDisableRule(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        eventBridgeService.disableRule(name, busName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handlePutTargets(JsonNode request, String region) {
        String ruleName = JsonNodes.asText(request.path("Rule"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        List<Target> targets = new ArrayList<>();
        JsonNode targetsNode = request.path("Targets");
        if (targetsNode.isArray()) {
            for (JsonNode t : targetsNode) {
                String input = JsonNodes.asText(t.path("Input"), "");
                String inputPath = JsonNodes.asText(t.path("InputPath"), "");
                Target target = new Target(
                        JsonNodes.asText(t.path("Id"), null),
                        JsonNodes.asText(t.path("Arn"), null),
                        input.isEmpty() ? null : input,
                        inputPath.isEmpty() ? null : inputPath
                );
                target.setRoleArn(JsonNodes.asText(t.path("RoleArn"), null));
                target.setInputTransformer(InputTransformer.fromJson(t.path("InputTransformer")));
                JsonNode kinesisParamsNode = t.path("KinesisParameters");
                if (kinesisParamsNode.isObject()) {
                    target.setKinesisParameters(
                            objectMapper.convertValue(kinesisParamsNode, Target.KinesisParameters.class));
                }
                JsonNode sqsParamsNode = t.path("SqsParameters");
                if (!sqsParamsNode.isMissingNode() && sqsParamsNode.isObject()) {
                    String messageGroupId = JsonNodes.asText(sqsParamsNode.path("MessageGroupId"), null);
                    if (messageGroupId != null) {
                        SqsParameters sqsParameters = new SqsParameters();
                        sqsParameters.setMessageGroupId(messageGroupId);
                        target.setSqsParameters(sqsParameters);
                    }
                }
                JsonNode batchParamsNode = t.path("BatchParameters");
                if (!batchParamsNode.isMissingNode() && batchParamsNode.isObject()) {
                    target.setBatchParameters(objectMapper.convertValue(batchParamsNode, BatchParameters.class));
                }
                JsonNode ecsParamsNode = t.path("EcsParameters");
                if (!ecsParamsNode.isMissingNode() && ecsParamsNode.isObject()) {
                    target.setEcsParameters(objectMapper.convertValue(ecsParamsNode, EcsParameters.class));
                }
                JsonNode redshiftParamsNode = t.path("RedshiftDataParameters");
                if (!redshiftParamsNode.isMissingNode() && redshiftParamsNode.isObject()) {
                    target.setRedshiftDataParameters(
                            objectMapper.convertValue(redshiftParamsNode, RedshiftDataParameters.class));
                }
                JsonNode retryPolicyNode = t.path("RetryPolicy");
                if (retryPolicyNode.isObject()) {
                    target.setRetryPolicy(objectMapper.convertValue(retryPolicyNode, Target.RetryPolicy.class));
                }
                JsonNode deadLetterConfigNode = t.path("DeadLetterConfig");
                if (deadLetterConfigNode.isObject()) {
                    target.setDeadLetterConfig(
                            objectMapper.convertValue(deadLetterConfigNode, Target.DeadLetterConfig.class));
                }
                JsonNode httpParamsNode = t.path("HttpParameters");
                if (!httpParamsNode.isMissingNode() && httpParamsNode.isObject()) {
                    target.setHttpParameters(objectMapper.convertValue(httpParamsNode, HttpParameters.class));
                }
                JsonNode appSyncParamsNode = t.path("AppSyncParameters");
                if (appSyncParamsNode.isObject()) {
                    target.setAppSyncParameters(objectMapper.convertValue(appSyncParamsNode, Target.AppSyncParameters.class));
                }
                targets.add(target);
            }
        }
        int failed = eventBridgeService.putTargets(ruleName, busName, targets, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("FailedEntryCount", failed);
        response.putArray("FailedEntries");
        return Response.ok(response).build();
    }

    private Response handleRemoveTargets(JsonNode request, String region) {
        String ruleName = JsonNodes.asText(request.path("Rule"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        List<String> ids = new ArrayList<>();
        JsonNode idsNode = request.path("Ids");
        if (idsNode.isArray()) {
            for (JsonNode id : idsNode) {
                ids.add(JsonNodes.asText(id));
            }
        }
        EventBridgeService.RemoveTargetsResult result =
                eventBridgeService.removeTargets(ruleName, busName, ids, JsonNodes.asBoolean(request.path("Force"), false),
                        region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("SuccessfulEntryCount", result.successfulCount());
        response.put("FailedEntryCount", result.failedCount());
        response.putArray("SuccessfulEntries");
        response.putArray("FailedEntries");
        return Response.ok(response).build();
    }

    private Response handleListRuleNamesByTarget(JsonNode request, String region) {
        String targetArn = targetLookupString(request, "TargetArn");
        String busName = targetLookupString(request, "EventBusName");
        String nextToken = targetLookupString(request, "NextToken");
        PaginatedResult<String> page = eventBridgeService.listRuleNamesByTarget(
                targetArn, busName, readLimit(request.path("Limit")), nextToken, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode names = response.putArray("RuleNames");
        page.items().forEach(names::add);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static String targetLookupString(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new AwsException("SerializationException", field + " must be a string.", 400);
        }
        return value.stringValue(null);
    }

    private Response handleListTargetsByRule(JsonNode request, String region) {
        String ruleName = JsonNodes.asText(request.path("Rule"), null);
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        PaginatedResult<Target> page = eventBridgeService.listTargetsByRule(ruleName, busName,
                readLimit(request.path("Limit")),
                Pagination.parseNextToken(request, "NextToken", "SerializationException"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode targetsArray = response.putArray("Targets");
        for (Target t : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Id", t.getId());
            node.put("Arn", t.getArn());
            if (t.getInput() != null) {
                node.put("Input", t.getInput());
            }
            if (t.getInputPath() != null) {
                node.put("InputPath", t.getInputPath());
            }
            if (t.getInputTransformer() != null) {
                ObjectNode transformerNode = node.putObject("InputTransformer");
                ObjectNode pathsNode = transformerNode.putObject("InputPathsMap");
                t.getInputTransformer().getInputPathsMap().forEach(pathsNode::put);
                if (t.getInputTransformer().getInputTemplate() != null) {
                    transformerNode.put("InputTemplate", t.getInputTransformer().getInputTemplate());
                }
            }
            if (t.getKinesisParameters() != null) {
                node.set("KinesisParameters", objectMapper.valueToTree(t.getKinesisParameters()));
            }
            if (t.getSqsParameters() != null && t.getSqsParameters().getMessageGroupId() != null) {
                node.putObject("SqsParameters").put("MessageGroupId", t.getSqsParameters().getMessageGroupId());
            }
            if (t.getBatchParameters() != null) {
                node.set("BatchParameters", objectMapper.valueToTree(t.getBatchParameters()));
            }
            if (t.getEcsParameters() != null) {
                node.set("EcsParameters", objectMapper.valueToTree(t.getEcsParameters()));
            }
            if (t.getRedshiftDataParameters() != null) {
                node.set("RedshiftDataParameters", objectMapper.valueToTree(t.getRedshiftDataParameters()));
            }
            if (t.getRetryPolicy() != null) {
                node.set("RetryPolicy", objectMapper.valueToTree(t.getRetryPolicy()));
            }
            if (t.getRoleArn() != null) {
                node.put("RoleArn", t.getRoleArn());
            }
            if (t.getDeadLetterConfig() != null) {
                node.set("DeadLetterConfig", objectMapper.valueToTree(t.getDeadLetterConfig()));
            }
            if (t.getHttpParameters() != null) {
                node.set("HttpParameters", objectMapper.valueToTree(t.getHttpParameters()));
            }
            if (t.getAppSyncParameters() != null) {
                node.set("AppSyncParameters", objectMapper.valueToTree(t.getAppSyncParameters()));
            }
            targetsArray.add(node);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handlePutEvents(JsonNode request, String region) {
        EventBridgeRequestShapes.check("PutEvents", request);
        List<Map<String, Object>> entries = new ArrayList<>();
        JsonNode entriesNode = request.path("Entries");
        if (entriesNode.isArray()) {
            for (JsonNode entryNode : entriesNode) {
                Map<String, Object> entry = new HashMap<>();
                if (!entryNode.path("EventBusName").isMissingNode()) {
                    entry.put("EventBusName", JsonNodes.asText(entryNode.path("EventBusName"), null));
                }
                if (!entryNode.path("Source").isMissingNode()) {
                    entry.put("Source", JsonNodes.asText(entryNode.path("Source"), null));
                }
                if (!entryNode.path("DetailType").isMissingNode()) {
                    entry.put("DetailType", JsonNodes.asText(entryNode.path("DetailType"), null));
                }
                if (!entryNode.path("Detail").isMissingNode()) {
                    entry.put("Detail", JsonNodes.asText(entryNode.path("Detail"), null));
                }
                if (!entryNode.path("Resources").isMissingNode()) {
                    entry.put("Resources", entryNode.path("Resources"));
                }
                Instant time = AwsJsonTimestamp.epochSeconds(entryNode, "Time", "SerializationException");
                if (time != null) {
                    entry.put("Time", time);
                }
                entries.add(entry);
            }
        }
        EventBridgeService.PutEventsResult result = eventBridgeService.putEventsFromRequest(entries, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("FailedEntryCount", result.failedCount());
        ArrayNode resultEntries = response.putArray("Entries");
        for (Map<String, String> entry : result.entries()) {
            ObjectNode node = objectMapper.createObjectNode();
            entry.forEach(node::put);
            resultEntries.add(node);
        }
        return Response.ok(response).build();
    }

    private Response handleTestEventPattern(JsonNode request) {
        String eventPattern = JsonNodes.asText(request.path("EventPattern"), null);
        String event = JsonNodes.asText(request.path("Event"), null);
        boolean result = eventBridgeService.testEventPattern(eventPattern, event);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Result", result);
        return Response.ok(response).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceARN"), null);
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceARN is required.", 400);
        }
        Map<String, String> tags = eventBridgeService.listTagsForResource(resourceArn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tagsArray = response.putArray("Tags");
        tags.forEach((key, value) -> {
            ObjectNode tagNode = objectMapper.createObjectNode();
            tagNode.put("Key", key);
            tagNode.put("Value", value);
            tagsArray.add(tagNode);
        });
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceARN"), null);
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceARN is required.", 400);
        }
        Map<String, String> tags = parseTagsArray(request.path("Tags"));
        eventBridgeService.tagResource(resourceArn, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceARN"), null);
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceARN is required.", 400);
        }
        List<String> tagKeys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> tagKeys.add(JsonNodes.asText(k)));
        eventBridgeService.untagResource(resourceArn, tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handlePutPermission(JsonNode request, String region) {
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        String action = JsonNodes.asText(request.path("Action"), null);
        String principal = JsonNodes.asText(request.path("Principal"), null);
        String statementId = JsonNodes.asText(request.path("StatementId"), null);
        String policy = JsonNodes.asText(request.path("Policy"), null);
        JsonNode conditionNode = request.path("Condition");
        String conditionJson = conditionNode.isMissingNode() || conditionNode.isNull()
                ? null : conditionNode.toString();
        eventBridgeService.putPermission(busName, action, principal, statementId,
                conditionJson, policy, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleRemovePermission(JsonNode request, String region) {
        String busName = JsonNodes.asText(request.path("EventBusName"), null);
        String statementId = JsonNodes.asText(request.path("StatementId"), null);
        boolean removeAll = JsonNodes.asBoolean(request.path("RemoveAllPermissions"), false);
        eventBridgeService.removePermission(busName, statementId, removeAll, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ──────────────────────────── Archives ────────────────────────────

    private Response handleCreateArchive(JsonNode request, String region) {
        // AWS refuses a tag list on an archive, as it does the tag operations, and creates nothing; an empty list is accepted.
        JsonNode tags = request.path("Tags");
        if (tags.isArray() && !tags.isEmpty()) {
            throw EventBridgeErrors.archiveTagsUnsupported();
        }
        String archiveName = JsonNodes.asText(request.path("ArchiveName"), null);
        String eventSourceArn = JsonNodes.asText(request.path("EventSourceArn"), null);
        String description = JsonNodes.asText(request.path("Description"), null);
        String eventPattern = JsonNodes.asText(request.path("EventPattern"), null);
        int retentionDays = JsonNodes.asInt(request.path("RetentionDays"), 0);
        Archive archive = eventBridgeService.createArchive(
                archiveName, eventSourceArn, description, eventPattern, retentionDays, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ArchiveArn", archive.getArchiveArn());
        response.put("State", archive.getState().name());
        response.put("CreationTime", archive.getCreationTime().getEpochSecond());
        return Response.ok(response).build();
    }

    private Response handleDescribeArchive(JsonNode request, String region) {
        String archiveName = JsonNodes.asText(request.path("ArchiveName"), null);
        Archive archive = eventBridgeService.describeArchive(archiveName, region);
        return Response.ok(buildArchiveNode(archive, true)).build();
    }

    private Response handleUpdateArchive(JsonNode request, String region) {
        String archiveName = JsonNodes.asText(request.path("ArchiveName"), null);
        String description = JsonNodes.asText(request.path("Description"), null);
        String eventPattern = JsonNodes.asText(request.path("EventPattern"), null);
        Integer retentionDays = request.hasNonNull("RetentionDays")
                ? JsonNodes.asInt(request.get("RetentionDays"), 0) : null;
        Archive archive = eventBridgeService.updateArchive(
                archiveName, description, eventPattern, retentionDays, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ArchiveArn", archive.getArchiveArn());
        response.put("State", archive.getState().name());
        response.put("CreationTime", archive.getCreationTime().getEpochSecond());
        return Response.ok(response).build();
    }

    private Response handleDeleteArchive(JsonNode request, String region) {
        String archiveName = JsonNodes.asText(request.path("ArchiveName"), null);
        eventBridgeService.deleteArchive(archiveName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListArchives(JsonNode request, String region) {
        String namePrefix = JsonNodes.asText(request.path("NamePrefix"), null);
        String eventSourceArn = JsonNodes.asText(request.path("EventSourceArn"), null);
        ArchiveState state = parseArchiveState(JsonNodes.asText(request.path("State"), null));
        PaginatedResult<Archive> page = eventBridgeService.listArchives(namePrefix, eventSourceArn, state,
                readLimit(request.path("Limit")),
                Pagination.parseNextToken(request, "NextToken", "SerializationException"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode archivesArray = response.putArray("Archives");
        for (Archive archive : page.items()) {
            archivesArray.add(buildArchiveNode(archive, false));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── Connections ────────────────────────────

    private Response handleCreateConnection(JsonNode request, String region) {
        Connection connection = eventBridgeService.createConnection(
                JsonNodes.asText(request.path("Name"), null),
                JsonNodes.asText(request.path("Description"), null),
                JsonNodes.asText(request.path("AuthorizationType"), null),
                objectAsJson(request.path("AuthParameters")),
                objectAsJson(request.path("InvocationConnectivityParameters")),
                JsonNodes.asText(request.path("KmsKeyIdentifier"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ConnectionArn", connection.getConnectionArn());
        response.put("ConnectionState", connection.getConnectionState().name());
        response.put("CreationTime", connection.getCreationTime().getEpochSecond());
        response.put("LastModifiedTime", connection.getLastModifiedTime().getEpochSecond());
        return Response.ok(response).build();
    }

    private Response handleDescribeConnection(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        Connection connection = eventBridgeService.describeConnection(name, region);
        return Response.ok(buildConnectionNode(connection, true)).build();
    }

    private Response handleUpdateConnection(JsonNode request, String region) {
        Connection connection = eventBridgeService.updateConnection(
                JsonNodes.asText(request.path("Name"), null),
                JsonNodes.asText(request.path("Description"), null),
                JsonNodes.asText(request.path("AuthorizationType"), null),
                objectAsJson(request.path("AuthParameters")),
                objectAsJson(request.path("InvocationConnectivityParameters")),
                JsonNodes.asText(request.path("KmsKeyIdentifier"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ConnectionArn", connection.getConnectionArn());
        response.put("ConnectionState", connection.getConnectionState().name());
        response.put("CreationTime", connection.getCreationTime().getEpochSecond());
        response.put("LastModifiedTime", connection.getLastModifiedTime().getEpochSecond());
        response.put("LastAuthorizedTime", connection.getLastAuthorizedTime().getEpochSecond());
        return Response.ok(response).build();
    }

    private Response handleDeleteConnection(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        Connection connection = eventBridgeService.deleteConnection(name, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ConnectionArn", connection.getConnectionArn());
        response.put("ConnectionState", ConnectionState.DELETING.name());
        response.put("CreationTime", connection.getCreationTime().getEpochSecond());
        response.put("LastModifiedTime", connection.getLastModifiedTime().getEpochSecond());
        response.put("LastAuthorizedTime", connection.getLastAuthorizedTime().getEpochSecond());
        return Response.ok(response).build();
    }

    private Response handleListConnections(JsonNode request, String region) {
        String namePrefix = JsonNodes.asText(request.path("NamePrefix"), null);
        ConnectionState state = parseConnectionState(JsonNodes.asText(request.path("ConnectionState"), null));
        Integer limit = readLimit(request.path("Limit"));
        String nextToken = Pagination.parseNextToken(request, "NextToken", "SerializationException");
        PaginatedResult<Connection> page = eventBridgeService.listConnections(namePrefix, state, limit, nextToken, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode connectionsArray = response.putArray("Connections");
        for (Connection connection : page.items()) {
            connectionsArray.add(buildConnectionNode(connection, false));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── Api Destinations ────────────────────────────

    private Response handleCreateApiDestination(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String description = JsonNodes.asText(request.path("Description"), null);
        String connectionArn = JsonNodes.asText(request.path("ConnectionArn"), null);
        String invocationEndpoint = JsonNodes.asText(request.path("InvocationEndpoint"), null);
        String httpMethod = JsonNodes.asText(request.path("HttpMethod"), null);
        Integer invocationRateLimitPerSecond = request.hasNonNull("InvocationRateLimitPerSecond")
                ? JsonNodes.asInt(request.path("InvocationRateLimitPerSecond"), 0) : null;

        ApiDestination destination = eventBridgeService.createApiDestination(
                name, description, connectionArn, invocationEndpoint,
                httpMethod, invocationRateLimitPerSecond, region);
        return buildApiDestinationMutationResponse(destination);
    }

    private Response buildApiDestinationMutationResponse(ApiDestination destination) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ApiDestinationArn", destination.getArn());
        response.put("ApiDestinationState", destination.getApiDestinationState().name());
        response.put("CreationTime", destination.getCreationTime().getEpochSecond());
        response.put("LastModifiedTime", destination.getLastModifiedTime().getEpochSecond());
        return Response.ok(response).build();
    }

    private Response handleDescribeApiDestination(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        ApiDestination destination = eventBridgeService.describeApiDestination(name, region);
        return Response.ok(buildApiDestinationNode(destination, true)).build();
    }

    private Response handleUpdateApiDestination(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String description = request.has("Description") ? JsonNodes.asText(request.path("Description"), null) : null;
        String connectionArn = request.has("ConnectionArn") ? JsonNodes.asText(request.path("ConnectionArn"), null) : null;
        String invocationEndpoint = request.has("InvocationEndpoint") ? JsonNodes.asText(request.path("InvocationEndpoint"), null) : null;
        String httpMethod = request.has("HttpMethod") ? JsonNodes.asText(request.path("HttpMethod"), null) : null;
        Integer invocationRateLimitPerSecond = request.hasNonNull("InvocationRateLimitPerSecond")
                ? JsonNodes.asInt(request.path("InvocationRateLimitPerSecond"), 0) : null;

        ApiDestination destination = eventBridgeService.updateApiDestination(
                name, description, connectionArn, invocationEndpoint,
                httpMethod, invocationRateLimitPerSecond, region);
        return buildApiDestinationMutationResponse(destination);
    }

    private Response handleDeleteApiDestination(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        eventBridgeService.deleteApiDestination(name, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListApiDestinations(JsonNode request, String region) {
        String namePrefix = JsonNodes.asText(request.path("NamePrefix"), null);
        String connectionArn = JsonNodes.asText(request.path("ConnectionArn"), null);
        String nextToken = JsonNodes.asText(request.path("NextToken"), null);
        int limit = request.hasNonNull("Limit") ? JsonNodes.asInt(request.path("Limit"), 0) : 100;
        if (limit < 1 || limit > 100) {
            throw new AwsException("ValidationException", "Limit must be between 1 and 100.", 400);
        }
        // The list is sorted by name, so NextToken is simply the name of the last item on the previous page
        List<ApiDestination> destinations = eventBridgeService.listApiDestinations(namePrefix, connectionArn, region)
                .stream()
                .filter(dest -> nextToken == null || dest.getName().compareTo(nextToken) > 0)
                .toList();
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("ApiDestinations");
        for (ApiDestination dest : destinations.subList(0, Math.min(limit, destinations.size()))) {
            array.add(buildApiDestinationNode(dest, false));
        }
        if (destinations.size() > limit) {
            response.put("NextToken", destinations.get(limit - 1).getName());
        }
        return Response.ok(response).build();
    }

    private ObjectNode buildApiDestinationNode(ApiDestination dest, boolean full) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ApiDestinationArn", dest.getArn());
        node.put("Name", dest.getName());
        node.put("ApiDestinationState", dest.getApiDestinationState().name());
        node.put("ConnectionArn", dest.getConnectionArn());
        node.put("InvocationEndpoint", dest.getInvocationEndpoint());
        node.put("HttpMethod", dest.getHttpMethod());
        if (dest.getInvocationRateLimitPerSecond() != null) {
            node.put("InvocationRateLimitPerSecond", dest.getInvocationRateLimitPerSecond());
        }
        if (full && dest.getDescription() != null) {
            node.put("Description", dest.getDescription());
        }
        if (dest.getCreationTime() != null) {
            node.put("CreationTime", dest.getCreationTime().getEpochSecond());
        }
        if (dest.getLastModifiedTime() != null) {
            node.put("LastModifiedTime", dest.getLastModifiedTime().getEpochSecond());
        }
        return node;
    }

    // ──────────────────────────── Replays ────────────────────────────

    private Response handleStartReplay(JsonNode request, String region) {
        String replayName = JsonNodes.asText(request.path("ReplayName"), null);
        String description = JsonNodes.asText(request.path("Description"), null);
        String eventSourceArn = JsonNodes.asText(request.path("EventSourceArn"), null);
        Instant eventStartTime = parseTimestamp(request.path("EventStartTime"));
        Instant eventEndTime = parseTimestamp(request.path("EventEndTime"));
        String destinationArn = JsonNodes.asText(request.path("Destination").path("Arn"), null);
        Replay replay = eventBridgeService.startReplay(
                replayName, description, eventSourceArn,
                eventStartTime, eventEndTime, destinationArn, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ReplayArn", replay.getReplayArn());
        response.put("State", replay.getState().name());
        response.put("ReplayStartTime", replay.getReplayStartTime().getEpochSecond());
        return Response.ok(response).build();
    }

    private Response handleDescribeReplay(JsonNode request, String region) {
        String replayName = JsonNodes.asText(request.path("ReplayName"), null);
        Replay replay = eventBridgeService.describeReplay(replayName, region);
        return Response.ok(buildReplayNode(replay, true)).build();
    }

    private Response handleCancelReplay(JsonNode request, String region) {
        String replayName = JsonNodes.asText(request.path("ReplayName"), null);
        Replay replay = eventBridgeService.cancelReplay(replayName, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ReplayArn", replay.getReplayArn());
        response.put("State", replay.getState().name());
        if (replay.getStateReason() != null) {
            response.put("StateReason", replay.getStateReason());
        }
        return Response.ok(response).build();
    }

    private Response handleListReplays(JsonNode request, String region) {
        String namePrefix = JsonNodes.asText(request.path("NamePrefix"), null);
        String eventSourceArn = JsonNodes.asText(request.path("EventSourceArn"), null);
        ReplayState state = parseReplayState(JsonNodes.asText(request.path("State"), null));
        PaginatedResult<Replay> page = eventBridgeService.listReplays(namePrefix, eventSourceArn, state,
                readLimit(request.path("Limit")),
                Pagination.parseNextToken(request, "NextToken", "SerializationException"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode replaysArray = response.putArray("Replays");
        for (Replay replay : page.items()) {
            replaysArray.add(buildReplayNode(replay, false));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private ObjectNode buildBusNode(EventBus bus) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", bus.getName());
        node.put("Arn", bus.getArn());
        if (bus.getDescription() != null) {
            node.put("Description", bus.getDescription());
        }
        if (bus.getCreatedTime() != null) {
            node.put("CreationTime", bus.getCreatedTime().getEpochSecond());
        }
        if (bus.getPolicy() != null) {
            node.put("Policy", eventBridgeService.policyAsKept(bus));
        }
        if (bus.getKmsKeyIdentifier() != null) {
            node.put("KmsKeyIdentifier", bus.getKmsKeyIdentifier());
        }
        // Stored as raw JSON strings; emitted as JSON objects so SDK clients
        // can deserialize them as structs. Do NOT use node.put(...) here.
        if (bus.getDeadLetterConfig() != null) {
            try {
                node.set("DeadLetterConfig", objectMapper.readTree(bus.getDeadLetterConfig()));
            } catch (Exception e) {
                LOG.warnv("Failed to parse stored DeadLetterConfig for bus {0} (arn={1}); "
                        + "field omitted from response. Stored value: {2}. Error: {3}",
                        bus.getName(), bus.getArn(), bus.getDeadLetterConfig(), e.getMessage());
            }
        }
        if (bus.getLogConfig() != null) {
            try {
                node.set("LogConfig", objectMapper.readTree(bus.getLogConfig()));
            } catch (Exception e) {
                LOG.warnv("Failed to parse stored LogConfig for bus {0} (arn={1}); "
                        + "field omitted from response. Stored value: {2}. Error: {3}",
                        bus.getName(), bus.getArn(), bus.getLogConfig(), e.getMessage());
            }
        }
        return node;
    }

    private ObjectNode buildRuleNode(Rule rule) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", rule.getName());
        node.put("Arn", rule.getArn());
        node.put("EventBusName", rule.getEventBusName());
        node.put("State", rule.getState().name());
        if (rule.getEventPattern() != null) {
            node.put("EventPattern", rule.getEventPattern());
        }
        if (rule.getScheduleExpression() != null) {
            node.put("ScheduleExpression", rule.getScheduleExpression());
        }
        if (rule.getDescription() != null) {
            node.put("Description", rule.getDescription());
        }
        if (rule.getRoleArn() != null) {
            node.put("RoleArn", rule.getRoleArn());
        }
        if (rule.getManagedBy() != null) {
            node.put("ManagedBy", rule.getManagedBy());
        }
        return node;
    }

    private RuleState parseRuleState(String state) {
        if (state == null || state.isBlank()) {
            return RuleState.ENABLED;
        }
        return switch (state.toUpperCase()) {
            case "DISABLED" -> RuleState.DISABLED;
            default -> RuleState.ENABLED;
        };
    }

    private Map<String, String> parseTagsArray(JsonNode tagsNode) {
        Map<String, String> tags = new HashMap<>();
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = JsonNodes.asText(tag.path("Key"), null);
                String value = JsonNodes.asText(tag.path("Value"), null);
                if (key != null) {
                    tags.put(key, value);
                }
            }
        }
        return tags;
    }

    private ObjectNode buildArchiveNode(Archive archive, boolean full) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ArchiveName", archive.getArchiveName());
        node.put("EventSourceArn", archive.getEventSourceArn());
        node.put("State", archive.getState().name());
        node.put("EventCount", archive.getEventCount());
        node.put("SizeBytes", archive.getSizeBytes());
        node.put("RetentionDays", archive.getRetentionDays());
        if (archive.getCreationTime() != null) {
            node.put("CreationTime", archive.getCreationTime().getEpochSecond());
        }
        if (full) {
            node.put("ArchiveArn", archive.getArchiveArn());
            if (archive.getDescription() != null) {
                node.put("Description", archive.getDescription());
            }
            if (archive.getEventPattern() != null) {
                node.put("EventPattern", archive.getEventPattern());
            }
            if (archive.getStateReason() != null) {
                node.put("StateReason", archive.getStateReason());
            }
        }
        return node;
    }

    private ObjectNode buildConnectionNode(Connection connection, boolean full) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", connection.getName());
        node.put("ConnectionArn", connection.getConnectionArn());
        node.put("ConnectionState", connection.getConnectionState().name());
        node.put("AuthorizationType", connection.getAuthorizationType());
        if (connection.getStateReason() != null) {
            node.put("StateReason", connection.getStateReason());
        }
        if (connection.getCreationTime() != null) {
            node.put("CreationTime", connection.getCreationTime().getEpochSecond());
        }
        if (connection.getLastModifiedTime() != null) {
            node.put("LastModifiedTime", connection.getLastModifiedTime().getEpochSecond());
        }
        if (connection.getLastAuthorizedTime() != null) {
            node.put("LastAuthorizedTime", connection.getLastAuthorizedTime().getEpochSecond());
        }
        if (full) {
            if (connection.getDescription() != null) {
                node.put("Description", connection.getDescription());
            }
            node.put("SecretArn", connection.getSecretArn());
            if (connection.getKmsKeyIdentifier() != null) {
                node.put("KmsKeyIdentifier", connection.getKmsKeyIdentifier());
            }
            JsonNode authParameters = sanitizeAuthParameters(connection.getAuthParameters());
            if (authParameters != null) {
                node.set("AuthParameters", authParameters);
            }
            JsonNode connectivity = readJson(connection.getInvocationConnectivityParameters());
            if (connectivity != null) {
                node.set("InvocationConnectivityParameters", connectivity);
            }
        }
        return node;
    }

    /**
     * Strips secret values from stored connection auth parameters, matching what
     * AWS DescribeConnection returns: credential fields are removed and invocation
     * http parameter values flagged as secret are masked.
     */
    private JsonNode sanitizeAuthParameters(String authParametersJson) {
        JsonNode parsed = readJson(authParametersJson);
        if (!(parsed instanceof ObjectNode authParameters)) {
            return parsed;
        }
        if (authParameters.path("ApiKeyAuthParameters") instanceof ObjectNode apiKey) {
            apiKey.remove("ApiKeyValue");
        }
        if (authParameters.path("BasicAuthParameters") instanceof ObjectNode basic) {
            basic.remove("Password");
        }
        if (authParameters.path("OAuthParameters") instanceof ObjectNode oauth) {
            if (oauth.path("ClientParameters") instanceof ObjectNode client) {
                client.remove("ClientSecret");
            }
            maskSecretHttpParameters(oauth.path("OAuthHttpParameters"));
        }
        maskSecretHttpParameters(authParameters.path("InvocationHttpParameters"));
        return authParameters;
    }

    private void maskSecretHttpParameters(JsonNode httpParameters) {
        if (!httpParameters.isObject()) {
            return;
        }
        for (String field : List.of("BodyParameters", "HeaderParameters", "QueryStringParameters")) {
            for (JsonNode parameter : httpParameters.path(field)) {
                // IsValueSecret is optional; an omitted flag means "treat as secret" on AWS.
                if (parameter instanceof ObjectNode param && JsonNodes.asBoolean(param.path("IsValueSecret"), true)) {
                    param.put("Value", "*");
                }
            }
        }
    }

    private JsonNode readJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            LOG.warnv("Failed to parse stored connection parameters: {0}", e.getMessage());
            return null;
        }
    }

    private ObjectNode buildReplayNode(Replay replay, boolean full) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ReplayName", replay.getReplayName());
        node.put("EventSourceArn", replay.getEventSourceArn());
        node.put("State", replay.getState().name());
        if (replay.getEventStartTime() != null) {
            node.put("EventStartTime", replay.getEventStartTime().getEpochSecond());
        }
        if (replay.getEventEndTime() != null) {
            node.put("EventEndTime", replay.getEventEndTime().getEpochSecond());
        }
        if (replay.getEventLastReplayedTime() != null) {
            node.put("EventLastReplayedTime", replay.getEventLastReplayedTime().getEpochSecond());
        }
        if (replay.getReplayStartTime() != null) {
            node.put("ReplayStartTime", replay.getReplayStartTime().getEpochSecond());
        }
        if (replay.getReplayEndTime() != null) {
            node.put("ReplayEndTime", replay.getReplayEndTime().getEpochSecond());
        }
        if (full) {
            node.put("ReplayArn", replay.getReplayArn());
            if (replay.getDescription() != null) {
                node.put("Description", replay.getDescription());
            }
            if (replay.getStateReason() != null) {
                node.put("StateReason", replay.getStateReason());
            }
            if (replay.getDestinationArn() != null) {
                ObjectNode dest = node.putObject("Destination");
                dest.put("Arn", replay.getDestinationArn());
            }
        }
        return node;
    }

    private ArchiveState parseArchiveState(String state) {
        if (state == null || state.isBlank()) return null;
        try {
            return ArchiveState.valueOf(state);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private ConnectionState parseConnectionState(String state) {
        if (state == null || state.isBlank()) {
            return null;
        }
        try {
            return ConnectionState.valueOf(state);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String objectAsJson(JsonNode node) {
        return (node.isObject() && !node.isEmpty()) ? node.toString() : null;
    }

    private ReplayState parseReplayState(String state) {
        if (state == null || state.isBlank()) return null;
        try {
            return ReplayState.valueOf(state);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private Instant parseTimestamp(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (node.isNumber()) {
            return Instant.ofEpochSecond(JsonNodes.asLong(node, 0L));
        }
        try {
            return Instant.parse(JsonNodes.asText(node));
        } catch (Exception e) {
            return null;
        }
    }
}
