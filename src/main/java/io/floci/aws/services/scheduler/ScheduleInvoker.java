package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.TagDispatcher;
import io.floci.aws.core.common.TagHandler;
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
import io.floci.aws.services.fis.FisService;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.scheduler.model.AwsVpcConfiguration;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.EventBridgeParameters;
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
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Delivers an EventBridge Scheduler target invocation to the underlying service.
 * Supports templated SQS, Lambda, SNS, Step Functions, and EventBridge PutEvents targets, plus
 * universal targets ({@code arn:aws:scheduler:::aws-sdk:<service>:<action>}) for
 * {@code sns:publish}, {@code sqs:sendMessage}, {@code lambda:invoke}, {@code sfn:startExecution},
 * {@code cloudwatch:putMetricData}, {@code sns:tagResource}, {@code batch:tagResource},
 * {@code fis:tagResource}, {@code fis:startExperiment}, {@code cloudfront:createInvalidation},
 * {@code redshiftdata:executeStatement} and
 * {@code redshiftdata:batchExecuteStatement}. Mirrors the subset handled by
 * {@code EventBridgeInvoker} but using Scheduler's {@link Target} model (raw
 * {@code input} string, no JSONPath/template). Every target is called as the schedule's execution role: Scheduler
 * must be able to assume it, and the role must be allowed the target's call, as the same request made directly
 * would be ({@link SchedulerExecutionRole}).
 */
@ApplicationScoped
public class ScheduleInvoker {

    private static final Logger LOG = Logger.getLogger(ScheduleInvoker.class);

    static final String CONTEXT_SCHEDULE_ARN = "<aws.scheduler.schedule-arn>";
    static final String CONTEXT_SCHEDULED_TIME = "<aws.scheduler.scheduled-time>";
    static final String CONTEXT_EXECUTION_ID = "<aws.scheduler.execution-id>";
    static final String CONTEXT_ATTEMPT_NUMBER = "<aws.scheduler.attempt-number>";

    private static final String UNIVERSAL_TARGET = "aws-sdk";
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
    private final EcsService ecsService;
    private final EcsJsonHandler ecsJson;
    private final StepFunctionsService stepFunctionsService;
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

    @Inject
    public ScheduleInvoker(SqsService sqsService,
                           SqsJsonHandler sqsJson,
                           LambdaService lambdaService,
                           SnsService snsService,
                           EventBridgeService eventBridgeService,
                           EcsService ecsService,
                           EcsJsonHandler ecsJson,
                           StepFunctionsService stepFunctionsService,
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
                           SchedulerExecutionRole executionRole) {
        this.sqsService = sqsService;
        this.sqsJson = sqsJson;
        this.lambdaService = lambdaService;
        this.snsService = snsService;
        this.eventBridgeService = eventBridgeService;
        this.ecsService = ecsService;
        this.ecsJson = ecsJson;
        this.stepFunctionsService = stepFunctionsService;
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
    }

    /**
     * Delivers the first attempt of one occurrence of {@code schedule}, under a fresh execution id.
     * See {@link #invoke(Schedule, Instant, String, int)}.
     */
    public String invoke(Schedule schedule, Instant scheduledAt) {
        return invoke(schedule, scheduledAt, newExecutionId(), 1);
    }

