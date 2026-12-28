package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.TagDispatcher;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.Totp;
import io.floci.aws.core.common.V1Tags;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.batch.BatchTagHandler;
import io.floci.aws.services.cloudfront.CloudFrontController;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.Invalidation;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsJsonHandler;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service.PutEventsResult;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.fis.FisService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaPayloads;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.scheduler.model.AwsVpcConfiguration;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.EventBridgeParameters;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.EventBridgePutRawEventsParameters;
import io.floci.aws.services.scheduler.model.KinesisParameters;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sns.SnsJsonHandler;
import io.floci.aws.services.sns.SnsMessageAttributes;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Delivers an EventBridge Scheduler target invocation to the underlying service.
 * Supports templated SQS, Lambda, SNS, Step Functions, Kinesis, Firehose and EventBridge (classic and V2) targets, plus
 * universal targets ({@code arn:aws:scheduler:::aws-sdk:<service>:<action>}). Code of its own delivers
 * {@code sns:publish}, {@code sqs:sendMessage}, {@code lambda:invoke}, {@code sfn:startExecution},
 * {@code cloudwatch:putMetricData}, {@code sns:tagResource}, {@code batch:tagResource},
 * {@code fis:tagResource}, {@code fis:startExperiment}, {@code cloudfront:createInvalidation},
 * {@code redshiftdata:executeStatement} and {@code redshiftdata:batchExecuteStatement}. Any other action
 * of a service that speaks an AWS JSON protocol, REST JSON or Query, or of EC2, goes to Floci's own endpoint as
 * that service's request.
 * Mirrors the subset handled by
 * {@code EventBridgeInvoker} but using Scheduler's {@link Target} model (raw
 * {@code input} string, no JSONPath/template). Every target is called as the schedule's execution role: Scheduler
 * must be able to assume it, and the role must be allowed the target's call, as the same request made directly
 * would be ({@link SchedulerExecutionRole}), the operation a templated target calls read from the Scheduler guide.
 */
@ApplicationScoped
public class ScheduleInvoker {

    private static final Logger LOG = Logger.getLogger(ScheduleInvoker.class);

    private static final String CONTEXT_PREFIX = "<aws.scheduler.";
    static final String CONTEXT_SCHEDULE_ARN = "<aws.scheduler.schedule-arn>";
    static final String CONTEXT_SCHEDULED_TIME = "<aws.scheduler.scheduled-time>";
    static final String CONTEXT_EXECUTION_ID = "<aws.scheduler.execution-id>";
    static final String CONTEXT_ATTEMPT_NUMBER = "<aws.scheduler.attempt-number>";

    private static final String UNIVERSAL_TARGET = "aws-sdk";
    private static final String EVENTS_V2 = "eventsv2";
    private static final String ECS_STARTED_BY_PREFIX = "chronos-schedule/";
    private static final int ECS_STARTED_BY_MAX_LENGTH = 36;
    // Tag keys are the caller's own, not member names.
    private static final ApiShapeConverter.Rules SDK_MEMBERS =
            new ApiShapeConverter.Rules(Map.of(), Set.of("Tags"), Set.of(), false);

    private final SqsService sqsService;
    private final SqsJsonHandler sqsJson;
    private final LambdaService lambdaService;
    private final SnsService snsService;
    private final EventBridgeService eventBridgeService;
    private final EventBridgeV2Service eventBridgeV2Service;
    private final EcsService ecsService;
    private final EcsJsonHandler ecsJson;
    private final StepFunctionsService stepFunctionsService;
    private final KinesisService kinesisService;
    private final FirehoseService firehoseService;
    private final RedshiftDataService redshiftDataService;
    private final CloudWatchMetricsJsonHandler cloudWatchJson;
    private final SnsJsonHandler snsJson;
    private final BatchTagHandler batchTags;
    private final FisService fisService;
    private final CloudFrontService cloudFrontService;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final RegionResolver regionResolver;
    private final ServiceRegistry serviceRegistry;
    private final SchedulerExecutionRole executionRole;
    private final SdkActionCaller sdkActions;

    @Inject
    public ScheduleInvoker(SqsService sqsService,
                           SqsJsonHandler sqsJson,
                           LambdaService lambdaService,
                           SnsService snsService,
                           EventBridgeService eventBridgeService,
                           EventBridgeV2Service eventBridgeV2Service,
                           EcsService ecsService,
                           EcsJsonHandler ecsJson,
                           StepFunctionsService stepFunctionsService,
                           KinesisService kinesisService,
                           FirehoseService firehoseService,
                           RedshiftDataService redshiftDataService,
                           CloudWatchMetricsJsonHandler cloudWatchJson,
                           SnsJsonHandler snsJson,
                           @V1Tags BatchTagHandler batchTags,
                           FisService fisService,
                           CloudFrontService cloudFrontService,
                           ObjectMapper objectMapper,
                           EmulatorConfig config,
                           RegionResolver regionResolver,
                           ServiceRegistry serviceRegistry,
                           SchedulerExecutionRole executionRole,
                           SdkActionCaller sdkActions) {
        this.sqsService = sqsService;
        this.sqsJson = sqsJson;
        this.lambdaService = lambdaService;
        this.snsService = snsService;
        this.eventBridgeService = eventBridgeService;
        this.eventBridgeV2Service = eventBridgeV2Service;
        this.ecsService = ecsService;
        this.ecsJson = ecsJson;
        this.stepFunctionsService = stepFunctionsService;
        this.kinesisService = kinesisService;
        this.firehoseService = firehoseService;
        this.redshiftDataService = redshiftDataService;
        this.cloudWatchJson = cloudWatchJson;
        this.snsJson = snsJson;
        this.batchTags = batchTags;
        this.fisService = fisService;
        this.cloudFrontService = cloudFrontService;
        this.objectMapper = objectMapper;
        this.baseUrl = config.baseUrl();
        this.regionResolver = regionResolver;
        this.serviceRegistry = serviceRegistry;
        this.executionRole = executionRole;
        this.sdkActions = sdkActions;
    }

