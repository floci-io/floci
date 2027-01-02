package io.floci.aws.services.stepfunctions;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.PathNotFoundException;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.CsvParser;
import io.floci.aws.core.common.CustomResourceLiveness;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.JsonPaths;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.core.common.SdkModels;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.services.cloudformation.CloudFormationQueryHandler;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.eventbridge.EventBridgeHandler;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.eventbridge.EventBridgeInvoker.ConnectionHttpParameters;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaExecutorService;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.LambdaTargetResolver;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.rdsdata.RdsDataService;
import io.floci.aws.services.redshiftdata.RedshiftDataJsonHandler;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.scheduler.EcsTargetShape;
import io.floci.aws.services.scheduler.SchedulerController;
import io.floci.aws.services.scheduler.SchedulerService;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.sns.SnsJsonHandler;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import io.floci.aws.services.stepfunctions.StepFunctionsService.TokenTimeout;
import io.floci.aws.services.stepfunctions.StepFunctionsService.TokenWait;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.ExecutionCheckpoint;
import io.floci.aws.services.stepfunctions.model.ExecutionStatusSubscription;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.MapRun;
import io.floci.aws.services.stepfunctions.model.MockedResponseStep;
import io.floci.aws.services.stepfunctions.model.MockedTestCase;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.impl.NoStackTraceTimeoutException;
import io.vertx.core.net.SocketAddress;
import io.vertx.core.net.TrustOptions;
import io.vertx.ext.web.client.WebClientOptions;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.ext.web.client.HttpRequest;
import io.vertx.mutiny.ext.web.client.HttpResponse;
import io.vertx.mutiny.ext.web.client.WebClient;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

@ApplicationScoped
public class AslExecutor {

    /** AWS starts no child execution with an input over 256 KiB, batched or not. */
    private static final int MAX_BATCH_INPUT_BYTES = 256 * 1024;
    /** The guide's "hard limit of 1000 redrives of a given Map Run". */
    private static final int MAX_MAP_RUN_REDRIVES = 1000;
    private static final int ITEM_READER_MAX_ITEMS = 100_000_000;

    private enum MapItemsSource {
        DEFAULT,
        ITEM_READER_ARRAY,
        ITEM_READER_OBJECT
    }

    private record ResolvedMapItems(JsonNode items, MapItemsSource source) {
    }

    private record ActiveMockExecution(
            MockedTestCase testCase,
            Map<String, Integer> usedResponses) {

        private int nextResponseIndex(String stateName) {
            return usedResponses.merge(stateName, 1, Integer::sum) - 1;
        }
    }

    private record MockedTaskInvocation(List<MockedResponseStep> steps, int responseIndex) {
    }

    private static final Logger LOG = Logger.getLogger(AslExecutor.class);
    // How long a Task waits for its token, or for a .sync job to end, when the state declares no
    // TimeoutSeconds. AWS lets it run for a year; the emulator would rather free the worker thread.
    private static final int DEFAULT_TASK_TIMEOUT_SECONDS = 300;
    // AWS's hard quota on an Express execution, synchronous or not.
    private static final Duration EXPRESS_MAX_EXECUTION_TIME = Duration.ofMinutes(5);
    private static final Set<String> TERMINAL_STATUSES = Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "ABORTED");

    /**
     * AWS ends an execution once its history reaches this many events. The count is neither reset
     * nor offset: the event that ends the execution is number 25,000 itself, so the last event the
     * state machine produced is 24,999.
     */
    private static final int MAX_HISTORY_EVENTS = 25_000;
    private static final String HISTORY_EVENT_LIMIT_CAUSE =
            "The execution reached the maximum number of history events (" + MAX_HISTORY_EVENTS + ").";

    /** AWS wording, verified against us-east-1. */
    private static final String HTTP_TASK_USER_AGENT = "Amazon|StepFunctions|HttpInvoke|";

    /** The guide's "The TestState API can run for up to five minutes". */
    private static final int STATE_TEST_TIMEOUT_MINUTES = 5;

    private static final String NO_NEXT_STATE_CAUSE =
            "Failed to transition out of the state. The state does not point to a next state.";

    private static final int INLINE_MAP_MAX_CONCURRENCY = 40;
    private static final String TOLERANCE_EXCEEDED_ERROR = "States.ExceedToleratedFailureThreshold";
    /** The errors a catcher or retrier of {@code States.TaskFailed} does not take: it has to name them. */
    private static final Set<String> NOT_TASK_FAILURES =
            Set.of("States.Timeout", TOLERANCE_EXCEEDED_ERROR, "States.QueryEvaluationError");
    private static final int DISTRIBUTED_MAP_MAX_CONCURRENCY = 10_000;

    // How often a .sync integration (ecs:runTask, elasticmapreduce, emr-serverless, sagemaker, states:startExecution)
    // re-reads the job it waits on. The wait itself is bounded by the Task's TimeoutSeconds and the
    // execution's budget.
    private static final long SYNC_POLL_INTERVAL_MS = 100;

    // AWS caps the string input of States.Base64Encode/Base64Decode/Hash at 10,000 characters
    // (measured here in Unicode code points).
    private static final int INTRINSIC_MAX_INPUT_LENGTH = 10_000;
    // AWS refuses a States.ArrayRange result of more than 1,000 elements.
    private static final int ARRAY_RANGE_MAX_ELEMENTS = 1_000;
    // Must mirror the identical private set in JsonataEvaluator ($hash): both query languages
    // expose exactly these five algorithms, case-sensitively.
    private static final Set<String> HASH_ALGORITHMS =
            Set.of("MD5", "SHA-1", "SHA-256", "SHA-384", "SHA-512");

    private static final String QUERY_LANGUAGE_JSONATA = "JSONata";

    /**
     * A timestamp inside an {@code aws-sdk:} Task result is the SDK's ISO-8601 rendering of an
     * {@code Instant} — {@code 2026-08-28T20:34:59.712Z} — where the same field on the wire
     * response of the underlying API carries epoch seconds.
     */
    private static final DateTimeFormatter SDK_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Set<String> REDSHIFT_DATA_TIMESTAMPS = Set.of("CreatedAt", "UpdatedAt", "SessionTtl");

    private static final Set<String> HTTP_ALLOWED_METHODS = Set.of(
            "GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD");
    private static final Set<String> HTTP_FORBIDDEN_HEADERS = Set.of(
            "a-im",
            "accept-charset",
            "accept-datetime",
            "accept-encoding",
            "authorization",
            "cache-control",
            "connection",
            "content-encoding",
            "content-md5",
            "date",
            "expect",
            "forwarded",
            "from",
            "host",
            "http2-settings",
            "if-match",
            "if-modified-since",
            "if-none-match",
            "if-range",
            "if-unmodified-since",
            "max-forwards",
            "origin",
            "pragma",
            "proxy-authorization",
            "referer",
            "server",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "via",
            "warning");

    private final LambdaExecutorService lambdaExecutor;
    private final LambdaTargetResolver targetResolver;
    private final DynamoDbFacade dynamoDb;
    private final DynamoDbJsonHandler dynamoDbJsonHandler;
    private final SqsJsonHandler sqsJsonHandler;
    private final SnsJsonHandler snsJsonHandler;
    private final CloudFormationQueryHandler cloudFormationHandler;
    private final Ec2Service ec2Service;
    private final S3Service s3Service;
    private final EcsService ecsService;
    private final EcsJsonHandler ecsJsonHandler;
    private final EventBridgeHandler eventBridgeHandler;
    private final EventBridgeInvoker eventBridgeInvoker;
    private final SchedulerService schedulerService;
    private final SchedulerController schedulerController;
    private final RdsDataService rdsDataService;
    private final RedshiftDataJsonHandler redshiftDataHandler;
    private final ServiceRegistry serviceRegistry;
    private final LambdaTaskAuthorizer lambdaTaskAuthorizer;
    private final ObjectMapper objectMapper;
    private final Configuration jsonPathConfiguration;
    private final JsonataEvaluator jsonataEvaluator;
    private final Instance<StepFunctionsService> sfnService;
    private final WebClient webClient;
    private final HostResolver hostResolver;
    private final ApiGatewayTaskInvoker apiGatewayTaskInvoker;
    private final EmrTaskInvoker emrTaskInvoker;
    private final EmrServerlessTaskInvoker emrServerlessTaskInvoker;
    private final SageMakerTaskInvoker sageMakerTaskInvoker;
    private final SdkManagementTaskInvoker sdkManagementTaskInvoker;
    private final SdkActionTaskInvoker sdkActionTaskInvoker;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final PassedRoleLookups passedRoleLookups;
    private final NestedTaskCredentials nestedTaskCredentials;
    private final CustomResourceLiveness customResourceLiveness;
    private final Clock clock;
    private final Sleeper sleeper;
    private final NestedWaiter nestedWaiter;
    // Null in production, where the ceiling comes from the Step Functions config. Tests pin it.
    private final Integer maxWaitSecondsOverride;
    private final Duration expressMaxExecutionTime;
    // The monotonic clock every execution and task deadline is measured on. Tests move it forward.
    private final LongSupplier nanoTime;
    private final Map<String, ActiveMockExecution> activeMocks = new ConcurrentHashMap<>();
    private final Set<ExecutionStatusSubscription> nestedWaits = new HashSet<>();
    private long nestedWaitGeneration;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sfn-executor");
        t.setDaemon(true);
        return t;
    });
    // HTTP Task host lookups. The system resolver may ignore interruption, so a lookup that outlasts its task keeps
    // its thread; this pool bounds how many can, apart from the workers other services use, and idle threads exit.
    private final ThreadPoolExecutor hostLookups = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), r -> {
        Thread t = new Thread(r, "sfn-http-host-lookup");
        t.setDaemon(true);
        return t;
    });

    @Inject
    public AslExecutor(LambdaExecutorService lambdaExecutor, LambdaTargetResolver targetResolver,
                       DynamoDbFacade dynamoDb, DynamoDbJsonHandler dynamoDbJsonHandler,
                       SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                       CloudFormationQueryHandler cloudFormationHandler,
                       Ec2Service ec2Service, S3Service s3Service,
                       EcsService ecsService, EcsJsonHandler ecsJsonHandler,
                       EventBridgeHandler eventBridgeHandler, SchedulerService schedulerService,
                       SchedulerController schedulerController, RdsDataService rdsDataService,
                       ObjectMapper objectMapper, JsonataEvaluator jsonataEvaluator,
                       Instance<StepFunctionsService> sfnService, EmulatorConfig config, Vertx vertx,
                       CustomResourceLiveness customResourceLiveness, RedshiftDataJsonHandler redshiftDataHandler,
                       ServiceRegistry serviceRegistry, NestedTaskCredentials nestedTaskCredentials,
                       LambdaTaskAuthorizer lambdaTaskAuthorizer, ApiGatewayTaskInvoker apiGatewayTaskInvoker,
                       EmrTaskInvoker emrTaskInvoker, EmrServerlessTaskInvoker emrServerlessTaskInvoker,
                       SageMakerTaskInvoker sageMakerTaskInvoker,
                       SdkManagementTaskInvoker sdkManagementTaskInvoker, SdkActionTaskInvoker sdkActionTaskInvoker,
                       EventBridgeInvoker eventBridgeInvoker, RegionResolver regionResolver,
                       PassedRoleLookups passedRoleLookups) {
        this(lambdaExecutor, targetResolver, dynamoDb, dynamoDbJsonHandler,
                sqsJsonHandler, snsJsonHandler, cloudFormationHandler,
                ec2Service, s3Service, ecsService, ecsJsonHandler,
                eventBridgeHandler, schedulerService, schedulerController, rdsDataService,
                objectMapper, jsonataEvaluator, sfnService, config, vertx, customResourceLiveness,
                Clock.systemUTC(), TimeUnit.NANOSECONDS::sleep, null, redshiftDataHandler, serviceRegistry,
                nestedTaskCredentials, lambdaTaskAuthorizer, null, null, apiGatewayTaskInvoker, emrTaskInvoker,
                emrServerlessTaskInvoker, sageMakerTaskInvoker, sdkManagementTaskInvoker, sdkActionTaskInvoker, null,
                eventBridgeInvoker, regionResolver, passedRoleLookups, InetAddress::getAllByName);
    }

    AslExecutor(LambdaExecutorService lambdaExecutor, LambdaTargetResolver targetResolver,
                DynamoDbFacade dynamoDb, DynamoDbJsonHandler dynamoDbJsonHandler,
                SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                CloudFormationQueryHandler cloudFormationHandler,
                Ec2Service ec2Service, S3Service s3Service,
                EcsService ecsService, EcsJsonHandler ecsJsonHandler,
                EventBridgeHandler eventBridgeHandler, SchedulerService schedulerService,
                SchedulerController schedulerController, RdsDataService rdsDataService,
                ObjectMapper objectMapper, JsonataEvaluator jsonataEvaluator,
                Instance<StepFunctionsService> sfnService, EmulatorConfig config, Vertx vertx,
                CustomResourceLiveness customResourceLiveness,
                Clock clock, Sleeper sleeper, Integer maxWaitSecondsOverride,
                RedshiftDataJsonHandler redshiftDataHandler, ServiceRegistry serviceRegistry,
                NestedTaskCredentials nestedTaskCredentials, LambdaTaskAuthorizer lambdaTaskAuthorizer,
                Duration expressMaxExecutionTimeOverride, LongSupplier nanoTimeOverride,
                ApiGatewayTaskInvoker apiGatewayTaskInvoker, EmrTaskInvoker emrTaskInvoker,
                EmrServerlessTaskInvoker emrServerlessTaskInvoker, SageMakerTaskInvoker sageMakerTaskInvoker,
                SdkManagementTaskInvoker sdkManagementTaskInvoker, SdkActionTaskInvoker sdkActionTaskInvoker,
                NestedWaiter nestedWaiter, EventBridgeInvoker eventBridgeInvoker, RegionResolver regionResolver,
                PassedRoleLookups passedRoleLookups, HostResolver hostResolver) {
        this.apiGatewayTaskInvoker = apiGatewayTaskInvoker;
        this.passedRoleLookups = passedRoleLookups;
        this.emrTaskInvoker = emrTaskInvoker;
        this.emrServerlessTaskInvoker = emrServerlessTaskInvoker;
        this.sageMakerTaskInvoker = sageMakerTaskInvoker;
        this.sdkManagementTaskInvoker = sdkManagementTaskInvoker;
        this.sdkActionTaskInvoker = sdkActionTaskInvoker;
        this.nestedTaskCredentials = nestedTaskCredentials;
        this.serviceRegistry = serviceRegistry;
        this.lambdaTaskAuthorizer = lambdaTaskAuthorizer;
        this.customResourceLiveness = customResourceLiveness;
        this.redshiftDataHandler = redshiftDataHandler;
        this.lambdaExecutor = lambdaExecutor;
        this.targetResolver = targetResolver;
        this.dynamoDb = dynamoDb;
        this.dynamoDbJsonHandler = dynamoDbJsonHandler;
        this.sqsJsonHandler = sqsJsonHandler;
        this.snsJsonHandler = snsJsonHandler;
        this.cloudFormationHandler = cloudFormationHandler;
        this.ec2Service = ec2Service;
        this.s3Service = s3Service;
        this.ecsService = ecsService;
        this.ecsJsonHandler = ecsJsonHandler;
        this.eventBridgeHandler = eventBridgeHandler;
        this.eventBridgeInvoker = eventBridgeInvoker;
        this.schedulerService = schedulerService;
        this.schedulerController = schedulerController;
        this.rdsDataService = rdsDataService;
        this.objectMapper = objectMapper;
        this.jsonPathConfiguration = objectMapper == null ? null : JsonPaths.configuration(objectMapper);
        this.jsonataEvaluator = jsonataEvaluator;
        this.sfnService = sfnService;
        this.config = config;
        // Built without one, as by the constructors kept for tests, it reads the configuration's default Region, as
        // the injected resolver does.
        this.regionResolver = regionResolver != null || config == null
                ? regionResolver
                : new RegionResolver(config.defaultRegion(), config.defaultAccountId());
        this.clock = clock;
        this.sleeper = sleeper;
        this.nestedWaiter = nestedWaiter != null ? nestedWaiter : ExecutionStatusSubscription::awaitChange;
        this.maxWaitSecondsOverride = maxWaitSecondsOverride;
        this.nanoTime = nanoTimeOverride != null ? nanoTimeOverride : System::nanoTime;
        this.expressMaxExecutionTime = expressMaxExecutionTimeOverride != null
                ? expressMaxExecutionTimeOverride
                : EXPRESS_MAX_EXECUTION_TIME;
        this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver");
        hostLookups.allowCoreThreadTimeOut(true);
        if (vertx != null) {
            HttpClientOptions options = new HttpClientOptions();
            // The JVM's factory gives a single trust manager, for X.509. Host names are still checked.
            ContainerCaBundle.trustManagers(config)
                    .ifPresent(managers -> options.setTrustOptions(TrustOptions.wrap(managers[0])));
            this.webClient = WebClient.wrap(vertx.createHttpClient(options),
                    new WebClientOptions().setFollowRedirects(false));
        } else {
            webClient = null;
        }
    }

    // Kept for tests that do not exercise the Redshift Data API integration.
    AslExecutor(LambdaExecutorService lambdaExecutor, LambdaTargetResolver targetResolver,
                DynamoDbFacade dynamoDb, DynamoDbJsonHandler dynamoDbJsonHandler,
                SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                CloudFormationQueryHandler cloudFormationHandler,
                Ec2Service ec2Service, S3Service s3Service,
                EcsService ecsService, EcsJsonHandler ecsJsonHandler,
                EventBridgeHandler eventBridgeHandler, SchedulerService schedulerService,
                SchedulerController schedulerController, RdsDataService rdsDataService,
                ObjectMapper objectMapper, JsonataEvaluator jsonataEvaluator,
                Instance<StepFunctionsService> sfnService, EmulatorConfig config, Vertx vertx,
                CustomResourceLiveness customResourceLiveness) {
        this(lambdaExecutor, targetResolver, dynamoDb, dynamoDbJsonHandler,
                sqsJsonHandler, snsJsonHandler, cloudFormationHandler,
                ec2Service, s3Service, ecsService, ecsJsonHandler,
                eventBridgeHandler, schedulerService, schedulerController, rdsDataService,
                objectMapper, jsonataEvaluator, sfnService, config, vertx, customResourceLiveness,
                Clock.systemUTC(), TimeUnit.NANOSECONDS::sleep, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, InetAddress::getAllByName);
    }

    // Kept for tests that do not exercise the Redshift Data API integration.
    AslExecutor(LambdaExecutorService lambdaExecutor, LambdaTargetResolver targetResolver,
                DynamoDbFacade dynamoDb, DynamoDbJsonHandler dynamoDbJsonHandler,
                SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                CloudFormationQueryHandler cloudFormationHandler,
                Ec2Service ec2Service, S3Service s3Service,
                EcsService ecsService, EcsJsonHandler ecsJsonHandler,
                EventBridgeHandler eventBridgeHandler, SchedulerService schedulerService,
                SchedulerController schedulerController, RdsDataService rdsDataService,
                ObjectMapper objectMapper, JsonataEvaluator jsonataEvaluator,
                Instance<StepFunctionsService> sfnService, EmulatorConfig config, Vertx vertx,
                CustomResourceLiveness customResourceLiveness,
                Clock clock, Sleeper sleeper, Integer maxWaitSecondsOverride) {
        this(lambdaExecutor, targetResolver, dynamoDb, dynamoDbJsonHandler,
                sqsJsonHandler, snsJsonHandler, cloudFormationHandler,
                ec2Service, s3Service, ecsService, ecsJsonHandler,
                eventBridgeHandler, schedulerService, schedulerController, rdsDataService,
                objectMapper, jsonataEvaluator, sfnService, config, vertx, customResourceLiveness,
                clock, sleeper, maxWaitSecondsOverride, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, InetAddress::getAllByName);
    }

    AslExecutor(LambdaExecutorService lambdaExecutor, LambdaFunctionStore functionStore,
                DynamoDbFacade dynamoDb, DynamoDbJsonHandler dynamoDbJsonHandler,
                SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                CloudFormationQueryHandler cloudFormationHandler,
                Ec2Service ec2Service, S3Service s3Service,
                EcsService ecsService, EcsJsonHandler ecsJsonHandler,
                EventBridgeHandler eventBridgeHandler, SchedulerService schedulerService,
                SchedulerController schedulerController,
                ObjectMapper objectMapper, JsonataEvaluator jsonataEvaluator,
                Instance<StepFunctionsService> sfnService, EmulatorConfig config, Vertx vertx,
                CustomResourceLiveness customResourceLiveness,
                Clock clock, Sleeper sleeper, Integer maxWaitSecondsOverride) {
        this(lambdaExecutor, new LambdaTargetResolver(functionStore, null), dynamoDb, dynamoDbJsonHandler,
                sqsJsonHandler, snsJsonHandler, cloudFormationHandler, ec2Service, s3Service,
                ecsService, ecsJsonHandler, eventBridgeHandler, schedulerService,
                schedulerController, null, objectMapper, jsonataEvaluator, sfnService, config,
                vertx, customResourceLiveness, clock, sleeper, maxWaitSecondsOverride);
    }

    /** Test seam paired with the monotonic clock for nested deadline and cut coordination. */
    @FunctionalInterface
    interface NestedWaiter {
        void awaitChange(ExecutionStatusSubscription subscription, long observed, long timeoutNanos)
                throws InterruptedException;
    }

    /** Test seam: lets Wait states be exercised without real time passing. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    /** Test seam: resolves an HTTP Task's {@code ApiEndpoint} host without external DNS. */
    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    AslExecutor(LambdaExecutorService lambdaExecutor, LambdaFunctionStore functionStore,
                DynamoDbFacade dynamoDb, DynamoDbJsonHandler dynamoDbJsonHandler,
                SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                CloudFormationQueryHandler cloudFormationHandler,
                Ec2Service ec2Service, S3Service s3Service,
                EcsService ecsService, EcsJsonHandler ecsJsonHandler,
                EventBridgeHandler eventBridgeHandler, SchedulerService schedulerService,
                SchedulerController schedulerController,
                ObjectMapper objectMapper, JsonataEvaluator jsonataEvaluator,
                Instance<StepFunctionsService> sfnService, EmulatorConfig config, Vertx vertx,
                CustomResourceLiveness customResourceLiveness) {
        this(lambdaExecutor, new LambdaTargetResolver(functionStore, null), dynamoDb, dynamoDbJsonHandler,
                sqsJsonHandler, snsJsonHandler, cloudFormationHandler, ec2Service, s3Service,
                ecsService, ecsJsonHandler, eventBridgeHandler, schedulerService,
                schedulerController, null, objectMapper, jsonataEvaluator, sfnService, config,
                vertx, customResourceLiveness);
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
        hostLookups.shutdownNow();
    }

    /**
     * Launches execution asynchronously. Calls onUpdate when execution status changes.
     */
    public void executeAsync(StateMachine sm, Execution exec, List<HistoryEvent> history,
                             BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        executeAsync(sm, exec, history, null, onUpdate);
    }

    /**
     * Variant of {@link #executeAsync(StateMachine, Execution, List, BiConsumer)} that runs the
     * execution with a mock test case: Task states named in the test case return their mocked
     * response instead of calling the integrated service.
     */
    public void executeAsync(StateMachine sm, Execution exec, List<HistoryEvent> history,
                             MockedTestCase mockedTestCase,
                             BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        executeAsync(sm, exec, history, mockedTestCase, DataKeyRenewal.NONE, onUpdate);
    }

    /**
     * Variant of {@link #executeAsync(StateMachine, Execution, List, MockedTestCase, BiConsumer)} for an execution
     * whose start asked KMS for a data key, which it asks for again as {@code dataKey} says.
     */
    public void executeAsync(StateMachine sm, Execution exec, List<HistoryEvent> history,
                             MockedTestCase mockedTestCase, DataKeyRenewal dataKey,
                             BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        // The start was granted its data key just before handing the execution over, so a worker
        // that starts late still asks again once the period has passed since then.
        executeAsync(sm, exec, history, mockedTestCase, dataKey, nanoTime.getAsLong(), onUpdate);
    }

    /**
     * Runs a redriven execution from where its checkpoint says it had come to. RedriveExecution declares no KMS
     * error, so the redrive itself asks for no data key and the execution does before its first state.
     */
    void redriveAsync(StateMachine sm, Execution exec, List<HistoryEvent> history, MockedTestCase mockedTestCase,
                      DataKeyRenewal dataKey, BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        executeAsync(sm, exec, history, mockedTestCase, dataKey,
                nanoTime.getAsLong() - dataKey.reusePeriod().toNanos(), onUpdate);
    }

    private void executeAsync(StateMachine sm, Execution exec, List<HistoryEvent> history,
                              MockedTestCase mockedTestCase, DataKeyRenewal dataKey, long dataKeyGrantedAtNanos,
                              BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        registerMocks(exec, mockedTestCase);
        // An Express execution has the same maximum execution time however it was started; a
        // Standard one is allowed a year, which the emulator does not enforce.
        long maxExecutionDeadlineNanos = "EXPRESS".equals(sm.getType())
                ? nanoTime.getAsLong() + expressMaxExecutionTime.toNanos()
                : Long.MAX_VALUE;
        executor.submit(() -> {
            try {
                runUnderExecutionAccount(sm, () -> doExecute(sm, exec, history, dataKey, dataKeyGrantedAtNanos,
                        onUpdate, maxExecutionDeadlineNanos));
            } catch (RuntimeException | Error e) {
                // submit() parks whatever the task throws in a Future nobody reads, so without this
                // the worker dies silently. doExecute has already published the terminal status by
                // now; this is the only place the stack trace of what killed it reaches the log.
                LOG.errorv(e, "ASL execution worker failed for {0}", exec.getExecutionArn());
            }
        });
    }

    /**
     * Runs execution synchronously on the calling thread. Blocks until the execution completes.
     */
    public void executeSync(StateMachine sm, Execution exec, List<HistoryEvent> history,
                            BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        executeSync(sm, exec, history, null, onUpdate);
    }

    /**
     * Variant of {@link #executeSync(StateMachine, Execution, List, BiConsumer)} that runs the
     * execution with a mock test case.
     */
    public void executeSync(StateMachine sm, Execution exec, List<HistoryEvent> history,
                            MockedTestCase mockedTestCase,
                            BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        executeSync(sm, exec, history, mockedTestCase, DataKeyRenewal.NONE, onUpdate);
    }

    /**
     * Variant of {@link #executeSync(StateMachine, Execution, List, MockedTestCase, BiConsumer)} for an execution
     * whose start asked KMS for a data key, which it asks for again as {@code dataKey} says.
     */
    public void executeSync(StateMachine sm, Execution exec, List<HistoryEvent> history,
                            MockedTestCase mockedTestCase, DataKeyRenewal dataKey,
                            BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        registerMocks(exec, mockedTestCase);
        long dataKeyGrantedAtNanos = nanoTime.getAsLong();
        // The execution itself ends at this deadline, as it does at its TimeoutSeconds, so it runs
        // no further state once the caller has been answered TIMED_OUT.
        long maxExecutionDeadlineNanos = nanoTime.getAsLong() + expressMaxExecutionTime.toNanos();
        try {
            Future<?> f = executor.submit(() -> runUnderExecutionAccount(sm, () -> doExecute(sm, exec, history,
                    dataKey, dataKeyGrantedAtNanos, onUpdate, maxExecutionDeadlineNanos)));
            f.get(maxExecutionDeadlineNanos - nanoTime.getAsLong(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            answerTimedOutUnlessEnded(exec, history, onUpdate);
        } catch (Exception e) {
            LOG.warnv("Sync execution wait failed for {0}: {1}", exec.getExecutionArn(), e.getMessage());
        }
    }

    /**
     * Answers a synchronous caller whose wait ran out. The worker ends itself at the same deadline;
     * this publishes TIMED_OUT when it has not yet, and never replaces an outcome the worker already
     * published.
     */
    void answerTimedOutUnlessEnded(Execution exec, List<HistoryEvent> history,
                                   BiConsumer<Execution, List<HistoryEvent>> onUpdate) {
        synchronized (exec) {
            if (hasEnded(exec)) {
                return;
            }
            exec.setStopDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
            exec.setStatus("TIMED_OUT");
        }
        onUpdate.accept(exec, history);
    }

    /**
     * Runs {@code body} on this worker thread under a CDI request scope whose account and region
     * are encoded in the state machine ARN, so service integrations (Lambda, DynamoDB,
     * SQS, ECS, …) and the execution-store writes resolve to the execution's account rather
     * than the configured default. Without this, an execution started under account B would
     * have its integrations run against account A's resources.
     *
     * <p>Mirrors {@code CurEmissionScheduler#runUnderAccount}. Falls back to running the body
     * directly when Arc is not running (e.g. plain unit tests that construct AslExecutor
     * without a CDI container).
     */
    private void runUnderExecutionAccount(StateMachine sm, Runnable body) {
        try {
            callUnderExecutionAccount(sm, () -> {
                body.run();
                return null;
            });
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            // A Runnable cannot throw a checked exception, so this is unreachable in practice;
            // wrap defensively to preserve the void signature.
            throw new RuntimeException(e);
        }
    }

    /**
     * Callable variant of {@link #runUnderExecutionAccount} that returns the body's result. Used to
     * run Parallel branches on their own worker threads under the execution's account: the request
     * scope (and thus {@link RequestContext}) is thread-bound, so a branch submitted to the executor
     * pool would otherwise run with no active scope and resolve its Task integrations against the
     * default account and region instead of the execution's. Each branch thread therefore activates its own
     * scope here, mirroring how {@link #executeAsync}/{@link #executeSync} wrap {@code doExecute}.
     * Delegates to {@link RequestScopes#callAsChecked}, which restores a previously active scope's
     * account and region so a reused thread does not keep the execution's scope.
     */
    private <T> T callUnderExecutionAccount(StateMachine sm, Callable<T> body) throws Exception {
        String accountId = AwsArnUtils.accountOrDefault(sm.getStateMachineArn(), null);
        String region = AwsArnUtils.regionOrDefault(sm.getStateMachineArn(), null);
        return RequestScopes.callAsChecked(accountId == null || accountId.isBlank() ? null : accountId, region, body);
    }

    private void doExecute(StateMachine sm, Execution exec, List<HistoryEvent> history, DataKeyRenewal dataKey,
                           long dataKeyGrantedAtNanos, BiConsumer<Execution, List<HistoryEvent>> onUpdate,
                           long maxExecutionDeadlineNanos) {
        ExecutionCheckpoint checkpoint = exec.getCheckpoint() != null
                ? exec.getCheckpoint() : new ExecutionCheckpoint();
        HistoryChain chain = HistoryChain.of(history, dataKey, dataKeyGrantedAtNanos, checkpoint,
                exec.getRedriveCount() > 0 ? history.size() : 0L);
        ActiveMockExecution mocks = activeMocks.get(exec.getExecutionArn());
        long executionDeadlineNanos = maxExecutionDeadlineNanos;
        try {
            JsonNode definition = objectMapper.readTree(sm.getDefinition());
            JsonNode states = definition.path("States");
            String startAt = JsonNodes.asText(definition.path("StartAt"));
            String topLevelQueryLanguage = JsonNodes.asText(definition.path("QueryLanguage"), "JSONPath");
            JsonNode currentInput = parseInput(exec.getInput());
            // The state machine's total budget, computed once so every state measures against the
            // same instant: the earlier of its TimeoutSeconds and the maximum execution time its
            // workflow type allows. Long.MAX_VALUE stands for neither.
            int timeoutSeconds = JsonNodes.asInt(definition.path("TimeoutSeconds"), 0);
            if (timeoutSeconds > 0) {
                executionDeadlineNanos = Math.min(
                        nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(timeoutSeconds), maxExecutionDeadlineNanos);
            }
            JsonNode execContext = buildContext(exec, sm);
            // Execution-scoped JSONata variables (the Assign field). Mutated in place as states
            // assign, so later states observe earlier assignments.
            ObjectNode variables = objectMapper.createObjectNode();

            ExecutionCheckpoint.Position start = chain.begin(startAt, currentInput, variables);
            restoreVariables(variables, start);
            currentInput = start.input();
            String currentStateName = start.state();
            while (currentStateName != null && !abortedByCaller(exec)) {
                if (nanoTime.getAsLong() >= executionDeadlineNanos) {
                    throw new ExecutionTimedOutException();
                }
                JsonNode stateDef = states.path(currentStateName);
                if (stateDef.isMissingNode()) {
                    throw new RuntimeException("State not found: " + currentStateName);
                }

                StateResult stateResult;
                try {
                    stateResult = runState(chain, currentStateName, stateDef, currentInput, sm,
                            topLevelQueryLanguage, execContext, variables, executionDeadlineNanos);
                } catch (FailStateException e) {
                    // A failure that came back after the deadline, like a late success, ends the
                    // execution as timed out.
                    if (nanoTime.getAsLong() >= executionDeadlineNanos) {
                        throw new ExecutionTimedOutException();
                    }
                    failExecution(exec, chain, e);
                    onUpdate.accept(exec, history);
                    return;
                }
                currentInput = stateResult.output();
                currentStateName = stateResult.nextState();
            }
            // A last state that outran the deadline, such as an integration call that does not
            // watch it, ends the execution as timed out rather than succeeded.
            if (nanoTime.getAsLong() >= executionDeadlineNanos) {
                throw new ExecutionTimedOutException();
            }
            // The execution's output is recorded with the data key too.
            try {
                renewDataKey(chain);
            } catch (FailStateException e) {
                failExecution(exec, chain, e);
                onUpdate.accept(exec, history);
                return;
            }

            succeedExecution(exec, chain, currentInput);
            onUpdate.accept(exec, history);

        } catch (ExecutionTimedOutException e) {
            timeOutExecution(exec, chain);
            onUpdate.accept(exec, history);
        } catch (ExecutionAbortedException e) {
            // StopExecution already wrote ABORTED and sealed the history; the worker only stops.
            onUpdate.accept(exec, history);
        } catch (Exception e) {
            if (nanoTime.getAsLong() >= executionDeadlineNanos) {
                // Past the deadline the execution has timed out, whatever broke on the way there.
                timeOutExecution(exec, chain);
                onUpdate.accept(exec, history);
                return;
            }
            LOG.warnv("ASL execution failed for {0}: {1}", exec.getExecutionArn(), e.getMessage());
            // This path previously set only the status, leaving error and cause null forever on an
            // execution DescribeExecution reports as FAILED.
            failExecution(exec, chain, "States.Runtime",
                    e.getMessage() != null ? e.getMessage() : "Unknown error");
            onUpdate.accept(exec, history);
        } catch (Error e) {
            // An Error is not a state failure: it says the runtime itself is broken, and no retry
            // of the state machine can get past it. Publishing the same terminal FAILED an
            // exception produces is what keeps DescribeExecution from reporting RUNNING forever,
            // and the rethrow keeps the Error itself from being swallowed here. The cause carries
            // toString() rather than getMessage(), because an Error's message is often null and
            // the type name is the whole diagnostic.
            failExecution(exec, chain, "States.Runtime", e.toString());
            onUpdate.accept(exec, history);
            throw e;
        } finally {
            // A redrive may have put its own in place while this worker was still inside a state.
            activeMocks.computeIfPresent(exec.getExecutionArn(), (arn, active) -> active == mocks ? null : active);
        }
    }

    private StateResult runState(HistoryChain chain, String name, JsonNode stateDef, JsonNode input,
                                 StateMachine sm, String topLevelQueryLanguage, JsonNode context,
                                 ObjectNode variables, long executionDeadlineNanos) throws Exception {
        renewDataKey(chain);
        String type = JsonNodes.asText(stateDef.path("Type"));
        ExecutionCheckpoint.Position position = chain.checkpoint().getPosition();
        long enteredEventId;
        if (position != null && position.isEntered()) {
            // The state a redrive goes on in was entered before it, and AWS records no second Entered event.
            enteredEventId = position.enteredEventId();
            chain.resumeState(type);
        } else {
            enteredEventId = chain.publishStateEntered(type, stateEnteredEventType(type),
                    Map.of("name", name, "input", input.toString(), "inputDetails", Map.of("truncated", false)));
        }
        try {
            return runEnteredState(chain, name, enteredEventId, type, stateDef, input, sm, topLevelQueryLanguage,
                    context, variables, executionDeadlineNanos);
        } finally {
            // A state that ends by throwing publishes no Exited event, so the chain leaves it here.
            chain.leaveState();
        }
    }

    /**
     * Asks for the execution's data key again when it falls due, before the state's input is recorded with it. A
     * refusal fails the execution with {@code States.Runtime}, which no Retry, Catch or Map failure tolerance takes:
     * the guide says a running execution fails once its key is disabled, and names no error for it, and
     * {@code States.Runtime} is the one it gives as "An execution failed due to some exception that it couldn't
     * process".
     */
    private void renewDataKey(HistoryChain chain) {
        try {
            chain.renewDataKeyIfDue(nanoTime.getAsLong());
        } catch (AwsException e) {
            throw FailStateException.keyRefused(e);
        }
    }

    private StateResult runEnteredState(HistoryChain chain, String name, long enteredEventId, String type,
                                        JsonNode stateDef, JsonNode input, StateMachine sm,
                                        String topLevelQueryLanguage, JsonNode context, ObjectNode variables,
                                        long executionDeadlineNanos) throws Exception {
        // JSONPath states read and Assign workflow variables through JSONPATH_SCOPE (see there).
        JsonPathScope previousScope = JSONPATH_SCOPE.get();
        JsonPathScope scope = isJsonata(stateDef, topLevelQueryLanguage) ? null
                : new JsonPathScope(variables, context, objectMapper.createObjectNode());
        JSONPATH_SCOPE.set(scope);
        try {
            StateResult result = runEnteredStateBody(chain, name, enteredEventId, type, stateDef, input, sm,
                    topLevelQueryLanguage, context, variables, executionDeadlineNanos);
            if (scope != null) {
                variables.setAll(scope.pendingAssignments());
            }
            return result;
        } finally {
            restoreJsonPathScope(previousScope);
        }
    }

    private StateResult runEnteredStateBody(HistoryChain chain, String name, long enteredEventId, String type,
                                            JsonNode stateDef, JsonNode input, StateMachine sm,
                                            String topLevelQueryLanguage, JsonNode context, ObjectNode variables,
                                            long executionDeadlineNanos) throws Exception {
        updateStateContext(context, name);
        boolean jsonata = isJsonata(stateDef, topLevelQueryLanguage);
        StateResult result;
        try {
            result = executeStateWithRetry(name, enteredEventId, type, stateDef, input, chain, sm, jsonata,
                    topLevelQueryLanguage, context, variables, executionDeadlineNanos);
            if ("Succeed".equals(type) || JsonNodes.asBoolean(stateDef.path("End"), false)) {
                result = new StateResult(result.output(), null);
            }
        } catch (FailStateException failure) {
            long beforeFailed = chain.lastEventId();
            publishStateFailedEvent(chain, type, failure);
            try {
                result = handleCatch(stateDef, input, failure, jsonata, context, variables);
            } catch (FailStateException catchClauseFailure) {
                // AWS reports a failure inside the Catch clause itself, and no later clause catches
                // it. The clause's EvaluationFailed is recorded from before the state's Failed event.
                FailStateException clauseFailure = catchClauseFailure.attributedTo(name, enteredEventId);
                chain.continueFrom(beforeFailed);
                publishEvaluationFailedEvent(chain, name, clauseFailure);
                publishStateFailedEvent(chain, type, clauseFailure);
                throw clauseFailure;
            }
            if (result == null) {
                if (chain.isBranch() && "Task".equals(type) && !failure.isRuntimeError()) {
                    // AWS records this after TaskFailed when the failure ends the branch.
                    chain.leaveStateAside("TaskStateAborted", null);
                }
                throw failure;
            }
        }
        chain.publishStateExited(stateExitedEventType(type),
                Map.of("name", name, "output", result.output().toString(),
                       "outputDetails", Map.of("truncated", false)),
                result.nextState(), result.output(), variablesAfterState(variables));
        return result;
    }

    /** The variables the next state starts with, a JSONPath state's assignments not being among them yet. */
    private static ObjectNode variablesAfterState(ObjectNode variables) {
        ObjectNode after = variables.deepCopy();
        JsonPathScope scope = JSONPATH_SCOPE.get();
        if (scope != null) {
            after.setAll(scope.pendingAssignments());
        }
        return after;
    }

    /** Gives {@code variables} the values they had at {@code position}. */
    private static void restoreVariables(ObjectNode variables, ExecutionCheckpoint.Position position) {
        if (position.variables() instanceof ObjectNode kept) {
            variables.removeAll();
            variables.setAll(kept.deepCopy());
        }
    }

    /** AWS records no *StateFailed event for States.Runtime. */
    private void publishStateFailedEvent(HistoryChain chain, String type, FailStateException failure) {
        if (("Parallel".equals(type) || "Map".equals(type)) && !failure.isRuntimeError()) {
            chain.publish(type + "StateFailed", null);
        }
    }

    /** Recorded once per attempt, before Retry and Catch, as on AWS. */
    private void publishEvaluationFailedEvent(HistoryChain chain, String stateName, FailStateException failure) {
        if (!"States.QueryEvaluationError".equals(failure.error)) {
            return;
        }
        Map<String, Object> details = failureDetails(failure);
        if (failure.location != null) {
            details.put("location", failure.location);
        }
        details.put("state", stateName);
        chain.publish("EvaluationFailed", details);
    }

    private void registerMocks(Execution exec, MockedTestCase mockedTestCase) {
        if (mockedTestCase != null) {
            activeMocks.put(exec.getExecutionArn(),
                    new ActiveMockExecution(mockedTestCase, exec.getMockedResponses()));
        }
    }

    /**
     * Executes a state, honoring its {@code Retry} policy: a {@code FailStateException} matched by
     * a retrier re-runs the state after the retrier's backoff until its {@code MaxAttempts} are
     * used up. Errors that no retrier matches (or that exhaust their retrier) propagate to the
     * caller's Catch handling, preserving Retry-before-Catch order.
     */
    private StateResult executeStateWithRetry(String name, long enteredEventId, String type, JsonNode stateDef,
                                              JsonNode input, HistoryChain chain, StateMachine sm, boolean jsonata,
                                              String topLevelQueryLanguage, JsonNode context,
                                              ObjectNode variables, long executionDeadlineNanos)
            throws Exception {
        JsonNode retriers = stateDef.path("Retry");
        HashMap<Integer, Integer> attemptsPerRetrier = new HashMap<>();
        int attempt = 0;
        while (true) {
            try {
                return executeState(name, type, stateDef, input, chain, sm, jsonata,
                        topLevelQueryLanguage, context, variables, executionDeadlineNanos);
            } catch (FailStateException raised) {
                JsonPathScope scope = JSONPATH_SCOPE.get();
                if (scope != null) {
                    scope.pendingAssignments().removeAll();
                }
                FailStateException e = raised.attributedTo(name, enteredEventId);
                if (!raised.hasFinalCause()) {
                    publishEvaluationFailedEvent(chain, name, e);
                }
                if (rerunsWholeOnRedrive(type, stateDef, e)) {
                    chain.checkpoint().fanOut(null);
                }
                int retrierIndex = findMatchingRetrier(retriers, e);
                if (retrierIndex < 0) {
                    throw e;
                }
                JsonNode retrier = retriers.get(retrierIndex);
                Integer attemptsUsed = attemptsPerRetrier.merge(retrierIndex, 1, Integer::sum);
                if (attemptsUsed > JsonNodes.asInt(retrier.path("MaxAttempts"), 3)) {
                    throw e;
                }
                sleepBeforeRetry(retrier, attemptsUsed, executionDeadlineNanos);
                attempt++;
                updateRetryCount(context, attempt);
                // Unlike a redrive, a retry runs every branch and iteration again.
                chain.checkpoint().fanOut(null);
            }
        }
    }

    /**
     * Whether a redrive runs a state that failed with {@code failure} from its start, the branches or iterations that
     * succeeded included. The guide has it for a Parallel and a Map that failed with States.DataLimitExceeded, and for
     * a Map run that failed with States.Runtime, which gets a new run.
     */
    private static boolean rerunsWholeOnRedrive(String type, JsonNode stateDef, FailStateException failure) {
        return "States.DataLimitExceeded".equals(failure.error)
                || ("Map".equals(type) && isDistributed(stateDef) && failure.isRuntimeError());
    }

    private static boolean isDistributed(JsonNode mapState) {
        return "DISTRIBUTED".equals(JsonNodes.asText(mapState.path("ItemProcessor").path("ProcessorConfig")
                .path("Mode"), "INLINE"));
    }

    private int findMatchingRetrier(JsonNode retriers, FailStateException failure) {
        if (!retriers.isArray()) {
            return -1;
        }
        for (int i = 0; i < retriers.size(); i++) {
            if (catchMatches(retriers.get(i), failure)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Backs off before the next attempt. The backoff is a pause inside the state, so a retrier
     * whose interval outlasts the state machine's {@code TimeoutSeconds} budget ends the execution
     * where the budget runs out rather than attempting again past it, which is what AWS does. The
     * deadline is read even when the delay is zero, so a state that already spent the budget stops
     * instead of retrying instantly.
     */
    private void sleepBeforeRetry(JsonNode retrier, int attemptsUsed, long executionDeadlineNanos)
            throws InterruptedException {
        double delaySeconds = retryDelaySeconds(retrier, attemptsUsed, ThreadLocalRandom.current().nextDouble(),
                maxWaitSeconds());
        sleepOrTimeOutExecution((long) (delaySeconds * 1_000_000_000L), executionDeadlineNanos);
    }

    /**
     * Computes the delay before a retry attempt. {@code random} is a value in [0, 1) used when
     * the retrier declares {@code JitterStrategy: FULL}, which draws the delay uniformly between
     * zero and the computed delay. Jitter applies after the caps, matching AWS.
     */
    static double retryDelaySeconds(JsonNode retrier, int attemptsUsed, double random, int maxWaitSeconds) {
        double interval = JsonNodes.asDouble(retrier.path("IntervalSeconds"), 1.0);
        double backoffRate = JsonNodes.asDouble(retrier.path("BackoffRate"), 2.0);
        double delaySeconds = interval * Math.pow(backoffRate, attemptsUsed - 1.0);
        double maxDelay = JsonNodes.asDouble(retrier.path("MaxDelaySeconds"), maxWaitSeconds);
        // Like the Wait state, cap the delay at the configured ceiling to keep emulated runs fast.
        delaySeconds = Math.min(delaySeconds, Math.min(maxDelay, maxWaitSeconds));
        if ("FULL".equals(JsonNodes.asText(retrier.path("JitterStrategy"), null))) {
            delaySeconds *= random;
        }
        return delaySeconds;
    }

    private void updateRetryCount(JsonNode context, int retryCount) {
        if (context.get("State") instanceof ObjectNode state) {
            state.put("RetryCount", retryCount);
        }
    }

    /**
     * Runs one state by itself, as {@code TestState} does: once, answering with the retry or the catcher an error
     * meets in place of following it. A mocked Map or Parallel processes its input and output without running what it
     * holds.
     *
     * @throws AwsException when the mock does not fit the state
     */
    StateTest.Outcome testState(StateTest test) throws Exception {
        JsonNode stateDef = test.definition();
        String type = JsonNodes.asText(stateDef.path("Type"));
        boolean jsonata = isJsonata(stateDef, test.topLevelQueryLanguage());
        ObjectNode variables = test.variables();
        ObjectNode context = testContext(test);
        JsonPathScope scope = jsonata ? null
                : new JsonPathScope(variables, context, objectMapper.createObjectNode());
        JSONPATH_SCOPE.set(scope);
        STATE_TEST.set(test);
        try {
            StateResult result = runTestedState(test, type, jsonata, context,
                    nanoTime.getAsLong() + TimeUnit.MINUTES.toNanos(STATE_TEST_TIMEOUT_MINUTES));
            boolean terminal = "Succeed".equals(type) || JsonNodes.asBoolean(stateDef.path("End"), false);
            return StateTest.Outcome.succeeded(terminal ? new StateResult(result.output(), null) : result);
        } catch (ExecutionTimedOutException e) {
            return StateTest.Outcome.failed("States.Timeout", null);
        } catch (FailStateException failure) {
            if (scope != null) {
                scope.pendingAssignments().removeAll();
            }
            return testedFailure(test, failure, jsonata, context);
        } finally {
            if (scope != null) {
                variables.setAll(scope.pendingAssignments());
            }
            STATE_TEST.remove();
            JSONPATH_SCOPE.remove();
        }
    }

    private StateResult runTestedState(StateTest test, String type, boolean jsonata, ObjectNode context,
                                       long deadlineNanos) throws Exception {
        if (test.mock() != null && "Map".equals(type)) {
            return testMap(test, jsonata, context);
        }
        if (test.mock() != null && "Parallel".equals(type)) {
            branchInput(test.definition(), test.input(), jsonata, context, test.variables());
            JsonNode results = test.mockedResult();
            if (!results.isArray() || results.size() != test.definition().path("Branches").size()) {
                throw new AwsException("ValidationException",
                        "Mocked result must contain the same number of items as number of Parallel branches.", 400);
            }
            return processResult(test.definition(), test.input(), results, jsonata, context, test.variables());
        }
        if ("Task".equals(type) && test.mock() == null && iamEnforcementEnabled()) {
            lambdaTaskAuthorizer.requireAssumable(test.machine());
        }
        return executeState(test.name(), type, test.definition(), test.input(), HistoryChain.of(new ArrayList<>()),
                test.machine(), jsonata, test.topLevelQueryLanguage(), context, test.variables(), deadlineNanos);
    }

    private StateTest.Outcome testedFailure(StateTest test, FailStateException failure, boolean jsonata,
                                            ObjectNode context) throws Exception {
        JsonNode retriers = test.definition().path("Retry");
        int retrierIndex = findMatchingRetrier(retriers, failure);
        if (retrierIndex >= 0) {
            test.inspection().recordErrorDetail("retryIndex", retrierIndex);
            JsonNode retrier = retriers.get(retrierIndex);
            if (test.retryCount() < JsonNodes.asInt(retrier.path("MaxAttempts"), 3)) {
                // The interval before a jitter, which is drawn anew for each retry.
                test.inspection().recordErrorDetail("retryBackoffIntervalSeconds",
                        (int) retryDelaySeconds(retrier, test.retryCount() + 1, 1.0, Integer.MAX_VALUE));
                return StateTest.Outcome.retriable(failure);
            }
        }
        try {
            StateResult caught = handleCatch(test.definition(), test.input(), failure, jsonata, context,
                    test.variables());
            return caught == null ? StateTest.Outcome.failed(failure.error, failure.cause)
                    : StateTest.Outcome.caught(caught, failure);
        } catch (FailStateException catchClauseFailure) {
            return StateTest.Outcome.failed(catchClauseFailure.error, catchClauseFailure.cause);
        }
    }

    /** The Context Object of a tested state: what an execution would hold, under what the request sets of it. */
    private ObjectNode testContext(StateTest test) {
        StateMachine machine = test.machine();
        Execution execution = new Execution();
        String name = UUID.randomUUID().toString();
        execution.setName(name);
        execution.setExecutionArn(AwsArnUtils.Arn.of("states", regionResolver.regionOf(machine.getStateMachineArn()),
                AwsArnUtils.accountOrDefault(machine.getStateMachineArn(), null),
                "execution:" + machine.getName() + ":" + name).toString());
        execution.setStartDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
        ObjectNode context = (ObjectNode) buildContext(execution, machine);
        ((ObjectNode) context.get("Execution")).set("Input", test.input());
        updateStateContext(context, test.name());
        if (test.iterated()) {
            ObjectNode item = context.putObject("Map").putObject("Item");
            item.put("Index", 0);
            item.set("Value", test.input());
        }
        if (test.givenContext() != null) {
            overlay(context, test.givenContext());
        }
        return context;
    }

    private static void overlay(ObjectNode target, JsonNode given) {
        for (Map.Entry<String, JsonNode> field : given.properties()) {
            if (target.get(field.getKey()) instanceof ObjectNode nested && field.getValue().isObject()) {
                overlay(nested, field.getValue());
            } else {
                target.set(field.getKey(), field.getValue());
            }
        }
    }

    /** The input and output processing of a Map whose iterations are mocked. */
    private StateResult testMap(StateTest test, boolean jsonata, ObjectNode context) throws Exception {
        JsonNode stateDef = test.definition();
        ObjectNode variables = test.variables();
        JsonNode mapInput = applyInputPath(stateDef, test.input(), context);
        ToleratedFailures tolerated = resolveToleratedFailures(stateDef, mapInput, jsonata, context, variables);
        int maxConcurrency = resolveMapIntegerField(stateDef, "MaxConcurrency", 0, mapInput, jsonata, context,
                variables);
        ResolvedMapItems resolved = testedMapItems(test, mapInput, jsonata, context);
        JsonNode items = resolved.items();
        if (!items.isArray()) {
            throw new FailStateException("States.Runtime", "Items must reference an array");
        }
        List<JsonNode> itemList = items.valueStream().toList();
        if (!jsonata && test.readerData() == null) {
            test.inspection().recordItems("afterItemsPath", itemList);
        }
        test.inspection().recordMapLimits(maxConcurrency, tolerated);

        JsonNode template = stateDef.has("ItemSelector") ? stateDef.get("ItemSelector") : stateDef.get("Parameters");
        if (template != null) {
            List<JsonNode> selected = new ArrayList<>(itemList.size());
            for (int i = 0; i < itemList.size(); i++) {
                selected.add(selectItem(template, mapInput, jsonata,
                        mapItemContext(context, resolved, itemList.get(i), i), variables));
            }
            test.inspection().recordItems("afterItemSelector", selected);
        }
        int childCount = itemList.size();
        if (stateDef.has("ItemBatcher")) {
            List<JsonNode> batches = buildItemBatches(stateDef, items, resolved, template, mapInput, jsonata, context,
                    variables);
            childCount = batches.size();
            test.inspection().recordItems("afterItemBatcher",
                    template == null ? batches : batches.stream().map(this::withItemsAsText).toList());
        }
        checkFailureCount(test, itemList.size(), tolerated);
        JsonNode result = test.mockedResult();
        // What a ResultWriter leaves is not one result for each child.
        if (!stateDef.has("ResultWriter") && (!result.isArray() || result.size() != childCount)) {
            throw new AwsException("ValidationException", "Input array does not equal the mocked result array's size",
                    400);
        }
        return processResult(stateDef, test.input(), result, jsonata, context, variables);
    }

    private static void checkFailureCount(StateTest test, int itemCount, ToleratedFailures tolerated) {
        if (test.failureCount() == null) {
            return;
        }
        if (test.failureCount() > itemCount) {
            throw new AwsException("ValidationException",
                    "Map iteration failure count must be less than or equal to the number of Map iterations", 400);
        }
        if (tolerated.declared() && test.failureCount() > tolerated.threshold(itemCount)) {
            throw new FailStateException(TOLERANCE_EXCEEDED_ERROR,
                    "The specified tolerated failure threshold was exceeded");
        }
    }

    /** AWS shows the items an ItemSelector made as text once they are in a batch. */
    private JsonNode withItemsAsText(JsonNode batch) {
        ObjectNode shown = ((ObjectNode) batch).deepCopy();
        ArrayNode items = objectMapper.createArrayNode();
        batch.path("Items").forEach(item -> items.add(item.toString()));
        shown.set("Items", items);
        return shown;
    }

    /** The items of a mocked Map. The test gives what an ItemReader reads, by itself or in the input. */
    private ResolvedMapItems testedMapItems(StateTest test, JsonNode mapInput, boolean jsonata, ObjectNode context)
            throws Exception {
        JsonNode itemReader = test.definition().get("ItemReader");
        if (itemReader == null || jsonata && test.definition().has("Items")) {
            return resolveMapItems(test.definition(), mapInput, jsonata, context, test.variables(), test.machine());
        }
        if (test.readerData() == null) {
            JsonNode itemsPath = test.definition().path("ItemsPath");
            return new ResolvedMapItems(resolvePath(JsonNodes.asText(itemsPath, "$"), mapInput, context),
                    MapItemsSource.DEFAULT);
        }
        return readItems(itemReader, JsonNodes.asText(itemReader.path("ReaderConfig").path("InputType"), "JSON"),
                test.readerData().getBytes(StandardCharsets.UTF_8),
                resolveItemReaderMaxItems(itemReader, mapInput, jsonata, context, test.variables()));
    }

    private StateResult executeState(String name, String type, JsonNode stateDef, JsonNode input,
                                     HistoryChain chain, StateMachine sm, boolean jsonata,
                                     String topLevelQueryLanguage, JsonNode context, ObjectNode variables,
                                     long executionDeadlineNanos) throws Exception {
        return switch (type) {
            case "Pass" -> executePassState(stateDef, input, jsonata, context, variables);
            case "Task" -> executeTaskState(name, stateDef, input, chain, sm,
                    jsonata, context, variables, executionDeadlineNanos);
            case "Choice" -> executeChoiceState(stateDef, input, jsonata, context, variables);
            case "Wait" -> executeWaitState(stateDef, input, jsonata, context, variables, executionDeadlineNanos);
            case "Succeed" -> executeSucceedState(stateDef, input, jsonata, context, variables);
            case "Fail" -> executeFail(stateDef, input, jsonata, context, variables);
            case "Parallel" -> executeParallelState(name, stateDef, input, chain, sm, jsonata,
                    topLevelQueryLanguage, context, variables, executionDeadlineNanos);
            case "Map" -> {
                AtomicReference<ActiveMapRun> opened = new AtomicReference<>();
                try {
                    yield executeMapState(name, stateDef, input, chain, sm, jsonata,
                            topLevelQueryLanguage, context, variables, executionDeadlineNanos, opened);
                } finally {
                    // A run still open was cut short: its execution was stopped or timed out, or a sibling branch failed.
                    closeMapRun(opened.get(), ActiveMapRun.ABORTED);
                }
            }
            default -> new StateResult(input, JsonNodes.asText(stateDef.path("Next"), null));
        };
    }

    private StateResult executePassState(JsonNode stateDef, JsonNode input, boolean jsonata, JsonNode context,
                                         ObjectNode variables) throws Exception {
        if (jsonata) {
            JsonNode result = stateDef.has("Result") ? stateDef.get("Result") : input;
            JsonNode output = applyJsonataOutput(stateDef, input, result, context, variables);
            return new StateResult(output, JsonNodes.asText(stateDef.path("Next"), null));
        }

        JsonNode effectiveInput = applyInputPath(stateDef, input, context);

        // Pass states transform their input through Parameters (with intrinsics), then a static
        // Result overrides if present.
        JsonNode result = effectiveInput;
        if (stateDef.has("Parameters")) {
            result = resolveParameters(stateDef.get("Parameters"), effectiveInput, context);
            inspect("afterParameters", result);
        }
        if (stateDef.has("Result")) {
            result = stateDef.get("Result");
        }

        applyJsonPathAssign(stateDef, result);
        inspect("afterResultSelector", result);
        JsonNode output = mergeResult(stateDef, input, result);
        output = applyOutputPath(stateDef, output, context);
        return new StateResult(output, JsonNodes.asText(stateDef.path("Next"), null));
    }

    private StateResult executeTaskState(String stateName, JsonNode stateDef, JsonNode input,
                                         HistoryChain chain, StateMachine sm, boolean jsonata,
                                         JsonNode context, ObjectNode variables,
                                         long executionDeadlineNanos) throws Exception {
        String resource = JsonNodes.asText(stateDef.path("Resource"));
        boolean isWaitForToken = StatesIntegration.isCallback(resource);
        String effectiveResource = StatesIntegration.withoutCallback(resource);
        boolean isActivity = isActivityArn(effectiveResource);
        StateTest test = STATE_TEST.get();
        MockedTaskInvocation mockedInvocation = test != null && test.mock() != null
                ? new MockedTaskInvocation(List.of(), 0)
                : findMockedInvocation(context, stateName);
        // A mocked task never calls the integrated service, so it neither registers a task token
        // nor waits for one; the mocked response stands in for the whole interaction.
        boolean needsToken = mockedInvocation == null && (isWaitForToken || isActivity);

        String taskToken = null;
        if (needsToken) {
            taskToken = UUID.randomUUID().toString();
            ((ObjectNode) context.get("Task")).put("Token", taskToken);
        }

        JsonNode effectiveInput;
        // Read Credentials for IAM checks and for the account a Lambda or service task's calls run in.
        boolean routedTask = NestedTaskCredentials.routes(resource);
        JsonNode credentials = null;
        boolean readCredentials = stateDef.has("Credentials")
                && (iamEnforcementEnabled() || (mockedInvocation == null && routedTask));
        // Otherwise only the scheduled event reads them, and what it cannot read it leaves out.
        boolean recordCredentialsOnly = stateDef.has("Credentials") && !readCredentials && !isActivity;
        JsonNode recordedCredentials = null;
        if (jsonata) {
            effectiveInput = input;
            if (stateDef.has("Arguments")) {
                JsonNode statesVar = buildStatesVar(input, null, context);
                effectiveInput = jsonataEvaluator.resolveTemplate(
                        stateDef.get("Arguments"), "Arguments", statesVar, variables);
                inspect("afterArguments", effectiveInput);
            }
            if (readCredentials) {
                credentials = jsonataEvaluator.resolveTemplate(stateDef.get("Credentials"), "Credentials",
                        buildStatesVar(input, null, context), variables);
            } else if (recordCredentialsOnly) {
                recordedCredentials = credentialsOrNull(stateName,
                        () -> jsonataEvaluator.resolveTemplate(stateDef.get("Credentials"), "Credentials",
                                buildStatesVar(input, null, context), variables));
            }
        } else {
            effectiveInput = applyInputPath(stateDef, input, context);
            if (readCredentials) {
                credentials = resolveParameters(stateDef.get("Credentials"), effectiveInput, context);
            } else if (recordCredentialsOnly) {
                JsonNode credentialsInput = effectiveInput;
                recordedCredentials = credentialsOrNull(stateName,
                        () -> resolveParameters(stateDef.get("Credentials"), credentialsInput, context));
            }
            if (stateDef.has("Parameters")) {
                effectiveInput = resolveParameters(stateDef.get("Parameters"), effectiveInput, context);
                inspect("afterParameters", effectiveInput);
            }
        }
        JsonNode taskCredentials = credentials;
        JsonNode scheduledCredentials = credentials != null ? credentials : recordedCredentials;

        // Registered after the input template resolved, so a template failure leaves no token behind.
        CompletableFuture<JsonNode> tokenFuture = needsToken ? sfnService.get().registerPendingToken(taskToken,
                AwsArnUtils.parse(sm.getStateMachineArn()).accountId(),
                isActivity ? effectiveResource : sm.getStateMachineArn(),
                JsonNodes.asText(context.path("Execution").path("Id"), null)) : null;
        CompletableFuture<Long> activityPickup = isActivity && needsToken
                ? sfnService.get().activityPickup(taskToken) : null;
        CompletableFuture<Long> activityPickupClock = activityPickup != null
                ? activityPickup.thenApply(pickedUpAt -> nanoTime.getAsLong()) : null;
        TaskEventProfile profile = taskEventProfile(resource, isActivity);
        JsonNode taskResult;
        // Read before the scheduled event is built, so a large input or a slow history callback
        // does not extend the Task's own TimeoutSeconds.
        long taskDeadlineNanos = taskDeadlineNanos(stateDef);
        try {
            addTaskScheduledEvent(chain, profile, stateDef, effectiveInput, sm, scheduledCredentials);
            if (!isActivity || !needsToken) {
                addTaskStartedEvent(chain, profile);
            }
            try {
                String taskAccount = null;
                if (mockedInvocation == null && credentials != null && routedTask) {
                    taskAccount = nestedTaskCredentials.account(credentials, resource, effectiveInput, sm);
                }
                if (mockedInvocation == null) {
                    NestedTaskCredentials.validateTarget(resource, effectiveInput, sm, taskAccount);
                }
                if (tokenFuture != null && tokenFuture.isCompletedExceptionally()) {
                    awaitToken(tokenFuture, stateDef, taskToken, executionDeadlineNanos, taskDeadlineNanos);
                }
                JsonNode resourceInput = effectiveInput;
                String resourceToken = taskToken;
                String resourceAccount = taskAccount;
                taskResult = test != null && test.mock() != null ? test.mockedResult() : mockedInvocation != null
                        ? mockedTaskResult(mockedInvocation.steps(), stateName, mockedInvocation.responseIndex())
                        : RequestScopes.callAsChecked(taskAccount, () -> invokeResource(
                                effectiveResource, resourceInput, sm, resourceToken,
                                JsonNodes.asText(context.path("Execution").path("Id"), null),
                                executionDeadlineNanos, taskDeadlineNanos,
                                jsonata ? null : stateDef.path("Parameters"), taskCredentials, resourceAccount,
                                jobResponse -> RequestScopes.runAs(
                                        AwsArnUtils.parse(sm.getStateMachineArn()).accountId(),
                                        () -> addTaskSubmittedEvent(chain, profile, jobResponse))));
                if (tokenFuture != null) {
                    long waitDeadlineNanos = taskDeadlineNanos;
                    if (activityPickupClock != null && awaitActivityPickup(activityPickupClock, tokenFuture,
                            taskToken, executionDeadlineNanos)) {
                        TokenWait execution = sfnService.get().expirePendingToken(taskToken, nanoTime.getAsLong(),
                                executionDeadlineNanos, Long.MAX_VALUE, 0);
                        if (execution.timeout() == TokenTimeout.CLAIMED
                                && execution.result().failure() instanceof ExecutionAbortedException) {
                            throw new ExecutionAbortedException();
                        }
                        if (executionDeadlineNanos != Long.MAX_VALUE
                                && activityPickupClock.join() >= executionDeadlineNanos) {
                            tokenFuture.cancel(true);
                            throw new ExecutionTimedOutException();
                        }
                        addTaskStartedEvent(chain, profile);
                        if (execution.timeout() == TokenTimeout.EXECUTION) {
                            tokenFuture.cancel(true);
                            throw new ExecutionTimedOutException();
                        }
                        if (execution.timeout() == TokenTimeout.TASK && !tokenFuture.isDone()) {
                            throw new TaskTimedOutException("States.Timeout");
                        }
                        // Translate the real pickup instant into the executor's clock, which may be
                        // overridden by a deterministic test clock.
                        long elapsedNanos = Math.max(0, System.nanoTime() - activityPickup.getNow(0L));
                        waitDeadlineNanos = taskDeadlineNanos(stateDef) - elapsedNanos;
                    }
                    taskResult = awaitToken(tokenFuture, stateDef, taskToken, executionDeadlineNanos,
                            waitDeadlineNanos);
                }
            } catch (ExecutionTimedOutException e) {
                // The state machine's TimeoutSeconds budget ran out while this task was waiting. AWS
                // ends the execution there and writes nothing about the state it cut: the history of
                // a task still waiting on its token is ExecutionStarted, TaskStateEntered,
                // ActivityScheduled, ExecutionTimedOut, with no TaskFailed and no TaskTimedOut.
                throw e;
            } catch (TaskTimedOutException e) {
                addTaskTimedOutEvent(chain, profile);
                throw e;
            } catch (ExecutionAbortedException e) {
                // StopExecution ended the execution while this task waited on its job. The history
                // was sealed by the abort; nothing more is written about the state.
                throw e;
            } catch (InterruptedException e) {
                // The task of a branch that was cut. The branch records nothing more; the Parallel
                // that cut it records its TaskStateAborted.
                throw e;
            } catch (Exception e) {
                FailStateException failure = e instanceof FailStateException f ? f : null;
                String outcome = e instanceof ActivityNotScheduledException ? "ScheduleFailed" : "Failed";
                addTaskFailedEvent(chain, profile, outcome,
                        failure != null && failure.error != null ? failure.error : "States.Runtime",
                        failure != null ? failure.cause : e.getMessage());
                // AWS does not prefix a cause the resource answered with.
                throw failure != null ? failure.withFinalCause() : e;
            }
        } catch (Exception e) {
            // A token registered above is normally discarded by awaitToken's own finally. Anything
            // that throws before awaitToken runs — the scheduled/started events themselves, or the
            // resource invocation — would otherwise leave it pending forever; the discard here is a
            // no-op once awaitToken already ran it.
            if (needsToken) {
                sfnService.get().discardPendingToken(taskToken);
            }
            throw e;
        }
        addTaskSucceededEvent(chain, profile, taskResult);

        inspect("result", taskResult);
        return processResult(stateDef, input, taskResult, jsonata, context, variables);
    }

    /** What a Task, a Parallel or a Map outputs of {@code result}, and the state that follows it. */
    private StateResult processResult(JsonNode stateDef, JsonNode input, JsonNode result, boolean jsonata,
                                      JsonNode context, ObjectNode variables) throws Exception {
        String next = JsonNodes.asText(stateDef.path("Next"), null);
        if (jsonata) {
            return new StateResult(applyJsonataOutput(stateDef, input, result, context, variables), next);
        }
        // Assign reads the raw result; ResultSelector transforms it before ResultPath merges it.
        applyJsonPathAssign(stateDef, result);
        JsonNode selected = stateDef.has("ResultSelector")
                ? resolveParameters(stateDef.get("ResultSelector"), result, context)
                : result;
        inspect("afterResultSelector", selected);
        JsonNode output = mergeResult(stateDef, input, selected);
        return new StateResult(applyOutputPath(stateDef, output, context), next);
    }

    /** A task's {@code Credentials} when only the history reads them, so a failure is not the task's. */
    private JsonNode credentialsOrNull(String stateName, Callable<JsonNode> resolve) throws Exception {
        try {
            return resolve.call();
        } catch (FailStateException e) {
            LOG.debugv("Task state {0}: Credentials did not resolve, so its history omits them: {1}",
                    stateName, e.getMessage());
            return null;
        }
    }

    private MockedTaskInvocation findMockedInvocation(JsonNode context, String stateName) {
        if (activeMocks.isEmpty()) {
            return null;
        }
        String executionArn = JsonNodes.asText(context.path("Execution").path("Id"), null);
        if (executionArn == null) {
            return null;
        }
        ActiveMockExecution activeMock = activeMocks.get(executionArn);
        if (activeMock == null) {
            return null;
        }
        List<MockedResponseStep> steps = activeMock.testCase().stateResponses().get(stateName);
        return steps != null
                ? new MockedTaskInvocation(steps, activeMock.nextResponseIndex(stateName))
                : null;
    }

    private JsonNode mockedTaskResult(List<MockedResponseStep> steps, String stateName, int responseIndex) {
        for (MockedResponseStep step : steps) {
            if (step.covers(responseIndex)) {
                if (step.isThrow()) {
                    // The mocked Error and Cause must reach Retry/Catch unchanged; routing them
                    // through integration error translation would rewrite the error name that
                    // catchers match on.
                    throw new FailStateException(step.errorName(), step.errorCause());
                }
                return step.returnResult().deepCopy();
            }
        }
        throw new FailStateException("States.Runtime",
                "No mocked response defined for attempt " + responseIndex + " of state '" + stateName + "'");
    }

    /** Waits for an Activity worker while only the state machine's deadline is running. */
    private boolean awaitActivityPickup(CompletableFuture<Long> pickup, CompletableFuture<JsonNode> result,
                                        String taskToken, long executionDeadlineNanos) throws Exception {
        CompletableFuture<Object> wake = CompletableFuture.anyOf(pickup, result);
        while (true) {
            try {
                if (executionDeadlineNanos == Long.MAX_VALUE) {
                    wake.get();
                } else {
                    wake.get(executionDeadlineNanos - nanoTime.getAsLong(), TimeUnit.NANOSECONDS);
                }
                return pickup.isDone();
            } catch (ExecutionException e) {
                // Service reset or an early callback is handled by awaitToken below.
                return pickup.isDone();
            } catch (TimeoutException e) {
                TokenWait decision = sfnService.get().expirePendingToken(taskToken, nanoTime.getAsLong(),
                        executionDeadlineNanos, Long.MAX_VALUE, 0);
                if (decision.timeout() == TokenTimeout.CLAIMED) {
                    return pickup.isDone();
                }
                if (decision.timeout() == TokenTimeout.EXECUTION) {
                    result.cancel(true);
                    throw new ExecutionTimedOutException();
                }
                if (decision.timeout() == TokenTimeout.TASK) {
                    return pickup.isDone();
                }
            }
        }
    }

    /**
     * Waits for the worker to answer the task token under the two independent bounds AWS enforces:
     * {@code TimeoutSeconds} is the whole wait, and {@code HeartbeatSeconds} is the longest gap
     * allowed between two SendTaskHeartbeat calls, each of which pushes that gap forward. Either
     * clock ends the state as a {@link TaskTimedOutException}: the error is {@code States.Timeout}
     * and there is no cause.
     *
     * <p>Callback tasks start both clocks at scheduling. Activity tasks enter here only after a
     * worker receives their token, so their clocks start at that pickup.
     */
    JsonNode awaitToken(CompletableFuture<JsonNode> future, JsonNode stateDef, String taskToken,
                                long executionDeadlineNanos, long timeoutDeadlineNanos) throws Exception {
        int heartbeatSeconds = JsonNodes.asInt(stateDef.path("HeartbeatSeconds"), 0);
        try {
            while (true) {
                long wakeAtNanos = Math.min(executionDeadlineNanos, Math.min(timeoutDeadlineNanos,
                        heartbeatDeadlineNanos(taskToken, heartbeatSeconds)));
                try {
                    return future.get(wakeAtNanos - nanoTime.getAsLong(), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    TokenWait decision = sfnService.get().expirePendingToken(taskToken, nanoTime.getAsLong(),
                            executionDeadlineNanos, timeoutDeadlineNanos, heartbeatSeconds);
                    if (decision.timeout() == TokenTimeout.CLAIMED) {
                        return decision.result().get();
                    }
                    RuntimeException timeout = switch (decision.timeout()) {
                        case EXECUTION -> new ExecutionTimedOutException();
                        case TASK -> new TaskTimedOutException("States.Timeout");
                        case HEARTBEAT -> new TaskTimedOutException("States.HeartbeatTimeout");
                        case NONE, CLAIMED -> null;
                    };
                    if (timeout != null) {
                        future.cancel(true);
                        throw timeout;
                    }
                }
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ExecutionAbortedException aborted) {
                throw aborted;
            }
            if (cause instanceof FailStateException fse) {
                throw fse;
            }
            throw new FailStateException("States.TaskFailed",
                    cause != null ? cause.getMessage() : "Task failed");
        } finally {
            sfnService.get().discardPendingToken(taskToken);
        }
    }

    /**
     * The instant a Task's own {@code TimeoutSeconds} runs out, counted from now: the bound on a
     * task-token wait and on a {@code .sync} job wait alike. A state that declares none gets the
     * emulator's default rather than the year AWS allows.
     */
    private long taskDeadlineNanos(JsonNode stateDef) {
        int timeoutSeconds = JsonNodes.asInt(stateDef.path("TimeoutSeconds"), 0);
        if (timeoutSeconds <= 0) {
            timeoutSeconds = DEFAULT_TASK_TIMEOUT_SECONDS;
        }
        return nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    }

    /**
     * When the worker's silence becomes too long: its last heartbeat plus the state's
     * {@code HeartbeatSeconds}, or never for a state that declares none.
     */
    private long heartbeatDeadlineNanos(String taskToken, int heartbeatSeconds) {
        return heartbeatSeconds > 0
                ? sfnService.get().lastTaskHeartbeatNanos(taskToken) + TimeUnit.SECONDS.toNanos(heartbeatSeconds)
                : Long.MAX_VALUE;
    }

    /**
     * Extracts the Lambda function name from a reference that may be a bare name, a name with a
     * version/alias qualifier (e.g. "name:$LATEST"), or a full/partial function ARN
     * (e.g. "arn:aws:lambda:region:acct:function:name[:qualifier]"). The qualifier is dropped
     * here and read by {@link #extractLambdaQualifier}. Taking the last ':'-segment is wrong for a
     * qualified ARN — it yields the qualifier (e.g. "$LATEST") instead of the function name.
     */
    static String extractLambdaFunctionName(String ref) {
        if (ref == null) {
            return null;
        }
        String fn = LambdaArnUtils.invokeReference(ref);
        // Drop an optional trailing version/alias qualifier (e.g. ":$LATEST", ":1", ":prod").
        int colon = fn.indexOf(':');
        if (colon >= 0) {
            fn = fn.substring(0, colon);
        }
        return fn;
    }

    static String extractLambdaQualifier(String ref) {
        if (ref == null) {
            return null;
        }
        String fn = LambdaArnUtils.invokeReference(ref);
        int colon = fn.indexOf(':');
        return colon >= 0 ? fn.substring(colon + 1) : null;
    }

    /**
     * Integrations {@link TaskPermissions} does not map stay unchecked, Lambda and API Gateway check their own. The
     * service {@link SdkActionTaskInvoker} calls decides what the role may do, so only the role itself is decided here.
     */
    private void authorizeTask(StatesIntegration integration, JsonNode input, StateMachine sm, JsonNode credentials,
                               String taskToken, String taskAccount) {
        // NestedTaskCredentials has decided this one. Its callback form does not reach it, so it is decided here.
        if (credentials != null && taskToken == null && NestedTaskCredentials.isNested(integration)) {
            return;
        }
        Optional<TaskPermissions> required = TaskPermissions.of(integration, input,
                NestedTaskCredentials.inAccount(sm, taskAccount),
                redshiftDataHandler == null ? null : redshiftDataHandler.storedResourceArns(), ecsService,
                taskToken != null, new TaskPermissions.ControlServices(
                        cloudFormationHandler == null ? null : cloudFormationHandler.storedResourceArns(),
                        sdkManagementTaskInvoker == null ? null : sdkManagementTaskInvoker.secretsStoredResourceArns(),
                        sfnService == null || !sfnService.isResolvable() ? null : sfnService.get(),
                        schedulerService,
                        eventBridgeInvoker == null ? null : eventBridgeInvoker.storedResourceArns()),
                new TaskPermissions.RequestLookups(passedRoleLookups, dynamoDbTables(sm),
                        lambdaTaskAuthorizer::checkContexts),
                AwsArnUtils.parse(sm.getStateMachineArn()).accountId());
        boolean decidedByService = required.isEmpty() && SdkActionTaskInvoker.supports(integration);
        if (required.isEmpty() && !decidedByService) {
            return;
        }
        if (credentials != null) {
            NestedTaskCredentials.validateShape(credentials);
        }
        String credentialsRoleArn = credentials == null ? null : JsonNodes.asText(credentials.path("RoleArn"));
        if (decidedByService) {
            lambdaTaskAuthorizer.authorize(sm, credentialsRoleArn, null, List.of());
        } else {
            lambdaTaskAuthorizer.authorize(sm, credentialsRoleArn, required.get());
        }
    }

    /** The DynamoDB table of a name in the state machine's Region, as its task's call finds it; null for none. */
    private Function<String, TableDefinition> dynamoDbTables(StateMachine sm) {
        if (dynamoDb == null) {
            return null;
        }
        Scope scope = dynamoDb.scope(AwsArnUtils.parse(sm.getStateMachineArn()).region());
        return name -> dynamoDb.tables().findTable(scope, name).orElse(null);
    }

    /**
     * A Distributed Map's runs, reads and writes are evaluated as its execution role, before the call that needs them.
     * An execution with a mock test case is evaluated too: a test case cannot mock a Map state, so its calls stay
     * real, as an unmocked task's call in that execution does and is evaluated.
     */
    private void authorizeMap(StateMachine sm, String refusedError, List<Permission> permissions) {
        if (iamEnforcementEnabled()) {
            lambdaTaskAuthorizer.authorizeMap(sm, refusedError, permissions);
        }
    }

    /**
     * What a Distributed Map's execution role needs before its Map Run starts a child, as the Step Functions guide's
     * policy for running one grants it ("Step Functions needs appropriate permissions to allow the state machine role
     * to invoke the StartExecution API action for the Distributed Map state"): each action of that policy on the
     * resource type the state machine is of, on the state machine, a version's ARN naming its state machine. Refused,
     * the run starts no child and the state fails with States.Runtime, naming the refusal, as on AWS. A table giving
     * the run no check on a state machine is a broken table, and fails the execution rather than skip the check. A run
     * redriven also needs the guide's policy for redriving one, on the executions of its Standard children.
     */
    private void authorizeMapRun(StateMachine sm, List<IamAuthorizedActions.TaskCheck> checks, String arn) {
        if (!iamEnforcementEnabled()) {
            return;
        }
        List<Permission> permissions = new ArrayList<>();
        for (IamAuthorizedActions.TaskCheck check : checks) {
            String namespace = check.action().substring(0, check.action().indexOf(':'));
            String resource = RequestResources.checkedAs(namespace, check.type(), arn);
            if (RequestResources.isOfType(namespace, check.type(), resource)) {
                permissions.add(new Permission(check.action(), resource));
            }
        }
        if (permissions.isEmpty()) {
            throw new IllegalStateException("The vendored IAM table gives a Distributed Map's run no check on "
                    + arn + ": " + checks);
        }
        lambdaTaskAuthorizer.authorizeMap(sm, "States.Runtime", permissions);
    }

    /**
     * Whether a {@code .sync} task may make the call cancelling its job, by the operation it calls and the request it
     * sends that operation: Step Functions makes it, best effort, as the role the task's calls run as ("it is possible
     * that Step Functions will be unable to cancel the task. Reasons for this include, but are not limited to: Your
     * IAM execution role lacks permission to make the corresponding API call"). A call that role may not make is not
     * made, and the job runs on ("you may accrue additional charges while it continues to run").
     */
    @FunctionalInterface
    interface CancelGuard {

        /** A guard allowing every call, for a job Floci itself drops rather than one a task stops cancelling. */
        CancelGuard ANY = request -> true;

        /**
         * Whether the call cancelling the job may be made with {@code request}: the one the guide's policy for the
         * task grants ({@link TaskPermissions#cancelAction}).
         */
        boolean allows(JsonNode request);
    }

    /**
     * The guard of the calls cancelling the job of {@code integration}'s {@code .sync} task: each checked, as the same
     * call made directly is, against the role the task's calls run as, its {@code Credentials} role or else the
     * execution role, on the resources of the account the task's calls run in, as the call starting the job is. A
     * refused one is logged and not made.
     *
     * @param taskAccount the account of the {@code Credentials} role the task's calls run in, or null for the state
     *                    machine's
     */
    private CancelGuard cancelGuard(StateMachine sm, String credentialsRoleArn, String taskAccount,
                                    StatesIntegration integration) {
        return request -> {
            if (!iamEnforcementEnabled()) {
                return true;
            }
            String call = TaskPermissions.cancelAction(integration);
            Optional<String> refusal = lambdaTaskAuthorizer.cancelRefusal(sm, credentialsRoleArn,
                    TaskPermissions.cancelling(call, request, NestedTaskCredentials.inAccount(sm, taskAccount),
                            ecsService,
                            new TaskPermissions.RequestLookups(passedRoleLookups, dynamoDbTables(sm),
                                    lambdaTaskAuthorizer::checkContexts)));
            refusal.ifPresent(reason -> LOG.warnv("{0} was not made to cancel a .sync job, which runs on: {1}",
                    call, reason));
            return refusal.isEmpty();
        };
    }

    private boolean iamEnforcementEnabled() {
        return config != null && config.services() != null && config.services().iam() != null
                && config.services().iam().enforcementEnabled();
    }

    /** {@code accountId} is null for the account the task's calls run in, the state machine's or its role's. */
    private LambdaFunction resolveLambdaFunction(String accountId, String region, String name, String qualifier) {
        try {
            return accountId == null
                    ? targetResolver.resolveInvokeTarget(region, name, qualifier)
                    : targetResolver.resolveInvokeTargetForAccount(accountId, region, name, qualifier);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /**
     * Reports that a pending custom resource is still making progress, if this payload belongs to
     * one. The Step Functions Task path drives a CDK provider-framework waiter's {@code
     * framework.isComplete} polls straight through {@link LambdaExecutorService}, bypassing {@link
     * io.floci.aws.services.lambda.LambdaService#invoke} and the liveness hook it
     * carries -- so this poll would otherwise never reset the resource's idle budget in {@link
     * io.floci.aws.services.cloudformation.CustomResourceResponseStore}.
     */
    private void reportCustomResourceLiveness(byte[] payload) {
        if (customResourceLiveness == null) {
            return;
        }
        CustomResourceLiveness.tokenIn(payload).ifPresent(customResourceLiveness::touch);
    }

    private FailStateException lambdaFunctionFailure(String functionName, InvokeResult result) {
        byte[] responsePayload = result.getPayload();
        String cause = responsePayload == null ? null : new String(responsePayload, StandardCharsets.UTF_8);
        if (responsePayload == null || responsePayload.length == 0) {
            LOG.warnf("Lambda function %s returned FunctionError %s without an error payload; using Exception",
                    functionName, result.getFunctionError());
            return new FailStateException("Exception", cause);
        }

        try {
            JsonNode errorPayload = objectMapper.readTree(responsePayload);
            JsonNode errorType = errorPayload.path("errorType");
            if (errorType.isString() && !errorType.stringValue(null).isBlank()) {
                return new FailStateException(errorType.stringValue(null), cause);
            }
            LOG.warnf("Lambda function %s returned FunctionError %s without a non-empty textual errorType; "
                            + "using Exception",
                    functionName, result.getFunctionError());
        } catch (JacksonException e) {
            LOG.warnf("Lambda function %s returned an invalid FunctionError payload; using Exception: %s",
                    functionName, e.getMessage());
        }
        return new FailStateException("Exception", cause);
    }

    /**
     * @param credentials the task's resolved {@code Credentials}, read only under IAM enforcement or
     *                    for a Lambda or service task, or null when the task runs as the execution role
     * @param taskAccount the account of the {@code Credentials} role the task's calls run in, or null for the
     *                    state machine's
     * @param jobSubmitted called with the response of the call that started a {@code .sync} job,
     *                     once it has returned and before the job is waited on
     */
    private JsonNode invokeResource(String resource, JsonNode input, StateMachine sm, String taskToken,
                                    String executionArn, long executionDeadlineNanos, long taskDeadlineNanos,
                                    JsonNode rawParameters, JsonNode credentials, String taskAccount,
                                    Consumer<JsonNode> jobSubmitted) throws Exception {
        String credentialsRoleArn = credentials == null ? null : JsonNodes.asText(credentials.path("RoleArn"), null);
        // Support Lambda resources: direct ARN or optimized integration
        String functionName = null;
        String functionRef = null;
        JsonNode lambdaPayload = input;
        boolean optimizedLambdaInvoke = false;
        StatesIntegration integration = StatesIntegration.parse(resource).orElse(null);

        if (resource.contains(":lambda:") && resource.contains(":function:")) {
            // Direct Lambda ARN: arn:<partition>:lambda:region:account:function:name[:qualifier]
            functionRef = resource;
            functionName = extractLambdaFunctionName(resource);
        } else if (integration != null && integration.is("lambda", "invoke")) {
            // Optimized Lambda integration — function name and payload come from resolved input
            optimizedLambdaInvoke = true;
            String fnRef = JsonNodes.asText(input.path("FunctionName"), null);
            if (fnRef != null) {
                functionRef = fnRef;
                functionName = extractLambdaFunctionName(fnRef);
            }
            JsonNode payload = input.path("Payload");
            if (!payload.isMissingNode()) {
                lambdaPayload = payload;
            }
        }

        if (functionName != null) {
            AwsArnUtils.Arn stateMachineArn = AwsArnUtils.parse(sm.getStateMachineArn());
            LambdaArnUtils.ResolvedFunctionRef ref;
            try {
                ref = LambdaArnUtils.resolveWithQualifier(functionRef,
                        optimizedLambdaInvoke ? JsonNodes.asText(input.path("Qualifier"), null) : null);
            } catch (AwsException e) {
                throw new FailStateException("Lambda." + e.getErrorCode(), e.getMessage());
            }
            // The optimized integration calls Lambda's Invoke in the state machine's region, which
            // refuses a function ARN from another region. A function ARN otherwise names its own
            // account and region, never a same-named function of the state machine's.
            if (optimizedLambdaInvoke && ref.region() != null && !ref.region().equals(stateMachineArn.region())) {
                throw new FailStateException("Lambda.InvalidParameterValueException",
                        "Region '" + ref.region() + "' in ARN does not match request region '"
                                + stateMachineArn.region() + "'");
            }
            String region = ref.region() != null ? ref.region() : stateMachineArn.region();
            // A function named without its account is the one of the account the task's calls run in.
            String callerAccount = taskAccount != null ? taskAccount : stateMachineArn.accountId();
            String accountId = ref.account() == null || ref.account().equals(callerAccount) ? null : ref.account();
            String invokedQualifier = ref.qualifier();
            // The task invokes the function as its role: the execution role, or the role its
            // Credentials name once the execution role has assumed it. The role's policies or the
            // function's have to allow the call, and both when the function is in another account.
            if (iamEnforcementEnabled()) {
                String invokingRoleArn = sm.getRoleArn();
                if (credentialsRoleArn != null) {
                    Optional<String> assumeRefusal = lambdaTaskAuthorizer.assumeRefusal(sm.getRoleArn(),
                            credentialsRoleArn, sm.getStateMachineArn());
                    if (assumeRefusal.isPresent()) {
                        throw new FailStateException("States.Permissions", assumeRefusal.get());
                    }
                    invokingRoleArn = credentialsRoleArn;
                }
                String functionArn = LambdaArnUtils.functionArn(functionRef, stateMachineArn.partition(), region,
                        callerAccount);
                if (invokedQualifier != null && extractLambdaQualifier(functionRef) == null) {
                    functionArn += ":" + invokedQualifier;
                }
                Optional<String> refusal = lambdaTaskAuthorizer.refusal(invokingRoleArn, functionArn);
                if (refusal.isPresent()) {
                    throw new FailStateException("Lambda.AccessDeniedException", refusal.get());
                }
            }
            LambdaFunction fn = resolveLambdaFunction(accountId, region, functionName, invokedQualifier);
            if (fn == null) {
                // A missing function is a task failure on AWS, so it must stay reachable for
                // Retry and Catch instead of surfacing as States.Runtime.
                throw new FailStateException("Lambda.ResourceNotFoundException",
                        "Lambda function not found: " + functionName);
            }

            byte[] payloadBytes = objectMapper.writeValueAsString(lambdaPayload).getBytes();
            reportCustomResourceLiveness(payloadBytes);
            InvokeResult result;
            try {
                result = invokedQualifier == null
                        ? lambdaExecutor.invoke(fn, payloadBytes, InvocationType.RequestResponse)
                        : lambdaExecutor.invoke(fn, payloadBytes, InvocationType.RequestResponse, 0, invokedQualifier);
            } catch (AwsException e) {
                throw new FailStateException("Lambda." + e.getErrorCode(), e.getMessage());
            }

            if (result.getFunctionError() != null) {
                throw lambdaFunctionFailure(functionName, result);
            }

            byte[] responseBytes = result.getPayload();
            JsonNode functionOutput = responseBytes != null && responseBytes.length > 0
                    ? objectMapper.readTree(responseBytes)
                    : NullNode.getInstance();

            // A direct function ARN yields only the function output, while the optimized
            // integration nests it in the Invoke response metadata.
            if (!optimizedLambdaInvoke) {
                return functionOutput;
            }
            ObjectNode invokeResponse = objectMapper.createObjectNode();
            invokeResponse.put("ExecutedVersion", fn.getVersion());
            invokeResponse.set("Payload", functionOutput);
            invokeResponse.put("StatusCode", result.getStatusCode());
            return invokeResponse;
        }

        if (integration == null) {
            return invokeNonIntegrationResource(resource, input, taskToken, sm.getRoleArn());
        }

        // AWS SDK integrations support Request Response and .waitForTaskToken only, never Run a Job,
        // so a .sync or .sync:2 form is refused before anything is called.
        if (integration.sdk() && integration.suffix().startsWith(".sync")) {
            throw OptimizedIntegrations.unsupported(integration);
        }

        if (iamEnforcementEnabled()) {
            authorizeTask(integration, input, sm, credentials, taskToken, taskAccount);
        }

        if (integration.is("apigateway", "invoke") && integration.suffix().isEmpty()) {
            try {
                return apiGatewayTaskInvoker.invoke(input, sm, credentialsRoleArn);
            } catch (AwsException error) {
                throw new FailStateException("ApiGateway." + error.getHttpStatus(), error.getMessage());
            }
        }

        // DynamoDB optimized integrations (4 actions)
        if (integration.isOptimizedService("dynamodb")) {
            String operation = integration.api();
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            try {
                return invokeDynamoDb(operation, input, region,
                        callingRole(sm, credentialsRoleArn));
            } catch (AwsException e) {
                throw new FailStateException("DynamoDB." + e.getErrorCode(), e.getMessage());
            }
        }

        // AWS SDK service integrations: DynamoDB
        if (integration.isSdkService("dynamodb")) {
            String camelCaseAction = integration.api();
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeAwsSdkDynamoDb(camelCaseAction, input, region,
                    callingRole(sm, credentialsRoleArn));
        }

        // AWS SDK service integrations: Redshift Data API (provisioned clusters and Serverless workgroups)
        if (integration.isSdkService("redshiftdata") && integration.suffix().isEmpty()) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeAwsSdkRedshiftData(integration, input, region);
        }

        // AWS SDK service integration: RDS Data API ExecuteStatement
        if (integration.isSdk("rdsdata", "executeStatement")) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeAwsSdkRdsData(input, region);
        }

        // SQS optimized integration
        if (integration.is("sqs", "sendMessage")) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeOptimizedSqsSendMessage(input, region);
        }

        // HTTP optimized integration
        if (integration.is("http", "invoke")) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeHttp(input, region);
        }

        // AWS SDK service integration: SQS SendMessage
        if (integration.isSdk("sqs", "sendMessage")) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeAwsSdkSqsSendMessage(input, region);
        }

        // SNS optimized integration
        if (integration.is("sns", "publish")) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeSnsPublish(input, region, "SNS.");
        }

        // AWS SDK service integration: SNS Publish
        if (integration.isSdk("sns", "publish")) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeSnsPublish(input, region, "Sns.");
        }

        // AWS SDK service integration: CloudFormation (query protocol → JSON)
        if (integration.isSdkService("cloudformation")) {
            String action = integration.api();
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeAwsSdkCloudFormation(action, input, region);
        }

        // AWS SDK service integration: EC2 DescribeRegions
        if (integration.isSdk("ec2", "describeRegions")) {
            return invokeAwsSdkEc2DescribeRegions(sm.getStateMachineArn());
        }

        // S3 PutObject — optimized and aws-sdk integrations
        if (integration.is("s3", "putObject") || integration.isSdk("s3", "putObject")) {
            return invokeS3PutObject(input);
        }

        if (SdkManagementTaskInvoker.supports(integration)) {
            return sdkManagementTaskInvoker.invoke(integration, input,
                    regionResolver.regionOf(sm.getStateMachineArn()));
        }

        // ECS optimized integration: arn:<partition>:states:::ecs:runTask (request-response, .sync, .waitForTaskToken).
        // The .waitForTaskToken suffix is already stripped by executeTaskState, so a waitForTaskToken
        // variant arrives here as the bare runTask resource and simply launches the task while the token
        // future blocks for SendTaskSuccess.
        if (integration.isAnySuffix("ecs", "runTask")) {
            // AWS defines request-response, .sync and .waitForTaskToken for ecs:runTask, so any other
            // pattern (.sync:2) is refused before a task is launched rather than after.
            String suffix = integration.suffix();
            if (!suffix.isEmpty() && !".sync".equals(suffix) && !".waitForTaskToken".equals(suffix)) {
                throw OptimizedIntegrations.unsupported(integration);
            }
            // A non-null taskToken means the original resource ended with .waitForTaskToken (stripped
            // upstream). Its failure semantics match .sync — a task placement failure fails the state —
            // whereas request-response returns the {Tasks,Failures} envelope without failing the state.
            String mode = taskToken != null
                    ? ".waitForTaskToken"
                    : integration.suffix();
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeEcsRunTask(mode, input, region, executionArn, executionDeadlineNanos, taskDeadlineNanos,
                    jobSubmitted, cancelGuard(sm, credentialsRoleArn, taskAccount, integration));
        }

        // EMR optimized integrations: request-response and .sync. AWS supports no .waitForTaskToken
        // variant, so one carrying a token falls through to Unsupported resource.
        if (integration.isOptimizedService("elasticmapreduce") && taskToken == null) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeEmr(integration, input, region, executionArn, executionDeadlineNanos, taskDeadlineNanos,
                    jobSubmitted, cancelGuard(sm, credentialsRoleArn, taskAccount, integration));
        }

        // EMR Serverless optimized integrations: request-response and .sync, with no .waitForTaskToken
        // variant either.
        if (integration.isOptimizedService("emr-serverless") && taskToken == null) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeEmrServerless(integration, input, region, executionArn, executionDeadlineNanos,
                    taskDeadlineNanos, jobSubmitted, cancelGuard(sm, credentialsRoleArn, taskAccount, integration));
        }

        if (integration.isOptimizedService("sagemaker") && taskToken == null) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeSageMaker(integration, input, region, executionArn, executionDeadlineNanos,
                    taskDeadlineNanos, jobSubmitted, cancelGuard(sm, credentialsRoleArn, taskAccount, integration));
        }

        if (SageMakerTaskInvoker.servesRuntime(integration)) {
            return sageMakerTaskInvoker.invokeEndpoint(input, regionResolver.regionOf(sm.getStateMachineArn()));
        }

        // AWS SDK service integrations: Step Functions
        if (integration.isSdkService("sfn") && TaskPermissions.SFN_SDK.contains(integration.api())) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeAwsSdkSfn(integration, input, region,
                    callingRole(sm, credentialsRoleArn));
        }

        // AWS SDK service integrations: EventBridge Scheduler
        if (integration.isSdkService("scheduler") && TaskPermissions.SCHEDULER.contains(integration.api())) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeAwsSdkScheduler(integration, input, region);
        }

        // EventBridge optimized integration
        if (integration.is("events", "putEvents")) {
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeOptimizedPutEvents(input, region, AwsArnUtils.parse(sm.getStateMachineArn()).accountId());
        }

        // Nested state machine integration
        if (integration.isAnySuffix("states", "startExecution")) {
            String mode = integration.suffix();
            String region = regionResolver.regionOf(sm.getStateMachineArn());
            return invokeNestedStateMachine(mode, input, region, executionArn, executionDeadlineNanos,
                    taskDeadlineNanos, rawParameters, jobSubmitted,
                    cancelGuard(sm, credentialsRoleArn, taskAccount, integration));
        }

        if (SdkActionTaskInvoker.supports(integration)) {
            return invokeSdkAction(integration, input, regionResolver.regionOf(sm.getStateMachineArn()),
                    callingRole(sm, credentialsRoleArn), executionDeadlineNanos, taskDeadlineNanos);
        }

        throw new FailStateException("States.TaskFailed", "Unsupported resource: " + resource);
    }

    /** Calls the service under the two clocks a {@code .sync} wait has, as {@link #sleepOrTimeOutTask} reads them. */
    private JsonNode invokeSdkAction(StatesIntegration integration, JsonNode input, String region, String roleArn,
                                     long executionDeadlineNanos, long taskDeadlineNanos) {
        long remainingNanos = Math.min(executionDeadlineNanos, taskDeadlineNanos) - nanoTime.getAsLong();
        try {
            return sdkActionTaskInvoker.invoke(integration, input, region, roleArn,
                    Duration.ofNanos(Math.max(remainingNanos, 1)));
        } catch (SdkActionCaller.TimedOutException e) {
            if (executionDeadlineNanos <= taskDeadlineNanos) {
                throw new ExecutionTimedOutException();
            }
            throw new TaskTimedOutException("States.Timeout");
        }
    }

    /**
     * A Task resource that is not a service-integration id: an activity ARN, or something this
     * emulator does not implement.
     */
    private JsonNode invokeNonIntegrationResource(String resource, JsonNode input, String taskToken,
                                                  String roleArn) throws Exception {
        // Activity resource: arn:<partition>:states:{region}:{account}:activity:{name}
        if (isActivityArn(resource)) {
            if (taskToken == null) {
                throw new FailStateException("States.TaskFailed",
                        "Activity resource requires waitForTaskToken: " + resource);
            }
            String inputStr = objectMapper.writeValueAsString(input);
            try {
                sfnService.get().enqueueActivityTask(resource, taskToken, inputStr, roleArn);
            } catch (AwsException e) {
                throw new ActivityNotScheduledException(e);
            }
            return NullNode.getInstance(); // caller blocks via token future
        }

        throw new FailStateException("States.TaskFailed",
                "Unsupported resource: " + resource);
    }

    /** An {@code aws-sdk:cloudformation} task, which the handler answers without a request to Floci's endpoint. */
    private JsonNode invokeAwsSdkCloudFormation(String action, JsonNode input, String region) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        flattenQueryParams(input, "", params);
        Response answer;
        try {
            answer = cloudFormationHandler.handle(SdkModels.operationName(action), params, region);
        } catch (AwsException e) {
            answer = AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), null, e.getHttpStatus());
        } catch (Exception e) {
            answer = AwsQueryResponse.error("InternalFailure", AwsErrorMessages.describe(e), null, 500);
        }
        try {
            return SdkActionCaller.readXml("cloudformation", action, answer.getStatus(), (String) answer.getEntity());
        } catch (AwsException e) {
            throw SdkActionTaskInvoker.failure(e);
        }
    }

    /**
     * The regions of the partition the state machine lives in. The partition is read from its ARN,
     * so a state machine in a region no partition publishes (allowed by
     * {@code floci.partitions.allow-unknown-regions}) lists the regions of the partition its ARN
     * was minted in.
     */
    private JsonNode invokeAwsSdkEc2DescribeRegions(String stateMachineArn) {
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode regions = objectMapper.createArrayNode();
        AwsPartition partition = AwsPartitions.find(AwsArnUtils.parse(stateMachineArn).partition())
                .orElseGet(() -> AwsPartitions.forRegionOrCommercial(regionResolver.regionOf(stateMachineArn)));
        for (AwsPartition.Region name : ec2Service.describeRegions(partition, false)) {
            ObjectNode region = objectMapper.createObjectNode();
            region.put("RegionName", name.id());
            region.put("Endpoint", partition.regionalHostname("ec2", name.id()));
            region.put("OptInStatus", ec2Service.regionOptInStatus(name));
            regions.add(region);
        }
        result.set("Regions", regions);
        return result;
    }

    private JsonNode invokeS3PutObject(JsonNode input) {
        String bucket = JsonNodes.asText(input.path("Bucket"), null);
        String key = JsonNodes.asText(input.path("Key"), null);
        if (bucket == null || key == null) {
            throw new FailStateException("S3.InvalidRequest", "Bucket and Key are required");
        }
        JsonNode body = input.path("Body");
        byte[] data;
        if (body.isMissingNode() || body.isNull()) {
            data = new byte[0];
        } else if (body.isValueNode()) {
            data = JsonNodes.asText(body).getBytes(StandardCharsets.UTF_8);
        } else {
            data = body.toString().getBytes(StandardCharsets.UTF_8);
        }
        try {
            S3Object stored = s3Service.putObject(bucket, key, data, "application/octet-stream", new HashMap<>());
            ObjectNode result = objectMapper.createObjectNode();
            if (stored != null && stored.getETag() != null) {
                result.put("ETag", stored.getETag());
            }
            return result;
        } catch (AwsException e) {
            throw new FailStateException("S3." + e.getErrorCode(), e.getMessage());
        }
    }

    /** Flattens a JSON object into AWS Query parameters (lists → {@code key.member.N}). */
    private void flattenQueryParams(JsonNode node, String prefix, MultivaluedMap<String, String> out) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
                flattenQueryParams(entry.getValue(), key, out);
            }
        } else if (node.isArray()) {
            int i = 1;
            for (JsonNode item : node) {
                flattenQueryParams(item, prefix + ".member." + i, out);
                i++;
            }
        } else {
            out.add(prefix, JsonNodes.asText(node));
        }
    }

    static String capitalizeFirst(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /**
     * The {@code arn:aws:states:::aws-sdk:sfn:*} family. Every one of these calls Step Functions'
     * own API and returns its raw response, which is what separates
     * {@code aws-sdk:sfn:startExecution} from the optimized {@code states:startExecution}
     * handled by {@link #invokeNestedStateMachine}.
     *
     * @param callerRoleArn the role the task calls the API as: its {@code Credentials} role, else the execution's
     */
    private JsonNode invokeAwsSdkSfn(StatesIntegration integration, JsonNode input, String region,
                                     String callerRoleArn) throws Exception {
        return switch (integration.api()) {
            case "startExecution" -> invokeAwsSdkSfnStartExecution(input, region);
            case "startSyncExecution" -> invokeAwsSdkSfnStartSyncExecution(integration, input, region, callerRoleArn);
            case "sendTaskSuccess" -> invokeAwsSdkSfnSendTaskSuccess(input);
            case "sendTaskFailure" -> invokeAwsSdkSfnSendTaskFailure(input);
            case "describeMapRun" -> invokeAwsSdkSfnDescribeMapRun(input);
            default -> throw OptimizedIntegrations.unsupported(integration);
        };
    }

    /**
     * An {@code aws-sdk:} Task failure carries the name of the SDK exception class, which always
     * ends in {@code Exception}. AWS answers a missing state machine with
     * {@code Sfn.StateMachineDoesNotExistException}, while the StartExecution wire response names
     * that same error {@code StateMachineDoesNotExist}.
     */
    static String sdkExceptionName(String service, String errorCode) {
        return errorCode.endsWith("Exception")
                ? service + "." + errorCode
                : service + "." + errorCode + "Exception";
    }

    /**
     * The optimized {@code states:startExecution} integration names a refused StartExecution with the
     * {@code StepFunctions.} prefix on AWS, e.g. {@code StepFunctions.ExecutionAlreadyExistsException},
     * where {@code aws-sdk:sfn:startExecution} uses the {@code Sfn.} prefix. Only the prefix differs;
     * the {@code Exception}-suffix rule is the one {@link #sdkExceptionName} already applies.
     */
    private static String optimizedSfnErrorName(String errorCode) {
        return sdkExceptionName("StepFunctions", errorCode);
    }

    private static String sdkTimestamp(double epochSeconds) {
        return SDK_TIMESTAMP.format(Instant.ofEpochMilli(Math.round(epochSeconds * 1000)));
    }

    /**
     * Reads an SDK payload argument such as {@code Input} or {@code Output}. Its AWS type is a JSON
     * string; AWS also accepts the object form and serializes it, and an absent one is an empty
     * object.
     */
    private String sdkPayload(JsonNode node) throws Exception {
        if (node.isMissingNode() || node.isNull()) {
            return "{}";
        }
        return node.isString() ? JsonNodes.asText(node) : objectMapper.writeValueAsString(node);
    }

    /**
     * The role a task calls an API as: its {@code Credentials} role, {@code credentialsRoleArn}, else the role of the
     * state machine's execution.
     */
    private static String callingRole(StateMachine sm, String credentialsRoleArn) {
        return credentialsRoleArn == null ? sm.getRoleArn() : credentialsRoleArn;
    }

    /**
     * AWS SDK integration for {@code sfn:startExecution}. Both this and the optimized
     * {@code states:startExecution} return {@code ExecutionArn} and {@code StartDate}; the
     * optimized one carries {@code StartDate} in epoch milliseconds, this one as an ISO-8601
     * string. Neither waits for the child.
     */
    private JsonNode invokeAwsSdkSfnStartExecution(JsonNode input, String region) throws Exception {
        String smArn = JsonNodes.asText(input.path("StateMachineArn"), null);
        if (smArn == null || smArn.isBlank()) {
            throw new FailStateException("Sfn.InvalidArnException",
                    "StateMachineArn is required for StartExecution");
        }
        Execution exec;
        try {
            exec = sfnService.get().startExecution(smArn, JsonNodes.asText(input.path("Name"), null),
                    sdkPayload(input.path("Input")), region);
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("Sfn", e.getErrorCode()), e.getMessage());
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ExecutionArn", exec.getExecutionArn());
        response.put("StartDate", sdkTimestamp(exec.getStartDate()));
        return response;
    }

    /**
     * AWS SDK integration for {@code sfn:describeMapRun}. The SDK names every field in PascalCase
     * and renders both dates as ISO-8601, where the wire response of the same run carries epoch
     * seconds. Recasing that response is what keeps the two renderings of a Map run in step.
     */
    private JsonNode invokeAwsSdkSfnDescribeMapRun(JsonNode input) {
        String mapRunArn = JsonNodes.asText(input.path("MapRunArn"), null);
        if (mapRunArn == null || mapRunArn.isBlank()) {
            throw new FailStateException("Sfn.InvalidArnException",
                    "MapRunArn is required for DescribeMapRun");
        }
        MapRun mapRun;
        try {
            mapRun = sfnService.get().describeMapRun(mapRunArn);
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("Sfn", e.getErrorCode()), e.getMessage());
        }
        ObjectNode response = (ObjectNode) recaseKeys(objectMapper,
                StepFunctionsJsonHandler.describeMapRunResponse(objectMapper, mapRun), true);
        response.put("StartDate", sdkTimestamp(mapRun.getStartDate()));
        if (response.has("StopDate")) {
            response.put("StopDate", sdkTimestamp(mapRun.getStopDate()));
        }
        return response;
    }

    /**
     * AWS SDK integration for {@code sfn:sendTaskSuccess}. AWS fails the calling task with
     * {@code Sfn.InvalidTokenException} when the token names no waiting task, so a token that
     * resolved nothing is never reported as a delivered result.
     */
    private JsonNode invokeAwsSdkSfnSendTaskSuccess(JsonNode input) throws Exception {
        String taskToken = JsonNodes.asText(input.path("TaskToken"), null);
        try {
            sfnService.get().sendTaskSuccess(taskToken, sdkPayload(input.path("Output")));
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("Sfn", e.getErrorCode()), e.getMessage());
        }
        return objectMapper.createObjectNode();
    }

    /** AWS SDK integration for {@code sfn:sendTaskFailure}, token semantics as in SendTaskSuccess. */
    private JsonNode invokeAwsSdkSfnSendTaskFailure(JsonNode input) {
        String taskToken = JsonNodes.asText(input.path("TaskToken"), null);
        try {
            sfnService.get().sendTaskFailure(taskToken, JsonNodes.asText(input.path("Cause"), null),
                    JsonNodes.asText(input.path("Error"), null));
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("Sfn", e.getErrorCode()), e.getMessage());
        }
        return objectMapper.createObjectNode();
    }

    /**
     * AWS SDK integrations for Scheduler. Create and update parse the full schedule request and
     * return its ARN. Delete accepts only the schedule identity and returns the empty SDK response.
     * Service and parsing failures stay inside the translation that makes them reachable for
     * {@code Retry} and {@code Catch}.
     */
    private JsonNode invokeAwsSdkScheduler(StatesIntegration integration, JsonNode input, String region) {
        String action = integration.api();
        boolean deleting = "deleteSchedule".equals(action);
        boolean creating = "createSchedule".equals(action);
        try {
            if (deleting) {
                schedulerService.deleteSchedule(JsonNodes.asText(input.path("Name"), null),
                        JsonNodes.asText(input.path("GroupName"), null), region);
                return objectMapper.createObjectNode();
            }
            ScheduleRequest request = schedulerController.parseScheduleRequest(
                    normalizeAwsSdkSchedulerInput(input));
            request.setName(JsonNodes.asText(input.path("Name"), null));
            Schedule schedule = creating
                    ? schedulerService.createSchedule(request, region)
                    : schedulerService.updateSchedule(request, region);
            ObjectNode response = objectMapper.createObjectNode();
            response.put("ScheduleArn", schedule.getArn());
            return response;
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("Scheduler", e.getErrorCode()), e.getMessage());
        }
    }

    /** Converts SDK task values to the representations used by the Scheduler wire parser. */
    private JsonNode normalizeAwsSdkSchedulerInput(JsonNode input) {
        JsonNode normalized = input.deepCopy();
        if (normalized instanceof ObjectNode object) {
            normalizeAwsSdkSchedulerTimestamp(object, "StartDate");
            normalizeAwsSdkSchedulerTimestamp(object, "EndDate");
            normalizeAwsSdkSchedulerTargetInput(object);
            if (object.get("Target") instanceof ObjectNode target) {
                object.set("Target", EcsTargetShape.toApi(target, Set.of()));
            }
        }
        return normalized;
    }

    private void normalizeAwsSdkSchedulerTargetInput(ObjectNode input) {
        JsonNode target = input.get("Target");
        if (!(target instanceof ObjectNode targetObject)) {
            return;
        }
        JsonNode value = targetObject.get("Input");
        if (value == null || value.isNull() || value.isString()) {
            return;
        }
        targetObject.put("Input", value.toString());
    }

    private void normalizeAwsSdkSchedulerTimestamp(ObjectNode input, String field) {
        JsonNode value = input.get(field);
        if (value == null || value.isNull() || value.isNumber()) {
            return;
        }
        if (!value.isString()) {
            throw malformedAwsSdkSchedulerTimestamp(field);
        }
        try {
            Instant instant = Instant.parse(value.stringValue(null));
            input.put(field, instant.getEpochSecond() + instant.getNano() / 1_000_000_000d);
        } catch (DateTimeParseException ignored) {
            // AWS exposes SDK timestamp deserialization failures as SerializationException.
            throw malformedAwsSdkSchedulerTimestamp(field);
        }
    }

    private static AwsException malformedAwsSdkSchedulerTimestamp(String field) {
        return new AwsException("SerializationException", field + " must be an RFC 3339 timestamp.", 400);
    }

    /**
     * Optimized EventBridge integration for {@code events:putEvents}. The task result is the
     * PutEvents response itself, and one failed entry fails the whole task with
     * {@code EventBridge.FailedEntry}, carrying the response as the cause so the caller can see
     * which entry it was.
     */
    private JsonNode invokeOptimizedPutEvents(JsonNode input, String region, String machineAccount) throws Exception {
        JsonNode request = normalizeOptimizedPutEventsInput(input);
        JsonNode entries = request.path("Entries");
        Map<String, List<Integer>> byAccount = new LinkedHashMap<>();
        if (entries.isArray()) {
            for (int i = 0; i < entries.size(); i++) {
                byAccount.computeIfAbsent(NestedTaskCredentials.putEventsAccount(entries.get(i), machineAccount),
                        account -> new ArrayList<>()).add(i);
            }
        }
        if (byAccount.size() < 2) {
            String account = byAccount.isEmpty() ? null : byAccount.keySet().iterator().next();
            return putEventsResult(RequestScopes.callAsChecked(account, () -> putEvents(request, region)));
        }
        // Entries reaching buses of different accounts: each account's go there, answered in request order.
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode resultEntries = objectMapper.createArrayNode();
        JsonNode[] answered = new JsonNode[entries.size()];
        int failed = 0;
        for (Map.Entry<String, List<Integer>> group : byAccount.entrySet()) {
            ObjectNode part = ((ObjectNode) request).deepCopy();
            ArrayNode partEntries = part.putArray("Entries");
            group.getValue().forEach(index -> partEntries.add(entries.get(index)));
            JsonNode partResult = RequestScopes.callAsChecked(group.getKey(), () -> putEvents(part, region));
            failed += JsonNodes.asInt(partResult.path("FailedEntryCount"), 0);
            for (int i = 0; i < group.getValue().size(); i++) {
                answered[group.getValue().get(i)] = partResult.path("Entries").path(i);
            }
        }
        for (JsonNode entry : answered) {
            resultEntries.add(entry);
        }
        result.put("FailedEntryCount", failed);
        result.set("Entries", resultEntries);
        return putEventsResult(result);
    }

    private JsonNode putEvents(JsonNode request, String region) {
        Response response;
        try {
            response = eventBridgeHandler.handle("PutEvents", request, region);
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("EventBridge", e.getErrorCode()), e.getMessage());
        }
        if (!(response.getEntity() instanceof JsonNode result)) {
            throw new FailStateException("EventBridge.SdkClientException", "PutEvents returned no response body");
        }
        return result;
    }

    private JsonNode putEventsResult(JsonNode result) {
        if (JsonNodes.asInt(result.path("FailedEntryCount"), 0) > 0) {
            throw new FailStateException("EventBridge.FailedEntry", objectMapper.writeValueAsString(result));
        }
        return result;
    }

    private JsonNode normalizeOptimizedPutEventsInput(JsonNode input) {
        JsonNode normalized = input.deepCopy();
        JsonNode entries = normalized.path("Entries");
        if (entries.isArray()) {
            for (JsonNode entry : entries) {
                JsonNode detail = entry.get("Detail");
                if (entry.isObject() && detail != null && detail.isObject()) {
                    ((ObjectNode) entry).put("Detail", objectMapper.writeValueAsString(detail));
                }
            }
        }
        return normalized;
    }

    /**
     * AWS SDK integration for {@code sfn:startSyncExecution}, the way an EXPRESS child workflow is
     * called. It differs from the optimized {@code states:startExecution.sync} integration in three
     * ways: the child must be EXPRESS, the response envelope is the SDK's StartSyncExecution
     * response rather than the DescribeExecution one, and a child execution that fails is reported
     * through {@code Status} rather than failing the calling task. {@code IncludedData} of
     * {@code METADATA_ONLY} leaves the child's data out, as the API does.
     */
    private JsonNode invokeAwsSdkSfnStartSyncExecution(StatesIntegration integration, JsonNode input, String region,
                                                       String callerRoleArn) throws Exception {
        String smArn = JsonNodes.asText(input.path("StateMachineArn"), null);
        if (smArn == null || smArn.isBlank()) {
            throw new FailStateException("Sfn.InvalidArnException",
                    "StateMachineArn is required for StartSyncExecution");
        }
        JsonNode request = recaseKeys(objectMapper, input, false);
        boolean metadataOnly;
        Execution exec;
        try {
            metadataOnly = StepFunctionsJsonHandler.metadataOnly(request);
            exec = sfnService.get().startSyncExecutionAsRole(capitalizeFirst(integration.api()), smArn,
                    JsonNodes.asText(input.path("Name"), null), sdkPayload(input.path("Input")), region, request,
                    callerRoleArn);
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("Sfn", e.getErrorCode()), e.getMessage());
        }

        ObjectNode envelope = objectMapper.createObjectNode();
        envelope.put("ExecutionArn", exec.getExecutionArn());
        envelope.put("StateMachineArn", exec.getStateMachineArn());
        envelope.put("Name", exec.getName());
        envelope.put("Status", exec.getStatus());
        envelope.put("StartDate", sdkTimestamp(exec.getStartDate()));
        if (exec.getStopDate() != null) {
            envelope.put("StopDate", sdkTimestamp(exec.getStopDate()));
        }
        if (metadataOnly) {
            return envelope;
        }
        if (exec.getInput() != null) {
            envelope.put("Input", exec.getInput());
        }
        if (exec.getOutput() != null) {
            envelope.put("Output", exec.getOutput());
        }
        if (exec.getError() != null) {
            envelope.put("Error", exec.getError());
        }
        if (exec.getCause() != null) {
            envelope.put("Cause", exec.getCause());
        }
        return envelope;
    }

    private JsonNode invokeNestedStateMachine(String mode, JsonNode input, String region, String executionArn,
                                              long executionDeadlineNanos, long taskDeadlineNanos,
                                              JsonNode rawParameters, Consumer<JsonNode> jobSubmitted,
                                              CancelGuard cancels)
            throws Exception {
        long waitGeneration = nestedWaitGeneration();
        String smArn = JsonNodes.asText(input.path("StateMachineArn"), null);
        if (smArn == null || smArn.isBlank()) {
            throw new FailStateException("States.TaskFailed",
                    "StateMachineArn is required for nested state machine execution");
        }
        // Preserve provenance: an Input produced by States.JsonToString is JSON text whose content is the
        // child's wire input (so the child parses it back to an object); any other value is serialized as
        // a JSON value. Also honor Name/Name.$ instead of always generating a random execution name.
        boolean fromJsonToString = NestedExecutionInput.readsInputAsJsonText(rawParameters);
        String childInput = NestedExecutionInput.childInput(input.path("Input"), fromJsonToString, objectMapper);

        // Honor Name/Name.$ without coercion: a string reaches StartExecution as it is, which refuses a bad
        // one. A Name that was SUPPLIED (Name or Name.$ in the raw Parameters) but did not resolve to a string
        // is a runtime error, not a silent fall-through to a generated name; an omitted or null Name generates one.
        JsonNode nameNode = input.path("Name");
        String childName;
        if (nameNode.isString()) {
            childName = JsonNodes.asText(nameNode);
        } else if (!nameNode.isNull() && rawParameters != null && rawParameters.isObject()
                && (rawParameters.has("Name") || rawParameters.has("Name.$"))) {
            throw new FailStateException("States.Runtime",
                    "Nested StartExecution 'Name' must resolve to a string");
        } else {
            childName = null;
        }

        Execution exec;
        try {
            exec = sfnService.get().startExecution(smArn, childName, childInput, region);
        } catch (AwsException e) {
            // A StartExecution refusal (e.g. a reused STANDARD name) is a typed task failure a Catch or
            // Retry can name, not a States.Runtime that nothing can catch. Same bridge as
            // invokeAwsSdkSfnStartExecution, under the prefix this optimized integration reports on AWS.
            throw new FailStateException(optimizedSfnErrorName(e.getErrorCode()), e.getMessage());
        }
        String execArn = exec.getExecutionArn();

        // The StartExecution response as this integration reports it (measured: PascalCase,
        // StartDate in epoch milliseconds). Request-response returns it as the Task result.
        ObjectNode startResponse = objectMapper.createObjectNode();
        startResponse.put("ExecutionArn", execArn);
        startResponse.put("StartDate", Math.round(exec.getStartDate() * 1000));
        if ("".equals(mode)) {
            return startResponse;
        }

        // The job is submitted: AWS records the same response here, before the wait.
        try {
            jobSubmitted.accept(startResponse);
        } catch (RuntimeException e) {
            // The event could not be recorded (the history-event limit): the child has started and
            // the wait that would abort it is never entered, so it is aborted here.
            abortChildExecution(execArn, executionArn, cancels);
            throw e;
        }

        // .sync or .sync:2 waits for terminal publication. Whatever else ends the wait aborts the child, the way
        // AWS does (measured: child ABORTED, no error, the cause below): the Task's own TimeoutSeconds,
        // which fails the state with States.Timeout; the parent execution's budget, which ends it
        // TIMED_OUT; a failure in a sibling Parallel branch, which interrupts this one; and a
        // StopExecution on the parent. Register before reading either execution to cover
        // completion during registration and between a state read and parking.
        ExecutionStatusSubscription waiting = new ExecutionStatusSubscription(exec, nestedWaitParent(executionArn));
        registerNestedWait(waiting, waitGeneration);
        try (waiting) {
            AttemptWatch attempt = new AttemptWatch(executionArn);
            while (true) {
                if (waiting.cancelled()) {
                    abortChildExecution(execArn, executionArn, CancelGuard.ANY);
                    throw new FailStateException("States.TaskFailed", "StepFunctionsService cleared");
                }
                long observed = waiting.version();
                checkNestedTaskDeadline(executionDeadlineNanos, taskDeadlineNanos);
                if (attempt.stopped()) {
                    abortChildExecution(execArn, executionArn, cancels);
                    throw new ExecutionAbortedException();
                }
                Execution current = sfnService.get().describeExecution(execArn);
                String status;
                // Terminal fields are written under this monitor, status last.
                synchronized (current) {
                    status = current.getStatus();
                }
                if ("SUCCEEDED".equals(status)) {
                    return nestedExecutionEnvelope(current, true, ".sync:2".equals(mode));
                }
                if (!"RUNNING".equals(status)) {
                    throw new FailStateException("States.TaskFailed",
                            nestedExecutionEnvelope(current, false, false).toString());
                }
                nestedWaiter.awaitChange(waiting, observed,
                        Math.min(executionDeadlineNanos, taskDeadlineNanos) - nanoTime.getAsLong());
            }
        } catch (TaskTimedOutException | ExecutionTimedOutException | InterruptedException e) {
            abortChildExecution(execArn, executionArn, cancels);
            throw e;
        } finally {
            synchronized (nestedWaits) {
                nestedWaits.remove(waiting);
            }
        }
    }

    private long nestedWaitGeneration() {
        synchronized (nestedWaits) {
            return nestedWaitGeneration;
        }
    }

    private void registerNestedWait(ExecutionStatusSubscription waiting, long generation) {
        synchronized (nestedWaits) {
            if (generation != nestedWaitGeneration) {
                waiting.cancel();
            } else {
                nestedWaits.add(waiting);
            }
        }
    }

    void clearNestedExecutionWaits() {
        synchronized (nestedWaits) {
            nestedWaitGeneration++;
            for (ExecutionStatusSubscription waiting : nestedWaits) {
                waiting.cancel();
            }
            nestedWaits.clear();
        }
    }

    private Execution nestedWaitParent(String executionArn) {
        if (executionArn == null) {
            return null;
        }
        try {
            return RequestScopes.callAs(AwsArnUtils.parse(executionArn).accountId(),
                    () -> sfnService.get().describeExecution(executionArn));
        } catch (AwsException e) {
            LOG.warnv("Parent execution {0} vanished before its nested wait: {1}", executionArn, e.getMessage());
            return null;
        }
    }

    private void checkNestedTaskDeadline(long executionDeadlineNanos, long taskDeadlineNanos) {
        long now = nanoTime.getAsLong();
        if (now >= executionDeadlineNanos) {
            throw new ExecutionTimedOutException();
        }
        if (now >= taskDeadlineNanos) {
            throw new TaskTimedOutException("States.Timeout");
        }
    }

    /**
     * The child's DescribeExecution response as a {@code .sync} or {@code .sync:2} Task reports it
     * (measured on AWS): PascalCase with its keys in alphabetical order, dates in epoch
     * milliseconds, {@code StateMachineAliasArn} and {@code StateMachineVersionArn} only when the
     * child was started through an alias or a version (an alias carries both).
     *
     * <p>A child that SUCCEEDED is the Task result: it carries {@code Output}, {@code OutputDetails}
     * and {@code RedriveStatusReason}, and {@code .sync:2} carries {@code Input} and {@code Output}
     * as JSON values ({@code payloadsAsJson}) where {@code .sync} carries JSON strings. A child that
     * ended any other way is the cause of the failed Task, the same for both modes: {@code Cause}
     * and {@code Error} only when the child has them, and no {@code Output}.
     */
    private ObjectNode nestedExecutionEnvelope(Execution child, boolean succeeded, boolean payloadsAsJson) {
        ObjectNode envelope = objectMapper.createObjectNode();
        if (!succeeded && child.getCause() != null) {
            envelope.put("Cause", child.getCause());
        }
        if (!succeeded && child.getError() != null) {
            envelope.put("Error", child.getError());
        }
        envelope.put("ExecutionArn", child.getExecutionArn());
        String input = child.getInput() != null ? child.getInput() : "{}";
        if (payloadsAsJson) {
            envelope.set("Input", objectMapper.readTree(input));
        } else {
            envelope.put("Input", input);
        }
        envelope.putObject("InputDetails").put("Included", true);
        envelope.put("Name", child.getName());
        if (succeeded && child.getOutput() != null) {
            if (payloadsAsJson) {
                envelope.set("Output", objectMapper.readTree(child.getOutput()));
            } else {
                envelope.put("Output", child.getOutput());
            }
            envelope.putObject("OutputDetails").put("Included", true);
        }
        envelope.put("RedriveCount", child.getRedriveCount());
        envelope.put("RedriveStatus", succeeded ? "NOT_REDRIVABLE" : "REDRIVABLE");
        if (succeeded) {
            envelope.put("RedriveStatusReason", "Execution is SUCCEEDED and cannot be redriven");
        }
        envelope.put("StartDate", Math.round(child.getStartDate() * 1000));
        if (child.getStateMachineAliasArn() != null) {
            envelope.put("StateMachineAliasArn", child.getStateMachineAliasArn());
        }
        envelope.put("StateMachineArn", child.getStateMachineArn());
        if (child.getStateMachineVersionArn() != null) {
            envelope.put("StateMachineVersionArn", child.getStateMachineVersionArn());
        }
        envelope.put("Status", child.getStatus());
        if (child.getStopDate() != null) {
            envelope.put("StopDate", Math.round(child.getStopDate() * 1000));
        }
        return envelope;
    }

    /**
     * Optimized ECS RunTask integration. Step Functions passes PascalCase parameters
     * ({@code Cluster}, {@code TaskDefinition}, {@code Overrides.ContainerOverrides}, …)
     * and expects PascalCase results, whereas Floci's ECS handlers use the lowerCamelCase
     * of the ECS data-plane API — {@link #recaseKeys} bridges the two ends.
     *
     * @param mode "" for request-response (returns the RunTask {@code {Tasks,Failures}} response
     *             without failing on a placement failure), ".sync" to block until the task reaches
     *             STOPPED, or ".waitForTaskToken" to launch and let the token future carry the result
     *             (both ".sync" and ".waitForTaskToken" fail the state on a placement failure).
     */
    private JsonNode invokeEcsRunTask(String mode, JsonNode input, String region, String executionArn,
                                      long executionDeadlineNanos, long taskDeadlineNanos,
                                      Consumer<JsonNode> jobSubmitted, CancelGuard cancels) throws Exception {
        String taskDefinition = JsonNodes.asText(input.path("TaskDefinition"), null);
        if (taskDefinition == null || taskDefinition.isBlank()) {
            throw new FailStateException("States.TaskFailed",
                    "TaskDefinition is required for the ecs:runTask integration");
        }
        String cluster = input.hasNonNull("Cluster") ? JsonNodes.asText(input.path("Cluster")) : null;
        int count = JsonNodes.asInt(input.path("Count"), 1);

        LaunchType launchType = null;
        String launchTypeRaw = JsonNodes.asText(input.path("LaunchType"), null);
        if (launchTypeRaw != null && !launchTypeRaw.isBlank()) {
            try {
                launchType = LaunchType.valueOf(launchTypeRaw);
            } catch (IllegalArgumentException e) {
                throw new FailStateException("States.TaskFailed", "Unsupported LaunchType: " + launchTypeRaw);
            }
        }
        String group = JsonNodes.asText(input.path("Group"), null);
        String startedBy = JsonNodes.asText(input.path("StartedBy"), null);

        // Parameters are PascalCase; the ECS handler's parsers expect the camelCase of the
        // data-plane API, so recase each sub-tree before reusing them.
        JsonNode overridesNode = recaseKeys(objectMapper,
                input.path("Overrides").path("ContainerOverrides"), false);
        List<ContainerOverride> overrides = ecsJsonHandler.parseContainerOverrides(overridesNode);

        // NetworkConfiguration (awsvpc) is threaded through so it is not dropped at the boundary;
        // awsvpc ENI attachments themselves are not emulated in the local mock profile.
        JsonNode networkConfigNode = recaseKeys(objectMapper, input.path("NetworkConfiguration"), false);
        NetworkConfiguration networkConfiguration = ecsJsonHandler.parseNetworkConfiguration(networkConfigNode);

        RunTaskRequest request = EcsService.runTaskRequest(cluster, taskDefinition, count, launchType, group,
                startedBy, overrides, networkConfiguration);
        List<EcsTask> launched;
        try {
            // The tags are authorized as a direct RunTask's are (TaskPermissions), so they tag the tasks as its do.
            ecsJsonHandler.readRunTaskTagging(recaseKeys(objectMapper, input, false), request);
            launched = ecsService.runTask(request, region);
        } catch (AwsException e) {
            throw new FailStateException("ECS." + e.getErrorCode(), e.getMessage());
        }
        // A task placement failure (no task launched) fails the state only for the .sync and
        // .waitForTaskToken patterns, and AWS surfaces it with the AmazonECS.Unknown error name.
        // Request-response never fails on a placement failure — it returns the { Tasks, Failures }
        // envelope (possibly with empty Tasks) so the caller can inspect Failures itself.
        boolean callbackOrSync = ".sync".equals(mode) || ".waitForTaskToken".equals(mode);
        if (launched.isEmpty() && callbackOrSync) {
            throw new FailStateException("AmazonECS.Unknown", "ecs:runTask launched no tasks");
        }

        if (mode.isEmpty() || ".waitForTaskToken".equals(mode)) {
            // Request-response: return the RunTask response shape { Tasks: [...], Failures: [] }.
            // The .waitForTaskToken launch phase lands here too — its return value is discarded once
            // the task token supplies the real result, so returning the envelope just completes the launch.
            ObjectNode resp = objectMapper.createObjectNode();
            ArrayNode tasks = resp.putArray("Tasks");
            for (EcsTask t : launched) {
                tasks.add(recaseKeys(objectMapper, ecsJsonHandler.taskNode(t), true));
            }
            resp.putArray("Failures");
            return resp;
        }

        // .sync — wait until every launched task reaches STOPPED, then surface success or failure.
        // All tasks must be polled (not just the first): with Count > 1, a failure in any task must
        // fail the state, otherwise tasks beyond the first would run unmonitored. The wait is bounded
        // by the Task's TimeoutSeconds and by the execution's budget, never by a poll count of its own.
        // Whatever ends the wait before the tasks stop also stops the tasks it launched, the way AWS
        // does (measured: the ECS task reads stopCode UserInitiated with the cause below): either
        // clock, a failure in a sibling Parallel branch, which interrupts this one, and a
        // StopExecution on the execution, which otherwise would leave this worker polling.
        List<String> taskArns = launched.stream().map(EcsTask::getTaskArn).toList();
        // The job is submitted: AWS records the RunTask response here, before the wait (measured:
        // Failures then Tasks, PascalCase).
        ObjectNode runTaskResponse = objectMapper.createObjectNode();
        runTaskResponse.putArray("Failures");
        ArrayNode submittedTasks = runTaskResponse.putArray("Tasks");
        for (EcsTask t : launched) {
            submittedTasks.add(recaseKeys(objectMapper, ecsJsonHandler.taskNode(t), true));
        }
        try {
            jobSubmitted.accept(runTaskResponse);
        } catch (RuntimeException e) {
            // Same as the nested case: the tasks are running and the wait that would stop them is
            // never entered, so they are stopped here.
            stopEcsTasks(cluster, taskArns, executionArn, region, cancels);
            throw e;
        }
        AttemptWatch attempt = new AttemptWatch(executionArn);
        while (true) {
            try {
                sleepOrTimeOutTask(TimeUnit.MILLISECONDS.toNanos(SYNC_POLL_INTERVAL_MS),
                        executionDeadlineNanos, taskDeadlineNanos);
            } catch (TaskTimedOutException | ExecutionTimedOutException | InterruptedException e) {
                stopEcsTasks(cluster, taskArns, executionArn, region, cancels);
                throw e;
            }
            if (attempt.stopped()) {
                stopEcsTasks(cluster, taskArns, executionArn, region, cancels);
                throw new ExecutionAbortedException();
            }
            List<EcsTask> described = ecsService.describeTasks(cluster, taskArns, region);
            boolean allStopped = described.size() == taskArns.size()
                    && described.stream().allMatch(t -> "STOPPED".equals(t.getLastStatus()));
            if (!allStopped) {
                continue;
            }
            // All terminal. Like real Step Functions, fail the state if any task's essential
            // container exited non-zero or a task never ran a container (e.g. it failed to start).
            for (EcsTask task : described) {
                String cause = ecsTaskFailureCause(task, nonEssentialContainerNames(task, region));
                if (cause != null) {
                    throw new FailStateException("States.TaskFailed", cause);
                }
            }
            // Success: a single task returns its description; multiple tasks return the array.
            if (described.size() == 1) {
                return recaseKeys(objectMapper, ecsJsonHandler.taskNode(described.get(0)), true);
            }
            ArrayNode arr = objectMapper.createArrayNode();
            for (EcsTask task : described) {
                arr.add(recaseKeys(objectMapper, ecsJsonHandler.taskNode(task), true));
            }
            return arr;
        }
    }

    /** The {@code elasticmapreduce:} integrations; a {@code .sync} Task waits on its cluster or step. */
    private JsonNode invokeEmr(StatesIntegration integration, JsonNode input, String region, String executionArn,
                               long executionDeadlineNanos, long taskDeadlineNanos,
                               Consumer<JsonNode> jobSubmitted, CancelGuard cancels) throws Exception {
        EmrTaskInvoker.Job job = emrTaskInvoker.start(integration, input, region);
        if (integration.suffix().isEmpty()) {
            return job.response();
        }
        return awaitSyncJob(job.response(), () -> emrTaskInvoker.poll(job, region),
                () -> emrTaskInvoker.abandon(job, region, TaskPermissions.cancelOperation(integration), cancels),
                executionArn, executionDeadlineNanos,
                taskDeadlineNanos,
                jobSubmitted);
    }

    /** The {@code emr-serverless:} integrations; a {@code .sync} Task waits on its application or job run. */
    private JsonNode invokeEmrServerless(StatesIntegration integration, JsonNode input, String region,
                                         String executionArn, long executionDeadlineNanos, long taskDeadlineNanos,
                                         Consumer<JsonNode> jobSubmitted, CancelGuard cancels) throws Exception {
        EmrServerlessTaskInvoker.Job job = emrServerlessTaskInvoker.start(integration, input, region);
        if (integration.suffix().isEmpty()) {
            return job.response();
        }
        return awaitSyncJob(job.response(), () -> emrServerlessTaskInvoker.poll(job, region),
                () -> emrServerlessTaskInvoker.abandon(job, region, cancels), executionArn, executionDeadlineNanos,
                taskDeadlineNanos, jobSubmitted);
    }

    /** The {@code sagemaker:} integrations; a {@code createTrainingJob.sync} Task waits on its job. */
    private JsonNode invokeSageMaker(StatesIntegration integration, JsonNode input, String region,
                                     String executionArn, long executionDeadlineNanos, long taskDeadlineNanos,
                                     Consumer<JsonNode> jobSubmitted, CancelGuard cancels) throws Exception {
        SageMakerTaskInvoker.Job job = sageMakerTaskInvoker.start(integration, input, region);
        if (integration.suffix().isEmpty()) {
            return job.response();
        }
        return awaitSyncJob(job.response(), () -> sageMakerTaskInvoker.poll(job, region),
                () -> sageMakerTaskInvoker.abandon(job, region, TaskPermissions.cancelOperation(integration), cancels),
                executionArn, executionDeadlineNanos,
                taskDeadlineNanos, jobSubmitted);
    }

    /**
     * The wait of a {@code .sync} Task whose job has started: records the call's response as submitted
     * and polls the job as {@code ecs:runTask.sync} polls its tasks, bounded by the same two clocks;
     * whatever ends the wait first abandons the job.
     */
    private JsonNode awaitSyncJob(JsonNode submitted, Supplier<Optional<JsonNode>> poll, Runnable abandon,
                                  String executionArn, long executionDeadlineNanos, long taskDeadlineNanos,
                                  Consumer<JsonNode> jobSubmitted) throws Exception {
        try {
            jobSubmitted.accept(submitted);
        } catch (RuntimeException e) {
            abandon.run();
            throw e;
        }
        AttemptWatch attempt = new AttemptWatch(executionArn);
        while (true) {
            try {
                sleepOrTimeOutTask(TimeUnit.MILLISECONDS.toNanos(SYNC_POLL_INTERVAL_MS),
                        executionDeadlineNanos, taskDeadlineNanos);
            } catch (TaskTimedOutException | ExecutionTimedOutException | InterruptedException e) {
                abandon.run();
                throw e;
            }
            if (attempt.stopped()) {
                abandon.run();
                throw new ExecutionAbortedException();
            }
            Optional<JsonNode> result = poll.get();
            if (result.isPresent()) {
                return result.get();
            }
        }
    }

    /**
     * The reason AWS writes on a job it stops because the {@code .sync} Task waiting on it ended
     * first, whichever way it ended: verbatim, as the ECS task's {@code stoppedReason} and the child
     * execution's {@code cause}.
     */
    private static String syncAbortCause(String executionArn) {
        return "The Task state in AWS Step Functions execution [" + executionArn
                + "] which was managing this resource was aborted";
    }

    /**
     * Best effort, like AWS: a task that is already gone, which ECS answers with InvalidParameterException, does not
     * change how the state ends, nor does one already stopped, which StopTask answers as it is. Any other refusal is a
     * fault, raised as the integration's ECS error once every task has been asked to stop, as the emr-serverless undo
     * raises its own; any other failure is raised at once. A task whose stop the role may not make is left running.
     */
    private void stopEcsTasks(String cluster, List<String> taskArns, String executionArn, String region,
                              CancelGuard cancels) {
        FailStateException fault = null;
        for (String taskArn : taskArns) {
            ObjectNode stop = objectMapper.createObjectNode().put("task", taskArn);
            if (cluster != null) {
                stop.put("cluster", cluster);
            }
            if (!cancels.allows(stop)) {
                continue;
            }
            try {
                ecsService.stopTask(cluster, taskArn, syncAbortCause(executionArn), region);
            } catch (AwsException e) {
                if (!"InvalidParameterException".equals(e.getErrorCode())) {
                    fault = fault != null ? fault : new FailStateException("ECS." + e.getErrorCode(), e.getMessage());
                    continue;
                }
                LOG.warnv("ecs:runTask.sync ended before its task {0} did, and the task could not be stopped: {1}",
                        taskArn, e.getMessage());
            }
        }
        if (fault != null) {
            throw fault;
        }
    }

    /**
     * Best effort, like AWS: a child that is gone, which Step Functions answers with ExecutionDoesNotExist, does not
     * change how the state ends, nor does one that already ended, which StopExecution leaves as it is. Any other
     * refusal is a fault, raised as the integration names a refused StartExecution, and any other failure is raised.
     * A child whose stop the role may not make is left running.
     */
    private void abortChildExecution(String childExecutionArn, String executionArn, CancelGuard cancels) {
        if (!cancels.allows(objectMapper.createObjectNode().put("executionArn", childExecutionArn))) {
            return;
        }
        try {
            sfnService.get().stopChildExecution(childExecutionArn, syncAbortCause(executionArn));
        } catch (AwsException e) {
            if (!"ExecutionDoesNotExist".equals(e.getErrorCode())) {
                throw new FailStateException(optimizedSfnErrorName(e.getErrorCode()), e.getMessage());
            }
            LOG.warnv("states:startExecution.sync ended before its child {0} did, and the child could not be stopped: {1}",
                    childExecutionArn, e.getMessage());
        }
    }

    /** A failure cause if the ECS task did not complete cleanly (non-zero exit or no container ran), or null on success. */
    private static String ecsTaskFailureCause(EcsTask task, Set<String> nonEssentialNames) {
        boolean ranAContainer = task.getContainers() != null && !task.getContainers().isEmpty();
        Integer nonZeroExit = null;
        boolean hasNullExitCode = false;
        if (ranAContainer) {
            for (Container c : task.getContainers()) {
                // Only essential containers decide the task outcome, like real Step Functions; a
                // non-essential sidecar (log shipper, metrics agent) exiting non-zero is ignored.
                // Anything not explicitly marked non-essential defaults to essential.
                if (nonEssentialNames.contains(c.getName())) {
                    continue;
                }
                if (c.getExitCode() == null) {
                    // A STOPPED container with no exit code never completed (OOM-killed, failed to
                    // start, force-stopped) — AWS treats that as a failure, not a clean exit.
                    hasNullExitCode = true;
                } else if (c.getExitCode() != 0) {
                    nonZeroExit = c.getExitCode();
                }
            }
        }
        if (nonZeroExit == null && !hasNullExitCode && ranAContainer) {
            return null;
        }
        if (task.getStoppedReason() != null) {
            return task.getStoppedReason();
        }
        if (nonZeroExit != null) {
            return "Essential container exited with code " + nonZeroExit;
        }
        if (hasNullExitCode) {
            return "Essential container stopped without an exit code";
        }
        return "Task stopped without running a container";
    }

    /**
     * Names of the task's containers that are explicitly {@code essential: false} in its task
     * definition. Their exit status does not fail the state. Falls back to an empty set (treat all
     * as essential) when the task definition can't be resolved, preserving the conservative default.
     */
    private Set<String> nonEssentialContainerNames(EcsTask task, String region) {
        try {
            TaskDefinition td = ecsService.describeTaskDefinition(task.getTaskDefinitionArn(), region);
            Set<String> names = new HashSet<>();
            if (td.getContainerDefinitions() != null) {
                for (ContainerDefinition cd : td.getContainerDefinitions()) {
                    if (!cd.isEssential()) {
                        names.add(cd.getName());
                    }
                }
            }
            return names;
        } catch (RuntimeException e) {
            // Tolerated: if the task definition can't be resolved we conservatively treat every
            // container as essential (empty non-essential set), but log it so the loss of the
            // essential/non-essential distinction is diagnosable.
            LOG.warnv("ecs:runTask: could not resolve task definition {0} to classify essential "
                    + "containers; treating all as essential ({1})", task.getTaskDefinitionArn(), e.getMessage());
            return Set.of();
        }
    }

    /**
     * Returns a deep copy of {@code node} with the first character of every object key
     * recased. Step Functions optimized service integrations use PascalCase member names
     * while Floci's ECS wire handlers use the lowerCamelCase of the data-plane API.
     *
     * @param upperFirst true to map lowerCamelCase → PascalCase (results handed back to the
     *                   state machine); false to map PascalCase → lowerCamelCase (parameters
     *                   handed to the ECS handlers).
     */
    static JsonNode recaseKeys(ObjectMapper mapper, JsonNode node, boolean upperFirst) {
        return recaseKeys(mapper, node, upperFirst, Set.of());
    }

    /**
     * {@link #recaseKeys(ObjectMapper, JsonNode, boolean)} that copies the value of each member named in
     * {@code verbatim} unchanged, for maps whose keys are user data rather than model members. The
     * member's own key is still recased and is matched as it arrives, so list it in each casing it can
     * arrive in.
     */
    static JsonNode recaseKeys(ObjectMapper mapper, JsonNode node, boolean upperFirst, Set<String> verbatim) {
        if (node == null) {
            return null;
        }
        if (node.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> e = fields.next();
                out.set(recaseKey(e.getKey(), upperFirst), verbatim.contains(e.getKey())
                        ? e.getValue().deepCopy() : recaseKeys(mapper, e.getValue(), upperFirst, verbatim));
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode item : node) {
                out.add(recaseKeys(mapper, item, upperFirst, verbatim));
            }
            return out;
        }
        return node.deepCopy();
    }

    private static String recaseKey(String key, boolean upperFirst) {
        if (key == null || key.isEmpty()) {
            return key;
        }
        char first = key.charAt(0);
        char recased = upperFirst ? Character.toUpperCase(first) : Character.toLowerCase(first);
        return recased == first ? key : recased + key.substring(1);
    }

    boolean isActivityArn(String resource) {
        // arn:aws:states:{region}:{account}:activity:{name}
        // Distinguish from integration ARNs like arn:aws:states:::lambda:invoke (empty region/account)
        String[] parts = resource.split(":");
        return parts.length >= 7
                && "arn".equals(parts[0])
                && "states".equals(parts[2])
                && "activity".equals(parts[5])
                && !parts[3].isEmpty()
                && !parts[4].isEmpty();
    }

    private JsonNode invokeDynamoDb(String operation, JsonNode input, String region, String callerRoleArn) {
        String tableName = JsonNodes.asText(input.path("TableName"));
        Scope scope = dynamoDb.scope(region);
        switch (operation) {
            case "putItem" -> {
                JsonNode item = input.path("Item");
                String conditionExpr = input.has("ConditionExpression")
                        ? JsonNodes.asText(input.get("ConditionExpression")) : null;
                JsonNode exprAttrNames = input.has("ExpressionAttributeNames")
                        ? input.get("ExpressionAttributeNames") : null;
                JsonNode exprAttrValues = input.has("ExpressionAttributeValues")
                        ? input.get("ExpressionAttributeValues") : null;
                dynamoDb.items().putItem(scope, tableName, item, conditionExpr, exprAttrNames, exprAttrValues);
                return objectMapper.createObjectNode();
            }
            case "getItem" -> {
                // The GetItem request as DynamoDB reads it, so ProjectionExpression and AttributesToGet decide
                // which attributes come back, as the dynamodb:Attributes the task was authorized for say.
                return dynamoDbRequest("GetItem", input, region, callerRoleArn, "DynamoDB.");
            }
            case "deleteItem" -> {
                JsonNode key = input.path("Key");
                String conditionExpr = input.has("ConditionExpression")
                        ? JsonNodes.asText(input.get("ConditionExpression")) : null;
                JsonNode exprAttrNames = input.has("ExpressionAttributeNames")
                        ? input.get("ExpressionAttributeNames") : null;
                JsonNode exprAttrValues = input.has("ExpressionAttributeValues")
                        ? input.get("ExpressionAttributeValues") : null;
                dynamoDb.items().deleteItem(scope, tableName, key, conditionExpr, exprAttrNames, exprAttrValues);
                return objectMapper.createObjectNode();
            }
            case "scan" -> {
                // As getItem: the Scan request as DynamoDB reads it, so ProjectionExpression, AttributesToGet and
                // Select decide what each item returns.
                return dynamoDbRequest("Scan", input, region, callerRoleArn, "DynamoDB.");
            }
            case "updateItem" -> {
                JsonNode key = input.path("Key");
                JsonNode attributeUpdates = input.has("AttributeUpdates")
                        ? input.get("AttributeUpdates") : null;
                String updateExpression = input.has("UpdateExpression")
                        ? JsonNodes.asText(input.get("UpdateExpression")) : null;
                JsonNode exprAttrNames = input.has("ExpressionAttributeNames")
                        ? input.get("ExpressionAttributeNames") : null;
                JsonNode exprAttrValues = input.has("ExpressionAttributeValues")
                        ? input.get("ExpressionAttributeValues") : null;
                String conditionExpression = input.has("ConditionExpression")
                        ? JsonNodes.asText(input.get("ConditionExpression")) : null;
                String returnValues = JsonNodes.asText(input.path("ReturnValues"), "NONE");

                JsonNode attributes = dynamoDb.items().updateItem(
                        scope, tableName, key, attributeUpdates, updateExpression,
                        exprAttrNames, exprAttrValues, returnValues, conditionExpression);

                ObjectNode response = objectMapper.createObjectNode();
                if (attributes != null) {
                    response.set("Attributes", attributes);
                }
                return response;
            }
            default -> throw new FailStateException("States.TaskFailed",
                    "Unsupported DynamoDB operation: " + operation);
        }
    }

    private JsonNode invokeAwsSdkDynamoDb(String camelCaseAction, JsonNode input, String region,
                                          String callerRoleArn) {
        return dynamoDbRequest(SdkModels.operationName(camelCaseAction), input, region, callerRoleArn, "DynamoDb.");
    }

    /**
     * One DynamoDB request through its JSON handler, made as the task's role {@code callerRoleArn} (none for a state
     * machine without one), a failure named with {@code errorPrefix}.
     */
    private JsonNode dynamoDbRequest(String pascalAction, JsonNode input, String region, String callerRoleArn,
                                     String errorPrefix) {
        Response response;
        try {
            response = callerRoleArn == null
                    ? dynamoDbJsonHandler.handle(pascalAction, input, region)
                    : dynamoDbJsonHandler.handleAsRole(pascalAction, input, region, callerRoleArn);
        } catch (AwsException e) {
            throw new FailStateException(errorPrefix + e.getErrorCode(), e.getMessage());
        } catch (Exception e) {
            throw new FailStateException(errorPrefix + "InternalServerError",
                    e.getMessage() != null ? e.getMessage() : "DynamoDB error");
        }

        Object entity = response.getEntity();
        int status = response.getStatus();

        if (status >= 400) {
            if (entity instanceof JsonNode errorNode) {
                String errorName = JsonNodes.asText(errorNode.path("__type"), "UnknownError");
                String errorMessage = JsonNodes.asText(errorNode.path("message"), JsonNodes.asText(errorNode.path("Message"), "DynamoDB operation failed"));
                throw new FailStateException(errorPrefix + errorName, errorMessage);
            }
            throw new FailStateException(errorPrefix + "ServiceException", "DynamoDB operation failed");
        }

        if (entity instanceof JsonNode jsonNode) {
            return jsonNode;
        }
        return objectMapper.createObjectNode();
    }

    /**
     * The Data API is a JSON 1.1 service, so the Task input is already the PascalCase wire request and
     * the response needs no re-casing. Only the timestamps differ: the wire carries epoch seconds where
     * the {@code aws-sdk:} integration renders the SDK's ISO-8601 {@code Instant}.
     */
    private JsonNode invokeAwsSdkRedshiftData(StatesIntegration integration, JsonNode input, String region) {
        if (!serviceRegistry.isServiceEnabled("redshift-data")) {
            throw new FailStateException(sdkExceptionName("RedshiftData", "ServiceNotAvailableException"),
                    "Service redshift-data is not enabled.");
        }
        if (input != null && !input.isObject()) {
            throw new FailStateException(sdkExceptionName("RedshiftData", "ValidationException"),
                    "The task input must be a JSON object.");
        }
        JsonNode request = input != null ? input : objectMapper.createObjectNode();
        Response response;
        try {
            response = redshiftDataHandler.handle(capitalizeFirst(integration.api()), request, region);
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("RedshiftData", e.getErrorCode()), e.getMessage());
        }
        if (!(response.getEntity() instanceof JsonNode body)) {
            return objectMapper.createObjectNode();
        }
        JsonNode rendered = body.deepCopy();
        renderSdkTimestamps(rendered, REDSHIFT_DATA_TIMESTAMPS, Set.of());
        return rendered;
    }

    /**
     * Rewrites in place every numeric member named in {@code timestamps}, at any depth, as the SDK's
     * ISO-8601 rendering. The walk does not descend into members named in {@code verbatim}, maps
     * whose keys are user data rather than model members.
     */
    static void renderSdkTimestamps(JsonNode node, Set<String> timestamps, Set<String> verbatim) {
        if (node instanceof ObjectNode object) {
            Iterator<Map.Entry<String, JsonNode>> fields = object.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (timestamps.contains(field.getKey()) && field.getValue().isNumber()) {
                    object.put(field.getKey(), sdkTimestamp(JsonNodes.asDouble(field.getValue(), 0.0)));
                } else if (!verbatim.contains(field.getKey())) {
                    renderSdkTimestamps(field.getValue(), timestamps, verbatim);
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(item -> renderSdkTimestamps(item, timestamps, verbatim));
        }
    }

    private JsonNode invokeAwsSdkRdsData(JsonNode input, String region) {
        try {
            JsonNode request = recaseKeys(objectMapper, input, false);
            JsonNode response = rdsDataService.executeStatement(request, region);
            return recaseKeys(objectMapper, response, true);
        } catch (AwsException e) {
            throw new FailStateException(sdkExceptionName("RdsData", e.getErrorCode()), e.getMessage());
        }
    }

    private JsonNode invokeOptimizedSqsSendMessage(JsonNode input, String region) {
        ObjectNode request = normalizeSqsSendMessageInput(input);
        return invokeSqsAction("SendMessage", request, region, "SQS.");
    }

    private JsonNode invokeAwsSdkSqsSendMessage(JsonNode input, String region) {
        return invokeSqsAction("SendMessage", normalizeSqsSendMessageInput(input), region, "Sqs.", true);
    }

    private ObjectNode normalizeSqsSendMessageInput(JsonNode input) {
        ObjectNode request = input != null && input.isObject()
                ? ((ObjectNode) input.deepCopy())
                : objectMapper.createObjectNode();

        JsonNode messageBody = request.get("MessageBody");
        if (messageBody != null && !messageBody.isString() && !messageBody.isNull()) {
            request.put("MessageBody", messageBody.toString());
        }
        return request;
    }

    private JsonNode invokeSqsAction(String action, JsonNode input, String region, String errorPrefix) {
        return invokeSqsAction(action, input, region, errorPrefix, false);
    }

    private JsonNode invokeSqsAction(String action, JsonNode input, String region, String errorPrefix, boolean awsSdkStyleErrors) {
        Response response;
        try {
            response = sqsJsonHandler.handle(action, input, region);
        } catch (AwsException e) {
            throw new FailStateException(errorPrefix + normalizeSqsErrorCode(e.getErrorCode(), awsSdkStyleErrors), e.getMessage());
        } catch (Exception e) {
            throw new FailStateException(errorPrefix + "InternalServerError",
                    e.getMessage() != null ? e.getMessage() : "SQS error");
        }

        Object entity = response.getEntity();
        int status = response.getStatus();

        if (status >= 400) {
            if (entity instanceof AwsErrorResponse err) {
                throw new FailStateException(errorPrefix + normalizeSqsErrorCode(err.type(), awsSdkStyleErrors), err.message());
            }
            if (entity instanceof JsonNode errorNode) {
                String errorName = normalizeSqsErrorCode(JsonNodes.asText(errorNode.path("__type"), "UnknownError"), awsSdkStyleErrors);
                String errorMessage = JsonNodes.asText(errorNode.path("message"), JsonNodes.asText(errorNode.path("Message"), "SQS operation failed"));
                throw new FailStateException(errorPrefix + errorName, errorMessage);
            }
            throw new FailStateException(errorPrefix + "ServiceException", "SQS operation failed");
        }

        if (entity instanceof JsonNode jsonNode) {
            return jsonNode;
        }
        return objectMapper.createObjectNode();
    }

    /**
     * {@code sns:publish} and {@code aws-sdk:sns:publish} share the SNS Publish API and differ only
     * in the prefix of the error name a failure carries. A non-string {@code Message}, such as the
     * object carrying {@code $$.Task.Token} in a {@code .waitForTaskToken} task, is serialized to
     * its JSON text the way AWS does before the API sees it.
     */
    private JsonNode invokeSnsPublish(JsonNode input, String region, String errorPrefix) {
        ObjectNode request = input != null && input.isObject()
                ? ((ObjectNode) input.deepCopy())
                : objectMapper.createObjectNode();

        JsonNode message = request.get("Message");
        if (message != null && !message.isString() && !message.isNull()) {
            request.put("Message", message.toString());
        }

        // A topic or endpoint ARN names its account, whichever account the task's calls run in.
        String arn = request.path("TopicArn").isString() ? JsonNodes.asText(request.path("TopicArn"))
                : JsonNodes.asText(request.path("TargetArn"), null);
        String account = AwsArnUtils.isArnFor(arn, "sns") ? AwsArnUtils.parse(arn).accountId() : null;
        Response response;
        try {
            response = RequestScopes.callAsChecked(account, () -> snsJsonHandler.handle("Publish", request, region));
        } catch (AwsException e) {
            throw new FailStateException(snsErrorName(errorPrefix, e.getErrorCode()), e.getMessage());
        } catch (Exception e) {
            throw new FailStateException(errorPrefix + "InternalErrorException",
                    e.getMessage() != null ? e.getMessage() : "SNS error");
        }

        Object entity = response.getEntity();
        if (response.getStatus() >= 400) {
            if (entity instanceof AwsErrorResponse err) {
                throw new FailStateException(snsErrorName(errorPrefix, err.type()), err.message());
            }
            if (entity instanceof JsonNode errorNode) {
                String errorName = snsErrorName(errorPrefix, JsonNodes.asText(errorNode.path("__type"), "UnknownError"));
                String errorMessage = JsonNodes.asText(errorNode.path("message"), JsonNodes.asText(errorNode.path("Message"), "SNS operation failed"));
                throw new FailStateException(errorName, errorMessage);
            }
            throw new FailStateException(errorPrefix + "InternalErrorException", "SNS operation failed");
        }

        if (entity instanceof JsonNode jsonNode) {
            return jsonNode;
        }
        return objectMapper.createObjectNode();
    }

    /**
     * The SDK exception class for an SNS wire error code: {@code NotFound} is {@code NotFoundException}.
     * A code the SDK does not model is the client's base exception.
     */
    private static String snsErrorName(String errorPrefix, String errorCode) {
        if (errorCode == null || errorCode.isBlank()) {
            return errorPrefix + "InternalErrorException";
        }
        return errorPrefix + switch (errorCode) {
            case "ParameterValueInvalid" -> "InvalidParameterValueException";
            case "ValidationError", "MalformedInput" ->
                    "Sns.".equals(errorPrefix) ? "SnsException" : "AmazonSNSException";
            default -> errorCode.endsWith("Exception") ? errorCode : errorCode + "Exception";
        };
    }

    private String normalizeSqsErrorCode(String errorCode, boolean awsSdkStyleErrors) {
        if (!awsSdkStyleErrors || errorCode == null || errorCode.isBlank()) {
            return errorCode;
        }
        return switch (errorCode) {
            case "AWS.SimpleQueueService.NonExistentQueue" -> "QueueDoesNotExistException";
            case "UnsupportedOperation", "AWS.SimpleQueueService.UnsupportedOperation" -> "UnsupportedOperationException";
            case "AWS.SimpleQueueService.BatchRequestTooLong" -> "BatchRequestTooLongException";
            case "ReceiptHandleIsInvalid" -> "ReceiptHandleIsInvalidException";
            case "QueueAlreadyExists" -> "QueueNameExistsException";
            case "InvalidAddress" -> "InvalidAddressException";
            case "InvalidSecurity" -> "InvalidSecurityException";
            case "InvalidMessageContents" -> "InvalidMessageContentsException";
            case "OverLimit" -> "OverLimitException";
            case "RequestThrottled" -> "RequestThrottledException";
            default -> errorCode;
        };
    }

    private StateResult executeChoiceState(JsonNode stateDef, JsonNode input, boolean jsonata, JsonNode context,
                                           ObjectNode variables) throws Exception {
        if (jsonata) {
            JsonNode statesVar = buildStatesVar(input, null, context);
            JsonNode choices = stateDef.path("Choices");
            for (int i = 0; i < choices.size(); i++) {
                JsonNode choice = choices.get(i);
                String condition = JsonNodes.asText(choice.path("Condition"), null);
                if (condition != null) {
                    JsonNode result = jsonataEvaluator.evaluateField(
                            condition, "Choices[" + i + "]/Condition", statesVar, variables);
                    if (result.isBoolean() && JsonNodes.asBoolean(result, false)) {
                        // A matched rule carries its own Assign and Output; the state-level ones
                        // belong to the Default path and do not run here.
                        JsonNode output = applyJsonataAssignAndOutput(
                                choice, "Choices[" + i + "]/", statesVar, input, variables);
                        return new StateResult(output, JsonNodes.asText(choice.path("Next")));
                    }
                }
            }
            String defaultState = JsonNodes.asText(stateDef.path("Default"), null);
            if (defaultState != null) {
                // No rule matched: the state-level Assign and Output apply on the Default path.
                JsonNode output = applyJsonataAssignAndOutput(stateDef, "", statesVar, input, variables);
                return new StateResult(output, defaultState);
            }
            throw new FailStateException("States.Runtime", NO_NEXT_STATE_CAUSE);
        }

        JsonNode effectiveInput = applyInputPath(stateDef, input, context);
        JsonNode choices = stateDef.path("Choices");
        for (JsonNode choice : choices) {
            if (evaluateCondition(choice, effectiveInput, context)) {
                // A matched rule carries its own Assign; the state-level one applies on the Default path.
                applyJsonPathAssign(choice, effectiveInput);
                JsonNode output = applyOutputPath(stateDef, effectiveInput, context);
                return new StateResult(output, JsonNodes.asText(choice.path("Next")));
            }
        }
        // Default branch
        String defaultState = JsonNodes.asText(stateDef.path("Default"), null);
        if (defaultState != null) {
            applyJsonPathAssign(stateDef, effectiveInput);
            JsonNode output = applyOutputPath(stateDef, effectiveInput, context);
            return new StateResult(output, defaultState);
        }
        throw new FailStateException("States.Runtime", NO_NEXT_STATE_CAUSE);
    }

    private boolean evaluateCondition(JsonNode rule, JsonNode input, JsonNode context) throws Exception {
        // Comparator inventory, type-strict evaluation, and the missing-path/unknown-operator rules
        // live in ChoiceOperators so the runtime and the CreateStateMachine validator share one source
        // of truth. An undefined reference path or an unsupported comparator is a runtime error on AWS,
        // not a silently-false fallthrough to the Default branch.
        try {
            return ChoiceOperators.evaluate(rule, path -> resolvePathNode(path, input, context));
        } catch (ChoiceOperators.ChoiceEvaluationException e) {
            throw new FailStateException("States.Runtime", e.getMessage());
        }
    }

    private StateResult executeWaitState(JsonNode stateDef, JsonNode input, boolean jsonata, JsonNode context,
                                         ObjectNode variables, long executionDeadlineNanos)
            throws Exception {
        long waitNanos = 0;
        JsonNode effectiveInput = input;
        if (jsonata) {
            if (stateDef.has("Seconds")) {
                JsonNode secondsNode = stateDef.get("Seconds");
                if (secondsNode.isString() && JsonataEvaluator.isExpression(JsonNodes.asText(secondsNode))) {
                    JsonNode statesVar = buildStatesVar(input, null, context);
                    JsonNode result = jsonataEvaluator.evaluateField(
                            JsonNodes.asText(secondsNode), "Seconds", statesVar, variables);
                    waitNanos = secondsToNanos(JsonNodes.asLong(result, 0L));
                } else {
                    waitNanos = secondsToNanos(JsonNodes.asLong(secondsNode, 0L));
                }
            } else if (stateDef.has("Timestamp")) {
                JsonNode timestampNode = stateDef.get("Timestamp");
                if (timestampNode.isString() && JsonataEvaluator.isExpression(JsonNodes.asText(timestampNode))) {
                    JsonNode statesVar = buildStatesVar(input, null, context);
                    JsonNode result = jsonataEvaluator.evaluateField(
                            JsonNodes.asText(timestampNode), "Timestamp", statesVar, variables);
                    waitNanos = nanosUntil(JsonNodes.asText(result));
                } else {
                    waitNanos = nanosUntil(JsonNodes.asText(timestampNode));
                }
            }
        } else {
            effectiveInput = applyInputPath(stateDef, input, context);
            if (stateDef.has("Seconds")) {
                waitNanos = secondsToNanos(JsonNodes.asLong(stateDef.get("Seconds"), 0L));
            } else if (stateDef.has("SecondsPath")) {
                JsonNode val = resolvePath(JsonNodes.asText(stateDef.get("SecondsPath")), effectiveInput, context);
                waitNanos = secondsToNanos(JsonNodes.asLong(val, 0L));
            } else if (stateDef.has("Timestamp")) {
                waitNanos = nanosUntil(JsonNodes.asText(stateDef.get("Timestamp")));
            } else if (stateDef.has("TimestampPath")) {
                JsonNode val = resolvePath(JsonNodes.asText(stateDef.get("TimestampPath")), effectiveInput, context);
                waitNanos = nanosUntil(JsonNodes.asText(val));
            }
        }
        if (waitNanos > 0) {
            sleepOrTimeOutExecution(waitNanos, executionDeadlineNanos);
        }
        if (jsonata) {
            JsonNode output = applyJsonataOutput(stateDef, input, null, context, variables);
            return new StateResult(output, JsonNodes.asText(stateDef.path("Next"), null));
        }
        applyJsonPathAssign(stateDef, effectiveInput);
        JsonNode output = applyOutputPath(stateDef, effectiveInput, context);
        return new StateResult(output, JsonNodes.asText(stateDef.path("Next"), null));
    }

    private int maxWaitSeconds() {
        return maxWaitSecondsOverride != null
                ? maxWaitSecondsOverride
                : config.services().stepfunctions().maxWaitSeconds();
    }

    private long secondsToNanos(long seconds) {
        if (seconds <= 0) {
            return 0;
        }
        return TimeUnit.SECONDS.toNanos(Math.min(seconds, maxWaitSeconds()));
    }

    /**
     * Remaining pause for an absolute ASL {@code Timestamp}, floored at zero. The standard says to
     * sleep until that instant; the emulator caps the pause at the configured wait ceiling so a
     * future date cannot hold a worker for days. Tests raise that cap or inject a {@link Sleeper} to
     * exercise longer waits without real time passing.
     */
    private long nanosUntil(String timestamp) {
        Instant target;
        try {
            target = Instant.parse(timestamp);
        } catch (DateTimeParseException e) {
            throw new FailStateException("States.Runtime", "Invalid Timestamp: " + timestamp);
        }
        long remainingNanos = Duration.between(clock.instant(), target).toNanos();
        if (remainingNanos <= 0) {
            return 0;
        }
        return Math.min(remainingNanos, TimeUnit.SECONDS.toNanos(maxWaitSeconds()));
    }

    /**
     * Sleeps out a pause the definition asked for, ending the execution instead when the state
     * machine's {@code TimeoutSeconds} budget runs out first. The two pauses long enough to
     * outlast that budget are a Wait and a Retry's backoff, and both leave the state they cut
     * without its Exited event, the same way AWS does.
     */
    private void sleepOrTimeOutExecution(long pauseNanos, long executionDeadlineNanos)
            throws InterruptedException {
        sleepOrTimeOutTask(pauseNanos, executionDeadlineNanos, Long.MAX_VALUE);
    }

    /**
     * One poll interval of a {@code .sync} job wait, under the same two clocks {@link #awaitToken}
     * parks on. The execution's budget is read first: when it is the clock that ran out, the
     * execution ends TIMED_OUT and the Task's own timeout never applies; otherwise the Task's
     * {@code TimeoutSeconds} ends the state as {@code States.Timeout} with no cause.
     */
    private void sleepOrTimeOutTask(long pauseNanos, long executionDeadlineNanos, long taskDeadlineNanos)
            throws InterruptedException {
        long remainingNanos = Math.min(executionDeadlineNanos, taskDeadlineNanos) - nanoTime.getAsLong();
        if (pauseNanos < remainingNanos) {
            sleeper.sleep(pauseNanos);
            return;
        }
        sleeper.sleep(Math.max(remainingNanos, 0));
        // The execution's budget wins when it is the clock that was parked on, and also when a late
        // wake finds it spent: the execution ends TIMED_OUT and the Task's own timeout never applies.
        if (executionDeadlineNanos <= taskDeadlineNanos || nanoTime.getAsLong() >= executionDeadlineNanos) {
            throw new ExecutionTimedOutException();
        }
        throw new TaskTimedOutException("States.Timeout");
    }

    private StateResult executeSucceedState(JsonNode stateDef, JsonNode input, boolean jsonata, JsonNode context,
                                            ObjectNode variables) {
        if (jsonata) {
            JsonNode output = applyJsonataOutput(stateDef, input, input, context, variables);
            return new StateResult(output, null);
        }
        JsonNode effectiveInput = applyInputPath(stateDef, input, context);
        return new StateResult(applyOutputPath(stateDef, effectiveInput, context), null);
    }

    private StateResult executeFail(JsonNode stateDef, JsonNode input, boolean jsonata, JsonNode context,
                                    ObjectNode variables) {
        String error = JsonNodes.asText(stateDef.path("Error"), null);
        // A Fail state that declares no Cause reports an empty one, not a missing key. A task that
        // ran out of one of its clocks is the only failure that omits the key.
        String cause = JsonNodes.asText(stateDef.path("Cause"), "");
        if (jsonata) {
            JsonNode statesVar = buildStatesVar(input, null, context);
            if (error != null && JsonataEvaluator.isExpression(error)) {
                error = JsonNodes.asText(jsonataEvaluator.evaluateField(error, "Error", statesVar, variables));
            }
            if (cause != null && JsonataEvaluator.isExpression(cause)) {
                cause = JsonNodes.asText(jsonataEvaluator.evaluateField(cause, "Cause", statesVar, variables));
            }
        } else {
            if (stateDef.has("ErrorPath")) {
                error = resolveFailDynamicField(JsonNodes.asText(stateDef.get("ErrorPath")), "ErrorPath", input, context);
            }
            if (stateDef.has("CausePath")) {
                cause = resolveFailDynamicField(JsonNodes.asText(stateDef.get("CausePath")), "CausePath", input, context);
            }
        }
        if (error == null && !stateDef.has("Cause") && !stateDef.has("CausePath")) {
            cause = null;
        }
        // AWS does not prefix a Fail state's Cause.
        throw new FailStateException(error, cause, true);
    }

    /**
     * Resolves a Fail state's {@code ErrorPath} or {@code CausePath}: a reference path or a
     * {@code States.*} intrinsic, evaluated against the state's input through the same resolver a
     * {@code ".$"} payload template field uses. AWS requires the resolved value to be a string;
     * an unresolvable path or a non-string result both fail the state with {@code States.Runtime},
     * since a Fail state has no {@code Catch} of its own to route around either failure.
     */
    private String resolveFailDynamicField(String path, String field, JsonNode input, JsonNode context) {
        JsonNode resolved = resolvePayloadTemplateReference(path, input, context, field, input);
        if (!resolved.isString()) {
            throw new FailStateException("States.Runtime", field + " must resolve to a string");
        }
        return JsonNodes.asText(resolved);
    }

    private StateResult executeParallelState(String name, JsonNode stateDef, JsonNode input,
                                              HistoryChain chain, StateMachine sm, boolean jsonata,
                                              String topLevelQueryLanguage, JsonNode context,
                                              ObjectNode variables, long executionDeadlineNanos)
            throws Exception {
        ExecutionCheckpoint.FanOut earlier = chain.checkpoint().getFanOut();
        JsonNode results = earlier != null && earlier.result() != null
                ? earlier.result()
                : runBranches(stateDef, input, earlier, chain, sm, jsonata, topLevelQueryLanguage, context, variables,
                        executionDeadlineNanos);
        return processResult(stateDef, input, results, jsonata, context, variables);
    }

    /** What each of a Parallel's branches starts with. */
    private JsonNode branchInput(JsonNode stateDef, JsonNode input, boolean jsonata, JsonNode context,
                                 ObjectNode variables) throws Exception {
        if (jsonata) {
            if (!stateDef.has("Arguments")) {
                return input;
            }
            JsonNode arguments = jsonataEvaluator.resolveTemplate(stateDef.get("Arguments"), "Arguments",
                    buildStatesVar(input, null, context), variables);
            inspect("afterArguments", arguments);
            return arguments;
        }
        JsonNode effectiveInput = applyInputPath(stateDef, input, context);
        if (!stateDef.has("Parameters")) {
            return effectiveInput;
        }
        JsonNode parameters = resolveParameters(stateDef.get("Parameters"), effectiveInput, context);
        inspect("afterParameters", parameters);
        return parameters;
    }

    /**
     * Runs a Parallel's branches and answers with their outputs in declaration order.
     *
     * @param earlier the branches as they were when the execution being redriven ended, or null. One that had ended
     *                runs no more, and the others go on from where they were
     */
    private JsonNode runBranches(JsonNode stateDef, JsonNode input, ExecutionCheckpoint.FanOut earlier,
                                 HistoryChain chain, StateMachine sm, boolean jsonata, String topLevelQueryLanguage,
                                 JsonNode context, ObjectNode variables, long executionDeadlineNanos)
            throws Exception {
        JsonNode effectiveInput = branchInput(stateDef, input, jsonata, context, variables);
        JsonNode branches = stateDef.path("Branches");
        ExecutionCheckpoint.FanOut fanOut = earlier;
        if (fanOut == null) {
            chain.publish("ParallelStateStarted", null);
            fanOut = ExecutionCheckpoint.FanOut.ofBranches();
            chain.checkpoint().fanOut(fanOut);
        }
        ArrayList<HistoryChain> branchChains = new ArrayList<>();
        // The branches are joined in the order they complete, not the order they are declared, so
        // a failure in any branch ends the Parallel while the others are still running, as on AWS
        // (measured: the Parallel fails within about 0.1 s of the failing branch, whichever branch
        // is listed first). The outputs still land in declaration order.
        CompletionService<JsonNode> completions = new ExecutorCompletionService<>(executor);
        List<Future<JsonNode>> futures = new ArrayList<>();

        for (JsonNode branch : branches) {
            String startAt = JsonNodes.asText(branch.path("StartAt"));
            JsonNode branchStates = branch.path("States");
            JsonNode capturedInput = effectiveInput;
            // Each branch gets an isolated copy of the current variables: assignments inside a
            // branch are scoped to that branch and do not leak back to the parent after the state.
            ObjectNode branchVariables = variables.deepCopy();
            // Each branch also gets its own copy of the context object so State.RetryCount and
            // Task.Token writes cannot race across concurrent branches.
            ObjectNode branchContext = ((ObjectNode) context).deepCopy();
            HistoryChain branchChain = chain.fork(fanOut.line(branchChains.size()));
            branchChains.add(branchChain);

            // Run each branch on its own worker thread under the execution's account: the request
            // scope is thread-bound, so without this a branch's Task integrations would resolve to
            // the default account rather than the execution's.
            // A branch state that declares no QueryLanguage defaults to the state machine's, not to
            // this Parallel's: the ASL specification calls the two independent, so what travels
            // into the branch is topLevelQueryLanguage. https://states-language.net/spec.html
            futures.add(completions.submit(() -> callUnderExecutionAccount(sm,
                    () -> executeBranch(startAt, branchStates, capturedInput, branchChain, sm,
                            topLevelQueryLanguage, branchContext, branchVariables))));
        }

        int timeoutSeconds = JsonNodes.asInt(stateDef.path("TimeoutSeconds"), 0);
        long stateDeadlineNanos = timeoutSeconds > 0
                ? nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
                : Long.MAX_VALUE;
        // Two clocks can end this wait, and the join stops at whichever comes first: the state's
        // own TimeoutSeconds, and the state machine's budget for the whole execution.
        long joinDeadlineNanos = Math.min(stateDeadlineNanos, executionDeadlineNanos);

        JsonNode[] outputs = new JsonNode[futures.size()];
        // The branch whose future was last taken from the completion queue: the failed one when
        // the join ends in ExecutionException.
        int current = -1;
        try {
            for (int joined = 0; joined < futures.size(); joined++) {
                long remainingNanos = joinDeadlineNanos - nanoTime.getAsLong();
                if (remainingNanos <= 0) {
                    throw parallelJoinExpired(stateDeadlineNanos, timeoutSeconds);
                }
                Future<JsonNode> done = completions.poll(remainingNanos, TimeUnit.NANOSECONDS);
                if (done == null) {
                    throw parallelJoinExpired(stateDeadlineNanos, timeoutSeconds);
                }
                current = futures.indexOf(done);
                outputs[current] = done.get();
            }
        } catch (InterruptedException e) {
            abandon(branchChains, futures);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            List<String> abortedEventTypes = cutAfterFailure(branchChains, futures);
            chain.continueFrom(branchChains.get(current).lastEventId());
            if (e.getCause() instanceof FailStateException failure && !failure.isRuntimeError()) {
                for (String abortedEventType : abortedEventTypes) {
                    chain.publishBeside(abortedEventType, null);
                }
            }
            // Unwrap so a branch's FailStateException reaches the Parallel state's own Retry and
            // Catch handling instead of surfacing as States.Runtime, and so an Error reaches the
            // execution-level handler as itself rather than as an ExecutionException wrapper. The
            // reported cause is the same either way, since ExecutionException.getMessage() is the
            // cause's toString(), but only the unwrapped Error is rethrown and logged with its
            // stack trace.
            if (e.getCause() instanceof Exception exception) {
                throw exception;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        } catch (Exception | Error e) {
            abandon(branchChains, futures);
            throw e;
        }

        chain.continueAfter(branchChains);
        chain.publishAside("ParallelStateSucceeded", null);

        ArrayNode results = objectMapper.createArrayNode();
        for (JsonNode output : outputs) {
            results.add(output);
        }
        chain.checkpoint().fanOut(fanOut.withResult(results));
        return results;
    }

    /**
     * Cuts every branch after one of them failed, like {@link #abandon}, and returns one
     * {@code *StateAborted} event type per branch it cut inside a Task or a Wait: the two state
     * types AWS was measured recording it for (a {@code .sync} Task waiting on its job, and a Wait).
     * A branch between states, or inside any other state, gets no event. Each branch is read and cut
     * in one step, so a state that exits before its cut is not reported, and one that is reported
     * records no Exited event afterwards. The state alone decides: a branch that has finished, the
     * failed one included, has left every state it entered, and reading its future as well would
     * reopen the gap between the cut and that read.
     */
    private static List<String> cutAfterFailure(List<HistoryChain> chains, List<? extends Future<?>> futures) {
        List<String> abortedEventTypes = new ArrayList<>();
        for (HistoryChain branch : chains) {
            String stateType = branch.abandonInState();
            if ("Task".equals(stateType) || "Wait".equals(stateType)) {
                abortedEventTypes.add(stateType + "StateAborted");
            }
        }
        futures.forEach(future -> future.cancel(true));
        return abortedEventTypes;
    }

    private static void abandon(List<HistoryChain> chains, List<? extends Future<?>> futures) {
        chains.forEach(HistoryChain::abandon);
        futures.forEach(future -> future.cancel(true));
    }

    /**
     * Names the clock that ended a Parallel's join. The state's own {@code TimeoutSeconds} fails
     * the state, so its Retry and Catch still apply; the state machine's budget ends the whole
     * execution and no Catch sees it.
     */
    private RuntimeException parallelJoinExpired(long stateDeadlineNanos, int timeoutSeconds) {
        if (nanoTime.getAsLong() < stateDeadlineNanos) {
            return new ExecutionTimedOutException();
        }
        return new FailStateException("States.Timeout",
                "Parallel state timed out after " + timeoutSeconds + " seconds", true);
    }

    /** @param opened receives the Map run of a Distributed Map, which the caller closes if it is still open at the end */
    private StateResult executeMapState(String name, JsonNode stateDef, JsonNode input,
                                         HistoryChain chain, StateMachine sm, boolean jsonata,
                                         String topLevelQueryLanguage, JsonNode context,
                                         ObjectNode variables, long executionDeadlineNanos,
                                         AtomicReference<ActiveMapRun> opened)
            throws Exception {
        boolean distributed = isDistributed(stateDef);
        if (stateDef.has("ItemReader") || stateDef.has("ItemBatcher") || stateDef.has("ResultWriter")) {
            if (!distributed) {
                throw new FailStateException("States.Runtime",
                        "The ItemReader, ItemBatcher and ResultWriter fields are not supported for INLINE maps");
            }
        }
        ExecutionCheckpoint.FanOut earlier = chain.checkpoint().getFanOut();
        JsonNode mapResult = earlier != null && earlier.result() != null
                ? earlier.result()
                : runIterations(name, stateDef, input, earlier, distributed, chain, sm, jsonata,
                        topLevelQueryLanguage, context, variables, executionDeadlineNanos, opened);

        return processResult(stateDef, input, mapResult, jsonata, context, variables);
    }

    /**
     * Runs a Map's iterations and answers with the Map's result.
     *
     * @param earlier the iterations as they were when the execution being redriven ended, or null. One that had
     *                succeeded runs no more, and the others go on from where they were, over the same items
     * @param opened as for {@link #executeMapState}
     */
    private JsonNode runIterations(String name, JsonNode stateDef, JsonNode input,
                                   ExecutionCheckpoint.FanOut earlier, boolean distributed, HistoryChain chain,
                                   StateMachine sm, boolean jsonata, String topLevelQueryLanguage, JsonNode context,
                                   ObjectNode variables, long executionDeadlineNanos,
                                   AtomicReference<ActiveMapRun> opened)
            throws Exception {
        boolean hasResultWriter = stateDef.has("ResultWriter");

        // Map input-processing fields, including ItemsPath and MaxConcurrencyPath, resolve against
        // the effective state input after InputPath has been applied.
        JsonNode mapInput = applyInputPath(stateDef, input, context);
        ResolvedMapItems resolvedItems = earlier != null
                ? new ResolvedMapItems(earlier.dataset().items(), MapItemsSource.valueOf(earlier.dataset().source()))
                : resolveMapItems(stateDef, mapInput, jsonata, context, variables, sm);
        JsonNode items = resolvedItems.items();

        if (!items.isArray()) {
            throw new FailStateException("States.Runtime", "Items must reference an array");
        }

        // Support both Iterator (legacy) and ItemProcessor (current AWS naming)
        JsonNode iterator = stateDef.has("ItemProcessor") ? stateDef.get("ItemProcessor") : stateDef.path("Iterator");
        String startAt = JsonNodes.asText(iterator.path("StartAt"));
        JsonNode iteratorStates = iterator.path("States");

        // Determine which transformation field is present (ItemSelector is current; Parameters is legacy)
        JsonNode itemTransform = stateDef.has("ItemSelector") ? stateDef.get("ItemSelector")
                : stateDef.has("Parameters") ? stateDef.get("Parameters") : null;

        ArrayNode results = objectMapper.createArrayNode();
        int itemCount = items.size();
        // An ItemBatcher gives each child execution a batch of items rather than one item, so the
        // children the scheduler runs are the batches. ItemSelector has already been applied to
        // each item inside them, as on AWS.
        List<JsonNode> batches;
        if (!stateDef.has("ItemBatcher")) {
            batches = null;
        } else if (earlier != null) {
            batches = earlier.dataset().batches().valueStream().toList();
        } else {
            batches = buildItemBatches(stateDef, items, resolvedItems, itemTransform, mapInput, jsonata,
                    context, variables);
        }
        int childCount = batches == null ? itemCount : batches.size();
        JsonNode[] childInputsByIndex = hasResultWriter ? new JsonNode[childCount] : null;
        long[][] childTimingsByIndex = hasResultWriter ? new long[childCount][] : null;
        int requestedConcurrency = resolveMapIntegerField(
                stateDef, "MaxConcurrency", 0, mapInput, jsonata, context, variables);

        // A declared tolerance lets a Distributed Map absorb failed items instead of failing on the
        // first one. Absent, the state keeps the earlier behaviour and fails with the item's error.
        MapProgress progress = new MapProgress(itemCount, childCount, requestedConcurrency,
                resolveToleratedFailures(stateDef, mapInput, jsonata, context, variables));

        if (earlier == null) {
            chain.publish("MapStateStarted", Map.of("length", itemCount));
        }
        // An Express child starts over on a redrive, and a Standard one goes on from the state that failed.
        boolean expressChildren = "EXPRESS".equals(JsonNodes.asText(iterator.path("ProcessorConfig")
                .path("ExecutionType"), "STANDARD"));
        MapRunIdentity mapRun = null;
        ExecutionCheckpoint.StartedMapRun startedRun = null;
        if (distributed) {
            double now = EpochSeconds.fromMillis(System.currentTimeMillis());
            if (earlier == null) {
                mapRun = newMapRunIdentity(stateDef, sm, context);
                startedRun = new ExecutionCheckpoint.StartedMapRun(mapRun.label(), mapRun.id(), mapRun.arn(), now, 0);
            } else {
                startedRun = earlier.mapRun().redriven();
                mapRun = new MapRunIdentity(startedRun.label(), startedRun.id(), startedRun.arn());
                if (startedRun.redriveCount() > MAX_MAP_RUN_REDRIVES) {
                    throw new FailStateException("States.Runtime", "The Map Run " + mapRun.arn()
                            + " has been redriven the maximum of " + MAX_MAP_RUN_REDRIVES + " times");
                }
                countEarlierIterations(earlier, batches, childCount, progress);
            }
            ActiveMapRun active = new ActiveMapRun(mapRun.arn(),
                    JsonNodes.asText(context.path("Execution").path("Id"), null),
                    startedRun.startDate(), progress, startedRun.redriveCount(), earlier == null ? null : now);
            sfnService.get().openMapRun(active);
            opened.set(active);
            if (earlier == null) {
                chain.publish("MapRunStarted", Map.of("mapRunArn", mapRun.arn()));
            } else {
                chain.publish("MapRunRedriven",
                        Map.of("mapRunArn", mapRun.arn(), "redriveCount", startedRun.redriveCount()));
            }
            try {
                authorizeMapRun(sm, IamAuthorizedActions.stepFunctionsDistributedMapRun(), sm.getStateMachineArn());
                if (!expressChildren && earlier != null && progress.awaitingRedrive()) {
                    authorizeMapRun(sm, IamAuthorizedActions.stepFunctionsDistributedMapRedrive(),
                            childExecutionArn(sm, context, mapRun));
                }
            } catch (FailStateException e) {
                throw failMapRun(chain, opened.get(), e);
            }
        }
        ExecutionCheckpoint.FanOut fanOut = earlier != null ? earlier.withMapRun(startedRun)
                : ExecutionCheckpoint.FanOut.ofItems(new ExecutionCheckpoint.Dataset(items,
                        resolvedItems.source().name(), batches == null ? null : arrayOf(batches)), startedRun);
        chain.checkpoint().fanOut(fanOut);
        List<Integer> succeededChildren = new ArrayList<>(childCount);
        FailedChild[] failedByIndex = hasResultWriter ? new FailedChild[childCount] : null;
        ArrayList<HistoryChain> iterationChains = new ArrayList<>(childCount);
        for (int i = 0; i < childCount; i++) {
            iterationChains.add(distributed ? chain.childExecution(fanOut.line(i)) : chain.fork(fanOut.line(i)));
        }

        IntFunction<Callable<JsonNode>> makeTask = (i) -> () -> {
            HistoryChain iterationChain = iterationChains.get(i);
            boolean batchedChild = batches != null;
            JsonNode item = batchedChild ? batches.get(i) : items.get(i);
            int itemsInChild = batchedChild ? item.path("Items").size() : 1;
            ExecutionCheckpoint line = iterationChain.checkpoint();
            if (line.isFinished()) {
                ExecutionCheckpoint.ChildRun ran = line.getChildRun();
                if (hasResultWriter) {
                    childInputsByIndex[i] = ran.input();
                    childTimingsByIndex[i] = timingOf(ran);
                }
                return line.getPosition().input();
            }
            boolean redriven = line.isStarted();
            if (redriven && distributed && expressChildren) {
                line.restart();
            }
            ObjectNode iterContext = batchedChild
                    ? ((ObjectNode) context).deepCopy()
                    : mapItemContext(context, resolvedItems, items.get(i), i);

            JsonNode branchOutput;
            // AWS evaluates ItemSelector before it records MapIterationStarted, so a failing
            // expression fails the Map state without any event for that iteration.
            boolean iterationStarted = false;
            if (redriven && distributed) {
                progress.redriven(itemsInChild);
            } else {
                progress.started(itemsInChild);
            }
            try {
                JsonNode iterInput = item;
                // A line a redrive goes on in has its input already.
                if (!batchedChild && itemTransform != null && !line.isStarted()) {
                    // $ in ItemSelector resolves against the Map state's effective input, not the item.
                    iterInput = selectItem(itemTransform, mapInput, jsonata, iterContext, variables);
                }
                if (!distributed) {
                    if (redriven) {
                        iterationChain.resumeIteration();
                    } else {
                        iterationChain.publishIterationStart("MapIterationStarted", Map.of("name", name, "index", i));
                    }
                }
                iterationStarted = true;
                if (hasResultWriter) {
                    ExecutionCheckpoint.ChildRun ran = line.getChildRun();
                    line.setChildRun(ran != null ? ran.redriven()
                            : new ExecutionCheckpoint.ChildRun(iterInput, System.currentTimeMillis(), 0L, 0));
                    childInputsByIndex[i] = line.getChildRun().input();
                }
                // Each iteration gets an isolated copy of the current variables; assignments inside an
                // iteration are scoped to that iteration and do not leak back to the parent scope. An
                // isolated copy per worker also keeps concurrent iterations from racing on shared state.
                // Same rule as the Parallel branches above: an ItemProcessor state declaring no
                // QueryLanguage runs as the state machine's, never as this Map's.
                branchOutput = executeBranch(startAt, iteratorStates, iterInput, iterationChain, sm,
                        topLevelQueryLanguage, iterContext, variables.deepCopy());
            } catch (FailStateException e) {
                progress.failed(itemsInChild);
                boolean recordFailed = iterationStarted && !distributed && !e.isRuntimeError();
                // A failure that ends the Map records its MapIterationFailed only once the other
                // iterations have been cut, since AWS records what it cut first. A refused key is the
                // execution's, not the item's, so no tolerance takes it.
                if (!progress.toleratesFailures() || e.isKeyRefusal()) {
                    throw new IterationFailure(i, e, recordFailed);
                }
                String exceeded = progress.exceededTolerance();
                if (exceeded != null) {
                    throw new IterationFailure(i, new FailStateException(
                            TOLERANCE_EXCEEDED_ERROR, exceeded), recordFailed);
                }
                if (recordFailed) {
                    iterationChain.publishIterationEndAside("MapIterationFailed", Map.of("name", name, "index", i));
                }
                if (hasResultWriter) {
                    long[] timing = line.getChildRun() == null
                            ? new long[]{System.currentTimeMillis(), System.currentTimeMillis(), 0L}
                            : timingOf(line.getChildRun().ended(System.currentTimeMillis()));
                    failedByIndex[i] = new FailedChild(childInputsByIndex[i], timing, e.error, e.cause);
                }
                return null;
            }
            progress.succeeded(itemsInChild);
            if (!distributed) {
                iterationChain.publishIterationEnd("MapIterationSucceeded", Map.of("name", name, "index", i));
            }
            if (hasResultWriter) {
                line.setChildRun(line.getChildRun().ended(System.currentTimeMillis()));
                childTimingsByIndex[i] = timingOf(line.getChildRun());
            }
            return branchOutput;
        };

        if (childCount > 0) {
            List<JsonNode> itemOutputs;
            // The iterations a failure cuts, each read and cut in one step before it is cancelled,
            // as a Parallel does with its branches (cutAfterFailure). Filled on this thread. Only an
            // iteration whose start is recorded and whose end is not gets recorded: the scheduler
            // names every iteration it has not yet taken off its queue, started or ended or not.
            List<CutIteration> cutIterations = new ArrayList<>();
            try {
                itemOutputs = MapIterationScheduler.execute(
                        childCount, mapConcurrency(progress, childCount, distributed),
                        i -> () -> callUnderExecutionAccount(sm, makeTask.apply(i)),
                        executionDeadlineNanos,
                        i -> cutIteration(iterationChains.get(i), i, cutIterations));
            } catch (TimeoutException e) {
                // The only deadline the scheduler is given is the state machine's budget, so its
                // expiry ends the execution rather than failing the Map state.
                throw new ExecutionTimedOutException();
            } catch (IterationFailure e) {
                // A Distributed Map's chain stays at MapRunStarted, as on AWS.
                if (!distributed) {
                    chain.continueFrom(iterationChains.get(e.index).lastEventId());
                    // Each event follows the rule of the one it accompanies. The cut iterations are
                    // recorded right before MapStateFailed and follow its rule: the failure that ends
                    // the Map is not States.Runtime. MapIterationFailed follows the iteration's own:
                    // it started, and its own error is not States.Runtime. The two differ for an
                    // ItemSelector that fails before the iteration starts, which cuts the others but
                    // has no iteration to report, and for a States.Runtime failure that exceeds a
                    // declared tolerance, where the Map ends with the tolerance error instead.
                    if (!e.failure.isRuntimeError()) {
                        publishCutIterations(chain, name, cutIterations);
                    }
                    if (e.recordFailed) {
                        chain.publishBeside("MapIterationFailed", Map.of("name", name, "index", e.index));
                    }
                } else {
                    failMapRun(chain, opened.get(), e.failure);
                }
                throw e.failure;
            } finally {
                iterationChains.forEach(HistoryChain::abandon);
            }
            for (int i = 0; i < itemOutputs.size(); i++) {
                if (itemOutputs.get(i) != null) {
                    succeededChildren.add(i);
                    results.add(itemOutputs.get(i));
                }
            }
        }

        JsonNode mapResult = results;
        if (hasResultWriter) {
            ArrayNode childInputs = objectMapper.createArrayNode();
            List<long[]> childTimings = new ArrayList<>(succeededChildren.size());
            for (int i : succeededChildren) {
                childInputs.add(childInputsByIndex[i]);
                childTimings.add(childTimingsByIndex[i]);
            }
            // Tolerated failures stay observable: AWS exports them to FAILED_n.json even when the run
            // itself stays within its budget.
            List<FailedChild> failedChildren = new ArrayList<>();
            for (int i = 0; i < childCount; i++) {
                if (failedByIndex[i] != null) {
                    failedChildren.add(failedByIndex[i]);
                }
            }
            try {
                mapResult = applyResultWriter(name, stateDef, mapInput, results, childInputs, childTimings,
                        failedChildren, sm, context, jsonata, variables, mapRun);
            } catch (FailStateException e) {
                // A ResultWriter failure fails the Map run on AWS.
                throw failMapRun(chain, opened.get(), e);
            }
        }

        if (distributed) {
            // An update since the last item ended may have left the run with more failed items than it tolerates.
            String exceeded = sfnService.get().completeMapRun(opened.get());
            if (exceeded != null) {
                throw failMapRun(chain, opened.get(), new FailStateException(TOLERANCE_EXCEEDED_ERROR, exceeded));
            }
            chain.publishAside("MapRunSucceeded", null);
        } else {
            chain.continueAfter(iterationChains);
        }
        chain.publishAside("MapStateSucceeded", null);
        chain.checkpoint().fanOut(fanOut.withResult(mapResult));
        return mapResult;
    }

    private ArrayNode arrayOf(List<JsonNode> nodes) {
        ArrayNode array = objectMapper.createArrayNode();
        nodes.forEach(array::add);
        return array;
    }

    /** Counts the iterations of a Map run being redriven: those that succeeded, and those that ran and did not. */
    private static void countEarlierIterations(ExecutionCheckpoint.FanOut earlier, List<JsonNode> batches,
                                               int childCount, MapProgress progress) {
        for (int i = 0; i < childCount; i++) {
            int items = batches == null ? 1 : batches.get(i).path("Items").size();
            ExecutionCheckpoint line = earlier.line(i);
            if (line.isFinished()) {
                progress.succeededBefore(items);
            } else if (line.isStarted()) {
                progress.awaitsRedrive(items);
            }
        }
    }

    /** When a child execution started and ended, and how often it has been redriven. */
    private static long[] timingOf(ExecutionCheckpoint.ChildRun run) {
        return new long[]{run.startedAt(), run.endedAt(), run.redriveCount()};
    }

    /** How often {@link #timingOf} says a child has been redriven, a timing without it being of one that never was. */
    private static long redrivesIn(long[] timing) {
        return timing.length > 2 ? timing[2] : 0L;
    }

    /** An execution ARN of the children {@code mapRun} runs, each of which has its own id. */
    private String childExecutionArn(StateMachine sm, JsonNode context, MapRunIdentity mapRun) {
        return AwsArnUtils.Arn.of("states", regionResolver.regionOf(sm.getStateMachineArn()),
                AwsArnUtils.accountOrDefault(sm.getStateMachineArn(), null),
                "execution:" + JsonNodes.asText(context.path("StateMachine").path("Name"), sm.getName()) + "/"
                        + mapRun.label() + ":" + UUID.randomUUID()).toString();
    }

    /**
     * Resolves an integer Map field from its literal, {@code <field>Path} or JSONata expression form,
     * as MaxConcurrency and the ItemBatcher limits all take. An absent field is 0. {@code minimum} is
     * the smallest accepted value, which is what separates MaxConcurrency, where 0 means the service
     * ceiling, from a batch limit, where it is meaningless. The {@code <field>Path} form is a
     * Reference Path, so it reads the Context Object as readily as the state input and the resolver
     * is given both.
     */
    private int resolveMapIntegerField(JsonNode container, String field, int minimum, JsonNode mapInput,
                                       boolean jsonata, JsonNode context, ObjectNode variables) {
        JsonNode value;
        boolean jsonataExpression = false;
        if (container.has(field + "Path")) {
            value = resolvePath(JsonNodes.asText(container.get(field + "Path")), mapInput, context);
        } else if (container.has(field)) {
            value = container.get(field);
            if (jsonata && value.isString() && JsonataEvaluator.isExpression(JsonNodes.asText(value))) {
                jsonataExpression = true;
                JsonNode statesVar = buildStatesVar(mapInput, null, context);
                value = jsonataEvaluator.evaluateField(JsonNodes.asText(value), field, statesVar, variables);
            }
        } else {
            return 0;
        }

        if (container.has(field + "Path") && !value.isIntegralNumber()) {
            throw new FailStateException("States.Runtime", "The " + field + "Path field refers to value " + value
                    + " which is not a valid integer: " + JsonNodes.asText(container.get(field + "Path")), field);
        }
        if ("MaxConcurrency".equals(field) && container.has("MaxConcurrencyPath")
                && value.bigIntegerValue().signum() < 0) {
            throw new FailStateException("States.Runtime",
                    "MaxConcurrency cannot be negative but was: " + value, field);
        }
        if (!value.isIntegralNumber() || value.bigIntegerValue().compareTo(BigInteger.valueOf(minimum)) < 0) {
            throw new FailStateException(
                    jsonataExpression ? "States.QueryEvaluationError" : "States.Runtime",
                    field + " must resolve to an integer of " + minimum + " or more", field);
        }
        return value.bigIntegerValue().compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0
                ? Integer.MAX_VALUE
                : JsonNodes.intValue(value);
    }

    static int effectiveMapConcurrency(int itemCount, int requestedConcurrency,
                                       boolean distributed) {
        int serviceLimit = distributed
                ? DISTRIBUTED_MAP_MAX_CONCURRENCY
                : INLINE_MAP_MAX_CONCURRENCY;
        int requestedLimit = requestedConcurrency == 0 ? serviceLimit : requestedConcurrency;
        return Math.min(itemCount, Math.min(requestedLimit, serviceLimit));
    }

    /**
     * The limit {@code progress} has now, which {@code UpdateMapRun} changes for a Map run. An update that leaves the
     * run with more failed items than it tolerates ends it, as one more failed item would.
     */
    private static MapIterationScheduler.Concurrency mapConcurrency(MapProgress progress, int childCount,
                                                                    boolean distributed) {
        return new MapIterationScheduler.Concurrency() {
            @Override
            public int limit() {
                String exceeded = distributed ? progress.exceededTolerance() : null;
                if (exceeded != null) {
                    throw new IterationFailure(-1, new FailStateException(TOLERANCE_EXCEEDED_ERROR, exceeded), false);
                }
                return effectiveMapConcurrency(childCount, progress.maxConcurrency(), distributed);
            }

            @Override
            public void onChange(Runnable action) {
                progress.onUpdate(action);
            }
        };
    }

    /** Records that {@code failure} failed the run, and returns it. */
    private FailStateException failMapRun(HistoryChain chain, ActiveMapRun run, FailStateException failure) {
        publishMapRunFailedEvent(chain, failure);
        closeMapRun(run, ActiveMapRun.FAILED);
        return failure;
    }

    /** Ends {@code run}, unless there is none or it has ended already. */
    private void closeMapRun(ActiveMapRun run, String status) {
        if (run != null) {
            sfnService.get().closeMapRun(run, status);
        }
    }

    /** The $$.Map.Item context one iteration sees: its index, its value, and its key for an object dataset. */
    private ObjectNode mapItemContext(JsonNode context, ResolvedMapItems resolvedItems, JsonNode item, int index) {
        ObjectNode iterContext = ((ObjectNode) context).deepCopy();
        ObjectNode mapCtx = objectMapper.createObjectNode();
        ObjectNode mapItem = objectMapper.createObjectNode();
        mapItem.put("Index", index);
        if (resolvedItems.source() == MapItemsSource.ITEM_READER_OBJECT) {
            mapItem.put("Key", JsonNodes.asText(item.path("Key")));
            mapItem.set("Value", item.get("Value"));
        } else {
            mapItem.set("Value", item);
        }
        mapCtx.set("Item", mapItem);
        iterContext.set("Map", mapCtx);
        return iterContext;
    }

    /** What an ItemSelector, {@code template}, makes of the item {@code itemContext} holds. */
    private JsonNode selectItem(JsonNode template, JsonNode mapInput, boolean jsonata, JsonNode itemContext,
                                ObjectNode variables) throws Exception {
        return jsonata
                ? jsonataEvaluator.resolveTemplate(template, "ItemSelector",
                        buildStatesVar(mapInput, null, itemContext), variables)
                : resolveMapItemParameters(template, mapInput, itemContext, variables);
    }

    /**
     * Groups the items into batches of {@code {"BatchInput": ..., "Items": [...]}}, closing a batch on
     * MaxItemsPerBatch, on MaxInputBytesPerBatch, or on the 256 KiB child-input ceiling AWS applies
     * whether or not a byte limit is declared. The size measured is the serialized child payload,
     * envelope and BatchInput included, not the items alone.
     */
    private List<JsonNode> buildItemBatches(JsonNode stateDef, JsonNode items, ResolvedMapItems resolvedItems,
                                            JsonNode itemTransform, JsonNode mapInput, boolean jsonata,
                                            JsonNode context, ObjectNode variables) throws Exception {
        JsonNode batcher = stateDef.get("ItemBatcher");
        int maxItemsPerBatch = resolveMapIntegerField(
                batcher, "MaxItemsPerBatch", 1, mapInput, jsonata, context, variables);
        int maxBytesPerBatch = resolveMapIntegerField(
                batcher, "MaxInputBytesPerBatch", 1, mapInput, jsonata, context, variables);

        JsonNode batchInput = null;
        if (batcher.has("BatchInput")) {
            batchInput = jsonata
                    ? jsonataEvaluator.resolveTemplate(batcher.get("BatchInput"), "ItemBatcher/BatchInput",
                            buildStatesVar(mapInput, null, context), variables)
                    : resolveParameters(batcher.get("BatchInput"), mapInput, context);
        }

        int byteCeiling = maxBytesPerBatch > 0
                ? Math.min(maxBytesPerBatch, MAX_BATCH_INPUT_BYTES)
                : MAX_BATCH_INPUT_BYTES;
        int envelopeBytes = serializedBytes(newBatch(batchInput, objectMapper.createArrayNode()));

        List<JsonNode> batches = new ArrayList<>();
        ArrayNode current = objectMapper.createArrayNode();
        int currentBytes = envelopeBytes;
        for (int i = 0; i < items.size(); i++) {
            JsonNode item = items.get(i);
            JsonNode childItem = item;
            if (itemTransform != null) {
                childItem = selectItem(itemTransform, mapInput, jsonata,
                        mapItemContext(context, resolvedItems, item, i), variables);
            }
            // An item that cannot fit a batch even on its own can never start a child execution, so
            // the run fails rather than exporting a batch AWS would reject.
            int aloneBytes = envelopeBytes + serializedBytes(childItem);
            if (aloneBytes > MAX_BATCH_INPUT_BYTES) {
                throw new FailStateException("States.DataLimitExceeded",
                        "The item at index " + i + " is " + aloneBytes + " bytes as a child input, over the "
                                + MAX_BATCH_INPUT_BYTES + " byte maximum. Reduce it with ItemSelector.");
            }
            // The separator this item adds once it is not the first element of the array.
            int itemBytes = serializedBytes(childItem) + (current.size() > 0 ? 1 : 0);
            boolean itemsFull = maxItemsPerBatch > 0 && current.size() >= maxItemsPerBatch;
            boolean bytesFull = currentBytes + itemBytes > byteCeiling;
            if (current.size() > 0 && (itemsFull || bytesFull)) {
                batches.add(newBatch(batchInput, current));
                current = objectMapper.createArrayNode();
                currentBytes = envelopeBytes;
                itemBytes = serializedBytes(childItem);
            }
            current.add(childItem);
            currentBytes += itemBytes;
        }
        if (current.size() > 0) {
            batches.add(newBatch(batchInput, current));
        }
        return batches;
    }

    private int serializedBytes(JsonNode node) {
        return node.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private JsonNode newBatch(JsonNode batchInput, ArrayNode batchItems) {
        ObjectNode batch = objectMapper.createObjectNode();
        if (batchInput != null) {
            batch.set("BatchInput", batchInput);
        }
        batch.set("Items", batchItems);
        return batch;
    }

    private ToleratedFailures resolveToleratedFailures(JsonNode stateDef, JsonNode mapInput, boolean jsonata,
                                                       JsonNode context, ObjectNode variables) {
        boolean hasCount = stateDef.has("ToleratedFailureCount") || stateDef.has("ToleratedFailureCountPath");
        boolean hasPercentage = stateDef.has("ToleratedFailurePercentage")
                || stateDef.has("ToleratedFailurePercentagePath");
        return ToleratedFailures.UNDECLARED.with(
                hasCount ? (long) resolveToleranceField(stateDef, "ToleratedFailureCount", Integer.MAX_VALUE,
                        mapInput, jsonata, context, variables) : null,
                hasPercentage ? resolveTolerancePercentage(stateDef, mapInput, jsonata, context, variables) : null);
    }

    /**
     * The guide asks for "a value between zero and 100" when ToleratedFailurePercentage is a literal, and
     * DescribeMapRun models it as a float, so a literal may be a decimal such as {@code 100.0} or
     * {@code 12.5}. Its Path must resolve to an integer and its JSONata expression must evaluate to one, so
     * those forms keep the integer check.
     */
    private BigDecimal resolveTolerancePercentage(JsonNode stateDef, JsonNode mapInput, boolean jsonata,
                                                  JsonNode context, ObjectNode variables) {
        String field = "ToleratedFailurePercentage";
        JsonNode literal = stateDef.get(field);
        if (stateDef.has(field + "Path") || literal == null || !literal.isNumber()) {
            return BigDecimal.valueOf(resolveToleranceField(stateDef, field, 100, mapInput, jsonata, context,
                    variables));
        }
        BigDecimal value = JsonNodes.decimalValue(literal);
        if (value.signum() < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new FailStateException("States.Runtime", field + " must be between 0 and 100.", field);
        }
        return value;
    }

    /** A tolerance is a percentage or a count, so it shares the Map integer resolver and adds a ceiling. */
    private int resolveToleranceField(JsonNode stateDef, String field, int maximum, JsonNode mapInput,
                                      boolean jsonata, JsonNode context, ObjectNode variables) {
        int value = resolveMapIntegerField(stateDef, field, 0, mapInput, jsonata, context, variables);
        if (value > maximum) {
            throw new FailStateException("States.Runtime",
                    maximum == 100 ? field + " must be between 0 and 100."
                            : field + " must resolve to an integer between 0 and " + maximum, field);
        }
        return value;
    }


    /**
     * Emulates a Distributed Map state's {@code ResultWriter}
     * (<a href="https://docs.aws.amazon.com/step-functions/latest/dg/input-output-resultwriter.html">AWS docs</a>).
     * The child results are formatted per {@code WriterConfig.Transformation} ({@code NONE} /
     * {@code COMPACT} / {@code FLATTEN}); then:
     * <ul>
     *   <li>if a {@code Resource} + {@code Parameters}/{@code Arguments} (an S3 bucket/prefix) are
     *       given, the formatted results are exported to S3 as {@code SUCCEEDED_n.json} plus a
     *       {@code manifest.json}, and the Map state returns
     *       {@code {MapRunArn, ResultWriterDetails:{Bucket, Key}}};</li>
     *   <li>if only a {@code WriterConfig} is given (no S3 {@code Resource}), the formatted results
     *       are returned directly to the next state (preview) with no S3 write.</li>
     * </ul>
     *
     * <p>By construction every child branch here has already succeeded (a failed branch throws and
     * fails the Map before this point, since inline Maps here do not implement tolerated-failure),
     * so it passes no failed children: {@code ResultFiles.FAILED} / {@code PENDING} are empty and all
     * results go to a single {@code SUCCEEDED_0.json}.
     */
    // Package-private for unit testing of the ResultWriter export/format behaviour.
    JsonNode applyResultWriter(String mapStateName, JsonNode stateDef, JsonNode input,
                               ArrayNode results, ArrayNode childInputs, List<long[]> childTimings,
                               StateMachine sm, JsonNode context, boolean jsonata) throws Exception {
        return applyResultWriter(mapStateName, stateDef, input, results, childInputs, childTimings,
                List.of(), sm, context, jsonata, objectMapper.createObjectNode(),
                newMapRunIdentity(stateDef, sm, context));
    }

    private record MapRunIdentity(String label, String id, String arn) {
    }

    private MapRunIdentity newMapRunIdentity(JsonNode stateDef, StateMachine sm, JsonNode context) {
        String region = regionResolver.regionOf(sm.getStateMachineArn());
        String account = AwsArnUtils.accountOrDefault(sm.getStateMachineArn(), null);
        String smName = JsonNodes.asText(context.path("StateMachine").path("Name"), sm.getName());
        String label = JsonNodes.asText(stateDef.path("Label"), null);
        if (label == null || label.isBlank()) {
            label = UUID.randomUUID().toString();
        }
        String id = UUID.randomUUID().toString();
        return new MapRunIdentity(label, id, AwsArnUtils.Arn.of("states", region, account,
                "mapRun:" + smName + "/" + label + ":" + id).toString());
    }

    private JsonNode applyResultWriter(String mapStateName, JsonNode stateDef, JsonNode input,
                                       ArrayNode results, ArrayNode childInputs, List<long[]> childTimings,
                                       List<FailedChild> failedChildren, StateMachine sm, JsonNode context,
                                       boolean jsonata, ObjectNode variables, MapRunIdentity mapRun)
            throws Exception {
        JsonNode writer = stateDef.get("ResultWriter");
        JsonNode writerConfig = writer.path("WriterConfig");
        boolean export = writer.hasNonNull("Resource");
        // When exporting without an explicit WriterConfig, AWS defaults the transformation to NONE
        // (child results plus execution metadata); COMPACT is the default only when no ResultWriter
        // is present at all, which is handled by returning the inline array elsewhere.
        String transformation = JsonNodes.asText(writerConfig.path("Transformation"), "NONE");
        String outputType = JsonNodes.asText(writerConfig.path("OutputType"), "JSON");

        String region = regionResolver.regionOf(sm.getStateMachineArn());
        String account = AwsArnUtils.accountOrDefault(sm.getStateMachineArn(), null);
        String smName = JsonNodes.asText(context.path("StateMachine").path("Name"), sm.getName());

        JsonNode formatted = formatMapResults(transformation, results, childInputs, childTimings,
                region, account, smName, mapRun.label());

        if (!export) {
            // WriterConfig only: return the formatted results to the next state (no S3 write).
            return formatted;
        }

        try {
            // Resolve the destination bucket/prefix: JSONata states carry them under Arguments,
            // JSONPath states under Parameters. Reference paths see the Map's effective input after
            // InputPath, which is supplied by executeMapState.
            JsonNode loc;
            if (jsonata && writer.has("Arguments")) {
                loc = jsonataEvaluator.resolveTemplate(writer.get("Arguments"), "ResultWriter/Arguments",
                        buildStatesVar(input, null, context), variables);
            } else if (writer.has("Parameters")) {
                loc = resolveParameters(writer.get("Parameters"), input, context);
            } else {
                loc = objectMapper.createObjectNode();
            }
            if (!loc.isObject()) {
                throw new FailStateException(
                        jsonata ? "States.QueryEvaluationError" : "States.ResultWriterFailed",
                        "ResultWriter " + (jsonata ? "Arguments" : "Parameters")
                                + " must resolve to an object", "ResultWriter/Arguments");
            }
            String resource = JsonNodes.asText(writer.path("Resource"), null);
            StatesIntegration writerResource = StatesIntegration.parse(resource).orElse(null);
            if (!TaskPermissions.callsOne(writerResource)) {
                throw new FailStateException("States.Runtime", "Unsupported ResultWriter resource: " + resource);
            }
            // Every object is evaluated before the first is written, so a refusal leaves no partial export.
            authorizeMap(sm, "States.ResultWriterFailed", TaskPermissions.resultWriterExport(writerResource, loc,
                    mapRun.id(), !failedChildren.isEmpty(), sm));
            JsonNode bucketNode = loc.get("Bucket");
            if (bucketNode == null) {
                throw new FailStateException("States.ResultWriterFailed",
                        "ResultWriter destination bucket is required");
            }
            if (!bucketNode.isString()) {
                throw new FailStateException(
                        jsonata ? "States.QueryEvaluationError" : "States.ResultWriterFailed",
                        "ResultWriter Bucket must resolve to a string", "ResultWriter/Arguments/Bucket");
            }
            String bucket = JsonNodes.asText(bucketNode);
            if (bucket.isBlank()) {
                throw new FailStateException("States.ResultWriterFailed",
                        "ResultWriter destination bucket is required");
            }
            JsonNode prefixNode = loc.get("Prefix");
            if (prefixNode != null && !prefixNode.isString()) {
                throw new FailStateException(
                        jsonata ? "States.QueryEvaluationError" : "States.ResultWriterFailed",
                        "ResultWriter Prefix must resolve to a string", "ResultWriter/Arguments/Prefix");
            }
            String prefix = prefixNode == null ? "" : JsonNodes.asText(prefixNode);

            // S3 buckets are owned by Floci's single synthetic account. AWS additionally requires
            // ResultWriter destinations to be in the state machine's Region.
            String bucketRegion = normalizeS3Region(s3Service.getBucketRegion(bucket));
            if (!bucketRegion.equalsIgnoreCase(region)) {
                throw new FailStateException("States.ResultWriterFailed",
                        "ResultWriter destination bucket must be in the same AWS Region "
                                + "as the state machine");
            }

            // The run id alone keys the exported result set under the user-supplied S3 prefix.
            String mapRunId = mapRun.id();
            String mapRunArn = mapRun.arn();
            String base = TaskPermissions.resultWriterBase(prefix, mapRunId);

            String succeededKey = base + TaskPermissions.RESULT_WRITER_SUCCEEDED;
            String manifestKey = base + TaskPermissions.RESULT_WRITER_MANIFEST;

            byte[] succeededBytes = serializeResultFile(formatted, outputType);
            s3Service.putObject(bucket, succeededKey, succeededBytes, "application/json", new HashMap<>());

            ObjectNode manifest = objectMapper.createObjectNode();
            manifest.put("DestinationBucket", bucket);
            manifest.put("MapRunArn", mapRunArn);
            ObjectNode resultFiles = manifest.putObject("ResultFiles");
            ArrayNode failedFiles = resultFiles.putArray("FAILED");
            if (!failedChildren.isEmpty()) {
                String failedKey = base + TaskPermissions.RESULT_WRITER_FAILED;
                byte[] failedBytes = serializeResultFile(
                        formatFailedChildren(failedChildren, region, account, smName, mapRun.label()),
                        outputType);
                s3Service.putObject(bucket, failedKey, failedBytes, "application/json", new HashMap<>());
                ObjectNode failedEntry = failedFiles.addObject();
                failedEntry.put("Key", failedKey);
                failedEntry.put("Size", failedBytes.length);
            }
            resultFiles.putArray("PENDING");
            ObjectNode succeededEntry = resultFiles.putArray("SUCCEEDED").addObject();
            succeededEntry.put("Key", succeededKey);
            succeededEntry.put("Size", succeededBytes.length);
            s3Service.putObject(bucket, manifestKey, objectMapper.writeValueAsBytes(manifest),
                    "application/json", new HashMap<>());

            ObjectNode mapResult = objectMapper.createObjectNode();
            mapResult.put("MapRunArn", mapRunArn);
            ObjectNode details = mapResult.putObject("ResultWriterDetails");
            details.put("Bucket", bucket);
            details.put("Key", manifestKey);
            return mapResult;
        } catch (FailStateException e) {
            throw e;
        } catch (Exception e) {
            String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            throw new FailStateException("States.ResultWriterFailed",
                    "Unable to export Map Run results: " + detail);
        }
    }

    /** Formats a Distributed Map's child results per {@code WriterConfig.Transformation}. */
    private ArrayNode formatMapResults(String transformation, ArrayNode results, ArrayNode childInputs,
                                       List<long[]> childTimings, String region, String account,
                                       String smName, String mapRunLabel) {
        ArrayNode out = objectMapper.createArrayNode();
        if ("FLATTEN".equalsIgnoreCase(transformation)) {
            for (JsonNode result : results) {
                if (result.isArray()) {
                    result.forEach(out::add);
                } else {
                    out.add(result);
                }
            }
            return out;
        }
        if ("COMPACT".equalsIgnoreCase(transformation)) {
            out.addAll(results);
            return out;
        }
        // NONE: emit an execution record per child, mirroring the AWS export format. The child
        // executions run under a derived state machine "<parentName>/<mapRunLabel>".
        String childSmArn = AwsArnUtils.Arn.of("states", region, account,
                "stateMachine:" + smName + "/" + mapRunLabel).toString();
        for (int i = 0; i < results.size(); i++) {
            String childId = UUID.randomUUID().toString();
            long start = childTimings != null && i < childTimings.size() ? childTimings.get(i)[0] : 0L;
            long redrives = childTimings != null && i < childTimings.size() ? redrivesIn(childTimings.get(i)) : 0L;
            long stop = childTimings != null && i < childTimings.size() ? childTimings.get(i)[1] : 0L;
            ObjectNode record = out.addObject();
            record.put("ExecutionArn", AwsArnUtils.Arn.of("states", region, account,
                    "execution:" + smName + "/" + mapRunLabel + ":" + childId).toString());
            record.put("Input", stringifyResult(childInputs != null && i < childInputs.size()
                    ? childInputs.get(i) : NullNode.getInstance()));
            record.putObject("InputDetails").put("Included", true);
            record.put("Name", childId);
            record.put("Output", stringifyResult(results.get(i)));
            record.putObject("OutputDetails").put("Included", true);
            record.put("RedriveCount", redrives);
            record.put("RedriveStatus", "NOT_REDRIVABLE");
            record.put("RedriveStatusReason", "Execution is SUCCEEDED and cannot be redriven");
            record.put("StartDate", Instant.ofEpochMilli(start).toString());
            record.put("StateMachineArn", childSmArn);
            record.put("Status", "SUCCEEDED");
            record.put("StopDate", Instant.ofEpochMilli(stop).toString());
        }
        return out;
    }

    /** A child execution that failed within the Map's tolerated budget. */
    private record FailedChild(JsonNode input, long[] timing, String error, String cause) {
    }

    /** The FAILED_n.json records, which carry the child's error rather than an output. */
    private ArrayNode formatFailedChildren(List<FailedChild> failedChildren, String region, String account,
                                           String smName, String mapRunLabel) {
        ArrayNode out = objectMapper.createArrayNode();
        String childSmArn = AwsArnUtils.Arn.of("states", region, account,
                "stateMachine:" + smName + "/" + mapRunLabel).toString();
        for (FailedChild child : failedChildren) {
            String childId = UUID.randomUUID().toString();
            ObjectNode record = out.addObject();
            record.put("ExecutionArn", AwsArnUtils.Arn.of("states", region, account,
                    "execution:" + smName + "/" + mapRunLabel + ":" + childId).toString());
            record.put("Input", stringifyResult(child.input()));
            record.putObject("InputDetails").put("Included", true);
            record.put("Name", childId);
            record.put("Error", child.error());
            record.put("Cause", child.cause());
            record.putObject("OutputDetails").put("Included", false);
            record.put("RedriveCount", redrivesIn(child.timing()));
            record.put("RedriveStatus", "REDRIVABLE");
            record.put("RedriveStatusReason", "Execution is FAILED and can be redriven");
            record.put("StartDate", Instant.ofEpochMilli(child.timing()[0]).toString());
            record.put("StateMachineArn", childSmArn);
            record.put("Status", "FAILED");
            record.put("StopDate", Instant.ofEpochMilli(child.timing()[1]).toString());
        }
        return out;
    }

    private String stringifyResult(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "null";
        }
        return node.toString();
    }

    private byte[] serializeResultFile(JsonNode formatted, String outputType) throws Exception {
        if ("JSONL".equalsIgnoreCase(outputType) && formatted.isArray()) {
            StringBuilder output = new StringBuilder();
            for (JsonNode element : formatted) {
                output.append(objectMapper.writeValueAsString(element)).append('\n');
            }
            return output.toString().getBytes(StandardCharsets.UTF_8);
        }
        return objectMapper.writeValueAsBytes(formatted);
    }

    private ResolvedMapItems resolveMapItems(JsonNode stateDef, JsonNode input, boolean jsonata, JsonNode context,
                                             ObjectNode variables, StateMachine sm) throws Exception {
        if (jsonata && stateDef.has("Items")) {
            JsonNode itemsNode = stateDef.get("Items");
            if (itemsNode.isString() && JsonataEvaluator.isExpression(JsonNodes.asText(itemsNode))) {
                JsonNode statesVar = buildStatesVar(input, null, context);
                return new ResolvedMapItems(
                        jsonataEvaluator.evaluateField(JsonNodes.asText(itemsNode), "Items", statesVar, variables),
                        MapItemsSource.DEFAULT);
            }
            return new ResolvedMapItems(itemsNode, MapItemsSource.DEFAULT);
        }

        if (stateDef.has("ItemReader")) {
            return resolveItemReaderItems(stateDef.get("ItemReader"), input, context, jsonata, variables, sm);
        }

        JsonNode itemsPath = stateDef.path("ItemsPath");
        return new ResolvedMapItems(
                itemsPath.isMissingNode() ? input : resolvePath(JsonNodes.asText(itemsPath, "$"), input, context),
                MapItemsSource.DEFAULT);
    }

    private ResolvedMapItems resolveItemReaderItems(JsonNode itemReader, JsonNode input,
                                                    JsonNode context, boolean jsonata,
                                                    ObjectNode variables, StateMachine sm) throws Exception {
        String resource = JsonNodes.asText(itemReader.path("Resource"), null);
        StatesIntegration integration = StatesIntegration.parse(resource).orElse(null);
        boolean listObjects = integration != null && integration.is("s3", "listObjectsV2");
        boolean getObject = integration != null && integration.is("s3", "getObject");
        if (!listObjects && !getObject) {
            throw new FailStateException("States.Runtime", "Unsupported ItemReader resource: " + resource);
        }

        int maxItems = resolveItemReaderMaxItems(itemReader, input, jsonata, context, variables);
        if (listObjects) {
            return resolveListObjectsItems(integration, itemReader, input, context, jsonata, variables, maxItems, sm);
        }

        String inputType = JsonNodes.asText(itemReader.path("ReaderConfig").path("InputType"), null);
        if (!"JSON".equals(inputType) && !"JSONL".equals(inputType) && !"CSV".equals(inputType)) {
            throw new FailStateException("States.ItemReaderFailed",
                    "ItemReader InputType " + inputType + " is not yet implemented by the emulator");
        }

        JsonNode resolvedParameters = resolveItemReaderParameters(itemReader, input, context, jsonata, variables);
        String bucket = JsonNodes.asText(resolvedParameters.path("Bucket"), null);
        String key = JsonNodes.asText(resolvedParameters.path("Key"), null);
        String versionId = JsonNodes.asText(resolvedParameters.path("VersionId"), null);
        authorizeMap(sm, "States.ItemReaderFailed",
                TaskPermissions.itemReaderGetObject(integration, bucket, key, versionId, sm));
        if (bucket == null || key == null) {
            throw new FailStateException("States.Runtime", "ItemReader Parameters must include Bucket and Key");
        }

        try {
            return readItems(itemReader, inputType, s3Service.getObject(bucket, key, versionId).getData(), maxItems);
        } catch (AwsException e) {
            throw new FailStateException("States.ItemReaderFailed", e.getMessage());
        }
    }

    /** The items of {@code data}, a dataset of {@code inputType} an ItemReader read. */
    private ResolvedMapItems readItems(JsonNode itemReader, String inputType, byte[] data, int maxItems) {
        try {
            if ("JSONL".equals(inputType)) {
                return new ResolvedMapItems(applyMaxItems(maxItems, readJsonLines(data)),
                        MapItemsSource.ITEM_READER_ARRAY);
            }
            if ("CSV".equals(inputType)) {
                return new ResolvedMapItems(applyMaxItems(maxItems, readCsvRows(itemReader, data)),
                        MapItemsSource.ITEM_READER_ARRAY);
            }
            JsonNode items = objectMapper.readTree(data);
            items = applyItemsPointer(itemReader, items);
            if (items.isObject()) {
                return new ResolvedMapItems(applyMaxItems(maxItems, normalizeObjectItems(items)),
                        MapItemsSource.ITEM_READER_OBJECT);
            }
            if (!items.isArray()) {
                throw new FailStateException("States.ItemReaderFailed",
                        "Attempting to map over non-iterable node.");
            }
            return new ResolvedMapItems(applyMaxItems(maxItems, items), MapItemsSource.ITEM_READER_ARRAY);
        } catch (FailStateException e) {
            throw e;
        } catch (Exception e) {
            throw new FailStateException("States.ItemReaderFailed",
                    e.getMessage() != null ? e.getMessage() : "Failed to parse ItemReader input");
        }
    }

    /**
     * One item per non-empty line. ReaderConfig.ItemsPointer is JSON only on AWS, so a JSONL
     * dataset is always the whole file.
     */
    private ArrayNode readJsonLines(byte[] data) throws IOException {
        ArrayNode items = objectMapper.createArrayNode();
        for (String line : new String(data, StandardCharsets.UTF_8).split("\\R")) {
            if (!line.isBlank()) {
                items.add(objectMapper.readTree(line));
            }
        }
        return items;
    }

    /**
     * Each data row becomes an object keyed by the headers. A row shorter than the headers pads
     * with empty strings and a longer one drops the surplus, as on AWS. Every value is a string.
     */
    private ArrayNode readCsvRows(JsonNode itemReader, byte[] data) {
        JsonNode readerConfig = itemReader.path("ReaderConfig");
        String headerLocation = JsonNodes.asText(readerConfig.path("CSVHeaderLocation"), "FIRST_ROW");
        List<List<String>> rows = CsvParser.parseAll(new String(data, StandardCharsets.UTF_8),
                csvDelimiter(JsonNodes.asText(readerConfig.path("CSVDelimiter"), "COMMA")));

        List<String> headers;
        int firstDataRow;
        if ("GIVEN".equals(headerLocation)) {
            headers = new ArrayList<>();
            for (JsonNode header : readerConfig.path("CSVHeaders")) {
                headers.add(JsonNodes.asText(header));
            }
            firstDataRow = 0;
        } else if ("FIRST_ROW".equals(headerLocation)) {
            headers = rows.isEmpty() ? List.of() : rows.get(0);
            firstDataRow = 1;
        } else {
            throw new FailStateException("States.ItemReaderFailed",
                    "ItemReader CSVHeaderLocation " + headerLocation + " is not supported");
        }

        ArrayNode items = objectMapper.createArrayNode();
        for (int row = firstDataRow; row < rows.size(); row++) {
            List<String> values = rows.get(row);
            ObjectNode item = objectMapper.createObjectNode();
            for (int column = 0; column < headers.size(); column++) {
                item.put(headers.get(column), column < values.size() ? values.get(column) : "");
            }
            items.add(item);
        }
        return items;
    }

    private char csvDelimiter(String delimiter) {
        return switch (delimiter) {
            case "COMMA" -> ',';
            case "PIPE" -> '|';
            case "SEMICOLON" -> ';';
            case "SPACE" -> ' ';
            case "TAB" -> '\t';
            default -> throw new FailStateException("States.ItemReaderFailed",
                    "ItemReader CSVDelimiter " + delimiter + " is not supported");
        };
    }

    private int resolveItemReaderMaxItems(JsonNode itemReader, JsonNode mapInput, boolean jsonata,
                                          JsonNode context, ObjectNode variables) {
        JsonNode readerConfig = itemReader.path("ReaderConfig");
        boolean hasMaxItems = readerConfig.has("MaxItems");
        boolean hasMaxItemsPath = readerConfig.has("MaxItemsPath");
        if (hasMaxItems && hasMaxItemsPath) {
            throw new FailStateException("States.Runtime",
                    "ReaderConfig cannot specify both MaxItems and MaxItemsPath", "MaxItems");
        }
        if (jsonata && hasMaxItemsPath) {
            throw new FailStateException("States.Runtime",
                    "ReaderConfig.MaxItemsPath is not supported by JSONata state machines", "MaxItemsPath");
        }

        boolean jsonataExpression = hasMaxItems
                && jsonata
                && readerConfig.get("MaxItems").isString()
                && JsonataEvaluator.isExpression(JsonNodes.asText(readerConfig.get("MaxItems")));
        if (hasMaxItemsPath) {
            JsonNode value = resolvePath(JsonNodes.asText(readerConfig.get("MaxItemsPath")), mapInput, context);
            long maxItems;
            try {
                maxItems = Long.parseLong(JsonNodes.asText(value));
            } catch (NumberFormatException e) {
                throw new FailStateException("States.Runtime",
                        "MaxItems must resolve to an integer of 0 or more", "MaxItems");
            }
            if (maxItems < 0) {
                throw new FailStateException(
                        "States.ItemReaderFailed", "field MaxItems must be positive", true);
            }
            return (int) Math.min(maxItems, ITEM_READER_MAX_ITEMS);
        }

        int maxItems = resolveMapIntegerField(
                readerConfig, "MaxItems", 0, mapInput, jsonata, context, variables);
        if (maxItems > ITEM_READER_MAX_ITEMS) {
            if (jsonataExpression) {
                return ITEM_READER_MAX_ITEMS;
            }
            throw new FailStateException(
                    "States.Runtime",
                    "MaxItems must resolve to an integer of " + ITEM_READER_MAX_ITEMS + " or less",
                    "MaxItems");
        }
        return maxItems;
    }

    private JsonNode resolveItemReaderParameters(JsonNode itemReader, JsonNode input, JsonNode context,
                                                 boolean jsonata, ObjectNode variables) throws Exception {
        if (jsonata && itemReader.has("Arguments")) {
            JsonNode statesVar = buildStatesVar(input, null, context);
            return jsonataEvaluator.resolveTemplate(
                    itemReader.get("Arguments"), "ItemReader/Arguments", statesVar, variables);
        }
        return resolveParameters(itemReader.path("Parameters"), input, context);
    }

    private ResolvedMapItems resolveListObjectsItems(StatesIntegration reader, JsonNode itemReader, JsonNode input,
                                                     JsonNode context, boolean jsonata, ObjectNode variables,
                                                     int maxItems, StateMachine sm) throws Exception {
        JsonNode parameters = resolveItemReaderParameters(itemReader, input, context, jsonata, variables);
        String bucket = JsonNodes.asText(parameters.path("Bucket"), null);
        String prefix = JsonNodes.asText(parameters.path("Prefix"), null);
        authorizeMap(sm, "States.ItemReaderFailed", TaskPermissions.itemReaderListObjects(reader, bucket, prefix, sm));
        if (bucket == null) {
            throw new FailStateException("States.Runtime", "ItemReader Parameters must include Bucket");
        }

        ArrayNode items = objectMapper.createArrayNode();
        try {
            // MaxItems keeps the first keys in order, so the listing itself is capped.
            for (S3Object object : s3Service.listObjects(bucket, prefix, null,
                    maxItems > 0 ? maxItems : Integer.MAX_VALUE)) {
                items.add(listObjectsItem(object, jsonata));
            }
        } catch (AwsException e) {
            throw new FailStateException("States.ItemReaderFailed", e.getMessage());
        }
        return new ResolvedMapItems(items, MapItemsSource.ITEM_READER_ARRAY);
    }

    // AWS renders LastModified as epoch seconds: a double in JSONPath state machines and an
    // integer in JSONata ones.
    private ObjectNode listObjectsItem(S3Object object, boolean jsonata) {
        ObjectNode item = objectMapper.createObjectNode();
        item.put("Etag", object.getETag());
        item.put("Key", object.getKey());
        long lastModified = object.getLastModified().getEpochSecond();
        if (jsonata) {
            item.put("LastModified", lastModified);
        } else {
            item.put("LastModified", (double) lastModified);
        }
        item.put("Size", object.getSize());
        item.put("StorageClass", object.getStorageClass());
        return item;
    }

    private ArrayNode normalizeObjectItems(JsonNode items) {
        ArrayNode normalized = objectMapper.createArrayNode();
        items.properties().iterator().forEachRemaining(entry -> {
            ObjectNode objectItem = objectMapper.createObjectNode();
            objectItem.put("Key", entry.getKey());
            objectItem.set("Value", entry.getValue());
            normalized.add(objectItem);
        });
        return normalized;
    }

    private JsonNode applyItemsPointer(JsonNode itemReader, JsonNode items) {
        String itemsPointer = JsonNodes.asText(itemReader.path("ReaderConfig").path("ItemsPointer"), null);
        if (itemsPointer == null || itemsPointer.isEmpty()) {
            return items;
        }

        JsonNode pointedItems = items.at(itemsPointer);
        if (pointedItems.isMissingNode()) {
            throw new FailStateException("States.ItemReaderFailed",
                    "The provided ReaderConfig.ItemsPointer does not match any valid path in the JSON structure.");
        }
        inspect("afterItemsPointer", pointedItems);
        return pointedItems;
    }

    private JsonNode applyMaxItems(int maxItems, JsonNode items) {
        if (maxItems <= 0 || !items.isArray() || items.size() <= maxItems) {
            return items;
        }

        ArrayNode limited = objectMapper.createArrayNode();
        for (int i = 0; i < maxItems; i++) {
            limited.add(items.get(i));
        }
        return limited;
    }

    /**
     * Runs the states of one Parallel branch or one Map iteration. Their events count against the
     * execution's history-event limit, as on AWS.
     */
    private JsonNode executeBranch(String startAt, JsonNode states, JsonNode input, HistoryChain chain,
                                   StateMachine sm, String topLevelQueryLanguage, JsonNode context,
                                   ObjectNode variables) throws Exception {
        ExecutionCheckpoint.Position start = chain.begin(startAt, input, variables);
        restoreVariables(variables, start);
        JsonNode currentInput = start.input();
        String currentState = start.state();

        while (currentState != null) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Step Functions branch execution was interrupted");
            }
            JsonNode stateDef = states.path(currentState);
            if (stateDef.isMissingNode()) {
                throw new RuntimeException("State not found: " + currentState);
            }
            // A Parallel or Map branch runs on its own thread and is not cut mid-state by the
            // execution's TimeoutSeconds: the state loop that resumes once the branch returns
            // is where the budget is enforced.
            StateResult result = runState(chain, currentState, stateDef, currentInput, sm, topLevelQueryLanguage,
                    context, variables, Long.MAX_VALUE);
            currentInput = result.output();
            currentState = result.nextState();
        }
        return currentInput;
    }

    // ──────────────────────────── JSONata helpers ────────────────────────────

    boolean isJsonata(JsonNode stateDef, String topLevelQueryLanguage) {
        String stateQL = JsonNodes.asText(stateDef.path("QueryLanguage"), null);
        return QUERY_LANGUAGE_JSONATA.equals(stateQL != null ? stateQL : topLevelQueryLanguage);
    }

    private JsonNode buildStatesVar(JsonNode input, JsonNode result) {
        return buildStatesVar(input, result, null);
    }

    private JsonNode buildStatesVar(JsonNode input, JsonNode result, JsonNode context) {
        ObjectNode states = objectMapper.createObjectNode();
        states.set("input", input);
        if (result != null) {
            states.set("result", result);
        }
        if (context != null) {
            states.set("context", context);
        }
        return states;
    }

    /**
     * $states inside a Catch block: errorOutput is bound in addition to input and context, and is the
     * only place AWS makes it available.
     */
    private JsonNode buildCatchStatesVar(JsonNode input, JsonNode errorOutput, JsonNode context) {
        ObjectNode states = (ObjectNode) buildStatesVar(input, null, context);
        states.set("errorOutput", errorOutput);
        return states;
    }

    /**
     * Build the $states.context object for an execution.
     * Contains Execution metadata (Id, Input, Name, RoleArn, StartTime, RedriveCount, and RedriveTime once redriven).
     */
    private JsonNode buildContext(Execution exec, StateMachine sm) {
        ObjectNode context = objectMapper.createObjectNode();
        ObjectNode execution = objectMapper.createObjectNode();
        execution.put("Id", exec.getExecutionArn());
        execution.put("Name", exec.getName());
        execution.put("RoleArn", sm.getRoleArn());
        execution.put("StartTime", Instant.ofEpochMilli((long) (exec.getStartDate() * 1000)).toString());
        if (exec.getInput() != null) {
            execution.set("Input", parseInput(exec.getInput()));
        }
        execution.put("RedriveCount", exec.getRedriveCount());
        if (exec.getRedriveDate() != null) {
            execution.put("RedriveTime", Instant.ofEpochMilli(Math.round(exec.getRedriveDate() * 1000)).toString());
        }
        context.set("Execution", execution);
        ObjectNode stateMachine = objectMapper.createObjectNode();
        stateMachine.put("Id", sm.getStateMachineArn());
        stateMachine.put("Name", sm.getName());
        context.set("StateMachine", stateMachine);
        // Task node — Token is populated by executeTaskState when waitForTaskToken is active
        ObjectNode task = objectMapper.createObjectNode();
        task.putNull("Token");
        context.set("Task", task);
        return context;
    }

    private void updateStateContext(JsonNode execContext, String stateName) {
        ObjectNode context = (ObjectNode) execContext;
        ObjectNode state = objectMapper.createObjectNode();
        state.put("Name", stateName);
        state.put("EnteredTime", Instant.now().toString());
        state.put("RetryCount", 0);
        context.set("State", state);
    }

    /**
     * Apply the JSONata Assign and Output fields of a state.
     *
     * <p>Every variable reference in a state — including the state's own Output — resolves against
     * the values the variables held on state entry. Assign and Output are therefore both evaluated
     * against the pre-assignment scope, and the new values are committed only afterwards, becoming
     * visible to the <em>next</em> state. A state's Output never observes that same state's Assign.
     *
     * <p>This also makes assignments within one Assign block independent of each other: given
     * {@code $x=3, $a=6} and {@code {"x": "{% $a %}", "nextX": "{% $x %}"}}, AWS ends with
     * {@code $x=6, $nextX=3}.
     *
     * <p>Output, when present, is resolved as a template with $states bound; when absent, the result
     * is passed through directly (or input if result is null).
     */
    private JsonNode applyJsonataOutput(JsonNode holder, JsonNode input, JsonNode result, JsonNode context,
                                        ObjectNode variables) {
        JsonNode statesVar = buildStatesVar(input, result, context);
        return applyJsonataAssignAndOutput(holder, "", statesVar, result != null ? result : input, variables);
    }

    /**
     * Apply the Assign and Output fields of anything that can carry them: a state, a Choice rule, or
     * a Catch clause. {@code fallbackOutput} is the value that becomes the output when Output is absent.
     *
     * <p>{@code holderPrefix} is what AWS puts before the holder's own field names in the cause of a
     * States.QueryEvaluationError: empty for a state, {@code "Choices[1]/"} for the second Choice
     * rule, {@code "Catch[1]/"} for the second Catch clause. AWS names a rule's own Output
     * {@code Choices[1]/Output/v}, not {@code Output/v}.
     */
    private JsonNode applyJsonataAssignAndOutput(JsonNode holder, String holderPrefix, JsonNode statesVar,
                                                 JsonNode fallbackOutput, ObjectNode variables) {
        JsonNode assigned = evaluateJsonataAssign(holder, holderPrefix, statesVar, variables);
        JsonNode output = holder.has("Output")
                ? jsonataEvaluator.resolveTemplate(holder.get("Output"), holderPrefix + "Output", statesVar, variables)
                : fallbackOutput;
        commitJsonataAssign(assigned, variables);
        return output;
    }

    private JsonNode evaluateJsonataAssign(JsonNode holder, String holderPrefix, JsonNode statesVar,
                                           ObjectNode variables) {
        if (!holder.has("Assign")) {
            return null;
        }
        JsonNode assigned = jsonataEvaluator.resolveTemplate(
                holder.get("Assign"), holderPrefix + "Assign", statesVar, variables);
        if (assigned == null || !assigned.isObject()) {
            throw new FailStateException("States.Runtime", "Assign must evaluate to an object");
        }
        return assigned;
    }

    private void commitJsonataAssign(JsonNode assigned, ObjectNode variables) {
        if (assigned == null) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = assigned.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            variables.set(entry.getKey(), entry.getValue());
        }
    }

    // ──────────────────────────── Path resolution ────────────────────────────

    /**
     * {@code InputPath} is a Reference Path, so it may be rooted at the Context Object as well as
     * at the state input; {@code context} is what makes a {@code $$} path resolve instead of
     * narrowing the input to null.
     */
    private JsonNode applyInputPath(JsonNode stateDef, JsonNode input, JsonNode context) {
        JsonNode effectiveInput = resolveInputPath(stateDef, input, context);
        StateTest test = STATE_TEST.get();
        if (test != null) {
            test.inspection().recordJsonPath("afterInputPath", effectiveInput);
        }
        return effectiveInput;
    }

    private JsonNode resolveInputPath(JsonNode stateDef, JsonNode input, JsonNode context) {
        if (!stateDef.has("InputPath")) {
            return input;
        }
        String path = JsonNodes.asText(stateDef.get("InputPath"));
        if (path == null || path.equals("null")) {
            return objectMapper.createObjectNode();
        }
        return resolvePath(path, input, context);
    }

    /**
     * Workflow variables of the JSONPath state running on this thread. AWS lets JSONPath states read
     * variables through {@code $name} / {@code $name.path} references and write them with
     * {@code Assign}; the JSONPath resolvers have no {@code variables} parameter, so
     * {@link #runEnteredState} exposes the state's scope here for the duration of the state
     * (Map iterations and Parallel branches run their own states, so each sees its own scope).
     * Not set for JSONata states, which use {@code variables} directly.
     */
    private static final ThreadLocal<JsonPathScope> JSONPATH_SCOPE = new ThreadLocal<>();

    /** The test {@link #testState} runs on this thread, whose steps report to it. Not set in an execution. */
    private static final ThreadLocal<StateTest> STATE_TEST = new ThreadLocal<>();

    private static void inspect(String field, JsonNode value) {
        StateTest test = STATE_TEST.get();
        if (test != null) {
            test.inspection().record(field, value);
        }
    }

    private record JsonPathScope(ObjectNode variables, JsonNode context, ObjectNode pendingAssignments) {
    }

    private static void restoreJsonPathScope(JsonPathScope previousScope) {
        if (previousScope == null) {
            JSONPATH_SCOPE.remove();
        } else {
            JSONPATH_SCOPE.set(previousScope);
        }
    }

    private JsonNode resolveMapItemParameters(JsonNode template, JsonNode input, JsonNode context,
                                               ObjectNode variables) throws Exception {
        JsonPathScope previousScope = JSONPATH_SCOPE.get();
        JSONPATH_SCOPE.set(new JsonPathScope(variables, context, objectMapper.createObjectNode()));
        try {
            return resolveParameters(template, input, context);
        } finally {
            restoreJsonPathScope(previousScope);
        }
    }

    /**
     * Resolves a JSONPath workflow-variable reference ({@code $name}, {@code $name.field},
     * {@code $name[0]}), or returns {@code null} when {@code path} is not one ({@code $}, {@code $.},
     * {@code $[}, {@code $$}). An unknown variable fails the state with States.Runtime, as on AWS.
     */
    private JsonNode resolveVariableReference(String path) {
        if (path == null || path.startsWith("$$") || path.startsWith("$.") || path.startsWith("$[")) {
            return null;
        }
        Matcher m = ChoiceOperators.variableReferenceMatcher(path);
        if (!m.matches()) {
            return null;
        }
        JsonPathScope scope = JSONPATH_SCOPE.get();
        JsonNode value = scope == null ? null : scope.variables().get(m.group(1));
        if (value == null) {
            throw new FailStateException("States.Runtime",
                    "The JSONPath variable reference '" + path + "' refers to an undefined variable '" + m.group(1) + "'");
        }
        String rest = m.group(2);
        return rest.isEmpty() ? value : resolvePathNode("$" + rest, value, null);
    }

    /**
     * JSONPath {@code Assign}: evaluated against the state result (Pass: after Parameters/Result; Task,
     * Map, Parallel: the raw result, before ResultSelector; Choice: the effective input; Catch: the error
     * output; Wait: the effective input) with the variables as they were on state entry. Values stay
     * pending until the state finishes successfully, so output processing cannot see its assignments.
     */
    private void applyJsonPathAssign(JsonNode holder, JsonNode result) throws Exception {
        JsonPathScope scope = JSONPATH_SCOPE.get();
        if (scope == null || holder == null || !holder.has("Assign")) {
            return;
        }
        JsonNode assigned = resolveParameters(holder.get("Assign"), result, scope.context());
        if (assigned == null || !assigned.isObject()) {
            throw new FailStateException("States.Runtime", "Assign must evaluate to an object");
        }
        scope.pendingAssignments().setAll((ObjectNode) assigned);
    }

    private JsonNode mergeResult(JsonNode stateDef, JsonNode input, JsonNode result) throws Exception {
        JsonNode merged = applyResultPath(stateDef, input, result);
        inspect("afterResultPath", merged);
        return merged;
    }

    private JsonNode applyResultPath(JsonNode stateDef, JsonNode input, JsonNode result) throws Exception {
        if (!stateDef.has("ResultPath")) {
            return result;
        }
        String resultPath = JsonNodes.asText(stateDef.get("ResultPath"));
        try {
            return ResultPathMerge.merge(input, resultPath, result, objectMapper);
        } catch (ResultPathMerge.ResultPathMatchException e) {
            // AWS fails a non-applicable ResultPath with States.ResultPathMatchFailure rather than
            // silently discarding the state input.
            throw new FailStateException("States.ResultPathMatchFailure", e.getMessage());
        }
    }

    /** {@code OutputPath} is a Reference Path, so it reads the Context Object as InputPath does. */
    private JsonNode applyOutputPath(JsonNode stateDef, JsonNode output, JsonNode context) {
        if (!stateDef.has("OutputPath")) {
            return output;
        }
        String path = JsonNodes.asText(stateDef.get("OutputPath"));
        if (path == null || path.equals("null")) {
            return objectMapper.createObjectNode();
        }
        return resolvePath(path, output, context);
    }

    JsonNode resolveParameters(JsonNode parameters, JsonNode input, JsonNode context) throws Exception {
        if (parameters.isObject()) {
            ObjectNode resolved = objectMapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = parameters.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                if (key.endsWith(".$")) {
                    String realKey = key.substring(0, key.length() - 2);
                    String path = JsonNodes.asText(val);
                    if (path.startsWith("$$.")) {
                        // Context reference: $$. → resolve against context as $.
                        String contextPath = "$." + path.substring(3);
                        resolved.set(realKey, context == null
                                ? NullNode.getInstance()
                                : resolvePayloadTemplateReference(contextPath, context, null, key, context));
                    } else if ("$$".equals(path)) {
                        resolved.set(realKey, context);
                    } else {
                        // Pass the Context Object through so a $$. reference nested inside an
                        // intrinsic (e.g. States.Format(..., $$.Map.Item.Value.x)) can resolve it;
                        // for a plain $. or States.* input reference, context is simply ignored.
                        resolved.set(realKey, resolvePayloadTemplateReference(path, input, context, key, input));
                    }
                } else if (val.isObject() || val.isArray()) {
                    resolved.set(key, resolveParameters(val, input, context));
                } else {
                    resolved.set(key, val);
                }
            }
            return resolved;
        }
        if (parameters.isArray()) {
            // Payload templates resolve .$ references at any depth, including inside arrays
            // (e.g. an ECS Overrides.ContainerOverrides[].Environment[].Value.$).
            ArrayNode resolvedArray = objectMapper.createArrayNode();
            for (JsonNode element : parameters) {
                resolvedArray.add(resolveParameters(element, input, context));
            }
            return resolvedArray;
        }
        return parameters;
    }

    JsonNode resolvePath(String path, JsonNode root) {
        return resolvePath(path, root, null);
    }

    /**
     * Resolve a JSONPath reference or {@code States.*} intrinsic. When {@code context} is
     * non-null it is the Context Object ({@code $$}), letting intrinsic arguments reference it
     * (e.g. a {@code $$.Map.Item.Value.x} argument nested inside {@code States.Format(...)}).
     * It is null for ordinary input-only resolution, which preserves existing behavior.
     *
     * <p>Most callers do not distinguish an absent path from an explicit null, so both collapse
     * to null; callers that care about presence (e.g. {@code IsPresent}) use {@link #resolvePathNode}.
     */
    JsonNode resolvePath(String path, JsonNode root, JsonNode context) {
        JsonNode node = resolvePathNode(path, root, context);
        return node.isMissingNode() ? NullNode.getInstance() : node;
    }

    JsonNode resolvePathNode(String path, JsonNode root) {
        return resolvePathNode(path, root, null);
    }

    /**
     * Resolves a reference path while preserving the distinction between an explicit null value
     * (returns a {@link NullNode}) and a missing/absent path (returns a {@link MissingNode}).
     * {@link #resolvePath} collapses both to null; only callers that care about presence
     * (e.g. {@code IsPresent}) should use this variant. When {@code context} is non-null it is the
     * Context Object available to direct {@code $$} references and {@code States.*} intrinsic arguments.
     */
    JsonNode resolvePathNode(String path, JsonNode root, JsonNode context) {
        if (path == null || "$".equals(path)) {
            return root;
        }
        if (path.startsWith("States.")) {
            return evaluateIntrinsic(path, root, context);
        }
        JsonNode variable = resolveVariableReference(path);
        if (variable != null) {
            return variable;
        }
        if ("$$".equals(path)) {
            return context == null ? MissingNode.getInstance() : context;
        }
        if (path.startsWith("$$.") || path.startsWith("$$[")) {
            if (context == null || !ChoiceOperators.isReferencePath(path)) {
                return MissingNode.getInstance();
            }
            path = "$" + path.substring(2);
            root = context;
        }
        // Support dotted ($.a.b) and root-bracket ($[*], $[0]) forms; anything else is unsupported.
        if (!path.startsWith("$.") && !path.startsWith("$[")) {
            return MissingNode.getInstance();
        }
        if (isAdvancedJsonPath(path)) {
            return resolveAdvancedJsonPath(path, root);
        }
        return walkPath(splitPathSegments(path), 0, root);
    }

    /**
     * Resolves a {@code ".$"} payload template reference (a {@code Parameters}, {@code
     * ResultSelector}, or {@code ItemSelector} field). AWS keeps one narrow leniency here: an
     * out-of-range array index resolves to null and the state keeps running (confirmed against
     * real AWS). Every other unresolvable reference, such as a missing object key at any depth,
     * fails the state with {@code States.Runtime} naming the path, the field, and the input it
     * was resolved against, rather than silently continuing with null. Wildcard paths keep the
     * pre-existing null-collapsing behavior, since a projection already filters out its own
     * misses rather than failing.
     *
     * @param path         the reference path or {@code States.*} intrinsic taken from the field's
     *                     {@code ".$"} value
     * @param searchRoot   what the path is resolved against
     * @param context      the Context Object, for a {@code States.*} intrinsic argument nested in
     *                     the reference
     * @param fieldKey     the original template key (including its {@code ".$"} suffix), named in
     *                     the failure cause
     * @param reportedInput the value named as "the input" in the failure cause
     */
    private JsonNode resolvePayloadTemplateReference(String path, JsonNode searchRoot, JsonNode context,
                                                       String fieldKey, JsonNode reportedInput) {
        if (path == null || "$".equals(path)) {
            return searchRoot;
        }
        if (path.startsWith("States.")) {
            return evaluateIntrinsic(path, searchRoot, context);
        }
        String referencePath = path;
        Matcher variable = ChoiceOperators.variableReferenceMatcher(path);
        if (variable.matches()) {
            searchRoot = resolveVariableReference("$" + variable.group(1));
            path = "$" + variable.group(2);
            if ("$".equals(path)) {
                return searchRoot;
            }
        }
        if (!path.startsWith("$.") && !path.startsWith("$[")) {
            return NullNode.getInstance();
        }
        if (isAdvancedJsonPath(path)) {
            JsonNode value = resolveAdvancedJsonPath(path, searchRoot);
            if (!value.isMissingNode()) {
                return value;
            }
            throw unresolvedPayloadTemplateReference(referencePath, fieldKey, reportedInput);
        }
        String[] parts = splitPathSegments(path);
        if (containsWildcard(parts)) {
            JsonNode value = walkPath(parts, 0, searchRoot);
            return value.isMissingNode() ? NullNode.getInstance() : value;
        }
        PathLookup lookup = walkPathTracked(parts, 0, searchRoot);
        if (!lookup.value.isMissingNode()) {
            return lookup.value;
        }
        if (lookup.outOfRangeArrayIndex) {
            return NullNode.getInstance();
        }
        throw unresolvedPayloadTemplateReference(referencePath, fieldKey, reportedInput);
    }

    private static boolean isAdvancedJsonPath(String path) {
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < path.length(); i++) {
            char current = path.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (current == '\\') {
                    escaped = true;
                } else if (current == quote) {
                    quote = 0;
                }
                continue;
            }
            if (current == '\'' || current == '"') {
                quote = current;
            } else if (current == '.' && i + 1 < path.length() && path.charAt(i + 1) == '.') {
                return true;
            } else if (current == '[' && i + 2 < path.length()
                    && path.charAt(i + 1) == '?' && path.charAt(i + 2) == '(') {
                return true;
            }
        }
        return false;
    }

    private JsonNode resolveAdvancedJsonPath(String path, JsonNode root) {
        try {
            String compatiblePath = normalizeJsonPathNullNegation(path);
            Object result = JsonPath.using(jsonPathConfiguration).parse(root).read(compatiblePath);
            return result instanceof JsonNode jsonNode ? jsonNode : objectMapper.valueToTree(result);
        } catch (PathNotFoundException e) {
            return MissingNode.getInstance();
        } catch (InvalidPathException e) {
            throw new FailStateException("States.Runtime", "Invalid JSONPath '" + path + "': " + e.getMessage());
        }
    }

    /**
     * Jayway treats {@code !@.key} as a non-existence check. Step Functions also considers an
     * explicit null value falsy, so expand only simple negated path operands to include that case.
     */
    private static String normalizeJsonPathNullNegation(String path) {
        StringBuilder normalized = null;
        int copiedThrough = 0;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < path.length(); i++) {
            char current = path.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (current == '\\') {
                    escaped = true;
                } else if (current == quote) {
                    quote = 0;
                }
                continue;
            }
            if (current == '\'' || current == '"') {
                quote = current;
                continue;
            }
            if (current != '!' || !isUnaryJsonPathNegation(path, i)) {
                continue;
            }

            int operandStart = i + 1;
            while (operandStart < path.length() && Character.isWhitespace(path.charAt(operandStart))) {
                operandStart++;
            }
            if (operandStart >= path.length()
                    || (path.charAt(operandStart) != '@' && path.charAt(operandStart) != '$')) {
                continue;
            }
            int operandEnd = jsonPathOperandEnd(path, operandStart);
            if (operandEnd < 0) {
                continue;
            }

            if (normalized == null) {
                normalized = new StringBuilder(path.length() + 32);
            }
            normalized.append(path, copiedThrough, i)
                    .append('(')
                    .append(path, i, operandEnd)
                    .append(" || ")
                    .append(path, operandStart, operandEnd)
                    .append(" == null)");
            copiedThrough = operandEnd;
            i = operandEnd - 1;
        }
        return normalized == null ? path : normalized.append(path, copiedThrough, path.length()).toString();
    }

    private static boolean isUnaryJsonPathNegation(String path, int index) {
        int previous = index - 1;
        while (previous >= 0 && Character.isWhitespace(path.charAt(previous))) {
            previous--;
        }
        return previous < 0 || "([?&|,".indexOf(path.charAt(previous)) >= 0;
    }

    private static int jsonPathOperandEnd(String path, int operandStart) {
        int index = operandStart + 1;
        boolean hasSegment = false;
        while (index < path.length()) {
            char current = path.charAt(index);
            if (current == '.') {
                int memberStart = ++index;
                while (index < path.length() && !isJsonPathOperandDelimiter(path.charAt(index))) {
                    index++;
                }
                if (index == memberStart) {
                    return -1;
                }
                hasSegment = true;
            } else if (current == '[') {
                int bracketEnd = simpleJsonPathBracketEnd(path, index);
                if (bracketEnd < 0) {
                    return -1;
                }
                index = bracketEnd;
                hasSegment = true;
            } else {
                break;
            }
        }
        if (index < path.length() && path.charAt(index) == '(') {
            return -1;
        }
        return hasSegment ? index : -1;
    }

    private static boolean isJsonPathOperandDelimiter(char value) {
        return Character.isWhitespace(value) || ".[]()&|=!<>,".indexOf(value) >= 0;
    }

    private static int simpleJsonPathBracketEnd(String path, int openBracket) {
        char quote = 0;
        boolean escaped = false;
        for (int i = openBracket + 1; i < path.length(); i++) {
            char current = path.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (current == '\\') {
                    escaped = true;
                } else if (current == quote) {
                    quote = 0;
                }
                continue;
            }
            if (current == '\'' || current == '"') {
                quote = current;
            } else if (current == ']') {
                return i + 1;
            } else if (current == '[' || current == '?' || current == '(' || current == ')') {
                return -1;
            }
        }
        return -1;
    }

    private static FailStateException unresolvedPayloadTemplateReference(String path, String fieldKey,
                                                                           JsonNode reportedInput) {
        return new FailStateException("States.Runtime",
                "The JSONPath '" + path + "' specified for the field '" + fieldKey
                        + "' could not be found in the input '" + reportedInput + "'");
    }

    private static boolean containsWildcard(String[] parts) {
        for (String part : parts) {
            if ("*".equals(part)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The result of {@link #walkPathTracked}: the resolved value (or a {@link MissingNode}), and
     * whether the miss was specifically an out-of-range array index, the one case AWS resolves to
     * null instead of failing the state.
     */
    private static final class PathLookup {
        final JsonNode value;
        final boolean outOfRangeArrayIndex;

        PathLookup(JsonNode value, boolean outOfRangeArrayIndex) {
            this.value = value;
            this.outOfRangeArrayIndex = outOfRangeArrayIndex;
        }
    }

    /**
     * Walks a wildcard-free reference path like {@link #walkPath}, but also reports whether an
     * unresolved result came from indexing past the end of an array, which real AWS resolves to
     * null, as opposed to a missing object key or a step through a non-container value at any
     * position, which fails the state.
     */
    private PathLookup walkPathTracked(String[] parts, int idx, JsonNode current) {
        for (int i = idx; i < parts.length; i++) {
            if (current == null || current.isMissingNode() || current.isNull()) {
                return new PathLookup(MissingNode.getInstance(), false);
            }
            String part = parts[i];
            boolean arrayIndexStep = current.isArray() && isArrayIndex(part);
            int index = arrayIndexStep ? parseArrayIndex(part) : -1;
            if (arrayIndexStep && index < 0) {
                return new PathLookup(MissingNode.getInstance(), true);
            }
            JsonNode next = arrayIndexStep ? current.path(index) : current.path(part);
            if (next.isMissingNode()) {
                return new PathLookup(MissingNode.getInstance(), arrayIndexStep);
            }
            current = next;
        }
        return new PathLookup(current, false);
    }

    /**
     * Parses an all-digit path segment as an array index, returning -1 for a value that overflows
     * {@code int} rather than throwing, since AWS treats any index past the end of the array
     * (including one too large to represent) as an out-of-range miss instead of a parse failure.
     */
    private static int parseArrayIndex(String segment) {
        try {
            long value = Long.parseLong(segment);
            return value > Integer.MAX_VALUE ? -1 : (int) value;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Splits dotted, indexed, wildcard, and bracket-quoted AWS reference-path segments. */
    private String[] splitPathSegments(String path) {
        List<String> segments = new ArrayList<>();
        int index = 1;
        while (index < path.length()) {
            char current = path.charAt(index);
            if (current == '.') {
                int start = ++index;
                while (index < path.length()
                        && path.charAt(index) != '.' && path.charAt(index) != '[') {
                    index++;
                }
                if (index > start) {
                    segments.add(path.substring(start, index));
                }
                continue;
            }
            if (current != '[') {
                return new String[]{path};
            }
            index++;
            if (index >= path.length()) {
                return new String[]{path};
            }
            char first = path.charAt(index);
            if (first == '\'' || first == '"') {
                char quote = first;
                StringBuilder member = new StringBuilder();
                index++;
                boolean closed = false;
                while (index < path.length()) {
                    char ch = path.charAt(index++);
                    if (ch == '\\' && index < path.length()) {
                        member.append(path.charAt(index++));
                    } else if (ch == quote) {
                        closed = true;
                        break;
                    } else {
                        member.append(ch);
                    }
                }
                if (!closed || index >= path.length() || path.charAt(index) != ']') {
                    return new String[]{path};
                }
                segments.add(member.toString());
                index++;
                continue;
            }
            int start = index;
            while (index < path.length() && path.charAt(index) != ']') {
                index++;
            }
            if (index >= path.length()) {
                return new String[]{path};
            }
            segments.add(path.substring(start, index));
            index++;
        }
        return segments.toArray(String[]::new);
    }

    /**
     * Walks the remaining path segments from {@code idx}. A {@code *} segment projects the rest of
     * the path over each element of the current array and collects the results into an array
     * (e.g. {@code $.Regions[*].RegionName}). When the projected suffix contains a further wildcard,
     * the nested projections are flattened one level so {@code $[*][*]} flattens an array of arrays.
     * A purely numeric segment indexes into an array (e.g. {@code $.items[0]}).
     */
    private JsonNode walkPath(String[] parts, int idx, JsonNode current) {
        for (int i = idx; i < parts.length; i++) {
            if (current == null || current.isMissingNode() || current.isNull()) {
                return MissingNode.getInstance();
            }
            String part = parts[i];
            if ("*".equals(part)) {
                if (!current.isArray()) {
                    return MissingNode.getInstance();
                }
                boolean flattenSub = false;
                for (int j = i + 1; j < parts.length; j++) {
                    if ("*".equals(parts[j])) {
                        flattenSub = true;
                        break;
                    }
                }
                ArrayNode projected = objectMapper.createArrayNode();
                for (JsonNode element : current) {
                    JsonNode value = walkPath(parts, i + 1, element);
                    // Only absent matches are skipped; an explicit null is a real value and is kept,
                    // so $[*].field over [{"field":null},{"field":"x"}] yields [null,"x"].
                    if (value == null || value.isMissingNode()) {
                        continue;
                    }
                    if (flattenSub && value.isArray()) {
                        value.forEach(projected::add);
                    } else {
                        projected.add(value);
                    }
                }
                return projected;
            }
            if (current.isArray() && isArrayIndex(part)) {
                current = current.path(Integer.parseInt(part));
            } else {
                current = current.path(part);
            }
        }
        return current;
    }

    private static boolean isArrayIndex(String segment) {
        if (segment.isEmpty()) {
            return false;
        }
        for (int i = 0; i < segment.length(); i++) {
            if (!Character.isDigit(segment.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Implements the Step Functions HTTP Task request flow. The EventBridge connection's
     * authorization, headers, query parameters and body parameters are merged over the
     * task's, the connection's value winning on a conflict, as
     * <a href="https://docs.aws.amazon.com/step-functions/latest/dg/call-https-apis.html#http-task-data-merge">documented</a>.
     *
     * TODO: Add HTTP retry support. This can be done via Mutiny's retry mechanism
     * but most likely better to be done at a higher level to support other tasks.
     *
     * TODO: Add HTTP Task coverage for unsupported binary/media response content types.
     */
    private JsonNode invokeHttp(JsonNode input, String region) {
        String rawUri = JsonNodes.asText(input.path("ApiEndpoint"), null);
        String method = JsonNodes.asText(input.path("Method"), null);
        long timeoutMillis = JsonNodes.asLong(input.path("TimeoutSeconds"), 60) * 1_000;
        JsonNode headers = input.path("Headers");
        JsonNode queryParameters = input.path("QueryParameters");
        JsonNode requestBody = input.path("RequestBody");
        String requestBodyEncoding = JsonNodes.asText(input.path("Transform").path("RequestBodyEncoding"), "NONE");

        if (rawUri == null || rawUri.isBlank()) {
            throw new FailStateException("States.Runtime", "ApiEndpoint is required for HTTP task");
        }
        URI uri = URI.create(rawUri);
        boolean isHttps = "https".equalsIgnoreCase(uri.getScheme());
        boolean allowPlainHttp = config.services().stepfunctions().allowPlaintextHttp();
        if (!allowPlainHttp && !isHttps) {
            throw new FailStateException("States.Runtime", "The value for the 'ApiEndpoint' field must have the scheme 'https'. " +
                                                           "You can enable plaintext http via 'floci.services.stepfunctions.allow-plaintext-http=true'.");
        }

        validateHttpMethod(method);
        String connectionArn = connectionArn(input);
        validateHttpHeaders(headers);
        // The connection's OAuth token exchange spends the same TimeoutSeconds as the request.
        long deadlineNanos = nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        ConnectionHttpParameters connection = connectionHttpParameters(connectionArn, region);
        long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoTime.getAsLong());
        if (remainingMillis <= 0) {
            throw new FailStateException("States.Http.Socket", "The timeout period of " + timeoutMillis
                    + "ms has been exceeded while authorizing with the connection");
        }

        HttpRequestPayload requestPayload = requestPayload(
                mergeConnectionBody(requestBody, connection.bodyParameters()), requestBodyEncoding,
                input.path("Transform").path("RequestEncodingOptions"));
        MultiMap requestHeaders = requestHeaders(headers, requestPayload.contentType());
        connection.headers().forEach(requestHeaders::set);
        MultiMap requestQueryParameters = queryParameters(queryParameters, connection.queryStringParameters());

        try {
            InetAddress target = httpTaskTarget(uri, deadlineNanos, timeoutMillis);
            int port = uri.getPort() != -1 ? uri.getPort() : isHttps ? 443 : 80;
            // The Host header, SNI and certificate check stay on the endpoint's name; the socket goes to the
            // address that was checked.
            long sendMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoTime.getAsLong());
            if (sendMillis <= 0) {
                throw new FailStateException("States.Http.Socket", "The timeout period of " + timeoutMillis
                        + "ms has been exceeded while resolving the ApiEndpoint host");
            }
            HttpRequest<Buffer> request = webClient.requestAbs(HttpMethod.valueOf(method),
                        SocketAddress.inetSocketAddress(port, target.getHostAddress()), rawUri)
                .timeout(sendMillis)
                .putHeaders(requestHeaders)
                .putHeader("User-Agent", HTTP_TASK_USER_AGENT + region);
            request.queryParams().addAll(requestQueryParameters);

            LOG.infov("Step Functions HTTP task sending request: method={0}, uri={1}", method, loggableUri(uri));
            StateTest test = STATE_TEST.get();
            if (test != null && test.inspection().isTraced()) {
                traceHttpRequest(test.inspection(), input, connection, requestHeaders, requestPayload, region);
            }
            HttpResponse<Buffer> response = sendHttpRequest(request, requestPayload);
            if (test != null && test.inspection().isTraced()) {
                List<Map.Entry<String, String>> responseHeaders = response.headers().names().stream()
                        .flatMap(name -> response.headers().getAll(name).stream().map(value -> Map.entry(name, value)))
                        .toList();
                test.inspection().recordHttpResponse(uri.getScheme(), response.statusCode(), response.statusMessage(),
                        responseHeaders, response.bodyAsString());
            }
            validateHttpStatus(response);
            validateHttpResponse(response);
            return httpResultJson(response);
        } catch (FailStateException e) {
            throw e;
        } catch (CompletionException e) {
            if (e.getCause() instanceof NoStackTraceTimeoutException) {
                throw new FailStateException("States.Http.Socket", e.getCause().getMessage());
            } else {
                throw new FailStateException("States.TaskFailed", e.getCause().getMessage());
            }
        } catch (Exception e) {
            throw new FailStateException("States.TaskFailed", e.getMessage());
        }
    }

    /** Shows the request of an HTTP Task, without what the connection adds to it unless the test reveals secrets. */
    private void traceHttpRequest(StateInspection inspection, JsonNode input, ConnectionHttpParameters connection,
                                  MultiMap sentHeaders, HttpRequestPayload sentPayload, String region) {
        boolean revealed = inspection.areSecretsRevealed();
        HttpRequestPayload payload = revealed ? sentPayload : requestPayload(input.path("RequestBody"),
                JsonNodes.asText(input.path("Transform").path("RequestBodyEncoding"), "NONE"),
                input.path("Transform").path("RequestEncodingOptions"));
        MultiMap headers = revealed ? sentHeaders : requestHeaders(input.path("Headers"), payload.contentType());
        headers.set("User-Agent", HTTP_TASK_USER_AGENT + region);
        MultiMap query = queryParameters(input.path("QueryParameters"),
                revealed ? connection.queryStringParameters() : Map.of());
        String endpoint = JsonNodes.asText(input.path("ApiEndpoint"));
        String queryText = query.entries().stream()
                .map(parameter -> URLEncoder.encode(parameter.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(parameter.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        String url = queryText.isEmpty() ? endpoint : endpoint + (endpoint.contains("?") ? "&" : "?") + queryText;
        inspection.recordHttpRequest(URI.create(endpoint).getScheme(), JsonNodes.asText(input.path("Method")), url,
                headers.entries(), payload.body() == null ? null : payload.body().toString());
    }

    /** The endpoint without its user info, query and fragment, which may carry a password or an API key. */
    static String loggableUri(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost();
        String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        return uri.getScheme() + "://" + host + port + path;
    }

    /**
     * Resolves the endpoint's host once and returns the address to connect to, so a name that answers differently
     * on a second lookup cannot lead the request elsewhere. Floci sends this request itself, so a link-local or
     * instance-metadata address is refused; loopback and private addresses stay reachable for a local service.
     */
    private InetAddress httpTaskTarget(URI uri, long deadlineNanos, long timeoutMillis) {
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new FailStateException("States.TaskFailed", "The ApiEndpoint must name a host");
        }
        // The system resolver can ignore interruption, so the lookup runs on its own worker and the task waits for it
        // only as long as its TimeoutSeconds allows.
        Future<InetAddress[]> lookup;
        try {
            lookup = hostLookups.submit(() -> hostResolver.resolve(host));
        } catch (RejectedExecutionException e) {
            throw new FailStateException("States.TaskFailed", "Too many ApiEndpoint host lookups are pending");
        }
        InetAddress[] addresses;
        try {
            addresses = lookup.get(Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoTime.getAsLong())),
                    TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            lookup.cancel(true);
            throw new FailStateException("States.Http.Socket", "The timeout period of " + timeoutMillis
                    + "ms has been exceeded while resolving the ApiEndpoint host");
        } catch (InterruptedException e) {
            lookup.cancel(true);
            Thread.currentThread().interrupt();
            throw new FailStateException("States.TaskFailed", "The ApiEndpoint host lookup was interrupted");
        } catch (ExecutionException e) {
            throw new FailStateException("States.TaskFailed", e.getCause().getMessage());
        }
        try {
            return SsrfProtection.rejectMetadataAddresses(addresses, host)[0];
        } catch (IOException e) {
            throw new FailStateException("States.TaskFailed",
                    "The ApiEndpoint host resolves to a link-local or metadata address: " + host);
        }
    }

    private HttpResponse<Buffer> sendHttpRequest(HttpRequest<Buffer> request, HttpRequestPayload payload) throws NoStackTraceTimeoutException {
        if (payload.body() != null) {
            return request.sendBufferAndAwait(payload.body());
        }
        return request.sendAndAwait();
    }

    private void validateHttpStatus(HttpResponse<Buffer> response) {
        int statusCode = response.statusCode();
        if (statusCode < 200 || statusCode >= 300) {
            throw new FailStateException("States.Http.StatusCode." + statusCode, response.bodyAsString());
        }
    }

    private void validateHttpResponse(HttpResponse<Buffer> response) {
        // TODO: Add HTTP Task coverage for unsupported binary/media response content types.
        String contentType = response.getHeader("Content-Type");
        if (contentType == null) {
            return;
        }

        String normalized = contentType.toLowerCase(Locale.ROOT);
        if (normalized.contains("application/octet-stream")
                || normalized.startsWith("image/")
                || normalized.startsWith("video/")
                || normalized.startsWith("audio/")) {
            throw new FailStateException("States.Runtime",
                    "HTTP task response contains unsupported content type: " + contentType);
        }

        try {
            response.bodyAsString();
        } catch (Exception e) {
            throw new FailStateException("States.Runtime", "HTTP task response cannot be read as a string");
        }
    }

    // Built field by field: binding a record through Jackson needs reflection metadata, and the native
    // image has none for a private record, so valueToTree returned {} there.
    private JsonNode httpResultJson(HttpResponse<Buffer> response) {
        ObjectNode result = objectMapper.createObjectNode();
        result.put("StatusCode", response.statusCode());
        result.put("StatusText", response.statusMessage());
        result.set("Headers", objectMapper.valueToTree(httpResponseHeaders(response)));
        result.set("ResponseBody", httpResponseBody(response));
        return result;
    }

    private Map<String, List<String>> httpResponseHeaders(HttpResponse<Buffer> response) {
        return response.headers().names().stream()
                .collect(Collectors.toMap(
                        name -> name,
                        name -> List.copyOf(response.headers().getAll(name)),
                        (first, ignored) -> first,
                        LinkedHashMap::new));
    }

    private JsonNode httpResponseBody(HttpResponse<Buffer> response) {
        String body = response.bodyAsString();
        if (body == null || body.isBlank()) {
            return NullNode.getInstance();
        }
        if (!isJsonResponse(response)) {
            return objectMapper.getNodeFactory().textNode(body);
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception ignored) {
            return objectMapper.getNodeFactory().textNode(body);
        }
    }

    private boolean isJsonResponse(HttpResponse<Buffer> response) {
        String contentType = response.getHeader("Content-Type");
        return contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/json");
    }

    private MultiMap requestHeaders(JsonNode headers, String defaultContentType) {
        MultiMap requestHeaders = MultiMap.caseInsensitiveMultiMap();
        if (headers.isObject()) {
            headers.properties().iterator().forEachRemaining(entry -> addHeaderValues(requestHeaders, entry.getKey(), entry.getValue()));
        }
        if (defaultContentType != null && headerValue(headers, "Content-Type") == null) {
            requestHeaders.add("Content-Type", defaultContentType);
        }
        return requestHeaders;
    }

    private void addHeaderValues(MultiMap headers, String name, JsonNode value) {
        if (value.isArray()) {
            value.forEach(headerValue -> headers.add(name, JsonNodes.asText(headerValue)));
        } else if (!value.isNull()) {
            headers.add(name, JsonNodes.asText(value));
        }
    }

    private HttpRequestPayload requestPayload(JsonNode requestBody, String requestBodyEncoding, JsonNode options) {
        if ("URL_ENCODED".equalsIgnoreCase(requestBodyEncoding)) {
            try {
                return new HttpRequestPayload(Buffer.buffer(HttpTaskFormEncoder.encode(requestBody, options)),
                        "application/x-www-form-urlencoded");
            } catch (IllegalArgumentException e) {
                throw new FailStateException("States.TaskFailed", e.getMessage());
            }
        } else if ("NONE".equalsIgnoreCase(requestBodyEncoding)) {
            try {
                if (requestBody.isMissingNode() || requestBody.isNull()) {
                    return new HttpRequestPayload(null, null);
                }

                return new HttpRequestPayload(
                    Buffer.buffer(objectMapper.writeValueAsString(requestBody)),
                    "application/json");
            } catch (Exception e) {
                throw new FailStateException("States.TaskFailed",
                    "Failed to serialize HTTP request body to JSON: " + e.getMessage());
            }
        } else {
            throw new FailStateException("States.TaskFailed",
                "Unsupported body transformer: " + requestBodyEncoding);
        }
    }

    private record HttpRequestPayload(Buffer body, String contentType) {
    }

    private void validateHttpMethod(String method) {
        if (method == null || method.isBlank()) {
            throw new FailStateException("States.Runtime", "Method is required for HTTP task");
        }

        // TODO Uppercase methods to avoid user errros?
        if (!HTTP_ALLOWED_METHODS.contains(method)) {
            throw new FailStateException("States.Runtime", "Unsupported HTTP method for HTTP task: " + method);
        }
    }

    private String connectionArn(JsonNode input) {
        String connectionArn = JsonNodes.asText(input.path("InvocationConfig").path("ConnectionArn"), null);
        if (connectionArn == null || connectionArn.isBlank()) {
            connectionArn = JsonNodes.asText(input.path("Authentication").path("ConnectionArn"), null);
        }
        if (connectionArn == null || connectionArn.isBlank()) {
            throw new FailStateException("States.Runtime",
                    "ConnectionArn is required for HTTP task Authentication or InvocationConfig");
        }
        return connectionArn;
    }

    private ConnectionHttpParameters connectionHttpParameters(String connectionArn, String region) {
        try {
            return eventBridgeInvoker.connectionHttpParameters(connectionArn, region);
        } catch (AwsException e) {
            String error = "ResourceNotFoundException".equals(e.getErrorCode())
                    ? "Events.ConnectionResource.ResourceNotFound"
                    : "Events.ConnectionResource.InternalError";
            throw new FailStateException(error, e.getMessage());
        }
    }

    // A string body cannot take the connection's body parameters; AWS fails the task rather than drop them
    private JsonNode mergeConnectionBody(JsonNode requestBody, Map<String, String> bodyParameters) {
        if (bodyParameters.isEmpty()) {
            return requestBody;
        }
        ObjectNode merged;
        if (requestBody.isMissingNode() || requestBody.isNull()) {
            merged = objectMapper.createObjectNode();
        } else if (requestBody instanceof ObjectNode objectBody) {
            merged = objectBody.deepCopy();
        } else {
            throw new FailStateException("States.Runtime",
                    "The RequestBody cannot be merged with the connection's body parameters: it is not a JSON object");
        }
        bodyParameters.forEach(merged::put);
        return merged;
    }

    /**
     * Stepfunction should reject certain headers as per <a href="https://docs.aws.amazon.com/step-functions/latest/dg/call-https-apis.html#connect-http-task-fields">docs</a>
     */
    private void validateHttpHeaders(JsonNode headers) {
        if (headers.isMissingNode() || headers.isNull()) {
            return;
        }
        if (!headers.isObject()) {
            throw new FailStateException("States.Runtime", "Headers must be a JSON object for HTTP task");
        }

        Iterator<String> names = headers.propertyNames().iterator();
        while (names.hasNext()) {
            String name = names.next();
            String normalized = name.toLowerCase(Locale.ROOT);
            if (HTTP_FORBIDDEN_HEADERS.contains(normalized)
                    || normalized.startsWith("x-forwarded-")
                    || normalized.startsWith("x-amz-")
                    || normalized.startsWith("x-amzn-")) {
                throw new FailStateException("States.Runtime",
                        "Header is not allowed in HTTP task definition: " + name);
            }
        }
    }

    /**
     * The task's query parameters with the connection's merged over them. Query names are
     * case-sensitive, so a connection parameter replaces only a task parameter of the same name.
     */
    private MultiMap queryParameters(JsonNode queryParameters, Map<String, String> connectionParameters) {
        MultiMap params = MultiMap.caseInsensitiveMultiMap();
        if (!queryParameters.isMissingNode() && !queryParameters.isNull()) {
            if (!queryParameters.isObject()) {
                throw new FailStateException("States.Runtime", "QueryParameters must be a JSON object for HTTP task");
            }
            queryParameters.properties().stream()
                    .filter(entry -> !connectionParameters.containsKey(entry.getKey()))
                    .forEach(entry -> addQueryParameterValues(params, entry.getKey(), entry.getValue()));
        }
        connectionParameters.forEach(params::add);
        return params;
    }

    private void addQueryParameterValues(MultiMap params, String name, JsonNode value) {
        if (value.isArray()) {
            value.forEach(queryValue -> {
                if (!queryValue.isNull()) {
                    params.add(name, JsonNodes.asText(queryValue));
                }
            });
        } else if (!value.isNull()) {
            params.add(name, JsonNodes.asText(value));
        }
    }

    private String headerValue(JsonNode headers, String name) {
        if (!headers.isObject()) {
            return null;
        }

        Iterator<Map.Entry<String, JsonNode>> fields = headers.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue().isArray() && !entry.getValue().isEmpty()
                    ? JsonNodes.asText(entry.getValue().get(0))
                    : JsonNodes.asText(entry.getValue());
            }
        }
        return null;
    }


    /**
     * Evaluate a JSONPath-mode intrinsic function (States.*).
     * Supports: States.StringToJson, States.JsonToString, States.Format,
     *           States.Array, States.ArrayLength, States.ArrayContains, States.MathAdd, States.UUID,
     *           States.JsonMerge, States.Base64Encode, States.Base64Decode, States.StringSplit,
     *           States.ArrayGetItem, States.Hash, States.ArrayPartition, States.ArrayRange,
     *           States.ArrayUnique, States.MathRandom.
     * Throws FailStateException("States.Runtime") for unrecognized functions.
     *
     * <p>An argument that matches nothing fails the execution, and the cause names the whole
     * expression. Only this outermost call knows it, so a nested intrinsic evaluated as an
     * argument runs through {@link #applyIntrinsic} and lets the miss travel up to here.
     */
    private JsonNode evaluateIntrinsic(String expr, JsonNode root, JsonNode context) {
        try {
            return applyIntrinsic(expr, root, context);
        } catch (MissingIntrinsicArgumentException e) {
            throw new FailStateException("States.Runtime",
                    "The function '" + expr + "' had the following error: The JsonPath argument "
                            + "for the field '" + e.path + "' could not be found in the input '"
                            + e.input + "'");
        }
    }

    private JsonNode applyIntrinsic(String expr, JsonNode root, JsonNode context) {
        int parenOpen = expr.indexOf('(');
        int parenClose = expr.lastIndexOf(')');
        if (parenOpen < 0 || parenClose < 0) {
            throw new FailStateException("States.Runtime", "Malformed intrinsic function: " + expr);
        }
        String fnName = NestedExecutionInput.intrinsicFunctionName(expr);
        String argsStr = expr.substring(parenOpen + 1, parenClose).trim();

        return switch (fnName) {
            case "States.StringToJson" -> {
                JsonNode arg = resolveIntrinsicArg(argsStr, root, context);
                try {
                    yield objectMapper.readTree(JsonNodes.asText(arg));
                } catch (Exception e) {
                    throw new FailStateException("States.Runtime",
                            "States.StringToJson could not parse: " + JsonNodes.asText(arg));
                }
            }
            case "States.JsonToString" -> {
                JsonNode arg = resolveIntrinsicArg(argsStr, root, context);
                try {
                    yield objectMapper.getNodeFactory().textNode(objectMapper.writeValueAsString(arg));
                } catch (Exception e) {
                    throw new FailStateException("States.Runtime", "States.JsonToString failed: " + e.getMessage());
                }
            }
            case "States.Format" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.isEmpty()) {
                    throw new FailStateException("States.Runtime", "States.Format requires at least one argument");
                }
                // The template position is itself an argument, not a raw literal, on real AWS: a
                // reference path written there is resolved the same way every other argument is,
                // and a path that matches nothing fails the state instead of formatting as the
                // path string itself.
                String templateExpression = parts.get(0).trim();
                boolean literalTemplate = templateExpression.startsWith("'") && templateExpression.endsWith("'");
                JsonNode templateArg = resolveIntrinsicArg(templateExpression, root, context);
                String template = literalTemplate
                        ? templateExpression.substring(1, templateExpression.length() - 1)
                        : templateArg.isString() ? JsonNodes.asText(templateArg) : templateArg.toString();
                StringBuilder sb = new StringBuilder();
                int argIdx = 1;
                for (int i = 0; i < template.length(); i++) {
                    if (literalTemplate && template.charAt(i) == '\\' && i + 1 < template.length()
                            && isIntrinsicEscapedCharacter(template.charAt(i + 1))) {
                        sb.append(template.charAt(++i));
                    } else if (i + 1 < template.length() && template.charAt(i) == '{'
                            && template.charAt(i + 1) == '}') {
                        if (argIdx >= parts.size()) {
                            throw new FailStateException("States.Runtime", "States.Format: not enough arguments");
                        }
                        JsonNode argVal = resolveIntrinsicArg(parts.get(argIdx++).trim(), root, context);
                        sb.append(argVal.isString() ? JsonNodes.asText(argVal) : argVal.toString());
                        i++; // skip '}'
                    } else {
                        sb.append(template.charAt(i));
                    }
                }
                yield objectMapper.getNodeFactory().textNode(sb.toString());
            }
            case "States.Array" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                ArrayNode arr = objectMapper.createArrayNode();
                for (String part : parts) {
                    arr.add(resolveIntrinsicArg(part.trim(), root, context));
                }
                yield arr;
            }
            case "States.ArrayLength" -> {
                JsonNode arg = resolveIntrinsicArg(argsStr, root, context);
                if (!arg.isArray()) {
                    throw new FailStateException("States.Runtime", "States.ArrayLength requires an array");
                }
                yield objectMapper.getNodeFactory().numberNode(arg.size());
            }
            case "States.MathAdd" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 2) {
                    throw new FailStateException("States.Runtime", "States.MathAdd requires exactly 2 arguments");
                }
                // Resolve both arguments first, so a missing path is reported before a wrong type.
                JsonNode first = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                JsonNode second = resolveIntrinsicArg(parts.get(1).trim(), root, context);
                // AWS fails a string, boolean, array or null argument with States.Runtime, which a
                // States.ALL retrier or catcher does not take, not with States.IntrinsicFailure.
                if (!first.isNumber() || !second.isNumber()) {
                    throw new FailStateException("States.Runtime", "Invalid arguments in States.MathAdd");
                }
                // AWS rounds a non-integer argument to the nearest integer rather than truncating it.
                long a = intrinsicInteger(first, "States.MathAdd", "first argument");
                long b = intrinsicInteger(second, "States.MathAdd", "second argument");
                yield objectMapper.getNodeFactory().numberNode(a + b);
            }
            case "States.ArrayContains" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 2) {
                    throw new FailStateException("States.Runtime",
                            "States.ArrayContains requires exactly 2 arguments");
                }
                JsonNode array = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                JsonNode value = resolveIntrinsicArg(parts.get(1).trim(), root, context);
                if (!array.isArray()) {
                    // AWS throws rather than silently returning false, matching States.ArrayLength.
                    throw new FailStateException("States.Runtime",
                            "States.ArrayContains: first argument must be an array");
                }
                // Numbers compare by value, as in States.ArrayUnique: a literal 5 is a LongNode
                // while a 5 read from the input is an IntNode.
                boolean contains = false;
                for (JsonNode element : array) {
                    if (intrinsicNodesEqual(element, value)) {
                        contains = true;
                        break;
                    }
                }
                yield objectMapper.getNodeFactory().booleanNode(contains);
            }
            case "States.UUID" -> {
                yield objectMapper.getNodeFactory().textNode(UUID.randomUUID().toString());
            }
            case "States.JsonMerge" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 3 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.JsonMerge requires exactly 3 arguments");
                }
                JsonNode a = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                JsonNode b = resolveIntrinsicArg(parts.get(1).trim(), root, context);
                JsonNode deepArg = resolveIntrinsicArg(parts.get(2).trim(), root, context);
                if (!deepArg.isBoolean()) {
                    // AWS rejects a non-boolean third argument rather than coercing it to false.
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.JsonMerge third argument must be a boolean");
                }
                boolean deep = JsonNodes.asBoolean(deepArg, false);
                // Validate argument types before rejecting the deep-merge flag, matching AWS error
                // ordering: two non-objects passed with true yield "requires two JSON objects", not
                // "shallow merge only".
                if (!a.isObject() || !b.isObject()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.JsonMerge requires two JSON objects");
                }
                if (deep) {
                    // AWS Step Functions only supports the shallow merge (third argument false).
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.JsonMerge supports only shallow merge (third argument must be false)");
                }
                // Shallow merge: second object's top-level fields override the first's.
                ObjectNode merged = objectMapper.createObjectNode();
                a.properties().iterator().forEachRemaining(e -> merged.set(e.getKey(), e.getValue()));
                b.properties().iterator().forEachRemaining(e -> merged.set(e.getKey(), e.getValue()));
                yield merged;
            }
            case "States.Base64Encode" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 1 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Base64Encode requires exactly 1 argument");
                }
                JsonNode dataArg = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                if (!dataArg.isString()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Base64Encode requires a string argument");
                }
                String data = JsonNodes.asText(dataArg);
                if (data.codePointCount(0, data.length()) > INTRINSIC_MAX_INPUT_LENGTH) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Base64Encode input exceeds " + INTRINSIC_MAX_INPUT_LENGTH + " characters");
                }
                // Basic (RFC 4648) encoder: AWS documents "MIME" but its real output is unwrapped;
                // Java's MIME encoder would insert CRLF line breaks every 76 characters.
                yield objectMapper.getNodeFactory().textNode(
                        Base64.getEncoder().encodeToString(data.getBytes(StandardCharsets.UTF_8)));
            }
            case "States.Base64Decode" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 1 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Base64Decode requires exactly 1 argument");
                }
                JsonNode encodedArg = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                if (!encodedArg.isString()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Base64Decode requires a string argument");
                }
                String encoded = JsonNodes.asText(encodedArg);
                if (encoded.codePointCount(0, encoded.length()) > INTRINSIC_MAX_INPUT_LENGTH) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Base64Decode input exceeds " + INTRINSIC_MAX_INPUT_LENGTH + " characters");
                }
                byte[] decoded;
                try {
                    // Basic decoder, deliberately not MIME: the MIME decoder silently ignores
                    // non-alphabet characters, which would turn invalid input into garbage output
                    // instead of the required States.IntrinsicFailure.
                    decoded = Base64.getDecoder().decode(encoded);
                } catch (IllegalArgumentException e) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Base64Decode input is not valid base64");
                }
                // Bytes that are not valid UTF-8 become U+FFFD replacement characters.
                yield objectMapper.getNodeFactory().textNode(new String(decoded, StandardCharsets.UTF_8));
            }
            case "States.StringSplit" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 2 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.StringSplit requires exactly 2 arguments");
                }
                JsonNode valueArg = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                JsonNode delimitersArg = resolveIntrinsicArg(parts.get(1).trim(), root, context);
                if (!valueArg.isString() || !delimitersArg.isString()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.StringSplit requires two string arguments");
                }
                String delimiters = JsonNodes.asText(delimitersArg);
                if (delimiters.isEmpty()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.StringSplit delimiter must not be empty");
                }
                // The second argument is a set of splitting characters. Membership is tested by
                // Unicode code point so a supplementary delimiter (e.g. an emoji) never matches the
                // lone surrogate halves of a different supplementary character in the input.
                Set<Integer> delimiterCodePoints = delimiters.codePoints().boxed().collect(Collectors.toSet());
                String value = JsonNodes.asText(valueArg);
                ArrayNode result = objectMapper.createArrayNode();
                StringBuilder current = new StringBuilder();
                for (int i = 0; i < value.length(); ) {
                    int codePoint = value.codePointAt(i);
                    if (delimiterCodePoints.contains(codePoint)) {
                        if (!current.isEmpty()) {
                            // Empty segments (consecutive/leading/trailing delimiters) are omitted.
                            result.add(objectMapper.getNodeFactory().textNode(current.toString()));
                            current.setLength(0);
                        }
                    } else {
                        current.appendCodePoint(codePoint);
                    }
                    i += Character.charCount(codePoint);
                }
                if (!current.isEmpty()) {
                    result.add(objectMapper.getNodeFactory().textNode(current.toString()));
                }
                yield result;
            }
            case "States.ArrayGetItem" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 2 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayGetItem requires exactly 2 arguments");
                }
                JsonNode array = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                JsonNode indexNode = resolveIntrinsicArg(parts.get(1).trim(), root, context);
                if (!array.isArray()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayGetItem first argument must be an array");
                }
                // isIntegralNumber rejects non-numbers and floating point; canConvertToInt rejects
                // integral values outside int range (a path-supplied BigInteger whose asInt() would
                // otherwise silently wrap and return the wrong element).
                if (!indexNode.isIntegralNumber() || !JsonNodes.canConvertToInt(indexNode)) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayGetItem index must be a non-negative integer");
                }
                int index = JsonNodes.asInt(indexNode, 0);
                if (index < 0 || index >= array.size()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayGetItem index " + index + " is out of bounds for length " + array.size());
                }
                yield array.get(index);
            }
            case "States.Hash" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 2 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Hash requires exactly 2 arguments");
                }
                JsonNode dataArg = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                if (!dataArg.isString()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Hash first argument must be a string");
                }
                JsonNode algorithmArg = resolveIntrinsicArg(parts.get(1).trim(), root, context);
                if (!algorithmArg.isString()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Hash second argument must be a string");
                }
                String data = JsonNodes.asText(dataArg);
                if (data.codePointCount(0, data.length()) > INTRINSIC_MAX_INPUT_LENGTH) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Hash input exceeds " + INTRINSIC_MAX_INPUT_LENGTH + " characters");
                }
                String algorithm = JsonNodes.asText(algorithmArg);
                // Explicit allow-list checked before getInstance: never a silent default, and the
                // caller's string is never passed to MessageDigest for an algorithm AWS rejects.
                if (!HASH_ALGORITHMS.contains(algorithm)) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Hash algorithm '" + algorithm
                                    + "' must be one of MD5, SHA-1, SHA-256, SHA-384, SHA-512");
                }
                try {
                    MessageDigest digest = MessageDigest.getInstance(algorithm);
                    // HexFormat: lowercase, fixed-width (preserves leading zeros, unlike BigInteger).
                    yield objectMapper.getNodeFactory().textNode(
                            HexFormat.of().formatHex(digest.digest(data.getBytes(StandardCharsets.UTF_8))));
                } catch (NoSuchAlgorithmException e) {
                    // Unreachable after the allow-list check; defensive so a JDK regression could
                    // never escape as an uncatchable States.Runtime.
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.Hash algorithm '" + algorithm + "' is not available");
                }
            }
            case "States.ArrayPartition" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 2 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayPartition requires exactly 2 arguments");
                }
                JsonNode array = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                if (!array.isArray()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayPartition first argument must be an array");
                }
                // AWS rounds a non-integer chunk size to the nearest integer, then requires it to
                // be positive.
                long chunkSize = intrinsicInteger(
                        resolveIntrinsicArg(parts.get(1).trim(), root, context),
                        "States.ArrayPartition", "chunk size");
                if (chunkSize <= 0) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayPartition chunk size must be a positive integer");
                }
                ArrayNode chunks = objectMapper.createArrayNode();
                int size = (int) Math.min(chunkSize, Math.max(array.size(), 1));
                for (int i = 0; i < array.size(); i += size) {
                    ArrayNode chunk = chunks.addArray();
                    for (int j = i; j < Math.min(i + size, array.size()); j++) {
                        chunk.add(array.get(j));
                    }
                }
                yield chunks;
            }
            case "States.ArrayRange" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 3 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayRange requires exactly 3 arguments");
                }
                // AWS rounds non-integer arguments to the nearest integer; the step must be
                // non-zero, and the end is included when the step lands on it exactly.
                long start = intrinsicInteger(
                        resolveIntrinsicArg(parts.get(0).trim(), root, context), "States.ArrayRange", "start");
                long end = intrinsicInteger(
                        resolveIntrinsicArg(parts.get(1).trim(), root, context), "States.ArrayRange", "end");
                long step = intrinsicInteger(
                        resolveIntrinsicArg(parts.get(2).trim(), root, context), "States.ArrayRange", "step");
                if (step == 0) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayRange step must be a non-zero integer");
                }
                ArrayNode range = objectMapper.createArrayNode();
                if ((step > 0 && start > end) || (step < 0 && start < end)) {
                    // A step pointing away from the end yields nothing.
                    yield range;
                }
                // Counted in BigInteger, then iterated a fixed number of times, so a step near
                // Long.MAX_VALUE can neither overflow the count nor wrap a `v <= end` walk forever.
                BigInteger elements = BigInteger.valueOf(end)
                        .subtract(BigInteger.valueOf(start))
                        .divide(BigInteger.valueOf(step))
                        .add(BigInteger.ONE);
                if (elements.compareTo(BigInteger.valueOf(ARRAY_RANGE_MAX_ELEMENTS)) > 0) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayRange result cannot contain more than " + ARRAY_RANGE_MAX_ELEMENTS
                                    + " elements, size: " + elements);
                }
                long value = start;
                for (int i = 0, n = elements.intValue(); i < n; i++) {
                    // Values that fit in an int are added as IntNode, the node Jackson parses
                    // such a number from JSON into, so the result compares equal to parsed input.
                    if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                        range.add((int) value);
                    } else {
                        range.add(value);
                    }
                    value += step;
                }
                yield range;
            }
            case "States.ArrayUnique" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() != 1 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayUnique requires exactly 1 argument");
                }
                JsonNode array = resolveIntrinsicArg(parts.get(0).trim(), root, context);
                if (!array.isArray()) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.ArrayUnique requires an array");
                }
                // First occurrence wins and input order is kept. Equality is structural, with
                // numbers compared by value so a literal 1 (a LongNode) and a path-resolved 1 (an
                // IntNode) count as the same element.
                ArrayNode unique = objectMapper.createArrayNode();
                for (JsonNode element : array) {
                    boolean seen = false;
                    for (JsonNode kept : unique) {
                        if (intrinsicNodesEqual(kept, element)) {
                            seen = true;
                            break;
                        }
                    }
                    if (!seen) {
                        unique.add(element);
                    }
                }
                yield unique;
            }
            case "States.MathRandom" -> {
                List<String> parts = splitIntrinsicArgs(argsStr);
                if (parts.size() < 2 || parts.size() > 3 || argsStr.stripTrailing().endsWith(",")) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.MathRandom requires 2 or 3 arguments");
                }
                // AWS rounds non-integer bounds to the nearest integer and draws an integer from
                // the half-open range [start, end): the start is inclusive, the end exclusive, so
                // the range must be non-empty. An optional integer seed makes the draw
                // reproducible: AWS draws from java.util.Random, so the same seed yields the same
                // number here.
                long start = intrinsicInteger(
                        resolveIntrinsicArg(parts.get(0).trim(), root, context), "States.MathRandom", "start");
                long end = intrinsicInteger(
                        resolveIntrinsicArg(parts.get(1).trim(), root, context), "States.MathRandom", "end");
                if (start >= end) {
                    throw new FailStateException("States.IntrinsicFailure",
                            "States.MathRandom start must be less than end");
                }
                long drawn;
                if (parts.size() == 3) {
                    long seed = intrinsicInteger(
                            resolveIntrinsicArg(parts.get(2).trim(), root, context), "States.MathRandom", "seed");
                    drawn = new Random(seed).nextLong(start, end);
                } else {
                    drawn = ThreadLocalRandom.current().nextLong(start, end);
                }
                yield objectMapper.getNodeFactory().numberNode(drawn);
            }
            default -> throw new FailStateException("States.Runtime",
                    "Unsupported intrinsic function: " + fnName);
        };
    }

    /**
     * Coerces a numeric intrinsic argument to an integer the way AWS does for
     * {@code States.ArrayPartition}, {@code States.ArrayRange} and {@code States.MathRandom}: an
     * integral value is taken as is and a fractional one is rounded to the nearest integer. A
     * non-number, or an integer outside the long range, is a {@code States.IntrinsicFailure}.
     */
    private static long intrinsicInteger(JsonNode node, String fnName, String argName) {
        if (!node.isNumber()) {
            throw new FailStateException("States.IntrinsicFailure",
                    fnName + " " + argName + " must be a number");
        }
        if (node.isIntegralNumber()) {
            if (!JsonNodes.canConvertToLong(node)) {
                throw new FailStateException("States.IntrinsicFailure",
                        fnName + " " + argName + " is out of range");
            }
            return JsonNodes.asLong(node, 0L);
        }
        double value = JsonNodes.doubleValue(node);
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new FailStateException("States.IntrinsicFailure",
                    fnName + " " + argName + " must be a finite number");
        }
        return Math.round(value);
    }

    /**
     * Structural equality for intrinsic array elements. Jackson's own {@code equals} tells an
     * {@code IntNode} from a {@code LongNode} holding the same value, and a number literal in an
     * intrinsic expression is parsed as a long while a number read from the state input is parsed
     * as an int, so numbers are compared by value here, recursively through arrays and objects.
     */
    private static boolean intrinsicNodesEqual(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue()) == 0;
        }
        if (a.isArray() && b.isArray()) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (!intrinsicNodesEqual(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a.isObject() && b.isObject()) {
            if (a.size() != b.size()) {
                return false;
            }
            Iterator<Map.Entry<String, JsonNode>> fields = a.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                JsonNode other = b.get(field.getKey());
                if (other == null || !intrinsicNodesEqual(field.getValue(), other)) {
                    return false;
                }
            }
            return true;
        }
        return a.equals(b);
    }

    /**
     * Resolve a single intrinsic argument: a $.path reference, a nested {@code States.*} call, a
     * quoted string literal, or a numeric literal.
     */
    private JsonNode resolveIntrinsicArg(String arg, JsonNode root, JsonNode context) {
        arg = arg.trim();
        // A $$.-prefixed argument references the Context Object; resolve it against context
        // (as a $. path) so intrinsics can read e.g. $$.Map.Item.Value.x or $$.Execution.Id.
        // When context is null these fall through to the bare-path branch and a $$. arg formats
        // as the literal string "null". This is Floci-internal transitional behavior, not AWS
        // semantics: on real AWS the Context Object always exists. Every payload-template call
        // site already threads context; this fallback (and the noContext_* test pinning it) only
        // exists until context is also threaded into the remaining resolvePath callers.
        if (context != null && arg.startsWith("$$.")) {
            return resolveIntrinsicReference("$." + arg.substring(3), context, null, root);
        }
        if (context != null && "$$".equals(arg)) {
            return context;
        }
        if (ChoiceOperators.variableReferenceMatcher(arg).matches()
                || arg.startsWith("$.") || arg.startsWith("$[") || "$".equals(arg)) {
            return resolveIntrinsicReference(arg, root, context, root);
        }
        if (arg.startsWith("States.")) {
            return applyIntrinsic(arg, root, context);
        }
        if (arg.startsWith("'") && arg.endsWith("'")) {
            return objectMapper.getNodeFactory().textNode(
                    unescapeIntrinsicLiteral(arg.substring(1, arg.length() - 1), '\''));
        }
        if (arg.startsWith("\"") && arg.endsWith("\"")) {
            return objectMapper.getNodeFactory().textNode(
                    unescapeIntrinsicLiteral(arg.substring(1, arg.length() - 1), '"'));
        }
        if ("true".equals(arg) || "false".equals(arg)) {
            return objectMapper.getNodeFactory().booleanNode(Boolean.parseBoolean(arg));
        }
        if ("null".equals(arg)) {
            return objectMapper.getNodeFactory().nullNode();
        }
        try {
            return objectMapper.getNodeFactory().numberNode(Long.parseLong(arg));
        } catch (NumberFormatException e1) {
            try {
                return objectMapper.getNodeFactory().numberNode(Double.parseDouble(arg));
            } catch (NumberFormatException e2) {
                // fall through: treat as a bare path
                return resolvePath(arg, root, context);
            }
        }
    }

    private static String unescapeIntrinsicLiteral(String literal, char quote) {
        StringBuilder value = new StringBuilder(literal.length());
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            if (c == '\\' && i + 1 < literal.length()
                    && ((quote == '\'' && isIntrinsicEscapedCharacter(literal.charAt(i + 1)))
                    || (quote == '"' && (literal.charAt(i + 1) == '"' || literal.charAt(i + 1) == '\\')))) {
                value.append(literal.charAt(++i));
            } else {
                value.append(c);
            }
        }
        return value.toString();
    }

    private static boolean isIntrinsicEscapedCharacter(char c) {
        return c == '\'' || c == '{' || c == '}' || c == '\\';
    }

    /**
     * Resolves a {@code $.} or {@code $$.} reference used as an intrinsic argument. A reference
     * that matches nothing fails the execution, as on real AWS, instead of formatting as null.
     * {@code searchRoot} is what the path is resolved against and {@code input} is what the cause
     * names, which for a {@code $$.} argument is still the state input rather than the Context
     * Object it searched.
     *
     * <p>An index past the end of an array is a miss here, unlike a plain {@code "field.$"}
     * reference, which AWS resolves to null. The two forms really do differ.
     */
    private JsonNode resolveIntrinsicReference(String path, JsonNode searchRoot, JsonNode context,
                                               JsonNode input) {
        JsonNode value = resolvePathNode(path, searchRoot, context);
        if (value.isMissingNode()) {
            throw new MissingIntrinsicArgumentException(path, input);
        }
        return value;
    }

    /**
     * An intrinsic argument that matched nothing. It carries the miss out to the outermost
     * {@link #evaluateIntrinsic} call, the only one that knows the expression the cause names.
     */
    private static class MissingIntrinsicArgumentException extends RuntimeException {
        final String path;
        final JsonNode input;

        MissingIntrinsicArgumentException(String path, JsonNode input) {
            super(path);
            this.path = path;
            this.input = input;
        }
    }

    /**
     * Split a comma-separated intrinsic args string, respecting nested parentheses and quoted strings.
     */
    private List<String> splitIntrinsicArgs(String argsStr) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        int start = 0;
        for (int i = 0; i < argsStr.length(); i++) {
            char c = argsStr.charAt(i);
            if (c == '\\' && (inSingleQuote || inDoubleQuote) && i + 1 < argsStr.length()) {
                i++;
            } else if (c == '\'' && !inDoubleQuote) {
                inSingleQuote = !inSingleQuote;
            } else if (c == '"' && !inSingleQuote) {
                inDoubleQuote = !inDoubleQuote;
            } else if (!inSingleQuote && !inDoubleQuote) {
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                } else if (c == ',' && depth == 0) {
                    result.add(argsStr.substring(start, i).trim());
                    start = i + 1;
                }
            }
        }
        if (start < argsStr.length()) {
            result.add(argsStr.substring(start).trim());
        }
        return result;
    }

    // ──────────────────────────── History helpers ────────────────────────────

    /**
     * Counts one event towards the limit AWS puts on an execution's history, leaving the last slot
     * free: it belongs to the event that ends the execution. The count is taken before it is
     * judged, so however many branches and Map iterations are producing events at once, exactly one
     * of them takes event 24,999 and every other one finds the limit reached.
     *
     * <p>Reaching it raises {@code States.Runtime} at the state that produced the event, and that
     * ends the whole execution: {@link #catchMatches} refuses {@code States.Runtime} before it
     * reads {@code ErrorEquals}, so a Retry and a Catch the state declares for it both stand down.
     */
    static void countTowardsHistoryEventLimit(AtomicLong producedEventCount) {
        if (producedEventCount.incrementAndGet() >= MAX_HISTORY_EVENTS) {
            throw new FailStateException("States.Runtime", HISTORY_EVENT_LIMIT_CAUSE, true);
        }
    }

    private record TaskEventProfile(String prefix, String resourceType, String resource) {}

    private TaskEventProfile taskEventProfile(String resource, boolean isActivity) {
        if (isActivity) {
            return new TaskEventProfile("Activity", null, resource);
        }
        if (resource.contains(":lambda:") && resource.contains(":function:")) {
            return new TaskEventProfile("LambdaFunction", null, resource);
        }
        // A well-formed integration id splits at its service: AWS reports states / startExecution.sync:2,
        // and a split at the last colon would report startExecution.sync / 2 for it.
        StatesIntegration integration = StatesIntegration.parse(resource).orElse(null);
        if (integration != null) {
            return new TaskEventProfile("Task",
                    (integration.sdk() ? "aws-sdk:" : "") + integration.service(),
                    integration.api() + integration.suffix());
        }
        String tail = StatesIntegration.tail(resource).orElse(null);
        if (tail != null) {
            int idx = tail.lastIndexOf(':');
            if (idx < 0) {
                return new TaskEventProfile("Task", tail, tail);
            }
            return new TaskEventProfile("Task", tail.substring(0, idx), tail.substring(idx + 1));
        }
        return new TaskEventProfile("Task", resource, resource);
    }

    private void addTaskScheduledEvent(HistoryChain chain, TaskEventProfile profile, JsonNode stateDef,
                                       JsonNode effectiveInput, StateMachine sm, JsonNode credentials) {
        LinkedHashMap<String, Object> details = new LinkedHashMap<>();
        if (profile.resourceType() != null) {
            details.put("resourceType", profile.resourceType());
        }
        details.put("resource", profile.resource());
        if ("Task".equals(profile.prefix())) {
            details.put("region", regionResolver.regionOf(sm.getStateMachineArn()));
            details.put("parameters", effectiveInput.toString());
        } else {
            details.put("input", effectiveInput.toString());
            details.put("inputDetails", Map.of("truncated", false));
        }
        if (stateDef.path("TimeoutSeconds").isNumber()) {
            details.put("timeoutInSeconds", JsonNodes.asLong(stateDef.path("TimeoutSeconds"), 0L));
        }
        if (stateDef.path("HeartbeatSeconds").isNumber()) {
            details.put("heartbeatInSeconds", JsonNodes.asLong(stateDef.path("HeartbeatSeconds"), 0L));
        }
        // ActivityScheduledEventDetails has no taskCredentials member.
        if (credentials != null && credentials.path("RoleArn").isString() && !"Activity".equals(profile.prefix())) {
            details.put("taskCredentials", Map.of("roleArn", JsonNodes.asText(credentials.path("RoleArn"))));
        }
        chain.publish(profile.prefix() + "Scheduled", details);
    }

    private void addTaskStartedEvent(HistoryChain chain, TaskEventProfile profile) {
        if ("Task".equals(profile.prefix())) {
            chain.publish(profile.prefix() + "Started",
                    Map.of("resourceType", profile.resourceType(), "resource", profile.resource()));
        } else {
            chain.publish(profile.prefix() + "Started", null);
        }
    }

    /**
     * Recorded for a {@code .sync} Task once the call that started its job has returned, carrying
     * that response as {@code output}. AWS also folds the SDK's {@code SdkHttpMetadata} and
     * {@code SdkResponseMetadata} into it; Floci records the response fields alone.
     */
    private void addTaskSubmittedEvent(HistoryChain chain, TaskEventProfile profile, JsonNode jobResponse) {
        LinkedHashMap<String, Object> details = new LinkedHashMap<>();
        details.put("resourceType", profile.resourceType());
        details.put("resource", profile.resource());
        details.put("output", jobResponse.toString());
        details.put("outputDetails", Map.of("truncated", false));
        chain.publish("TaskSubmitted", details);
    }

    private void addTaskSucceededEvent(HistoryChain chain, TaskEventProfile profile, JsonNode taskResult) {
        String output = taskResult.toString();
        if ("Task".equals(profile.prefix())) {
            chain.publish(profile.prefix() + "Succeeded",
                    Map.of("resourceType", profile.resourceType(), "resource", profile.resource(),
                           "output", output, "outputDetails", Map.of("truncated", false)));
        } else {
            chain.publish(profile.prefix() + "Succeeded",
                    Map.of("output", output, "outputDetails", Map.of("truncated", false)));
        }
    }

    /** {@code outcome} ends the event's name: {@code Failed}, or {@code ScheduleFailed} for a task no worker got. */
    private void addTaskFailedEvent(HistoryChain chain, TaskEventProfile profile, String outcome, String error,
                                    String cause) {
        LinkedHashMap<String, Object> details = new LinkedHashMap<>();
        if ("Task".equals(profile.prefix())) {
            details.put("resourceType", profile.resourceType());
            details.put("resource", profile.resource());
        }
        if (error != null) {
            details.put("error", error);
        }
        if (cause != null) {
            details.put("cause", cause);
        }
        chain.publish(profile.prefix() + outcome, details);
    }

    /**
     * The event a Task leaves when one of its clocks runs out. It names {@code States.Timeout} for
     * both {@code TimeoutSeconds} and {@code HeartbeatSeconds}, and carries no cause.
     */
    private void addTaskTimedOutEvent(HistoryChain chain, TaskEventProfile profile) {
        LinkedHashMap<String, Object> details = new LinkedHashMap<>();
        if ("Task".equals(profile.prefix())) {
            details.put("resourceType", profile.resourceType());
            details.put("resource", profile.resource());
        }
        details.put("error", "States.Timeout");
        chain.publish(profile.prefix() + "TimedOut", details);
    }

    private void failExecution(Execution exec, HistoryChain chain, FailStateException e) {
        failExecution(exec, chain, e.error, e.cause);
    }

    /**
     * The single terminal-failure write: every way an execution can fail leaves the same
     * {@code error}, {@code cause} and {@code ExecutionFailed} event behind, so a client cannot
     * tell a Fail state from a state that threw from a runtime Error by what it reads back.
     *
     * <p>A null {@code cause} is the failure saying it has none, and both DescribeExecution and the
     * ExecutionFailed event leave the key out rather than reporting it empty. Only a task that ran
     * out of its TimeoutSeconds or HeartbeatSeconds budget, or a Fail state with neither Error nor
     * Cause, arrives here without one.
     */
    private void failExecution(Execution exec, HistoryChain chain, String error, String cause) {
        synchronized (exec) {
            if (hasEnded(exec)) {
                return;
            }
            exec.setError(error);
            exec.setCause(cause);
            exec.setStopDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
            chain.end("ExecutionFailed", failureDetails(error, cause));
            keepCheckpoint(exec);
            exec.setStatus("FAILED");
        }
    }

    private static void publishMapRunFailedEvent(HistoryChain chain, FailStateException failure) {
        if (!failure.isRuntimeError()) {
            chain.publish("MapRunFailed", failureDetails(failure));
        }
    }

    private static Map<String, Object> failureDetails(FailStateException failure) {
        return failureDetails(failure.error, failure.cause);
    }

    private static Map<String, Object> failureDetails(String error, String cause) {
        LinkedHashMap<String, Object> details = new LinkedHashMap<>();
        if (error != null) {
            details.put("error", error);
        }
        if (cause != null) {
            details.put("cause", cause);
        }
        return details;
    }

    /**
     * The third terminal write. A timed out execution carries neither error nor cause:
     * DescribeExecution leaves both keys out, and States.Timeout is named only inside the
     * ExecutionTimedOut event, which points at the start of the execution rather than at the state
     * it cut. The event is appended rather than published, because it is what ends the execution
     * and the history-event limit leaves the last slot free for exactly that.
     */
    private void timeOutExecution(Execution exec, HistoryChain chain) {
        synchronized (exec) {
            // A synchronous caller may have published the timeout already; the event still ends
            // the history. Any other outcome already published stands.
            if (!"TIMED_OUT".equals(exec.getStatus())) {
                if (hasEnded(exec)) {
                    return;
                }
                exec.setStopDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
            }
            chain.end("ExecutionTimedOut", 0L, Map.of("error", "States.Timeout"));
            keepCheckpoint(exec);
            exec.setStatus("TIMED_OUT");
        }
    }

    /**
     * The single terminal-success write, the mirror of {@link #failExecution}.
     *
     * <p>Status is the publication point, so it is set last. describeExecution hands out this same
     * live Execution, so a client polling for SUCCEEDED between setStatus and setOutput would read
     * a terminal execution with a null output, which real Step Functions never returns.
     */
    private void succeedExecution(Execution exec, HistoryChain chain, JsonNode output) {
        synchronized (exec) {
            if (hasEnded(exec)) {
                return;
            }
            exec.setOutput(output.toString());
            exec.setStopDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
            chain.end("ExecutionSucceeded",
                    Map.of("output", output.toString(), "outputDetails", Map.of("truncated", false)));
            exec.setCheckpoint(null);
            exec.setStatus("SUCCEEDED");
        }
    }

    /**
     * Keeps how far {@code exec} came for a redrive, in a copy the branches a failure cut no longer reach. Written with
     * the terminal event before the status, so whoever reads the status finds both.
     */
    private static void keepCheckpoint(Execution exec) {
        if (exec.getCheckpoint() != null) {
            exec.setCheckpoint(exec.getCheckpoint().frozen());
        }
    }

    /**
     * True once StopExecution published ABORTED on this execution. The state loop reads it between
     * states, so the worker stops stepping once a caller has stopped it.
     */
    private static boolean abortedByCaller(Execution exec) {
        synchronized (exec) {
            return "ABORTED".equals(exec.getStatus());
        }
    }

    /**
     * True once any outcome has been published on this execution: a stop from StopExecution, a
     * synchronous caller answered with TIMED_OUT, or the worker's own. Every terminal write reads
     * it before publishing, so the first outcome stands: what a caller has already read back from
     * DescribeExecution or StartSyncExecution is never replaced.
     */
    private static boolean hasEnded(Execution exec) {
        synchronized (exec) {
            return TERMINAL_STATUSES.contains(exec.getStatus());
        }
    }

    /**
     * The same read for a wait that has only the execution's ARN: a {@code .sync} poll loop. An
     * execution the store no longer holds is treated as stopped, since nothing is waiting for the
     * result either way, and so is one stopped and redriven since, whose new attempt waits for a job of its own.
     */
    private final class AttemptWatch {

        private final String executionArn;
        /** The redriveCount of the attempt that waits, read the first time it is asked about. */
        private Integer attempt;

        private AttemptWatch(String executionArn) {
            this.executionArn = executionArn;
        }

        private boolean stopped() {
            return executionArn != null && stoppedOrGone();
        }

        private boolean stoppedIn(Execution current) {
            if (attempt == null) {
                attempt = current.getRedriveCount();
            }
            return attempt != current.getRedriveCount() || abortedByCaller(current);
        }

        private boolean stoppedOrGone() {
            try {
                return RequestScopes.callAs(AwsArnUtils.parse(executionArn).accountId(),
                        () -> stoppedIn(sfnService.get().describeExecution(executionArn)));
            } catch (AwsException e) {
                LOG.warnv("Execution {0} vanished while a .sync task was waiting on its job; ending the wait ({1})",
                        executionArn, e.getMessage());
                return true;
            }
        }
    }

    private StateResult handleCatch(JsonNode stateDef, JsonNode input, FailStateException failure,
                                    boolean jsonata, JsonNode context, ObjectNode variables) throws Exception {
        JsonNode catchers = stateDef.path("Catch");
        if (!catchers.isArray()) {
            return null;
        }
        String error = failure.error;
        String cause = failure.cause != null ? failure.cause : "";
        for (int i = 0; i < catchers.size(); i++) {
            JsonNode catcher = catchers.get(i);
            if (!catchMatches(catcher, failure)) {
                continue;
            }
            String next = JsonNodes.asText(catcher.path("Next"), null);
            if (next == null || next.isBlank()) {
                return null;
            }
            ObjectNode errorOutput = objectMapper.createObjectNode();
            if (error != null) {
                errorOutput.put("Error", error);
            } else {
                errorOutput.putNull("Error");
            }
            errorOutput.put("Cause", cause);
            StateTest test = STATE_TEST.get();
            if (test != null) {
                test.inspection().recordErrorDetail("catchIndex", i);
            }
            if (jsonata) {
                // The catch block's input is the error output, and a Catch's Assign writes into the
                // scope the catching state lives in — so for a Parallel or Map it lands in the outer
                // scope, not the branch scope that failed.
                JsonNode statesVar = buildCatchStatesVar(input, errorOutput, context);
                JsonNode output = applyJsonataAssignAndOutput(
                        catcher, "Catch[" + i + "]/", statesVar, errorOutput, variables);
                return new StateResult(output, next);
            }
            applyJsonPathAssign(catcher, errorOutput);
            return new StateResult(mergeResult(catcher, input, errorOutput), next);
        }
        return null;
    }

    private boolean catchMatches(JsonNode catcher, FailStateException failure) {
        JsonNode errors = catcher.path("ErrorEquals");
        if (!errors.isArray()) {
            return false;
        }
        String error = failure.error;
        // States.Runtime is never retried or caught, even when named explicitly in
        // ErrorEquals. Verified against real AWS: the execution fails immediately.
        if ("States.Runtime".equals(error)) {
            return false;
        }
        for (JsonNode candidate : errors) {
            String expected = JsonNodes.asText(candidate);
            if (error != null && failure.isNamedBy(expected)) {
                return true;
            }
            if ("States.TaskFailed".equals(expected)
                    && (error == null || !NOT_TASK_FAILURES.contains(error))) {
                return true;
            }
            if ("States.ALL".equals(expected)
                    && !"States.DataLimitExceeded".equals(error)) {
                return true;
            }
        }
        return false;
    }

    private String stateEnteredEventType(String stateType) {
        return stateType + "StateEntered";
    }

    private String stateExitedEventType(String stateType) {
        return stateType + "StateExited";
    }

    private JsonNode parseInput(String input) {
        if (input == null || input.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(input);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    private String normalizeS3Region(String region) {
        return region == null || region.isBlank() ? config.defaultRegion() : region;
    }

    record StateResult(JsonNode output, String nextState) {}

    /**
     * Thrown when the state machine's top-level {@code TimeoutSeconds} budget runs out. It is not a
     * {@link FailStateException} on purpose: a Catch clause never sees it, no Retry re-runs the
     * state it cut, and the execution ends TIMED_OUT rather than FAILED.
     */
    static class ExecutionTimedOutException extends RuntimeException {
        ExecutionTimedOutException() {
            super("States.Timeout");
        }
    }

    /**
     * Thrown when a wait finds that StopExecution has already ended the execution. Not a
     * {@link FailStateException}: no Catch sees it, no Retry re-runs the state, and nothing is
     * written, because the abort sealed the history and ABORTED is the status that stands.
     */
    static class ExecutionAbortedException extends RuntimeException {
        ExecutionAbortedException() {
            super("Execution aborted by StopExecution");
        }
    }

    /**
     * An activity's task that cannot be encrypted for the activity's workers. The guide names no error for either
     * refusal. An execution role that may not use the key fails with {@code States.Permissions}, "A Task state failed
     * because it had insufficient privileges to run the specified code." A key KMS refuses fails the execution, as the
     * guide says of a disabled key, with {@code States.Runtime}, which no Retry, Catch or Map failure tolerance takes.
     */
    private static final class ActivityNotScheduledException extends FailStateException {

        private ActivityNotScheduledException(AwsException refusal) {
            this(refusal, "KmsInvalidStateException".equals(refusal.getErrorCode()));
        }

        private ActivityNotScheduledException(AwsException refusal, boolean keyRefused) {
            super(keyRefused ? "States.Runtime" : "States.Permissions", refusal.getMessage(), false, null, keyRefused);
        }
    }

    static class FailStateException extends RuntimeException {
        static final String ATTRIBUTION_PREFIX = "An error occurred while executing the state '%s' (entered at the event id #%d). ";

        final String error;
        final String cause;
        /** The field of the failed JSONata expression, as the cause names it. */
        final String location;
        private final boolean causeFinal;
        /** A refusal of the execution's key, which fails the execution whatever Map failure tolerance it is in. */
        private final boolean keyRefused;

        FailStateException(String error, String cause) {
            this(error, cause, false);
        }

        FailStateException(String error, String cause, boolean causeFinal) {
            this(error, cause, causeFinal, null);
        }

        FailStateException(String error, String cause, String location) {
            this(error, cause, false, location);
        }

        private FailStateException(String error, String cause, boolean causeFinal, String location) {
            this(error, cause, causeFinal, location, false);
        }

        /**
         * A Fail state's Cause and a cause a resource answered with are final. AWS prefixes every
         * other cause with the state name, once, at the innermost state.
         */
        private FailStateException(String error, String cause, boolean causeFinal, String location,
                                   boolean keyRefused) {
            super(error + ": " + cause);
            this.error = error;
            this.cause = cause;
            this.causeFinal = causeFinal;
            this.location = location;
            this.keyRefused = keyRefused;
        }

        /**
         * KMS or IAM refusing a key the execution's data is encrypted with: {@code States.Runtime}, with the refusal's
         * message as the cause.
         */
        static FailStateException keyRefused(AwsException refusal) {
            return new FailStateException("States.Runtime", refusal.getMessage(), false, null, true);
        }

        boolean isKeyRefusal() {
            return keyRefused;
        }

        boolean hasFinalCause() {
            return causeFinal || cause == null;
        }

        /**
         * States.Runtime skips Retry, Catch and the *StateFailed event on AWS. A Fail state that names no
         * Error is not one: it keeps no name, and States.ALL and States.TaskFailed catch it.
         */
        boolean isRuntimeError() {
            return "States.Runtime".equals(error);
        }

        FailStateException attributedTo(String stateName, long enteredEventId) {
            if (hasFinalCause()) {
                return this;
            }
            return new FailStateException(error,
                    ATTRIBUTION_PREFIX.formatted(stateName, enteredEventId) + cause, true, location, keyRefused);
        }

        FailStateException withFinalCause() {
            if (hasFinalCause()) {
                return this;
            }
            return new FailStateException(error, cause, true, location, keyRefused);
        }

        /**
         * Whether an {@code ErrorEquals} entry spelling {@code errorName} names this failure. A
         * failure answers to the error it reports, and a task timeout answers to the name of the
         * clock that ran out as well.
         */
        boolean isNamedBy(String errorName) {
            return errorName.equals(error);
        }
    }

    private static final class IterationFailure extends RuntimeException {
        final int index;
        final FailStateException failure;
        /** Whether the Map records the iteration's MapIterationFailed once the others are cut. */
        final boolean recordFailed;

        IterationFailure(int index, FailStateException failure, boolean recordFailed) {
            super(failure.getMessage(), failure, false, false);
            this.index = index;
            this.failure = failure;
            this.recordFailed = recordFailed;
        }
    }

    /** An iteration a failure cut, and the state it was in, or null when it was between states. */
    private record CutIteration(int index, String stateType) {}

    private static void cutIteration(HistoryChain iteration, int index, List<CutIteration> cutIterations) {
        HistoryChain.IterationCut cut = iteration.abandonIteration();
        if (cut.recorded()) {
            cutIterations.add(new CutIteration(index, cut.stateType()));
        }
    }

    /**
     * Records the iterations a failure cut, the way AWS was measured recording them: for each, a
     * {@code MapIterationAborted} and then the {@code *StateAborted} of the Task or Wait it was in,
     * all chained to the failing iteration's last event, ahead of {@code MapIterationFailed} and
     * {@code MapStateFailed}. An iteration between states, or inside any other state type, records
     * only the {@code MapIterationAborted}.
     */
    private static void publishCutIterations(HistoryChain chain, String name, List<CutIteration> cutIterations) {
        for (CutIteration cut : cutIterations) {
            chain.publishBeside("MapIterationAborted", Map.of("name", name, "index", cut.index()));
            if ("Task".equals(cut.stateType()) || "Wait".equals(cut.stateType())) {
                chain.publishBeside(cut.stateType() + "StateAborted", null);
            }
        }
    }

    /**
     * Thrown when a Task ran out of one of the two clocks bounding its wait for a task token. Both
     * report {@code States.Timeout} with no cause and emit a {@code TimedOut} history event; a
     * {@code HeartbeatSeconds} expiry is also caught by an {@code ErrorEquals} naming
     * {@code States.HeartbeatTimeout}.
     */
    static class TaskTimedOutException extends FailStateException {
        private final String expiredClockError;

        TaskTimedOutException(String expiredClockError) {
            super("States.Timeout", null);
            this.expiredClockError = expiredClockError;
        }

        @Override
        boolean isNamedBy(String errorName) {
            return super.isNamedBy(errorName) || errorName.equals(expiredClockError);
        }
    }
}