    /**
     * Delivers one attempt of the occurrence of {@code schedule} scheduled at {@code scheduledAt}
     * to its target and returns the JSON request that was sent (see {@link #materializeRequest}).
     * {@code executionId} and the 1-based {@code attemptNumber} fill the context attributes of
     * the target's {@code Input}.
     */
    public String invoke(Schedule schedule, Instant scheduledAt, String executionId, int attemptNumber) {
        Target target = schedule.getTarget();
        if (target == null || target.getArn() == null) {
            return "{}";
        }
        String arn = target.getArn();
        String region = regionResolver.regionOf(schedule.getArn());
        String input = contextualInput(schedule, scheduledAt, executionId, attemptNumber);
        if (isUniversalTarget(arn)) {
            invokeUniversalTarget(schedule, AwsArnUtils.parse(arn).resourceAfterType(),
                    input, region, schedule.getAccountId(), target.getRoleArn());
            return universalTargetRequest(input);
        }

        TargetKind kind = TargetKind.of(target);
        String payload = templatedPayload(kind, schedule, input, scheduledAt);
        String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
        String operation = kind.operation;
        // ECS checks its own RunTask request, in the ECS API's form; an unsupported target is refused below.
        if (operation != null && kind != TargetKind.ECS_RUN_TASK && !asExecutionRole(schedule, operation,
                apiRequest(schedule, kind, payload, executionId), targetRegion)) {
            return templatedTargetRequest(schedule, kind, payload, executionId);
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
            case UNSUPPORTED ->
                    throw new UnsupportedOperationException("Scheduler: unsupported target ARN type: " + arn);
        }
        return templatedTargetRequest(schedule, kind, payload, executionId);
    }

    /**
     * Returns the JSON request sent to the target service, for invocation diagnostics and DLQs.
     * Templated targets use the members of the target service's SDK request (SQS SendMessage, Lambda
     * Invoke, SNS Publish, ECS RunTask, Step Functions StartExecution, EventBridge PutEvents) in
     * alphabetical order, as AWS writes them to a dead-letter queue.
     */
    public String materializeRequest(Schedule schedule, Instant scheduledAt) {
        return materializeRequest(schedule, scheduledAt, newExecutionId(), 1);
    }

    /** The request {@link #invoke(Schedule, Instant, String, int)} sends for the same attempt. */
    public String materializeRequest(Schedule schedule, Instant scheduledAt, String executionId,
                                     int attemptNumber) {
        Target target = schedule.getTarget();
        if (target == null || target.getArn() == null) {
            return "{}";
        }
        String input = contextualInput(schedule, scheduledAt, executionId, attemptNumber);
        if (isUniversalTarget(target.getArn())) {
            return universalTargetRequest(input);
        }
        TargetKind kind = TargetKind.of(target);
        return templatedTargetRequest(schedule, kind, templatedPayload(kind, schedule, input, scheduledAt),
                executionId);
    }