    /**
     * Delivers the first attempt of one occurrence of {@code schedule}, under a fresh execution id.
     * See {@link #invoke(Schedule, Instant, String, int)}.
     */
    public String invoke(Schedule schedule, Instant scheduledAt) {
        return invoke(schedule, scheduledAt, newExecutionId(), 1);
    }

    /**
     * Delivers one attempt of the occurrence of {@code stored} scheduled at {@code scheduledAt}
     * to its target and returns the JSON request that was sent (see {@link #materializeRequest}).
     * {@code executionId} and the 1-based {@code attemptNumber} fill the context attributes of
     * the target's {@code Input} and parameters.
     */
    public String invoke(Schedule stored, Instant scheduledAt, String executionId, int attemptNumber) {
        if (stored.getTarget() == null || stored.getTarget().getArn() == null) {
            return "{}";
        }
        Schedule schedule = withContext(stored, scheduledAt, executionId, attemptNumber);
        Target target = schedule.getTarget();
        String arn = target.getArn();
        String region = regionResolver.regionOf(schedule.getArn());
        String input = target.getInput();
        if (isUniversalTarget(arn)) {
            if (assumesRole(schedule)) {
                invokeUniversalTarget(schedule, AwsArnUtils.parse(arn).resourceAfterType(), input, region);
            }
            return universalTargetRequest(input);
        }

        TargetKind kind = TargetKind.of(target);
        String payload = templatedPayload(kind, schedule, input, scheduledAt, executionId);
        String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
        // ECS checks its own RunTask request, in the ECS API's form; an unsupported target is refused below.
        if (kind != TargetKind.UNSUPPORTED && kind != TargetKind.ECS_RUN_TASK) {
            if (!assumesRole(schedule)) {
                return templatedTargetRequest(schedule, kind, payload, executionId);
            }
            requireTemplated(schedule, kind, checkedRequest(schedule, kind, payload, executionId), targetRegion);
        }
        switch (kind) {
            case SQS -> {
                String queueUrl = AwsArnUtils.arnToQueueUrl(arn, baseUrl);
                String messageGroupId = target.getSqsParameters() != null
                        ? target.getSqsParameters().getMessageGroupId() : null;
                sqsService.sendMessage(queueUrl, payload, null, messageGroupId, null, targetRegion);
                LOG.debugv("Scheduler delivered to SQS: {0}", arn);
            }
            case LAMBDA -> {
                lambdaService.invokeArn(arn, payload.getBytes(), InvocationType.Event);
                LOG.debugv("Scheduler delivered to Lambda: {0}", arn);
            }
            case SNS -> {
                snsService.publish(arn, null, payload, "Scheduler", targetRegion);
                LOG.debugv("Scheduler delivered to SNS: {0}", arn);
            }
            case ECS_RUN_TASK -> {
                deliverToEcsRunTask(schedule, payload, targetRegion);
                LOG.debugv("Scheduler delivered to ECS RunTask: {0}", arn);
            }
            case STEP_FUNCTIONS -> {
                String targetAccount = AwsArnUtils.parse(arn).accountId();
                RequestScopes.runAs(targetAccount,
                        () -> stepFunctionsService.startExecution(arn, executionId, payload, targetRegion));
                LOG.debugv("Scheduler started Step Functions execution: {0}", arn);
            }
            case EVENT_BRIDGE -> {
                deliverToEventBridge(target, payload, targetRegion);
                LOG.debugv("Scheduler delivered to EventBridge: {0}", arn);
            }
            case EVENT_BRIDGE_V2, EVENT_BRIDGE_V2_RAW -> {
                deliverToEventBridgeV2(schedule, kind, payload, executionId, targetRegion);
                LOG.debugv("Scheduler delivered to EventBridge V2: {0}", arn);
            }
            case KINESIS -> {
                requireEnabled("kinesis");
                String partitionKey = partitionKey(target, executionId);
                String violation = SmithyValidationErrors.lengthOutOfRange("partitionKey", partitionKey, 1, 256);
                if (violation != null) {
                    throw SmithyValidationErrors.validationException(violation);
                }
                AwsArnUtils.Arn stream = AwsArnUtils.parse(arn);
                kinesisService.putRecordForAccount(stream.accountId(), stream.resourceAfterType(),
                        payload.getBytes(StandardCharsets.UTF_8), partitionKey, targetRegion);
                LOG.debugv("Scheduler delivered to Kinesis: {0}", arn);
            }
            case FIREHOSE -> {
                requireEnabled("firehose");
                firehoseService.putRecord(schedule.getAccountId(), targetRegion, deliveryStreamName(arn),
                        new Record(payload.getBytes(StandardCharsets.UTF_8)));
                LOG.debugv("Scheduler delivered to Firehose: {0}", arn);
            }
            case UNSUPPORTED ->
                    throw new UnsupportedOperationException("Scheduler: unsupported target ARN type: " + arn);
        }
        return templatedTargetRequest(schedule, kind, payload, executionId);
    }

    /**
     * Returns the JSON request sent to the target service, for invocation diagnostics and DLQs.
     * Templated targets use the members of the target service's SDK request (SQS SendMessage, Lambda
     * Invoke, SNS Publish, ECS RunTask, Step Functions StartExecution, EventBridge PutEvents and
     * PutRawEvents, Kinesis and Firehose PutRecord) in alphabetical order, as AWS writes them to a dead-letter queue.
     */
    public String materializeRequest(Schedule schedule, Instant scheduledAt) {
        return materializeRequest(schedule, scheduledAt, newExecutionId(), 1);
    }

