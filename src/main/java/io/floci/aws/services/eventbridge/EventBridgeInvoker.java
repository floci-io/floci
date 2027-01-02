package io.floci.aws.services.eventbridge;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.HttpParameters;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.redshiftdata.RedshiftDataTargetSubmitter;
import io.floci.aws.services.redshiftdata.RedshiftTargetAuthorizer;
import io.floci.aws.services.scheduler.UniversalTargetServices;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@ApplicationScoped
public class EventBridgeInvoker {

    private static final Logger LOG = Logger.getLogger(EventBridgeInvoker.class);

    // AWS can't route an event from a sender bus on to a third bus; the second hop is dropped.
    private static final int MAX_BUS_TO_BUS_DEPTH = 1;
    private static final int MAX_IDLE_RATE_WINDOWS = 256;
    private static final String EVENTS_PRINCIPAL = ServicePrincipals.of("events");
    private static final Pattern DYNAMIC_PARAMETER_PATH =
            Pattern.compile("\\$(?:\\.[\\w*/-]+|\\[\\d+\\])+");
    // Headers the JDK HttpClient manages itself; setting them by hand throws IllegalArgumentException.
    private static final Set<String> RESTRICTED_HEADERS =
            Set.of("connection", "content-length", "expect", "host", "transfer-encoding", "upgrade");
    private static final ThreadLocal<Integer> BUS_TO_BUS_DEPTH = ThreadLocal.withInitial(() -> 0);

    private final LambdaService lambdaService;
    private final SqsService sqsService;
    private final SnsService snsService;
    private final BatchService batchService;
    private final FirehoseService firehoseService;
    private final KinesisService kinesisService;
    private final EventBridgeService eventBridgeService;
    private final EcsService ecsService;
    private final EcsJsonHandler ecsJsonHandler;
    private final StepFunctionsService stepFunctionsService;
    private final RedshiftDataService redshiftDataService;
    private final RedshiftTargetAuthorizer redshiftTargetAuthorizer;
    private final RedshiftDataTargetSubmitter redshiftSubmitter;
    private final AppSyncTargetInvoker appSyncTargetInvoker;
    private final EventBridgeV2Service eventBridgeV2Service;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RuleTargetRoles targetRoles;
    private final ServiceRegistry serviceRegistry;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final HttpClient httpClient;
    private final Map<String, RateWindow> rateWindows = new ConcurrentHashMap<>();