    static String formatScheduledTime(Instant scheduledAt) {
        return scheduledAt.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** A Scheduler execution id, which AWS gives as a UUID. */
    public static String newExecutionId() {
        return UUID.randomUUID().toString();
    }

    /**
     * The target's {@code Input} with the Scheduler context attributes replaced: the schedule ARN,
     * the scheduled time as UTC seconds with a {@code Z} suffix, the execution id and the 1-based
     * attempt number. Null when the target has no {@code Input}, so the default event is untouched.
     */
    static String contextualInput(Schedule schedule, Instant scheduledAt, String executionId,
                                  int attemptNumber) {
        String input = schedule.getTarget().getInput();
        if (input == null || input.indexOf('<') < 0) {
            return input;
        }
        String scheduledTime = scheduledAt == null
                ? ""
                : formatScheduledTime(scheduledAt);
        return input
                .replace(CONTEXT_SCHEDULE_ARN, schedule.getArn() == null ? "" : schedule.getArn())
                .replace(CONTEXT_SCHEDULED_TIME, scheduledTime)
                .replace(CONTEXT_EXECUTION_ID, executionId == null ? "" : executionId)
                .replace(CONTEXT_ATTEMPT_NUMBER, String.valueOf(attemptNumber));
    }

    /**
     * The templated target types Floci delivers to, in the order their ARNs are recognised, each with the call it makes
     * as the execution role, as {@code <namespace>:<Operation>}.
     */
    // The calls targets are checked as, as <namespace>:<Operation>, each named once for every place that checks it.
    static final String SQS_SEND_MESSAGE = "sqs:SendMessage";
    static final String LAMBDA_INVOKE = "lambda:Invoke";
    static final String SNS_PUBLISH = "sns:Publish";
    static final String ECS_RUN_TASK_CALL = "ecs:RunTask";
    static final String STATES_START_EXECUTION = "states:StartExecution";
    static final String EVENTS_PUT_EVENTS = "events:PutEvents";
    static final String CLOUDWATCH_PUT_METRIC_DATA = "cloudwatch:PutMetricData";
    static final String SNS_TAG_RESOURCE = "sns:TagResource";
    static final String BATCH_TAG_RESOURCE = "batch:TagResource";
    static final String FIS_TAG_RESOURCE = "fis:TagResource";
    static final String FIS_START_EXPERIMENT = "fis:StartExperiment";
    static final String CLOUDFRONT_CREATE_INVALIDATION = "cloudfront:CreateInvalidation";
    static final String REDSHIFT_DATA_EXECUTE_STATEMENT = "redshift-data:ExecuteStatement";
    static final String REDSHIFT_DATA_BATCH_EXECUTE_STATEMENT = "redshift-data:BatchExecuteStatement";

    private enum TargetKind {
        SQS(SQS_SEND_MESSAGE), LAMBDA(LAMBDA_INVOKE), SNS(SNS_PUBLISH), ECS_RUN_TASK(ECS_RUN_TASK_CALL),
        STEP_FUNCTIONS(STATES_START_EXECUTION), EVENT_BRIDGE(EVENTS_PUT_EVENTS), UNSUPPORTED(null);

        private final String operation;

        TargetKind(String operation) {
            this.operation = operation;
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
            case UNSUPPORTED -> {
                return validJsonOrString(payload);
            }
        }
        return writeJson(request);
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
    private String templatedPayload(TargetKind kind, Schedule schedule, String input, Instant scheduledAt) {
        if (input != null) {
            return input;
        }
        return switch (kind) {
            case EVENT_BRIDGE -> "{}";
            case ECS_RUN_TASK -> null;
            default -> defaultScheduledEvent(schedule, scheduledAt);
        };
    }

    /**
     * Scheduler's default notification: an EventBridge-style {@code Scheduled Event} whose
     * {@code resources} names the schedule and whose {@code detail} is the string "{}". The event
     * id is stable per occurrence so retries and the dead-letter body carry the same event.
     */
    private String defaultScheduledEvent(Schedule schedule, Instant scheduledAt) {
        AwsArnUtils.Arn scheduleArn = AwsArnUtils.parse(schedule.getArn());
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("version", "0");
        event.put("id", UUID.nameUUIDFromBytes(
                (schedule.getArn() + "@" + scheduledAt).getBytes(StandardCharsets.UTF_8)).toString());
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

    /**
     * Whether Scheduler may deliver {@code request}, the target's call for {@code operation}, as the schedule's
     * execution role: Scheduler may assume the role, and the role may make the same request made directly in
     * {@code region} ({@link SchedulerExecutionRole#refusal}). Every target is delivered as that role, so a schedule
     * can do no more than its role may. A role Scheduler may not assume delivers nothing, the dead-letter message
     * included, which AWS sends as the same role; a call the role may not make fails the attempt with
     * {@code AccessDeniedException}.
     */
    private boolean asExecutionRole(Schedule schedule, String operation, JsonNode request, String region) {
        Optional<String> untrusted = executionRole.assumeRefusal(schedule);
        if (untrusted.isPresent()) {
            LOG.warnv("Schedule {0} delivered nothing to {1}: {2}", schedule.getArn(), operation, untrusted.get());
            return false;
        }
        Optional<String> refusal = executionRole.refusal(schedule, operation, request, region);
        if (refusal.isPresent()) {
            throw new AwsException("AccessDeniedException", refusal.get(), 400);
        }
        return true;
    }

    /**
     * Why Scheduler may not send a dead-letter message, {@code body}, to the queue at {@code queueUrl} in {@code region},
     * or nothing when it may. AWS sends it as the schedule's execution role, as it delivers the target: Scheduler must
     * be able to assume the role, and the role must be allowed the SendMessage request as the same request made directly
     * would be, which a queue of another account allows only through its queue policy.
     */
    public Optional<String> deadLetterRefusal(Schedule schedule, String queueUrl, String body, String region) {
        Optional<String> untrusted = executionRole.assumeRefusal(schedule);
        if (untrusted.isPresent()) {
            return untrusted;
        }
        ObjectNode request = objectMapper.createObjectNode().put("QueueUrl", queueUrl).put("MessageBody", body);
        return executionRole.refusal(schedule, SQS_SEND_MESSAGE, request, region);
    }

    /**
     * The target's call as its API names the members, which is how the request it is authorized as is read: the SDK
     * request Scheduler sends, but for Step Functions, whose JSON API names them in camelCase.
     */
    private JsonNode apiRequest(Schedule schedule, TargetKind kind, String payload, String executionId) {
        if (kind == TargetKind.STEP_FUNCTIONS) {
            return startExecutionRequest(schedule.getTarget().getArn(), executionId, payload);
        }
        return readJson(templatedTargetRequest(schedule, kind, payload, executionId));
    }

    /** A StartExecution request in the Step Functions API's camelCase members; an absent member is left out. */
    private ObjectNode startExecutionRequest(String stateMachineArn, String name, String input) {
        ObjectNode request = objectMapper.createObjectNode();
        if (stateMachineArn != null) {
            request.put("stateMachineArn", stateMachineArn);
        }
        if (name != null) {
            request.put("name", name);
        }
        if (input != null) {
            request.put("input", input);
        }
        return request;
    }

    /**
     * The function Lambda runs for an Invoke of {@code functionName} with {@code qualifier} in {@code region}, as it
     * resolves them ({@link LambdaArnUtils#resolveWithRegion}): in the account a full or partial ARN names, the
     * schedule's otherwise, and with the version or alias either names. Lambda authorizes the call on that ARN, its
     * qualifier included, so a grant on the function alone does not reach an alias, nor one on an alias the function.
     */
    private static String invokedFunctionArn(Schedule schedule, String functionName, String qualifier, String region) {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithRegion(region, functionName, qualifier);
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        String partition = AwsArnUtils.isArn(functionName) ? AwsArnUtils.parse(functionName).partition()
                : owner.partition();
        String resource = "function:" + ref.name() + (ref.qualifier() == null ? "" : ":" + ref.qualifier());
        return new AwsArnUtils.Arn(partition, "lambda", region, ref.account() != null ? ref.account()
                : owner.accountId(), resource).toString();
    }

    /** The Invoke request a function is checked with: its ARN as {@code FunctionName}, the qualifier in it. */
    private ObjectNode invokeRequest(String functionArn) {
        return objectMapper.createObjectNode().put("FunctionName", functionArn);
    }

    private JsonNode readJson(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("Scheduler built a target request that is not JSON", e);
        }
    }

    private void deliverToEcsRunTask(Schedule schedule, String input, String region) {
        Target target = schedule.getTarget();
        EcsParameters ecs = target.getEcsParameters();
        ObjectNode apiRequest = ecsRunTaskRequest(schedule, input);
        if (!asExecutionRole(schedule, ECS_RUN_TASK_CALL, apiRequest, region)) {
            return;
        }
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
        ecsService.runTask(request, region);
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
     * reading the call parameters from the target's {@code Input} payload. Supports the
     * {@code sns:publish}, {@code sqs:sendMessage}, {@code lambda:invoke}, {@code sfn:startExecution},
     * {@code cloudwatch:putMetricData}, {@code sns:tagResource}, {@code batch:tagResource},
     * {@code fis:tagResource}, {@code fis:startExperiment}, {@code cloudfront:createInvalidation},
     * {@code redshiftdata:executeStatement} and
     * {@code redshiftdata:batchExecuteStatement}; other actions fail as unsupported.
     * {@code scheduleAccountId} scopes every call but {@code sns:publish}, as storage is account-aware and
     * the dispatcher thread carries no request account.
     */
    private void invokeUniversalTarget(Schedule schedule, String serviceAction, String input, String region,
                                       String scheduleAccountId, String principal) {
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
                String message = text(params, "Message");
                String subject = text(params, "Subject");
                String messageGroupId = text(params, "MessageGroupId");
                String messageDeduplicationId = text(params, "MessageDeduplicationId");
                Map<String, MessageAttributeValue> messageAttributes = SnsMessageAttributes.parse(params.path("MessageAttributes"));
                String snsRegion = AwsArnUtils.regionOrDefault(topicArn != null ? topicArn : targetArn, region);
                if (!asExecutionRole(schedule, SNS_PUBLISH, params, snsRegion)) {
                    return;
                }
                snsService.publish(topicArn, targetArn, null, message, subject, messageAttributes,
                        messageGroupId, messageDeduplicationId, snsRegion);
                LOG.debugv("Scheduler delivered to SNS (universal target): {0}", topicArn);
            }
            case "sqs:sendMessage" -> {
                String queueUrl = text(params, "QueueUrl");
                if (!asExecutionRole(schedule, SQS_SEND_MESSAGE, params, region)) {
                    return;
                }
                ObjectNode request = params instanceof ObjectNode object
                        ? object.deepCopy() : objectMapper.createObjectNode();
                binaryValuesAsText(request.get("MessageAttributes"));
                binaryValuesAsText(request.get("MessageSystemAttributes"));
                sendThroughSqsJson(request, region, scheduleAccountId);
                LOG.debugv("Scheduler delivered to SQS (universal target): {0}", queueUrl);
            }
            case "lambda:invoke" -> {
                requireEnabled("lambda");
                String functionName = text(params, "FunctionName");
                String qualifier = text(params, "Qualifier");
                if (!asExecutionRole(schedule, LAMBDA_INVOKE, invokeRequest(invokedFunctionArn(schedule,
                        functionName, qualifier, region)), region)) {
                    return;
                }
                String payload = text(params, "Payload");
                byte[] payloadBytes = payload == null ? new byte[0] : payload.getBytes(StandardCharsets.UTF_8);
                RequestScopes.callAs(scheduleAccountId, region, () -> lambdaService.invoke(
                        region, functionName, qualifier, payloadBytes, InvocationType.Event));
                LOG.debugv("Scheduler invoked Lambda (universal target): {0}", functionName);
            }
            case "sfn:startExecution" -> {
                requireEnabled("states");
                String stateMachineArn = text(params, "StateMachineArn");
                String name = text(params, "Name");
                String executionInput = text(params, "Input");
                if (!asExecutionRole(schedule, STATES_START_EXECUTION,
                        startExecutionRequest(stateMachineArn, name, executionInput), region)) {
                    return;
                }
                RequestScopes.callAs(scheduleAccountId, region, () -> stepFunctionsService.startExecution(
                        stateMachineArn, name, executionInput, region));
                LOG.debugv("Scheduler started Step Functions execution (universal target): {0}", stateMachineArn);
            }
            case "cloudwatch:putMetricData" -> {
                requireEnabled("monitoring");
                if (!asExecutionRole(schedule, CLOUDWATCH_PUT_METRIC_DATA, params, region)) {
                    return;
                }
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> cloudWatchJson.handle("PutMetricData", params, region));
                LOG.debugv("Scheduler put CloudWatch metric data (universal target): {0}", text(params, "Namespace"));
            }
            case "sns:tagResource" -> {
                requireEnabled("sns");
                if (!asExecutionRole(schedule, SNS_TAG_RESOURCE, params, region)) {
                    return;
                }
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> snsJson.handle("TagResource", params, region));
                LOG.debugv("Scheduler tagged an SNS resource (universal target): {0}", text(params, "ResourceArn"));
            }
            case "batch:tagResource" -> {
                requireEnabled("batch");
                if (!asExecutionRole(schedule, BATCH_TAG_RESOURCE, restTagRequest(params), region)) {
                    return;
                }
                tagThroughHandler(batchTags, params, region, scheduleAccountId);
                LOG.debugv("Scheduler tagged a Batch resource (universal target): {0}", text(params, "ResourceArn"));
            }
            case "fis:tagResource" -> {
                requireEnabled("fis");
                if (!asExecutionRole(schedule, FIS_TAG_RESOURCE, restTagRequest(params), region)) {
                    return;
                }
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
                // Checked in the FIS API's own members, so the experiment template it names is the resource checked.
                if (!asExecutionRole(schedule, FIS_START_EXPERIMENT, fisRequest, region)) {
                    return;
                }
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> fisService.startExperiment(region, fisRequest));
                LOG.debugv("Scheduler started a FIS experiment (universal target): {0}",
                        text(params, "ExperimentTemplateId"));
            }
            case "cloudfront:createInvalidation" -> {
                requireEnabled("cloudfront");
                if (!asExecutionRole(schedule, CLOUDFRONT_CREATE_INVALIDATION, params, region)) {
                    return;
                }
                String distributionId = text(params, "DistributionId");
                Invalidation invalidation = CloudFrontController.parseInvalidation(
                        invalidationBatchXml(params.get("InvalidationBatch")));
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> cloudFrontService.createInvalidation(distributionId, invalidation));
                LOG.debugv("Scheduler created a CloudFront invalidation (universal target): {0}", distributionId);
            }
            case "redshiftdata:executeStatement" -> {
                requireEnabled("redshift-data");
                if (!asExecutionRole(schedule, REDSHIFT_DATA_EXECUTE_STATEMENT, params, region)) {
                    return;
                }
                JsonNode executeParams = withoutWait(params);
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> redshiftDataService.executeStatement(executeParams, region, principal));
                LOG.debugv("Scheduler submitted to the Redshift Data API (universal target): {0}", serviceAction);
            }
            case "redshiftdata:batchExecuteStatement" -> {
                requireEnabled("redshift-data");
                if (!asExecutionRole(schedule, REDSHIFT_DATA_BATCH_EXECUTE_STATEMENT, params, region)) {
                    return;
                }
                JsonNode batchParams = withoutWait(params);
                RequestScopes.callAs(scheduleAccountId, region,
                        () -> redshiftDataService.batchExecuteStatement(batchParams, region, principal));
                LOG.debugv("Scheduler submitted to the Redshift Data API (universal target): {0}", serviceAction);
            }
            default -> throw new UnsupportedOperationException(
                    "Scheduler: unsupported universal target action: " + serviceAction);
        }
    }

    /**
     * A REST service's TagResource request in the members the same request made directly carries, the resource ARN its
     * path names and the tags its body holds, so the resource it tags is the one checked.
     */
    private ObjectNode restTagRequest(JsonNode params) {
        ObjectNode request = objectMapper.createObjectNode();
        String resourceArn = text(params, "ResourceArn");
        if (resourceArn != null) {
            request.put("resourceArn", resourceArn);
        }
        JsonNode tags = params.get("Tags");
        if (tags != null && !tags.isNull()) {
            request.set("tags", tags);
        }
        return request;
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

    /** One PutEvents entry for an event-bus target, as delivered and as reported in diagnostics. */
    private Map<String, Object> eventBridgeEntry(Target target, String payload) {
        String busArn = target.getArn();

        // AWS requires DetailType and Source on the target's EventBridgeParameters for
        // event-bus targets; honor them. Keep the historical defaults as a fallback for
        // schedules created without those parameters.
        EventBridgeParameters ebp = target.getEventBridgeParameters();
        String source = ebp != null && ebp.getSource() != null && !ebp.getSource().isBlank()
                ? ebp.getSource() : "aws.scheduler";
        String detailType = ebp != null && ebp.getDetailType() != null && !ebp.getDetailType().isBlank()
                ? ebp.getDetailType() : "Scheduled Event";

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