    /** The request {@link #invoke(Schedule, Instant, String, int)} sends for the same attempt. */
    public String materializeRequest(Schedule stored, Instant scheduledAt, String executionId,
                                     int attemptNumber) {
        if (stored.getTarget() == null || stored.getTarget().getArn() == null) {
            return "{}";
        }
        Schedule schedule = withContext(stored, scheduledAt, executionId, attemptNumber);
        Target target = schedule.getTarget();
        String input = target.getInput();
        if (isUniversalTarget(target.getArn())) {
            return universalTargetRequest(input);
        }
        TargetKind kind = TargetKind.of(target);
        return templatedTargetRequest(schedule, kind,
                templatedPayload(kind, schedule, input, scheduledAt, executionId), executionId);
    }

    static String formatScheduledTime(Instant scheduledAt) {
        return scheduledAt.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** A Scheduler execution id, which AWS gives as a UUID. */
    public static String newExecutionId() {
        return UUID.randomUUID().toString();
    }

    /**
     * {@code schedule} with the Scheduler context attributes replaced in its target's {@code Input} and parameters, for
     * the attempt {@code attemptNumber}, from 1, of the occurrence scheduled at {@code scheduledAt}. The target's own
     * ARNs stay as stored.
     */
    private Schedule withContext(Schedule schedule, Instant scheduledAt, String executionId, int attemptNumber) {
        try {
            String json = objectMapper.writeValueAsString(schedule);
            if (!json.contains(CONTEXT_PREFIX)) {
                return schedule;
            }
            Schedule replaced = objectMapper.readValue(json
                    .replace(CONTEXT_SCHEDULE_ARN, schedule.getArn() == null ? "" : schedule.getArn())
                    .replace(CONTEXT_SCHEDULED_TIME, scheduledAt == null ? "" : formatScheduledTime(scheduledAt))
                    .replace(CONTEXT_EXECUTION_ID, executionId == null ? "" : executionId)
                    .replace(CONTEXT_ATTEMPT_NUMBER, String.valueOf(attemptNumber)), Schedule.class);
            replaced.getTarget().setArn(schedule.getTarget().getArn());
            replaced.getTarget().setRoleArn(schedule.getTarget().getRoleArn());
            return replaced;
        } catch (JacksonException e) {
            throw new IllegalStateException("Schedule " + schedule.getArn() + " does not read back from its JSON", e);
        }
    }

    /**
     * The templated target types Floci delivers to, in the order their ARNs are recognised, each with the parameters
     * member of the schedule's Target its delivery reads where its ARN's namespace has several templated targets, which
     * the Scheduler guide lists under each ({@link UniversalTargetServices#templatedAction(String, String)}).
     */
    private enum TargetKind {
        SQS, LAMBDA, SNS, ECS_RUN_TASK, STEP_FUNCTIONS, EVENT_BRIDGE(EventBridgeParameters.class),
        EVENT_BRIDGE_V2(EventBridgePutEventsV2Parameters.class),
        EVENT_BRIDGE_V2_RAW(EventBridgePutRawEventsParameters.class), KINESIS, FIREHOSE, UNSUPPORTED;

        private final Class<?> parameters;

        TargetKind() {
            this(null);
        }

        TargetKind(Class<?> parameters) {
            this.parameters = parameters;
        }

        static TargetKind of(Target target) {
            String arn = target.getArn();
            if (AwsArnUtils.isArnFor(arn, "sqs")) {
                return SQS;
            }
            if (AwsArnUtils.isArnFor(arn, "lambda")) {
                return LAMBDA;
            }
            if (AwsArnUtils.isArnFor(arn, "sns")) {
                return SNS;
            }
            if (AwsArnUtils.isArnFor(arn, "ecs") && target.getEcsParameters() != null) {
                return ECS_RUN_TASK;
            }
            if (isStateMachineArn(arn)) {
                return STEP_FUNCTIONS;
            }
            if (isEventBridgePutEventsArn(arn)) {
                return EVENT_BRIDGE;
            }
            if (isEventBridgeV2BusArn(arn) && target.getEventBridgePutEventsV2Parameters() != null) {
                return EVENT_BRIDGE_V2;
            }
            if (isEventBridgeV2BusArn(arn) && target.getEventBridgePutRawEventsParameters() != null) {
                return EVENT_BRIDGE_V2_RAW;
            }
            if (AwsArnUtils.isArnFor(arn, "kinesis", "stream")) {
                return KINESIS;
            }
            if (AwsArnUtils.isArnFor(arn, "firehose", "deliverystream")) {
                return FIREHOSE;
            }
            return UNSUPPORTED;
        }
    }

    /**
     * Universal targets (arn:aws:scheduler:::aws-sdk:&lt;service&gt;:&lt;action&gt;) carry the real
     * resource identifiers inside Input, not in the target ARN, whose service is always scheduler.
     */
    private static boolean isUniversalTarget(String arn) {
        return AwsArnUtils.isArnFor(arn, "scheduler", UNIVERSAL_TARGET);
    }

    private String universalTargetRequest(String input) {
        return validJsonOrString(input != null ? input : "{}");
    }

    private String templatedTargetRequest(Schedule schedule, TargetKind kind, String payload, String executionId) {
        Target target = schedule.getTarget();
        String arn = target.getArn();
        Map<String, Object> request = new TreeMap<>();
        switch (kind) {
            case SQS -> {
                request.put("MessageBody", payload);
                request.put("QueueUrl", AwsArnUtils.arnToQueueUrl(arn, baseUrl));
                if (target.getSqsParameters() != null
                        && target.getSqsParameters().getMessageGroupId() != null) {
                    request.put("MessageGroupId", target.getSqsParameters().getMessageGroupId());
                }
            }
            case LAMBDA -> {
                request.put("FunctionName", arn);
                request.put("InvocationType", InvocationType.Event.name());
                request.put("Payload", payload);
            }
            case SNS -> {
                request.put("Message", payload);
                request.put("TopicArn", arn);
            }
            case ECS_RUN_TASK -> request.putAll(sdkObject(ecsRunTaskRequest(schedule, payload)));
            case STEP_FUNCTIONS -> {
                request.put("Input", payload);
                request.put("Name", executionId);
                request.put("StateMachineArn", arn);
            }
            case EVENT_BRIDGE -> request.put("Entries", List.of(eventBridgeEntry(target, payload)));
            case EVENT_BRIDGE_V2 -> {
                EventBridgePutEventsV2Parameters parameters = target.getEventBridgePutEventsV2Parameters();
                Map<String, Object> entry = new TreeMap<>();
                entry.put("Detail", payload);
                entry.put("DetailType", parameters.detailType());
                entry.put("Source", parameters.source());
                entry.put("SystemMetadata", eventIds(schedule, executionId));
                request.put("Entries", List.of(entry));
                request.put("EventBusArn", arn);
            }
            case EVENT_BRIDGE_V2_RAW -> {
                Map<String, Object> systemMetadata = eventIds(schedule, executionId);
                systemMetadata.put("ContentType", MediaType.APPLICATION_JSON);
                Map<String, Object> entry = new TreeMap<>();
                entry.put("Data", payload);
                Map<String, String> metadata = new TreeMap<>(target.getEventBridgePutRawEventsParameters().metadata());
                metadata.values().removeIf(Objects::isNull);
                entry.put("Metadata", metadata);
                entry.put("SystemMetadata", systemMetadata);
                request.put("Entries", List.of(entry));
                request.put("EventBusArn", arn);
            }
            case KINESIS -> {
                request.put("Data", payload);
                request.put("PartitionKey", partitionKey(target, executionId));
                request.put("StreamARN", arn);
            }
            case FIREHOSE -> {
                request.put("DeliveryStreamName", deliveryStreamName(arn));
                request.put("Record", Map.of("Data", payload));
            }
            case UNSUPPORTED -> {
                return validJsonOrString(payload);
            }
        }
        return writeJson(request);
    }

    /** The target's partition key, or the execution id for a target without {@code KinesisParameters}. */
    private static String partitionKey(Target target, String executionId) {
        KinesisParameters kinesis = target.getKinesisParameters();
        return kinesis == null ? executionId : kinesis.getPartitionKey();
    }

    private static String deliveryStreamName(String arn) {
        return AwsArnUtils.parse(arn).resourceAfterType();
    }

    /** The RunTask request an ECS target sends, in the ECS API's camelCase form. */
    private ObjectNode ecsRunTaskRequest(Schedule schedule, String input) {
        Target target = schedule.getTarget();
        EcsParameters ecs = target.getEcsParameters();
        ObjectNode request = objectMapper.createObjectNode();
        request.put("cluster", target.getArn());
        request.put("taskDefinition", ecs.getTaskDefinitionArn());
        request.put("count", ecs.getTaskCount() != null ? ecs.getTaskCount() : 1);
        putIfPresent(request, "launchType", ecs.getLaunchType());
        putIfPresent(request, "group", ecs.getGroup());
        request.put("startedBy", ecsStartedBy(schedule));
        JsonNode overrides = ecsOverrides(input);
        if (overrides != null) {
            request.set("overrides", overrides);
        }
        if (ecs.getNetworkConfiguration() != null && ecs.getNetworkConfiguration().getAwsvpcConfiguration() != null) {
            AwsVpcConfiguration vpc = ecs.getNetworkConfiguration().getAwsvpcConfiguration();
            ObjectNode awsvpc = request.putObject("networkConfiguration").putObject("awsvpcConfiguration");
            putIfPresent(awsvpc, "subnets", vpc.getSubnets());
            putIfPresent(awsvpc, "securityGroups", vpc.getSecurityGroups());
            putIfPresent(awsvpc, "assignPublicIp", vpc.getAssignPublicIp());
        }
        return request;
    }

    private void putIfPresent(ObjectNode node, String key, Object value) {
        if (value != null && !(value instanceof Collection<?> values && values.isEmpty())) {
            node.set(key, objectMapper.valueToTree(value));
        }
    }

    private static String ecsStartedBy(Schedule schedule) {
        String startedBy = ECS_STARTED_BY_PREFIX + schedule.getName();
        return startedBy.length() > ECS_STARTED_BY_MAX_LENGTH
                ? startedBy.substring(0, ECS_STARTED_BY_MAX_LENGTH) : startedBy;
    }

    /** The target's {@code Input} as the RunTask {@code overrides}, in the ECS API's camelCase form. */
    private JsonNode ecsOverrides(String input) {
        if (input == null) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(input);
            return node.isObject() ? node : null;
        } catch (JacksonException e) {
            LOG.debugv("Scheduler: ECS target input is not a TaskOverride: {0}", e.getMessage());
            return null;
        }
    }

