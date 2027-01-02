package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.StepFunctionsKeyAuthorizer.RoleUse;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.ActivityTask;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.ExecutionCheckpoint;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.MapRun;
import io.floci.aws.services.stepfunctions.model.MockedTestCase;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class StepFunctionsService implements Resettable, ResourceProvider, StoredResourceArns {
    private static final int LIST_EXECUTIONS_MAX_TOKEN_LENGTH = 3096;

    private static final Logger LOG = Logger.getLogger(StepFunctionsService.class);
    /** What names the revision of a state machine that was never updated, which has no revision ID. */
    public static final String INITIAL_REVISION = "INITIAL";
    private static final int HISTORY_PERSIST_CHECKPOINT = 100;
    private static final int REDRIVE_TOKENS_KEPT = 10;
    /** "These client tokens are valid for up to 15 minutes after they are first used." */
    private static final Duration REDRIVE_TOKEN_LIFETIME = Duration.ofMinutes(15);
    private static final int DEFAULT_DATA_KEY_REUSE_SECONDS = 300;
    private static final Duration LIST_EXECUTIONS_TOKEN_LIFETIME = Duration.ofHours(24);

    private final StorageBackend<String, StateMachine> stateMachineStore;
    private final StorageBackend<String, StateMachineAlias> stateMachineAliasStore;
    // Account-aware: the startup sweep has no request context and must reach every account.
    private final AccountAwareStorageBackend<Execution> executionStore;
    private final StorageBackend<String, Activity> activityStore;
    // Account-aware for the startup sweep, as the executions are.
    private final AccountAwareStorageBackend<MapRun> mapRunStore;
    private final Map<String, ActiveMapRun> activeMapRuns = new ConcurrentHashMap<>();
    private final Map<String, ExecutionHistory> historyCache = new ConcurrentHashMap<>();
    private final Map<String, BlockingQueue<ActivityTask>> activityQueues = new ConcurrentHashMap<>();
    private final Map<String, QueuedActivityTask> queuedActivityTasks = new HashMap<>();
    private final Map<String, PendingTask> pendingTaskTokens = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> pendingTokensByExecution = new HashMap<>();
    private int tokenResetsInProgress;
    // Only recent closures are classified as TaskTimedOut: five minutes, at most 1,024 tokens.
    // Evicted/older tokens remain InvalidToken. No task payloads are retained.
    private final Map<String, ClosedTask> closedTaskTokens = new LinkedHashMap<>();
    private static final long CLOSED_TOKEN_RETENTION_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final int MAX_CLOSED_TOKENS = 1024;

    private record PendingTask(String accountId, String resourceArn, String executionArn,
                               CompletableFuture<JsonNode> future, CompletableFuture<Long> activityPickup,
                               TaskResult result) {
        PendingTask withResult(TaskResult newResult) {
            return new PendingTask(accountId, resourceArn, executionArn, future, activityPickup, newResult);
        }
    }

    private record QueuedActivityTask(BlockingQueue<ActivityTask> queue, ActivityTask task) {}

    record TaskResult(JsonNode output, RuntimeException failure) {
        JsonNode get() {
            if (failure != null) {
                throw failure;
            }
            return output;
        }

        void complete(CompletableFuture<JsonNode> future) {
            if (failure != null) {
                future.completeExceptionally(failure);
            } else {
                future.complete(output);
            }
        }
    }

    record TokenWait(TokenTimeout timeout, TaskResult result) {}
    /** What checks the key of a call no API request makes: nothing. */
    private static final Consumer<EncryptionKey> UNCHECKED_KEY = key -> { };
    private record ClosedTask(String accountId, String resourceArn, long closedAtNanos) {}
    // When each pending token last showed progress, so a Task's HeartbeatSeconds can bound the gap
    // between heartbeats instead of the whole wait.
    private final Map<String, Long> taskHeartbeatNanos = new ConcurrentHashMap<>();
    // Serializes the StartExecution check-and-create so two concurrent calls with the same name cannot
    // both create and launch an execution; also enables AWS idempotent-success for STANDARD workflows.
    private final Object executionStartLock = new Object();
    private final RegionResolver regionResolver;
    private final AslExecutor aslExecutor;
    private final ObjectMapper objectMapper;
    private final SfnMockLoader mockLoader;
    private final StepFunctionsEventPublisher eventPublisher;
    private final KmsService kmsService;
    private final StepFunctionsKeyAuthorizer keyAuthorizer;
    private final Clock clock;
    private final SignedMarkers listExecutionTokens = new SignedMarkers();
    private final SignedMarkers listVersionTokens = new SignedMarkers();

    // Fields that are valid only in JSONPath mode. Validated against real AWS:
    // creating a JSONata state machine with any of these fields returns SCHEMA_VALIDATION_FAILED.
    // A List, not a Set.of: Set.of's iteration order is salted per JVM, so a state carrying more
    // than one of these emits its diagnostics in a different order on each run, and a caller
    // paging with maxResults=1 receives a different one every time. The order below is not
    // AWS-observed, it is simply the one this code commits to.
    private static final List<String> JSONPATH_ONLY_FIELDS = List.of(
            "InputPath", "OutputPath", "ResultPath", "ResultSelector", "Parameters", "Result", "ItemsPath",
            "MaxConcurrencyPath", "ErrorPath", "CausePath");
    // Fields that are valid only in JSONata mode. Validated against real AWS: a JSONPath state
    // carrying any of them returns SCHEMA_VALIDATION_FAILED. Assign is deliberately absent: AWS
    // accepts it on a JSONPath state, so it belongs to neither list. A List for the same reason as
    // the list above, which the same expression selects between.
    private static final List<String> JSONATA_ONLY_FIELDS = List.of("Output", "Arguments", "Items");
    // The two spellings AWS accepts in a QueryLanguage field, exactly as written here. Any other
    // value is reported against this enum, including one AWS still resolves to JSONata such as
    // "jsonata" or "jsonpath".
    private static final Set<String> QUERY_LANGUAGES = Set.of("JSONPath", "JSONata");
    // A {% %} string in one of these ASL fields is not an expression on AWS: Comment, Next,
    // Default and Resource keep it as text, ErrorEquals and Retry hold error names and integers,
    // ReaderConfig.CSVHeaders holds literal column names, and the JSONata support of
    // Credentials.RoleArn is hidden behind an ARN check that fires first. ItemProcessor, Iterator
    // and Branches carry nested states, walked as states of their own.
    private static final Set<String> ASL_FIELDS_AWS_DOES_NOT_PARSE_AS_JSONATA = Set.of(
            "Comment", "Next", "Default", "Resource", "ErrorEquals", "Retry", "Credentials",
            "ItemProcessor", "Iterator", "Branches", "CSVHeaders");
    // The fields whose value is a user payload rather than ASL. AWS parses every string inside
    // one, at any depth, so a payload key that happens to be named Next or Comment is an
    // expression there and the deny list above stops applying once the walk enters one.
    private static final Set<String> JSONATA_PAYLOAD_FIELDS = Set.of(
            "Output", "Assign", "Arguments", "ItemSelector", "BatchInput");
    // The payload templates AslExecutor.resolveParameters evaluates on a JSONPath state. Every
    // field of one whose name ends with '.$' must begin with '$' or be a single Intrinsic Function
    // call, so the validator walks each of these from the state, nested objects and arrays included.
    // The Assign of every Catch and Choices entry is resolved through applyJsonPathAssign too and
    // is walked by validatePayloadTemplateFields on top of the state-level Assign listed here.
    private static final List<String> JSONPATH_PAYLOAD_TEMPLATES = List.of(
            "Parameters", "ResultSelector", "ItemSelector", "Assign", "Credentials",
            "ItemBatcher/BatchInput", "ItemReader/Parameters", "ResultWriter/Parameters");
    // The fields the Developer Guide lists for ItemReader. A List, for the same fixed emission order
    // the field lists above commit to.
    private static final List<String> ITEM_READER_FIELDS = List.of(
            "Resource", "Parameters", "Arguments", "ReaderConfig");
    private static final Set<String> ITEM_READER_INPUT_TYPES = Set.of(
            "MANIFEST", "JSON", "CSV", "JSONL", "PARQUET");
    private static final Set<String> RESULT_WRITER_TRANSFORMATIONS = Set.of("NONE", "COMPACT", "FLATTEN");
    private static final Set<String> RESULT_WRITER_OUTPUT_TYPES = Set.of("JSON", "JSONL");
    // Measured against real AWS: TimeoutSeconds is accepted on Task only, Catch and Retry are
    // accepted on Task, Parallel and Map only. Every other state type refuses these fields with
    // "Field '<name>' is not supported". A List, not a Map.of: Map.of's iteration order is salted
    // per JVM, so a state carrying more than one disallowed field needs a fixed emission order
    // instead. TimeoutSeconds, Catch, Retry is not an AWS-observed order — field declaration order
    // is not observable in the response — it is simply the one this code commits to.
    private record FieldStateTypeRule(String field, Set<String> allowedTypes) {}

    private static final List<FieldStateTypeRule> FIELDS_ALLOWED_STATE_TYPES = List.of(
            new FieldStateTypeRule("TimeoutSeconds", Set.of("Task")),
            new FieldStateTypeRule("Catch", Set.of("Task", "Parallel", "Map")),
            new FieldStateTypeRule("Retry", Set.of("Task", "Parallel", "Map")),
            new FieldStateTypeRule("Resource", Set.of("Task")),
            new FieldStateTypeRule("Assign", Set.of("Task", "Parallel", "Map", "Pass", "Wait", "Choice")));

    public StepFunctionsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                AslExecutor aslExecutor, ObjectMapper objectMapper,
                                SfnMockLoader mockLoader, StepFunctionsEventPublisher eventPublisher,
                                KmsService kmsService, StepFunctionsKeyAuthorizer keyAuthorizer) {
        this(storageFactory, regionResolver, aslExecutor, objectMapper, mockLoader, eventPublisher, kmsService,
                keyAuthorizer, Clock.systemUTC());
    }

    @Inject
    public StepFunctionsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                AslExecutor aslExecutor, ObjectMapper objectMapper,
                                SfnMockLoader mockLoader, StepFunctionsEventPublisher eventPublisher,
                                KmsService kmsService, StepFunctionsKeyAuthorizer keyAuthorizer,
                         Clock clock) {
        this.stateMachineStore = storageFactory.create("stepfunctions", "sfn-state-machines.json",
                new TypeReference<Map<String, StateMachine>>() {});
        this.executionStore = storageFactory.create("stepfunctions", "sfn-executions.json",
                new TypeReference<Map<String, Execution>>() {});
        this.activityStore = storageFactory.create("stepfunctions", "sfn-activities.json",
                new TypeReference<Map<String, Activity>>() {});
        this.mapRunStore = storageFactory.create("stepfunctions", "sfn-map-runs.json",
                new TypeReference<Map<String, MapRun>>() {});
        // Keep the established state-machine/execution/activity/map-run factory order stable for
        // embedders and tests that supply sequential backends. New stores are appended.
        this.stateMachineAliasStore = storageFactory.create(
                "stepfunctions", "sfn-state-machine-aliases.json",
                new TypeReference<Map<String, StateMachineAlias>>() {});
        this.regionResolver = regionResolver;
        this.aslExecutor = aslExecutor;
        this.objectMapper = objectMapper;
        this.mockLoader = mockLoader;
        this.eventPublisher = eventPublisher;
        this.kmsService = kmsService;
        this.keyAuthorizer = keyAuthorizer;
        this.clock = clock;
    }

    public void clear() {
        if (aslExecutor != null) {
            aslExecutor.clearNestedExecutionWaits();
        }
        historyCache.clear();
        // One still in progress ends without its record, which would otherwise come back after the reset.
        activeMapRuns.clear();
        Map<String, PendingTask> pending;
        synchronized (this) {
            tokenResetsInProgress++;
            activityQueues.clear();
            queuedActivityTasks.clear();
            pendingTaskTokens.replaceAll((token, task) -> task.result() != null ? task
                    : task.withResult(new TaskResult(null,
                            new AslExecutor.FailStateException("States.TaskFailed", "StepFunctionsService cleared"))));
            pending = new HashMap<>(pendingTaskTokens);
            pendingTokensByExecution.clear();
            closedTaskTokens.clear();
            taskHeartbeatNanos.clear();
        }
        try {
            for (Map.Entry<String, PendingTask> entry : pending.entrySet()) {
                PendingTask task = entry.getValue();
                task.result().complete(task.future());
                synchronized (this) {
                    pendingTaskTokens.remove(entry.getKey(), task);
                }
            }
        } finally {
            synchronized (this) {
                tokenResetsInProgress--;
            }
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (StateMachine sm : stateMachineStore.scan(k -> true)) {
            String arn = sm.getStateMachineArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "states:stateMachine", "states",
                    parsed.region(), parsed.accountId(),
                    sm.getCreationDate() > 0 ? Instant.ofEpochMilli((long) (sm.getCreationDate() * 1000)) : Instant.now(),
                    sm.getTags() != null ? sm.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("states:stateMachine", "states", true));
    }

    // ──────────────────────────── State Machines ────────────────────────────

    public StateMachine createStateMachine(String name, String definition, String roleArn, String type,
                                           String region, Map<String, String> tags) {
        return createStateMachine(name, definition, roleArn, type, region, tags, null, null, null);
    }

    public StateMachine createStateMachine(
            String name,
            String definition,
            String roleArn,
            String type,
            String region,
            Map<String, String> tags,
            JsonNode loggingConfiguration,
            JsonNode tracingConfiguration,
            JsonNode encryptionConfiguration) {
        return createStateMachineInternal(
                name,
                definition,
                roleArn,
                type,
                region,
                tags,
                loggingConfiguration,
                tracingConfiguration,
                encryptionConfiguration,
                false,
                null,
                null,
                false,
                keyUsable("CreateStateMachine")).stateMachine();
    }

    /**
     * Creates a state machine for a request, whose caller {@code keyCheck} checks on the customer managed key it is
     * encrypted with, where it has one, before anything is created.
     */
    CreateStateMachineResult createStateMachine(
            String name,
            String definition,
            String roleArn,
            String type,
            String region,
            Map<String, String> tags,
            JsonNode loggingConfiguration,
            JsonNode tracingConfiguration,
            JsonNode encryptionConfiguration,
            boolean publish,
            String versionDescription,
            Consumer<EncryptionKey> keyCheck) {
        return createStateMachineInternal(
                name,
                definition,
                roleArn,
                type,
                region,
                tags,
                loggingConfiguration,
                tracingConfiguration,
                encryptionConfiguration,
                publish,
                versionDescription,
                null,
                true,
                keyCheck);
    }

    public StateMachine createStateMachineWithRevisionId(
            String name,
            String definition,
            String roleArn,
            String type,
            String region,
            Map<String, String> tags,
            JsonNode loggingConfiguration,
            JsonNode tracingConfiguration,
            JsonNode encryptionConfiguration,
            String revisionId) {
        if (revisionId == null || revisionId.isBlank()) {
            throw new IllegalArgumentException("revisionId is required");
        }
        return createStateMachineInternal(
                name,
                definition,
                roleArn,
                type,
                region,
                tags,
                loggingConfiguration,
                tracingConfiguration,
                encryptionConfiguration,
                false,
                null,
                revisionId,
                false,
                keyUsable("CreateStateMachine")).stateMachine();
    }

    /** The key is resolved and checked before the lock is taken, which callback tokens and activity queues share. */
    private CreateStateMachineResult createStateMachineInternal(
            String name,
            String definition,
            String roleArn,
            String type,
            String region,
            Map<String, String> tags,
            JsonNode loggingConfiguration,
            JsonNode tracingConfiguration,
            JsonNode encryptionConfiguration,
            boolean publish,
            String versionDescription,
            String initialRevisionId,
            boolean allowIdempotentCreate,
            Consumer<EncryptionKey> keyCheck) {
        validateStateMachineName(name);
        validateDefinition(definition);
        validateRoleArn(roleArn);
        validateStateMachineType(type);
        validateConfigurations(loggingConfiguration, tracingConfiguration, encryptionConfiguration);
        validateVersionDescription(publish, versionDescription);

        String effectiveType = type == null || type.isBlank() ? "STANDARD" : type;
        JsonNode effectiveLoggingConfiguration = loggingConfiguration != null
                ? copyNode(loggingConfiguration) : defaultLoggingConfiguration();
        JsonNode effectiveTracingConfiguration = tracingConfiguration != null
                ? copyNode(tracingConfiguration) : defaultTracingConfiguration();
        JsonNode effectiveEncryptionConfiguration = encryptionConfiguration != null
                ? withKeyArn(encryptionConfiguration, region) : defaultEncryptionConfiguration();
        String arn = regionResolver.buildArn("states", region, "stateMachine:" + name);
        EncryptionKey.of(effectiveEncryptionConfiguration, arn).ifPresent(keyCheck);
        return storeNewStateMachine(arn, name, definition, roleArn, effectiveType, tags,
                effectiveLoggingConfiguration, effectiveTracingConfiguration, effectiveEncryptionConfiguration,
                publish, versionDescription, initialRevisionId, allowIdempotentCreate);
    }

    private synchronized CreateStateMachineResult storeNewStateMachine(
            String arn,
            String name,
            String definition,
            String roleArn,
            String effectiveType,
            Map<String, String> tags,
            JsonNode effectiveLoggingConfiguration,
            JsonNode effectiveTracingConfiguration,
            JsonNode effectiveEncryptionConfiguration,
            boolean publish,
            String versionDescription,
            String initialRevisionId,
            boolean allowIdempotentCreate) {
        Optional<StateMachine> existing = stateMachineStore.get(arn);
        if (existing.isPresent()) {
            StateMachine stateMachine = existing.get();
            if (allowIdempotentCreate
                    && isIdempotentCreateRequest(
                            stateMachine,
                            definition,
                            effectiveType,
                            effectiveLoggingConfiguration,
                            effectiveTracingConfiguration,
                            effectiveEncryptionConfiguration,
                            publish,
                            versionDescription)) {
                return new CreateStateMachineResult(
                        copyStateMachine(stateMachine),
                        creationVersion(stateMachine));
            }
            throw new AwsException(
                    "StateMachineAlreadyExists",
                    "State machine already exists: " + arn,
                    400);
        }

        StateMachine sm = new StateMachine();
        sm.setStateMachineArn(arn);
        sm.setName(name);
        sm.setDefinition(definition);
        sm.setRoleArn(roleArn);
        sm.setType(effectiveType);
        if (tags != null && !tags.isEmpty()) {
            sm.getTags().putAll(tags);
        }
        sm.setRevisionId(initialRevisionId != null
                ? initialRevisionId
                : UUID.randomUUID().toString());
        sm.setLoggingConfiguration(effectiveLoggingConfiguration);
        sm.setTracingConfiguration(effectiveTracingConfiguration);
        sm.setEncryptionConfiguration(effectiveEncryptionConfiguration);
        sm.setCreationVersionDescription(versionDescription);

        StateMachineVersion version = publish
                ? addVersion(sm, versionDescription)
                : null;
        if (version != null) {
            sm.setCreationVersionArn(version.getStateMachineVersionArn());
        }
        stateMachineStore.put(arn, sm);
        LOG.infov("Created State Machine: {0}", arn);
        return new CreateStateMachineResult(copyStateMachine(sm), version);
    }

    public record CreateStateMachineResult(
            StateMachine stateMachine,
            StateMachineVersion version) {
    }

    public record UpdateStateMachineRequest(
            String definition,
            String roleArn,
            JsonNode loggingConfiguration,
            boolean loggingConfigurationProvided,
            JsonNode tracingConfiguration,
            boolean tracingConfigurationProvided,
            JsonNode encryptionConfiguration,
            boolean encryptionConfigurationProvided,
            boolean publish,
            String versionDescription) {
    }

    public record UpdateStateMachineResult(StateMachine stateMachine, StateMachineVersion version) {
    }

    public UpdateStateMachineResult updateStateMachine(String arn, UpdateStateMachineRequest request) {
        return updateStateMachine(arn, request, keyUsable("UpdateStateMachine"));
    }

    /**
     * Updates a state machine for a request, whose caller {@code keyCheck} checks on the customer managed key the
     * update leaves it encrypted with, the one it has where the request names none, before anything is changed. The
     * check runs outside the lock, which callback tokens and activity queues share, and again where another update has
     * changed the key meanwhile.
     */
    UpdateStateMachineResult updateStateMachine(
            String arn, UpdateStateMachineRequest request, Consumer<EncryptionKey> keyCheck) {
        validateUpdateStateMachineArn(arn);
        if (request.definition() == null && request.roleArn() == null) {
            throw new AwsException("MissingRequiredParameter",
                    "Either the definition or the roleArn must be specified.", 400);
        }
        if (request.definition() != null) {
            validateDefinition(request.definition());
        }
        if (request.roleArn() != null) {
            validateRoleArn(request.roleArn());
        }
        if (request.loggingConfigurationProvided()) {
            validateLoggingConfiguration(request.loggingConfiguration());
        }
        if (request.tracingConfigurationProvided()) {
            validateTracingConfiguration(request.tracingConfiguration());
        }
        if (request.encryptionConfigurationProvided()) {
            validateEncryptionConfiguration(request.encryptionConfiguration());
        }
        validateVersionDescription(request.publish(), request.versionDescription());

        JsonNode encryptionConfiguration = request.encryptionConfigurationProvided()
                ? withKeyArn(request.encryptionConfiguration(), AwsArnUtils.parse(arn).region()) : null;
        Optional<UpdateStateMachineResult> result;
        do {
            StateMachine current = storedStateMachine(arn);
            EncryptionKey key = EncryptionKey.of(encryptionConfiguration != null
                    ? encryptionConfiguration : current.getEncryptionConfiguration(), arn).orElse(null);
            if (key != null) {
                keyCheck.accept(key);
            }
            result = applyUpdate(arn, request, encryptionConfiguration, key);
        } while (result.isEmpty());
        return result.get();
    }

    private StateMachine storedStateMachine(String arn) {
        return stateMachineStore.get(arn)
                .orElseThrow(() -> new AwsException(
                        "StateMachineDoesNotExist", "State machine does not exist: " + arn, 400));
    }

    /**
     * Stores an update; empty, with nothing changed, when it would leave another customer managed key than
     * {@code checkedKey}, null for none.
     */
    private synchronized Optional<UpdateStateMachineResult> applyUpdate(
            String arn, UpdateStateMachineRequest request, JsonNode encryptionConfiguration,
            EncryptionKey checkedKey) {
        StateMachine updated = copyStateMachine(storedStateMachine(arn));

        if (request.definition() != null) {
            updated.setDefinition(request.definition());
        }
        if (request.roleArn() != null) {
            updated.setRoleArn(request.roleArn());
        }
        if (request.loggingConfigurationProvided()) {
            updated.setLoggingConfiguration(copyNode(request.loggingConfiguration()));
        }
        if (request.tracingConfigurationProvided()) {
            updated.setTracingConfiguration(copyNode(request.tracingConfiguration()));
        }
        if (encryptionConfiguration != null) {
            updated.setEncryptionConfiguration(encryptionConfiguration);
        }
        if (!Objects.equals(EncryptionKey.of(updated.getEncryptionConfiguration(), arn).orElse(null), checkedKey)) {
            return Optional.empty();
        }

        updated.setRevisionId(UUID.randomUUID().toString());
        updated.setUpdateDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
        StateMachineVersion version = request.publish()
                ? addVersion(updated, request.versionDescription())
                : null;
        stateMachineStore.put(arn, updated);
        LOG.infov("Updated State Machine: {0}", arn);
        return Optional.of(new UpdateStateMachineResult(copyStateMachine(updated), version));
    }

    public StateMachine describeStateMachine(String arn) {
        validateDescribeStateMachineArn(arn);
        Optional<StateMachine> stateMachine = stateMachineStore.get(arn);
        if (stateMachine.isPresent()) {
            return copyStateMachine(stateMachine.get());
        }

        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(arn);
        if (qualifiedArn != null) {
            String versionArn = qualifiedArn.isVersion()
                    ? arn
                    : stateMachineAliasStore.get(arn)
                            .map(alias -> alias.getRoutingConfiguration().get(0)
                                    .getStateMachineVersionArn())
                            .orElse(null);
            if (versionArn != null) {
                return describeStateMachineVersion(qualifiedArn.baseArn(), versionArn);
            }
        }
        throw new AwsException(
                "StateMachineDoesNotExist", "State machine does not exist", 400);
    }

    private StateMachine describeStateMachineVersion(String baseArn, String versionArn) {
        StateMachine baseStateMachine = stateMachineStore.get(baseArn)
                .orElseThrow(() -> new AwsException(
                        "StateMachineDoesNotExist", "State machine does not exist", 400));
        return baseStateMachine.getVersions().stream()
                .filter(version -> versionArn.equals(version.getStateMachineVersionArn()))
                .findFirst()
                .map(version -> stateMachineFromVersion(baseStateMachine, version))
                .orElseThrow(() -> new AwsException(
                        "StateMachineDoesNotExist", "State machine does not exist", 400));
    }

    /**
     * True for a store key that is a Step Functions ARN in {@code region}. This store is keyed by
     * the full ARN, unlike the other services, which key by {@code region::name}, so the match has
     * to carry the region's partition or a list cannot find what a create wrote.
     *
     * <p>Deliberately ignores the account segment: the store holds resources for more than one
     * account under account isolation.
     */
    private static boolean isInRegion(String key, String region) {
        return AwsArnUtils.parseIfArnIn(key, "states", region).isPresent();
    }

    public List<StateMachine> listStateMachines(String region) {
        return stateMachineStore.scan(k -> isInRegion(k, region));
    }

    public PaginatedResult<StateMachine> listStateMachines(String region, Integer maxResults, String nextToken) {
        int pageSize = StepFunctionsPaging.pageSize(maxResults, nextToken);
        return Pagination.paginate(listStateMachines(region), StateMachine::getStateMachineArn, pageSize, nextToken,
                "states:state-machines:" + region + ":" + regionResolver.getAccountId(),
                token -> new AwsException("InvalidToken", "Invalid nextToken.", 400));
    }

    /**
     * The revision ID callers see: null for a state machine that was never updated, whose stored one
     * only tells it from another of the same name. A version keeps the one it was published under.
     */
    public static String assignedRevisionId(StateMachine stateMachine) {
        boolean initial = stateMachine.getUpdateDate() == null
                && parseQualifiedStateMachineArn(stateMachine.getStateMachineArn()) == null;
        return initial ? null : stateMachine.getRevisionId();
    }

    // ── State machine versions ──────────────────────────────────────────────

    public StateMachineVersion publishStateMachineVersion(String stateMachineArn) {
        return publishStateMachineVersion(stateMachineArn, null, null);
    }

    public synchronized StateMachineVersion publishStateMachineVersion(
            String stateMachineArn,
            String revisionId,
            String description) {
        validateStateMachineArn(stateMachineArn);
        validateVersionDescription(true, description);
        StateMachine current = stateMachineStore.get(stateMachineArn)
                .orElseThrow(() -> new AwsException(
                        "StateMachineDoesNotExist", "State machine does not exist", 400));
        boolean initialRevision = INITIAL_REVISION.equals(revisionId) && current.getUpdateDate() == null;
        if (revisionId != null && !initialRevision && !Objects.equals(revisionId, current.getRevisionId())) {
            throw new AwsException(
                    "ConflictException",
                    "The state machine revision does not match revisionId " + revisionId,
                    409);
        }

        StateMachine updated = copyStateMachine(current);
        if (updated.getRevisionId() == null) {
            updated.setRevisionId(UUID.randomUUID().toString());
        }
        Optional<StateMachineVersion> existingVersion = updated.getVersions().stream()
                .filter(version -> Objects.equals(
                        updated.getRevisionId(), version.getRevisionId()))
                .findFirst();
        if (existingVersion.isPresent()) {
            return copyVersion(existingVersion.get());
        }

        StateMachineVersion version = addVersion(updated, description);
        stateMachineStore.put(stateMachineArn, updated);
        return version;
    }

    public PaginatedResult<StateMachineVersion> listStateMachineVersions(
            String stateMachineArn, Integer maxResults, String nextToken) {
        int pageSize = StepFunctionsPaging.pageSize(maxResults, nextToken);
        return Pagination.slice(listStateMachineVersions(stateMachineArn),
                StepFunctionsService::versionPaginationCursor, pageSize, nextToken,
                listVersionTokens, "states:versions:" + stateMachineArn,
                token -> new AwsException("InvalidToken", "Invalid nextToken.", 400));
    }

    private static String versionPaginationCursor(StateMachineVersion version) {
        // Pagination sorts cursors ascending; invert both keys to keep the newest-first order.
        long creationMillis = (long) (version.getCreationDate() * 1000);
        return String.format(Locale.ROOT, "%020d:%010d",
                Long.MAX_VALUE - creationMillis, Integer.MAX_VALUE - version.getVersion());
    }

    public List<StateMachineVersion> listStateMachineVersions(String stateMachineArn) {
        // AWS returns InvalidArn for a non-existent state machine here — StateMachineDoesNotExist is
        // not one of ListStateMachineVersions' declared errors (Publish, which does declare it, keeps
        // using describeStateMachine).
        StateMachine sm = stateMachineStore.get(stateMachineArn)
                .orElseThrow(() -> new AwsException("InvalidArn",
                        "Invalid Arn: '" + stateMachineArn + "'", 400));
        // AWS lists versions newest first (descending by creationDate). creationDate is only
        // second-resolution, so tie-break on the version number (also descending) to keep the order
        // correct when several versions are published within the same second — otherwise the
        // Terraform provider can latch onto the wrong version ARN.
        List<StateMachineVersion> versions = new ArrayList<>();
        sm.getVersions().forEach(version -> versions.add(copyVersion(version)));
        versions.sort(Comparator
                .comparingDouble(StateMachineVersion::getCreationDate)
                .thenComparingInt(StateMachineVersion::getVersion)
                .reversed());
        // Defensive copy so callers can't mutate (or trip over concurrent mutation of) the stored list.
        return List.copyOf(versions);
    }

    // ── State machine aliases ───────────────────────────────────────────────

    public synchronized StateMachineAlias createStateMachineAlias(
            String name, String description, List<RoutingConfiguration> routingConfiguration) {
        validateStateMachineAliasName(name);
        validateAliasDescription(description);
        String stateMachineArn = validateRoutingConfiguration(routingConfiguration);
        String aliasArn = stateMachineArn + ":" + name;

        Optional<StateMachineAlias> existing = stateMachineAliasStore.get(aliasArn);
        if (existing.isPresent()) {
            StateMachineAlias alias = existing.get();
            if (Objects.equals(description, alias.getDescription())
                    && routingConfigurationsEqual(
                            routingConfiguration, alias.getRoutingConfiguration())) {
                return copyAlias(alias);
            }
            throw new AwsException(
                    "ConflictException", "State machine alias already exists: " + aliasArn, 409);
        }
        if (stateMachineAliasStore.scan(key -> key.startsWith(stateMachineArn + ":")).size()
                >= MAX_ALIASES_PER_STATE_MACHINE) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The state machine already has the maximum of " + MAX_ALIASES_PER_STATE_MACHINE
                            + " aliases.",
                    402);
        }

        StateMachineAlias alias = new StateMachineAlias();
        alias.setStateMachineAliasArn(aliasArn);
        alias.setStateMachineArn(stateMachineArn);
        alias.setName(name);
        alias.setDescription(description);
        alias.setRoutingConfiguration(copyRoutingConfiguration(routingConfiguration));
        stateMachineAliasStore.put(aliasArn, alias);
        return copyAlias(alias);
    }

    public StateMachineAlias describeStateMachineAlias(String aliasArn) {
        validateStateMachineAliasArn(aliasArn);
        return stateMachineAliasStore.get(aliasArn)
                .map(this::copyAlias)
                .orElseThrow(() -> new AwsException(
                        "ResourceNotFound", "State machine alias does not exist: " + aliasArn, 400));
    }

    public List<StateMachineAlias> listStateMachineAliases(String stateMachineArn) {
        return listStateMachineAliases(stateMachineArn, null, null).items();
    }

    public PaginatedResult<StateMachineAlias> listStateMachineAliases(
            String stateMachineArn, Integer maxResults, String nextToken) {
        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(stateMachineArn);
        String baseArn = qualifiedArn != null && qualifiedArn.isVersion()
                ? qualifiedArn.baseArn() : stateMachineArn;
        validateStateMachineArn(baseArn);
        if (stateMachineStore.get(baseArn).isEmpty()) {
            throw new AwsException(
                    "StateMachineDoesNotExist", "State machine does not exist: " + baseArn, 400);
        }

        List<StateMachineAlias> aliases = stateMachineAliasStore.scan(key -> key.startsWith(baseArn + ":"));
        if (qualifiedArn != null) {
            aliases.removeIf(alias -> alias.getRoutingConfiguration().stream()
                    .noneMatch(route -> stateMachineArn.equals(route.getStateMachineVersionArn())));
        }
        return Pagination.paginate(
                aliases.stream().map(this::copyAlias).toList(),
                StepFunctionsService::aliasPaginationCursor,
                maxResults,
                nextToken,
                100,
                1000,
                "ValidationException");
    }

    private static String aliasPaginationCursor(StateMachineAlias alias) {
        // ListStateMachineAliases is newest-first. Pagination sorts cursors ascending, so invert
        // the millisecond timestamp and use the ARN to make aliases created together deterministic.
        long creationMillis = (long) (alias.getCreationDate() * 1000);
        return String.format(Locale.ROOT, "%020d:%s",
                Long.MAX_VALUE - creationMillis, alias.getStateMachineAliasArn());
    }

    public synchronized StateMachineAlias updateStateMachineAlias(
            String aliasArn,
            String description,
            boolean descriptionProvided,
            List<RoutingConfiguration> routingConfiguration) {
        validateStateMachineAliasArn(aliasArn);
        if (!descriptionProvided && routingConfiguration == null) {
            throw new AwsException(
                    "MissingRequiredParameter",
                    "Either description or routingConfiguration must be specified.", 400);
        }
        if (descriptionProvided) {
            validateAliasDescription(description);
        }
        StateMachineAlias current = stateMachineAliasStore.get(aliasArn)
                .orElseThrow(() -> new AwsException(
                        "ResourceNotFound", "State machine alias does not exist: " + aliasArn, 400));
        if (routingConfiguration != null) {
            String stateMachineArn = validateRoutingConfiguration(routingConfiguration);
            if (!Objects.equals(current.getStateMachineArn(), stateMachineArn)) {
                throw new AwsException(
                        "ValidationException",
                        "Alias routes must reference versions of the same state machine.", 400);
            }
        }

        StateMachineAlias updated = copyAlias(current);
        if (descriptionProvided) {
            updated.setDescription(description);
        }
        if (routingConfiguration != null) {
            updated.setRoutingConfiguration(copyRoutingConfiguration(routingConfiguration));
        }
        updated.setUpdateDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
        stateMachineAliasStore.put(aliasArn, updated);
        return copyAlias(updated);
    }

    public synchronized void deleteStateMachineAlias(String aliasArn) {
        validateStateMachineAliasArn(aliasArn);
        if (stateMachineAliasStore.get(aliasArn).isEmpty()) {
            throw new AwsException(
                    "ResourceNotFound", "State machine alias does not exist: " + aliasArn, 400);
        }
        stateMachineAliasStore.delete(aliasArn);
    }

    public synchronized void deleteStateMachineVersion(String stateMachineVersionArn) {
        VersionArn parsed = parseVersionArn(stateMachineVersionArn);
        if (parsed == null) {
            return;
        }
        String baseArn = parsed.baseArn();
        boolean referencedByAlias = stateMachineAliasStore.scan(
                        key -> key.startsWith(baseArn + ":")).stream()
                .flatMap(alias -> alias.getRoutingConfiguration().stream())
                .anyMatch(route -> stateMachineVersionArn.equals(
                        route.getStateMachineVersionArn()));
        if (referencedByAlias) {
            throw new AwsException(
                    "ConflictException",
                    "State machine version is referenced by an alias: "
                            + stateMachineVersionArn,
                    409);
        }
        stateMachineStore.get(baseArn).ifPresent(current -> {
            StateMachine updated = copyStateMachine(current);
            updated.getVersions().removeIf(
                    version -> stateMachineVersionArn.equals(
                            version.getStateMachineVersionArn()));
            stateMachineStore.put(baseArn, updated);
        });
    }

    public void deleteStateMachine(String arn) {
        stateMachineStore.delete(arn);
        deleteStateMachineAliases(arn);
    }

    public synchronized boolean deleteStateMachineIfRevisionMatches(
            String arn, String expectedRevisionId) {
        Optional<StateMachine> existing = stateMachineStore.get(arn);
        if (existing.isEmpty()) {
            return false;
        }
        if (expectedRevisionId == null
                || !Objects.equals(expectedRevisionId, existing.get().getRevisionId())) {
            return false;
        }
        stateMachineStore.delete(arn);
        deleteStateMachineAliases(arn);
        return true;
    }

    private void deleteStateMachineAliases(String stateMachineArn) {
        for (StateMachineAlias alias : stateMachineAliasStore.scan(
                key -> key.startsWith(stateMachineArn + ":"))) {
            stateMachineAliasStore.delete(alias.getStateMachineAliasArn());
        }
    }

    // ──────────────────────────── Executions ────────────────────────────

    public Execution startExecution(String stateMachineArn, String name, String input, String region) {
        checkStartRequest("StartExecution", stateMachineArn, name);
        TestCaseSelection selection = splitTestCaseSuffix(stateMachineArn);
        boolean invalidName = hasInvalidExecutionNameCharacter(name) || hasNonXmlCharacter(name);
        String inputProblem = ExecutionInputs.problem(input);
        if (invalidName || inputProblem != null) {
            describeStateMachine(unqualifiedStateMachineArn(selection.stateMachineArn()));
            throw invalidName ? invalidExecutionName(name) : invalidExecutionInput(inputProblem);
        }
        ResolvedStateMachine resolved = resolveStateMachineForExecution(selection.stateMachineArn());
        StateMachine sm = resolved.stateMachine();
        MockedTestCase mockedTestCase = resolveMockedTestCase(sm, selection);
        String executionInput = input != null ? input : "{}";
        String execName = name != null ? name : UUID.randomUUID().toString();
        boolean express = "EXPRESS".equals(sm.getType());
        // An EXPRESS name is not unique on AWS: every start is its own execution that runs alongside
        // the others, so the ARN (which is also the execution-store key) carries a per-start id after
        // the name, under the express: namespace startSyncExecution already uses. A STANDARD execution
        // keeps the name-derived ARN whose uniqueness AWS enforces.
        String arn = express
                ? regionResolver.buildArn("states", region,
                        "express:" + sm.getName() + ":" + execName + ":" + UUID.randomUUID())
                : regionResolver.buildArn("states", region, "execution:" + sm.getName() + ":" + execName);

        // A repeated start encrypts nothing anew, so it is answered whatever its role may do by now.
        Optional<Execution> repeated = express ? Optional.empty() : repeatedStart(sm, arn, executionInput);
        if (repeated.isPresent()) {
            return repeated.get();
        }
        DataKeyRenewal dataKey = dataKeyRenewal(sm,
                express ? RoleUse.ASYNCHRONOUS_EXPRESS : RoleUse.STANDARD, "StartExecution");
        dataKey.request().run();

        Execution exec;
        ExecutionHistory history;
        synchronized (executionStartLock) {
            repeated = express ? Optional.empty() : repeatedStart(sm, arn, executionInput);
            if (repeated.isPresent()) {
                return repeated.get();
            }

            exec = new Execution();
            exec.setExecutionArn(arn);
            exec.setStateMachineArn(resolved.baseArn());
            exec.setStateMachineVersionArn(resolved.versionArn());
            exec.setStateMachineAliasArn(resolved.aliasArn());
            exec.setStartedConfiguration(startedConfiguration(sm));
            exec.setName(execName);
            exec.setInput(executionInput);
            exec.setStatus("RUNNING");
            if (!express) {
                exec.setCheckpoint(new ExecutionCheckpoint());
            }
            exec.setMockedTestCase(selection.testCaseName());
            history = executionHistory(exec, List.of());
            HistoryEvent startEvent = new HistoryEvent();
            startEvent.setId(1L);
            startEvent.setPreviousEventId(0L);
            startEvent.setType("ExecutionStarted");
            startEvent.setDetails(Map.of("input", executionInput,
                                         "roleArn", sm.getRoleArn() != null ? sm.getRoleArn() : "",
                                         "inputDetails", Map.of("truncated", false)));
            exec.setHistory(history);
            history.add(startEvent);
            executionStore.put(arn, exec);
            historyCache.put(arn, history);
        }

        LOG.infov("Started execution: {0}", arn);
        if (!express) {
            emitStatusChange(exec);
        }

        // The executor appends to this same history, so the cache entry put above is already the
        // finished history by the time this runs. The worker also lands here after StopExecution
        // aborted it; that ABORTED event is StopExecution's to emit, so it is not emitted twice.
        aslExecutor.executeAsync(sm, exec, history, mockedTestCase, dataKey, this::recordOutcome);

        return exec;
    }

    /** Stores an execution its worker is done with, and says so. */
    private void recordOutcome(Execution ended, List<HistoryEvent> history) {
        String arn = ended.getExecutionArn();
        synchronized (executionStartLock) {
            List<HistoryEvent> current = historyCache.get(arn);
            // One redriven while this worker was still inside a state goes on in another object.
            if (current == null || current == history) {
                executionStore.put(arn, ended);
            }
        }
        LOG.infov("Execution {0} completed with status {1}", arn, ended.getStatus());
        if (StepFunctionsEventPublisher.isStandard(ended) && !"ABORTED".equals(ended.getStatus())) {
            emitStatusChange(ended);
        }
    }

    /**
     * Runs a Standard execution that did not succeed again, from the state it ended in, and answers when it was
     * redriven. A {@code clientToken} that redrove it within the last 15 minutes redrives nothing and answers with the
     * date it was given then. The execution keeps its ARN, start date, input, history and the definition and role it
     * started with.
     */
    public double redriveExecution(String arn, String clientToken) {
        requireRedriveArn(arn);
        Execution exec;
        ExecutionHistory history;
        StateMachine ran;
        MockedTestCase mockedTestCase;
        synchronized (executionStartLock) {
            Execution prior = describeExecution(arn);
            long now = System.currentTimeMillis();
            Double repeated = clientToken == null ? null : prior.getRedriveTokens().get(clientToken);
            if (repeated != null && now - repeated * 1000 <= REDRIVE_TOKEN_LIFETIME.toMillis()) {
                return repeated;
            }
            synchronized (prior) {
                redriveProblem(prior).ifPresent(problem -> {
                    throw new AwsException("ExecutionNotRedrivable",
                            "Execution " + arn + " invalid for redrive as: " + problem, 400);
                });
                ran = describeStateMachineForExecution(arn);
                mockedTestCase = resolveMockedTestCase(ran,
                        new TestCaseSelection(prior.getStateMachineArn(), prior.getMockedTestCase()));
                exec = prior.redriven(EpochSeconds.fromMillis(now));
                history = executionHistory(exec, getExecutionHistory(arn));
            }
            rememberRedrive(exec, clientToken);
            HistoryEvent redrivenEvent = new HistoryEvent();
            redrivenEvent.setId(history.size() + 1L);
            redrivenEvent.setPreviousEventId((long) history.size());
            redrivenEvent.setTimestamp(exec.getRedriveDate());
            redrivenEvent.setType("ExecutionRedriven");
            redrivenEvent.setDetails(Map.of("redriveCount", exec.getRedriveCount()));
            exec.setHistory(history);
            history.add(redrivenEvent);
            // A task of the attempt that ended is no longer waited for, so its token answers nothing in this one.
            retireTasks(arn);
            executionStore.put(arn, exec);
            historyCache.put(arn, history);
        }
        LOG.infov("Redrove execution: {0}", arn);
        emitStatusChange(exec);
        aslExecutor.redriveAsync(ran, exec, history, mockedTestCase,
                dataKeyRenewal(ran, RoleUse.STANDARD, "RedriveExecution"), this::recordOutcome);
        return exec.getRedriveDate();
    }

    /**
     * Why {@code execution} cannot be redriven now, or empty when it can. Floci deletes a state machine at once, so
     * one that is gone stands for one AWS has in DELETING.
     */
    Optional<String> redriveProblem(Execution execution) {
        Optional<String> problem = RedriveEligibility.problem(execution, System.currentTimeMillis());
        if (problem.isPresent()) {
            return problem;
        }
        if (stateMachineStore.get(execution.getStateMachineArn()).isEmpty()) {
            return Optional.of("State machine is DELETING");
        }
        // Recorded before Floci kept what a redrive goes on from.
        return execution.getCheckpoint() == null
                ? Optional.of("Execution was started before the launch of RedriveExecution") : Optional.empty();
    }

    /** Keeps the date for the token: the API answers "for the last 10 client tokens used to successfully redrive". */
    private static void rememberRedrive(Execution exec, String clientToken) {
        if (clientToken == null) {
            return;
        }
        Map<String, Double> tokens = new LinkedHashMap<>(exec.getRedriveTokens());
        tokens.remove(clientToken);
        tokens.put(clientToken, exec.getRedriveDate());
        while (tokens.size() > REDRIVE_TOKENS_KEPT) {
            tokens.remove(tokens.keySet().iterator().next());
        }
        exec.setRedriveTokens(tokens);
    }

    private static void requireRedriveArn(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parseOrThrow(arn, () -> new AwsException("InvalidArn",
                "Invalid Arn: 'Invalid ARN prefix: " + arn + "'", 400));
        String type = parsed.resource().split(":", 2)[0];
        if (!"states".equals(parsed.service()) || !"execution".equals(type)) {
            throw new AwsException("InvalidArn",
                    "Invalid Arn: 'Resource type not valid in this context: " + type + "'", 400);
        }
    }

    /** The history {@code exec} goes on writing after {@code events}, storing the execution now and then. */
    private ExecutionHistory executionHistory(Execution exec, List<HistoryEvent> events) {
        return new ExecutionHistory(events, eventCount -> {
            if (eventCount % HISTORY_PERSIST_CHECKPOINT == 0) {
                executionStore.put(exec.getExecutionArn(), exec);
            }
        }, false);
    }

    /**
     * The execution a start under a name already taken returns. AWS idempotency (STANDARD only): the same name and
     * input while the original is still RUNNING returns the original execution as a success; a different input, or a
     * closed execution with that name, is a conflict. An EXPRESS start has no such name: its names are reusable and
     * each start gets its own ARN.
     */
    private Optional<Execution> repeatedStart(StateMachine stateMachine, String arn, String input) {
        Optional<Execution> existing = executionStore.get(arn);
        if (existing.isEmpty()) {
            return existing;
        }
        Execution prior = existing.get();
        // An execution saved before an absent input was stored as {} holds null.
        String priorInput = prior.getInput() != null ? prior.getInput() : "{}";
        if ("STANDARD".equals(stateMachine.getType())
                && "RUNNING".equals(prior.getStatus())
                && priorInput.equals(input)) {
            return existing;
        }
        throw new AwsException("ExecutionAlreadyExists", "Execution already exists: " + arn, 400);
    }

    /**
     * Runs an express state machine for {@code request}, which a task of another execution makes as the role
     * {@code roleArn}, calling {@code operation} as its resource names it: the role needs what the operation's caller
     * needs on the state machine's customer managed key.
     */
    Execution startSyncExecutionAsRole(String operation, String stateMachineArn, String name, String input,
                                       String region, JsonNode request, String roleArn) {
        return startSyncExecution(stateMachineArn, name, input, region,
                key -> keyAuthorizer.authorizeCallingRole(operation, request, roleArn, key));
    }

    /**
     * Runs an express state machine for a request, whose caller {@code keyCheck} checks on the customer managed key
     * of the state machine or version it runs, an alias's being the one this call is routed to, before it runs, and
     * then its execution role.
     */
    Execution startSyncExecution(String stateMachineArn, String name, String input, String region,
                                 Consumer<EncryptionKey> keyCheck) {
        checkStartRequest("StartSyncExecution", stateMachineArn, name);
        TestCaseSelection selection = splitTestCaseSuffix(stateMachineArn);
        if (selection.testCaseName() != null) {
            // Matches Step Functions Local, which rejects a test case suffix here.
            throw new AwsException("UnsupportedOperation",
                    "Service integration mocking is not supported for the StartSyncExecution operation.",
                    400);
        }
        boolean invalidName = hasInvalidExecutionNameCharacter(name);
        String inputProblem = ExecutionInputs.problem(input);
        if (invalidName || inputProblem != null) {
            validateStateMachineArn(unqualifiedStateMachineArn(stateMachineArn));
            throw invalidName ? invalidExecutionName(name) : invalidExecutionInput(inputProblem);
        }
        // A bare trailing '#' is not stripped on this operation: Step Functions Local looks up
        // the raw ARN and fails with StateMachineDoesNotExist, so Floci does the same.
        ResolvedStateMachine resolved = resolveStateMachineForExecution(stateMachineArn);
        StateMachine sm = resolved.stateMachine();
        if (!"EXPRESS".equals(sm.getType())) {
            throw new AwsException("StateMachineTypeNotSupported",
                    "StartSyncExecution is only supported for EXPRESS state machines", 400);
        }
        String executionInput = input != null ? input : "{}";
        DataKeyRenewal dataKey = dataKeyRenewal(sm, RoleUse.SYNCHRONOUS_EXPRESS, "StartSyncExecution");
        encryptionKey(sm).ifPresent(keyCheck);
        dataKey.request().run();

        String execName = name != null ? name : UUID.randomUUID().toString();
        // Real AWS express execution ARN format: express:<smName>:<startDate>:<execName>
        // where startDate is ISO-8601 UTC, e.g. 2024-01-15T10:30:00.123Z
        String startDate = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now());
        String arn = regionResolver.buildArn("states", region,
                "express:" + sm.getName() + ":" + startDate + ":" + execName);

        Execution exec = new Execution();
        exec.setExecutionArn(arn);
        exec.setStateMachineArn(resolved.baseArn());
        exec.setStateMachineVersionArn(resolved.versionArn());
        exec.setStateMachineAliasArn(resolved.aliasArn());
        exec.setName(execName);
        exec.setInput(executionInput);
        exec.setStatus("RUNNING");

        ArrayList<HistoryEvent> history = new ArrayList<>();
        HistoryEvent startEvent = new HistoryEvent();
        startEvent.setId(1L);
        startEvent.setPreviousEventId(0L);
        startEvent.setType("ExecutionStarted");
        startEvent.setDetails(Map.of("input", executionInput,
                                     "roleArn", sm.getRoleArn() != null ? sm.getRoleArn() : "",
                                     "inputDetails", Map.of("truncated", false)));
        history.add(startEvent);

        aslExecutor.executeSync(sm, exec, history, null, dataKey, (updatedExec, updatedHistory) -> {
            LOG.infov("Sync execution {0} completed with status {1}", updatedExec.getExecutionArn(), updatedExec.getStatus());
        });

        return exec;
    }

    private record TestCaseSelection(String stateMachineArn, String testCaseName) {
    }

    private record ResolvedStateMachine(
            StateMachine stateMachine, String baseArn, String versionArn, String aliasArn) {
    }

    private ResolvedStateMachine resolveStateMachineForExecution(String arn) {
        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(arn);
        if (qualifiedArn == null) {
            return new ResolvedStateMachine(describeStateMachine(arn), arn, null, null);
        }
        if (qualifiedArn.isVersion()) {
            return new ResolvedStateMachine(
                    describeStateMachine(arn), qualifiedArn.baseArn(), arn, null);
        }

        StateMachineAlias alias = stateMachineAliasStore.get(arn)
                .orElseThrow(() -> new AwsException(
                        "StateMachineDoesNotExist", "State machine does not exist", 400));
        int selection = ThreadLocalRandom.current().nextInt(100);
        int cumulativeWeight = 0;
        RoutingConfiguration selected = alias.getRoutingConfiguration()
                .get(alias.getRoutingConfiguration().size() - 1);
        for (RoutingConfiguration route : alias.getRoutingConfiguration()) {
            cumulativeWeight += route.getWeight();
            if (selection < cumulativeWeight) {
                selected = route;
                break;
            }
        }
        String versionArn = selected.getStateMachineVersionArn();
        return new ResolvedStateMachine(
                describeStateMachineVersion(alias.getStateMachineArn(), versionArn),
                alias.getStateMachineArn(), versionArn, arn);
    }

    /**
     * Splits the Step Functions Local mocked service integration suffix off a
     * {@code StartExecution} ARN: {@code <stateMachineArn>#<testCaseName>} selects the named
     * test case from the configured mock configuration file. A bare trailing {@code #} selects
     * no test case and the execution runs unmocked, matching Step Functions Local.
     */
    private static TestCaseSelection splitTestCaseSuffix(String stateMachineArn) {
        int separator = stateMachineArn != null ? stateMachineArn.indexOf('#') : -1;
        if (separator < 0) {
            return new TestCaseSelection(stateMachineArn, null);
        }
        String testCaseName = stateMachineArn.substring(separator + 1);
        return new TestCaseSelection(stateMachineArn.substring(0, separator),
                testCaseName.isBlank() ? null : testCaseName);
    }

    private MockedTestCase resolveMockedTestCase(StateMachine sm, TestCaseSelection selection) {
        if (selection.testCaseName() == null) {
            return null;
        }
        MockedTestCase mockedTestCase = mockLoader.requireTestCase(sm.getName(), selection.testCaseName());
        warnOnMockedStatesMissingFromDefinition(sm, mockedTestCase);
        return mockedTestCase;
    }

    private void warnOnMockedStatesMissingFromDefinition(StateMachine sm, MockedTestCase testCase) {
        try {
            HashSet<String> stateNames = new HashSet<>();
            collectStateNames(objectMapper.readTree(sm.getDefinition()), stateNames);
            for (String stateName : testCase.stateResponses().keySet()) {
                if (!stateNames.contains(stateName)) {
                    LOG.warnv("Mock test case {0} references state {1} which does not exist in state machine {2}",
                            testCase.testCaseName(), stateName, sm.getName());
                }
            }
        } catch (Exception e) {
            LOG.debugv("Could not check mocked state names for {0}: {1}", sm.getName(), e.getMessage());
        }
    }

    private static void collectStateNames(JsonNode node, Set<String> names) {
        if (node.isObject()) {
            JsonNode states = node.get("States");
            if (states != null && states.isObject()) {
                states.propertyNames().iterator().forEachRemaining(names::add);
            }
            node.forEach(child -> collectStateNames(child, names));
        } else if (node.isArray()) {
            node.forEach(child -> collectStateNames(child, names));
        }
    }

    public Execution describeExecution(String arn) {
        return executionStore.get(arn)
                .orElseThrow(() -> new AwsException("ExecutionDoesNotExist",
                        "Execution Does Not Exist: '" + arn + "'", 400));
    }

    /**
     * The state machine an execution ran: its definition, role and settings as they were when the
     * execution started, under the unqualified state machine ARN. An execution recorded before Floci
     * kept that snapshot is answered from the version it ran, or the state machine as it is now.
     */
    public StateMachine describeStateMachineForExecution(String executionArn) {
        Execution execution = describeExecution(executionArn);
        StateMachine described = executionConfiguration(execution)
                .map(this::startedConfiguration)
                .orElseThrow(() -> new AwsException("ExecutionDoesNotExist", "Execution does not exist", 400));
        described.setStateMachineArn(execution.getStateMachineArn());
        return described;
    }

    /**
     * The state machine {@code execution} ran ({@link #describeStateMachineForExecution}); empty for an execution
     * recorded before Floci kept it whose state machine or version is gone.
     */
    private Optional<StateMachine> executionConfiguration(Execution execution) {
        if (execution.getStartedConfiguration() != null) {
            return Optional.of(execution.getStartedConfiguration());
        }
        String recorded = execution.getStateMachineVersionArn() != null
                ? execution.getStateMachineVersionArn() : execution.getStateMachineArn();
        try {
            return Optional.of(describeStateMachine(recorded));
        } catch (AwsException e) {
            if (!"StateMachineDoesNotExist".equals(e.getErrorCode())) {
                throw e;
            }
            return Optional.empty();
        }
    }

    /**
     * The check of a request with no caller to decide, such as one CloudFormation makes: the key alone, which KMS
     * refuses whoever asks ({@link StepFunctionsKeyAuthorizer#requireUsable}).
     */
    private Consumer<EncryptionKey> keyUsable(String operation) {
        return key -> keyAuthorizer.requireUsable(operation, key);
    }

    /**
     * The customer managed key {@code stateMachine}'s data is encrypted with. A version's is bound to the ARN of the
     * state machine it was published from: PublishStateMachineVersion is none of the APIs the guide gives a KMS
     * permission, so publishing encrypts nothing anew, and data is decrypted with the context it was encrypted with.
     */
    Optional<EncryptionKey> encryptionKey(StateMachine stateMachine) {
        String arn = stateMachine.getStateMachineArn();
        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(arn);
        return EncryptionKey.of(stateMachine.getEncryptionConfiguration(),
                qualifiedArn == null ? arn : qualifiedArn.baseArn());
    }

    /**
     * The data key an execution of {@code stateMachine} asks KMS for as {@code use}: first as its start,
     * {@code operation}, then again each time the key's reuse period has passed. Each request checks the role and the
     * key the execution started with, whatever the state machine is updated to meanwhile.
     */
    private DataKeyRenewal dataKeyRenewal(StateMachine stateMachine, RoleUse use, String operation) {
        String roleArn = stateMachine.getRoleArn();
        return encryptionKey(stateMachine).map(key -> new DataKeyRenewal(
                dataKeyReusePeriod(stateMachine.getEncryptionConfiguration()),
                () -> requireRoleUse(roleArn, use, key, operation))).orElse(DataKeyRenewal.NONE);
    }

    /**
     * Checks the execution role {@code roleArn} for what {@code use} needs on {@code key}, then that KMS uses the key,
     * refusing {@code operation} otherwise.
     */
    private void requireRoleUse(String roleArn, RoleUse use, EncryptionKey key, String operation) {
        keyAuthorizer.authorizeRole(roleArn, use, key);
        keyAuthorizer.requireUsable(operation, key);
    }

    /**
     * The {@code kmsDataKeyReusePeriodSeconds} of {@code configuration}. The guide: "The value can range from 60-900
     * seconds. Default is 300 seconds."
     */
    private static Duration dataKeyReusePeriod(JsonNode configuration) {
        return Duration.ofSeconds(JsonNodes.asInt(configuration.path("kmsDataKeyReusePeriodSeconds"),
                DEFAULT_DATA_KEY_REUSE_SECONDS));
    }

    /** The customer managed key {@code execution}'s data is encrypted with: its state machine's when it started. */
    Optional<EncryptionKey> encryptionKey(Execution execution) {
        return executionConfiguration(execution).flatMap(ran ->
                EncryptionKey.of(ran.getEncryptionConfiguration(), execution.getStateMachineArn()));
    }

    /**
     * {@code configuration} naming its customer managed key by the key's ARN, which AWS stores and describes whichever
     * way a request names the key. An alias pointed at another key later so leaves the data on the key it was
     * encrypted with. A key KMS holds nothing under stays as it is named.
     */
    public JsonNode withKeyArn(JsonNode configuration, String region) {
        JsonNode stored = copyNode(configuration);
        EncryptionKey.keyId(stored)
                .flatMap(keyId -> kmsService.findKeyArnOfAccount(keyId, regionResolver.getAccountId(), region))
                .ifPresent(keyArn -> ((ObjectNode) stored).put("kmsKeyId", keyArn));
        return stored;
    }

    /**
     * What an execution keeps of the state machine it starts on. A machine never updated reports its
     * creation date as the update date.
     */
    private StateMachine startedConfiguration(StateMachine stateMachine) {
        StateMachine started = new StateMachine();
        started.setName(stateMachine.getName());
        started.setDefinition(stateMachine.getDefinition());
        started.setRoleArn(stateMachine.getRoleArn());
        started.setType(stateMachine.getType());
        started.setCreationDate(stateMachine.getCreationDate());
        started.setUpdateDate(stateMachine.getUpdateDate() != null
                ? stateMachine.getUpdateDate() : stateMachine.getCreationDate());
        started.setRevisionId(assignedRevisionId(stateMachine));
        started.setLoggingConfiguration(copyNode(stateMachine.getLoggingConfiguration()));
        started.setTracingConfiguration(copyNode(stateMachine.getTracingConfiguration()));
        started.setEncryptionConfiguration(copyNode(stateMachine.getEncryptionConfiguration()));
        return started;
    }

    public List<Execution> listExecutions(String stateMachineArn) {
        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(stateMachineArn);
        return executionStore.scan(k -> executionStore.get(k).map(execution -> {
            if (qualifiedArn == null) {
                return Objects.equals(execution.getStateMachineArn(), stateMachineArn);
            }
            return qualifiedArn.isVersion()
                    ? Objects.equals(execution.getStateMachineVersionArn(), stateMachineArn)
                    : Objects.equals(execution.getStateMachineAliasArn(), stateMachineArn);
        }).orElse(false));
    }

    /** ListExecutions declares InvalidArn, not DescribeStateMachine's InvalidName, for a malformed alias qualifier. */
    private void requireStateMachineForListing(String stateMachineArn, boolean hasRedriveFilter) {
        try {
            StateMachine machine = describeStateMachine(stateMachineArn);
            if (hasRedriveFilter) {
                throw new AwsException("ValidationException",
                        "RedriveFilter cannot be applied to ListExecutions call with StateMachine ARN", 400);
            }
            if ("EXPRESS".equals(machine.getType())) {
                throw new AwsException("StateMachineTypeNotSupported",
                        "This operation is not supported by this type of state machine", 400);
            }
        } catch (AwsException e) {
            if ("InvalidName".equals(e.getErrorCode())) {
                throw new AwsException("InvalidArn", "Invalid Arn: '" + stateMachineArn + "'", 400);
            }
            throw e;
        }
    }

    /** Returns a filtered, newest-first page of executions for the ListExecutions API. */
    public PaginatedResult<ExecutionSnapshot> listExecutions(String stateMachineArn, String statusFilter,
                                                              boolean hasRedriveFilter, Integer maxResults,
                                                              String nextToken) {
        if (stateMachineArn != null) {
            requireStateMachineForListing(stateMachineArn, hasRedriveFilter);
        }
        int pageSize = StepFunctionsPaging.pageSize(maxResults, nextToken, LIST_EXECUTIONS_MAX_TOKEN_LENGTH);
        List<ExecutionSnapshot> matching = listExecutions(stateMachineArn).stream()
                .map(execution -> new ExecutionSnapshot(execution, execution.getStatus()))
                .filter(snapshot -> statusFilter == null || statusFilter.equals(snapshot.status()))
                .toList();
        String scope = "states:executions:" + regionResolver.getAccountId() + ":" + stateMachineArn + ":"
                + (statusFilter == null ? "*" : statusFilter);
        String namespace = "states:executions:" + Base64Url.encode(
                Digests.sha256(scope.getBytes(StandardCharsets.UTF_8)));
        return Pagination.paginateExpiring(matching, StepFunctionsService::executionPaginationCursor,
                pageSize, nextToken, namespace, clock, LIST_EXECUTIONS_TOKEN_LIFETIME, listExecutionTokens,
                token -> new AwsException("InvalidToken", "Invalid nextToken.", 400));
    }

    public record ExecutionSnapshot(Execution execution, String status) {
    }

    /** Sorts newest executions first while keeping equal timestamps deterministic. */
    private static String executionPaginationCursor(ExecutionSnapshot snapshot) {
        Execution execution = snapshot.execution();
        Double stopDate = execution.getStopDate();
        double sortDate = "RUNNING".equals(snapshot.status()) || stopDate == null
                ? execution.getStartDate() : stopDate;
        long sortMillis = Math.round(sortDate * 1000.0);
        return String.format("%019d:%s", Long.MAX_VALUE - sortMillis, execution.getExecutionArn());
    }

    /**
     * Aborts a running execution. The caller's {@code error} and {@code cause} land on the
     * Execution itself, not only on the history event, so DescribeExecution reports them.
     * {@link #markAborted} carries the terminal write and the reasons it is made under the
     * Execution's own monitor. An error or cause written on a running execution is encrypted with its customer
     * managed key, which KMS must then use ({@link StepFunctionsKeyAuthorizer#requireUsable}); a stop carrying neither,
     * or one of an execution that has ended, writes nothing and uses none.
     */
    public void stopExecution(String arn, String cause, String error) {
        stopExecution(arn, cause, error, keyUsable("StopExecution"));
    }

    /**
     * Ends the child of a {@code .sync} task whose parent ended first, as Step Functions itself does, with no caller
     * whose request needs the key: a child whose key KMS refuses ends all the same, as the guide has "any related
     * running executions" of a disabled key fail.
     */
    void stopChildExecution(String arn, String cause) {
        stopExecution(arn, cause, null, UNCHECKED_KEY);
    }

    private void stopExecution(String arn, String cause, String error, Consumer<EncryptionKey> keyCheck) {
        Execution exec = describeExecution(arn);
        if (carriesData(cause, error) && running(exec)) {
            encryptionKey(exec).ifPresent(keyCheck);
        }
        // One step to a redrive, which otherwise could find its own new attempt stored over and its Map runs ended.
        synchronized (executionStartLock) {
            if (!markAborted(arn, exec, error, cause)) {
                return;
            }
            executionStore.put(arn, exec);
            activeMapRuns.values().stream().filter(run -> arn.equals(run.executionArn()))
                    .forEach(run -> closeMapRun(run, ActiveMapRun.ABORTED));
            retireTasks(arn);
        }
        if (StepFunctionsEventPublisher.isStandard(exec)) {
            emitStatusChange(exec);
        }
    }

    /** Ends every task {@code arn} waits on, whose tokens then answer nothing. */
    private void retireTasks(String arn) {
        List<PendingTask> stoppedTasks = new ArrayList<>();
        List<QueuedActivityTask> queuedTasks = new ArrayList<>();
        synchronized (this) {
            Set<String> tokens = pendingTokensByExecution.remove(arn);
            if (tokens != null) {
                for (String token : tokens) {
                    PendingTask task = pendingTaskTokens.get(token);
                    if (task == null || !arn.equals(task.executionArn()) || task.result() != null) {
                        continue;
                    }
                    PendingTask stopped = task.withResult(
                            new TaskResult(null, new AslExecutor.ExecutionAbortedException()));
                    pendingTaskTokens.put(token, stopped);
                    stoppedTasks.add(stopped);
                    QueuedActivityTask queued = queuedActivityTasks.remove(token);
                    if (queued != null) {
                        queuedTasks.add(queued);
                    }
                }
            }
        }
        queuedTasks.forEach(this::removeRetiredActivityTask);
        stoppedTasks.forEach(task -> task.result().complete(task.future()));
    }

    /** The execution's status change event, without its data when a customer managed key encrypts it. */
    private void emitStatusChange(Execution execution) {
        eventPublisher.emitStatusChange(execution, encryptionKey(execution).isPresent());
    }

    /**
     * Retires the executions a restart abandoned: they came back from storage as RUNNING with no
     * worker behind them, and their only other writers, the worker and StopExecution, are gone.
     * Called once at startup, before any request is served, so it takes no lock beyond the one
     * {@link #markAborted} takes on each Execution.
     *
     * <p>Scans every account and writes each execution back under the account that owns it: startup
     * has no request context, so the account-scoped accessors would silently cover only the
     * configured default account.
     *
     * <p>Aborts with no error and no cause, the shape AWS returns for StopExecution called without
     * them: the status is the whole report. The WARN below is where the reason lives.
     */
    public void abortAbandonedExecutions() {
        int abandonedCount = 0;
        for (AccountAwareStorageBackend.AccountEntry<Execution> entry
                : executionStore.scanAllAccountEntries(key -> true)) {
            if (!markAborted(entry.key(), entry.value(), null, null)) {
                continue;
            }
            executionStore.putForAccount(entry.accountId(), entry.key(), entry.value());
            abandonedCount++;
        }
        if (abandonedCount > 0) {
            LOG.warnv("Aborted {0} Step Functions execution(s) left RUNNING by a restart",
                    abandonedCount);
        }
        for (AccountAwareStorageBackend.AccountEntry<MapRun> entry : mapRunStore.scanAllAccountEntries(key -> true)) {
            MapRun run = entry.value();
            if (ActiveMapRun.RUNNING.equals(run.getStatus())) {
                run.end(ActiveMapRun.ABORTED);
                mapRunStore.putForAccount(entry.accountId(), entry.key(), run);
            }
        }
    }

    /**
     * Writes the terminal ABORTED status on a running execution and seals the history filed under
     * {@code arn}, returning false when the execution is already terminal. The key is the caller's
     * because it is the one GetExecutionHistory looks the history up by: StopExecution has the ARN
     * it was called with, the startup sweep has the storage key the entry came under. Persisting
     * the execution is the caller's too, because StopExecution writes it under the caller's account
     * and the sweep writes it under the account that owns the entry.
     *
     * <p>The worker thread may still be inside a state when StopExecution runs. It shares this
     * Execution instance and reads the status published here, so the writes are made under the same
     * monitor the worker's terminal write takes: ABORTED is the status that stands.
     *
     * <p>ExecutionAborted seals the history for the same reason: the worker still has the state it
     * is inside left to record, and those events belong to an execution the caller has already been
     * told is finished.
     */
    private static boolean running(Execution execution) {
        synchronized (execution) {
            return "RUNNING".equals(execution.getStatus());
        }
    }

    private boolean markAborted(String arn, Execution exec, String error, String cause) {
        synchronized (exec) {
            if (!"RUNNING".equals(exec.getStatus())) {
                return false;
            }
            exec.setError(error);
            exec.setCause(cause);
            exec.setStopDate(EpochSeconds.fromMillis(System.currentTimeMillis()));
            Map<String, Object> details = new HashMap<>();
            if (error != null) {
                details.put("error", error);
            }
            if (cause != null) {
                details.put("cause", cause);
            }
            // A restart can leave a RUNNING execution without its worker and token future. Preserve all
            // persisted events, then append the terminal event that explains the deterministic recovery.
            ExecutionHistory history = historyCache.computeIfAbsent(arn,
                    key -> new ExecutionHistory(exec.getHistory(), () -> { }, false));
            exec.setHistory(history);
            history.sealWith("ExecutionAborted", details);
            // Copied once the history takes no more, so a redrive goes on from the last state it says was exited.
            if (exec.getCheckpoint() != null) {
                exec.setCheckpoint(exec.getCheckpoint().frozen());
            }
            exec.setStatus("ABORTED");
        }
        return true;
    }

    public List<HistoryEvent> getExecutionHistory(String arn) {
        Execution exec = describeExecution(arn);
        return historyCache.computeIfAbsent(arn,
                key -> new ExecutionHistory(exec.getHistory(), () -> { }, isTerminal(exec.getStatus())));
    }

    private static boolean isTerminal(String status) {
        return !"RUNNING".equals(status);
    }

    /**
     * The history of one execution, appended to by the worker thread running the state machine and
     * by the thread serving StopExecution. Sealing it with the terminal event is what makes that
     * event the last one: the worker is still inside a state when the abort lands, and the events
     * it has left to record belong to an execution the caller has already been told is finished.
     *
     * <p>The seal is enforced in {@link #add}, the one way the worker appends. {@code addAll} does
     * not route through it, so a bulk append would write past the seal; nothing does one today.
     */
    static final class ExecutionHistory extends ArrayList<HistoryEvent> {

        private static final long serialVersionUID = 1L;

        private final IntConsumer onAppend;
        private boolean sealed;

        ExecutionHistory() {
            this(eventCount -> { });
        }

        ExecutionHistory(Runnable onAppend) {
            this(eventCount -> onAppend.run());
        }

        ExecutionHistory(IntConsumer onAppend) {
            this.onAppend = onAppend;
        }

        ExecutionHistory(List<HistoryEvent> events, Runnable onAppend, boolean sealed) {
            this(events, eventCount -> onAppend.run(), sealed);
        }

        ExecutionHistory(List<HistoryEvent> events, IntConsumer onAppend, boolean sealed) {
            super(events != null ? events : List.of());
            this.onAppend = onAppend;
            this.sealed = sealed;
        }

        @Override
        public synchronized boolean add(HistoryEvent event) {
            if (sealed) {
                return false;
            }
            boolean added = super.add(event);
            if (added) {
                onAppend.accept(size());
            }
            return added;
        }

        /** Appends the terminal event, numbered from the end of the history, and takes no more. */
        synchronized void sealWith(String terminalEventType, Map<String, Object> details) {
            HistoryEvent terminalEvent = new HistoryEvent();
            terminalEvent.setId(size() + 1L);
            terminalEvent.setPreviousEventId((long) size());
            terminalEvent.setType(terminalEventType);
            terminalEvent.setDetails(details);
            add(terminalEvent);
            sealed = true;
        }
    }

    // ──────────────────────────── Activities ────────────────────────────

    public Activity createActivity(String name, String region, Map<String, String> tags) {
        return createActivity(name, region, tags, null);
    }

    /**
     * Creates an activity encrypted as {@code encryptionConfiguration} gives, in the API's shape, checking a customer
     * managed key the way CreateActivity does.
     */
    public Activity createActivity(String name, String region, Map<String, String> tags,
                                   JsonNode encryptionConfiguration) {
        return createActivity(name, region, tags, encryptionConfiguration, keyUsable("CreateActivity"));
    }

    /**
     * Creates an activity for a request, whose caller {@code keyCheck} checks on the customer managed key it is
     * encrypted with, where it has one, before anything is created.
     */
    Activity createActivity(String name, String region, Map<String, String> tags, JsonNode encryptionConfiguration,
                            Consumer<EncryptionKey> keyCheck) {
        String arn = regionResolver.buildArn("states", region, "activity:" + name);
        JsonNode storedEncryptionConfiguration = null;
        if (encryptionConfiguration != null) {
            validateEncryptionConfiguration(encryptionConfiguration);
            storedEncryptionConfiguration = withKeyArn(encryptionConfiguration, region);
            EncryptionKey.of(storedEncryptionConfiguration, arn).ifPresent(keyCheck);
        }
        Activity activity = new Activity();
        activity.setActivityArn(arn);
        activity.setName(name);
        activity.setEncryptionConfiguration(storedEncryptionConfiguration);
        if (tags != null && !tags.isEmpty()) {
            activity.getTags().putAll(tags);
        }
        synchronized (this) {
            if (activityStore.get(arn).isPresent()) {
                throw new AwsException("ActivityAlreadyExists", "Activity already exists: " + arn, 400);
            }
            if (EncryptionKey.of(storedEncryptionConfiguration, arn).isPresent()) {
                // Tasks scheduled while no activity had the ARN were checked on no key, so its workers get none of them.
                removeActivityQueue(arn);
            }
            activityStore.put(arn, activity);
        }
        LOG.infov("Created activity: {0}", arn);
        return activity;
    }

    public Activity describeActivity(String arn) {
        return activityStore.get(arn)
                .orElseThrow(() -> new AwsException("ActivityDoesNotExist", "Activity does not exist: " + arn, 400));
    }

    public List<Activity> listActivities(String region) {
        return activityStore.scan(k -> isInRegion(k, region) && k.contains(":activity:"));
    }

    public PaginatedResult<Activity> listActivities(String region, Integer maxResults, String nextToken) {
        int pageSize = StepFunctionsPaging.pageSize(maxResults, nextToken);
        return Pagination.paginate(listActivities(region), Activity::getActivityArn, pageSize, nextToken,
                "states:activities:" + region,
                token -> new AwsException("InvalidToken", "Invalid nextToken.", 400));
    }

    public void deleteActivity(String arn) {
        // With the queue, so an activity made again under the ARN never takes over the one a worker is polling.
        synchronized (this) {
            activityStore.delete(arn);
            removeActivityQueue(arn);
        }
    }

    /** Drops the tasks queued under an activity's ARN; the caller holds the lock. */
    private void removeActivityQueue(String activityArn) {
        BlockingQueue<ActivityTask> removed = activityQueues.remove(activityArn);
        if (removed != null) {
            queuedActivityTasks.entrySet().removeIf(entry -> entry.getValue().queue() == removed);
        }
    }

    /**
     * Long-poll: blocks up to 60 seconds waiting for a task to be enqueued for this activity.
     * Returns null if no task arrives within the timeout.
     */
    public ActivityTask getActivityTask(String activityArn, String workerName) {
        return getActivityTask(activityArn, workerName, UNCHECKED_KEY);
    }

    /**
     * As {@link #getActivityTask(String, String)} for a request, whose caller {@code keyCheck} checks on the customer
     * managed key of the activity whose queue it polls, before it polls: a worker refused the key takes no task, and
     * one polling an activity deleted and made again since gets none of the new one's.
     */
    ActivityTask getActivityTask(String activityArn, String workerName, Consumer<EncryptionKey> keyCheck) {
        Activity activity;
        BlockingQueue<ActivityTask> queue;
        synchronized (this) {
            activity = describeActivity(activityArn);
            queue = activityQueues.computeIfAbsent(activityArn, k -> new LinkedBlockingQueue<>());
        }
        EncryptionKey.of(activity.getEncryptionConfiguration(), activityArn).ifPresent(keyCheck);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        try {
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return null;
                }
                ActivityTask task = queue.poll(remaining, TimeUnit.NANOSECONDS);
                if (task == null) {
                    return null;
                }
                synchronized (this) {
                    QueuedActivityTask queued = queuedActivityTasks.get(task.getTaskToken());
                    if (queued == null || queued.task() != task) {
                        continue;
                    }
                    queuedActivityTasks.remove(task.getTaskToken());
                    PendingTask pending = pendingTaskTokens.get(task.getTaskToken());
                    if (pending != null && pending.result() == null && activityArn.equals(pending.resourceArn())
                            && executionStillRunning(pending.accountId(), pending.executionArn())) {
                        long pickedUpAt = System.nanoTime();
                        taskHeartbeatNanos.put(task.getTaskToken(), pickedUpAt);
                        pending.activityPickup().complete(pickedUpAt);
                        return task;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private boolean executionStillRunning(String accountId, String executionArn) {
        if (executionArn == null || executionStore == null) {
            return true;
        }
        Optional<Execution> execution = AccountAwareStorageBackend.getInAccount(executionStore,
                accountId, executionArn);
        if (execution.isEmpty()) {
            return false;
        }
        synchronized (execution.get()) {
            return "RUNNING".equals(execution.get().getStatus());
        }
    }

    public void enqueueActivityTask(String activityArn, String taskToken, String input) {
        enqueueActivityTask(activityArn, taskToken, input, UNCHECKED_KEY);
    }

    /**
     * Schedules a task of an execution run as {@code roleArn} for the activity's workers, once the role and KMS are
     * checked on the customer managed key the activity is encrypted with.
     *
     * @throws AwsException {@code KmsAccessDeniedException} when the role may not use the key, and
     *         {@code KmsInvalidStateException} when KMS does not use it; nothing is scheduled
     */
    void enqueueActivityTask(String activityArn, String taskToken, String input, String roleArn) {
        enqueueActivityTask(activityArn, taskToken, input,
                key -> requireRoleUse(roleArn, RoleUse.ACTIVITY_TASK, key, "ScheduleActivityTask"));
    }

    /** The check runs outside the lock, and again where the activity was made again under another key meanwhile. */
    private void enqueueActivityTask(String activityArn, String taskToken, String input,
                                     Consumer<EncryptionKey> keyCheck) {
        EncryptionKey checked;
        do {
            checked = activityKey(activityArn);
            if (checked != null) {
                keyCheck.accept(checked);
            }
        } while (!enqueueActivityTaskUnder(checked, activityArn, taskToken, input));
    }

    /** The customer managed key the activity's data is encrypted with; null for none. */
    private EncryptionKey activityKey(String activityArn) {
        return activityStore.get(activityArn)
                .flatMap(activity -> EncryptionKey.of(activity.getEncryptionConfiguration(), activityArn))
                .orElse(null);
    }

    /** Queues a task unless its token is settled or queued; false, queuing nothing, when the key is no longer this. */
    private boolean enqueueActivityTaskUnder(EncryptionKey checkedKey, String activityArn, String taskToken,
                                             String input) {
        synchronized (this) {
            if (!Objects.equals(activityKey(activityArn), checkedKey)) {
                return false;
            }
            PendingTask pending = pendingTaskTokens.get(taskToken);
            if (pending == null || pending.result() != null || !activityArn.equals(pending.resourceArn())) {
                return true;
            }
            if (queuedActivityTasks.containsKey(taskToken)) {
                return true;
            }
            BlockingQueue<ActivityTask> queue = activityQueues.computeIfAbsent(activityArn,
                    k -> new LinkedBlockingQueue<>());
            ActivityTask task = new ActivityTask(taskToken, input);
            queue.add(task);
            queuedActivityTasks.put(taskToken, new QueuedActivityTask(queue, task));
            return true;
        }
    }

    public CompletableFuture<JsonNode> registerPendingToken(String token, String accountId, String resourceArn) {
        return registerPendingToken(token, accountId, resourceArn, null);
    }

    public CompletableFuture<JsonNode> registerPendingToken(String token, String accountId,
                                                            String resourceArn, String executionArn) {
        Objects.requireNonNull(accountId);
        QualifiedStateMachineArn qualified = parseQualifiedStateMachineArn(Objects.requireNonNull(resourceArn));
        String authorizationArn = qualified == null ? resourceArn : qualified.baseArn();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        CompletableFuture<Long> activityPickup = AwsArnUtils.isArnFor(authorizationArn, "states")
                && AwsArnUtils.parse(authorizationArn).resource().startsWith("activity:")
                ? new CompletableFuture<>() : null;
        synchronized (this) {
            if (tokenResetsInProgress == 0) {
                if (!executionStillRunning(accountId, executionArn)) {
                    future.completeExceptionally(new AslExecutor.ExecutionAbortedException());
                    return future;
                }
                PendingTask previous = pendingTaskTokens.put(token,
                        new PendingTask(accountId, authorizationArn, executionArn, future, activityPickup, null));
                unindexPendingToken(token, previous);
                if (executionArn != null) {
                    pendingTokensByExecution.computeIfAbsent(executionArn, key -> new HashSet<>()).add(token);
                }
                taskHeartbeatNanos.put(token, System.nanoTime());
                return future;
            }
        }
        future.completeExceptionally(new AslExecutor.FailStateException("States.TaskFailed", "StepFunctionsService cleared"));
        return future;
    }

    /** Completed when GetActivityTask selects this token for a worker. */
    CompletableFuture<Long> activityPickup(String token) {
        synchronized (this) {
            PendingTask pending = pendingTaskTokens.get(token);
            return pending != null ? pending.activityPickup() : null;
        }
    }

    @Override
    public String namespace() {
        return "states";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if (!Set.of("activity", "statemachine").contains(type)) {
            return Optional.empty();
        }
        // The token selects one of the table's two resource kinds. Both lookups return that same ARN,
        // so the reader deduplicates it without synthesizing a wildcard for the other kind.
        return Optional.of(callbackResourceArn(names.size() == 1 ? names.getFirst() : null,
                regionResolver.getAccountId(), region));
    }

    /**
     * AWS authorizes activity callbacks on the activity and integration callbacks on the state machine.
     * Retain that resource after completion so authorized retries still reach TaskTimedOut.
     */
    public String callbackResourceArn(String token, String callerAccountId) {
        return callbackResourceArn(token, callerAccountId, regionResolver.getRegion());
    }

    private synchronized String callbackResourceArn(String token, String callerAccountId, String region) {
        PendingTask pending = token == null ? null : pendingTaskTokens.get(token);
        if (pending != null) {
            requireTokenScope(pending.accountId(), pending.resourceArn(), callerAccountId, region);
            return pending.resourceArn();
        }
        ClosedTask closed = token == null ? null : closedTaskTokens.get(token);
        if (closed != null && System.nanoTime() - closed.closedAtNanos() < CLOSED_TOKEN_RETENTION_NANOS) {
            requireTokenScope(closed.accountId(), closed.resourceArn(), callerAccountId, region);
            return closed.resourceArn();
        }
        throw new AwsException("InvalidToken", "Invalid Token: 'Invalid token'", 400);
    }

    /**
     * When the token last showed progress: registration for a callback task, pickup for an
     * Activity task, then every SendTaskHeartbeat. A closed token reads as having just reported,
     * so a result already claimed is never failed on a heartbeat gap.
     */
    public long lastTaskHeartbeatNanos(String taskToken) {
        Long reportedAt = taskToken != null ? taskHeartbeatNanos.get(taskToken) : null;
        return reportedAt != null ? reportedAt : System.nanoTime();
    }

    enum TokenTimeout { NONE, CLAIMED, EXECUTION, TASK, HEARTBEAT }

    /** Selects an expired clock and closes its token under the callback and heartbeat lock. */
    TokenWait expirePendingToken(String taskToken, long now, long executionDeadlineNanos,
                                long timeoutDeadlineNanos, int heartbeatSeconds) {
        TokenTimeout expired;
        QueuedActivityTask queued;
        synchronized (this) {
            PendingTask pending = pendingTaskTokens.get(taskToken);
            if (pending == null) {
                return new TokenWait(TokenTimeout.TASK, null);
            }
            if (pending.result() != null) {
                return new TokenWait(TokenTimeout.CLAIMED, pending.result());
            }
            if (now >= executionDeadlineNanos) {
                expired = TokenTimeout.EXECUTION;
            } else if ((pending.activityPickup() == null || pending.activityPickup().isDone())
                    && now >= timeoutDeadlineNanos) {
                expired = TokenTimeout.TASK;
            } else if (heartbeatSeconds > 0
                    && (pending.activityPickup() == null || pending.activityPickup().isDone())
                    && now >= lastTaskHeartbeatNanos(taskToken)
                    + TimeUnit.SECONDS.toNanos(heartbeatSeconds)) {
                expired = TokenTimeout.HEARTBEAT;
            } else {
                return new TokenWait(TokenTimeout.NONE, null);
            }
            queued = retirePendingTokenLocked(taskToken);
        }
        removeRetiredActivityTask(queued);
        return new TokenWait(expired, null);
    }

    /** Retires a token when its task stops waiting, including timeout and resource failure. */
    public void discardPendingToken(String taskToken) {
        QueuedActivityTask queued;
        synchronized (this) {
            queued = retirePendingTokenLocked(taskToken);
        }
        removeRetiredActivityTask(queued);
    }

    private QueuedActivityTask retirePendingTokenLocked(String taskToken) {
        if (taskToken == null) {
            return null;
        }
        PendingTask pending = pendingTaskTokens.remove(taskToken);
        unindexPendingToken(taskToken, pending);
        taskHeartbeatNanos.remove(taskToken);
        QueuedActivityTask queued = queuedActivityTasks.remove(taskToken);
        if (pending != null) {
            rememberClosed(taskToken, pending);
        }
        return queued;
    }

    private void unindexPendingToken(String token, PendingTask pending) {
        if (pending == null || pending.executionArn() == null) {
            return;
        }
        Set<String> tokens = pendingTokensByExecution.get(pending.executionArn());
        if (tokens != null) {
            tokens.remove(token);
            if (tokens.isEmpty()) {
                pendingTokensByExecution.remove(pending.executionArn());
            }
        }
    }

    private void removeRetiredActivityTask(QueuedActivityTask queued) {
        if (queued != null) {
            queued.queue().remove(queued.task());
        }
    }

    private void rememberClosed(String token, PendingTask pending) {
        long now = System.nanoTime();
        closedTaskTokens.entrySet().removeIf(entry -> now - entry.getValue().closedAtNanos()
                >= CLOSED_TOKEN_RETENTION_NANOS);
        closedTaskTokens.put(token, new ClosedTask(pending.accountId(), pending.resourceArn(), now));
        while (closedTaskTokens.size() > MAX_CLOSED_TOKENS) {
            closedTaskTokens.remove(closedTaskTokens.keySet().iterator().next());
        }
    }

    private PendingTask requirePendingTask(String token) {
        String accountId = regionResolver.getAccountId();
        PendingTask pending = token == null ? null : pendingTaskTokens.get(token);
        if (pending != null) {
            requireTokenScope(pending.accountId(), pending.resourceArn(), accountId, regionResolver.getRegion());
            if (pending.result() != null
                    || !executionStillRunning(pending.accountId(), pending.executionArn())) {
                throw new AwsException("TaskTimedOut", "The associated task has already been closed.", 400);
            }
            return pending;
        }
        ClosedTask closed = token == null ? null : closedTaskTokens.get(token);
        if (closed != null && System.nanoTime() - closed.closedAtNanos() >= CLOSED_TOKEN_RETENTION_NANOS) {
            closedTaskTokens.remove(token);
            closed = null;
        }
        if (closed != null) {
            requireTokenScope(closed.accountId(), closed.resourceArn(), accountId, regionResolver.getRegion());
            throw new AwsException("TaskTimedOut", "The associated task has already been closed.", 400);
        }
        throw new AwsException("InvalidToken", "Invalid Token: 'Invalid token'", 400);
    }

    private void requireTokenScope(String owner, String resourceArn, String caller, String region) {
        if (!owner.equals(caller)) {
            throw new AwsException("AccessDeniedException", "Not authorized to access this resource.", 400);
        }
        if (!AwsArnUtils.isArnFor(resourceArn, "states") || !AwsArnUtils.parse(resourceArn).region().equals(region)) {
            throw new AwsException("InvalidToken", "Invalid Token: 'Invalid token'", 400);
        }
    }

    CompletableFuture<JsonNode> claimPendingTask(String token, TaskResult result) {
        synchronized (this) {
            PendingTask pending = requirePendingTask(token);
            pendingTaskTokens.put(token, pending.withResult(result));
            unindexPendingToken(token, pending);
            taskHeartbeatNanos.remove(token);
            rememberClosed(token, pending);
            return pending.future();
        }
    }

    /** Claims an owned callback exactly once; completion runs outside the token lock. */
    public boolean sendTaskSuccess(String taskToken, String output) {
        JsonNode result;
        PendingTask pending;
        synchronized (this) {
            pending = requirePendingTask(taskToken);
        }
        try {
            result = objectMapper.readTree(output);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new AwsException("InvalidOutput", "Output is not valid JSON.", 400);
        }
        if (result == null || result.isMissingNode()) {
            throw new AwsException("InvalidOutput", "Output is not valid JSON.", 400);
        }
        requireUsableKey(pending, "SendTaskSuccess");
        TaskResult completion = new TaskResult(result, null);
        CompletableFuture<JsonNode> future = claimPendingTask(taskToken, completion);
        completion.complete(future);
        return true;
    }

    /**
     * Fails a task. An error or cause is encrypted with the execution's customer managed key, which KMS must then use;
     * a failure carrying neither, or an empty cause, uses none.
     */
    public boolean sendTaskFailure(String taskToken, String cause, String error) {
        if (carriesData(cause, error)) {
            PendingTask pending;
            synchronized (this) {
                pending = requirePendingTask(taskToken);
            }
            requireUsableKey(pending, "SendTaskFailure");
        }
        TaskResult completion = new TaskResult(null, new AslExecutor.FailStateException(error, cause));
        CompletableFuture<JsonNode> future = claimPendingTask(taskToken, completion);
        completion.complete(future);
        return true;
    }

    private static boolean carriesData(String cause, String error) {
        return error != null || (cause != null && !cause.isEmpty());
    }

    /**
     * Refuses {@code operation}, which writes a task's result into the history of the execution {@code pending} belongs
     * to, when KMS refuses that execution's customer managed key: the history "will be encrypted with the key applied
     * to the State Machine".
     */
    private void requireUsableKey(PendingTask pending, String operation) {
        if (pending.executionArn() == null || executionStore == null) {
            return;
        }
        AccountAwareStorageBackend.getInAccount(executionStore, pending.accountId(), pending.executionArn())
                .flatMap(this::encryptionKey).ifPresent(key -> keyAuthorizer.requireUsable(operation, key));
    }

    /** A foreign, closed or unknown token cannot refresh a task's heartbeat. */
    public synchronized void sendTaskHeartbeat(String taskToken) {
        requirePendingTask(taskToken);
        taskHeartbeatNanos.put(taskToken, System.nanoTime());
    }

    // ──────────────────────────── Map runs ────────────────────────────

    /**
     * Records a Map run that starts, which {@link #completeMapRun} or {@link #closeMapRun} ends. The run of an
     * execution that a reset took away is not recorded, and that of one stopped meanwhile is aborted at once.
     */
    void openMapRun(ActiveMapRun run) {
        activeMapRuns.compute(run.mapRunArn(), (arn, none) -> {
            // Read in here: a reset forgets the histories before the active runs, and wipes the stores after both.
            if (forgotten(run.executionArn())) {
                return null;
            }
            mapRunStore.put(arn, run.running());
            return run;
        });
        // A stop writes the execution before it looks for the active runs, so it either finds this one or shows here.
        if (run.executionArn() != null
                && executionStore.get(run.executionArn()).filter(execution -> !running(execution)).isPresent()) {
            closeMapRun(run, ActiveMapRun.ABORTED);
        }
    }

    /** Whether a reset took the execution away. One of {@code StartSyncExecution} is never kept, so it cannot tell. */
    private boolean forgotten(String executionArn) {
        return executionArn != null && !historyCache.containsKey(executionArn)
                && AwsArnUtils.parse(executionArn).resource().startsWith("execution:");
    }

    /**
     * Ends a Map run as {@code SUCCEEDED}, or answers why it fails when more items have failed than it tolerates by
     * now, and leaves it open. No {@link #updateMapRun} comes between the two.
     */
    String completeMapRun(ActiveMapRun completed) {
        AtomicReference<String> exceeded = new AtomicReference<>();
        activeMapRuns.computeIfPresent(completed.mapRunArn(), (arn, run) -> {
            if (run != completed) {
                return run;
            }
            exceeded.set(run.progress().exceededTolerance());
            if (exceeded.get() != null) {
                return run;
            }
            mapRunStore.put(arn, run.ended(ActiveMapRun.SUCCEEDED));
            return null;
        });
        return exceeded.get();
    }

    /**
     * Ends a Map run as {@code status}, unless it has ended already. Its record stays, so {@code DescribeMapRun} can
     * still report it once the execution that opened it is over. Reconciliation state machines read those counters
     * from a later state, or from a later execution altogether, so the run has to outlive the Map that produced it.
     */
    void closeMapRun(ActiveMapRun closed, String status) {
        activeMapRuns.computeIfPresent(closed.mapRunArn(), (arn, run) -> {
            // A redrive opens the same run again, which the attempt it follows no longer ends.
            if (run != closed) {
                return run;
            }
            mapRunStore.put(arn, run.ended(status));
            return null;
        });
    }

    public MapRun describeMapRun(String mapRunArn) {
        MapRun recorded = requireMapRun(mapRunArn);
        ActiveMapRun active = activeMapRuns.get(mapRunArn);
        if (active != null) {
            return active.running();
        }
        // Read again: a run that was in progress may have ended since.
        return ActiveMapRun.RUNNING.equals(recorded.getStatus()) ? requireMapRun(mapRunArn) : recorded;
    }

    private MapRun requireMapRun(String mapRunArn) {
        return mapRunStore.get(mapRunArn)
                .orElseThrow(() -> new AwsException("ResourceNotFound",
                        "Resource not found: '" + mapRunArn + "'", 400));
    }

    /** The Map runs of an execution, in the order they started. */
    public PaginatedResult<MapRun> listMapRuns(String executionArn, Integer maxResults, String nextToken) {
        requireArnOf(executionArn, "execution:");
        int pageSize = StepFunctionsPaging.pageSize(maxResults, nextToken);
        describeExecution(executionArn);
        List<MapRun> runs = mapRunStore.scan(key -> true).stream()
                .filter(run -> executionArn.equals(run.getExecutionArn())).toList();
        return Pagination.paginate(runs, StepFunctionsService::mapRunPaginationCursor, pageSize, nextToken,
                "states:map-runs:" + executionArn,
                token -> new AwsException("InvalidToken", "Invalid nextToken.", 400));
    }

    private static String mapRunPaginationCursor(MapRun run) {
        return String.format("%019d:%s", Math.round(run.getStartDate() * 1000.0), run.getMapRunArn());
    }

    /**
     * Changes the settings that are not null of a Map run in progress. The run follows them at once: a higher
     * concurrency starts more items, a lower one starts none until enough have ended, and a tolerance the failed items
     * already exceed fails the run.
     */
    public void updateMapRun(String mapRunArn, Integer maxConcurrency, Long toleratedFailureCount,
                             BigDecimal toleratedFailurePercentage) {
        if (maxConcurrency == null && toleratedFailureCount == null && toleratedFailurePercentage == null) {
            throw new AwsException("ValidationException", "Either the max concurrency, the tolerated failure count, "
                    + "or the tolerated failure percentage must be specified", 400,
                    Map.of("reason", "MISSING_REQUIRED_PARAMETER"));
        }
        requireArnOf(mapRunArn, "mapRun:");
        requireMapRun(mapRunArn);
        ActiveMapRun updated = activeMapRuns.computeIfPresent(mapRunArn, (arn, run) -> {
            run.progress().update(maxConcurrency, toleratedFailureCount, toleratedFailurePercentage);
            mapRunStore.put(arn, run.running());
            return run;
        });
        if (updated == null) {
            throw new AwsException("ValidationException", "Cannot update completed MapRun " + mapRunArn, 400,
                    Map.of("reason", "CANNOT_UPDATE_COMPLETED_MAP_RUN"));
        }
    }

    private static void requireArnOf(String arn, String resourcePrefix) {
        Supplier<AwsException> invalid = () -> new AwsException("InvalidArn", "Invalid Arn: '" + arn + "'", 400);
        AwsArnUtils.Arn parsed = AwsArnUtils.parseOrThrow(arn, invalid);
        if (!"states".equals(parsed.service()) || !parsed.resource().startsWith(resourcePrefix)) {
            throw invalid.get();
        }
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> listTags(String arn) {
        Optional<StateMachine> sm = stateMachineStore.get(arn);
        if (sm.isPresent()) {
            return sm.get().getTags();
        }
        Optional<Activity> activity = activityStore.get(arn);
        if (activity.isPresent()) {
            return activity.get().getTags();
        }
        throw new AwsException("ResourceNotFound", "Resource not found: " + arn, 400);
    }

    /**
     * Puts a new tag map in place of the state machine's or the activity's, never changing one in place, so a reader
     * copying it, as {@link #storedTags} does on every request IAM checks, sees one whole set; under the service's lock
     * the other state machine writes take, so an update copying the state machine does not lose a tag.
     */
    public synchronized void tagResource(String arn, Map<String, String> tags) {
        Optional<StateMachine> smOpt = stateMachineStore.get(arn);
        if (smOpt.isPresent()) {
            StateMachine sm = smOpt.get();
            Map<String, String> next = new HashMap<>(sm.getTags());
            next.putAll(tags);
            sm.setTags(next);
            stateMachineStore.put(arn, sm);
            return;
        }
        Optional<Activity> actOpt = activityStore.get(arn);
        if (actOpt.isPresent()) {
            Activity activity = actOpt.get();
            Map<String, String> next = new HashMap<>(activity.getTags());
            next.putAll(tags);
            activity.setTags(next);
            activityStore.put(arn, activity);
            return;
        }
        throw new AwsException("ResourceNotFound", "Resource not found: " + arn, 400);
    }

    /** As {@link #tagResource}, without the keys. */
    public synchronized void untagResource(String arn, List<String> tagKeys) {
        Optional<StateMachine> smOpt = stateMachineStore.get(arn);
        if (smOpt.isPresent()) {
            StateMachine sm = smOpt.get();
            Map<String, String> next = new HashMap<>(sm.getTags());
            tagKeys.forEach(next::remove);
            sm.setTags(next);
            stateMachineStore.put(arn, sm);
            return;
        }
        Optional<Activity> actOpt = activityStore.get(arn);
        if (actOpt.isPresent()) {
            Activity activity = actOpt.get();
            Map<String, String> next = new HashMap<>(activity.getTags());
            tagKeys.forEach(next::remove);
            activity.setTags(next);
            activityStore.put(arn, activity);
            return;
        }
        throw new AwsException("ResourceNotFound", "Resource not found: " + arn, 400);
    }

    /**
     * The tags of the state machine or the activity stored under {@code arn} in the account and Region it names, read
     * in place and matched on the whole ARN; a version and an execution have their state machine's, as all versions
     * of a state machine share its tags and its executions inherit them, and an alias has none. Empty for an ARN
     * naming nothing stored.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "states")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String resource = parsed.resource();
        if (resource.startsWith("activity:")) {
            return AccountAwareStorageBackend.readInAccount(activityStore, account, arn)
                    .map(activity -> Map.copyOf(activity.getTags()))
                    .orElse(Map.of());
        }
        if (resource.startsWith("execution:")) {
            return AccountAwareStorageBackend.readInAccount(executionStore, account, arn)
                    .map(execution -> stateMachineTags(account, execution.getStateMachineArn(), null))
                    .orElse(Map.of());
        }
        String[] stateMachine = resource.split(":", -1);
        if (!"stateMachine".equals(stateMachine[0]) || stateMachine.length < 2 || stateMachine.length > 3) {
            return Map.of();
        }
        if (stateMachine.length == 2) {
            return stateMachineTags(account, arn, null);
        }
        return stateMachine[2].matches("[0-9]+")
                ? stateMachineTags(account, arn.substring(0, arn.lastIndexOf(':')), arn)
                : Map.of();
    }

    /** The tags of the state machine stored under {@code arn} in the account, when it holds {@code version} if one. */
    private Map<String, String> stateMachineTags(String account, String arn, String version) {
        Optional<StateMachine> stored = AccountAwareStorageBackend.readInAccount(stateMachineStore, account, arn);
        if (stored.isEmpty() || version != null && !holdsVersion(stored.get(), version)) {
            return Map.of();
        }
        return Map.copyOf(stored.get().getTags());
    }

    private synchronized boolean holdsVersion(StateMachine stateMachine, String versionArn) {
        return stateMachine.getVersions().stream()
                .anyMatch(published -> versionArn.equals(published.getStateMachineVersionArn()));
    }

    public synchronized void replaceStateMachineTags(String arn, Map<String, String> tags) {
        StateMachine current = stateMachineStore.get(arn)
                .orElseThrow(() -> new AwsException(
                        "StateMachineDoesNotExist", "State machine does not exist: " + arn, 400));
        StateMachine updated = copyStateMachine(current);
        updated.setTags(new HashMap<>(tags != null ? tags : Map.of()));
        stateMachineStore.put(arn, updated);
    }

    private StateMachineVersion addVersion(StateMachine stateMachine, String description) {
        if (stateMachine.getVersions().size() >= MAX_VERSIONS_PER_STATE_MACHINE) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The state machine already has the maximum of " + MAX_VERSIONS_PER_STATE_MACHINE
                            + " published versions.",
                    402);
        }
        int next = stateMachine.getVersionCounter() + 1;
        stateMachine.setVersionCounter(next);
        StateMachineVersion version = new StateMachineVersion(
                stateMachine.getStateMachineArn() + ":" + next,
                next,
                EpochSeconds.fromMillis(System.currentTimeMillis()));
        version.setDescription(description);
        version.setName(stateMachine.getName());
        version.setDefinition(stateMachine.getDefinition());
        version.setRoleArn(stateMachine.getRoleArn());
        version.setType(stateMachine.getType());
        version.setStatus(stateMachine.getStatus());
        version.setRevisionId(stateMachine.getRevisionId());
        version.setLoggingConfiguration(copyNode(stateMachine.getLoggingConfiguration()));
        version.setTracingConfiguration(copyNode(stateMachine.getTracingConfiguration()));
        version.setEncryptionConfiguration(copyNode(stateMachine.getEncryptionConfiguration()));
        stateMachine.getVersions().add(version);
        return copyVersion(version);
    }

    private StateMachine copyStateMachine(StateMachine source) {
        StateMachine copy = new StateMachine();
        copy.setStateMachineArn(source.getStateMachineArn());
        copy.setName(source.getName());
        copy.setDefinition(source.getDefinition());
        copy.setRoleArn(source.getRoleArn());
        copy.setType(source.getType());
        copy.setStatus(source.getStatus());
        copy.setCreationDate(source.getCreationDate());
        copy.setUpdateDate(source.getUpdateDate());
        copy.setRevisionId(source.getRevisionId());
        copy.setDescription(source.getDescription());
        copy.setLoggingConfiguration(source.getLoggingConfiguration() != null
                ? copyNode(source.getLoggingConfiguration()) : defaultLoggingConfiguration());
        copy.setTracingConfiguration(source.getTracingConfiguration() != null
                ? copyNode(source.getTracingConfiguration()) : defaultTracingConfiguration());
        copy.setEncryptionConfiguration(source.getEncryptionConfiguration() != null
                ? copyNode(source.getEncryptionConfiguration()) : defaultEncryptionConfiguration());
        copy.setTags(new HashMap<>(source.getTags() != null ? source.getTags() : Map.of()));
        copy.setCreationVersionArn(source.getCreationVersionArn());
        copy.setCreationVersionDescription(source.getCreationVersionDescription());
        copy.setVersionCounter(source.getVersionCounter());
        List<StateMachineVersion> versions = new ArrayList<>();
        for (StateMachineVersion version :
                source.getVersions() != null ? source.getVersions() : List.<StateMachineVersion>of()) {
            versions.add(copyVersion(version));
        }
        copy.setVersions(versions);
        return copy;
    }

    private boolean isIdempotentCreateRequest(
            StateMachine existing,
            String definition,
            String type,
            JsonNode loggingConfiguration,
            JsonNode tracingConfiguration,
            JsonNode encryptionConfiguration,
            boolean publish,
            String versionDescription) {
        return Objects.equals(existing.getDefinition(), definition)
                && Objects.equals(existing.getType(), type)
                && Objects.equals(existing.getLoggingConfiguration(), loggingConfiguration)
                && Objects.equals(existing.getTracingConfiguration(), tracingConfiguration)
                // One stored by an earlier version may name its key by its id or an alias.
                && Objects.equals(
                        withKeyArn(existing.getEncryptionConfiguration(),
                                AwsArnUtils.parse(existing.getStateMachineArn()).region()),
                        encryptionConfiguration)
                && (existing.getCreationVersionArn() != null) == publish
                && Objects.equals(
                        existing.getCreationVersionDescription(),
                        versionDescription);
    }

    private StateMachineVersion creationVersion(StateMachine stateMachine) {
        if (stateMachine.getCreationVersionArn() == null) {
            return null;
        }
        return stateMachine.getVersions().stream()
                .filter(version -> Objects.equals(
                        stateMachine.getCreationVersionArn(),
                        version.getStateMachineVersionArn()))
                .findFirst()
                .map(this::copyVersion)
                .orElseGet(() -> new StateMachineVersion(
                        stateMachine.getCreationVersionArn(),
                        1,
                        stateMachine.getCreationDate()));
    }

    private StateMachine stateMachineFromVersion(
            StateMachine current, StateMachineVersion version) {
        StateMachine described = new StateMachine();
        described.setStateMachineArn(version.getStateMachineVersionArn());
        described.setName(version.getName() != null ? version.getName() : current.getName());
        described.setDefinition(version.getDefinition() != null
                ? version.getDefinition() : current.getDefinition());
        described.setRoleArn(version.getRoleArn() != null
                ? version.getRoleArn() : current.getRoleArn());
        described.setType(version.getType() != null ? version.getType() : current.getType());
        described.setStatus(version.getStatus() != null
                ? version.getStatus() : current.getStatus());
        described.setCreationDate(version.getCreationDate());
        described.setRevisionId(version.getRevisionId() != null
                ? version.getRevisionId() : current.getRevisionId());
        described.setDescription(version.getDescription());
        described.setLoggingConfiguration(version.getLoggingConfiguration() != null
                ? copyNode(version.getLoggingConfiguration())
                : copyNode(current.getLoggingConfiguration()));
        described.setTracingConfiguration(version.getTracingConfiguration() != null
                ? copyNode(version.getTracingConfiguration())
                : copyNode(current.getTracingConfiguration()));
        described.setEncryptionConfiguration(version.getEncryptionConfiguration() != null
                ? copyNode(version.getEncryptionConfiguration())
                : copyNode(current.getEncryptionConfiguration()));
        return described;
    }

    private StateMachineVersion copyVersion(StateMachineVersion source) {
        StateMachineVersion copy = new StateMachineVersion(
                source.getStateMachineVersionArn(),
                source.getVersion(),
                source.getCreationDate());
        copy.setDescription(source.getDescription());
        copy.setName(source.getName());
        copy.setDefinition(source.getDefinition());
        copy.setRoleArn(source.getRoleArn());
        copy.setType(source.getType());
        copy.setStatus(source.getStatus());
        copy.setRevisionId(source.getRevisionId());
        copy.setLoggingConfiguration(copyNode(source.getLoggingConfiguration()));
        copy.setTracingConfiguration(copyNode(source.getTracingConfiguration()));
        copy.setEncryptionConfiguration(copyNode(source.getEncryptionConfiguration()));
        return copy;
    }

    private StateMachineAlias copyAlias(StateMachineAlias source) {
        StateMachineAlias copy = new StateMachineAlias();
        copy.setStateMachineAliasArn(source.getStateMachineAliasArn());
        copy.setStateMachineArn(source.getStateMachineArn());
        copy.setName(source.getName());
        copy.setDescription(source.getDescription());
        copy.setRoutingConfiguration(copyRoutingConfiguration(
                source.getRoutingConfiguration()));
        copy.setCreationDate(source.getCreationDate());
        copy.setUpdateDate(source.getUpdateDate());
        return copy;
    }

    private static List<RoutingConfiguration> copyRoutingConfiguration(
            List<RoutingConfiguration> routingConfiguration) {
        List<RoutingConfiguration> copy = new ArrayList<>();
        for (RoutingConfiguration route : routingConfiguration) {
            copy.add(new RoutingConfiguration(
                    route.getStateMachineVersionArn(), route.getWeight()));
        }
        return copy;
    }

    private static boolean routingConfigurationsEqual(
            List<RoutingConfiguration> left, List<RoutingConfiguration> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int index = 0; index < left.size(); index++) {
            RoutingConfiguration leftRoute = left.get(index);
            RoutingConfiguration rightRoute = right.get(index);
            if (leftRoute.getWeight() != rightRoute.getWeight()
                    || !Objects.equals(
                            leftRoute.getStateMachineVersionArn(),
                            rightRoute.getStateMachineVersionArn())) {
                return false;
            }
        }
        return true;
    }

    private String validateRoutingConfiguration(
            List<RoutingConfiguration> routingConfiguration) {
        if (routingConfiguration == null
                || routingConfiguration.isEmpty()
                || routingConfiguration.size() > 2) {
            throw new AwsException(
                    "ValidationException",
                    "routingConfiguration must contain one or two version targets.", 400);
        }

        String baseArn = null;
        int totalWeight = 0;
        Set<String> versionArns = new HashSet<>();
        for (RoutingConfiguration route : routingConfiguration) {
            if (route == null || route.getStateMachineVersionArn() == null) {
                throw new AwsException(
                        "ValidationException",
                        "Each routingConfiguration entry must contain a stateMachineVersionArn.",
                        400);
            }
            VersionArn versionArn = parseVersionArn(route.getStateMachineVersionArn());
            if (versionArn == null) {
                throw new AwsException(
                        "InvalidArn",
                        "Invalid state machine version ARN: "
                                + route.getStateMachineVersionArn(),
                        400);
            }
            if (!versionArns.add(route.getStateMachineVersionArn())) {
                throw new AwsException(
                        "ValidationException",
                        "routingConfiguration cannot contain a version more than once.", 400);
            }
            if (baseArn == null) {
                baseArn = versionArn.baseArn();
            } else if (!baseArn.equals(versionArn.baseArn())) {
                throw new AwsException(
                        "ValidationException",
                        "Alias routes must reference versions of the same state machine.", 400);
            }
            if (route.getWeight() < 0 || route.getWeight() > 100) {
                throw new AwsException(
                        "ValidationException", "Alias routing weights must be between 0 and 100.",
                        400);
            }
            totalWeight += route.getWeight();
            StateMachine stateMachine = stateMachineStore.get(versionArn.baseArn())
                    .orElseThrow(() -> new AwsException(
                            "ResourceNotFound",
                            "State machine version does not exist: "
                                    + route.getStateMachineVersionArn(),
                            400));
            boolean versionExists = stateMachine.getVersions().stream()
                    .anyMatch(version -> route.getStateMachineVersionArn().equals(
                            version.getStateMachineVersionArn()));
            if (!versionExists) {
                throw new AwsException(
                        "ResourceNotFound",
                        "State machine version does not exist: "
                                + route.getStateMachineVersionArn(),
                        400);
            }
        }
        if (totalWeight != 100) {
            throw new AwsException(
                    "ValidationException", "Alias routing weights must add up to 100.", 400);
        }
        return baseArn;
    }

    private static final String STATE_MACHINE_RESOURCE = "stateMachine";

    private record QualifiedStateMachineArn(String baseArn, String qualifier) {
        private boolean isVersion() {
            return qualifier.chars().allMatch(Character::isDigit);
        }
    }

    private record VersionArn(String baseArn, int version) {
    }

    /**
     * Splits either a version or alias ARN into the unqualified state-machine ARN and qualifier.
     * A Distributed Map ARN uses {@code /label}, not a third colon segment, and is deliberately
     * left to the operation-specific validation that returns AWS's {@code ValidationException}.
     */
    private static QualifiedStateMachineArn parseQualifiedStateMachineArn(String arn) {
        if (arn == null) {
            return null;
        }
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String[] segments = parsed.resource().split(":", -1);
        if (!"states".equals(parsed.service())
                || segments.length != 3
                || !STATE_MACHINE_RESOURCE.equals(segments[0])
                || segments[1].isEmpty()
                || segments[2].isEmpty()) {
            return null;
        }
        return new QualifiedStateMachineArn(
                arn.substring(0, arn.length() - segments[2].length() - 1), segments[2]);
    }

    private static String unqualifiedStateMachineArn(String arn) {
        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(arn);
        return qualifiedArn != null ? qualifiedArn.baseArn() : arn;
    }

    /**
     * Splits a state machine <em>version</em> ARN into its base ARN and version number, or returns
     * {@code null} when {@code arn} is not one.
     *
     * <p>Decided by the shape of the resource, not by whether the tail happens to be digits. A
     * state machine ARN is {@code stateMachine:<name>} and a version ARN is
     * {@code stateMachine:<name>:<version>}, so the segment count settles it. Digits are legal in
     * a state machine name, and reading the tail alone meant a machine named {@code 2024} was
     * taken apart into version 2024 of a nameless ARN, which the caller then rejected as
     * InvalidArn: an existing state machine that could not be described.
     */
    private static VersionArn parseVersionArn(String arn) {
        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(arn);
        if (qualifiedArn == null || !qualifiedArn.isVersion()) {
            return null;
        }
        try {
            return new VersionArn(
                    qualifiedArn.baseArn(), Integer.parseInt(qualifiedArn.qualifier()));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static JsonNode copyNode(JsonNode node) {
        return node == null ? null : node.deepCopy();
    }

    private JsonNode defaultLoggingConfiguration() {
        ObjectNode configuration = objectMapper.createObjectNode();
        configuration.put("level", "OFF");
        configuration.put("includeExecutionData", false);
        configuration.putArray("destinations");
        return configuration;
    }

    private JsonNode defaultTracingConfiguration() {
        return objectMapper.createObjectNode().put("enabled", false);
    }

    private JsonNode defaultEncryptionConfiguration() {
        return objectMapper.createObjectNode().put("type", "AWS_OWNED_KEY");
    }

    // ──────────────────────────── Validation ────────────────────────────

    public record Diagnostic(String severity, String code, String message, String location) {}
    public record ValidationResult(boolean valid, List<Diagnostic> diagnostics, boolean truncated) {}

    private static final int MAX_DEFINITION_LENGTH = 1_048_576;
    private static final int MAX_ARN_LENGTH = 256;
    private static final int MAX_VERSION_DESCRIPTION_LENGTH = 256;
    private static final int MAX_VERSIONS_PER_STATE_MACHINE = 1000;
    private static final int MAX_ALIASES_PER_STATE_MACHINE = 100;
    private static final String INVALID_STATE_MACHINE_NAME_CHARACTERS =
            "<>[]{}?*\"#%\\^|~`$&,;:/";
    private static final Set<String> STATE_TYPES = Set.of(
            "Pass", "Task", "Choice", "Wait", "Succeed", "Fail", "Parallel", "Map");
    private static final String PARSE_ERROR_MARKER = "INVALID_JSON_DESCRIPTION:";
    private static final String UNSUPPORTED_JSONATA_MARKER = "UNSUPPORTED_JSONATA_EXPRESSION:";
    // The diagnostics whose location AWS does not compose from the offending field name: the
    // QueryLanguage compatibility family, which it points at the state, and the QueryLanguage enum
    // error, which it points at the field. Every other schema error has "/<field>" appended to the
    // state path, so these travel with their message already composed and their own location.
    private static final String EXPLICIT_LOCATION_MARKER = "EXPLICIT_LOCATION:";
    private static final String MISSING_END_STATE_MARKER = "MISSING_END_STATE:";
    private static final String UNREACHABLE_STATE_MARKER = "UNREACHABLE_STATE:";
    // Payload is "<value><SOH><location>", shared by every marker that must carry structured data
    // (a state name, a JSONata parser message) past its flat-string marker without re-parsing free
    // text; SOH cannot appear in a state name or in JSONata parser output.
    private static final String DANGLING_TARGET_MARKER = "DANGLING_TARGET:";
    private static final char MARKER_PAYLOAD_SEPARATOR = '\u0001';
    private static final String INVALID_JSONATA_MARKER = "INVALID_JSONATA_EXPRESSION:";

    // Parse the structured location out of validator flat error strings,
    // which currently encode it as "...field 'X' ... at /States/Y".
    // AWS's published Diagnostic.location format is "/States/<StateName>/<FieldName>".
    private static final Pattern FIELD_PATTERN = Pattern.compile("field '([^']+)'");
    private static final Pattern LOCATION_SUFFIX_PATTERN = Pattern.compile(" at (/States/\\S+)$");
    // The JSONata errors already carry the full AWS location, state names with spaces included,
    // so their suffix is read with its own pattern rather than the whitespace-delimited one.
    private static final Pattern JSONATA_LOCATION_SUFFIX_PATTERN = Pattern.compile(" at (/States/.+)$");

    /**
     * Exposes the existing ASL validator as a public, non-throwing API for
     * AWS {@code ValidateStateMachineDefinition}. Errors are returned as
     * diagnostics rather than thrown; no state machine is created. Mirrors
     * the wire shape of the AWS API.
     */
    public ValidationResult validateStateMachineDefinition(String definition, String type,
                                                           String severity, Integer maxResults) {
        if (definition == null || definition.isBlank()) {
            throw new AwsException("ValidationException", "definition is required.", 400);
        }
        if (definition.length() > MAX_DEFINITION_LENGTH) {
            throw new AwsException("ValidationException",
                    "definition exceeds maximum length of " + MAX_DEFINITION_LENGTH + " characters.", 400);
        }
        if (maxResults != null && (maxResults < 0 || maxResults > 100)) {
            throw new AwsException("ValidationException",
                    "maxResults must be between 0 and 100.", 400);
        }
        if (severity != null && !severity.isBlank()
                && !"ERROR".equals(severity) && !"WARNING".equals(severity)) {
            throw new AwsException("ValidationException",
                    "severity must be ERROR or WARNING.", 400);
        }
        if (type != null && !type.isBlank()
                && !"STANDARD".equals(type) && !"EXPRESS".equals(type)) {
            throw new AwsException("ValidationException",
                    "type must be STANDARD or EXPRESS.", 400);
        }
        // Per AWS spec: maxResults=0 (or absent/null) → use default of 100.
        // Out-of-range values are rejected above; no clamping needed here.
        int cap = (maxResults == null || maxResults == 0) ? 100 : maxResults;
        List<String> errors = collectValidationErrors(definition);
        List<Diagnostic> all = errors.stream()
                .map(StepFunctionsService::toDiagnostic)
                .toList();

        // Apply the severity filter per spec: ERROR (the default) returns only
        // error diagnostics; WARNING returns both warnings and errors. Floci's
        // validator only emits ERROR today so the filter is currently a no-op,
        // but it's wired now so adding warning-level checks later doesn't break
        // the contract for callers who passed severity=ERROR.
        String effectiveSeverity = severity == null || severity.isBlank() ? "ERROR" : severity;
        List<Diagnostic> filtered = "WARNING".equals(effectiveSeverity)
                ? all
                : all.stream().filter(d -> "ERROR".equals(d.severity())).toList();

        boolean truncated = filtered.size() > cap;
        List<Diagnostic> page = truncated ? filtered.subList(0, cap) : filtered;
        // valid == "no ERROR-level diagnostics". Floci only produces ERRORs today;
        // explicit check future-proofs us when warnings are added.
        boolean valid = page.stream().noneMatch(d -> "ERROR".equals(d.severity()));
        return new ValidationResult(valid, page, truncated);
    }

    private static Diagnostic toDiagnostic(String error) {
        // null location when there's no specific location to point to — handler omits the
        // field from the response in that case, matching AWS's "optional" semantics.
        if (error.startsWith(PARSE_ERROR_MARKER)) {
            return new Diagnostic("ERROR", "INVALID_JSON_DESCRIPTION",
                    error.substring(PARSE_ERROR_MARKER.length()).trim(), null);
        }
        if (error.startsWith(UNSUPPORTED_JSONATA_MARKER)) {
            return toJsonataDiagnostic("UNSUPPORTED_JSONATA_EXPRESSION",
                    error.substring(UNSUPPORTED_JSONATA_MARKER.length()).trim());
        }
        if (error.startsWith(INVALID_JSONATA_MARKER)) {
            String payload = error.substring(INVALID_JSONATA_MARKER.length());
            int separator = payload.indexOf(MARKER_PAYLOAD_SEPARATOR);
            return new Diagnostic("ERROR", "INVALID_JSONATA_EXPRESSION",
                    payload.substring(0, separator), payload.substring(separator + 1));
        }
        if (error.startsWith(EXPLICIT_LOCATION_MARKER)) {
            String payload = error.substring(EXPLICIT_LOCATION_MARKER.length());
            int separator = payload.indexOf(MARKER_PAYLOAD_SEPARATOR);
            return new Diagnostic("ERROR", "SCHEMA_VALIDATION_FAILED",
                    payload.substring(0, separator), payload.substring(separator + 1));
        }
        if (error.equals(MISSING_END_STATE_MARKER)) {
            return new Diagnostic("ERROR", "MISSING_END_STATE", "Workflow has no terminal state", null);
        }
        if (error.startsWith(UNREACHABLE_STATE_MARKER)) {
            String payload = error.substring(UNREACHABLE_STATE_MARKER.length());
            int separator = payload.indexOf(MARKER_PAYLOAD_SEPARATOR);
            return new Diagnostic("ERROR", "MISSING_TRANSITION_TARGET",
                    "State \"" + payload.substring(0, separator) + "\" is not reachable.",
                    payload.substring(separator + 1));
        }
        if (error.startsWith(DANGLING_TARGET_MARKER)) {
            String payload = error.substring(DANGLING_TARGET_MARKER.length());
            int separator = payload.indexOf(MARKER_PAYLOAD_SEPARATOR);
            return new Diagnostic("ERROR", "MISSING_TRANSITION_TARGET",
                    "Missing 'Next' target: " + payload.substring(0, separator),
                    payload.substring(separator + 1));
        }
        String message = error;
        String location = null;
        Matcher locM = LOCATION_SUFFIX_PATTERN.matcher(message);
        Matcher fieldM = FIELD_PATTERN.matcher(message);
        if (locM.find() && fieldM.find()) {
            // Build the structured location and strip the redundant suffix
            // from the message, matching AWS's wire format.
            location = locM.group(1);
            String field = fieldM.group(1);
            if (!location.endsWith("/" + field)) {
                location = location + "/" + field;
            }
            message = message.substring(0, locM.start()).trim();
        }
        return new Diagnostic("ERROR", "SCHEMA_VALIDATION_FAILED", message, location);
    }

    private static Diagnostic toJsonataDiagnostic(String code, String message) {
        Matcher locationMatcher = JSONATA_LOCATION_SUFFIX_PATTERN.matcher(message);
        if (!locationMatcher.find()) {
            return new Diagnostic("ERROR", code, message, null);
        }
        return new Diagnostic("ERROR", code,
                message.substring(0, locationMatcher.start()).trim(), locationMatcher.group(1));
    }

    private void checkStartRequest(String operation, String stateMachineArn, String name) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("stateMachineArn", stateMachineArn);
        request.put("name", name);
        StepFunctionsRequestShapes.checkStart(operation, request);
    }

    private static boolean hasInvalidExecutionNameCharacter(String name) {
        return name != null && name.codePoints().anyMatch(codePoint ->
                codePoint == ' ' || isReservedNameCodePoint(codePoint));
    }

    private static boolean isReservedNameCodePoint(int codePoint) {
        return Character.isISOControl(codePoint) || INVALID_STATE_MACHINE_NAME_CHARACTERS.indexOf(codePoint) >= 0;
    }

    /** On AWS only StartExecution refuses these. StartSyncExecution accepts them. */
    private static boolean hasNonXmlCharacter(String name) {
        return name != null && name.codePoints().anyMatch(codePoint ->
                codePoint == 0xFFFE
                        || codePoint == 0xFFFF
                        || Character.getType(codePoint) == Character.SURROGATE);
    }

    private static AwsException invalidExecutionName(String name) {
        return new AwsException("InvalidName", utf8Encodable("Invalid Name: '" + name + "'"), 400);
    }

    private static AwsException invalidExecutionInput(String problem) {
        return new AwsException("InvalidExecutionInput",
                utf8Encodable("Invalid State Machine Execution Input: '" + problem + "'"), 400);
    }

    private static String utf8Encodable(String text) {
        // An unpaired surrogate has no UTF-8 form, and AWS answers "?" in its place.
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private static void validateStateMachineName(String name) {
        boolean invalidCharacter = name != null && name.codePoints().anyMatch(codePoint ->
                Character.isWhitespace(codePoint) || isReservedNameCodePoint(codePoint));
        if (name == null || name.isBlank() || name.length() > 80 || invalidCharacter) {
            throw new AwsException(
                    "InvalidName",
                    "Invalid state machine name: '" + name + "'",
                    400);
        }
    }

    private static void validateStateMachineAliasName(String name) {
        if (name == null
                || name.length() > 80
                || !name.matches("(?=.*[A-Za-z_.-])[A-Za-z0-9_.-]+")) {
            throw new AwsException(
                    "InvalidName", "Invalid state machine alias name: '" + name + "'", 400);
        }
    }

    private static void validateAliasDescription(String description) {
        if (description != null && description.length() > 256) {
            throw new AwsException(
                    "ValidationException",
                    "State machine alias description must not exceed 256 characters.", 400);
        }
    }

    private static void validateStateMachineArn(String arn) {
        if (arn == null || arn.isBlank() || arn.length() > MAX_ARN_LENGTH) {
            throw new AwsException("InvalidArn", "Invalid Arn: '" + arn + "'", 400);
        }
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String resource = parsed.resource();
            String name = resource != null && resource.startsWith("stateMachine:")
                    ? resource.substring("stateMachine:".length())
                    : null;
            if (!"states".equals(parsed.service())
                    || parsed.region().isBlank()
                    || parsed.accountId().isBlank()
                    || name == null
                    || name.isBlank()
                    || name.length() > 80
                    || name.indexOf(':') >= 0
                    || name.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException("Invalid state machine ARN");
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidArn", "Invalid Arn: '" + arn + "'", 400);
        }
    }

    private static void validateDescribeStateMachineArn(String arn) {
        if (arn == null || arn.isBlank() || arn.length() > MAX_ARN_LENGTH) {
            throw new AwsException("InvalidArn", "Invalid Arn: '" + arn + "'", 400);
        }
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String resource = parsed.resource();
            String name = resource != null && resource.startsWith("stateMachine:")
                    ? resource.substring("stateMachine:".length())
                    : null;
            if ("states".equals(parsed.service())
                    && name != null
                    && name.indexOf('/') >= 0) {
                throw new AwsException(
                        "ValidationException",
                        "DescribeStateMachine does not accept a qualified Distributed Map ARN.",
                        400);
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidArn", "Invalid Arn: '" + arn + "'", 400);
        }

        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(arn);
        validateStateMachineArn(
                qualifiedArn != null ? qualifiedArn.baseArn() : arn);
        if (qualifiedArn != null && !qualifiedArn.isVersion()) {
            validateStateMachineAliasName(qualifiedArn.qualifier());
        }
    }

    private static void validateStateMachineAliasArn(String arn) {
        if (arn == null || arn.isBlank() || arn.length() > MAX_ARN_LENGTH) {
            throw new AwsException("InvalidArn", "Invalid Arn: '" + arn + "'", 400);
        }
        QualifiedStateMachineArn qualifiedArn = parseQualifiedStateMachineArn(arn);
        if (qualifiedArn == null || qualifiedArn.isVersion()) {
            throw new AwsException("InvalidArn", "Invalid Arn: '" + arn + "'", 400);
        }
        validateStateMachineArn(qualifiedArn.baseArn());
        validateStateMachineAliasName(qualifiedArn.qualifier());
    }

    private static void validateUpdateStateMachineArn(String arn) {
        if (arn != null && arn.length() <= MAX_ARN_LENGTH) {
            try {
                AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
                String resource = parsed.resource();
                String name = resource != null && resource.startsWith("stateMachine:")
                        ? resource.substring("stateMachine:".length())
                        : null;
                int qualifierSeparator = name != null ? name.indexOf('/') : -1;
                if ("states".equals(parsed.service())
                        && !parsed.region().isBlank()
                        && !parsed.accountId().isBlank()
                        && qualifierSeparator > 0
                        && qualifierSeparator < name.length() - 1) {
                    throw new AwsException("ValidationException",
                            "UpdateStateMachine does not accept a qualified Distributed Map ARN.",
                            400);
                }
            } catch (IllegalArgumentException ignored) {
                // The general validator below maps malformed input to InvalidArn.
            }
        }
        validateStateMachineArn(arn);
    }

    private static void validateRoleArn(String roleArn) {
        if (roleArn == null || roleArn.isBlank() || roleArn.length() > MAX_ARN_LENGTH) {
            throw new AwsException("InvalidArn", "Invalid roleArn: '" + roleArn + "'", 400);
        }
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(roleArn);
            if (!AwsArnShapes.isIamRole(parsed)
                    || roleArn.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException("Invalid IAM role ARN");
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidArn", "Invalid roleArn: '" + roleArn + "'", 400);
        }
    }

    private static void validateStateMachineType(String type) {
        if (type != null && !type.isBlank()
                && !"STANDARD".equals(type) && !"EXPRESS".equals(type)) {
            throw new AwsException("StateMachineTypeNotSupported",
                    "State machine type must be STANDARD or EXPRESS.", 400);
        }
    }

    private static void validateConfigurations(
            JsonNode loggingConfiguration,
            JsonNode tracingConfiguration,
            JsonNode encryptionConfiguration) {
        if (loggingConfiguration != null) {
            validateLoggingConfiguration(loggingConfiguration);
        }
        if (tracingConfiguration != null) {
            validateTracingConfiguration(tracingConfiguration);
        }
        if (encryptionConfiguration != null) {
            validateEncryptionConfiguration(encryptionConfiguration);
        }
    }

    private static void validateVersionDescription(boolean publish, String description) {
        if (description != null && !publish) {
            throw new AwsException("ValidationException",
                    "versionDescription can only be specified when publish is true.", 400);
        }
        if (description != null && description.length() > MAX_VERSION_DESCRIPTION_LENGTH) {
            throw new AwsException("ValidationException",
                    "versionDescription exceeds maximum length of "
                            + MAX_VERSION_DESCRIPTION_LENGTH + " characters.", 400);
        }
    }

    private static void validateLoggingConfiguration(JsonNode configuration) {
        if (configuration == null || !configuration.isObject()) {
            throw new AwsException("InvalidLoggingConfiguration",
                    "loggingConfiguration must be an object.", 400);
        }

        JsonNode levelNode = configuration.get("level");
        String level = levelNode == null ? "OFF" : JsonNodes.asText(levelNode, null);
        if (level == null || !Set.of("ALL", "ERROR", "FATAL", "OFF").contains(level)) {
            throw new AwsException("InvalidLoggingConfiguration",
                    "loggingConfiguration.level must be ALL, ERROR, FATAL, or OFF.", 400);
        }
        JsonNode includeExecutionData = configuration.get("includeExecutionData");
        if (includeExecutionData != null && !includeExecutionData.isBoolean()) {
            throw new AwsException("InvalidLoggingConfiguration",
                    "loggingConfiguration.includeExecutionData must be a boolean.", 400);
        }

        JsonNode destinations = configuration.get("destinations");
        if (destinations != null && (!destinations.isArray() || destinations.size() > 1)) {
            throw new AwsException("InvalidLoggingConfiguration",
                    "loggingConfiguration.destinations must contain at most one destination.", 400);
        }
        if (!"OFF".equals(level) && (destinations == null || destinations.isEmpty())) {
            throw new AwsException("InvalidLoggingConfiguration",
                    "A logging destination is required when the log level is not OFF.", 400);
        }
        if (destinations != null) {
            for (JsonNode destination : destinations) {
                String logGroupArn = JsonNodes.asText(destination.path("cloudWatchLogsLogGroup")
                        .path("logGroupArn"), null);
                if (logGroupArn == null || logGroupArn.isBlank()) {
                    throw new AwsException("InvalidLoggingConfiguration",
                            "Each logging destination must include a CloudWatch Logs logGroupArn.", 400);
                }
            }
        }
    }

    private static void validateTracingConfiguration(JsonNode configuration) {
        if (configuration == null || !configuration.isObject()) {
            throw new AwsException("InvalidTracingConfiguration",
                    "tracingConfiguration must be an object.", 400);
        }
        JsonNode enabled = configuration.get("enabled");
        if (enabled != null && !enabled.isBoolean()) {
            throw new AwsException("InvalidTracingConfiguration",
                    "tracingConfiguration.enabled must be a boolean.", 400);
        }
    }

    private static void validateEncryptionConfiguration(JsonNode configuration) {
        if (configuration == null || !configuration.isObject()) {
            throw new AwsException("InvalidEncryptionConfiguration",
                    "encryptionConfiguration must be an object.", 400);
        }
        JsonNode typeNode = configuration.get("type");
        String type = typeNode != null && typeNode.isString() ? JsonNodes.asText(typeNode) : null;
        if (!"AWS_OWNED_KEY".equals(type) && !"CUSTOMER_MANAGED_KMS_KEY".equals(type)) {
            throw new AwsException("InvalidEncryptionConfiguration",
                    "encryptionConfiguration.type must be AWS_OWNED_KEY or CUSTOMER_MANAGED_KMS_KEY.", 400);
        }

        JsonNode keyId = configuration.get("kmsKeyId");
        if (keyId != null
                && (!keyId.isString() || JsonNodes.asText(keyId).isBlank() || JsonNodes.asText(keyId).length() > 2048)) {
            throw new AwsException("InvalidEncryptionConfiguration",
                    "encryptionConfiguration.kmsKeyId must contain between 1 and 2048 characters.", 400);
        }
        if ("CUSTOMER_MANAGED_KMS_KEY".equals(type) && keyId == null) {
            throw new AwsException("InvalidEncryptionConfiguration",
                    "encryptionConfiguration.kmsKeyId is required for a customer-managed key.", 400);
        }

        JsonNode reusePeriod = configuration.get("kmsDataKeyReusePeriodSeconds");
        if (reusePeriod != null
                && (!reusePeriod.isIntegralNumber()
                || JsonNodes.asInt(reusePeriod, 0) < 60
                || JsonNodes.asInt(reusePeriod, 0) > 900)) {
            throw new AwsException("InvalidEncryptionConfiguration",
                    "encryptionConfiguration.kmsDataKeyReusePeriodSeconds must be between 60 and 900.", 400);
        }
    }

    private void validateDefinition(String definition) {
        if (definition == null || definition.isBlank()) {
            throw new AwsException("InvalidDefinition",
                    "Invalid State Machine Definition: definition must not be empty.", 400);
        }
        if (definition.length() > MAX_DEFINITION_LENGTH) {
            throw new AwsException("ValidationException",
                    "definition exceeds maximum length of "
                            + MAX_DEFINITION_LENGTH + " characters.", 400);
        }
        String problem = definitionProblem(collectValidationErrors(definition));
        if (problem != null) {
            throw new AwsException("InvalidDefinition", problem, 400);
        }
    }

    /** What AWS answers for a definition with {@code errors}, or null when there are none. */
    private static String definitionProblem(List<String> errors) {
        if (errors.isEmpty()) {
            return null;
        }
        String first = errors.get(0);
        if (first.startsWith(PARSE_ERROR_MARKER)) {
            // Preserve historical wire shape for parse errors triggered via CreateStateMachine.
            return "Invalid State Machine Definition: '" + first.substring(PARSE_ERROR_MARKER.length()).trim() + "'";
        }
        // A JSONata error already carries its own AWS code and location, so it is reported on its
        // own rather than folded into the rest.
        List<String> nonJsonataErrors = errors.stream()
                .filter(error -> !error.startsWith(UNSUPPORTED_JSONATA_MARKER)
                        && !error.startsWith(INVALID_JSONATA_MARKER))
                .toList();
        if (nonJsonataErrors.isEmpty()) {
            return "Invalid State Machine Definition: '" + flatten(toDiagnostic(first)) + "'";
        }
        return "Invalid State Machine Definition: '"
                + String.join(", ", nonJsonataErrors.stream().map(error -> flatten(toDiagnostic(error))).toList())
                + "'";
    }

    /** Runs one state by itself and answers with {@code TestState}'s response. */
    public ObjectNode testState(JsonNode request, String region) {
        return new StateTester(aslExecutor, objectMapper,
                (definition, lone) -> definitionProblem(collectValidationErrors(definition).stream()
                        .filter(error -> !lone || !concernsTheStateMachine(error)).toList()))
                .test(request, region, regionResolver.getAccountId());
    }

    /** Whether {@code error} is about how a state sent by itself connects to others, which is not checked. */
    private static boolean concernsTheStateMachine(String error) {
        String statePath = "/States/" + StateTester.LONE_STATE;
        if (error.equals(MISSING_END_STATE_MARKER)
                || error.equals("State must declare either 'Next' or 'End' at " + statePath)) {
            return true;
        }
        if (!error.startsWith(DANGLING_TARGET_MARKER)) {
            return false;
        }
        String location = error.substring(error.indexOf(MARKER_PAYLOAD_SEPARATOR) + 1);
        return location.lastIndexOf("/States/") == 0;
    }

    // Renders one diagnostic back to a flat string for the CreateStateMachine wire message:
    // "<code>: <message> at <location>". Unlike ValidateStateMachineDefinition, which omits
    // location entirely when there is none, AWS's CreateStateMachine always renders the suffix,
    // printing the literal "null" for a diagnostic with no location — measured against real AWS.
    private static String flatten(Diagnostic diagnostic) {
        return diagnostic.code() + ": " + diagnostic.message() + " at " + diagnostic.location();
    }

    private List<String> collectValidationErrors(String definition) {
        List<String> errors = new ArrayList<>();
        JsonNode def;
        try {
            def = objectMapper.readTree(definition);
        } catch (Exception e) {
            errors.add(PARSE_ERROR_MARKER + e.getMessage());
            return errors;
        }

        if (def == null || !def.isObject()) {
            errors.add("The state machine definition must be a JSON object");
            return errors;
        }

        JsonNode startAtNode = def.get("StartAt");
        String startAt = startAtNode != null && startAtNode.isString()
                ? JsonNodes.asText(startAtNode)
                : null;
        if (startAt == null || startAt.isBlank()) {
            errors.add("The field 'StartAt' is required and must be a non-empty string");
        }

        validateQueryLanguageValue(def, "/QueryLanguage", errors);

        JsonNode states = def.get("States");
        if (states == null || !states.isObject() || states.isEmpty()) {
            errors.add("The field 'States' is required and must be a non-empty object");
            return errors;
        }

        boolean topLevelJsonata = resolvesToJsonata(def, false);

        Set<String> topLevelStateNames = new HashSet<>();
        states.propertyNames().iterator().forEachRemaining(topLevelStateNames::add);

        Iterator<Map.Entry<String, JsonNode>> fields = states.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            validateState("/States/" + entry.getKey(), entry.getValue(), topLevelJsonata,
                    topLevelStateNames, errors);
        }

        // MISSING_END_STATE is a top-level-only rule, and it suppresses the reachability walk at
        // that same level: a workflow with no terminal state anywhere is refused outright, with no
        // "not reachable" diagnostics piled on top of it.
        if (hasTerminalState(states)) {
            validateReachability("/States", states, startAt, "/StartAt", errors);
        } else {
            errors.add(MISSING_END_STATE_MARKER);
        }
        return errors;
    }

    private static boolean hasTerminalState(JsonNode states) {
        for (JsonNode state : states) {
            if (!state.isObject()) {
                continue;
            }
            String type = JsonNodes.asText(state.path("Type"), null);
            if ("Succeed".equals(type) || "Fail".equals(type) || JsonNodes.asBoolean(state.path("End"), false)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Walks the transition graph of one container of states (the top-level {@code States}, a
     * Map's {@code ItemProcessor}, or a Parallel branch) from its {@code StartAt}, flagging every
     * state nothing routes to. A {@code StartAt} that does not resolve to a state in the same
     * container is itself a dangling transition target, reported at {@code startAtLocation}; the
     * walk then starts from nothing, so every state in the container comes back unreachable too.
     */
    private static void validateReachability(String containerPath, JsonNode states, String startAt,
                                              String startAtLocation, List<String> errors) {
        Set<String> reachable = new HashSet<>();
        if (startAt != null && !startAt.isBlank() && states.has(startAt)) {
            Deque<String> pending = new ArrayDeque<>();
            reachable.add(startAt);
            pending.add(startAt);
            while (!pending.isEmpty()) {
                for (String target : transitionTargets(states.path(pending.poll()))) {
                    if (states.has(target) && reachable.add(target)) {
                        pending.add(target);
                    }
                }
            }
        } else if (startAt != null && !startAt.isBlank()) {
            errors.add(DANGLING_TARGET_MARKER + startAt + MARKER_PAYLOAD_SEPARATOR + startAtLocation);
        }
        states.propertyNames().iterator().forEachRemaining(name -> {
            if (!reachable.contains(name)) {
                errors.add(UNREACHABLE_STATE_MARKER + name + MARKER_PAYLOAD_SEPARATOR + containerPath + "/" + name);
            }
        });
    }

    private static List<String> transitionTargets(JsonNode state) {
        List<String> targets = new ArrayList<>();
        addIfTextual(state, "Next", targets);
        addIfTextual(state, "Default", targets);
        for (JsonNode choice : state.path("Choices")) {
            addIfTextual(choice, "Next", targets);
        }
        for (JsonNode catcher : state.path("Catch")) {
            addIfTextual(catcher, "Next", targets);
        }
        return targets;
    }

    private static void addIfTextual(JsonNode node, String field, List<String> targets) {
        if (node.path(field).isString()) {
            targets.add(JsonNodes.asText(node.path(field)));
        }
    }

    /**
     * Flags every {@code Next}, {@code Default} and {@code Catch[].Next} in one state that names a
     * state absent from its own container. Independent of {@link #validateReachability}: a
     * dangling target is invalid on its own, whether or not MISSING_END_STATE suppressed the
     * unreachable-state walk for this container.
     */
    private static void validateTransitionTargets(String statePath, JsonNode stateDef,
                                                   Set<String> siblingStateNames, List<String> errors) {
        validateTarget(stateDef, "Next", statePath + "/Next", siblingStateNames, errors);
        validateTarget(stateDef, "Default", statePath + "/Default", siblingStateNames, errors);
        JsonNode choices = stateDef.path("Choices");
        for (int i = 0; i < choices.size(); i++) {
            validateTarget(choices.path(i), "Next", statePath + "/Choices[" + i + "]/Next",
                    siblingStateNames, errors);
        }
        JsonNode catches = stateDef.path("Catch");
        for (int i = 0; i < catches.size(); i++) {
            validateTarget(catches.path(i), "Next", statePath + "/Catch[" + i + "]/Next",
                    siblingStateNames, errors);
        }
    }

    private static void validateTarget(JsonNode node, String field, String location,
                                       Set<String> siblingStateNames, List<String> errors) {
        JsonNode value = node.path(field);
        if (value.isString() && !siblingStateNames.contains(JsonNodes.asText(value))) {
            errors.add(DANGLING_TARGET_MARKER + JsonNodes.asText(value) + MARKER_PAYLOAD_SEPARATOR + location);
        }
    }

    private static void validateFieldsAllowedForType(String statePath, JsonNode stateDef,
                                                      String stateType, List<String> errors) {
        for (FieldStateTypeRule rule : FIELDS_ALLOWED_STATE_TYPES) {
            if (stateDef.has(rule.field()) && !rule.allowedTypes().contains(stateType)) {
                errors.add(EXPLICIT_LOCATION_MARKER + "Field '" + rule.field() + "' is not supported"
                        + MARKER_PAYLOAD_SEPARATOR + statePath);
            }
        }
    }

    /**
     * A field belonging to the other query language is refused on both sides. AWS reports this
     * family at the state, never at the offending field, which is why it carries its location.
     */
    private static void reportFieldsOfTheOtherLanguage(String statePath, JsonNode stateDef,
                                                       boolean stateIsJsonata, List<String> errors) {
        List<String> fieldsOfTheOtherLanguage =
                stateIsJsonata ? JSONPATH_ONLY_FIELDS : JSONATA_ONLY_FIELDS;
        String otherLanguage = stateIsJsonata ? "JSONPath" : "JSONata";
        for (String field : fieldsOfTheOtherLanguage) {
            if (stateDef.has(field)) {
                errors.add(EXPLICIT_LOCATION_MARKER + "The QueryLanguage is set to '"
                        + (stateIsJsonata ? "JSONata" : "JSONPath") + "', but field '" + field
                        + "' is only supported for the '" + otherLanguage + "' QueryLanguage"
                        + MARKER_PAYLOAD_SEPARATOR + statePath);
            }
        }
    }

    /**
     * The effective query language of one state, or of the state machine when {@code owner} is the
     * definition itself. Measured against real AWS: the language is JSONPath only when the field is
     * exactly the string {@code "JSONPath"}. Absent, it is inherited; present and anything else,
     * the wrong case, an unknown string and a non-string alike, the owner is JSONata. The spelling
     * is reported separately by {@link #validateQueryLanguageValue}, which runs whatever this
     * resolves to.
     */
    private static boolean resolvesToJsonata(JsonNode owner, boolean inheritedJsonata) {
        JsonNode declared = owner.path("QueryLanguage");
        if (declared.isMissingNode()) {
            return inheritedJsonata;
        }
        return !declaresJsonPath(owner);
    }

    /** The exact string that is the one way to ask for JSONPath, and the one trigger of the downgrade. */
    private static boolean declaresJsonPath(JsonNode owner) {
        return "JSONPath".equals(JsonNodes.asText(owner.path("QueryLanguage"), null));
    }

    /**
     * Reports a declared {@code QueryLanguage} against AWS's enum. Measured on real AWS: this one
     * is located at the field, {@code /States/X/QueryLanguage} or {@code /QueryLanguage}, and not at
     * the state like the compatibility messages, and it is returned on top of whatever the resolved
     * language produced.
     */
    private static void validateQueryLanguageValue(JsonNode owner, String location,
                                                   List<String> errors) {
        JsonNode declared = owner.path("QueryLanguage");
        if (declared.isMissingNode()) {
            return;
        }
        if (!declared.isString()) {
            errors.add(EXPLICIT_LOCATION_MARKER + "Expected value of type [STRING]"
                    + MARKER_PAYLOAD_SEPARATOR + location);
            return;
        }
        if (!QUERY_LANGUAGES.contains(JsonNodes.asText(declared))) {
            errors.add(EXPLICIT_LOCATION_MARKER + "Value should be one of the following: "
                    + "[JSONPath, JSONata]" + MARKER_PAYLOAD_SEPARATOR + location);
        }
    }

    private void validateState(String statePath, JsonNode stateDef, boolean topLevelJsonata,
                               Set<String> siblingStateNames, List<String> errors) {
        if (!stateDef.isObject()) {
            errors.add("State must be an object at " + statePath);
            return;
        }
        String stateType = JsonNodes.asText(stateDef.path("Type"), null);
        if (stateType == null || !STATE_TYPES.contains(stateType)) {
            errors.add("State must declare a valid field 'Type' at " + statePath);
            return;
        }
        boolean terminalType = "Succeed".equals(stateType) || "Fail".equals(stateType);
        boolean choiceType = "Choice".equals(stateType);
        boolean hasTerminalTransition = JsonNodes.asBoolean(stateDef.path("End"), false)
                || stateDef.path("Next").isString();
        if (!terminalType && !choiceType && !hasTerminalTransition) {
            errors.add("State must declare either 'Next' or 'End' at " + statePath);
        }
        if (stateDef.has("Next") && stateDef.has("End")) {
            errors.add(EXPLICIT_LOCATION_MARKER + "There should only be one of the following fields: [Next, End]"
                    + MARKER_PAYLOAD_SEPARATOR + statePath);
        }
        if (choiceType
                && (!stateDef.path("Choices").isArray()
                || stateDef.path("Choices").isEmpty())) {
            errors.add("Choice state must declare a non-empty field 'Choices' at " + statePath);
        }
        boolean stateIsJsonata = resolvesToJsonata(stateDef, topLevelJsonata);

        // A JSONata state machine cannot be reverted to JSONPath one state at a time. The upgrade
        // in the other direction is allowed, which is why this reads the machine's language.
        boolean downgradedToJsonPath = topLevelJsonata && declaresJsonPath(stateDef);
        if (downgradedToJsonPath) {
            errors.add(EXPLICIT_LOCATION_MARKER + "'QueryLanguage' can not be 'JSONPath' if set to "
                    + "'JSONata' for whole state machine" + MARKER_PAYLOAD_SEPARATOR + statePath);
        }

        validateFieldsAllowedForType(statePath, stateDef, stateType, errors);
        validateTransitionTargets(statePath, stateDef, siblingStateNames, errors);
        if ("Task".equals(stateType)) {
            validateApiGatewayHeaders(statePath, stateDef, stateIsJsonata, errors);
        }

        // Measured on AWS: the downgrade is the whole answer for that state, and the fields its
        // refused language forbids are not named on top of it. Only this check is skipped; every
        // other one, the Map's MaxConcurrency range among them, still runs.
        if (!downgradedToJsonPath) {
            reportFieldsOfTheOtherLanguage(statePath, stateDef, stateIsJsonata, errors);
        }
        validateQueryLanguageValue(stateDef, statePath + "/QueryLanguage", errors);
        if (stateIsJsonata) {
            collectTopLevelReferences(statePath, stateDef, errors);
        } else {
            validatePayloadTemplateFields(statePath, stateDef, errors);
        }

        // Structurally validate JSONPath Choice rules (comparator allowlist, exactly-one operator,
        // per-family operand types, And/Or/Not shapes, Next placement). JSONata Choice uses a
        // Condition string and is validated elsewhere.
        if (choiceType && !stateIsJsonata && stateDef.path("Choices").isArray()) {
            JsonNode choices = stateDef.path("Choices");
            for (int i = 0; i < choices.size(); i++) {
                ChoiceOperators.validateChoiceRule(statePath + "/Choices/" + i, choices.get(i), true, errors);
            }
        }

        if ("Fail".equals(stateType)) {
            validateFailErrorAndCauseFields(statePath, stateDef, errors);
        }

        if ("Map".equals(stateType)) {
            validateMapConcurrency(statePath, stateDef, stateIsJsonata, errors);
            if (stateDef.has("ItemReader")) {
                validateItemReader(statePath, stateDef, stateIsJsonata, errors);
            }
            if (stateDef.has("ResultWriter")) {
                validateResultWriter(statePath, stateDef.get("ResultWriter"), stateIsJsonata, errors);
            }
            String processorField = stateDef.has("ItemProcessor") ? "ItemProcessor" : "Iterator";
            // The sub-workflow's states default to the state machine's query language, not to this
            // Map's: the ASL specification calls the two independent.
            validateSubWorkflow(stateDef.path(processorField), statePath + "/" + processorField,
                    topLevelJsonata, errors);
        } else if ("Parallel".equals(stateType)) {
            JsonNode branches = stateDef.path("Branches");
            if (branches.isArray()) {
                for (int i = 0; i < branches.size(); i++) {
                    // Same rule as ItemProcessor above: the branch inherits the machine's language.
                    validateSubWorkflow(branches.path(i), statePath + "/Branches[" + i + "]",
                            topLevelJsonata, errors);
                }
            }
        }
    }

    private static void validateApiGatewayHeaders(String statePath, JsonNode stateDef,
                                                  boolean jsonata, List<String> errors) {
        if (StatesIntegration.parse(JsonNodes.asText(stateDef.path("Resource"), null))
                .filter(integration -> integration.isAnySuffix("apigateway", "invoke")).isEmpty()) {
            return;
        }
        String field = jsonata ? "Arguments" : "Parameters";
        JsonNode headers = stateDef.path(field).path("Headers");
        if (!headers.isObject()) {
            return;
        }
        List<String> unsupported = new ArrayList<>();
        headers.propertyNames().iterator().forEachRemaining(name -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (ApiGatewayTaskInvoker.isReservedDefinitionHeader(lower)) {
                unsupported.add(lower);
            }
        });
        if (!unsupported.isEmpty()) {
            errors.add(EXPLICIT_LOCATION_MARKER + "The 'Headers' field contains unsupported values: "
                    + unsupported + MARKER_PAYLOAD_SEPARATOR + statePath + "/" + field);
        }
    }

    /**
     * Reports every JSONata expression in the state that does not parse, or that reads the
     * top-level context, or that reads {@code $states.errorOutput} outside the one place it
     * exists: all three are refused by real AWS at CreateStateMachine time. Only the fields AWS
     * parses as JSONata are walked: measured against {@code validate-state-machine-definition}, a
     * {@code {% %}} string in Comment, Next, Default, Resource, ErrorEquals, Retry, Credentials or
     * ReaderConfig.CSVHeaders is left alone, while Output, Assign, Arguments, Items, Seconds,
     * Condition, ItemBatcher, ItemReader, ItemSelector, ResultWriter and the rest are parsed and
     * reported.
     *
     * <p>Those names are ASL fields, not payload keys. AWS parses a payload whole, so
     * {@code Assign: {"Next": "{% phone %}"}} and {@code Arguments: {"Payload": {"Comment":
     * "{% phone %}"}}} are both refused by name, and the deny list stops applying as soon as the
     * walk enters one of {@link #JSONATA_PAYLOAD_FIELDS}.
     */
    private static void collectTopLevelReferences(String path, JsonNode node, List<String> errors) {
        collectTopLevelReferences(path, node, JsonataScope.STATE_ROOT, errors);
    }

    private static void collectTopLevelReferences(String path, JsonNode node, JsonataScope scope,
                                                  List<String> errors) {
        if (node.isObject()) {
            node.properties().iterator().forEachRemaining(field -> {
                if (scope.parsesAsJsonata(field.getKey())) {
                    collectTopLevelReferences(path + "/" + field.getKey(), field.getValue(),
                            scope.enter(field.getKey()), errors);
                }
            });
            return;
        }
        if (node.isArray()) {
            for (int index = 0; index < node.size(); index++) {
                collectTopLevelReferences(path + "[" + index + "]", node.get(index), scope, errors);
            }
            return;
        }
        if (!node.isString() || !JsonataEvaluator.isExpression(JsonNodes.asText(node))) {
            return;
        }
        JsonataTopLevelReferences.Analysis analysis =
                JsonataTopLevelReferences.analyze(JsonataEvaluator.unwrap(JsonNodes.asText(node)));
        if (analysis.parseError() != null) {
            errors.add(INVALID_JSONATA_MARKER + analysis.parseError() + MARKER_PAYLOAD_SEPARATOR + path);
            return;
        }
        for (String reference : analysis.topLevelReferences()) {
            addUnsupportedReferenceError(path, reference, scope, errors);
        }
    }

    /**
     * The three things the walk carries down from the ASL fields it has already entered, each of
     * which changes how a {@code {% %}} string below is read: inside a payload every key is a
     * payload key, so {@link #ASL_FIELDS_AWS_DOES_NOT_PARSE_AS_JSONATA} no longer applies;
     * {@code atCatchEntry} marks a catcher object, whose own {@code Output} and {@code Assign} are
     * the one place {@code $states.errorOutput} resolves; and {@code insideCatchOutputOrAssign}
     * says the walk is in one of those two, at any depth.
     */
    private record JsonataScope(boolean insidePayload, boolean atCatchEntry,
                                boolean insideCatchOutputOrAssign) {

        private static final JsonataScope STATE_ROOT = new JsonataScope(false, false, false);

        private boolean parsesAsJsonata(String field) {
            return insidePayload || !ASL_FIELDS_AWS_DOES_NOT_PARSE_AS_JSONATA.contains(field);
        }

        private JsonataScope enter(String field) {
            if (insidePayload) {
                return this;
            }
            return new JsonataScope(
                    JSONATA_PAYLOAD_FIELDS.contains(field),
                    "Catch".equals(field),
                    insideCatchOutputOrAssign
                            || (atCatchEntry && ("Output".equals(field) || "Assign".equals(field))));
        }
    }

    private static void addUnsupportedReferenceError(String path, String reference,
                                                     JsonataScope scope, List<String> errors) {
        if (JsonataTopLevelReferences.STATES_ERROR_OUTPUT.equals(reference)) {
            if (!scope.insideCatchOutputOrAssign()) {
                errors.add(UNSUPPORTED_JSONATA_MARKER
                        + " Field '$states.errorOutput' does not exist. at " + path);
            }
            return;
        }
        if (JsonataTopLevelReferences.ROOT_REFERENCE.equals(reference)) {
            errors.add(UNSUPPORTED_JSONATA_MARKER + " Reference to '$$' is not supported. at " + path);
            return;
        }
        errors.add(UNSUPPORTED_JSONATA_MARKER + " Reference to '" + reference
                + "' at the top level is not supported. at " + path);
    }

    /**
     * Flags every {@code .$} field of the JSONPath payload templates
     * {@link AslExecutor#resolveParameters} evaluates whose value is neither a JSONPath (it does
     * not begin with {@code $}) nor a single Intrinsic Function call: a name, its argument list in
     * parentheses, and nothing but whitespace after the {@code )} that closes that list. AWS
     * reports such a value as a definition error, while the executor drops what follows and
     * succeeds. Reported at the template carrying the field, the state path plus the template
     * field path, nested objects and arrays included, matching the depth the executor resolves
     * them at. {@code Assign} is additionally carried by every entry of a Catch and a Choices
     * list, which the executor resolves through {@link AslExecutor#applyJsonPathAssign} when the
     * state fails or a rule matches; a state-level {@code Assign} is the Default path's and is
     * covered by the plain field above.
     */
    private static void validatePayloadTemplateFields(String statePath, JsonNode stateDef,
                                                      List<String> errors) {
        for (String templatePath : JSONPATH_PAYLOAD_TEMPLATES) {
            JsonNode template = stateDef;
            for (String segment : templatePath.split("/")) {
                template = template.path(segment);
            }
            validatePayloadTemplate(statePath, templatePath, template, errors);
        }
        for (String listField : List.of("Catch", "Choices")) {
            JsonNode entries = stateDef.path(listField);
            if (!entries.isArray()) {
                continue;
            }
            for (int i = 0; i < entries.size(); i++) {
                validatePayloadTemplate(statePath, listField + "[" + i + "]/Assign",
                        entries.get(i).path("Assign"), errors);
            }
        }
    }

    private static void validatePayloadTemplate(String statePath, String templatePath, JsonNode template,
                                                List<String> errors) {
        if (template.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = template.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (key.endsWith(".$") && value.isString()
                        && !isValidPayloadTemplateValue(JsonNodes.asText(value))) {
                    errors.add(EXPLICIT_LOCATION_MARKER + "The value for the field '" + key
                            + "' must be a valid JSONPath or a valid intrinsic function call"
                            + MARKER_PAYLOAD_SEPARATOR + statePath + "/" + templatePath);
                } else if (value.isObject() || value.isArray()) {
                    validatePayloadTemplate(statePath, templatePath + "/" + key, value, errors);
                }
            }
            return;
        }
        for (int index = 0; index < template.size(); index++) {
            validatePayloadTemplate(statePath, templatePath + "[" + index + "]",
                    template.get(index), errors);
        }
    }

    /**
     * Whether one {@code .$} field value is a JSONPath reference ({@code $} or {@code $$} first)
     * or a single Intrinsic Function call: a name, at least one non-whitespace character of it
     * before the {@code (} that opens the argument list, and nothing but whitespace after the
     * {@code )} that closes it. The {@code )} closing the argument list is found with
     * string literals skipped, a literal running from one {@code '} to its matching {@code '} with
     * a backslash escaping the next character, so a quoted {@code \'} does not end it; anything
     * after that {@code )}, including an index suffix, is not part of a call.
     */
    private static boolean isValidPayloadTemplateValue(String value) {
        if (value.startsWith("$")) {
            return true;
        }
        int open = value.indexOf('(');
        if (open < 0 || value.substring(0, open).isBlank()) {
            return false;
        }
        int depth = 0;
        boolean inLiteral = false;
        for (int i = open; i < value.length(); i++) {
            char c = value.charAt(i);
            if (inLiteral) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inLiteral = false;
                }
            } else if (c == '\'') {
                inLiteral = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return value.substring(i + 1).isBlank();
                }
            }
        }
        return false;
    }

    /**
     * Validates a Map's {@code ItemProcessor} or {@code Iterator}, or one of a Parallel's
     * {@code Branches}. {@code inheritedJsonata} is the state machine's query language: a state in
     * here that declares none defaults to the machine's and not to the enclosing Map's or
     * Parallel's, which the ASL specification calls independent of it.
     *
     * @see <a href="https://states-language.net/spec.html">Amazon States Language, QueryLanguage</a>
     */
    private void validateSubWorkflow(JsonNode subWorkflow, String subWorkflowPath,
                                     boolean inheritedJsonata, List<String> errors) {
        // A sub-workflow is not a state and declares no query language of its own.
        if (subWorkflow.has("QueryLanguage")) {
            errors.add(EXPLICIT_LOCATION_MARKER + "Field 'QueryLanguage' is not supported"
                    + MARKER_PAYLOAD_SEPARATOR + subWorkflowPath);
        }
        JsonNode states = subWorkflow.path("States");
        if (!states.isObject()) {
            return;
        }
        String statesPath = subWorkflowPath + "/States";
        Set<String> stateNames = new HashSet<>();
        states.propertyNames().iterator().forEachRemaining(stateNames::add);
        states.properties().iterator().forEachRemaining(entry -> validateState(
                statesPath + "/" + entry.getKey(), entry.getValue(), inheritedJsonata, stateNames, errors));
        // Unlike the top level, MISSING_END_STATE does not apply here: ItemProcessor and Branches
        // are always walked for reachability regardless of whether they have a terminal state.
        validateReachability(statesPath, states, JsonNodes.asText(subWorkflow.path("StartAt"), null),
                subWorkflowPath + "/StartAt", errors);
    }

    /**
     * A Fail state resolves its {@code Error} either from the literal {@code Error} field or
     * dynamically from {@code ErrorPath}, never both; the same holds for {@code Cause} and
     * {@code CausePath}. Real AWS refuses a definition that specifies both at CreateStateMachine.
     */
    private static void validateFailErrorAndCauseFields(String statePath, JsonNode stateDef, List<String> errors) {
        if (stateDef.has("Error") && stateDef.has("ErrorPath")) {
            errors.add("A Fail state cannot include both field 'Error' and 'ErrorPath' at " + statePath);
        }
        if (stateDef.has("Cause") && stateDef.has("CausePath")) {
            errors.add("A Fail state cannot include both field 'Cause' and 'CausePath' at " + statePath);
        }
        validateFailPathFieldIsString(statePath, stateDef, "ErrorPath", errors);
        validateFailPathFieldIsString(statePath, stateDef, "CausePath", errors);
    }

    /**
     * {@code ErrorPath}/{@code CausePath} are reference paths or {@code States.*} intrinsics,
     * always given as a JSON string; a non-string value (a number, object, array, or boolean)
     * is a definition error AWS rejects at {@code CreateStateMachine}, not something that should
     * reach execution and fail there instead.
     */
    private static void validateFailPathFieldIsString(String statePath, JsonNode stateDef, String field,
                                                       List<String> errors) {
        JsonNode value = stateDef.get(field);
        if (value != null && !value.isString()) {
            errors.add(EXPLICIT_LOCATION_MARKER + "Expected value of type [STRING]"
                    + MARKER_PAYLOAD_SEPARATOR + statePath + "/" + field);
        }
    }

    private void validateMapConcurrency(String statePath, JsonNode stateDef,
                                        boolean jsonata, List<String> errors) {
        if (stateDef.has("MaxConcurrency") && stateDef.has("MaxConcurrencyPath")) {
            errors.add("A Map state cannot include both field 'MaxConcurrency' and MaxConcurrencyPath"
                    + " at " + statePath);
        }

        if (stateDef.has("MaxConcurrency")) {
            JsonNode value = stateDef.get("MaxConcurrency");
            boolean expression = jsonata && value.isString()
                    && JsonataEvaluator.isExpression(JsonNodes.asText(value));
            if (!value.isIntegralNumber() && !expression) {
                errors.add("The field 'MaxConcurrency' must be a non-negative integer"
                        + (jsonata ? " or a JSONata expression" : "")
                        + " at " + statePath);
            } else if (value.isIntegralNumber() && value.bigIntegerValue().signum() < 0) {
                errors.add("The field 'MaxConcurrency' must be a non-negative integer"
                        + " at " + statePath);
            }
        }

        if (!jsonata && stateDef.has("MaxConcurrencyPath")) {
            JsonNode path = stateDef.get("MaxConcurrencyPath");
            String pathValue = path.isString() ? JsonNodes.asText(path) : null;
            if (!isReferencePath(pathValue)) {
                errors.add("The field 'MaxConcurrencyPath' must be a JSONPath reference path"
                        + " at " + statePath);
            }
        }

        JsonNode itemBatcher = stateDef.path("ItemBatcher");
        if (itemBatcher.isObject()) {
            validateMapNumberField(statePath + "/ItemBatcher", itemBatcher, jsonata,
                    statePath, "MaxItemsPerBatch", "MaxItemsPerBatchPath", false, null, errors);
            validateMapNumberField(statePath + "/ItemBatcher", itemBatcher, jsonata,
                    statePath, "MaxInputBytesPerBatch", "MaxInputBytesPerBatchPath", false, 262_144, errors);
        }

        validateMapNumberField(statePath, stateDef, jsonata,
                statePath, "ToleratedFailureCount", "ToleratedFailureCountPath", false, null, errors);
        validateMapNumberField(statePath, stateDef, jsonata,
                statePath, "ToleratedFailurePercentage", "ToleratedFailurePercentagePath", true, 100, errors);
    }

    /**
     * Validates one Map numeric field and its mutually-exclusive JSONPath spelling. AWS treats
     * these fields as JSONPath-only when the effective language is JSONata, while JSONata numeric
     * expressions are accepted in the literal spelling. The explicit markers preserve the exact
     * diagnostic location for nested ItemBatcher fields and messages that do not name a field.
     */
    private static void validateMapNumberField(String containerPath, JsonNode container,
                                               boolean jsonata, String languageLocation,
                                               String literalField,
                                               String pathField, boolean decimal, Integer maximum,
                                               List<String> errors) {
        boolean hasLiteral = container.has(literalField);
        boolean hasPath = container.has(pathField);
        if (hasLiteral && hasPath) {
            errors.add(EXPLICIT_LOCATION_MARKER
                    + "There should only be one of the following fields: [" + pathField + ", "
                    + literalField + "]" + MARKER_PAYLOAD_SEPARATOR + containerPath);
        }

        if (jsonata && hasPath) {
            errors.add(EXPLICIT_LOCATION_MARKER + "The QueryLanguage is set to 'JSONata', but field '"
                    + pathField + "' is only supported for the 'JSONPath' QueryLanguage"
                    + MARKER_PAYLOAD_SEPARATOR + languageLocation);
        }

        if (hasLiteral) {
            JsonNode value = container.get(literalField);
            boolean expression = jsonata && value.isString()
                    && JsonataEvaluator.isExpression(JsonNodes.asText(value));
            boolean numeric = decimal ? value.isNumber() : value.isIntegralNumber();
            if (!numeric && !expression) {
                errors.add(EXPLICIT_LOCATION_MARKER + "Expected value of type ["
                        + (decimal ? "NUMBER" : "INTEGER") + "]"
                        + MARKER_PAYLOAD_SEPARATOR + containerPath + "/" + literalField);
            } else if (numeric && JsonNodes.decimalValue(value).signum() < 0) {
                errors.add(EXPLICIT_LOCATION_MARKER + "Minimum value is "
                        + (decimal ? "0.0" : "0") + MARKER_PAYLOAD_SEPARATOR
                        + containerPath + "/" + literalField);
            } else if (numeric && maximum != null
                    && JsonNodes.decimalValue(value).compareTo(BigDecimal.valueOf(maximum)) > 0) {
                errors.add(EXPLICIT_LOCATION_MARKER + "Maximum value is " + maximum
                        + MARKER_PAYLOAD_SEPARATOR + containerPath + "/" + literalField);
            }
        }

        if (!jsonata && hasPath) {
            JsonNode value = container.get(pathField);
            if (!value.isString() || !isReferencePath(JsonNodes.asText(value))) {
                errors.add(EXPLICIT_LOCATION_MARKER + "Value is not a Reference Path"
                        + MARKER_PAYLOAD_SEPARATOR + containerPath + "/" + pathField);
            }
        }
    }

    /**
     * A Reference Path selects a single node, so wildcards, filters and slices are rejected. The
     * root is either the state input ({@code $}) or the Context Object ({@code $$}): ASL takes a
     * {@code string_sampler} wherever it takes a Reference Path, and a context path is one of its
     * spellings, so {@code "$$.Execution.Input.count"} is as valid as {@code "$.count"}.
     */
    private static boolean isReferencePath(String path) {
        if (path == null || path.isEmpty() || path.charAt(0) != '$') {
            return false;
        }
        if (path.startsWith("$$")) {
            path = path.substring(1);
        }
        int index = 1;
        while (index < path.length()) {
            if (path.charAt(index) == '.') {
                index++;
                if (index < path.length() && path.charAt(index) == '[') {
                    continue;
                }
                if (index >= path.length()
                        || !(Character.isLetter(path.charAt(index)) || path.charAt(index) == '_')) {
                    return false;
                }
                index++;
                while (index < path.length()
                        && (Character.isLetterOrDigit(path.charAt(index)) || path.charAt(index) == '_')) {
                    index++;
                }
                continue;
            }
            if (path.charAt(index) != '[') {
                return false;
            }
            index++;
            if (index >= path.length()) {
                return false;
            }
            char first = path.charAt(index);
            if (Character.isDigit(first)) {
                while (index < path.length() && Character.isDigit(path.charAt(index))) {
                    index++;
                }
            } else if (first == '\'' || first == '"') {
                char quote = first;
                index++;
                boolean hasCharacter = false;
                boolean closed = false;
                while (index < path.length()) {
                    char current = path.charAt(index++);
                    if (current == '\\' && index < path.length()) {
                        index++;
                        hasCharacter = true;
                    } else if (current == quote) {
                        closed = true;
                        break;
                    } else {
                        hasCharacter = true;
                    }
                }
                if (!closed || !hasCharacter) {
                    return false;
                }
            } else {
                return false;
            }
            if (index >= path.length() || path.charAt(index) != ']') {
                return false;
            }
            index++;
        }
        return true;
    }

    private static boolean isItemReaderResource(String resource) {
        return StatesIntegration.parse(resource)
                .filter(integration -> integration.is("s3", "getObject") || integration.is("s3", "listObjectsV2"))
                .isPresent();
    }

    private static boolean isResultWriterResource(String resource) {
        return StatesIntegration.parse(resource).filter(integration -> integration.is("s3", "putObject")).isPresent();
    }

    private void validateItemReader(String statePath, JsonNode stateDef, boolean jsonata,
                                    List<String> errors) {
        JsonNode itemReader = stateDef.get("ItemReader");
        itemReader.propertyNames().iterator().forEachRemaining(field -> {
            if (!ITEM_READER_FIELDS.contains(field)) {
                errors.add(EXPLICIT_LOCATION_MARKER + "Field '" + field + "' is not supported"
                        + MARKER_PAYLOAD_SEPARATOR + statePath + "/ItemReader");
            }
        });
        String resource = JsonNodes.asText(itemReader.path("Resource"), null);
        if (resource != null && !isItemReaderResource(resource)) {
            errors.add("The field 'Resource' does not match any of the allowed values. Examples: "
                    + "[arn:<partition>:states:::s3:getObject, arn:<partition>:states:::s3:listObjectsV2]"
                    + " at " + statePath + "/ItemReader/Resource");
        }

        String inputType = JsonNodes.asText(itemReader.path("ReaderConfig").path("InputType"), null);
        if (inputType != null && !ITEM_READER_INPUT_TYPES.contains(inputType)) {
            errors.add("The field 'InputType' should have one of these values: "
                    + "[MANIFEST, JSON, CSV, JSONL, PARQUET]"
                    + " at " + statePath + "/ItemReader/ReaderConfig/InputType");
        }

        JsonNode readerConfig = itemReader.path("ReaderConfig");
        if (readerConfig.isObject()) {
            validateMapNumberField(statePath + "/ItemReader/ReaderConfig", readerConfig, jsonata,
                    statePath, "MaxItems", "MaxItemsPath", false, 100_000_000, errors);
        }
    }

    private void validateResultWriter(String statePath, JsonNode writer,
                                      boolean jsonata, List<String> errors) {
        String writerPath = statePath + "/ResultWriter";
        if (!writer.isObject() || writer.isEmpty()) {
            errors.add("The field 'ResultWriter' must specify WriterConfig or Resource with "
                    + (jsonata ? "Arguments" : "Parameters") + " at " + statePath);
            return;
        }

        String destinationField = jsonata ? "Arguments" : "Parameters";
        String unsupportedDestinationField = jsonata ? "Parameters" : "Arguments";
        if (writer.has(unsupportedDestinationField)) {
            errors.add("The field '" + unsupportedDestinationField + "' is not supported for the '"
                    + (jsonata ? "JSONata" : "JSONPath") + "' QueryLanguage at "
                    + writerPath + "/" + unsupportedDestinationField);
        }
        boolean hasConfig = writer.has("WriterConfig") && writer.get("WriterConfig").isObject();
        boolean hasResource = writer.has("Resource");
        boolean destinationIsExpression = jsonata
                && writer.path(destinationField).isString()
                && JsonataEvaluator.isExpression(JsonNodes.asText(writer.path(destinationField)));
        boolean hasDestination = writer.has(destinationField)
                && (writer.get(destinationField).isObject() || destinationIsExpression);

        if (writer.has("WriterConfig") && !hasConfig) {
            errors.add("The field 'WriterConfig' must be an object at " + writerPath);
        }
        if (writer.has(destinationField) && !hasDestination) {
            errors.add("The field '" + destinationField + "' must be an object"
                    + (jsonata ? " or a JSONata expression" : "") + " at " + writerPath);
        }
        if ((!hasConfig && !hasResource && !hasDestination) || hasResource != hasDestination) {
            errors.add("The field 'ResultWriter' must specify WriterConfig alone, Resource with "
                    + destinationField + ", or all three fields at " + statePath);
        }

        if (hasResource && (!writer.get("Resource").isString()
                || !isResultWriterResource(JsonNodes.asText(writer.get("Resource"))))) {
            errors.add("The field 'Resource' does not match the allowed value "
                    + "arn:<partition>:states:::s3:putObject at " + writerPath);
        }

        if (hasDestination && !destinationIsExpression) {
            JsonNode destination = writer.get(destinationField);
            boolean hasBucket = destination.hasNonNull("Bucket")
                    || (!jsonata && destination.hasNonNull("Bucket.$"));
            if (!hasBucket) {
                errors.add("The field 'Bucket' is required at " + writerPath + "/" + destinationField);
            } else if (destination.has("Bucket") && !destination.get("Bucket").isString()) {
                errors.add("The field 'Bucket' must be a string at "
                        + writerPath + "/" + destinationField + "/Bucket");
            } else if (!jsonata && destination.has("Bucket.$")
                    && !destination.get("Bucket.$").isString()) {
                errors.add("The field 'Bucket.$' must be a string at "
                        + writerPath + "/" + destinationField + "/Bucket.$");
            }
            if (destination.has("Prefix") && !destination.get("Prefix").isString()) {
                errors.add("The field 'Prefix' must be a string at "
                        + writerPath + "/" + destinationField + "/Prefix");
            }
            if (!jsonata && destination.has("Prefix.$")
                    && !destination.get("Prefix.$").isString()) {
                errors.add("The field 'Prefix.$' must be a string at "
                        + writerPath + "/" + destinationField + "/Prefix.$");
            }
        }

        if (hasConfig) {
            JsonNode config = writer.get("WriterConfig");
            JsonNode transformationNode = config.get("Transformation");
            JsonNode outputTypeNode = config.get("OutputType");
            if (transformationNode == null || !transformationNode.isString()
                    || outputTypeNode == null || !outputTypeNode.isString()) {
                errors.add("The field 'WriterConfig' must specify string Transformation and OutputType at "
                        + writerPath + "/WriterConfig");
            } else {
                String transformation = JsonNodes.asText(transformationNode);
                if (!RESULT_WRITER_TRANSFORMATIONS.contains(transformation)) {
                    errors.add("The field 'Transformation' should have one of these values: "
                            + RESULT_WRITER_TRANSFORMATIONS + " at " + writerPath + "/WriterConfig");
                }
                String outputType = JsonNodes.asText(outputTypeNode);
                if (!RESULT_WRITER_OUTPUT_TYPES.contains(outputType)) {
                    errors.add("The field 'OutputType' should have one of these values: "
                            + RESULT_WRITER_OUTPUT_TYPES + " at " + writerPath + "/WriterConfig");
                }
            }
        }
    }
}