    @Inject
    public EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                              BatchService batchService, FirehoseService firehoseService, KinesisService kinesisService,
                              EventBridgeService eventBridgeService, EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                              EmulatorConfig config, AppSyncTargetInvoker appSyncTargetInvoker,
                              EventBridgeV2Service eventBridgeV2Service, ServiceRoleAuthorizer serviceRoles,
                              RuleTargetRoles targetRoles) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, kinesisService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config,
                apiDestinationClient(ContainerCaBundle.sslContext(config).orElse(null)), appSyncTargetInvoker,
                eventBridgeV2Service, serviceRoles, targetRoles);
    }

    public EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                              BatchService batchService, FirehoseService firehoseService, KinesisService kinesisService,
                              EventBridgeService eventBridgeService, EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                              EmulatorConfig config, AppSyncTargetInvoker appSyncTargetInvoker,
                              EventBridgeV2Service eventBridgeV2Service) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, kinesisService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, appSyncTargetInvoker, eventBridgeV2Service, null,
                null);
    }

    public EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                              BatchService batchService, FirehoseService firehoseService,
                              EventBridgeService eventBridgeService, EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                              EmulatorConfig config, AppSyncTargetInvoker appSyncTargetInvoker) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, null, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, appSyncTargetInvoker, null);
    }

    private static HttpClient apiDestinationClient(SSLContext sslContext) {
        return ContainerCaBundle.httpClientBuilder(sslContext).connectTimeout(Duration.ofSeconds(5)).build();
    }

    public EventBridgeInvoker(LambdaService lambdaService,
                              SqsService sqsService,
                              SnsService snsService,
                              BatchService batchService,
                              FirehoseService firehoseService,
                              EventBridgeService eventBridgeService,
                              EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler,
                              StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService,
                              RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry,
                              RegionResolver regionResolver,
                              ObjectMapper objectMapper,
                              EmulatorConfig config) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, apiDestinationClient(null), null);
    }

    EventBridgeInvoker(LambdaService lambdaService,
                       SqsService sqsService,
                       SnsService snsService,
                       BatchService batchService,
                       FirehoseService firehoseService,
                       EventBridgeService eventBridgeService,
                       EcsService ecsService,
                       EcsJsonHandler ecsJsonHandler,
                       StepFunctionsService stepFunctionsService,
                       RedshiftDataService redshiftDataService,
                       RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                       ServiceRegistry serviceRegistry,
                       RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                       EmulatorConfig config,
                       HttpClient httpClient) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, httpClient, null);
    }

    private EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                               BatchService batchService, FirehoseService firehoseService,
                               EventBridgeService eventBridgeService, EcsService ecsService,
                               EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                               RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                               ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                               EmulatorConfig config, HttpClient httpClient, AppSyncTargetInvoker appSyncTargetInvoker) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, null, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, httpClient, appSyncTargetInvoker, null, null,
                null);
    }

    private EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                               BatchService batchService, FirehoseService firehoseService, KinesisService kinesisService,
                               EventBridgeService eventBridgeService, EcsService ecsService,
                               EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                               RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                               ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                               EmulatorConfig config, HttpClient httpClient, AppSyncTargetInvoker appSyncTargetInvoker,
                               EventBridgeV2Service eventBridgeV2Service, ServiceRoleAuthorizer serviceRoles,
                               RuleTargetRoles targetRoles) {
        this.lambdaService = lambdaService;
        this.sqsService = sqsService;
        this.snsService = snsService;
        this.batchService = batchService;
        this.firehoseService = firehoseService;
        this.kinesisService = kinesisService;
        this.eventBridgeService = eventBridgeService;
        this.ecsService = ecsService;
        this.ecsJsonHandler = ecsJsonHandler;
        this.stepFunctionsService = stepFunctionsService;
        this.redshiftDataService = redshiftDataService;
        this.redshiftTargetAuthorizer = redshiftTargetAuthorizer;
        this.redshiftSubmitter = new RedshiftDataTargetSubmitter(redshiftDataService, objectMapper);
        this.appSyncTargetInvoker = appSyncTargetInvoker;
        this.eventBridgeV2Service = eventBridgeV2Service;
        this.serviceRoles = serviceRoles;
        this.targetRoles = targetRoles;
        this.serviceRegistry = serviceRegistry;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.baseUrl = config.baseUrl();
        this.httpClient = httpClient;
    }

    EventBridgeInvoker(LambdaService lambdaService,
                       SqsService sqsService,
                       SnsService snsService,
                       ObjectMapper objectMapper,
                       EmulatorConfig config) {
        this(lambdaService, sqsService, snsService,
                null /* batch */, null /* firehose */, null /* eventBridge */, null /* ecs */,
                null /* ecsJsonHandler */, null /* stepFunctions */, null /* redshiftData */,
                null /* redshiftTargetAuthorizer */, null /* registry */,
                null /* regionResolver */,
                objectMapper, config);
    }

    EventBridgeInvoker(LambdaService lambdaService,
                       SqsService sqsService,
                       SnsService snsService,
                       RedshiftDataService redshiftDataService,
                       ServiceRegistry serviceRegistry,
                       ObjectMapper objectMapper,
                       EmulatorConfig config) {
        this(lambdaService, sqsService, snsService,
                null /* batch */, null /* firehose */, null /* eventBridge */, null /* ecs */,
                null /* ecsJsonHandler */, null /* stepFunctions */, redshiftDataService,
                null /* redshiftTargetAuthorizer */, serviceRegistry,
                null /* regionResolver */,
                objectMapper, config);
    }

    private void forwardToEventBusV2(String busArn, String ruleArn, String eventJson) {
        if (eventBridgeV2Service == null || ruleArn == null) {
            LOG.warnv("EventBridge V2 event bus target {0} cannot take the event: no V2 service or rule", busArn);
            return;
        }
        eventBridgeV2Service.forwardServiceEvent(busArn, ruleArn, eventJson);
        LOG.debugv("EventBridge delivered to EventBridge V2 bus: {0}", busArn);
    }

    public void invokeTarget(Target target, String eventJson, String region) {
        invokeTarget(target, eventJson, region, null);
    }

    /** {@code ruleArn} is the rule that matched, which a role's trust policy may name in {@code aws:SourceArn}. */
    public void invokeTarget(Target target, String eventJson, String region, String ruleArn) {
        requireRole(target, ruleArn, region);
        deliver(target, eventJson, region, ruleArn, true);
    }

    /**
     * Delivers to a target of a rule an AWS service manages: the service sets the rule's targets, not the account, so
     * the role in a target's RoleArn the account would set is not asked for.
     */
    public void invokeManagedTarget(Target target, String eventJson, String region, String ruleArn) {
        deliver(target, eventJson, region, ruleArn, false);
    }

    /** {@code asRole}: whether the rule reaches the target as the role in its RoleArn, one the account set. */
    private void deliver(Target target, String eventJson, String region, String ruleArn, boolean asRole) {
        String arn = target.getArn();
        String payload;
        if (target.getInput() != null) {
            payload = target.getInput();
        } else if (target.getInputPath() != null) {
            payload = applyInputPath(target.getInputPath(), eventJson);
        } else if (target.getInputTransformer() != null) {
            payload = applyInputTransformer(target.getInputTransformer(), eventJson);
        } else {
            payload = eventJson;
        }

        try {
            if (AwsArnUtils.isArnFor(arn, "lambda")) {
                lambdaService.invokeArn(arn, payload.getBytes(), InvocationType.Event);
                LOG.debugv("EventBridge delivered to Lambda: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "sqs")) {
                String queueUrl = AwsArnUtils.arnToQueueUrl(arn, baseUrl);
                String messageGroupId = target.getSqsParameters() != null
                        ? target.getSqsParameters().getMessageGroupId() : null;
                sqsService.sendMessage(queueUrl, payload, null, messageGroupId, null, region);
                LOG.debugv("EventBridge delivered to SQS: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "sns")) {
                String topicRegion = AwsArnUtils.regionOrDefault(arn, region);
                snsService.publish(arn, null, payload, "EventBridge", topicRegion);
                LOG.debugv("EventBridge delivered to SNS: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "batch", "job-queue")) {
                if (batchService == null || target.getBatchParameters() == null) {
                    LOG.warnv("EventBridge Batch target missing Batch service or parameters: {0}", arn);
                    return;
                }
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                batchService.submitFromEventBridge(
                        arn,
                        target.getBatchParameters().getJobDefinition(),
                        target.getBatchParameters().getJobName(),
                        parametersFromBatchPayload(payload),
                        target.getBatchParameters().getRetryStrategy(),
                        targetRegion
                );
                LOG.debugv("EventBridge delivered to Batch: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "ecs", "cluster")) {
                if (ecsService == null || target.getEcsParameters() == null) {
                    LOG.warnv("EventBridge ECS target missing ECS service or EcsParameters: {0}", arn);
                    return;
                }
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                boolean inputOverridden = target.getInput() != null
                        || target.getInputPath() != null
                        || target.getInputTransformer() != null;
                deliverToEcsRunTask(target, payload, inputOverridden, targetRegion, ruleArn, asRole);
                LOG.debugv("EventBridge delivered to ECS RunTask: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "firehose", "deliverystream")) {
                if (firehoseService == null) {
                    LOG.warnv("EventBridge Firehose target missing Firehose service: {0}", arn);
                    return;
                }
                AwsArnUtils.Arn streamArn = AwsArnUtils.parse(arn);
                String streamName = streamArn.resource().substring("deliverystream/".length());
                // AWS puts the (input-transformed) event JSON as the record Data verbatim,
                // without appending a newline; the delivery-side NDJSON flush handles separation.
                Record record = new Record(payload.getBytes(StandardCharsets.UTF_8));
                if (regionResolver == null || regionResolver.getRegion() == null) {
                    // Preserve the standalone/test mode where no request ownership context exists.
                    firehoseService.putRecord(streamName, record);
                } else {
                    firehoseService.putRecord(streamArn.accountId(), streamArn.region(), streamName, record);
                }
                LOG.debugv("EventBridge delivered to Firehose: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "kinesis", "stream")) {
                if (kinesisService == null) {
                    throw new AwsException("ServiceNotAvailableException", "Kinesis delivery is not available.", 400);
                }
                AwsArnUtils.Arn streamArn = AwsArnUtils.parse(arn);
                String partitionKey;
                if (target.getKinesisParameters() == null) {
                    partitionKey = extractJsonPath("$.id", eventJson);
                } else {
                    JsonNode selected = extractNode(target.getKinesisParameters().partitionKeyPath(), eventJson);
                    partitionKey = selected.isMissingNode() ? "{}" : selected.toString();
                }
                if (partitionKey == null || partitionKey.codePointCount(0, partitionKey.length()) < 1
                        || partitionKey.codePointCount(0, partitionKey.length()) > 256) {
                    throw new AwsException("InvalidParameterException",
                            "EventBridge Kinesis partition key is missing or outside 1..256 characters.", 400);
                }
                String streamName = streamArn.resource().substring("stream/".length());
                kinesisService.putRecordForAccount(streamArn.accountId(), streamName,
                        payload.getBytes(StandardCharsets.UTF_8), partitionKey, streamArn.region());
                LOG.debugv("EventBridge delivered to Kinesis: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "redshift")
                    || AwsArnUtils.isArnFor(arn, "redshift-serverless")) {
                deliverToRedshiftData(target, arn, eventJson, ruleArn);
            } else if (AwsArnUtils.isArnFor(arn, "states", "stateMachine")) {
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                String targetAccount = AwsArnUtils.parse(arn).accountId();
                RequestScopes.runAs(targetAccount,
                        () -> stepFunctionsService.startExecution(arn, null, payload, targetRegion));
                LOG.debugv("EventBridge started Step Functions execution: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "events", "event-busv2")) {
                forwardToEventBusV2(arn, ruleArn, eventJson);
            } else if (AwsArnUtils.isArnFor(arn, "events", "event-bus")) {
                if (eventBridgeService == null) {
                    LOG.warnv("EventBridge event-bus target missing EventBridge service: {0}", arn);
                    return;
                }
                // Relies on putEvents delivering targets synchronously.
                int depth = BUS_TO_BUS_DEPTH.get();
                if (depth >= MAX_BUS_TO_BUS_DEPTH) {
                    LOG.warnv("EventBridge bus-to-bus depth {0} exceeded at target {1}; dropping", depth, arn);
                    return;
                }
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                // Input overrides shape only Detail; the rest of the entry comes from the original
                // event envelope, matching AWS event-bus target semantics.
                JsonNode envelope = objectMapper.readTree(eventJson);
                boolean inputOverridden = target.getInput() != null
                        || target.getInputPath() != null
                        || target.getInputTransformer() != null;
                JsonNode detailNode;
                if (inputOverridden) {
                    try {
                        detailNode = objectMapper.readTree(payload);
                    } catch (Exception e) {
                        LOG.warnv("EventBridge event-bus target {0} requires JSON Detail; dropping non-JSON input: {1}",
                                arn, e.getMessage());
                        return;
                    }
                } else {
                    detailNode = envelope.get("detail");
                    if (detailNode == null) {
                        detailNode = objectMapper.createObjectNode();
                    }
                }
                // readTree accepts any well-formed JSON value; AWS emits an event only when
                // Detail is an object, and both arms can produce a scalar or array.
                if (!detailNode.isObject()) {
                    LOG.warnv("EventBridge event-bus target {0} requires a JSON object Detail; dropping: {1}",
                            arn, detailNode);
                    return;
                }
                String detailBody = detailNode.toString();
                Map<String, Object> sent = new HashMap<>();
                // putEvents accepts a full event-bus ARN as EventBusName and validates it.
                sent.put("EventBusName", arn);
                sent.put("Source", JsonNodes.asText(envelope.path("source"), ""));
                sent.put("DetailType", JsonNodes.asText(envelope.path("detail-type"), ""));
                sent.put("Detail", detailBody);
                if (envelope.hasNonNull("resources") && envelope.get("resources").isArray()) {
                    sent.put("Resources", envelope.get("resources"));
                }
                if (asRole) {
                    // The PutEvents the rule sends as the role, decided as the same request made directly.
                    requireSent(target, ruleArn, objectMapper.createObjectNode()
                            .set("Entries", objectMapper.createArrayNode().add(objectMapper.valueToTree(sent))),
                            targetRegion);
                }
                Map<String, Object> entry = new HashMap<>(sent);
                // AWS keeps the originating account/region; blank falls back inside putEvents.
                entry.put("Region", JsonNodes.asText(envelope.path("region"), ""));
                entry.put("Account", JsonNodes.asText(envelope.path("account"), ""));
                entry.put(EventBridgeService.OTHER_FIELDS, EventBridgeService.otherFields(envelope));
                // null routes through RequestContext, the only path carrying the legacy-key
                // fallback; Arn.accountId() is "" when the ARN omits the account segment.
                String targetAccount = AwsArnUtils.parse(arn).accountId();
                String currentAccount = regionResolver != null ? regionResolver.getAccountId() : null;
                String forwardAccount = targetAccount == null || targetAccount.isBlank()
                        || targetAccount.equals(currentAccount)
                        ? null
                        : targetAccount;
                BUS_TO_BUS_DEPTH.set(depth + 1);
                try {
                    EventBridgeService.PutEventsResult result =
                            eventBridgeService.putEvents(List.of(entry), targetRegion, forwardAccount);
                    if (result.failedCount() > 0) {
                        Map<String, String> rejection = result.entries().getFirst();
                        throw new AwsException(rejection.get("ErrorCode"), rejection.get("ErrorMessage"), 400);
                    }
                    LOG.debugv("EventBridge delivered to EventBus: {0}", arn);
                } finally {
                    if (depth == 0) {
                        BUS_TO_BUS_DEPTH.remove();
                    } else {
                        BUS_TO_BUS_DEPTH.set(depth);
                    }
                }
            } else if (AwsArnUtils.isArnFor(arn, "events", "api-destination")) {
                deliverToApiDestination(target, payload, region);
            } else if (AwsArnUtils.isArnFor(arn, "appsync")) {
                if (appSyncTargetInvoker == null) {
                    throw new AwsException("ServiceNotAvailableException", "AppSync delivery is not available.", 400);
                }
                appSyncTargetInvoker.invoke(target, payload, ruleArn, regionResolver.getAccountId());
            } else {
                LOG.warnv("EventBridge: unsupported target ARN type: {0}", arn);
            }
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    /**
     * Refuses a delivery to a target the rule reaches only as the role in its RoleArn, unless that is a role of the
     * rule's account trusting EventBridge for the rule, allowed what the EventBridge user guide says the role of a
     * target of its type needs on it ({@link RuleTargetRoles#targetRefusal}); a delivery that decides the request it
     * sends as the role ({@link #sendsItsRequestAsTheRole}) is decided by it instead. A target reached through its
     * resource-based policy needs no role. A role refused what it needs is refused as the target's service refuses a
     * caller.
     */
    private void requireRole(Target target, String ruleArn, String region) {
        if (serviceRoles == null) {
            return;
        }
        IamAuthorizedActions.RuleTargets targets = IamAuthorizedActions.ruleTargets();
        String service = AwsArnUtils.isArn(target.getArn()) ? AwsArnUtils.parse(target.getArn()).service() : null;
        if (!targets.needRole(service)) {
            return;
        }
        String ruleAccount = ruleAccount(ruleArn);
        serviceRoles.refusal(target.getRoleArn(), ruleAccount, targets.principal(), ruleArn, List.of())
                .ifPresent(reason -> {
                    throw new AwsException(targets.roleNotAssumed(), reason, 403);
                });
        if (service == null || sendsItsRequestAsTheRole(target.getArn())) {
            return;
        }
        String targetRegion = AwsArnUtils.regionOrDefault(target.getArn(), region);
        // The check finds the target and its policy in the account the rule delivers from.
        refuseAsTheTargetsService(target, RequestScopes.callAs(ruleAccount, targetRegion,
                () -> targetRoles.targetRefusal(target.getRoleArn(), target.getArn(), targetRegion)));
    }

    /**
     * Whether the delivery to {@code arn} decides the request it sends as the role itself
     * ({@link RuleTargetRoles#sentRefusal}): the PutEvents onto a bus and the RunTask in a cluster, whose bodies it
     * builds.
     */
    private static boolean sendsItsRequestAsTheRole(String arn) {
        return AwsArnUtils.isArnFor(arn, "events", "event-bus") || AwsArnUtils.isArnFor(arn, "ecs", "cluster");
    }

    /**
     * Refuses the delivery to {@code target} as the role in its RoleArn, as a request of {@code request}'s body the
     * rule's account sends ({@link RuleTargetRoles#sentRefusal}), in {@code region} and in the account of the target,
     * where the delivery acts on it (a bus of another account, whose own rules then match the event).
     */
    private void requireSent(Target target, String ruleArn, JsonNode request, String region) {
        // Wired without IAM, as requireRole is: an invoker given the service-role check is given this one with it.
        if (serviceRoles == null) {
            return;
        }
        String account = ruleAccount(ruleArn);
        String targetAccount = AwsArnUtils.parse(target.getArn()).accountId();
        String sentIn = targetAccount == null || targetAccount.isBlank() ? account : targetAccount;
        refuseAsTheTargetsService(target, RequestScopes.callAs(account, region,
                () -> targetRoles.sentRefusal(target.getRoleArn(), target.getArn(), request, region, sentIn)));
    }

    /** Throws {@code refusal}, if any, as the error the target's service refuses a caller with. */
    private static void refuseAsTheTargetsService(Target target, Optional<String> refusal) {
        refusal.ifPresent(reason -> {
            throw new AwsException(
                    UniversalTargetServices.accessDeniedCode(AwsArnUtils.parse(target.getArn()).service()), reason,
                    403);
        });
    }

    private String ruleAccount(String ruleArn) {
        return AwsArnUtils.isArn(ruleArn) ? AwsArnUtils.parse(ruleArn).accountId() : regionResolver.getAccountId();
    }

    private void deliverToRedshiftData(Target target, String targetArn, String eventJson, String ruleArn) {
        if (serviceRegistry != null && !serviceRegistry.isServiceEnabled("redshift-data")) {
            throw new AwsException("ServiceNotAvailableException", "Service redshift-data is not enabled.", 400);
        }
        RedshiftDataParameters parameters = target.getRedshiftDataParameters();
        if (redshiftDataService == null || parameters == null) {
            LOG.warnv("EventBridge Redshift target missing Redshift Data service or parameters: {0}", targetArn);
            return;
        }

        AwsArnUtils.Arn arn = AwsArnUtils.parse(targetArn);
        String fallbackRegion = regionResolver == null ? null : regionResolver.getRegion();
        String targetRegion = AwsArnUtils.regionOrDefault(targetArn, fallbackRegion);
        String ruleAccount = regionResolver != null && regionResolver.getAccountId() != null
                ? regionResolver.getAccountId()
                : arn.accountId();
        RedshiftDataTargetSubmitter.Statement statement = new RedshiftDataTargetSubmitter.Statement(
                parameters.getDatabase(), parameters.getDbUser(), parameters.getSecretManagerArn(),
                parameters.getSql(), parameters.getSqls(), parameters.getStatementName(), parameters.getWithEvent());
        // EventBridge assumes the target's role, so the role has to trust events.amazonaws.com.
        redshiftSubmitter.submit(targetArn, statement, target.getRoleArn(), ruleAccount, targetRegion,
                value -> resolveRedshiftParameter(value, eventJson),
                permissions -> redshiftTargetAuthorizer == null ? Optional.empty()
                        : redshiftTargetAuthorizer.refusal(EVENTS_PRINCIPAL, target.getRoleArn(), ruleAccount,
                                ruleArn, permissions));
    }

    private String resolveRedshiftParameter(String value, String eventJson) {
        if (value == null || !DYNAMIC_PARAMETER_PATH.matcher(value).matches()) {
            return value;
        }
        JsonNode node = extractNode(value, eventJson);
        if (node.isMissingNode()) {
            throw new AwsException("ValidationException", "Cannot resolve Redshift target path: " + value, 400);
        }
        if (node.isNull()) {
            throw new AwsException("ValidationException", "Redshift target path resolved to null: " + value, 400);
        }
        return node.isString() ? JsonNodes.asText(node) : node.toString();
    }

    /**
     * AWS maps an ECS target's (input-transformed) payload 1-to-1 onto the RunTask
     * {@code TaskOverride} structure. Floci's override model only carries
     * {@code containerOverrides}, so that member is parsed out and passed through; a
     * payload that isn't the input-transformed shape (no Input/InputPath/InputTransformer
     * configured) or isn't parseable as JSON launches the task without overrides, matching
     * the documented no-override case rather than failing the whole delivery.
     *
     * <p>As the role in its RoleArn ({@code asRole}), the RunTask is first decided as the same request signed by the
     * role would be ({@link #requireSent}), in the account of {@code ruleArn}'s rule, and refused as ECS refuses a
     * caller.
     */
    private void deliverToEcsRunTask(Target target, String payload, boolean inputOverridden, String region,
                                     String ruleArn, boolean asRole) {
        EcsParameters ecs = target.getEcsParameters();
        List<ContainerOverride> containerOverrides = List.of();
        if (inputOverridden) {
            try {
                containerOverrides = ecsJsonHandler.parseContainerOverrides(
                        objectMapper.readTree(payload).path("containerOverrides"));
            } catch (Exception e) {
                LOG.warnv("EventBridge ECS target {0} InputTransformer output is not a valid TaskOverride, "
                        + "launching without container overrides: {1}", target.getArn(), e.getMessage());
            }
        }
        RunTaskRequest request = EcsService.runTaskRequest(
                target.getArn(),
                ecs.getTaskDefinitionArn(),
                ecs.getTaskCount() != null ? ecs.getTaskCount() : 1,
                parseLaunchType(ecs.getLaunchType()),
                ecs.getGroup(),
                "eventbridge",
                containerOverrides,
                ecsNetworkConfiguration(ecs.getNetworkConfiguration()));
        request.setCapacityProviderStrategy(
                EcsJsonHandler.parseCapacityProviderStrategy(ecs.getCapacityProviderStrategy()));
        request.setPlatformVersion(ecs.getPlatformVersion());
        request.setReferenceId(ecs.getReferenceId());
        request.setEnableExecuteCommand(Boolean.TRUE.equals(ecs.getEnableExecuteCommand()));
        request.setEnableECSManagedTags(Boolean.TRUE.equals(ecs.getEnableECSManagedTags()));
        request.setPropagateTags(ecs.getPropagateTags());
        request.setTags(EcsJsonHandler.parseTagMap(ecs.getTags(), "Key", "Value"));
        if (asRole) {
            requireSent(target, ruleArn, ecsJsonHandler.runTaskRequestNode(request), region);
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
            LOG.warnv("EventBridge: unsupported ECS LaunchType: {0}", launchType);
            return null;
        }
    }

    private static io.floci.aws.services.ecs.model.NetworkConfiguration ecsNetworkConfiguration(
            io.floci.aws.services.eventbridge.model.NetworkConfiguration source) {
        if (source == null || source.getAwsvpcConfiguration() == null) {
            return null;
        }
        io.floci.aws.services.eventbridge.model.AwsVpcConfiguration sourceVpc = source.getAwsvpcConfiguration();
        io.floci.aws.services.ecs.model.AwsVpcConfiguration targetVpc =
                new io.floci.aws.services.ecs.model.AwsVpcConfiguration();
        targetVpc.setSubnets(sourceVpc.getSubnets());
        targetVpc.setSecurityGroups(sourceVpc.getSecurityGroups());
        targetVpc.setAssignPublicIp(sourceVpc.getAssignPublicIp());

        io.floci.aws.services.ecs.model.NetworkConfiguration target =
                new io.floci.aws.services.ecs.model.NetworkConfiguration();
        target.setAwsvpcConfiguration(targetVpc);
        return target;
    }

    String applyInputPath(String inputPath, String eventJson) {
        if (inputPath == null || "$".equals(inputPath)) {
            return eventJson;
        }
        String extracted = extractJsonPath(inputPath, eventJson);
        return extracted != null ? extracted : eventJson;
    }

    String applyInputTransformer(InputTransformer transformer, String eventJson) {
        String template = transformer.getInputTemplate();
        if (template == null) {
            return eventJson;
        }
        Map<String, JsonNode> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : transformer.getInputPathsMap().entrySet()) {
            resolved.put(e.getKey(), extractNode(e.getValue(), eventJson));
        }
        StringBuilder out = new StringBuilder(template.length() + 32);
        boolean inString = false;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '<') {
                int close = template.indexOf('>', i + 1);
                if (close >= 0) {
                    String name = template.substring(i + 1, close);
                    if (resolved.containsKey(name)) {
                        JsonNode node = resolved.get(name);
                        out.append(inString ? rawValue(node) : jsonValue(node));
                        i = close;
                        continue;
                    }
                }
                out.append(c);
                continue;
            }
            if (c == '"' && !isEscaped(template, i)) {
                inString = !inString;
            }
            out.append(c);
        }
        return out.toString();
    }

    // JSON representation for a value-position placeholder: strings quoted+escaped, objects/arrays/
    // numbers/bools literal JSON, missing/null empty.
    private String jsonValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        return node.toString();
    }

    // Raw value for a placeholder inside a quoted string: JSON-escaped, no surrounding quotes.
    private String rawValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        String raw = node.isValueNode() ? JsonNodes.asText(node) : node.toString();
        try {
            String quoted = objectMapper.writeValueAsString(raw); // "escaped"
            return quoted.substring(1, quoted.length() - 1);       // strip surrounding quotes
        } catch (Exception e) {
            LOG.warnv("Failed to JSON-escape raw template value ''{0}'': {1}", raw, e.getMessage());
            return raw;
        }
    }

    private static boolean isEscaped(String s, int i) {
        int backslashes = 0;
        for (int j = i - 1; j >= 0 && s.charAt(j) == '\\'; j--) {
            backslashes++;
        }
        return (backslashes & 1) == 1;
    }

    JsonNode extractNode(String jsonPath, String eventJson) {
        if (jsonPath == null || eventJson == null) {
            return MissingNode.getInstance();
        }
        try {
            return objectMapper.readTree(eventJson).at(toPointer(jsonPath));
        } catch (Exception e) {
            LOG.warnv("Failed to extract JSONPath {0}: {1}", jsonPath, e.getMessage());
            return MissingNode.getInstance();
        }
    }

    private static String toPointer(String jsonPath) {
        return (jsonPath.startsWith("$") ? jsonPath.substring(1) : jsonPath)
                .replace("~", "~0").replace("/", "~1")
                .replaceAll("\\[(\\d+)\\]", "/$1").replace('.', '/');
    }

    String extractJsonPath(String jsonPath, String eventJson) {
        JsonNode node = extractNode(jsonPath, eventJson);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.isString() ? JsonNodes.asText(node) : node.toString();
    }

    private Map<String, String> parametersFromBatchPayload(String payload) {
        Map<String, String> parameters = new LinkedHashMap<>();
        if (payload == null || payload.isBlank()) {
            return parameters;
        }
        try {
            JsonNode node = objectMapper.readTree(payload);
            JsonNode parametersNode = node.path("Parameters");
            if (parametersNode.isObject()) {
                parametersNode.properties().iterator().forEachRemaining(entry -> {
                    JsonNode value = entry.getValue();
                    parameters.put(entry.getKey(), value.isString() ? JsonNodes.asText(value) : value.toString());
                });
            }
        } catch (Exception e) {
            LOG.debugv("EventBridge Batch payload is not a JSON object with Parameters: {0}", e.getMessage());
        }
        return parameters;
    }

    // Failures are thrown, not just logged, so TargetDispatcher can retry the retryable ones and dead-letter the rest.
    private void deliverToApiDestination(Target target, String payload, String region) {
        if (eventBridgeService == null) {
            LOG.warnv("EventBridge API Destination target missing EventBridge service: {0}", target.getArn());
            return;
        }
        String arn = target.getArn();
        ApiDestination destination = eventBridgeService.findApiDestinationByArn(arn, region);
        if (destination == null) {
            throw new AwsException("ResourceNotFoundException", "API destination " + arn + " does not exist.", 400);
        }
        acquireRatePermit(destination);

        Connection connection = eventBridgeService.findConnectionByArn(destination.getConnectionArn(), region);

        String rawUrl = destination.getInvocationEndpoint();
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "API destination " + destination.getName() + " has no InvocationEndpoint.", 400);
        }

        HttpParameters httpParameters = target.getHttpParameters();
        JsonNode authNode = readAuthParameters(connection);
        ConnectionHttpParameters connectionParameters = invocationHttpParameters(authNode);

        // The connection's parameters are applied last so a target cannot override what the connection configures
        Map<String, String> queryParams = new LinkedHashMap<>();
        if (httpParameters != null && httpParameters.getQueryStringParameters() != null) {
            queryParams.putAll(httpParameters.getQueryStringParameters());
        }
        queryParams.putAll(connectionParameters.queryStringParameters());
        String resolvedUrl = appendQueryParameters(
                substitutePathParameters(rawUrl,
                        httpParameters != null ? httpParameters.getPathParameterValues() : null),
                queryParams);

        URI uri = parseDeliveryUri(resolvedUrl);

        Map<String, String> headers = new LinkedHashMap<>();
        if (httpParameters != null && httpParameters.getHeaderParameters() != null) {
            httpParameters.getHeaderParameters().forEach((name, value) -> putHeader(headers, name, value));
        }
        connectionParameters.headers().forEach((name, value) -> putHeader(headers, name, value));
        applyConnectionAuth(connection, authNode, headers);

        String method = destination.getHttpMethod() != null ? destination.getHttpMethod().toUpperCase() : "POST";
        boolean hasBody = "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method);
        if (hasBody && !containsHeader(headers, "Content-Type")) {
            headers.put("Content-Type", "application/json; charset=utf-8");
        }
        String body = hasBody
                ? mergeBodyParameters(payload, connectionParameters.bodyParameters())
                : null;

        HttpRequest request;
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(5));
            applyHeaders(requestBuilder, headers);
            requestBuilder.method(method, hasBody
                    ? HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)
                    : HttpRequest.BodyPublishers.noBody());
            request = requestBuilder.build();
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "The request to " + describe(uri)
                    + " is not valid (" + e.getClass().getSimpleName() + ").", 400);
        }

        HttpResponse<String> response = send(request, uri);
        LOG.debugv("API Destination {0} response status: {1}", destination.getName(), response.statusCode());
        requireSuccess(response.statusCode(), "API destination " + destination.getName(), uri);
    }

    private HttpResponse<String> send(HttpRequest request, URI uri) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("ServiceUnavailableException", "Interrupted while calling " + describe(uri), 503);
        } catch (IOException e) {
            throw new AwsException("ServiceUnavailableException", "Could not reach " + describe(uri) + ": "
                    + e.getClass().getSimpleName(), 503);
        }
    }

    // 429 and 5xx are retried by TargetDispatcher (THROTTLING / ERROR_FROM_TARGET); any other non-2xx is permanent
    private static void requireSuccess(int status, String what, URI uri) {
        if (status / 100 == 2) {
            return;
        }
        if (status == 429) {
            throw new AwsException("ThrottlingException", what + " was throttled by " + describe(uri), 429);
        }
        if (status >= 500) {
            throw new AwsException("ServiceUnavailableException",
                    what + " got HTTP " + status + " from " + describe(uri), 502);
        }
        throw new AwsException("InvalidParameterException",
                what + " got HTTP " + status + " from " + describe(uri), 400);
    }

    // Fixed one-second window per destination; an event over the limit is throttled and retried with backoff
    void acquireRatePermit(ApiDestination destination) {
        Integer limit = destination.getInvocationRateLimitPerSecond();
        if (limit == null) {
            return;
        }
        long nowSecond = Instant.now().getEpochSecond();
        // Windows of deleted or idle destinations would otherwise pile up, so stale ones are swept once the map grows
        if (rateWindows.size() > MAX_IDLE_RATE_WINDOWS) {
            rateWindows.values().removeIf(stale -> nowSecond - stale.second() > 1);
        }
        // The whole check-and-count runs inside compute, which is atomic per key and also against the sweep above,
        // so no delivery can keep counting on a window that was removed from the map
        boolean[] allowed = new boolean[1];
        rateWindows.compute(destination.getArn(), (key, current) -> {
            RateWindow window = current == null || current.second() != nowSecond ? new RateWindow(nowSecond, 0) : current;
            if (window.used() >= limit) {
                return window;
            }
            allowed[0] = true;
            return new RateWindow(nowSecond, window.used() + 1);
        });
        if (!allowed[0]) {
            throw new AwsException("ThrottlingException", "API destination " + destination.getName()
                    + " exceeded its InvocationRateLimitPerSecond of " + limit + ".", 429);
        }
    }

    private record RateWindow(long second, int used) {
    }

    // Only substitutes '*' inside the path: a user-supplied value must not be able to change the host, query or fragment.
    static String substitutePathParameters(String url, List<String> values) {
        if (values == null || values.isEmpty()) {
            return url;
        }
        int authorityStart = url.indexOf("://");
        int pathStart = authorityStart < 0 ? -1 : url.indexOf('/', authorityStart + 3);
        if (pathStart < 0) {
            return url;
        }
        int pathEnd = url.length();
        for (int i = pathStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '?' || c == '#') {
                pathEnd = i;
                break;
            }
        }
        StringBuilder path = new StringBuilder(url.substring(pathStart, pathEnd));
        int valueIndex = 0;
        int star = path.indexOf("*");
        while (star >= 0 && valueIndex < values.size()) {
            String value = values.get(valueIndex++);
            String encoded = value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
            path.replace(star, star + 1, encoded);
            star = path.indexOf("*", star + encoded.length());
        }
        return url.substring(0, pathStart) + path + url.substring(pathEnd);
    }

    static String appendQueryParameters(String url, Map<String, String> queryParams) {
        if (queryParams.isEmpty()) {
            return url;
        }
        // The query must precede any fragment, otherwise the parameters become part of the fragment and never reach the server
        int fragmentStart = url.indexOf('#');
        String base = fragmentStart < 0 ? url : url.substring(0, fragmentStart);
        String fragment = fragmentStart < 0 ? "" : url.substring(fragmentStart);
        StringBuilder sb = new StringBuilder(base);
        if (!base.contains("?")) {
            sb.append('?');
        } else if (!base.endsWith("?") && !base.endsWith("&")) {
            sb.append('&');
        }
        boolean first = true;
        for (Map.Entry<String, String> entry : queryParams.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.append(fragment).toString();
    }

    // Throws a permanent error when the URL is unsafe to call; its message never carries the URL, which may hold secrets
    private URI parseDeliveryUri(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "The resolved URL is not a valid URI.", 400);
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new AwsException("InvalidParameterException", "Unsupported URL scheme " + scheme + ".", 400);
        }
        String host = uri.getHost();
        if (host == null) {
            throw new AwsException("InvalidParameterException", "The resolved URL has no valid host.", 400);
        }
        try {
            SsrfProtection.rejectMetadataAddresses(InetAddress.getAllByName(host), host);
        } catch (UnknownHostException expected) {
            // httpClient.send reports the resolution failure itself. DNS is resolved again at send time,
            // so rebinding remains a residual risk: the JDK HttpClient cannot pin the address that was checked
        } catch (IOException e) {
            throw new AwsException("InvalidParameterException",
                    "Refusing to call " + describe(uri) + ": " + e.getMessage(), 400);
        }
        return uri;
    }

    private static String describe(URI uri) {
        String port = uri.getPort() >= 0 ? ":" + uri.getPort() : "";
        return uri.getScheme() + "://" + uri.getHost() + port + (uri.getRawPath() != null ? uri.getRawPath() : "");
    }

    private JsonNode readAuthParameters(Connection connection) {
        if (connection.getAuthParameters() == null) {
            return MissingNode.getInstance();
        }
        try {
            return objectMapper.readTree(connection.getAuthParameters());
        } catch (JacksonException e) {
            LOG.warnv("Failed to parse authParameters of connection {0}: {1}",
                    connection.getName(), e.getOriginalMessage());
            return MissingNode.getInstance();
        }
    }

    /**
     * The parameters a connection adds to a request it authorizes, with its authorization among the headers.
     * Callers apply them over their own: on a conflict, the connection's value wins.
     */
    public ConnectionHttpParameters connectionHttpParameters(String connectionArn, String region) {
        return connectionHttpParameters(eventBridgeService.findConnectionByArn(connectionArn, region));
    }

    public ConnectionHttpParameters connectionHttpParameters(Connection connection) {
        JsonNode authNode = readAuthParameters(connection);
        ConnectionHttpParameters parameters = invocationHttpParameters(authNode);
        applyConnectionAuth(connection, authNode, parameters.headers());
        return parameters;
    }

    /** What finds the connections a request names and the secret each one stores its credentials in, reading only. */
    public StoredResourceArns storedResourceArns() {
        return eventBridgeService;
    }

    private static ConnectionHttpParameters invocationHttpParameters(JsonNode authNode) {
        JsonNode invocationHttp = authNode.path("InvocationHttpParameters");
        return new ConnectionHttpParameters(readKeyValues(invocationHttp.path("HeaderParameters")),
                readKeyValues(invocationHttp.path("QueryStringParameters")),
                readKeyValues(invocationHttp.path("BodyParameters")));
    }

    public record ConnectionHttpParameters(Map<String, String> headers, Map<String, String> queryStringParameters,
                                           Map<String, String> bodyParameters) {
    }

    private static Map<String, String> readKeyValues(JsonNode params) {
        Map<String, String> result = new LinkedHashMap<>();
        for (JsonNode param : params) {
            String key = JsonNodes.asText(param.path("Key"), null);
            String value = JsonNodes.asText(param.path("Value"), null);
            if (key != null && value != null) {
                result.put(key, value);
            }
        }
        return result;
    }

    // Header names are case-insensitive: a later value replaces an earlier one that differs only by case
    private static void putHeader(Map<String, String> headers, String name, String value) {
        headers.keySet().removeIf(existing -> existing.equalsIgnoreCase(name));
        headers.put(name, value);
    }

    private static boolean containsHeader(Map<String, String> headers, String name) {
        return headers.keySet().stream().anyMatch(name::equalsIgnoreCase);
    }

    private static void applyHeaders(HttpRequest.Builder requestBuilder, Map<String, String> headers) {
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String name = header.getKey();
            if (RESTRICTED_HEADERS.contains(name.toLowerCase())) {
                LOG.debugv("API Destination header {0} is managed by the HTTP client; skipping", name);
                continue;
            }
            try {
                requestBuilder.header(name, header.getValue());
            } catch (IllegalArgumentException e) {
                LOG.warnv("API Destination header {0} is not valid; skipping", name);
            }
        }
    }

    private String mergeBodyParameters(String payload, Map<String, String> bodyParams) {
        String body = payload != null ? payload : "";
        if (bodyParams.isEmpty()) {
            return body;
        }
        try {
            JsonNode parsed = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
            if (!(parsed instanceof ObjectNode objectNode)) {
                LOG.debug("API Destination body is not a JSON object; connection BodyParameters not applied");
                return body;
            }
            bodyParams.forEach(objectNode::put);
            return objectMapper.writeValueAsString(objectNode);
        } catch (JacksonException e) {
            LOG.debugv("API Destination body is not JSON; connection BodyParameters not applied: {0}",
                    e.getOriginalMessage());
            return body;
        }
    }

    // Throws when the Connection needs an Authorization that cannot be obtained, so the event is never sent unauthenticated
    private void applyConnectionAuth(Connection connection, JsonNode authNode, Map<String, String> headers) {
        String authType = connection.getAuthorizationType();
        if (authType == null) {
            return;
        }
        switch (authType) {
            case "BASIC" -> {
                JsonNode basic = authNode.path("BasicAuthParameters");
                if (!basic.isMissingNode()) {
                    putHeader(headers, "Authorization", basicAuthorization(
                            JsonNodes.asText(basic.path("Username"), ""), JsonNodes.asText(basic.path("Password"), "")));
                }
            }
            case "API_KEY" -> {
                JsonNode apiKey = authNode.path("ApiKeyAuthParameters");
                String name = JsonNodes.asText(apiKey.path("ApiKeyName"), null);
                String value = JsonNodes.asText(apiKey.path("ApiKeyValue"), null);
                if (name != null && value != null) {
                    putHeader(headers, name, value);
                }
            }
            case "OAUTH_CLIENT_CREDENTIALS" ->
                    putHeader(headers, "Authorization", fetchOAuthAuthorization(authNode.path("OAuthParameters")));
            default -> LOG.warnv("Unsupported connection authorization type: {0}", authType);
        }
    }

    private static String basicAuthorization(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    // RFC 6749 client-credentials exchange; returns "<token_type> <access_token>" and throws when no token is obtained
    private String fetchOAuthAuthorization(JsonNode oauth) {
        String endpoint = JsonNodes.asText(oauth.path("AuthorizationEndpoint"), null);
        if (endpoint == null || endpoint.isBlank()) {
            throw new AwsException("InvalidParameterException", "The OAuth connection has no AuthorizationEndpoint.", 400);
        }
        JsonNode oauthHttp = oauth.path("OAuthHttpParameters");
        String method = JsonNodes.asText(oauth.path("HttpMethod"), "POST").toUpperCase();
        boolean hasBody = !"GET".equals(method);

        URI uri = parseDeliveryUri(appendQueryParameters(endpoint,
                readKeyValues(oauthHttp.path("QueryStringParameters"))));

        Map<String, String> headers = readKeyValues(oauthHttp.path("HeaderParameters"));
        if (!containsHeader(headers, "Authorization")) {
            JsonNode client = oauth.path("ClientParameters");
            headers.put("Authorization", basicAuthorization(
                    JsonNodes.asText(client.path("ClientID"), ""), JsonNodes.asText(client.path("ClientSecret"), "")));
        }
        if (hasBody && !containsHeader(headers, "Content-Type")) {
            headers.put("Content-Type", "application/x-www-form-urlencoded");
        }

        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.putAll(readKeyValues(oauthHttp.path("BodyParameters")));
        StringBuilder formBody = new StringBuilder();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (!formBody.isEmpty()) {
                formBody.append('&');
            }
            formBody.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }

        HttpRequest request;
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(5));
            applyHeaders(requestBuilder, headers);
            requestBuilder.method(method, hasBody
                    ? HttpRequest.BodyPublishers.ofString(formBody.toString(), StandardCharsets.UTF_8)
                    : HttpRequest.BodyPublishers.noBody());
            request = requestBuilder.build();
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "The OAuth token request to " + describe(uri)
                    + " is not valid (" + e.getClass().getSimpleName() + ").", 400);
        }

        HttpResponse<String> response = send(request, uri);
        requireSuccess(response.statusCode(), "The OAuth token request", uri);
        String accessToken;
        String tokenType;
        try {
            JsonNode token = objectMapper.readTree(response.body());
            accessToken = JsonNodes.asText(token.path("access_token"), null);
            tokenType = JsonNodes.asText(token.path("token_type"), "Bearer");
        } catch (JacksonException e) {
            throw new AwsException("InvalidParameterException",
                    "The OAuth token response from " + describe(uri) + " is not JSON.", 400);
        }
        if (accessToken == null || accessToken.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "The OAuth token response from " + describe(uri) + " has no access_token.", 400);
        }
        return tokenType + " " + accessToken;
    }
}