    /** ECS API members as an SDK request names them: capitalized, in alphabetical order at every level. */
    private static Object sdkMembers(JsonNode node) {
        if (node.isObject()) {
            return sdkObject(node);
        }
        if (node.isArray()) {
            List<Object> items = new ArrayList<>();
            for (JsonNode item : node) {
                items.add(sdkMembers(item));
            }
            return items;
        }
        return node;
    }

    private static Map<String, Object> sdkObject(JsonNode node) {
        Map<String, Object> members = new TreeMap<>();
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            if (!member.getValue().isNull()) {
                members.put(sdkMemberName(member.getKey()), sdkMembers(member.getValue()));
            }
        }
        return members;
    }

    private static String sdkMemberName(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /**
     * The payload a templated target receives: the target's {@code Input}, or Scheduler's default
     * notification when no {@code Input} was configured (API reference, {@code Target.Input}). Without
     * an {@code Input} an event bus gets the detail "{}" and an ECS task no overrides instead.
     */
    private String templatedPayload(TargetKind kind, Schedule schedule, String input, Instant scheduledAt,
                                    String executionId) {
        if (input != null) {
            return input;
        }
        return switch (kind) {
            case EVENT_BRIDGE, EVENT_BRIDGE_V2 -> "{}";
            case ECS_RUN_TASK -> null;
            default -> defaultScheduledEvent(schedule, scheduledAt, executionId);
        };
    }

    /**
     * Scheduler's default notification: an EventBridge-style {@code Scheduled Event} whose
     * {@code resources} names the schedule and whose {@code detail} is the string "{}". The
     * event's id is the execution id.
     */
    private String defaultScheduledEvent(Schedule schedule, Instant scheduledAt, String executionId) {
        AwsArnUtils.Arn scheduleArn = AwsArnUtils.parse(schedule.getArn());
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("version", "0");
        event.put("id", executionId);
        event.put("detail-type", "Scheduled Event");
        event.put("source", "aws.scheduler");
        event.put("account", scheduleArn.accountId());
        event.put("time", formatScheduledTime(scheduledAt));
        event.put("region", scheduleArn.region());
        event.put("resources", List.of(schedule.getArn()));
        event.put("detail", "{}");
        return writeJson(event);
    }

    private String validJsonOrString(String payload) {
        try {
            objectMapper.readTree(payload);
            return payload;
        } catch (Exception e) {
            return writeJson(Map.of("Input", payload));
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    private void deliverToEcsRunTask(Schedule schedule, String input, String region) {
        Target target = schedule.getTarget();
        EcsParameters ecs = target.getEcsParameters();
        ObjectNode apiRequest = ecsRunTaskRequest(schedule, input);
        if (!assumesRole(schedule)) {
            return;
        }
        requireAllowed(schedule, UniversalTargetServices.templatedAction(AwsArnUtils.parse(target.getArn()).service()),
                apiRequest, region);
        RunTaskRequest request = EcsService.runTaskRequest(
                target.getArn(),
                ecs.getTaskDefinitionArn(),
                ecs.getTaskCount() != null ? ecs.getTaskCount() : 1,
                parseLaunchType(ecs.getLaunchType()),
                ecs.getGroup(),
                ecsStartedBy(schedule),
                null,
                ecsNetworkConfiguration(ecs.getNetworkConfiguration()));
        JsonNode overrides = apiRequest.get("overrides");
        if (overrides != null) {
            request.setOverrides(ecsJson.parseTaskOverride(overrides));
        }
        RequestScopes.runAs(schedule.getAccountId(), region, () -> ecsService.runTask(request, region));
    }

    private boolean assumesRole(Schedule schedule) {
        Optional<String> untrusted = executionRole.assumeRefusal(schedule);
        // AWS sends the dead-letter message as the same role, so nothing reaches the queue either.
        untrusted.ifPresent(reason -> LOG.warnv("Schedule {0} reached no target: {1}", schedule.getArn(), reason));
        return untrusted.isEmpty();
    }

    private void requireAllowed(Schedule schedule, String serviceAction, JsonNode request, String region) {
        requireAllowed(schedule, serviceAction, SentRequest.json(request), region);
    }

    private void requireAllowed(Schedule schedule, String serviceAction, SentRequest request, String region) {
        ServiceAction target = ServiceAction.of(serviceAction);
        String service = target.service();
        requireAllowed(schedule, service, UniversalTargetServices.operation(service, target.action()), request, region);
    }

    /** {@link #requireAllowed} for a templated target, called with the operation the Scheduler guide gives it. */
    private void requireTemplated(Schedule schedule, TargetKind kind, JsonNode request, String region) {
        String arn = schedule.getTarget().getArn();
        String namespace = AwsArnUtils.parse(arn).service();
        SentRequest sent = SentRequest.json(request);
        requireAllowed(schedule, kind.parameters == null
                ? UniversalTargetServices.templatedAction(namespace)
                : UniversalTargetServices.templatedAction(namespace, kind.parameters.getSimpleName()),
                isEventBridgeV2BusArn(arn) ? sent.sentTo(EVENTS_V2) : sent, region);
    }

    private void requireAllowed(Schedule schedule, String service, String operation, SentRequest request,
                                String region) {
        Optional<String> refusal = refusal(schedule, operation, request, region);
        if (refusal.isPresent()) {
            throw UniversalTargetServices.accessDenied(service, refusal.get());
        }
    }

    private Optional<String> refusal(Schedule schedule, String operation, SentRequest request, String region) {
        // The check finds stored resources, such as a queue or a workgroup, in the account it runs as.
        return RequestScopes.callAs(schedule.getAccountId(), region,
                () -> executionRole.refusal(schedule, operation, request, region));
    }

    /**
     * Why Scheduler may not send a dead-letter message, {@code body}, to the queue at {@code queueUrl} in
     * {@code region}, or nothing when it may. AWS sends it as the schedule's execution role, as it delivers the
     * target: Scheduler must be able to assume the role, and the role must be allowed the SendMessage request as
     * the same request made directly would be, which a queue of another account allows only through its queue policy.
     */
    public Optional<String> deadLetterRefusal(Schedule schedule, String queueUrl, String body, String region) {
        Optional<String> untrusted = executionRole.assumeRefusal(schedule);
        if (untrusted.isPresent()) {
            return untrusted;
        }
        ObjectNode request = objectMapper.createObjectNode().put("QueueUrl", queueUrl).put("MessageBody", body);
        return refusal(schedule, UniversalTargetServices.deadLetterOperation(), SentRequest.json(request), region);
    }

    /**
     * The templated target's call as its API names the members, which is how the request it is authorized as is
     * read: the SDK request Scheduler sends, in the API's own members where they differ (Step Functions'
     * camelCase), as a universal target's is.
     */
    private JsonNode checkedRequest(Schedule schedule, TargetKind kind, String payload, String executionId) {
        JsonNode sent;
        try {
            sent = objectMapper.readTree(templatedTargetRequest(schedule, kind, payload, executionId));
        } catch (JacksonException e) {
            throw new IllegalStateException("Scheduler built a target request that is not JSON", e);
        }
        return kind == TargetKind.STEP_FUNCTIONS ? ApiShapeConverter.convert(sent, SDK_MEMBERS) : sent;
    }

    private record ServiceAction(String service, String action) {

        static ServiceAction of(String serviceAction) {
            int colon = serviceAction.indexOf(':');
            return new ServiceAction(serviceAction.substring(0, colon), serviceAction.substring(colon + 1));
        }
    }

    private static LaunchType parseLaunchType(String launchType) {
        if (launchType == null || launchType.isBlank()) {
            return null;
        }
        try {
            return LaunchType.valueOf(launchType);
        } catch (IllegalArgumentException e) {
            LOG.warnv("Scheduler: unsupported ECS LaunchType: {0}", launchType);
            return null;
        }
    }

    // two NetworkConfiguration types: the ECS model's is imported, the scheduler model's is qualified.
    private static NetworkConfiguration ecsNetworkConfiguration(
            io.floci.aws.services.scheduler.model.NetworkConfiguration source) {
        if (source == null || source.getAwsvpcConfiguration() == null) {
            return null;
        }
        AwsVpcConfiguration sourceVpc = source.getAwsvpcConfiguration();
        // The ECS model's AwsVpcConfiguration clashes with the scheduler model's, which is imported.
        io.floci.aws.services.ecs.model.AwsVpcConfiguration targetVpc =
                new io.floci.aws.services.ecs.model.AwsVpcConfiguration();
        targetVpc.setSubnets(sourceVpc.getSubnets());
        targetVpc.setSecurityGroups(sourceVpc.getSecurityGroups());
        targetVpc.setAssignPublicIp(sourceVpc.getAssignPublicIp());

        NetworkConfiguration target = new NetworkConfiguration();
        target.setAwsvpcConfiguration(targetVpc);
        return target;
    }

    /**
     * Dispatches an EventBridge Scheduler universal target ({@code aws-sdk:<service>:<action>}),
     * reading the call parameters from the target's {@code Input} payload. The actions listed on the
     * class have code of their own. The schedule's account scopes each of them but {@code sns:publish},
     * as storage is account-aware and the dispatcher thread carries no request account, and each is first
     * checked against the schedule's execution role. Any other action of a service that speaks an AWS JSON
     * protocol, REST JSON or Query, or of EC2, is sent to Floci's own endpoint, signed by a session of the
     * execution role, so the endpoint checks it. An action of a service with another protocol fails as unsupported.
     */
    private void invokeUniversalTarget(Schedule schedule, String serviceAction, String input, String region) {
        String scheduleAccountId = schedule.getAccountId();
        String principal = schedule.getTarget().getRoleArn();
        JsonNode params;
        try {
            params = objectMapper.readTree(input == null || input.isBlank() ? "{}" : input);
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValue",
                    "Universal target Input is not valid JSON", 400);
        }
        switch (serviceAction) {
            case "sns:publish" -> {
                String topicArn = text(params, "TopicArn");
                String targetArn = text(params, "TargetArn");
                String snsRegion = AwsArnUtils.regionOrDefault(topicArn != null ? topicArn : targetArn, region);
                requireAllowed(schedule, serviceAction, params, snsRegion);
                String message = text(params, "Message");
                String subject = text(params, "Subject");
                String messageGroupId = text(params, "MessageGroupId");
                String messageDeduplicationId = text(params, "MessageDeduplicationId");
                Map<String, MessageAttributeValue> messageAttributes = SnsMessageAttributes.parse(params.path("MessageAttributes"));
                snsService.publish(topicArn, targetArn, null, message, subject, messageAttributes,
                        messageGroupId, messageDeduplicationId, snsRegion);
                LOG.debugv("Scheduler delivered to SNS (universal target): {0}", topicArn);
            }
            case "sqs:sendMessage" -> {
                String queueUrl = text(params, "QueueUrl");
                ObjectNode request = params instanceof ObjectNode object
                        ? object.deepCopy() : objectMapper.createObjectNode();
                binaryValuesAsText(request.get("MessageAttributes"));
                binaryValuesAsText(request.get("MessageSystemAttributes"));
                requireAllowed(schedule, serviceAction, request, region);
                sendThroughSqsJson(request, region, scheduleAccountId);
                LOG.debugv("Scheduler delivered to SQS (universal target): {0}", queueUrl);
            }
            case "lambda:invoke" -> {
                requireEnabled("lambda");
                requireAllowed(schedule, serviceAction, params, region);
                String functionName = text(params, "FunctionName");
                String qualifier = text(params, "Qualifier");
                String payload = text(params, "Payload");
                byte[] payloadBytes = payload == null ? new byte[0] : payload.getBytes(StandardCharsets.UTF_8);
                LambdaPayloads.requireJson(payloadBytes);
                RequestScopes.callAs(scheduleAccountId, region, () -> lambdaService.invoke(
                        region, functionName, qualifier, payloadBytes, InvocationType.Event));
                LOG.debugv("Scheduler invoked Lambda (universal target): {0}", functionName);
            }
            case "sfn:startExecution" -> {
                requireEnabled("states");
                requireAllowed(schedule, serviceAction, ApiShapeConverter.convert(params, SDK_MEMBERS),
                        region);
                String stateMachineArn = text(params, "StateMachineArn");
                String name = text(params, "Name");
                String executionInput = text(params, "Input");
                RequestScopes.callAs(scheduleAccountId, region, () -> stepFunctionsService.startExecution(
                        stateMachineArn, name, executionInput, region));
                LOG.debugv("Scheduler started Step Functions execution (universal target): {0}", stateMachineArn);
            }
            case "cloudwatch:putMetricData" -> {
                requireEnabled("monitoring");
                requireAllowed(schedule, serviceAction, params, region);
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> cloudWatchJson.handle("PutMetricData", params, region));
                LOG.debugv("Scheduler put CloudWatch metric data (universal target): {0}", text(params, "Namespace"));
            }
            case "sns:tagResource" -> {
                requireEnabled("sns");
                requireAllowed(schedule, serviceAction, params, region);
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> snsJson.handle("TagResource", params, region));
                LOG.debugv("Scheduler tagged an SNS resource (universal target): {0}", text(params, "ResourceArn"));
            }
            case "batch:tagResource" -> {
                requireEnabled("batch");
                requireAllowed(schedule, serviceAction, ApiShapeConverter.convert(params, SDK_MEMBERS), region);
                tagThroughHandler(batchTags, params, region, scheduleAccountId);
                LOG.debugv("Scheduler tagged a Batch resource (universal target): {0}", text(params, "ResourceArn"));
            }
            case "fis:tagResource" -> {
                requireEnabled("fis");
                requireAllowed(schedule, serviceAction, ApiShapeConverter.convert(params, SDK_MEMBERS), region);
                tagThroughHandler(fisService, params, region, scheduleAccountId);
                LOG.debugv("Scheduler tagged a FIS resource (universal target): {0}", text(params, "ResourceArn"));
            }
            case "fis:startExperiment" -> {
                requireEnabled("fis");
                JsonNode fisRequest = ApiShapeConverter.convert(params, SDK_MEMBERS);
                // AWS SDKs fill an absent idempotency token, so Scheduler's call always carries one.
                if (fisRequest instanceof ObjectNode request && !request.hasNonNull("clientToken")) {
                    request.put("clientToken", UUID.randomUUID().toString());
                }
                requireAllowed(schedule, serviceAction, fisRequest, region);
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> fisService.startExperiment(region, fisRequest));
                LOG.debugv("Scheduler started a FIS experiment (universal target): {0}",
                        text(params, "ExperimentTemplateId"));
            }
            case "cloudfront:createInvalidation" -> {
                requireEnabled("cloudfront");
                requireAllowed(schedule, serviceAction, params, region);
                String distributionId = text(params, "DistributionId");
                Supplier<Invalidation> invalidation = CloudFrontController.readInvalidation(
                        invalidationBatchXml(params.get("InvalidationBatch")));
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> cloudFrontService.createInvalidation(distributionId, invalidation));
                LOG.debugv("Scheduler created a CloudFront invalidation (universal target): {0}", distributionId);
            }
            case "redshiftdata:executeStatement" -> {
                requireEnabled("redshift-data");
                requireAllowed(schedule, serviceAction, params, region);
                JsonNode executeParams = withoutWait(params);
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> redshiftDataService.executeStatement(executeParams, region, principal));
                LOG.debugv("Scheduler submitted to the Redshift Data API (universal target): {0}", serviceAction);
            }
            case "redshiftdata:batchExecuteStatement" -> {
                requireEnabled("redshift-data");
                requireAllowed(schedule, serviceAction, params, region);
                JsonNode batchParams = withoutWait(params);
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> redshiftDataService.batchExecuteStatement(batchParams, region, principal));
                LOG.debugv("Scheduler submitted to the Redshift Data API (universal target): {0}", serviceAction);
            }
            default -> callSdkAction(schedule, serviceAction, params, region);
        }
    }

    private void callSdkAction(Schedule schedule, String serviceAction, JsonNode params, String region) {
        ServiceAction target = ServiceAction.of(serviceAction);
        String service = target.service();
        String action = target.action();
        if (!sdkActions.supports(service, action)) {
            throw new UnsupportedOperationException(
                    "Scheduler: unsupported universal target action: " + serviceAction);
        }
        try {
            sdkActions.call(service, action, params, region, new SdkActionCaller.Caller(
                    schedule.getTarget().getRoleArn(), UUID.randomUUID().toString().replace("-", "")));
        } catch (IllegalArgumentException e) {
            LOG.debugv(e, "Scheduler could not write the request of {0}", serviceAction);
            // The status keeps the delivery from being retried, as on AWS.
            throw new AwsException(ScheduleDispatcher.DEFAULT_ERROR_CODE,
                    "Unexpected error occurred while processing the request.", 400);
        }
        LOG.debugv("Scheduler called {0} (universal target)", serviceAction);
    }

    private void tagThroughHandler(TagHandler handler, JsonNode params, String region, String accountId) {
        ObjectNode body = objectMapper.createObjectNode();
        if (params.get("Tags") != null) {
            body.set(handler.tagsBodyKey(), params.get("Tags"));
        }
        Map<String, String> tags = TagDispatcher.parseTags(handler, body);
        String resourceArn = text(params, "ResourceArn");
        RequestScopes.runAs(accountId, region, () -> handler.tagResource(region, resourceArn, tags));
    }

    private static String invalidationBatchXml(JsonNode batch) {
        if (batch == null || batch.isNull()) {
            return "";
        }
        XmlBuilder xml = new XmlBuilder().start("InvalidationBatch", AwsNamespaces.CLOUDFRONT);
        JsonNode paths = batch.get("Paths");
        if (paths != null && !paths.isNull()) {
            xml.start("Paths");
            JsonNode quantity = paths.get("Quantity");
            if (quantity != null && !quantity.isNull()) {
                xml.elem("Quantity", JsonNodes.asText(quantity));
            }
            JsonNode items = paths.get("Items");
            if (items != null && items.isArray()) {
                xml.start("Items");
                for (JsonNode item : items) {
                    xml.elem("Path", JsonNodes.asText(item));
                }
                xml.end("Items");
            }
            xml.end("Paths");
        }
        JsonNode callerReference = batch.get("CallerReference");
        if (callerReference != null && !callerReference.isNull()) {
            xml.elem("CallerReference", JsonNodes.asText(callerReference));
        }
        return xml.end("InvalidationBatch").build();
    }

    // The shared dispatcher thread must never wait for a statement to finish.
    private static JsonNode withoutWait(JsonNode params) {
        if (params instanceof ObjectNode object && object.has("WaitTimeSeconds")) {
            ObjectNode copy = object.deepCopy();
            copy.remove("WaitTimeSeconds");
            return copy;
        }
        return params;
    }

    private void requireEnabled(String service) {
        if (!serviceRegistry.isServiceEnabled(service)) {
            throw new AwsException("ServiceNotAvailableException", "Service " + service + " is not enabled.", 400);
        }
    }

    private static void binaryValuesAsText(JsonNode attributes) {
        if (attributes == null || !attributes.isObject()) {
            return;
        }
        for (JsonNode attribute : attributes.values()) {
            if (attribute instanceof ObjectNode object && object.path("BinaryValue").isString()) {
                String text = object.path("BinaryValue").asString();
                object.put("BinaryValue",
                        Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
            }
        }
    }

    private void sendThroughSqsJson(JsonNode request, String region, String accountId) {
        try {
            RequestScopes.callAsChecked(accountId, region, () -> sqsJson.handle("SendMessage", request, region));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && !value.isNull() ? JsonNodes.asText(value) : null;
    }

    static boolean isEventBridgeV2BusArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "events", "event-busv2");
    }

    private static boolean isEventBridgePutEventsArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "events", "event-bus");
    }

    private static boolean isStateMachineArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "states")) {
            return false;
        }
        String resource = AwsArnUtils.parse(arn).resource();
        String prefix = "stateMachine:";
        return resource.startsWith(prefix) && resource.indexOf(':', prefix.length()) < 0;
    }

    private void deliverToEventBridge(Target target, String payload, String region) {
        eventBridgeService.putEvents(List.of(eventBridgeEntry(target, payload)), region);
    }

    private void deliverToEventBridgeV2(Schedule schedule, TargetKind kind, String payload, String executionId,
                                        String region) {
        requireEnabled(EVENTS_V2);
        JsonNode request = checkedRequest(schedule, kind, payload, executionId);
        PutEventsResult result = RequestScopes.callAs(schedule.getAccountId(), region, () -> {
            if (kind == TargetKind.EVENT_BRIDGE_V2) {
                return eventBridgeV2Service.putEvents(request, region);
            }
            ((ObjectNode) request.path("Entries").path(0)).put("Data", payload.getBytes(StandardCharsets.UTF_8));
            return eventBridgeV2Service.putRawEvents(request, region);
        }).getFirst();
        if (result.errorCode() != null) {
            throw new AwsException(result.errorCode(), result.errorMessage(), 400);
        }
    }

    /** AWS keeps the group id over a schedule's occurrences. How it derives the id is not known. */
    private static Map<String, Object> eventIds(Schedule schedule, String executionId) {
        byte[] hash = Digests.sha256(schedule.getArn().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> ids = new TreeMap<>();
        ids.put("DeduplicationId", executionId);
        ids.put("EventGroupId", Totp.base32Encode(Arrays.copyOf(hash, 16)).toLowerCase(Locale.ROOT));
        return ids;
    }

    /** One PutEvents entry for an event-bus target, as delivered and as reported in diagnostics. */
    private Map<String, Object> eventBridgeEntry(Target target, String payload) {
        String busArn = target.getArn();

        // AWS requires DetailType and Source on the target's EventBridgeParameters for
        // event-bus targets; honor them. Keep the historical defaults as a fallback for
        // schedules created without those parameters.
        EventBridgeParameters ebp = target.getEventBridgeParameters();
        String source = ebp != null && ebp.getSource() != null && !ebp.getSource().isBlank()
                ? ebp.getSource() : "aws.scheduler";
        String detailType = ebp != null && ebp.getDetailType() != null ? ebp.getDetailType() : "Scheduled Event";

        Map<String, Object> entry = new TreeMap<>();
        entry.put("EventBusName", busArn);
        entry.put("Source", source);
        entry.put("DetailType", detailType);
        entry.put("Detail", asDetail(payload));
        return entry;
    }

    private String asDetail(String payload) {
        try {
            objectMapper.readTree(payload);
            return payload;
        } catch (Exception e) {
            try {
                return objectMapper.writeValueAsString(Map.of("payload", payload));
            } catch (Exception inner) {
                return "{}";
            }
        }
    }
}
