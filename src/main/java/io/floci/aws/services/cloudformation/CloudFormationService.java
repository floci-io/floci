package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.HandlerPrincipal;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackUpdateSnapshot;
import io.floci.aws.services.cloudformation.model.TemplateSummary;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ReplacementCleanup;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import io.floci.aws.services.s3.S3HttpUrl;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.ssm.SsmService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * CloudFormation stack lifecycle management — Create, Update, Delete stacks via ChangeSets.
 */
@ApplicationScoped
public class CloudFormationService implements ResourceProvider {

    private static final Logger LOG = Logger.getLogger(CloudFormationService.class);

    /**
     * The reason CloudFormation gives a change set that submits what the stack already has, and
     * the condition under which UpdateStack answers "No updates are to be performed."
     */
    static final String NO_CHANGES_REASON =
            "The submitted information didn't contain changes. Submit different information to create a change set.";

    private static final int MAX_PARALLEL_CREATES = 4;
    private static final int MAX_OPERATION_THREADS = 16;
    private static final int MAX_QUEUED_OPERATIONS = 128;
    private static final int MAX_CHANGE_SET_CREATION_ATTEMPTS = 3;
    private static final String STACK_TYPE = "AWS::CloudFormation::Stack";

    // Texts a client may match on, kept here so each has one place to change. All but
    // SKIP_NESTED_UNSUPPORTED are the texts real CloudFormation emits, measured against a real
    // account; that one is Floci's own, for a skip AWS accepts and Floci does not support.
    private static final String USER_INITIATED = "User Initiated";
    private static final String UPDATE_REFUSED = "Stack:%s is in %s state and can not be updated.";
    private static final String CONTINUE_ROLLBACK_REFUSED =
            "RollbackUpdatedStack cannot be called from current stack status";
    private static final String PAUSED_UPDATE_NEEDS_DISABLE_ROLLBACK = "This stack is currently in a non-terminal"
            + " [UPDATE_FAILED] state. To update the stack from this state, please use the disable-rollback parameter"
            + " with update-stack API. To rollback to the last known good state, use the rollback-stack API";
    private static final String ROLLBACK_REFUSED = "Stack:%s is in %s state and can not be rolled back.";
    private static final String UPDATED_SINCE_PAUSE_REASON = "Updated again after the update that failed;"
            + " Floci does not keep its state from before both updates";
    private static final Set<String> RETAINED_ON_DELETE = Set.of("Retain", "RetainExceptOnCreate");
    private static final Set<String> RETAINED_ON_CREATE_ROLLBACK = Set.of("Retain");
    private static final String SKIP_NOT_UPDATE_FAILED =
            "Only the resources in UPDATE_FAILED state are allowed to be skipped";
    private static final String SKIP_NOT_IN_STACK = "Resources with logicalIds [%s] do not belong to stack %s";
    private static final String SKIP_NESTED_STACK_MISSING = "Stack [%s] does not exist";
    private static final String SKIP_NESTED_UNSUPPORTED =
            "Skipping a resource of a nested stack is not supported by Floci: %s";
    private static final String SKIPPED_RESOURCE_REASON = "Resource skipped during UpdateRollback";
    private static final String FORCED_ROLLBACK_COMPLETE_REASON =
            "One or more resources were skipped during UpdateRollback. These resources were not rolled"
                    + " back and may have drifted from the template. Run drift detection (DetectStackDrift)"
                    + " to review their current state before your next update.";
    private static final String FORCE_WITH_SKIPS = "ForceRollback and ResourcesToSkip are mutually exclusive";
    private static final String CONTINUE_STACK_MISSING = "Stack: %s does not exist";
    private static final String RESOURCES_STACK_MISSING = "Stack with id %s does not exist";
    private static final String RESOURCE_STACK_MISSING = "Stack '%s' does not exist";
    private static final String RETAIN_NOT_UNIQUE = "The logical IDs specified for the resources to retain are not"
            + " all unique. Specify unique logical IDs for all of the resources that you want to retain.";
    private static final String RETAIN_STACK_NOT_DELETE_FAILED = "Invalid operation on stack [%s]. When you delete"
            + " a stack, specify which resources to retain only when the stack is in the DELETE_FAILED state.";
    private static final String RETAIN_INVALID_STATE = "The specified resources to retain must be in a valid state."
            + " Do not specify resources that are in the DELETE_COMPLETE state.";
    private static final String RETAIN_DIFFERS_FROM_DELETE = "A delete stack operation is already in progress for"
            + " stack [%s]. Do not submit another delete stack request specifying different resources to retain"
            + " or resources to retain in a different order.";
    /** The StackName pattern ContinueUpdateRollback and DescribeStacks validate a name against. */
    private static final Pattern STACK_NAME =
            Pattern.compile("[a-zA-Z][-a-zA-Z0-9]*|arn:[-a-zA-Z0-9:/._+]*");
    private static final Pattern RESOURCE_TO_SKIP =
            Pattern.compile("[a-zA-Z0-9]+|[a-zA-Z][-a-zA-Z0-9]*\\.[a-zA-Z0-9]+");

    private final ConcurrentHashMap<String, Stack> stacks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DeletedStackEntry> deletedStacks = new ConcurrentHashMap<>();
    // Account-scoped exports registry: account:region:exportName -> exportValue
    private final ConcurrentHashMap<String, String> exports = new ConcurrentHashMap<>();
    // The execution running on a stack, by stack id, completed once it and any delete it deferred end.
    private final ConcurrentHashMap<String, CompletableFuture<Void>> runningExecutions = new ConcurrentHashMap<>();
    // A delete requested while its stack's execution runs, by stack id, with the resources it retains.
    private final ConcurrentHashMap<String, DeferredDelete> deferredDeletes = new ConcurrentHashMap<>();
    private final WaitConditionSignals waitConditionSignals;
    private final StackHandlerAuthorizer stackHandlers;

    /**
     * A delete accepted while an execution runs: the resources and the {@code DeletionPolicy} values it retains, the
     * token its statuses carry, and the role and principal its resource handler calls are made as, which the stack
     * takes only once the delete begins, so the running execution keeps acting as the identity it started with.
     * {@code onFailure} marks the delete {@code OnFailure=DELETE} makes, which termination protection still stops.
     */
    private record DeferredDelete(List<String> retain, Set<String> retainingPolicies, String clientRequestToken,
                                  boolean onFailure, String roleArn, HandlerPrincipal principal) {}
    private final OperationExecutor executor = newOperationExecutor();
    /** One thread per running create, never the operation pool: an operation waits for its own creates. */
    private final ExecutorService createWorkers = Executors.newVirtualThreadPerTaskExecutor();

    static OperationExecutor newOperationExecutor() {
        return new OperationExecutor();
    }

    /**
     * The pool stack operations run on. A wait condition holds its operation's thread for as long as it waits, up to
     * 12 hours, so a thread that waits is not counted against the pool: the pool grows by a thread for each wait and
     * shrinks again once the wait ends, and the other operations go on starting meanwhile.
     */
    static final class OperationExecutor extends ThreadPoolExecutor implements WaitConditionSignals.WaitListener {

        OperationExecutor() {
            super(MAX_OPERATION_THREADS, MAX_OPERATION_THREADS, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_QUEUED_OPERATIONS),
                    new ThreadPoolExecutor.AbortPolicy());
        }

        // The maximum grows before the core and shrinks after it, so the core never exceeds it. A larger core starts
        // a thread for a queued operation at once.
        @Override
        public synchronized void waitStarted() {
            setMaximumPoolSize(getMaximumPoolSize() + 1);
            setCorePoolSize(getCorePoolSize() + 1);
        }

        @Override
        public synchronized void waitEnded() {
            setCorePoolSize(getCorePoolSize() - 1);
            setMaximumPoolSize(getMaximumPoolSize() - 1);
        }
    }

    private final CfnResourceDispatcher dispatcher;
    private final S3Service s3Service;
    private final SsmService ssmService;
    private final GetStackOutputRoleAuthorizer stackOutputRoles;
    private final CfnDynamicReferences dynamicReferences;
    private final ObjectMapper objectMapper;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final SamTransformProcessor samTransformProcessor;
    private final AwsIncludeProcessor awsIncludeProcessor;
    private final Clock clock;
    // Null on a service built by hand, as a unit test builds one, which then sends no events.
    private final CloudFormationEventPublisher eventPublisher;

    // Persisted state so stacks survive a restart (criteria #10, #11). The in-memory maps above are
    // the live working copy; these backends are write-through + loaded on startup. Legacy records
    // without an account owner are attributed to the configured default account by the storage layer.
    private final AccountAwareStorageBackend<Stack> stackBackend;
    private final AccountAwareStorageBackend<String> exportBackend;


    public CloudFormationService(CfnResourceDispatcher dispatcher, S3Service s3Service,
                                 SsmService ssmService, GetStackOutputRoleAuthorizer stackOutputRoles,
                                 CfnDynamicReferences dynamicReferences,
                                 ObjectMapper objectMapper, EmulatorConfig config,
                                 RegionResolver regionResolver, Clock clock,
                                 StorageFactory storageFactory) {
        this(dispatcher, s3Service, ssmService, stackOutputRoles, dynamicReferences, objectMapper, config,
                regionResolver, clock, storageFactory, null, new WaitConditionSignals(), null);
    }

    @Inject
    public CloudFormationService(CfnResourceDispatcher dispatcher, S3Service s3Service,
                                 SsmService ssmService, GetStackOutputRoleAuthorizer stackOutputRoles,
                                 CfnDynamicReferences dynamicReferences,
                                 ObjectMapper objectMapper, EmulatorConfig config,
                                 RegionResolver regionResolver, Clock clock,
                                 StorageFactory storageFactory,
                                 CloudFormationEventPublisher eventPublisher,
                                 WaitConditionSignals waitConditionSignals, StackHandlerAuthorizer stackHandlers) {
        this.dispatcher = dispatcher;
        this.stackHandlers = stackHandlers;
        this.waitConditionSignals = waitConditionSignals;
        waitConditionSignals.setWaitListener(executor);
        this.s3Service = s3Service;
        this.ssmService = ssmService;
        this.stackOutputRoles = stackOutputRoles;
        this.dynamicReferences = dynamicReferences;
        this.objectMapper = objectMapper;
        this.config = config;
        this.regionResolver = regionResolver;
        this.samTransformProcessor = new SamTransformProcessor(objectMapper);
        this.awsIncludeProcessor = new AwsIncludeProcessor(objectMapper, s3Service);
        this.clock = clock;
        this.eventPublisher = eventPublisher;
        this.stackBackend = storageFactory.create(
                "cloudformation", "cloudformation-stacks.json", new TypeReference<Map<String, Stack>>() {});
        this.exportBackend = storageFactory.create(
                "cloudformation", "cloudformation-exports.json", new TypeReference<Map<String, String>>() {});
    }

    @PostConstruct
    void loadPersistedState() {
        for (AccountAwareStorageBackend.AccountEntry<String> entry : exportBackend.scanAllAccountEntries(k -> true)) {
            exports.put(accountExportKey(entry.accountId(), entry.key()), entry.value());
        }
        for (AccountAwareStorageBackend.AccountEntry<Stack> entry : stackBackend.scanAllAccountEntries(k -> true)) {
            Stack stack = entry.value();
            if (stack.getAccountId() == null) {
                stack.setAccountId(entry.accountId());
            }
            stacks.put(stackKey(stack.getAccountId(), stack.getStackName(), stack.getRegion()), stack);
            if ("UPDATE_ROLLBACK_FAILED".equals(stack.getStatus())
                    || "UPDATE_ROLLBACK_IN_PROGRESS".equals(stack.getStatus())) {
                // A failed export write can leave the index behind the stack that ListExports serves.
                // Imports must read the same values until ContinueUpdateRollback repairs the index.
                stack.exportsSnapshot().forEach((name, value) ->
                        exports.put(accountExportKey(stack.getAccountId(), exportKey(stack.getRegion(), name)), value));
            }
        }
        if (!stacks.isEmpty() || !exports.isEmpty()) {
            LOG.infov("Loaded {0} CloudFormation stack(s) and {1} export(s) from storage",
                    stacks.size(), exports.size());
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
        createWorkers.shutdownNow();
    }

    private void persistStack(Stack stack) {
        String accountId = ownerAccount(stack);
        stack.setAccountId(accountId);
        stackBackend.putForAccount(accountId, stackStorageKey(stack.getStackName(), stack.getRegion()), stack);
    }

    private void unpersistStack(String accountId, String stackName, String region) {
        stackBackend.deleteForAccount(accountId, stackStorageKey(stackName, region));
    }

    private String ownerAccount(Stack stack) {
        // Persisted stacks are assigned their storage partition's account during startup. The
        // default is only a compatibility attribution for transient ownerless fixtures created
        // directly by callers of the service.
        return stack.getAccountId() != null ? stack.getAccountId() : config.defaultAccountId();
    }

    private String currentAccount() {
        return regionResolver.getAccountId();
    }

    /**
     * Sets a stack's termination protection (CloudFormation {@code UpdateTerminationProtection}).
     * Returns the stack so the caller can echo its {@code StackId}.
     */
    public Stack updateTerminationProtection(String stackName, boolean enabled, String region) {
        Stack stack = getStackOrThrow(stackName, region);
        stacks.compute(stackKey(ownerAccount(stack), stack.getStackName(), region), (key, existing) -> {
            stack.setEnableTerminationProtection(enabled);
            return existing;
        });
        persistStack(stack);
        return stack;
    }

    public void clearProtectionAfterRejectedCreate(String stackName, ChangeSet initial, String region) {
        String accountId = currentAccount();
        stacks.computeIfPresent(stackKey(accountId, stackName, region), (key, stack) -> {
            ChangeSet current = stack.getChangeSets().get(initial.getChangeSetName());
            if (stack.getStackId().equals(initial.getStackId())
                    && "REVIEW_IN_PROGRESS".equals(stack.getStatus())
                    && (current == null && stack.getChangeSets().isEmpty()
                            || current != null && current.getChangeSetId().equals(initial.getChangeSetId())
                            && ("AVAILABLE".equals(current.getExecutionStatus())
                                    || "UNAVAILABLE".equals(current.getExecutionStatus())))
                    && !runningExecutions.containsKey(stack.getStackId())) {
                stack.setEnableTerminationProtection(false);
                // Keep this rare rejection cleanup ordered before a concurrent delete unpersists it.
                persistStack(stack);
            }
            return stack;
        });
    }

    // ── Stack policy ──────────────────────────────────────────────────────────

    /**
     * Stores a stack's policy (CloudFormation {@code SetStackPolicy}). The checks run in AWS's order:
     * the stack's name, the policy source, the stack, the stack's state, then the policy itself.
     */
    public void setStackPolicy(String stackName, String body, String url, String region) {
        validateStackName(stackName);
        if (isNullOrEmpty(body) && isNullOrEmpty(url)) {
            // AWS's own spelling.
            throw new AwsException("ValidationError", "Ether StackPolicyURL or StackPolicyBody must be specified.", 400);
        }
        rejectBothPolicySources(body, url);
        Stack stack = stackForPolicy(stackName, region);
        refuseStackPolicyIn(stack);
        String policy = resolveStackPolicy(body, url, "");
        // Reading a StackPolicyURL takes time, so the state is checked again under the lock an
        // update or delete claims.
        stacks.compute(stackKey(ownerAccount(stack), stack.getStackName(), stack.getRegion()), (key, live) -> {
            refuseStackPolicyIn(stack);
            if (live != stack) {
                throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackName), 400);
            }
            stack.setStackPolicyBody(policy);
            // Persisted under the lock, so a delete that completes next cannot be undone by this write.
            persistStack(stack);
            return live;
        });
    }

    private void refuseStackPolicyIn(Stack stack) {
        String status = reportedStackStatus(stack);
        if (refusesUpdate(status) || "DELETE_COMPLETE".equals(status)) {
            throw new AwsException("ValidationError",
                    "SetStackPolicy cannot be called when stack is in the " + status + " state", 400);
        }
    }

    /** The stack's policy as it was submitted, or null when it has none. A deleted stack keeps it. */
    public String getStackPolicy(String stackName, String region) {
        validateStackName(stackName);
        return stackForPolicy(stackName, region).getStackPolicyBody();
    }

    /**
     * The policy a request supplies as {@code StackPolicyBody} or, read from S3, as
     * {@code StackPolicyURL}, or null when it supplies neither. {@code appliedWhen} completes AWS's
     * message for a policy that is not one. The check is structural: Floci stores a policy but does
     * not enforce it.
     */
    public String resolveStackPolicy(String body, String url, String appliedWhen) {
        rejectBothPolicySources(body, url);
        if (isNullOrEmpty(body) && isNullOrEmpty(url)) {
            return null;
        }
        String policy = isNullOrEmpty(url) ? body : fetchTemplateFromS3(url);
        if (!isStackPolicy(policy)) {
            throw new AwsException("ValidationError",
                    "Error validating stack policy" + appliedWhen + ": Invalid stack policy", 400);
        }
        return policy;
    }

    private static void rejectBothPolicySources(String body, String url) {
        if (!isNullOrEmpty(body) && !isNullOrEmpty(url)) {
            throw new AwsException("ValidationError", "You cannot specify both StackPolicyURL and StackPolicyBody", 400);
        }
    }

    private Stack stackForPolicy(String stackName, String region) {
        Stack stack = resolveStackForDescribe(stackName, region);
        if (stack == null) {
            throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackName), 400);
        }
        return stack;
    }

    /**
     * A JSON object that is empty or has a {@code Statement}: one statement object or a non-empty
     * array of them, each with an Allow or Deny {@code Effect} and not both {@code Action} and
     * {@code NotAction}. These are the shapes AWS refuses as "Invalid stack policy".
     */
    private boolean isStackPolicy(String policy) {
        JsonNode root;
        try {
            root = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(policy);
        } catch (JacksonException e) {
            return false;
        }
        if (root == null || !root.isObject()) {
            return false;
        }
        if (root.isEmpty()) {
            return true;
        }
        JsonNode statements = root.path("Statement");
        if (statements.isObject()) {
            return isPolicyStatement(statements);
        }
        if (!statements.isArray() || statements.isEmpty()) {
            return false;
        }
        for (JsonNode statement : statements) {
            if (!isPolicyStatement(statement)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isPolicyStatement(JsonNode statement) {
        String effect = JsonNodes.asText(statement.path("Effect"));
        return ("Allow".equalsIgnoreCase(effect) || "Deny".equalsIgnoreCase(effect))
                && !(statement.has("Action") && statement.has("NotAction"));
    }

    private static boolean isNullOrEmpty(String value) {
        return value == null || value.isEmpty();
    }

    // ── DescribeStacks ────────────────────────────────────────────────────────

    /** A delete accepted during execution is visible while resource cleanup waits for the execution to finish. */
    String reportedStackStatus(Stack stack) {
        return deferredDeletes.containsKey(stack.getStackId()) ? "DELETE_IN_PROGRESS" : stack.getStatus();
    }

    public List<Stack> describeStacks(String stackName, String region) {
        return describeStacks(stackName, region, currentAccount());
    }

    public List<Stack> describeStacks(String stackName, String region, String accountId) {
        if (stackName != null && !stackName.isBlank()) {
            Stack stack = resolveStackForDescribe(stackName, region, accountId);
            if (stack == null) {
                throw new AwsException("ValidationError",
                        "Stack with id " + stackName + " does not exist", 400);
            }
            return List.of(stack);
        }
        return stacks.values().stream()
                .filter(s -> accountId.equals(ownerAccount(s)) && region.equals(s.getRegion()))
                .sorted(Comparator.comparing(Stack::getCreationTime))
                .toList();
    }

    /**
     * The id of the live stack a name or a stack id names in the caller's account and the Region, its ARN with the id
     * CloudFormation minted, which IAM checks a request naming the stack on; empty when there is none. Reads only.
     */
    public Optional<String> stackArn(String stackNameOrArn, String region) {
        return Optional.ofNullable(resolveStack(stackNameOrArn, region, currentAccount())).map(Stack::getStackId);
    }

    /**
     * The tags of the live stack, or of the change set, stored under {@code arn} in the account and Region the ARN
     * names, by key, which IAM gives a resource-tag condition; empty when there is none. Reads only, matching the
     * stack's id or the change set's on the whole ARN.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cloudformation")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (resource.startsWith("stack/")) {
            Stack stack = resolveStack(arn, parsed.region(), parsed.accountId());
            return stack != null && arn.equals(stack.getStackId()) ? stack.tagsSnapshot() : Map.of();
        }
        if (!resource.startsWith("changeSet/")) {
            return Map.of();
        }
        try {
            Stack stack = findStackForChangeSetArn(arn, parsed.region(), parsed.accountId());
            ChangeSet changeSet = stack == null ? null
                    : stack.getChangeSets().get(resolveChangeSetName(arn, parsed.region(), parsed.accountId()));
            return changeSet == null || changeSet.getTags() == null ? Map.of() : Map.copyOf(changeSet.getTags());
        } catch (AwsException expected) {
            return Map.of();
        }
    }

    /**
     * The stack's current parameter values, or an empty map if it does not exist (yet). Used to
     * resolve {@code UsePreviousValue} on an update before the stack lookup that
     * {@code createChangeSet}/{@code executeChangeSet} would otherwise perform.
     */
    public Map<String, String> currentParameters(String stackName, String region) {
        Stack stack = resolveStack(stackName, region);
        return stack != null ? stack.parametersSnapshot() : Map.of();
    }

    /**
     * The status of a stack, or {@code null} when no stack of that name exists in the region.
     * Unlike {@link #describeStacks}, asking about a stack that is not there is not an error:
     * StackSet deployment uses this to decide what to do with an instance before it acts on it.
     */
    String stackStatus(String stackName, String region) {
        return stackStatus(stackName, region, currentAccount());
    }

    String stackStatus(String stackName, String region, String accountId) {
        Stack stack = resolveStack(stackName, region, accountId);
        return stack != null ? reportedStackStatus(stack) : null;
    }

    private static boolean isBeingDeleted(String status) {
        return "DELETE_IN_PROGRESS".equals(status) || "DELETE_COMPLETE".equals(status);
    }

    private static boolean deletionPreventsUpdate(String status) {
        return isBeingDeleted(status) || "DELETE_FAILED".equals(status);
    }

    /**
     * Whether the stack status prevents starting an update.
     *
     * <p>A status ending in {@code _IN_PROGRESS} says an operation owns the stack: a create, an
     * update, a rollback or the cleanup phase of a committed update. AWS refuses to start a second
     * one over it, and offers nothing that finishes a phase whose process is gone - DeleteStack is
     * the only way out of one. Refusing keeps every abandoned phase out of the next update's
     * transaction.
     *
     * <p>{@code ROLLBACK_COMPLETE} is terminal for a different reason: a create that failed rolled
     * its resources back, so the stack holds the name and nothing else, and only DeleteStack frees
     * it. The CDK CLI keys on this state and tells the user to delete the stack; a client that is
     * accepted here instead proceeds against a stack AWS would have rejected. It is matched exactly
     * rather than by suffix, because {@code UPDATE_ROLLBACK_COMPLETE} ends the same way and is a
     * perfectly updatable stack: it is where an update that failed and rolled back settles, and
     * retrying the update is how it is repaired.
     *
     * <p>{@code UPDATE_ROLLBACK_FAILED} is refused because the rollback of the last update left
     * resources in an unknown state, and an update would build on them. ContinueUpdateRollback
     * finishes that rollback, and DeleteStack removes the stack; both stay allowed.
     * A stack in {@code DELETE_FAILED} can retry deletion, including with retained resources.
     */
    static boolean refusesUpdate(String status) {
        return status != null
                && (status.endsWith("_IN_PROGRESS") || "ROLLBACK_COMPLETE".equals(status)
                        || "UPDATE_ROLLBACK_FAILED".equals(status) || "DELETE_FAILED".equals(status));
    }

    /**
     * Validates the template source of an {@code UpdateStack} or {@code CreateChangeSet} request:
     * {@code UsePreviousTemplate} excludes {@code TemplateBody} and {@code TemplateURL}, and
     * without it one of the two is required.
     */
    public void validateTemplateSource(String templateBody, String templateUrl, boolean usePreviousTemplate) {
        boolean hasTemplate = (templateBody != null && !templateBody.isBlank())
                || (templateUrl != null && !templateUrl.isBlank());
        if (usePreviousTemplate && hasTemplate) {
            throw new AwsException("ValidationError",
                    "UsePreviousTemplate cannot be specified together with TemplateBody or TemplateURL", 400);
        }
        if (!usePreviousTemplate && !hasTemplate) {
            throw new AwsException("ValidationError",
                    "Either Template URL or Template Body must be specified.", 400);
        }
    }

    /**
     * Creates an UPDATE change set from the template the stack currently holds, as submitted
     * rather than SAM- or Include-expanded, so executing it keeps {@code GetTemplate}'s Original
     * stage intact. The template is read outside the stack's lock, so the change set is only
     * recorded if no other update replaced it in the meantime; otherwise it is read again.
     */
    public ChangeSet createChangeSetFromPreviousTemplate(String stackName, String changeSetName,
                                                         Map<String, String> parameters,
                                                         List<String> capabilities, List<String> resourceTypes,
                                                         Map<String, String> tags, String region,
                                                         String stackPolicy) {
        return createChangeSetFromPreviousTemplate(stackName, changeSetName, parameters, capabilities,
                resourceTypes, tags, region, false, stackPolicy);
    }

    ChangeSet createChangeSetForRequestUsingPreviousTemplate(String stackName, String changeSetName,
                                                            Map<String, String> parameters, List<String> capabilities,
                                                            List<String> resourceTypes,
                                                            Map<String, String> tags, String region) {
        return createChangeSetFromPreviousTemplate(stackName, changeSetName, parameters, capabilities,
                resourceTypes, tags, region, true, null);
    }

    private ChangeSet createChangeSetFromPreviousTemplate(String stackName, String changeSetName,
                                                          Map<String, String> parameters, List<String> capabilities,
                                                          List<String> resourceTypes,
                                                          Map<String, String> tags, String region,
                                                          boolean explicitChangeSet, String stackPolicy) {
        String accountId = currentAccount();
        return createChangeSetAgainstCurrentStack(stackName, () -> {
            String previousTemplate = previousTemplateOf(getStackOrThrow(stackName, region, accountId));
            return createChangeSet(stackName, changeSetName, "UPDATE", previousTemplate, null,
                    parameters, capabilities, resourceTypes, tags, region, accountId, explicitChangeSet, true, false,
                    stackPolicy);
        });
    }

    private static String previousTemplateOf(Stack stack) {
        return stack.getOriginalTemplateBody() != null
                ? stack.getOriginalTemplateBody()
                : stack.getTemplateBody();
    }

    // ── CreateChangeSet ───────────────────────────────────────────────────────

    public ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                     String templateBody, String templateUrl,
                                     Map<String, String> parameters, List<String> capabilities,
                                     Map<String, String> tags, String region) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                parameters, capabilities, List.of(), tags, region, regionResolver.getAccountId(), false, false, false,
                null);
    }

    public ChangeSet createChangeSetForCreateStack(String stackName, String changeSetName,
                                                   String templateBody, String templateUrl,
                                                   Map<String, String> parameters, List<String> capabilities,
                                                   List<String> resourceTypes,
                                                   Map<String, String> tags, String region,
                                                   boolean enableTerminationProtection, String stackPolicy) {
        return createChangeSet(stackName, changeSetName, "CREATE", templateBody, templateUrl,
                parameters, capabilities, resourceTypes, tags, region, regionResolver.getAccountId(), false, false,
                enableTerminationProtection, stackPolicy);
    }

    public ChangeSet createChangeSetForUpdateStack(String stackName, String changeSetName,
                                                   String templateBody, String templateUrl,
                                                   Map<String, String> parameters, List<String> capabilities,
                                                   List<String> resourceTypes,
                                                   Map<String, String> tags, String region, String stackPolicy) {
        return createChangeSet(stackName, changeSetName, "UPDATE", templateBody, templateUrl,
                parameters, capabilities, resourceTypes, tags, region, regionResolver.getAccountId(), false, false,
                false, stackPolicy);
    }

    /**
     * Entry point for the {@code CreateChangeSet} operation itself, as opposed to the change sets
     * {@code CreateStack}/{@code UpdateStack}/StackSet deployment create internally and execute
     * immediately.
     *
     * <p>An explicit change set, and the implicit change set of a create, keeps the S3 snippets used
     * to prepare its processed template. A CREATE change set can attach to a stack already sitting
     * in {@code REVIEW_IN_PROGRESS}, because that status means "a CREATE
     * change set was created here and nobody has executed it yet" - the stack is a placeholder, not
     * a deployment. {@code aws cloudformation deploy} and SAM rely on this: {@code has_stack} in the
     * AWS CLI's deployer treats a {@code REVIEW_IN_PROGRESS} stack as nonexistent and sends a second
     * CREATE change set against it, which real CloudFormation accepts. Routing that exemption
     * through a separate entry point rather than the shared one keeps it off the implicit callers,
     * where a stack is only ever momentarily {@code REVIEW_IN_PROGRESS} - between {@link #newStack}
     * and the execute that immediately follows - and treating that window as reusable would let two
     * racing {@code CreateStack} requests both provision the same template.
     */
    public ChangeSet createChangeSetForRequest(String stackName, String changeSetName, String changeSetType,
                                               String templateBody, String templateUrl,
                                               Map<String, String> parameters, List<String> capabilities,
                                               List<String> resourceTypes,
                                               Map<String, String> tags, String region) {
        String accountId = regionResolver.getAccountId();
        return createChangeSetAgainstCurrentStack(stackName, () ->
                createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                        parameters, capabilities, resourceTypes, tags, region, accountId, true, false, false, null));
    }

    /** A null result means the stack changed before its change set could be recorded. */
    static ChangeSet createChangeSetAgainstCurrentStack(String stackName, Supplier<ChangeSet> attempt) {
        for (int i = 0; i < MAX_CHANGE_SET_CREATION_ATTEMPTS; i++) {
            ChangeSet created = attempt.get();
            if (created != null) {
                return created;
            }
        }
        throw new AwsException("ServiceUnavailable",
                "Stack " + stackName + " changed while creating the change set. Retry the request.", 503);
    }

    /**
     * Creates a change set whose condition-dependency preflight is evaluated in {@code accountId}'s
     * context. This matters for StackSet deployments: {@code createChangeSet} runs in the
     * administrator request scope, but the instance is executed in the target account, so a
     * condition using {@code AWS::AccountId} must be preflighted against the same target account the
     * execution will use. Otherwise a resource that is active in the target account is wrongly seen
     * as excluded and its dependents fail with a spurious "Unresolved resource dependencies" error.
     * This parameter changes only the preflight context; change-set and stack identifiers created here
     * remain scoped to the caller account, and the execution account is supplied separately.
     */
    public ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                     String templateBody, String templateUrl,
                                     Map<String, String> parameters, List<String> capabilities,
                                     Map<String, String> tags, String region, String accountId) {
        return createChangeSet(stackName, changeSetName, changeSetType, templateBody, templateUrl,
                parameters, capabilities, List.of(), tags, region, accountId, false, false, false, null);
    }

    private ChangeSet createChangeSet(String stackName, String changeSetName, String changeSetType,
                                      String templateBody, String templateUrl,
                                      Map<String, String> parameters, List<String> capabilities,
                                      List<String> resourceTypes,
                                      Map<String, String> tags, String region, String accountId,
                                      boolean explicitChangeSet, boolean fromPreviousTemplate,
                                      boolean enableTerminationProtection, String stackPolicy) {
        String resolvedTemplate = resolveTemplate(templateBody, templateUrl);
        JsonNode submitted = requireValidTemplate(resolvedTemplate);
        boolean isCreateType = "CREATE".equalsIgnoreCase(changeSetType);
        // An update names its stack by name or stack ID; the map is keyed by name. One that names no
        // live stack is keyed as given, so it lands in the missing-stack branch below.
        Stack live = isCreateType ? null : resolveStack(stackName, region, accountId);

        // Ahead of the transform and the preflight below, which both read the parameter values. A
        // request the claim below refuses for its stack alone (an update of a stack that is missing
        // or cannot be updated, a create over a name in use) gets that refusal instead: there is no
        // deployed value for its UsePreviousValue to keep.
        Stack named = isCreateType ? stacks.get(stackKey(accountId, stackName, region)) : live;
        String namedStatus = named == null ? null : reportedStackStatus(named);
        boolean refusedForItsStack = isCreateType
                ? named != null && !(explicitChangeSet && "REVIEW_IN_PROGRESS".equals(namedStatus))
                : named == null || "DELETE_COMPLETE".equals(namedStatus) || refusesUpdate(namedStatus);
        List<String> missingParameters = missingParameterNames(submitted, parameters);
        if (!refusedForItsStack) {
            requireNoMissingParameters(missingParameters);
        }

        // The preflight evaluates AWS::StackName and AWS::StackId as the execution will: an update
        // or a create attaching to a placeholder against that stack, any other create against the
        // id it is given below, allocated now. A create over a name in use is checked as that new
        // stack, never as the stack holding the name; an update of a missing stack, refused below,
        // with the name it gave and an empty id.
        boolean attaches = isCreateType && named != null && !refusedForItsStack;
        String createdStackId = isCreateType && !attaches ? newStackId(stackName, region, accountId) : null;
        Stack identity = isCreateType ? (attaches ? named : null) : live;
        String preflightStackName = identity != null ? identity.getStackName() : stackName;
        String preflightStackId = identity != null ? identity.getStackId()
                : createdStackId != null ? createdStackId : "";

        // Explicit change sets and the implicit change set a CreateStack runs both prepare what the
        // stack will deploy, so Processed is the transformed body while an execution waits for a
        // worker. An implicit update records what it deployed once it executes instead.
        boolean prepareProcessedTemplate = explicitChangeSet || isCreateType;
        ChangeSetIncludes includes = prepareProcessedTemplate
                ? RequestScopes.callAs(accountId, region, () -> captureChangeSetIncludes(
                        submitted, parameters, region, accountId, preflightStackName, preflightStackId))
                : ChangeSetIncludes.NONE;
        String previewBody = includes.body() != null ? includes.body() : resolvedTemplate;
        SamPreflight sam = includes.failureReason() != null ? new SamPreflight(includes.failureReason(), null)
                : RequestScopes.callAs(accountId, region,
                        () -> samTransformPreflight(stackName, previewBody, parameters, region));
        String transformFailure = sam.failureReason();

        // Reject an unresolvable or circular dependency graph up front, before any stack state is
        // created, so CreateStack/UpdateStack fail synchronously the way real CloudFormation does.
        if (includes.failureReason() == null) {
            validateGetStackOutputPlacement(previewBody, parameters, preflightStackName, preflightStackId,
                    region, accountId);
        }
        validateResourceDependencies(resolvedTemplate, parameters, preflightStackName, preflightStackId,
                region, accountId);

        // A CREATE change set against a name that already has a stack of any status - including
        // ROLLBACK_COMPLETE - is a real conflict: AWS requires an explicit DeleteStack before a
        // name can be reused, even when the existing stack already failed to create (see #2207).
        //
        // The one exception is a stack in REVIEW_IN_PROGRESS, and only for the CreateChangeSet
        // operation itself (see createChangeSetForRequest): that status means a CREATE change set
        // exists but has never been executed, so the stack is a placeholder the next CREATE change
        // set attaches to rather than a deployment to conflict with. The AWS CLI's `deploy` and SAM
        // both depend on it - their has_stack treats REVIEW_IN_PROGRESS as nonexistent and sends a
        // second CREATE change set, which real CloudFormation accepts.
        //
        // The existence check and the insert must be one atomic operation: compute() holds the
        // map's per-key lock for the whole call, so two CreateStack requests racing for the same
        // unused name can no longer both see "absent" and then share whichever Stack
        // computeIfAbsent settled on - the second one now finds the first's stack already there
        // and throws, instead of both executing the template concurrently. That race is also why
        // the exemption above is scoped to the explicit operation: on the CreateStack path every
        // brand-new stack is REVIEW_IN_PROGRESS for the moment between newStack() and the execute
        // that follows it, so exempting the status outright would hand the racing request the same
        // stack and reopen exactly this hole.
        //
        // Recording the change set happens inside the same remapping function, for the same reason.
        // Stack#changeSets is a plain LinkedHashMap, so two requests that legitimately share one
        // stack - two UPDATE change sets on a live stack, or two CREATE change sets attaching to the
        // same REVIEW_IN_PROGRESS placeholder - would otherwise both write it after the per-key lock
        // was already released, losing an accepted change set or corrupting the map's links. Only
        // persistStack() stays outside: it is storage I/O, and compute()'s contract is that the
        // remapping function does short, non-blocking work.
        String canonicalStackName = live == null ? stackName : live.getStackName();
        // Whether the update has nothing to change is decided here, outside compute(): it reads
        // AWS::Include fragments from S3, runs the SAM transform and resolves SSM parameters. Inside,
        // the verdict stands only if the stack still holds what it was reached against.
        DeployedState checked = isCreateType || live == null ? null : DeployedState.of(live);
        boolean unchangedWhenChecked = checked != null && transformFailure == null
                && submitsWhatTheStackHas(live, previewBody, parameters, tags, region);
        ChangeSet[] created = new ChangeSet[1];
        boolean[] unchanged = new boolean[1];
        Stack stack = stacks.compute(stackKey(accountId, canonicalStackName, region), (k, existing) -> {
            if (explicitChangeSet && existing != named && !includes.equals(ChangeSetIncludes.NONE)) {
                // The stack changed while reading S3. Resolve any AWS::StackId in the location again.
                return existing;
            }
            Stack target;
            if (existing == null) {
                if (!isCreateType) {
                    throw noStackToUpdate(stackName, region, accountId);
                }
                // The id the preflight saw; a placeholder that left the map since then has none.
                target = newStack(stackName,
                        createdStackId != null ? createdStackId : newStackId(stackName, region, accountId),
                        region, accountId);
                target.setEnableTerminationProtection(enableTerminationProtection);
                if (tags != null) target.getTags().putAll(tags);
            } else {
                String status = reportedStackStatus(existing);
                boolean reusableReviewPlaceholder =
                        explicitChangeSet && "REVIEW_IN_PROGRESS".equals(status);
                if (isCreateType && !reusableReviewPlaceholder) {
                    throw new AwsException("AlreadyExistsException",
                            "Stack [" + stackName + "] already exists", 400);
                }
                // A name whose stack has finished deleting names no live stack, even before it leaves the
                // map, and neither does a stack ID that is not the live stack's.
                if (!isCreateType && !stackName.equals(existing.getStackId())
                        && ("DELETE_COMPLETE".equals(status) || AwsArnUtils.isArn(stackName))) {
                    throw noStackToUpdate(stackName, region, accountId);
                }
                // The message is the one real CloudFormation emits, down to its own "can not"
                // spelling and the stack id carried as "Stack:<arn>" with no space: clients match
                // on this string.
                if (!isCreateType && (refusesUpdate(status) || "DELETE_COMPLETE".equals(status))) {
                    throw cannotBeUpdated(existing.getStackId(), status);
                }
                if (fromPreviousTemplate && !Objects.equals(templateBody, previousTemplateOf(existing))) {
                    return existing;
                }
                target = existing;
                unchanged[0] = unchangedWhenChecked && existing == live
                        && checked.equals(DeployedState.of(existing));
            }

            // A stack can finish creating while preflight reads the template.
            requireNoMissingParameters(missingParameters);
            if (existing == null && explicitChangeSet) {
                // SAM reads the placeholder event as soon as CreateChangeSet returns.
                addEvent(target, target.getStackName(), target.getStackId(),
                        STACK_TYPE, "REVIEW_IN_PROGRESS", USER_INITIATED);
            }

            ChangeSet cs = new ChangeSet();
            cs.setChangeSetId(AwsArnUtils.Arn.of("cloudformation", region, accountId, "changeSet/" + changeSetName + "/" + UUID.randomUUID()).toString());
            cs.setChangeSetName(changeSetName);
            cs.setStackName(canonicalStackName);
            cs.setStackId(target.getStackId());
            cs.setChangeSetType(changeSetType != null ? changeSetType : "UPDATE");
            cs.setTemplateBody(resolvedTemplate);
            cs.setIncludedTemplateBody(includes.body());
            cs.setParameters(parameters);
            cs.setCapabilities(capabilities);
            cs.setResourceTypes(resourceTypes);
            cs.setTags(tags);
            cs.setStackPolicyBody(stackPolicy);
            // A new stack policy alone is still an update.
            boolean newPolicy = stackPolicy != null && !stackPolicy.equals(target.getStackPolicyBody());
            if (transformFailure != null) {
                cs.setStatus("FAILED");
                cs.setExecutionStatus("UNAVAILABLE");
                cs.setStatusReason(transformFailure);
            } else if (unchanged[0] && !newPolicy) {
                cs.setStatus("FAILED");
                cs.setExecutionStatus("UNAVAILABLE");
                cs.setStatusReason(NO_CHANGES_REASON);
            } else {
                cs.setStatus("CREATE_COMPLETE");
                cs.setExecutionStatus("AVAILABLE");
                // An implicit update records what it deployed once it executes.
                if (prepareProcessedTemplate) {
                    cs.setProcessedTemplateBody(sam.expanded() != null
                            ? objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(sam.expanded())
                            : previewBody);
                }
            }
            // No operation runs on a stack that takes a change set, and what this one records carries
            // no token: CreateChangeSet's ClientToken is not a ClientRequestToken.
            target.setClientRequestToken(null);
            target.getChangeSets().put(changeSetName, cs);
            created[0] = cs;
            return target;
        });

        if (created[0] != null) {
            persistStack(stack);
        }
        return created[0];
    }

    /** What {@link #submitsWhatTheStackHas} compares an update against. */
    private record DeployedState(String template, Map<String, String> parameters,
                                 Map<String, String> resolvedParameters, Map<String, String> tags) {
        static DeployedState of(Stack stack) {
            return new DeployedState(stack.getTemplateBody(), stack.parametersSnapshot(),
                    stack.resolvedParametersSnapshot(), stack.tagsSnapshot());
        }
    }

    private static AwsException cannotBeUpdated(String stackId, String status) {
        return new AwsException("ValidationError", UPDATE_REFUSED.formatted(stackId, status), 400);
    }

    // AWS refuses a deleted stack's ID by its state, while a name, or an ID it never issued,
    // does not exist.
    private AwsException noStackToUpdate(String stackName, String region, String accountId) {
        Stack deleted = resolveDeletedStack(stackName, region, accountId);
        if (deleted != null) {
            return cannotBeUpdated(deleted.getStackId(), deleted.getStatus());
        }
        return new AwsException("ValidationError", "Stack with id " + stackName + " does not exist", 400);
    }

    /**
     * Whether an UPDATE has nothing to change: the template it submits comes to the same
     * {@link ComparedTemplate} as the stack's, with the values each is given, the stack's own tags
     * or none are sent, and the stack has no nested stack. CloudFormation then answers "No updates
     * are to be performed." A new Description, Metadata, Rules or an unused parameter, mapping or
     * condition is therefore not an update, while a change to an active output is, as on AWS. Neither is
     * unchanged a stack whose create or last update failed, or one still missing a resource, which an update creates.
     */
    private boolean submitsWhatTheStackHas(Stack stack, String templateBody, Map<String, String> parameters,
                                           Map<String, String> tags, String region) {
        if (stack.getTemplateBody() == null || templateBody == null) {
            return false;
        }
        Map<String, String> given = parameters == null ? Map.of() : parameters;
        JsonNode template = expandedUpdateTemplate(stack, templateBody, given, region);
        if (template == null) {
            return false;
        }
        requireDefinedDependencies(template.path("Resources"));
        if ("CREATE_FAILED".equals(stack.getStatus()) || "UPDATE_FAILED".equals(stack.getStatus())) {
            return false;
        }

        // An update that omits tags keeps the deployed tags. An empty set removes them.
        if (tags != null && !tags.equals(stack.tagsSnapshot())) {
            return false;
        }
        JsonNode deployedTemplate = parsedOrNull(stack.getTemplateBody());
        if (deployedTemplate == null) {
            return false;
        }
        try {
            // A nested stack is always updated, whether or not its template changed: AWS reads the
            // child template again and reports the nested stack as a change on every update.
            for (JsonNode resource : template.path("Resources")) {
                if (STACK_TYPE.equals(JsonNodes.asText(resource.path("Type")))) {
                    return false;
                }
            }
            Map<String, String> submitted = resolveSsmParameters(template,
                    resolveDefaultParameters(template, given), region);
            ObjectNode deployed = comparedDeployedTemplate(stack, deployedTemplate, region);
            Set<String> activeIds = new HashSet<>(deployed.path("Resources").propertyNames());
            return deployedResourceIds(stack.resourcesSnapshot()).containsAll(activeIds)
                    && deployed.equals(comparedTemplate(template, submitted, stack, region, false,
                            currentDynamicReferences(stack, region)));
        } catch (AwsException e) {
            // Execution reports an SSM parameter or dynamic reference it cannot resolve.
            LOG.debugv("Treating an update as a change; its template did not process: {0}", e.getMessage());
            return false;
        }
    }

    /** The resources the stack has, without the ones an update creates because their create failed. */
    private static Set<String> deployedResourceIds(Map<String, StackResource> resources) {
        Map<String, StackResource> deployed = new LinkedHashMap<>(resources);
        deployed.values().removeIf(CloudFormationService::retriesCreate);
        return deployed.keySet();
    }

    private JsonNode expandedUpdateTemplate(Stack stack, String templateBody, Map<String, String> parameters,
                                            String region) {
        JsonNode submitted = parsedOrNull(templateBody);
        if (submitted == null) {
            return null;
        }
        try {
            JsonNode template = mergeAwsIncludes(submitted, parameters, region, ownerAccount(stack),
                    stack.getStackName(), stack.getStackId());
            if (samTransformProcessor.hasSamTransform(template)) {
                return samTransformProcessor.expandSamTemplate(template,
                        samTransformParameters(template, parameters, region),
                        regionResolver.partitionForRegion(region));
            }
            return template;
        } catch (AwsException e) {
            // Execution owns transform failures and records them on the stack.
            LOG.debugv("Could not expand the template for update comparison: {0}", e.getMessage());
            return null;
        }
    }

    /**
     * {@code templateBody} parsed, or {@code null} when it does not parse: as for
     * validateResourceDependencies, the operation that processes it reports the parser's error.
     */
    private JsonNode parsedOrNull(String templateBody) {
        try {
            return parseTemplate(templateBody);
        } catch (Exception e) {
            LOG.debugv("Not comparing a template that did not parse: {0}", e.getMessage());
            return null;
        }
    }

    /**
     * The stack's deployed template as {@link ComparedTemplate} compares it, with the parameter
     * values and the dynamic reference values it was deployed with. A stack persisted before
     * resolved parameter values or dynamic reference digests were kept compares as different from
     * any update, which converges it and records them for the next time.
     */
    private ObjectNode comparedDeployedTemplate(Stack stack, JsonNode deployedTemplate, String region) {
        return comparedDeployedTemplate(stack, deployedTemplate, deployedParameters(stack), region, new HashSet<>());
    }

    /**
     * As above, collecting into {@code noEvidenceForms} every form made up for a reference the stack
     * holds no digest for. They are told apart by identity, never by their text, which a value could
     * share.
     */
    private ObjectNode comparedDeployedTemplate(Stack stack, JsonNode deployedTemplate,
                                                Map<String, String> parameters, String region,
                                                Set<String> noEvidenceForms) {
        Map<String, String> digests = stack.dynamicReferenceDigestsSnapshot();
        return comparedTemplate(deployedTemplate, parameters, stack, region, true, value -> {
            String digest = digests.get(value);
            // A digest of "unresolvable" is what an older record may hold; it is no evidence either.
            if (digest == null || digest.startsWith(UNRESOLVABLE_PREFIX)) {
                digest = UNRECORDED_DIGEST_PREFIX + UUID.randomUUID();
                noEvidenceForms.add(digest);
            }
            return digest;
        });
    }

    /**
     * Starts the compared form made up for a dynamic reference whose value the stack never recorded
     * (or could not resolve when it recorded). Such a form differs from any update by construction,
     * so it is no evidence about the old value. It only builds the text; the forms are recognised by
     * the set {@code comparedDeployedTemplate} fills.
     */
    private static final String UNRECORDED_DIGEST_PREFIX = "unrecorded ";

    /** Starts the compared form made up for a dynamic reference that did not resolve. */
    private static final String UNRESOLVABLE_PREFIX = "unresolvable ";

    /** The parameter values the stack's template was deployed with. */
    private static Map<String, String> deployedParameters(Stack stack) {
        return stack.resolvedParametersSnapshot().isEmpty()
                ? stack.parametersSnapshot() : stack.resolvedParametersSnapshot();
    }

    /**
     * What each dynamic reference resolves to now, as the stack keeps it. An ssm-secure reference
     * resolves too, wherever it is, since only the digest is kept: AWS::RDS::DBInstance resolves its
     * master credentials with them.
     */
    private UnaryOperator<String> currentDynamicReferences(Stack stack, String region) {
        return currentDynamicReferences(stack, region, new HashSet<>());
    }

    /** As above, collecting into {@code unresolvable} the forms made up for references that did not resolve. */
    private UnaryOperator<String> currentDynamicReferences(Stack stack, String region, Set<String> unresolvable) {
        return value -> {
            try {
                return dynamicReferenceDigest(stack, dynamicReferences.resolveDynamicReferences(value, region, true));
            } catch (AwsException | IllegalStateException e) {
                // What CfnDynamicReferences cannot resolve fails the operation when it runs; until
                // then it is something to change. Only the reference text is logged, never a value.
                LOG.warnv("Stack {0}: a dynamic reference did not resolve ({1}): {2}", stack.getStackName(),
                        String.join(", ", CfnDynamicReferences.referencesIn(value)), e.getMessage());
                String form = UNRESOLVABLE_PREFIX + UUID.randomUUID();
                unresolvable.add(form);
                return form;
            }
        };
    }

    /**
     * Keeps, for the next update to compare against, what each dynamic reference in the template
     * the stack now has resolves to, keyed as {@link ComparedTemplate} hands them over. Run when an
     * operation commits, so one that fails and rolls back records nothing and the stack keeps what
     * its last deployment recorded; a reference the template no longer has is dropped.
     */
    private void recordDynamicReferenceDigests(Stack stack, JsonNode template, String region) {
        Set<String> unresolvable = new HashSet<>();
        UnaryOperator<String> current = currentDynamicReferences(stack, region, unresolvable);
        Map<String, String> digests = new LinkedHashMap<>();
        try {
            comparedTemplate(template, deployedParameters(stack), stack, region, true, value -> {
                String digest = current.apply(value);
                // A reference that did not resolve is recorded as nothing, so it reads as unrecorded.
                if (!unresolvable.contains(digest)) {
                    digests.put(value, digest);
                }
                return digest;
            });
        } catch (AwsException e) {
            // Nothing recorded compares as a change, which the next update converges and records.
            LOG.warnv("Stack {0}: recording no dynamic reference digests; the template did not resolve: {1}",
                    stack.getStackName(), e.getMessage());
            digests.clear();
        }
        stack.replaceDynamicReferenceDigests(digests);
    }

    /**
     * What a dynamic reference resolved to, as the stack keeps it: an HMAC-SHA256 under a random
     * key of the stack's own, so no value is stored, and the same value on two stacks does not
     * compare equal.
     */
    private static String dynamicReferenceDigest(Stack stack, String resolved) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stack.dynamicReferenceKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(resolved.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /** @param deployed whether {@code template} is the one the stack has, rather than one submitted for it */
    private ObjectNode comparedTemplate(JsonNode template, Map<String, String> params, Stack stack,
                                        String region, boolean deployed, UnaryOperator<String> dynamicReferenceValue) {
        String accountId = ownerAccount(stack);
        Map<String, Boolean> conditions = resolveConditions(template, params, stack, region, accountId);
        Map<String, JsonNode> mappings = new HashMap<>();
        template.path("Mappings").properties().iterator().forEachRemaining(e -> mappings.put(e.getKey(), e.getValue()));
        // No dynamic reference resolver: ComparedTemplate hands each reference to dynamicReferenceValue.
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(accountId, region,
                stack.getStackName(), stack.getStackId(), params, Map.of(), Map.of(), conditions, mappings,
                objectMapper, name -> null);
        if (deployed) {
            engine.readingDeployedTemplate();
        }
        return ComparedTemplate.of(template, objectMapper, engine, conditions, dynamicReferenceValue);
    }

    /**
     * Returns the change set's {@code StatusReason} when {@code templateBody} declares the SAM
     * transform and that transform fails, {@code null} when the transform is absent or succeeds.
     * The wrapping sentence mirrors real CloudFormation's own framing, measured against real AWS,
     * us-east-1: {@code "Transform AWS::Serverless-2016-10-31 failed with: Invalid Serverless
     * Application Specification document. Number of errors found: 1. "} followed by the
     * transform's own per-resource message. The count is always 1: {@code expandSamTemplate}
     * throws on the first bad resource rather than accumulating them.
     */
    private SamPreflight samTransformPreflight(String stackName, String templateBody, Map<String, String> parameters,
                                               String region) {
        JsonNode template;
        try {
            template = parseTemplate(templateBody);
        } catch (Exception e) {
            // Template parse failures are reported by validateResourceDependencies and by
            // execution itself, with their own messages; not this transform-specific one.
            return SamPreflight.NONE;
        }
        if (!samTransformProcessor.hasSamTransform(template)) {
            return SamPreflight.NONE;
        }
        JsonNode expanded;
        try {
            expanded = samTransformProcessor.expandSamTemplate(template,
                    samTransformParameters(template, parameters, region), regionResolver.partitionForRegion(region));
        } catch (AwsException e) {
            return new SamPreflight("Transform AWS::Serverless-2016-10-31 failed with: Invalid Serverless "
                    + "Application Specification document. Number of errors found: 1. "
                    + e.getMessage(), null);
        } catch (Exception e) {
            // Anything other than the transform's own validation error (a ClassCastException or
            // NPE from inside expandSamTemplate) is a real bug, not a template-authoring mistake.
            // Swallowing it here would report the change set CREATE_COMPLETE while the same
            // exception resurfaces unlogged when the change set is later executed. Log it with the
            // stack name and let it fail loud instead.
            LOG.errorv("Stack {0} SAM transform preflight failed unexpectedly: {1}",
                    stackName, e.getMessage());
            throw e;
        }
        // The transform succeeded but produced a template CloudFormation rejects: AWS fails the
        // change set with the template error itself, not a transform failure.
        try {
            requireStringConditionReferencesIn(expanded);
        } catch (AwsException e) {
            return new SamPreflight(e.getMessage(), null);
        }
        return new SamPreflight(null, expanded);
    }

    /** A change set's SAM transform check: why it fails, or the expanded template when there is one. */
    private record SamPreflight(String failureReason, JsonNode expanded) {
        static final SamPreflight NONE = new SamPreflight(null, null);
    }

    // ── DescribeChangeSet ─────────────────────────────────────────────────────

    public ChangeSet describeChangeSet(String stackName, String changeSetName, String region) {
        Stack stack = getStackForChangeSet(stackName, changeSetName, region, currentAccount());
        return getChangeSetOrThrow(stack, changeSetName, region, currentAccount());
    }

    /**
     * Computes the per-resource changes a change set would apply, by diffing its template against
     * the stack's currently deployed template. CREATE-type change sets (and stacks that have never
     * executed a template) report every resource with a truthy {@code Condition} as an Add.
     */
    public List<ResourceChange> computeChangeSetChanges(ChangeSet cs, String region) {
        return computeChangeSetChanges(cs, region, null);
    }

    /**
     * As above. When {@code comparedProperties} is given, it receives for each modified resource the
     * {@code Properties} of the forms the diff compared, previous then current, so an update can tell
     * which of a resource's properties changed. A resource diffed on its definitions as written, or
     * modified only because it reads a replaced resource or a changed attribute, gets no entry.
     */
    private List<ResourceChange> computeChangeSetChanges(ChangeSet cs, String region,
                                                         Map<String, JsonNode[]> comparedProperties) {
        if ("FAILED".equals(cs.getStatus())) {
            return List.of();
        }
        Stack stack = getStackOrThrow(cs.getStackName(), region);
        String accountId = ownerAccount(stack);
        try {
            JsonNode newTemplate = parseTemplate(cs.templateForExecution());
            // Merge Fn::Transform/AWS::Include snippets before SAM expansion, matching AWS order:
            // an included fragment may itself carry SAM resources.
            newTemplate = mergeAwsIncludes(newTemplate, cs.getParameters(), region, accountId,
                    stack.getStackName(), stack.getStackId());
            if (samTransformProcessor.hasSamTransform(newTemplate)) {
                // The deployed stack's template is always the SAM-expanded form (see
                // executeTemplate); comparing the change set's raw SAM source against it would
                // report every SAM-generated resource as Add/Remove even on a no-op update.
                newTemplate = samTransformProcessor.expandSamTemplate(newTemplate,
                        samTransformParameters(newTemplate, cs.getParameters(), region),
                        regionResolver.partitionForRegion(region));
            }
            JsonNode newResources = newTemplate.path("Resources");
            boolean createType = "CREATE".equalsIgnoreCase(cs.getChangeSetType())
                    || stack.getTemplateBody() == null;
            JsonNode oldTemplate = createType
                    ? null
                    : parseTemplate(stack.getTemplateBody());
            JsonNode oldResources = oldTemplate != null
                    ? oldTemplate.path("Resources")
                    : objectMapper.createObjectNode();

            Map<String, String> oldParams = stack.parametersSnapshot();
            // Prefer the SSM-resolved values captured by the last executeTemplate run; fall back to
            // the raw parameters for stacks persisted before resolvedParameters existed.
            Map<String, String> resolvedSnapshot = stack.resolvedParametersSnapshot();
            Map<String, String> oldResolvedParams = resolvedSnapshot.isEmpty() ? oldParams : resolvedSnapshot;
            // A parameter omitted from the update falls back to the template's Default when
            // ExecuteChangeSet actually runs it, so the preview must resolve the same defaults or
            // it will under-report changes to resources that depend on that fallback value.
            Map<String, String> newParams = resolveDefaultParameters(newTemplate,
                    cs.getParameters() != null ? cs.getParameters() : Map.of());
            // ExecuteChangeSet also resolves AWS::SSM::Parameter::Value<String> parameters, and
            // their list forms, against the live Parameter Store before applying resource changes,
            // and the stored SSM value can drift between deploys even when the referencing
            // parameter name is unchanged. Diff on the resolved values, like execution does, so the
            // preview agrees with what actually gets applied. A preview must not fail harder than
            // the operation it previews though: if the referenced SSM parameter is missing, fall
            // back to the unresolved values here and let ExecuteChangeSet raise that
            // ValidationError when it actually resolves them.
            Map<String, String> ssmResolvedNewParams;
            try {
                ssmResolvedNewParams = resolveSsmParameters(newTemplate, newParams, region);
            } catch (AwsException e) {
                ssmResolvedNewParams = newParams;
            }
            final Map<String, String> newResolvedParams = ssmResolvedNewParams;

            // A resource whose Condition depends on a changed parameter can flip from excluded to
            // included (or back) even when its own definition text is unchanged; ExecuteChangeSet
            // applies that as an Add or Remove (see hasRemovedOrConditionFalseResources /
            // deleteRemovedOrConditionFalseResources), so the preview must evaluate Conditions too
            // rather than only scanning each resource's own Ref/Sub usage. A resource is "active" in
            // the deployed stack precisely when deployedResourceIds lists it: present, and not a
            // failed create, which the update creates again.
            Map<String, Boolean> newConditions = resolveConditions(
                    newTemplate, newResolvedParams, stack, region, regionResolver.getAccountId());
            Map<String, StackResource> liveResources = stack.resourcesSnapshot();
            Set<String> deployedIds = deployedResourceIds(liveResources);

            Deployment deployed = comparedDeployment(stack, region, oldTemplate, oldResolvedParams,
                    liveResources, newTemplate, newResolvedParams, newConditions);
            // What an update paused in UPDATE_FAILED did not reach is as the last stable deployment left it.
            // The stack's template is the one that failed, which says nothing about these.
            StackUpdateSnapshot stableState = createType ? null : stack.getUpdateRollbackSnapshot();
            Set<String> pendingIds = pendingResourceIds(stack, stableState, region, accountId);
            Deployment stable = pendingIds.isEmpty() ? deployed : comparedDeployment(stack, region,
                    parseTemplate(stableState.templateBody()), stableState.deployedParameters(),
                    stableState.resources(), newTemplate, newResolvedParams, newConditions);
            Function<String, Deployment> comparedWith = id -> pendingIds.contains(id) ? stable : deployed;
            Set<String> replacedResourceIds = new HashSet<>();
            // The resources the update may replace, for the preview only: execution adds what reads a
            // replaced resource once it knows that the resource was replaced.
            Set<String> conditionalResourceIds = new HashSet<>();
            List<ResourceChange> changes = new ArrayList<>();
            newResources.properties().iterator().forEachRemaining(e -> {
                String logicalId = e.getKey();
                JsonNode newDef = e.getValue();
                String resourceType = JsonNodes.asText(newDef.path("Type"));
                Deployment deployment = comparedWith.apply(logicalId);
                JsonNode[] compared = deployment.compared();
                JsonNode oldDef = deployment.resources().get(logicalId);
                String newConditionName = JsonNodes.asText(newDef.path("Condition"), null);
                boolean newActive = newConditionName == null
                        || newConditions.getOrDefault(newConditionName, false);
                boolean wasDeployed = deployedIds.contains(logicalId);
                if (wasDeployed && !newActive) {
                    // Condition flipped true -> false: the definition text is unchanged, but
                    // ExecuteChangeSet deletes the resource (see deleteRemovedOrConditionFalseResources).
                    changes.add(removal(liveResources.get(logicalId)));
                    return;
                }
                if (oldDef == null) {
                    if (wasDeployed) {
                        // One that a paused update made and a later one did not reach has no definition on record,
                        // so nothing says that a create-only value of it differs. Its type is on record.
                        boolean typeChanged = !resourceType.equals(liveResources.get(logicalId).getResourceType());
                        if (typeChanged) {
                            replacedResourceIds.add(logicalId);
                        }
                        changes.add(new ResourceChange("Modify", logicalId, resourcePhysicalId(stack, logicalId),
                                resourceType, typeChanged ? REPLACEMENT_TRUE : REPLACEMENT_FALSE));
                    } else if (newActive) {
                        changes.add(new ResourceChange("Add", logicalId, null, resourceType, null));
                    }
                    return;
                }
                if (!wasDeployed && newActive) {
                    // Condition flipped false -> true: never created before, ExecuteChangeSet creates
                    // it now.
                    changes.add(new ResourceChange("Add", logicalId, null, resourceType, null));
                } else if (newActive
                        && ((compared[0] != null
                                ? !compared[0].path(logicalId).equals(compared[1].path(logicalId))
                                : !oldDef.equals(newDef)
                                        || referencesAnyParameter(newDef, deployment.changedParams())
                                        || referencesAnyCondition(newDef, deployment.changedConditions()))
                        || STACK_TYPE.equals(resourceType)
                        // It holds what an earlier paused update gave it, so the stable definition changes it back.
                        || pendingIds.contains(logicalId)
                                && changedWhilePaused(stack, stableState, liveResources.get(logicalId)))) {
                    boolean typeChanged = !JsonNodes.asText(oldDef.path("Type")).equals(resourceType);
                    // One that a moved attribute alone replaces is left to the pass below, which knows every change.
                    ReplacementDecider decider = deployment.replacementDecider();
                    boolean replacement = typeChanged || decider.decide(resourceType, logicalId, oldDef, newDef)
                            && decider.decideUnmoved(resourceType, logicalId, oldDef, newDef);
                    if (replacement) {
                        replacedResourceIds.add(logicalId);
                    }
                    if (comparedProperties != null && compared[0] != null) {
                        comparedProperties.put(logicalId, new JsonNode[] {
                                compared[0].path(logicalId).path("Properties"),
                                compared[1].path(logicalId).path("Properties")});
                    }
                    JsonNode comparedOld = compared[0] != null ? compared[0].path(logicalId) : null;
                    JsonNode comparedNew = compared[0] != null ? compared[1].path(logicalId) : null;
                    // Details are descriptive and only DescribeChangeSet reads them: execution (which passes
                    // comparedProperties) must not be able to fail on them.
                    List<ChangeDetail> details = comparedProperties != null ? List.of()
                            : changeDetails(resourceType, logicalId, oldDef, newDef, comparedOld, comparedNew,
                                    deployment.changedParams(), deployment.changedConditions(),
                                    deployment.replacementDecider());
                    boolean conditional = !replacement && details.stream()
                            .anyMatch(detail -> RECREATION_CONDITIONALLY.equals(detail.requiresRecreation()));
                    if (conditional) {
                        conditionalResourceIds.add(logicalId);
                    }
                    changes.add(new ResourceChange("Modify", logicalId,
                            resourcePhysicalId(stack, logicalId), resourceType,
                            replacement ? REPLACEMENT_TRUE
                                    : conditional ? REPLACEMENT_CONDITIONAL : REPLACEMENT_FALSE,
                            changeScope(details), details));
                }
            });
            oldResources.properties().iterator().forEachRemaining(e -> {
                if (!newResources.has(e.getKey())) {
                    changes.add(new ResourceChange("Remove", e.getKey(),
                            resourcePhysicalId(stack, e.getKey()),
                            JsonNodes.asText(e.getValue().path("Type")), null));
                }
            });
            if (stableState != null) {
                // The failed template already left these out, and the update that failed did not get to delete them.
                deployedIds.stream().filter(id -> !newResources.has(id) && !oldResources.has(id))
                        .forEach(id -> changes.add(removal(liveResources.get(id))));
            }

            Set<String> alreadyChangedIds = changes.stream()
                    .map(ResourceChange::logicalResourceId)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            Map<String, Set<String>> inPlaceChangedAttributes = new HashMap<>();
            for (ResourceChange change : changes) {
                if ("Modify".equals(change.action()) && !replacedResourceIds.contains(change.logicalResourceId())) {
                    String logicalId = change.logicalResourceId();
                    JsonNode oldDef = comparedWith.apply(logicalId).resources().get(logicalId);
                    JsonNode newDef = newResources.get(logicalId);
                    String resourceType = newDef != null ? JsonNodes.asText(newDef.path("Type")) : "";
                    Set<String> attrs = expectedChangedAttributes(resourceType, oldDef, newDef);
                    if (!attrs.isEmpty()) {
                        inPlaceChangedAttributes.put(logicalId, attrs);
                    }
                }
            }

            if (!replacedResourceIds.isEmpty() || !conditionalResourceIds.isEmpty()
                    || !inPlaceChangedAttributes.isEmpty() || !pendingIds.isEmpty()) {
                Set<String> allResourceIds = new LinkedHashSet<>();
                newResources.propertyNames().iterator().forEachRemaining(allResourceIds::add);
                Map<String, String> physicalIds = new HashMap<>();
                for (StackResource resource : liveResources.values()) {
                    if (resource.getPhysicalId() != null) {
                        physicalIds.put(resource.getLogicalId(), resource.getPhysicalId());
                    }
                }
                CloudFormationTemplateEngine dependencyEngine = new CloudFormationTemplateEngine(
                        ownerAccount(stack), region, stack.getStackName(), stack.getStackId(),
                        newResolvedParams, physicalIds, Map.of(), newConditions, Map.of(), objectMapper, null);

                // What a paused update did not reach reads the attributes that update moved only now.
                Map<String, Set<String>> attributesMovedWhilePaused = pendingIds.isEmpty() ? Map.of()
                        : attributesMovedSince(stableState, liveResources, newResources, newConditions,
                                dependencyEngine);
                attributesMovedWhilePaused.forEach((id, names) -> {
                    if (pendingIds.contains(id) && alreadyChangedIds.contains(id)
                            && !replacedResourceIds.contains(id)) {
                        inPlaceChangedAttributes.computeIfAbsent(id, key -> new HashSet<>()).addAll(names);
                    }
                });
                Function<String, Map<String, Set<String>>> changedAttributes = id -> pendingIds.contains(id)
                        ? union(inPlaceChangedAttributes, attributesMovedWhilePaused) : inPlaceChangedAttributes;

                List<String> sortedLogicalIds = topologicalSort(newResources, newConditions).sorted();
                Set<String> dependencyDetailIds = new HashSet<>();
                // What this update changes, and what reads it, directly or through another resource.
                Set<String> mayChangeIds = new HashSet<>(alreadyChangedIds);
                boolean anyNewChange = true;
                while (anyNewChange) {
                    anyNewChange = false;
                    for (String logicalId : sortedLogicalIds) {
                        JsonNode newDef = newResources.get(logicalId);
                        String newConditionName = JsonNodes.asText(newDef.path("Condition"), null);
                        boolean newActive = newConditionName == null
                                || newConditions.getOrDefault(newConditionName, false);
                        if (!newActive || !deployedIds.contains(logicalId)) {
                            continue;
                        }
                        Set<String> propertyDependencies = new LinkedHashSet<>();
                        collectDependencies(newDef.path("Properties"), allResourceIds, propertyDependencies, newConditions);
                        boolean readsWhatMayChange = propertyDependencies.stream().anyMatch(mayChangeIds::contains);
                        if (readsWhatMayChange) {
                            mayChangeIds.add(logicalId);
                        }

                        boolean dependsOnReplaced = propertyDependencies.stream().anyMatch(replacedResourceIds::contains);
                        boolean dependsOnConditional = propertyDependencies.stream()
                                .anyMatch(conditionalResourceIds::contains);
                        boolean referencesChangedAttr = !dependsOnReplaced && referencesAnyAttribute(
                                newDef.path("Properties"), changedAttributes.apply(logicalId), newConditions,
                                dependencyEngine);

                        if (dependsOnReplaced || dependsOnConditional || referencesChangedAttr) {
                            String resourceType = JsonNodes.asText(newDef.path("Type"));
                            Deployment deployment = comparedWith.apply(logicalId);
                            JsonNode oldDef = deployment.resources().get(logicalId);
                            boolean typeChanged = oldDef != null && !JsonNodes.asText(oldDef.path("Type")).equals(resourceType);

                            JsonNode props = newDef.path("Properties");
                            BiPredicate<JsonNode, Set<String>> readsAnyOf = (subtree, ids) -> {
                                Set<String> fieldDeps = new LinkedHashSet<>();
                                collectDependencies(subtree, allResourceIds, fieldDeps, newConditions);
                                return fieldDeps.stream().anyMatch(ids::contains);
                            };
                            boolean createOnlyReferencesReplaced = anyCreateOnlyValue(resourceType, props,
                                    subtree -> readsAnyOf.test(subtree, replacedResourceIds));

                            ReplacementDecider decider = deployment.replacementDecider();
                            boolean differs = oldDef != null
                                    && decider.decide(resourceType, logicalId, oldDef, newDef);
                            // A value that differs by a moved attribute alone may be the stable one again once this
                            // update has changed what the attribute comes from.
                            boolean mayReturn = differs && readsWhatMayChange
                                    && !decider.decideUnmoved(resourceType, logicalId, oldDef, newDef);
                            boolean replacement = typeChanged || differs && !mayReturn
                                    || createOnlyReferencesReplaced;
                            // A create-only value that reads an attribute the update changes in place, or a
                            // resource the update may replace, may or may not move: only the update knows, as
                            // AWS's Conditional says.
                            Predicate<JsonNode> mayMove = subtree -> readsAnyOf.test(subtree, conditionalResourceIds)
                                    || referencesAnyAttribute(subtree, inPlaceChangedAttributes, newConditions,
                                            dependencyEngine);
                            boolean conditional = !replacement && (mayReturn
                                    || anyCreateOnlyValue(resourceType, props, mayMove)
                                    || dispatcher.conditionallyReplacingProperties(resourceType).stream()
                                            .map(props::path)
                                            .anyMatch(mayMove.or(value -> readsAnyOf.test(value, replacedResourceIds))));
                            String replacementState = replacement ? REPLACEMENT_TRUE
                                    : conditional ? REPLACEMENT_CONDITIONAL : REPLACEMENT_FALSE;
                            if (comparedProperties == null && oldDef != null && !typeChanged) {
                                dependencyDetailIds.add(logicalId);
                            }
                            if (replacement && replacedResourceIds.add(logicalId)) {
                                anyNewChange = true;
                            }
                            if (conditional && comparedProperties == null && conditionalResourceIds.add(logicalId)) {
                                anyNewChange = true;
                            }
                            if (alreadyChangedIds.contains(logicalId)) {
                                raiseReplacement(changes, logicalId, replacementState);
                            } else {
                                alreadyChangedIds.add(logicalId);
                                mayChangeIds.add(logicalId);
                                changes.add(new ResourceChange("Modify", logicalId,
                                        resourcePhysicalId(stack, logicalId), resourceType, replacementState));
                                anyNewChange = true;
                                Set<String> attrs = expectedChangedAttributes(resourceType, oldDef, newDef);
                                if (!attrs.isEmpty()) {
                                    inPlaceChangedAttributes.put(logicalId, attrs);
                                }
                            }
                        }
                    }
                }
                if (!dependencyDetailIds.isEmpty()) {
                    Map<String, String> replacementStates = new HashMap<>();
                    for (ResourceChange change : changes) {
                        if (replacementRank(change.replacement()) > 0) {
                            replacementStates.put(change.logicalResourceId(), change.replacement());
                        }
                    }
                    changes.replaceAll(change -> {
                        String logicalId = change.logicalResourceId();
                        if (!dependencyDetailIds.contains(logicalId)) {
                            return change;
                        }
                        Deployment deployment = comparedWith.apply(logicalId);
                        return change.withDependencyDetails(deployment.replacementDecider().dependencyDetails(
                                change.resourceType(), logicalId, deployment.resources().get(logicalId),
                                newResources.get(logicalId),
                                subtree -> changedResourceReads(subtree, replacementStates,
                                        changedAttributes.apply(logicalId), newConditions, dependencyEngine)));
                    });
                }
            }
            if (comparedProperties == null) {
                changes.replaceAll(ResourceChange::withAutomaticNestedStack);
            }
            return changes;
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("ValidationError",
                    "Unable to compute changes for change set " + cs.getChangeSetName()
                            + ": " + e.getMessage(), 400);
        }
    }

    /** The change of an update that deletes {@code resource}. */
    private static ResourceChange removal(StackResource resource) {
        return new ResourceChange("Remove", resource.getLogicalId(), resource.getPhysicalId(),
                resource.getResourceType(), null);
    }

    /**
     * The attributes that {@code definitions} read and that have another value in {@code resources} than in {@code
     * stableState}, by logical ID. Each is looked up by its name, as an update that runs beside a preview adds and
     * removes attributes.
     */
    private Map<String, Set<String>> attributesMovedSince(StackUpdateSnapshot stableState,
                                                          Map<String, StackResource> resources,
                                                          JsonNode definitions, Map<String, Boolean> conditions,
                                                          CloudFormationTemplateEngine engine) {
        Map<String, Set<String>> moved = new HashMap<>();
        definitions.forEach(definition -> visitResourceReads(definition.path("Properties"), conditions, true,
                (id, getAtt, subAttribute) -> {
                    String name = readAttribute(getAtt, subAttribute, engine);
                    StackResource stable = stableState.resources().get(id);
                    StackResource resource = resources.get(id);
                    if (name != null && stable != null && resource != null
                            && !Objects.equals(stable.getAttributes().get(name), resource.getAttributes().get(name))) {
                        moved.computeIfAbsent(id, key -> new HashSet<>()).add(name);
                    }
                }));
        return moved;
    }

    private static Map<String, Set<String>> union(Map<String, Set<String>> left, Map<String, Set<String>> right) {
        Map<String, Set<String>> union = new HashMap<>();
        left.forEach((id, names) -> union.put(id, new HashSet<>(names)));
        right.forEach((id, names) -> union.computeIfAbsent(id, key -> new HashSet<>()).addAll(names));
        return union;
    }

    /**
     * A deployment that an update compares resources with.
     *
     * @param resources the definitions of its template
     * @param compared  the {@code Resources} of its template and of the update's as {@link ComparedTemplate} has
     *                  them, or nulls when one of them does not resolve
     */
    private record Deployment(JsonNode resources, JsonNode[] compared, Set<String> changedParams,
                              Set<String> changedConditions, ReplacementDecider replacementDecider) {}

    /** What the update to {@code newTemplate} changes against the deployment of {@code oldTemplate}, null for none. */
    private Deployment comparedDeployment(Stack stack, String region, JsonNode oldTemplate,
                                          Map<String, String> oldParams, Map<String, StackResource> oldResources,
                                          JsonNode newTemplate, Map<String, String> newParams,
                                          Map<String, Boolean> newConditions) {
        Set<String> changedParams = new HashSet<>();
        newParams.forEach((k, v) -> {
            if (!Objects.equals(v, oldParams.get(k))) {
                changedParams.add(k);
            }
        });
        // A parameter that was deployed but that the new template no longer declares, and the
        // update does not pass, is absent from the new values, as it is when ExecuteChangeSet
        // runs; flag its disappearance too, not just a value change. One the template still
        // declares has a value or a Default: createChangeSet refuses the update otherwise.
        oldParams.keySet().forEach(k -> {
            if (!newParams.containsKey(k)) {
                changedParams.add(k);
            }
        });

        Map<String, Boolean> oldConditions = oldTemplate != null
                ? resolveConditions(oldTemplate, oldParams, stack, region, regionResolver.getAccountId())
                : Map.of();
        Set<String> changedConditions = new HashSet<>();
        newConditions.forEach((name, val) -> {
            if (!Objects.equals(val, oldConditions.get(name))) {
                changedConditions.add(name);
            }
        });
        oldConditions.forEach((name, val) -> {
            if (!newConditions.containsKey(name)) {
                changedConditions.add(name);
            }
        });

        // A resource is modified when what CloudFormation compares of it differs (see
        // ComparedTemplate): a DependsOn, or a literal rewritten as a function, is no change,
        // while a used mapping value or a dynamic reference whose stored value moved is. A
        // template that cannot be brought to that form falls back to its definitions as written
        // and the parameters and conditions they read.
        JsonNode[] compared = new JsonNode[2];
        Set<String> currentReferenceForms = new HashSet<>();
        Set<String> noEvidenceForms = new HashSet<>();
        if (oldTemplate != null) {
            try {
                compared[0] = comparedDeployedTemplate(stack, oldTemplate, oldParams, region, noEvidenceForms)
                        .path("Resources");
                UnaryOperator<String> currentReferences = currentDynamicReferences(stack, region);
                compared[1] = comparedTemplate(newTemplate, newParams, stack, region, false, value -> {
                    String form = currentReferences.apply(value);
                    currentReferenceForms.add(form);
                    return form;
                }).path("Resources");
            } catch (AwsException e) {
                // A condition or a mapping the comparison cannot resolve fails the execution
                // with its own error; the preview diffs the definitions as written until then.
                LOG.debugv("Diffing a change set as written; a template did not resolve: {0}", e.getMessage());
                compared[0] = null;
            }
        }

        ReplacementDecider replacementDecider = new ReplacementDecider(stack, oldResources, region, compared,
                oldParams, newParams, oldConditions, newConditions, oldTemplate, newTemplate, changedParams,
                changedConditions, currentReferenceForms, noEvidenceForms);
        return new Deployment(oldTemplate != null ? oldTemplate.path("Resources") : objectMapper.createObjectNode(),
                compared, changedParams, changedConditions, replacementDecider);
    }

    /** The values of {@code ResourceChange.Replacement} that AWS defines. */
    private static final String REPLACEMENT_TRUE = "True";
    private static final String REPLACEMENT_FALSE = "False";
    private static final String REPLACEMENT_CONDITIONAL = "Conditional";

    /** The value of {@code ResourceTargetDefinition.RequiresRecreation} for a property that may replace. */
    private static final String RECREATION_CONDITIONALLY = "Conditionally";

    /**
     * Raises the Replacement of a change already in the list when a later pass of the dependency
     * walk proves more: False to Conditional or True, Conditional to True. It never lowers one.
     */
    private static void raiseReplacement(List<ResourceChange> changes, String logicalId, String replacement) {
        for (int i = 0; i < changes.size(); i++) {
            ResourceChange change = changes.get(i);
            if (change.logicalResourceId().equals(logicalId)
                    && replacementRank(replacement) > replacementRank(change.replacement())) {
                changes.set(i, new ResourceChange(change.action(), change.logicalResourceId(),
                        change.physicalResourceId(), change.resourceType(), replacement,
                        change.scope(), change.details()));
            }
        }
    }

    private static int replacementRank(String replacement) {
        return REPLACEMENT_TRUE.equals(replacement) ? 2 : REPLACEMENT_CONDITIONAL.equals(replacement) ? 1 : 0;
    }

    /** Whether the test holds for any create-only value of the properties: a registry pointer, or a table field. */
    private static boolean anyCreateOnlyValue(String resourceType, JsonNode props, Predicate<JsonNode> test) {
        return anyCreateOnlyValue(resourceType, props, null, test);
    }

    private static boolean anyCreateOnlyValue(String resourceType, JsonNode props, String property,
                                              Predicate<JsonNode> test) {
        if (props == null || !props.isObject()) {
            return false;
        }
        if (CfnCreateOnlyProperties.hasSchema(resourceType)) {
            return CfnCreateOnlyProperties.createOnlySubtrees(resourceType, props, property).stream()
                    .anyMatch(test);
        }
        for (Iterator<String> it = props.propertyNames().iterator(); it.hasNext(); ) {
            String field = it.next();
            if ((property == null || property.equals(field))
                    && CfnCreateOnlyProperties.isCreateOnly(resourceType, field) && test.test(props.get(field))) {
                return true;
            }
        }
        return false;
    }

    /** True if a resource's definition references any of the given (changed) parameter names. */
    private boolean referencesAnyParameter(JsonNode resourceDef, Set<String> parameterNames) {
        if (parameterNames.isEmpty()) {
            return false;
        }
        String json = resourceDef.toString();
        for (String name : parameterNames) {
            if (json.contains("\"Ref\":\"" + name + "\"") || json.contains("${" + name + "}")) {
                return true;
            }
        }
        return false;
    }

    /** True if a resource's definition references any of the given condition names. */
    private boolean referencesAnyCondition(JsonNode resourceDef, Set<String> conditionNames) {
        if (conditionNames.isEmpty()) {
            return false;
        }
        String json = resourceDef.toString();
        for (String name : conditionNames) {
            if (json.contains("\"Condition\":\"" + name + "\"")
                    || json.contains("\"Fn::If\":[\"" + name + "\"")
                    || json.contains("[\"" + name + "\"")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Decides whether a modified resource's change replaces it, for the change set. For a type in the
     * create-only table the values decide, not the template text: both property sets are resolved
     * against the state the stack is in (parameters, conditions, mappings, imports, the ids and
     * attributes of its resources), so {@code !Ref App} and {@code !Join ['', [!Ref App]]} are one
     * value. A dynamic reference is compared through the forms the diff kept, which hold a digest
     * of the value it resolved to when the stack was last deployed. The template text is the answer only where a
     * value cannot be resolved. A value that reads a resource replaced in the same update has no id
     * to compare yet, and stays a replacement through the dependency pass of the diff.
     *
     * <p>A dynamic reference on either side of a create-only property sends the decision to the
     * compared forms. Those hold an HMAC digest of what a reference resolved to, never the value,
     * so a plain value on the other side is digested under the same key before the two are compared.
     * A form made up for a reference whose old value the stack never recorded is no evidence about
     * it (it is recognised by identity, not by its text): that property alone is decided by its
     * template text, the others by the compared forms. The diff itself still reports such a resource
     * as changed, which converges it.
     *
     * <p>The dependency pass marks a resource whose create-only value reads an attribute that changes
     * in place, or a resource that may be replaced, as {@code Conditional}, as AWS does for a replacement
     * that depends on a value known only during the update. {@code ExecuteChangeSet} then decides from
     * the resolved values.
     */
    private final class ReplacementDecider {
        private final Stack stack;
        /** The stack's resources as the old deployment had them. */
        private final Map<String, StackResource> oldResources;
        private final String region;
        private final JsonNode[] compared;
        private final Map<String, String> oldParams;
        private final Map<String, String> newParams;
        private final Map<String, Boolean> oldConditions;
        private final Map<String, Boolean> newConditions;
        private final JsonNode oldTemplate;
        private final JsonNode newTemplate;
        private final Set<String> changedParams;
        private final Set<String> changedConditions;
        /** The compared forms that stand for a resolved dynamic reference, not for a plain value. */
        private final Set<String> referenceForms;
        /** The compared forms of the deployed template that carry no evidence about the old value. */
        private final Set<String> noEvidenceForms;
        /** Logical ids whose resolution failure was logged in this computation. */
        private final Set<String> warned = new HashSet<>();

        ReplacementDecider(Stack stack, Map<String, StackResource> oldResources, String region,
                           JsonNode[] compared, Map<String, String> oldParams,
                           Map<String, String> newParams, Map<String, Boolean> oldConditions,
                           Map<String, Boolean> newConditions, JsonNode oldTemplate, JsonNode newTemplate,
                           Set<String> changedParams, Set<String> changedConditions,
                           Set<String> currentReferenceForms, Set<String> noEvidenceForms) {
            this.stack = stack;
            this.oldResources = oldResources;
            this.region = region;
            this.compared = compared;
            this.oldParams = oldParams;
            this.newParams = newParams;
            this.oldConditions = oldConditions;
            this.newConditions = newConditions;
            this.oldTemplate = oldTemplate;
            this.newTemplate = newTemplate;
            this.changedParams = changedParams;
            this.changedConditions = changedConditions;
            this.referenceForms = new HashSet<>(stack.dynamicReferenceDigestsSnapshot().values());
            this.referenceForms.addAll(currentReferenceForms);
            this.referenceForms.addAll(noEvidenceForms);
            this.noEvidenceForms = noEvidenceForms;
        }

        boolean decide(String resourceType, String logicalId, JsonNode oldDef, JsonNode newDef) {
            return decide(resourceType, logicalId, null, oldDef, newDef);
        }

        /** {@link #decide} with the ids and attributes that the old deployment had for the new definition too. */
        boolean decideUnmoved(String resourceType, String logicalId, JsonNode oldDef, JsonNode newDef) {
            return decide(resourceType, logicalId, null, oldDef, newDef, oldResources);
        }

        /** {@link #decide} for the create-only values at and under one top-level property; all when null. */
        private boolean decide(String resourceType, String logicalId, String property, JsonNode oldDef,
                               JsonNode newDef) {
            return decide(resourceType, logicalId, property, oldDef, newDef, stack.resourcesSnapshot());
        }

        private boolean decide(String resourceType, String logicalId, String property, JsonNode oldDef,
                               JsonNode newDef, Map<String, StackResource> newResources) {
            JsonNode[] props = writtenProperties(logicalId, oldDef, newDef);
            JsonNode oldProps = props[0];
            JsonNode newProps = props[1];
            boolean asWritten = requiresReplacement(resourceType, oldProps, newProps, changedParams,
                    changedConditions, property);
            if (!CfnCreateOnlyProperties.hasSchema(resourceType) || !oldProps.isObject() || !newProps.isObject()) {
                return asWritten || comparedChanged(resourceType, logicalId, oldProps, newProps, property);
            }
            // The comparison mode is the whole resource's, so one property's answer agrees with it.
            boolean dynamic = anyCreateOnlyValue(resourceType, oldProps, null,
                    ReplacementDecider::holdsDynamicReference)
                    || anyCreateOnlyValue(resourceType, newProps, null,
                            ReplacementDecider::holdsDynamicReference);
            Boolean resolved = resolvedChange(resourceType, logicalId, oldProps, newProps, property, newResources);
            if (resolved == null) {
                return asWritten || comparedChanged(resourceType, logicalId, oldProps, newProps, property);
            }
            if (dynamic) {
                return compared == null || compared[0] == null
                        ? asWritten : comparedChanged(resourceType, logicalId, oldProps, newProps, property);
            }
            return resolved;
        }

        /** The old and the new Properties as {@link #decide} reads them: as written, without AWS::NoValue. */
        private JsonNode[] writtenProperties(String logicalId, JsonNode oldDef, JsonNode newDef) {
            JsonNode oldBlock = withoutMissing(oldDef.path("Properties"), newDef.path("Properties"));
            JsonNode newBlock = withoutMissing(newDef.path("Properties"), oldDef.path("Properties"));
            return new JsonNode[] {
                    withoutNoValue(logicalId, oldBlock, oldParams, oldConditions, oldTemplate),
                    withoutNoValue(logicalId, newBlock, newParams, newConditions, newTemplate)};
        }

        /**
         * Whether the update of one top-level property recreates the resource: {@link #decide}'s rule for
         * the create-only values at and under that property.
         */
        boolean recreates(String resourceType, String logicalId, String property, JsonNode oldDef,
                          JsonNode newDef) {
            return decide(resourceType, logicalId, property, oldDef, newDef);
        }

        private Set<ChangeDetail> dependencyDetails(String resourceType, String logicalId, JsonNode oldDef,
                                                    JsonNode newDef, Function<JsonNode, Set<ResourceRead>> reads) {
            Set<ChangeDetail> details = new LinkedHashSet<>();
            JsonNode props = newDef.path("Properties");
            props.properties().iterator().forEachRemaining(field -> {
                String property = field.getKey();
                Set<ResourceRead> causes = reads.apply(field.getValue());
                if (causes.isEmpty()) {
                    return;
                }
                boolean recreates = recreates(resourceType, logicalId, property, oldDef, newDef)
                        || anyCreateOnlyValue(resourceType, props, property,
                                subtree -> !reads.apply(subtree).isEmpty());
                boolean tags = "Tags".equals(property);
                for (ResourceRead cause : causes) {
                    details.add(new ChangeDetail(tags ? "Tags" : "Properties", tags ? null : property,
                            requiresRecreation(resourceType, property, recreates), cause.evaluation(),
                            cause.source(), cause.entity()));
                }
            });
            return details;
        }

        /** The block as written with every AWS::NoValue member left out, by the side's own conditions. */
        private JsonNode withoutNoValue(String logicalId, JsonNode block, Map<String, String> params,
                                        Map<String, Boolean> conditions, JsonNode template) {
            try {
                JsonNode omitted = engineOver(ownerAccount(stack), params, Map.of(), Map.of(), conditions, template)
                        .omitNoValue(block);
                return omitted.isMissingNode() ? block : omitted;
            } catch (RuntimeException e) {
                if (warned.add(logicalId)) {
                    LOG.warnv("AWS::NoValue members of {0} could not be left out for the diff; the preview "
                            + "compares the block as written: {1}", logicalId, e.getMessage());
                }
                return block;
            }
        }

        /**
         * A missing Properties block counts as an empty one when the other side has a block, as adding or
         * dropping every property in it does.
         */
        private JsonNode withoutMissing(JsonNode block, JsonNode other) {
            return block.isMissingNode() && other.isObject() ? objectMapper.createObjectNode() : block;
        }

        private static boolean holdsDynamicReference(JsonNode subtree) {
            return CfnDynamicReferences.holdsDynamicReference(subtree.toString());
        }

        /**
         * Whether a create-only property differs, decided per property: between the compared forms
         * (a reference's digest against a plain value's), or, where the old form carries no evidence,
         * by the template text of that property alone.
         * Limited to the pointers at and under one top-level property; all when it is null.
         */
        private boolean comparedChanged(String resourceType, String logicalId, JsonNode oldProps,
                                        JsonNode newProps, String property) {
            if (compared == null || compared[0] == null || compared[1] == null
                    || !CfnCreateOnlyProperties.hasSchema(resourceType)) {
                return false;
            }
            JsonNode before = compared[0].path(logicalId).path("Properties");
            JsonNode after = compared[1].path(logicalId).path("Properties");
            JsonNode comparedBefore = withoutMissing(before, after);
            after = withoutMissing(after, before);
            before = comparedBefore;
            if (!before.isObject() || !after.isObject()) {
                return false;
            }
            JsonNode digestedBefore = digested(before);
            JsonNode digestedAfter = digested(after);
            for (String pointer : CfnCreateOnlyProperties.replacementPointers(resourceType)) {
                if (!CfnCreateOnlyProperties.isUnder(pointer, property)) {
                    continue;
                }
                boolean changed = noEvidence(pointer, before)
                        ? writtenPointerChanged(pointer, oldProps, newProps)
                        : CfnCreateOnlyProperties.createOnlyPointerChanged(pointer, digestedBefore, digestedAfter);
                if (changed) {
                    return true;
                }
            }
            return false;
        }

        /** Whether the old compared form under the pointer holds a form made up for a missing digest. */
        private boolean noEvidence(String pointer, JsonNode oldCompared) {
            return CfnCreateOnlyProperties.subtreesAt(pointer, oldCompared).stream()
                    .anyMatch(subtree -> holdsText(subtree, noEvidenceForms::contains));
        }

        /** The answer of the template text for one pointer, as {@code requiresReplacement} gives it for all. */
        private boolean writtenPointerChanged(String pointer, JsonNode oldProps, JsonNode newProps) {
            return CfnCreateOnlyProperties.createOnlyPointerChanged(pointer, oldProps, newProps)
                    || CfnCreateOnlyProperties.subtreesAt(pointer, newProps).stream().anyMatch(subtree ->
                            referencesAnyParameter(subtree, changedParams)
                                    || referencesAnyCondition(subtree, changedConditions));
        }

        private static boolean holdsText(JsonNode node, Predicate<String> test) {
            if (node.isString()) {
                return test.test(node.stringValue(null));
            }
            for (JsonNode child : node) {
                if (holdsText(child, test)) {
                    return true;
                }
            }
            return false;
        }

        /** The node with every plain text value replaced by the digest the stack would keep for it. */
        private JsonNode digested(JsonNode node) {
            if (node.isString()) {
                return referenceForms.contains(node.stringValue(null)) ? node
                        : StringNode.valueOf(dynamicReferenceDigest(stack, node.stringValue(null)));
            }
            if (node.isObject()) {
                ObjectNode out = objectMapper.createObjectNode();
                node.properties().iterator().forEachRemaining(e -> out.set(e.getKey(), digested(e.getValue())));
                return out;
            }
            if (node.isArray()) {
                ArrayNode out = objectMapper.createArrayNode();
                node.forEach(child -> out.add(digested(child)));
                return out;
            }
            return node;
        }

        /** Whether a create-only value differs once both sides are resolved; null when one cannot be. */
        private Boolean resolvedChange(String resourceType, String logicalId, JsonNode oldProps,
                                       JsonNode newProps, String property, Map<String, StackResource> newResources) {
            try {
                Map<String, String> oldPhysicalIds = new HashMap<>();
                Map<String, Map<String, String>> oldAttributes = new HashMap<>();
                collectResourceReferences(oldResources, oldPhysicalIds, oldAttributes);
                Map<String, String> physicalIds = new HashMap<>();
                Map<String, Map<String, String>> attributes = new HashMap<>();
                collectResourceReferences(newResources, physicalIds, attributes);
                String accountId = ownerAccount(stack);
                return CfnCreateOnlyProperties.createOnlyValueChanged(resourceType,
                        engineOver(accountId, oldParams, oldPhysicalIds, oldAttributes, oldConditions, oldTemplate)
                                .readingDeployedTemplate()
                                .resolveNodeOmittingNoValue(oldProps),
                        engineOver(accountId, newParams, physicalIds, attributes, newConditions, newTemplate)
                                .resolveNodeOmittingNoValue(newProps), property);
            } catch (RuntimeException e) {
                if (warned.add(logicalId)) {
                    LOG.warnv("Create-only values of {0} ({1}) could not be resolved for the diff; "
                            + "the preview falls back to the template text: {2}", logicalId, resourceType,
                            e.getMessage());
                }
                return null;
            }
        }

        private CloudFormationTemplateEngine engineOver(String accountId, Map<String, String> params,
                                                        Map<String, String> physicalIds,
                                                        Map<String, Map<String, String>> attributes,
                                                        Map<String, Boolean> conditions, JsonNode template) {
            return new CloudFormationTemplateEngine(accountId, region, stack.getStackName(), stack.getStackId(),
                    params, physicalIds, attributes, conditions, templateMappings(template), objectMapper,
                    exportResolver(accountId, region), value -> value);
        }
    }

    /**
     * Whether a create-only property resolves differently now than the previous template resolved
     * to under the previous deployment: its own parameters, conditions and mappings, and the ids
     * and attributes the update started from ({@code previous}). The preview cannot see this for a
     * resource the update itself changed after the preview was computed. A value that cannot be
     * resolved, or a previous deployment that is not known ({@code previous} null), is no evidence
     * of a change.
     */
    private static boolean resolvedCreateOnlyChanged(String resourceType, String logicalId, JsonNode priorProps,
                                                     JsonNode props, CloudFormationTemplateEngine current,
                                                     CloudFormationTemplateEngine previous) {
        if (previous == null || priorProps == null || props == null
                || !CfnCreateOnlyProperties.hasSchema(resourceType)) {
            return false;
        }
        boolean dynamic = false;
        for (JsonNode subtree : CfnCreateOnlyProperties.createOnlySubtrees(resourceType, props)) {
            String text = subtree.toString();
            dynamic |= text.contains("\"Ref\"") || text.contains("\"Fn::");
        }
        if (!dynamic) {
            return false;
        }
        try {
            return CfnCreateOnlyProperties.createOnlyValueChanged(resourceType,
                    previous.resolveNodeOmittingNoValue(priorProps),
                    current.resolveNodeOmittingNoValue(props));
        } catch (RuntimeException e) {
            LOG.warnv("Resolved create-only values of {0} ({1}) could not be compared; the update adds no "
                    + "replacement beyond the engine''s own decision: {2}", logicalId, resourceType, e.getMessage());
            return false;
        }
    }

    private boolean requiresReplacement(String resourceType, JsonNode oldProps, JsonNode newProps,
                                        Set<String> changedParams, Set<String> changedConditions,
                                        String property) {
        // The caller reads a dropped or an added Properties block as an empty one, so only a resource
        // without a block on either side reaches here with a missing node.
        if (oldProps == null || oldProps.isMissingNode() || newProps == null || newProps.isMissingNode()) {
            return false;
        }
        if (CfnCreateOnlyProperties.hasSchema(resourceType)) {
            // The registry table names the exact pointers; only a value at one of them replaces.
            if (CfnCreateOnlyProperties.createOnlyValueChanged(resourceType, oldProps, newProps, property)) {
                return true;
            }
            for (JsonNode subtree : CfnCreateOnlyProperties.createOnlySubtrees(resourceType, newProps, property)) {
                if (referencesAnyParameter(subtree, changedParams) || referencesAnyCondition(subtree, changedConditions)) {
                    return true;
                }
            }
            return false;
        }
        for (Iterator<String> it = newProps.propertyNames().iterator(); it.hasNext(); ) {
            String field = it.next();
            if ((property == null || property.equals(field))
                    && CfnCreateOnlyProperties.isCreateOnly(resourceType, field)) {
                JsonNode oldVal = oldProps.get(field);
                JsonNode newVal = newProps.get(field);
                if (!newVal.equals(oldVal)) {
                    return true;
                }
                if (referencesAnyParameter(newVal, changedParams) || referencesAnyCondition(newVal, changedConditions)) {
                    return true;
                }
            }
        }
        for (Iterator<String> it = oldProps.propertyNames().iterator(); it.hasNext(); ) {
            String field = it.next();
            if ((property == null || property.equals(field))
                    && CfnCreateOnlyProperties.isCreateOnly(resourceType, field) && !newProps.has(field)) {
                return true;
            }
        }
        return false;
    }

    /**
     * One change of a resource. {@code scope} and {@code details} are those of {@code
     * DescribeChangeSet}, built on the describe path only: for a Modify, one detail per property or attribute
     * the template diff found and, from the dependency pass, one per property that reads a resource that is or may
     * be replaced, or an attribute changed in place; a nested stack with none of these gets {@code Properties}
     * scope and an {@code Automatic} detail as described by {@link #withAutomaticNestedStack()}. Empty for an Add
     * and a Remove.
     */
    public record ResourceChange(String action, String logicalResourceId, String physicalResourceId,
                                 String resourceType, String replacement,
                                 List<String> scope, List<ChangeDetail> details) {
        public ResourceChange(String action, String logicalResourceId, String physicalResourceId,
                              String resourceType, String replacement) {
            this(action, logicalResourceId, physicalResourceId, resourceType, replacement, List.of(), List.of());
        }

        /**
         * A nested stack listed as modified with no detail of its own gets ChangeSource Automatic, which AWS
         * documents for an unchanged nested stack. The
         * <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/change-sets-for-nested-stacks.html">
         * AWS describe-change-set example</a> uses {@code Properties} for both the scope and target attribute,
         * {@code Never} for {@code RequiresRecreation}, and {@code Dynamic} for {@code Evaluation}.
         * It omits {@code Target.Name} and {@code CausingEntity}.
         */
        private ResourceChange withAutomaticNestedStack() {
            if (!"Modify".equals(action) || !STACK_TYPE.equals(resourceType) || !details.isEmpty()
                    || !REPLACEMENT_FALSE.equals(replacement)) {
                return this;
            }
            ChangeDetail detail = new ChangeDetail("Properties", null, "Never", "Dynamic", "Automatic", null);
            return new ResourceChange(action, logicalResourceId, physicalResourceId, resourceType, replacement,
                    List.of(detail.attribute()), List.of(detail));
        }

        private ResourceChange withDependencyDetails(Set<ChangeDetail> dependencies) {
            if (dependencies == null || dependencies.isEmpty() || !"Modify".equals(action)) {
                return this;
            }
            Set<ChangeDetail> merged = new LinkedHashSet<>(details);
            merged.addAll(dependencies);
            return new ResourceChange(action, logicalResourceId, physicalResourceId, resourceType, replacement,
                    changeScope(merged), List.copyOf(merged));
        }
    }

    /**
     * An AWS {@code ResourceChangeDetail}: {@code attribute} and {@code name} are its Target (no name
     * unless the attribute is Properties), {@code requiresRecreation} is set for Properties and Tags
     * only. A reference names its parameter, resource or resource attribute in {@code causingEntity}.
     */
    public record ChangeDetail(String attribute, String name, String requiresRecreation, String evaluation,
                               String changeSource, String causingEntity) {}

    private static List<String> changeScope(Collection<ChangeDetail> details) {
        return details.stream().map(ChangeDetail::attribute).distinct().toList();
    }

    private static final List<String> RESOURCE_ATTRIBUTES = List.of(
            "Metadata", "DeletionPolicy", "UpdateReplacePolicy", "UpdatePolicy");

    /**
     * The details of a resource the template diff found modified: one entry per property and per
     * resource-level attribute that differs, in the forms the diff compared ({@code comparedOld} and
     * {@code comparedNew}, null when the template did not resolve and the definitions as written were diffed).
     * See {@link #addDetails}.
     * {@code RequiresRecreation} is {@code Always} when the replacement decision's rule for the create-only
     * pointers at and under the property says the update recreates, {@code Conditionally} when the type's
     * provisioner decides it from what changed in the property, and {@code Never} otherwise.
     */
    private List<ChangeDetail> changeDetails(String resourceType, String logicalId, JsonNode oldDef,
                                             JsonNode newDef, JsonNode comparedOld, JsonNode comparedNew,
                                             Set<String> changedParams, Set<String> changedConditions,
                                             ReplacementDecider decider) {
        List<ChangeDetail> details = new ArrayList<>();
        PropertyChanges.between(resourceType, true, oldDef.path("Properties"), newDef.path("Properties"),
                comparedOld != null ? comparedOld.path("Properties") : null,
                comparedNew != null ? comparedNew.path("Properties") : null)
                .byName().values().stream()
                .filter(c -> comparedOld != null
                        ? !comparedOld.path("Properties").path(c.name())
                                .equals(comparedNew.path("Properties").path(c.name()))
                        : c.kind() != PropertyChanges.Kind.UNCHANGED
                                || readsChange(c.current(), changedParams, changedConditions))
                .forEach(c -> {
                    boolean tags = "Tags".equals(c.name());
                    addDetails(details, tags ? "Tags" : "Properties", tags ? null : c.name(),
                            requiresRecreation(resourceType, c.name(),
                                    decider.recreates(resourceType, logicalId, c.name(), oldDef, newDef)),
                            c.prior(), c.current(), changedParams);
                });
        for (String attribute : RESOURCE_ATTRIBUTES) {
            JsonNode before = (comparedOld != null ? comparedOld : oldDef).path(attribute);
            JsonNode after = (comparedNew != null ? comparedNew : newDef).path(attribute);
            if (!before.equals(after)
                    || comparedOld == null && readsChange(newDef.path(attribute), changedParams, changedConditions)) {
                addDetails(details, attribute, null, null, oldDef.path(attribute), newDef.path(attribute),
                        changedParams);
            }
        }
        return details;
    }

    private String requiresRecreation(String resourceType, String property, boolean recreates) {
        if (recreates) {
            return "Always";
        }
        return dispatcher.conditionallyReplacingProperties(resourceType).contains(property)
                ? RECREATION_CONDITIONALLY : "Never";
    }

    private boolean readsChange(JsonNode written, Set<String> changedParams, Set<String> changedConditions) {
        return written != null && (referencesAnyParameter(written, changedParams)
                || referencesAnyCondition(written, changedConditions));
    }

    /**
     * A difference in the written values is a static DirectModification, one that shows only after the
     * parameters or conditions are applied a dynamic one. Each changed parameter the written value reads
     * adds a static ParameterReference either way, as AWS reports a Ref of a changed parameter.
     */
    private void addDetails(List<ChangeDetail> details, String attribute, String name, String recreation,
                            JsonNode writtenBefore, JsonNode writtenAfter, Set<String> changedParams) {
        boolean written = !Objects.equals(writtenBefore, writtenAfter);
        details.add(new ChangeDetail(attribute, name, recreation, written ? "Static" : "Dynamic",
                "DirectModification", null));
        for (String parameter : new TreeSet<>(changedParams)) {
            if (writtenAfter != null && referencesAnyParameter(writtenAfter, Set.of(parameter))) {
                details.add(new ChangeDetail(attribute, name, recreation, "Static", "ParameterReference",
                        parameter));
            }
        }
    }

    private String resourcePhysicalId(Stack stack, String logicalId) {
        StackResource resource = stack.getResources().get(logicalId);
        return resource != null ? resource.getPhysicalId() : null;
    }

    // ── ExecuteChangeSet ──────────────────────────────────────────────────────

    public Future<?> executeChangeSet(String stackName, String changeSetName, String region) {
        return executeChangeSet(stackName, changeSetName, region, regionResolver.getAccountId());
    }

    /**
     * Entry point for the {@code ExecuteChangeSet} operation itself, as opposed to the execute that
     * {@code CreateStack}/{@code UpdateStack} run internally right after creating their own change
     * set.
     *
     * <p>Real CloudFormation refuses to execute a change set that is not {@code AVAILABLE}, for
     * example one a failed SAM transform already marked {@code FAILED}/{@code UNAVAILABLE}: it
     * throws {@code InvalidChangeSetStatus}, naming the change set's ARN and its current status,
     * and leaves the stack exactly where it was. Routing that check through a separate entry point
     * keeps {@code CreateStack}/{@code UpdateStack} able to reach {@code CREATE_FAILED} (or its
     * update equivalent) when their own change set failed - executing it unconditionally is how
     * that failure surfaces on those paths, and floci must still expose it there.
     */
    public Future<?> executeChangeSetForRequest(String stackName, String changeSetName, String region,
                                                String clientRequestToken, String callerPrincipalArn,
                                                boolean disableRollback) {
        return claimAndSubmitExecution(stackName, changeSetName, region, regionResolver.getAccountId(), true,
                clientRequestToken, callerPrincipalArn, disableRollback, acting(region));
    }

    /**
     * The execute {@code CreateStack} and {@code UpdateStack} run, as
     * {@link #executeChangeSet(String, String, String)}, for a request that carries a token.
     */
    /**
     * Records the permissions boundary a delegation registered for the caller asking for this
     * deployment, so a role the stack provisions carries it. Provisioning runs after the request
     * returns, so the cap cannot be read from the caller then and travels with the stack instead.
     * Null leaves the stack as it was, which is every stack an ordinary caller deploys.
     */
    public void recordDelegatedRoleBoundary(String stackNameOrId, String region, String boundaryArn) {
        if (boundaryArn == null) {
            return;
        }
        Stack stack = resolveStackForDescribe(stackNameOrId, region);
        if (stack == null) {
            return;
        }
        stack.setDelegatedRoleBoundaryArn(boundaryArn);
        persistStack(stack);
    }

    /**
     * Records the {@code RoleARN} the request creating {@code changeSet} names, which its execution gives the stack;
     * null leaves the stack's.
     */
    public void recordChangeSetRole(ChangeSet changeSet, String region, String roleArn) {
        if (roleArn == null) {
            return;
        }
        Stack stack = resolveStackForDescribe(changeSet.getStackId(), region);
        if (stack == null) {
            return;
        }
        changeSet.setRoleArn(roleArn);
        persistStack(stack);
    }

    /** Records what a failed create of the stack does; null leaves the default, a rollback. */
    public void recordOnFailure(String stackNameOrId, String region, String onFailure) {
        if (onFailure == null) {
            return;
        }
        Stack stack = resolveStackForDescribe(stackNameOrId, region);
        if (stack == null) {
            return;
        }
        stack.setOnFailure(onFailure);
        persistStack(stack);
    }

    public Future<?> executeChangeSetWithToken(String stackName, String changeSetName, String region,
                                               String clientRequestToken, String callerPrincipalArn,
                                               boolean disableRollback) {
        return claimAndSubmitExecution(stackName, changeSetName, region, regionResolver.getAccountId(), false,
                clientRequestToken, callerPrincipalArn, disableRollback, acting(region));
    }

    /**
     * Executes a change set, provisioning its resources into {@code accountId}'s namespace.
     *
     * <p>Provisioning runs on a background executor thread that has no inherited request scope, so
     * the downstream service calls would otherwise fall back to the default account. The resources
     * are materialized under a synthetic request scope bound to {@code accountId} so a single-stack
     * deployment lands in the caller's account, and a StackSet instance lands in its target account.
     *
     * <p>Unlike {@link #executeChangeSetForRequest}, this does not require the change set to be
     * {@code AVAILABLE}: {@code CreateStack}/{@code UpdateStack} call this directly right after
     * creating their own change set, and must still reach {@code CREATE_FAILED} (or its update
     * equivalent) when that change set failed, for example from a failed SAM transform. It still
     * refuses one that is already executing or has already executed.
     */
    public Future<?> executeChangeSet(String stackName, String changeSetName, String region, String accountId) {
        return claimAndSubmitExecution(stackName, changeSetName, region, accountId, false, null, null, false, null);
    }

    /**
     * Who the stack operation the current request asks for makes its handlers' calls as, captured on the request's
     * thread; null without a decider.
     */
    private StackHandlerAuthorizer.Acting acting(String region) {
        return stackHandlers == null ? null : stackHandlers.acting(region);
    }

    private record ClaimedExecution(ChangeSet changeSet, boolean isCreate, CompletableFuture<Void> done) {}

    private record ChangeSetState(String status, String executionStatus) {}

    private record StackMutationSnapshot(String status, String statusReason, Instant lastUpdatedTime,
                                         List<StackEvent> events,
                                         Map<String, ChangeSet> changeSets,
                                         Map<ChangeSet, ChangeSetState> changeSetStates,
                                         String stackPolicyBody, String templateBody, String originalTemplateBody,
                                         boolean rollbackDisabled, String roleArn,
                                         HandlerPrincipal handlerPrincipal) {}

    // compute() holds the stack's per-key lock for the whole claim, so only one racing execution can win, and only the
    // winner names the caller its operation acts for.
    private Future<?> claimAndSubmitExecution(String stackNameOrArn, String changeSetName, String region,
                                              String accountId, boolean requireAvailable,
                                              String clientRequestToken, String callerPrincipalArn,
                                              boolean disableRollback, StackHandlerAuthorizer.Acting acting) {
        String canonicalStackName = getStackForChangeSet(stackNameOrArn, changeSetName, region,
                accountId).getStackName();

        ClaimedExecution[] claimed = new ClaimedExecution[1];
        StackMutationSnapshot[] snapshot = new StackMutationSnapshot[1];
        Stack stack = stacks.compute(stackKey(accountId, canonicalStackName, region), (k, existing) -> {
            if (existing == null) {
                throw new AwsException("ValidationError",
                        "Stack with id " + stackNameOrArn + " does not exist", 400);
            }
            ChangeSet cs = getChangeSetOrThrow(existing, changeSetName, region, accountId);
            String deletingStatus = reportedStackStatus(existing);
            if (deletionPreventsUpdate(deletingStatus)) {
                throw new AwsException("InvalidChangeSetStatus", "ChangeSet [" + cs.getChangeSetId()
                        + "] cannot be executed while its stack is in status [" + deletingStatus + "]", 400);
            }
            String executionStatus = cs.getExecutionStatus();
            boolean eligible = requireAvailable
                    ? "AVAILABLE".equals(executionStatus)
                    : executionStatus == null || !executionStatus.startsWith("EXECUTE_");
            if (!eligible) {
                throw invalidChangeSetStatus(cs);
            }
            requireDisableRollbackWhenPaused(existing, disableRollback);
            snapshot[0] = snapshot(existing);
            boolean isCreate = "CREATE".equalsIgnoreCase(cs.getChangeSetType()) ||
                    "CREATE_IN_PROGRESS".equals(existing.getStatus());
            cs.setExecutionStatus("EXECUTE_IN_PROGRESS");
            if (requireAvailable) {
                // CloudFormation deletes every other change set on the stack once one of them executes.
                synchronized (existing.getChangeSets()) {
                    existing.getChangeSets().values().removeIf(other -> other != cs);
                }
            } else {
                for (ChangeSet other : existing.changeSetsSnapshot().values()) {
                    if (other != cs && "AVAILABLE".equals(other.getExecutionStatus())) {
                        other.setExecutionStatus("OBSOLETE");
                    }
                }
            }
            if (isCreate && cs.getStackPolicyBody() != null) {
                existing.setStackPolicyBody(cs.getStackPolicyBody());
            }
            if (isCreate) {
                // The stack has its template once CreateStack answers, as GetTemplate and GetTemplateSummary read
                // it on AWS, not only once its creation starts, which waits for a free operation thread.
                existing.setOriginalTemplateBody(cs.getTemplateBody());
                existing.setTemplateBody(cs.getProcessedTemplateBody() != null
                        ? cs.getProcessedTemplateBody()
                        : cs.getTemplateBody());
            }
            if (isCreate && disableRollback) {
                existing.setOnFailure("DO_NOTHING");
            }
            existing.setRollbackDisabled(!isCreate && disableRollback);
            existing.setClientRequestToken(clientRequestToken);
            existing.setCallerPrincipalArn(callerPrincipalArn);
            if (cs.getRoleArn() != null) {
                existing.setRoleArn(cs.getRoleArn());
            }
            existing.setHandlerPrincipal(acting == null ? null : acting.principal(existing.getRoleArn()));
            existing.setStatus(isCreate ? "CREATE_IN_PROGRESS" : "UPDATE_IN_PROGRESS");
            existing.setLastUpdatedTime(now());
            recordEvent(existing, existing.getStackName(), existing.getStackId(),
                    STACK_TYPE, isCreate ? "CREATE_IN_PROGRESS" : "UPDATE_IN_PROGRESS", USER_INITIATED);
            CompletableFuture<Void> done = new CompletableFuture<>();
            runningExecutions.put(existing.getStackId(), done);
            claimed[0] = new ClaimedExecution(cs, isCreate, done);
            return existing;
        });
        try {
            persistStack(stack);
            return submitExecution(stack, claimed[0], region, accountId);
        } catch (RuntimeException e) {
            try {
                if (e instanceof AwsException aws && "LimitExceededException".equals(aws.getErrorCode())) {
                    Stack restored = restoreStack(accountId, canonicalStackName, region, snapshot[0]);
                    if (restored != null) {
                        persistStack(restored);
                    }
                }
            } finally {
                endExecution(stack, claimed[0].done(), region, accountId);
            }
            throw e;
        }
    }

    /**
     * Refuses to update a stack paused in {@code UPDATE_FAILED} without {@code DisableRollback}: "When you update a
     * stack that's in a FAILED state, you must select Preserve successfully provisioned resources" (CloudFormation
     * User Guide, stack failure options).
     */
    public void requireDisableRollbackWhenPaused(String stackName, String region, boolean disableRollback) {
        Stack stack = resolveStack(stackName, region, currentAccount());
        if (stack != null) {
            requireDisableRollbackWhenPaused(stack, disableRollback);
        }
    }

    private static void requireDisableRollbackWhenPaused(Stack stack, boolean disableRollback) {
        if (!disableRollback && "UPDATE_FAILED".equals(stack.getStatus())) {
            throw new AwsException("ValidationError", PAUSED_UPDATE_NEEDS_DISABLE_ROLLBACK, 400);
        }
    }

    private AwsException invalidChangeSetStatus(ChangeSet cs) {
        String detail = "FAILED".equals(cs.getStatus())
                ? "status of [" + cs.getStatus() + "]"
                : "execution status of [" + cs.getExecutionStatus() + "]";
        return new AwsException("InvalidChangeSetStatus",
                "ChangeSet [" + cs.getChangeSetId() + "] cannot be executed in its current " + detail, 400);
    }

    private Future<?> submitExecution(Stack stack, ClaimedExecution claimed, String region, String accountId) {
        ChangeSet cs = claimed.changeSet();
        Map<String, String> params = cs.getParameters() != null ? cs.getParameters() : Map.of();

        return submitOperation(() -> RequestScopes.runAs(accountId, region, () -> {
            publishStackStatus(stack, claimed.isCreate() ? "CREATE_IN_PROGRESS" : "UPDATE_IN_PROGRESS", USER_INITIATED);
            try {
                executeTemplate(stack, cs.getTemplateBody(), cs.templateForExecution(), params, cs.getTags(),
                        claimed.isCreate(), region, accountId, cs.getStackPolicyBody(), cs.getResourceTypes());
                String status = stack.getStatus();
                cs.setExecutionStatus(status != null && (status.contains("ROLLBACK") || status.endsWith("_FAILED"))
                    ? "EXECUTE_FAILED" : "EXECUTE_COMPLETE");
                if (cs.getProcessedTemplateBody() == null && "EXECUTE_COMPLETE".equals(cs.getExecutionStatus())) {
                    cs.setProcessedTemplateBody(stack.getTemplateBody());
                }
                persistStack(stack);
            } catch (RuntimeException | Error e) {
                LOG.errorv(e, "Stack {0} execution aborted unexpectedly", stack.getStackName());
                throw e;
            } finally {
                endExecution(stack, claimed.done(), region, accountId);
            }
        }));
    }

    /**
     * Ends an execution and runs the delete requested while it ran, if any. Both happen under the
     * stack's lock, so a DeleteStack either defers to the execution or finds it ended and deletes the
     * stack itself; it never deletes alongside a running execution. An execution that a newer one
     * has replaced leaves the deferred delete to the newer one, which the delete is waiting on.
     * {@code done} fails when the deferred delete does, as the future of a delete started directly.
     */
    private void endExecution(Stack stack, CompletableFuture<Void> done, String region, String accountId) {
        String stackId = stack.getStackId();
        List<DeferredDelete> deferred = new ArrayList<>(1);
        try {
            stacks.compute(stackKey(accountId, stack.getStackName(), region), (k, existing) -> {
                if (!runningExecutions.remove(stackId, done)) {
                    return existing;
                }
                waitConditionSignals.clearCancellation(stackId);
                DeferredDelete delete = deferredDeletes.get(stackId);
                if (delete == null) {
                    return existing;
                }
                try {
                    if (existing != null && stackId.equals(existing.getStackId())
                            && !(delete.onFailure() && existing.isEnableTerminationProtection())) {
                        existing.setClientRequestToken(delete.clientRequestToken());
                        existing.setRoleArn(delete.roleArn());
                        existing.setHandlerPrincipal(delete.principal());
                        startDelete(existing, delete.retain());
                        deferred.add(delete);
                    }
                } finally {
                    deferredDeletes.remove(stackId);
                }
                return existing;
            });
            if (!deferred.isEmpty()) {
                publishStackStatus(stack, "DELETE_IN_PROGRESS", USER_INITIATED);
                DeferredDelete delete = deferred.getFirst();
                deleteStackResources(stack, delete.retain(), region, accountId, delete.retainingPolicies());
            }
            done.complete(null);
        } catch (RuntimeException e) {
            LOG.errorv(e, "Stack {0} execution cleanup failed", stack.getStackName());
            done.completeExceptionally(e);
        }
    }

    /** Moves the stack to DELETE_IN_PROGRESS; the delete sends that status as it begins. */
    private void startDelete(Stack stack, List<String> retain) {
        stack.setRetainResources(retain);
        stack.setStatusReason(null);
        stack.setStatus("DELETE_IN_PROGRESS");
        recordEvent(stack, stack.getStackName(), stack.getStackId(),
                STACK_TYPE, "DELETE_IN_PROGRESS", USER_INITIATED);
    }

    // ── DeleteChangeSet ───────────────────────────────────────────────────────

    public void deleteChangeSet(String stackName, String changeSetName, String region) {
        String accountId = currentAccount();
        boolean byArnAlone = (stackName == null || stackName.isBlank())
                && AwsArnUtils.looksLikeArn(changeSetName);
        Stack stack = byArnAlone
                ? findStackForChangeSetArn(changeSetName, region, accountId)
                : getStackForChangeSet(stackName, changeSetName, region, accountId);
        ChangeSet cs = stack == null ? null : findChangeSet(stack, changeSetName, region, accountId);
        if (cs == null) {
            // CloudFormation answers success for a change set the stack does not have, whatever
            // the stack's status, named by its stack and name or by its ARN alone (measured,
            // eu-west-1, 2026-10-04 and 2026-10-17). The AWS CDK deletes its
            // change set by name before every deploy and relies on it, since it deletes the one
            // that had nothing to change.
            return;
        }
        stack.getChangeSets().remove(cs.getChangeSetName());
        persistStack(stack);
    }

    // ── DeleteStack ───────────────────────────────────────────────────────────

    public void deleteStack(String stackName, List<String> retainResources, String region) {
        deleteStack(stackName, retainResources, region, regionResolver.getAccountId());
    }

    public Future<?> deleteStack(String stackName, String region, String accountId) {
        return deleteStack(stackName, List.of(), region, accountId);
    }

    /**
     * Deletes a stack, removing its resources from {@code accountId}'s namespace. The account must
     * match the one the resources were provisioned into (the caller's account for a single-stack
     * deployment, or the target account for a StackSet instance). {@code retainResources} names
     * resources of a {@code DELETE_FAILED} stack that the delete leaves in place, as AWS allows
     * only from that status.
     *
     * @return a future that completes when the resources have been removed; already-gone stacks
     *         complete immediately. Callers that need synchronous deletion (e.g. StackSet instance
     *         removal) can await it.
     */
    public Future<?> deleteStack(String stackName, List<String> retainResources, String region, String accountId) {
        return deleteStack(stackName, retainResources, region, accountId, null, null, null, RETAINED_ON_DELETE,
                stack -> { });
    }

    /** The {@code DeleteStack} operation, in the caller's account, for a request that may carry a token. */
    public Future<?> deleteStackForRequest(String stackName, List<String> retainResources, String region,
                                           String clientRequestToken) {
        return deleteStackForRequest(stackName, retainResources, region, clientRequestToken, null);
    }

    /** As above, with the {@code RoleARN} the request names, which the stack keeps; null keeps the stack's. */
    public Future<?> deleteStackForRequest(String stackName, List<String> retainResources, String region,
                                           String clientRequestToken, String roleArn) {
        return deleteStack(stackName, retainResources, region, regionResolver.getAccountId(), clientRequestToken,
                roleArn, acting(region), RETAINED_ON_DELETE, stack -> { });
    }

    /** As above; {@code admission} throws, under the stack's lock, to refuse a stack in the state it is in by then. */
    private Future<?> deleteStack(String stackName, List<String> retainResources, String region, String accountId,
                                  String clientRequestToken, String roleArn, StackHandlerAuthorizer.Acting acting,
                                  Set<String> retainingPolicies, Consumer<Stack> admission) {
        validateRetainResources(retainResources);
        purgeExpiredDeletedStacks();
        Stack stack = resolveStack(stackName, region, accountId);
        if (stack == null) {
            if (AwsArnUtils.looksLikeArn(stackName)) {
                try {
                    AwsArnUtils.Arn arn = AwsArnUtils.parse(stackName);
                    if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())) {
                        throw new AwsException("ValidationError",
                                "Stack with id " + stackName + " does not exist", 400);
                    }
                } catch (IllegalArgumentException e) {
                    throw new AwsException("ValidationError",
                            "Stack with id " + stackName + " does not exist", 400);
                }
            }
            return CompletableFuture.completedFuture(null); // Already gone — no-op
        }
        // The check, the move to DELETE_IN_PROGRESS and the submission are one step under the
        // stack's lock. A retried or racing delete therefore finds either the stack as it was or a
        // deletion already running, and starts no second one; a stack that took this name since it
        // was resolved is a different stack, and is left alone.
        String stackId = stack.getStackId();
        List<String> retain = List.copyOf(retainResources);
        Future<?>[] submitted = new Future<?>[1];
        stacks.compute(stackKey(accountId, stack.getStackName(), region), (k, existing) -> {
            if (existing == null || !existing.getStackId().equals(stackId)) {
                return existing;
            }
            admission.accept(existing);
            if (isBeingDeleted(existing.getStatus())) {
                // A retry of the running delete is a no-op; one that would retain otherwise is refused.
                if ("DELETE_IN_PROGRESS".equals(existing.getStatus()) && !retain.equals(existing.getRetainResources())) {
                    throw new AwsException("ValidationError",
                            RETAIN_DIFFERS_FROM_DELETE.formatted(existing.getStackId()), 400);
                }
                return existing;
            }
            if (existing.isEnableTerminationProtection()) {
                // Real AWS rejects deletion of a protected stack and leaves it unchanged.
                throw new AwsException("ValidationError",
                        "Stack [" + existing.getStackId()
                                + "] cannot be deleted while TerminationProtection is enabled", 400);
            }
            if (!retain.isEmpty()) {
                if (!"DELETE_FAILED".equals(existing.getStatus())) {
                    throw new AwsException("ValidationError",
                            RETAIN_STACK_NOT_DELETE_FAILED.formatted(existing.getStackId()), 400);
                }
                for (String logicalId : retain) {
                    StackResource resource = existing.getResources().get(logicalId);
                    if (resource == null || "DELETE_COMPLETE".equals(resource.getStatus())) {
                        throw new AwsException("ValidationError", RETAIN_INVALID_STATE, 400);
                    }
                }
            }
            String deletingRole = roleArn != null ? roleArn : existing.getRoleArn();
            HandlerPrincipal deleting = acting == null ? null : acting.principal(deletingRole);
            CompletableFuture<Void> running = runningExecutions.get(existing.getStackId());
            if (running != null) {
                // The execution deletes the stack once it ends: a create stops before its next
                // resource, an update finishes, and the delete then removes all that was built.
                deferredDeletes.putIfAbsent(existing.getStackId(), new DeferredDelete(retain, retainingPolicies,
                        clientRequestToken, false, deletingRole, deleting));
                // A wait condition would hold the execution until its Timeout, up to 12 hours: it
                // fails as cancelled instead, and the execution ends.
                waitConditionSignals.cancel(existing.getStackId());
                submitted[0] = running;
                return existing;
            }
            StackMutationSnapshot snapshot = snapshot(existing);
            existing.setRoleArn(deletingRole);
            existing.setHandlerPrincipal(deleting);
            existing.setClientRequestToken(clientRequestToken);
            startDelete(existing, retain);
            try {
                submitted[0] = submitOperation(() -> RequestScopes.runAs(accountId, region, () -> {
                    publishStackStatus(existing, "DELETE_IN_PROGRESS", USER_INITIATED);
                    deleteStackResources(existing, retain, region, accountId, retainingPolicies);
                }));
            } catch (AwsException e) {
                restore(existing, snapshot);
                throw e;
            }
            return existing;
        });
        return submitted[0] != null ? submitted[0] : CompletableFuture.completedFuture(null);
    }

    /**
     * Refuses a malformed {@code RetainResources} as AWS does, before the stack is looked up: a
     * logical id outside 1 to 255 characters, then one named twice.
     */
    private static void validateRetainResources(List<String> retainResources) {
        if (retainResources.stream().anyMatch(id -> id.isEmpty() || id.codePointCount(0, id.length()) > 255)) {
            throw SmithyValidationErrors.validationError("Value '" + retainResources + "' at 'resourcesToRetain'"
                    + " failed to satisfy constraint: Member must satisfy constraint: [Member must have length"
                    + " less than or equal to 255, Member must have length greater than or equal to 1]");
        }
        if (new HashSet<>(retainResources).size() != retainResources.size()) {
            throw new AwsException("ValidationError", RETAIN_NOT_UNIQUE, 400);
        }
    }

    // ── ContinueUpdateRollback ────────────────────────────────────────────────

    /**
     * Retries the rollback of a stack in {@code UPDATE_ROLLBACK_FAILED}, the only status AWS accepts
     * it from; any other status is refused here, before anything changes, as is a malformed request
     * or a forced rollback that also names skips. The status check and the move to
     * {@code UPDATE_ROLLBACK_IN_PROGRESS} are one step under the stack's lock, so a racing update or
     * second retry is refused. Everything else, the {@code resourcesToSkip} checks against the stack
     * included, runs on the operation executor, because AWS accepts the call and reports a bad skip
     * as the reason the rollback failed again.
     */
    public Future<?> continueUpdateRollback(
            String stackNameOrArn, List<String> resourcesToSkip, boolean forceRollback, String region) {
        return continueUpdateRollback(stackNameOrArn, resourcesToSkip, forceRollback, region, null);
    }

    public Future<?> continueUpdateRollback(
            String stackNameOrArn, List<String> resourcesToSkip, boolean forceRollback, String region,
            String clientRequestToken) {
        return continueUpdateRollback(stackNameOrArn, resourcesToSkip, forceRollback, region, clientRequestToken, null);
    }

    /** As above, with the {@code RoleARN} the request names, which the stack keeps; null keeps the stack's. */
    public Future<?> continueUpdateRollback(
            String stackNameOrArn, List<String> resourcesToSkip, boolean forceRollback, String region,
            String clientRequestToken, String roleArn) {
        validateContinueUpdateRollback(stackNameOrArn, resourcesToSkip);
        if (forceRollback && !resourcesToSkip.isEmpty()) {
            throw new AwsException("ValidationError", FORCE_WITH_SKIPS, 400);
        }
        return submitUpdateRollback(stackNameOrArn, resourcesToSkip, forceRollback, region, clientRequestToken,
                roleArn, acting(region), "UPDATE_ROLLBACK_FAILED", stack -> CONTINUE_ROLLBACK_REFUSED);
    }

    /**
     * Rolls a stack paused in {@code UPDATE_FAILED} back to its last stable state, the one the failed update started
     * from. A stack in {@code CREATE_FAILED} has none, and is deleted: "This operation will delete a stack if it
     * doesn't contain a last known stable state" (RollbackStack reference). That delete rolls back the create, so it
     * takes what a DeletionPolicy of {@code RetainExceptOnCreate} marks, and what {@code Retain} marks too with
     * {@code retainExceptOnCreate}.
     *
     * @return the stack's ID
     */
    public String rollbackStack(String stackNameOrArn, boolean retainExceptOnCreate, String region,
                                String clientRequestToken) {
        return rollbackStack(stackNameOrArn, retainExceptOnCreate, region, clientRequestToken, null);
    }

    /** As above, with the {@code RoleARN} the request names, which the stack keeps; null keeps the stack's. */
    public String rollbackStack(String stackNameOrArn, boolean retainExceptOnCreate, String region,
                                String clientRequestToken, String roleArn) {
        validateStackName(stackNameOrArn);
        StackHandlerAuthorizer.Acting acting = acting(region);
        Stack stack = resolveStack(stackNameOrArn, region, currentAccount());
        if (stack != null && "CREATE_FAILED".equals(stack.getStatus())) {
            deleteStack(stack.getStackId(), List.of(), region, currentAccount(), clientRequestToken, roleArn, acting,
                    retainExceptOnCreate ? Set.of() : RETAINED_ON_CREATE_ROLLBACK,
                    current -> {
                        if (!"CREATE_FAILED".equals(current.getStatus())) {
                            throw new AwsException("ValidationError", rollbackRefusal(current), 400);
                        }
                    });
            return stack.getStackId();
        }
        submitUpdateRollback(stackNameOrArn, List.of(), false, region, clientRequestToken, roleArn, acting,
                "UPDATE_FAILED", this::rollbackRefusal);
        return stack.getStackId();
    }

    private String rollbackRefusal(Stack stack) {
        return ROLLBACK_REFUSED.formatted(stack.getStackId(), reportedStackStatus(stack));
    }

    /** Moves a stack in {@code fromStatus} to {@code UPDATE_ROLLBACK_IN_PROGRESS} and resumes its rollback. */
    private Future<?> submitUpdateRollback(String stackNameOrArn, List<String> resourcesToSkip, boolean forceRollback,
                                           String region, String clientRequestToken, String roleArn,
                                           StackHandlerAuthorizer.Acting acting, String fromStatus,
                                           Function<Stack, String> refusal) {
        String accountId = currentAccount();
        Stack found = resolveStack(stackNameOrArn, region, accountId);
        if (found == null) {
            throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackNameOrArn), 400);
        }
        String stackName = found.getStackName();
        List<String> skips = List.copyOf(resourcesToSkip);
        StackMutationSnapshot[] snapshot = new StackMutationSnapshot[1];
        Stack stack = stacks.compute(stackKey(accountId, stackName, region), (k, existing) -> {
            if (existing == null) {
                throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(stackNameOrArn), 400);
            }
            if (!fromStatus.equals(existing.getStatus())) {
                throw new AwsException("ValidationError", refusal.apply(existing), 400);
            }
            snapshot[0] = snapshot(existing);
            existing.setClientRequestToken(clientRequestToken);
            if (roleArn != null) {
                existing.setRoleArn(roleArn);
            }
            existing.setHandlerPrincipal(acting == null ? null : acting.principal(existing.getRoleArn()));
            existing.setStatus("UPDATE_ROLLBACK_IN_PROGRESS");
            recordEvent(existing, existing.getStackName(), existing.getStackId(),
                    STACK_TYPE, "UPDATE_ROLLBACK_IN_PROGRESS", USER_INITIATED);
            return existing;
        });
        try {
            persistStack(stack);
            return submitOperation(() -> RequestScopes.runAs(accountId, region, () -> {
                publishStackStatus(stack, "UPDATE_ROLLBACK_IN_PROGRESS", USER_INITIATED);
                resumeUpdateRollback(stack, skips, forceRollback, region);
            }));
        } catch (AwsException e) {
            if ("LimitExceededException".equals(e.getErrorCode())) {
                Stack restored = restoreStack(accountId, stackName, region, snapshot[0]);
                if (restored != null) {
                    persistStack(restored);
                }
            }
            throw e;
        }
    }

    /**
     * Refuses a malformed ContinueUpdateRollback request as AWS does, before the stack is looked up:
     * every constraint violation of {@code StackName} and {@code ResourcesToSkip} in one
     * {@code ValidationError}, with AWS's texts. A skip has no length limit.
     */
    private static void validateContinueUpdateRollback(String stackNameOrArn, List<String> resourcesToSkip) {
        List<String> violations = stackNameViolations(stackNameOrArn);
        if (resourcesToSkip.stream().anyMatch(skip -> !RESOURCE_TO_SKIP.matcher(skip).matches())) {
            violations.add("Value '" + resourcesToSkip + "' at 'resourcesToSkip' failed to satisfy constraint:"
                    + " Member must satisfy constraint: [Member must satisfy regular expression pattern: "
                    + RESOURCE_TO_SKIP.pattern() + "]");
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    /** Refuses a {@code StackName} AWS's model refuses, before anything else in the request is checked. */
    private static void validateStackName(String stackNameOrArn) {
        List<String> violations = stackNameViolations(stackNameOrArn);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    private static List<String> stackNameViolations(String stackNameOrArn) {
        List<String> violations = new ArrayList<>();
        if (stackNameOrArn == null) {
            violations.add(SmithyValidationErrors.notNull("stackName"));
        } else {
            if (stackNameOrArn.isEmpty()) {
                violations.add("Value '' at 'stackName' failed to satisfy constraint:"
                        + " Member must have length greater than or equal to 1");
            }
            if (!STACK_NAME.matcher(stackNameOrArn).matches()) {
                violations.add("Value '" + stackNameOrArn + "' at 'stackName' failed to satisfy constraint:"
                        + " Member must satisfy regular expression pattern: " + STACK_NAME.pattern());
            }
        }
        return violations;
    }

    private StackMutationSnapshot snapshot(Stack stack) {
        Map<ChangeSet, ChangeSetState> states = new IdentityHashMap<>();
        for (ChangeSet changeSet : stack.changeSetsSnapshot().values()) {
            states.put(changeSet, new ChangeSetState(changeSet.getStatus(), changeSet.getExecutionStatus()));
        }
        return new StackMutationSnapshot(stack.getStatus(), stack.getStatusReason(), stack.getLastUpdatedTime(),
                stack.eventsSnapshot(), stack.changeSetsSnapshot(), states, stack.getStackPolicyBody(),
                stack.getTemplateBody(), stack.getOriginalTemplateBody(), stack.isRollbackDisabled(),
                stack.getRoleArn(), stack.getHandlerPrincipal());
    }

    private void restore(Stack stack, StackMutationSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        stack.setStatusReason(snapshot.statusReason());
        stack.setStatus(snapshot.status());
        stack.setLastUpdatedTime(snapshot.lastUpdatedTime());
        stack.setStackPolicyBody(snapshot.stackPolicyBody());
        stack.setTemplateBody(snapshot.templateBody());
        stack.setOriginalTemplateBody(snapshot.originalTemplateBody());
        stack.setRollbackDisabled(snapshot.rollbackDisabled());
        stack.setRoleArn(snapshot.roleArn());
        stack.setHandlerPrincipal(snapshot.handlerPrincipal());
        stack.setEvents(new ArrayList<>(snapshot.events()));
        stack.setChangeSets(new LinkedHashMap<>(snapshot.changeSets()));
        snapshot.changeSetStates().forEach((changeSet, state) -> {
            changeSet.setStatus(state.status());
            changeSet.setExecutionStatus(state.executionStatus());
        });
    }

    private Stack restoreStack(String accountId, String stackName, String region,
                               StackMutationSnapshot snapshot) {
        return stacks.compute(stackKey(accountId, stackName, region), (key, current) -> {
            if (current != null) {
                restore(current, snapshot);
            }
            return current;
        });
    }

    private Future<?> submitOperation(Runnable operation) {
        try {
            return executor.submit(operation);
        } catch (RejectedExecutionException e) {
            throw operationLimitExceeded();
        }
    }

    static AwsException operationLimitExceeded() {
        return new AwsException("LimitExceededException",
                "Too many CloudFormation operations are in progress.", 400);
    }

    // ── GetTemplate ───────────────────────────────────────────────────────────

    private static final String STAGE_PROCESSED = "Processed";
    private static final String STAGE_ORIGINAL = "Original";

    // AWS's own enum order for the ValidationError message (measured against a real account).
    private static final List<String> TEMPLATE_STAGE_ENUM = List.of(STAGE_PROCESSED, STAGE_ORIGINAL);
    // AWS's own StagesAvailable order (Original first), which every GetTemplate call reports.
    private static final List<String> TEMPLATE_STAGES_AVAILABLE = List.of(STAGE_ORIGINAL, STAGE_PROCESSED);

    /** A template GetTemplate returns, with the stages its source offers. */
    public record StagedTemplate(String body, List<String> stagesAvailable) {}

    public StagedTemplate getTemplate(String stackName, String changeSetName, String templateStage,
                                      String region) {
        // AWS validates TemplateStage before it looks the stack up (measured against a real
        // account: an invalid stage is rejected the same way whether or not the stack exists), so
        // this must run before getStackOrThrow.
        String stage = validateTemplateStage(templateStage);
        if (changeSetName != null) {
            return changeSetTemplate(stackName, changeSetName, stage, region);
        }
        Stack stack = getStackOrThrow(stackName, region);
        // Processed is the SAM/AWS::Include-expanded form templateBody holds once creation is
        // claimed (and updated by executeTemplate).
        // Original (also the default, matching real AWS) is the template exactly as the caller
        // submitted it. originalTemplateBody is only absent for stacks persisted by a floci version
        // predating this field, hence the fallback to templateBody; getTemplateSummary reads the
        // same field for the same reason.
        String body = STAGE_PROCESSED.equals(stage) ? stack.getTemplateBody() : stack.getOriginalTemplateBody();
        if (body == null) {
            body = stack.getTemplateBody();
        }
        return new StagedTemplate(body != null ? body : "{}", TEMPLATE_STAGES_AVAILABLE);
    }

    /**
     * A change set's template: Original is the body it was created from, Processed the body its
     * execution deploys, with AWS::Include merged and the SAM transform applied, as recorded when
     * the change set was created. A change set without that record offers only Original.
     */
    private StagedTemplate changeSetTemplate(String stackName, String changeSetName, String stage,
                                             String region) {
        String accountId = currentAccount();
        Stack stack = getStackForChangeSet(stackName, changeSetName, region, accountId);
        ChangeSet cs = getChangeSetOrThrow(stack, changeSetName, region, accountId);
        String processed = "CREATE_COMPLETE".equals(cs.getStatus()) ? cs.getProcessedTemplateBody() : null;
        if (processed == null) {
            return new StagedTemplate(cs.getTemplateBody(), List.of(STAGE_ORIGINAL));
        }
        String body = STAGE_PROCESSED.equals(stage) ? processed : cs.getTemplateBody();
        return new StagedTemplate(body, TEMPLATE_STAGES_AVAILABLE);
    }

    private String validateTemplateStage(String templateStage) {
        // null means the caller omitted TemplateStage; "" means the caller sent it present and
        // empty. AWS rejects the latter (measured against a real account) and only defaults the
        // former, so this must not treat blank the same as absent.
        if (templateStage == null) {
            return STAGE_ORIGINAL;
        }
        if (!TEMPLATE_STAGE_ENUM.contains(templateStage)) {
            throw SmithyValidationErrors.validationError(
                    "Value '" + templateStage + "' at 'templateStage' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: ["
                            + String.join(", ", TEMPLATE_STAGE_ENUM) + "]");
        }
        return templateStage;
    }

    // ── GetTemplateSummary ────────────────────────────────────────────────────

    // IAM resource types whose corresponding property, when a literal string, requires
    // CAPABILITY_NAMED_IAM instead of the weaker CAPABILITY_IAM.
    private static final Map<String, String> IAM_RESOURCE_NAME_PROPERTY = Map.of(
            "AWS::IAM::Role", "RoleName",
            "AWS::IAM::User", "UserName",
            "AWS::IAM::Group", "GroupName",
            "AWS::IAM::ManagedPolicy", "ManagedPolicyName",
            "AWS::IAM::InstanceProfile", "InstanceProfileName");

    /**
     * Summarizes a template's Parameters, Resources, Transform and Metadata sections. Accepts the
     * same three input modes as the real API: an existing stack by name, an inline TemplateBody, or
     * a TemplateURL. Floci does not enforce IAM capabilities on CreateStack/UpdateStack, so the
     * Capabilities/CapabilitiesReason fields here are informational only, derived by scanning for
     * AWS::IAM:: resource types.
     */
    public TemplateSummary getTemplateSummary(String stackName, String templateBody, String templateUrl,
                                              String region) {
        String resolvedBody;
        if (stackName != null && !stackName.isBlank()) {
            Stack stack = getStackOrThrow(stackName, region);
            // Summarize the template as submitted, not the SAM-expanded version stack.getTemplateBody()
            // holds post-transform. originalTemplateBody is only absent for stacks persisted by a
            // floci version predating this field; there is no way to recover the pre-transform body
            // for those, so this falls back to the (already-transformed) templateBody until the
            // stack's next CreateChangeSet/UpdateStack call backfills the field.
            resolvedBody = stack.getOriginalTemplateBody() != null
                    ? stack.getOriginalTemplateBody()
                    : stack.getTemplateBody() != null ? stack.getTemplateBody() : "{}";
        } else {
            resolvedBody = resolveTemplateBody(templateBody, templateUrl);
            if (resolvedBody == null) {
                throw new AwsException("ValidationError",
                        "One of StackName, TemplateBody or TemplateURL must be specified.", 400);
            }
        }
        return buildTemplateSummary(readTemplate(resolvedBody));
    }

    /** Each parameter the template declares, with its {@link #parameterType}. */
    private static Map<String, String> parameterTypes(JsonNode template) {
        Map<String, String> types = new HashMap<>();
        template.path("Parameters").properties()
                .forEach(entry -> types.put(entry.getKey(), parameterType(entry.getValue())));
        return types;
    }

    /** A parameter declaration's {@code Type}, {@code String} when the template leaves it out. */
    private static String parameterType(JsonNode declaration) {
        return declaration.hasNonNull("Type") ? JsonNodes.asText(declaration.get("Type")) : "String";
    }

    private TemplateSummary buildTemplateSummary(JsonNode template) {
        String description = template.hasNonNull("Description") ? JsonNodes.asText(template.get("Description")) : null;
        String version = template.hasNonNull("AWSTemplateFormatVersion")
                ? JsonNodes.asText(template.get("AWSTemplateFormatVersion"))
                : "2010-09-09";

        List<TemplateSummary.ParameterDeclaration> parameters = new ArrayList<>();
        JsonNode paramsNode = template.path("Parameters");
        if (paramsNode.isObject()) {
            paramsNode.properties().iterator().forEachRemaining(entry -> {
                JsonNode p = entry.getValue();
                List<String> allowedValues = new ArrayList<>();
                if (p.path("AllowedValues").isArray()) {
                    for (JsonNode allowedValue : p.path("AllowedValues")) {
                        allowedValues.add(JsonNodes.asText(allowedValue));
                    }
                }
                parameters.add(new TemplateSummary.ParameterDeclaration(
                        entry.getKey(),
                        p.hasNonNull("Default") ? JsonNodes.asText(p.get("Default")) : null,
                        JsonNodes.asBoolean(p.path("NoEcho"), false),
                        p.hasNonNull("Description") ? JsonNodes.asText(p.get("Description")) : null,
                        parameterType(p),
                        allowedValues));
            });
        }

        LinkedHashSet<String> resourceTypes = new LinkedHashSet<>();
        boolean hasNamedIamResource = false;
        JsonNode resourcesNode = template.path("Resources");
        if (resourcesNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> resourceEntries = resourcesNode.properties().iterator();
            while (resourceEntries.hasNext()) {
                JsonNode resource = resourceEntries.next().getValue();
                JsonNode typeNode = resource.path("Type");
                if (!typeNode.isString()) {
                    continue;
                }
                String type = JsonNodes.asText(typeNode);
                resourceTypes.add(type);
                String nameProperty = IAM_RESOURCE_NAME_PROPERTY.get(type);
                // Presence alone counts as named, even when the value is an intrinsic function
                // (Ref, Fn::Sub, Fn::Join, ...) that only resolves at deploy time - CloudFormation
                // requires CAPABILITY_NAMED_IAM whenever the property is set at all.
                if (nameProperty != null && resource.path("Properties").has(nameProperty)) {
                    hasNamedIamResource = true;
                }
            }
        }

        List<String> declaredTransforms = new ArrayList<>();
        JsonNode transformNode = template.path("Transform");
        if (transformNode.isString()) {
            declaredTransforms.add(JsonNodes.asText(transformNode));
        } else if (transformNode.isArray()) {
            transformNode.forEach(t -> {
                if (t.isString()) {
                    declaredTransforms.add(JsonNodes.asText(t));
                }
            });
        }
        // AWS reports AWS::Include in DeclaredTransforms for the embedded Fn::Transform form too,
        // even with no top-level Transform section (measured against us-east-1).
        if (!declaredTransforms.contains(AwsIncludeProcessor.AWS_INCLUDE)
                && awsIncludeProcessor.containsAwsInclude(template)) {
            declaredTransforms.add(AwsIncludeProcessor.AWS_INCLUDE);
        }

        List<String> iamResourceTypes = resourceTypes.stream()
                .filter(t -> t.startsWith("AWS::IAM::"))
                .toList();
        List<String> capabilities = iamResourceTypes.isEmpty()
                ? List.of()
                : List.of(hasNamedIamResource ? "CAPABILITY_NAMED_IAM" : "CAPABILITY_IAM");
        String capabilitiesReason = iamResourceTypes.isEmpty()
                ? null
                : "The following resource(s) require capabilities: [" + String.join(", ", iamResourceTypes) + "]";

        String metadata = template.hasNonNull("Metadata") ? template.get("Metadata").toString() : null;

        return new TemplateSummary(description, parameters, new ArrayList<>(resourceTypes), version,
                declaredTransforms, capabilities, capabilitiesReason, metadata);
    }

    // ── DescribeStackEvents ───────────────────────────────────────────────────

    /**
     * The missing-stack message is the one AWS uses for this operation, {@code Stack [name] does
     * not exist}, which differs from DescribeStacks' {@code Stack with id name does not exist}.
     * Clients tell the two apart by text: the CDK's stack-event poller swallows exactly the
     * bracketed form once a stack it is watching has been deleted (its stack lookup swallows the
     * other), so any other wording escapes the poller and fails {@code cdk destroy --all} after
     * the first stack.
     */
    public List<StackEvent> describeStackEvents(String stackName, String region) {
        Stack stack = resolveStackForDescribe(stackName, region);
        if (stack == null) {
            throw new AwsException("ValidationError",
                    "Stack [" + stackName + "] does not exist", 400);
        }
        List<StackEvent> events = stack.eventsSnapshot();
        Collections.reverse(events);
        return events;
    }

    // ── DescribeStackResources ────────────────────────────────────────────────

    public List<StackResource> describeStackResources(String stackName, String region) {
        return describeStackResources(stackName, null, null, region);
    }

    /**
     * The stack's resources, narrowed by the two filters {@code DescribeStackResources} accepts.
     *
     * <p>AWS takes either {@code StackName} or {@code PhysicalResourceId}, never both: given a
     * physical id it answers with the whole stack that resource belongs to, rather than that one
     * resource. {@code LogicalResourceId} is only a filter on the result, so naming one the stack
     * does not have is an empty answer; {@code DescribeStackResource}, the singular action where
     * the resource is required rather than optional, is the one that raises for a miss.
     *
     * <p>Both filters being silently ignored is worse than it sounds for a caller that filters and
     * then reads the first member: it gets whichever resource the stack happens to list first.
     * Serverless Framework resolves an AppSync API id exactly that way.
     */
    public List<StackResource> describeStackResources(String stackName, String logicalResourceId,
                                                      String physicalResourceId, String region) {
        return describeStackResourcesView(stackName, logicalResourceId, physicalResourceId, region).resources();
    }

    /** The stack a call resolved to and the resources it answered with; the stack's own name and
     * id are what AWS stamps on every member, and the caller may not have supplied either. */
    public record StackResourcesView(String stackName, String stackId, List<StackResource> resources) {
    }

    /** @see #describeStackResources(String, String, String, String) */
    public StackResourcesView describeStackResourcesView(String stackName, String logicalResourceId,
                                                         String physicalResourceId, String region) {
        return stackResourcesView(stackName, logicalResourceId, physicalResourceId, region, RESOURCES_STACK_MISSING);
    }

    /** The stack {@code DescribeStackResource} looks in, which words a missing stack differently from its siblings. */
    public StackResourcesView describeStackResourceView(String stackName, String region) {
        return stackResourcesView(stackName, null, null, region, RESOURCE_STACK_MISSING);
    }

    private StackResourcesView stackResourcesView(String stackName, String logicalResourceId,
                                                  String physicalResourceId, String region, String stackMissing) {
        boolean hasStackName = stackName != null && !stackName.isBlank();
        boolean hasPhysicalId = physicalResourceId != null && !physicalResourceId.isBlank();
        // AWS words both and neither the same.
        if (hasStackName == hasPhysicalId) {
            throw new AwsException("ValidationError",
                    "Either StackName or PhysicalResourceId must be specified.", 400);
        }

        // A physical id names the stack, it does not narrow it: AWS returns "the associated
        // resources of the stack that the resource belongs to", which is the whole stack.
        Stack stack = hasStackName
                ? resolveStackForDescribe(stackName, region)
                : stackContaining(physicalResourceId, region);
        if (stack == null) {
            throw new AwsException("ValidationError", stackMissing.formatted(stackName), 400);
        }
        List<StackResource> resources = new ArrayList<>(stack.resourcesSnapshot().values());

        // Only a filter on the result. The reference documents no error for a logical id the
        // stack does not have, and DescribeStackResource, the singular action where the resource
        // is required rather than optional, is the one that raises for a miss.
        if (logicalResourceId != null && !logicalResourceId.isBlank()) {
            resources.removeIf(r -> !logicalResourceId.equals(r.getLogicalId()));
        }
        return new StackResourcesView(stack.getStackName(), stack.getStackId(), resources);
    }

    /**
     * The stack owning a physical id, for the {@code PhysicalResourceId}-only form of the call.
     *
     * <p>Live stacks are considered before deleted ones, newest first within each group.
     * {@code listStacks} answers oldest first and keeps deleted stacks for their retention window,
     * so walking it directly resolves a redeployed resource to the stack that used to own it.
     */
    private Stack stackContaining(String physicalResourceId, String region) {
        List<Stack> candidates = new ArrayList<>(listStacks(region));
        candidates.sort(Comparator
                .comparing((Stack s) -> "DELETE_COMPLETE".equals(s.getStatus()))
                .thenComparing(Stack::getCreationTime, Comparator.reverseOrder()));
        for (Stack stack : candidates) {
            boolean owns = stack.resourcesSnapshot().values().stream()
                    .anyMatch(r -> physicalResourceId.equals(r.getPhysicalId()));
            if (owns) {
                return stack;
            }
        }
        throw new AwsException("ValidationError",
                "Stack for " + physicalResourceId + " does not exist", 400);
    }

    // ── ListStacks ────────────────────────────────────────────────────────────

    /**
     * Summaries for the region's stacks, the ones still within the deleted-stack retention window
     * included. AWS keeps a deleted stack in ListStacks as {@code DELETE_COMPLETE} long after
     * DescribeStacks has stopped answering for it by name, which is how a client reconciles what
     * it deployed against what is left. A name reused after a delete lists twice, once per stack
     * id, as it does on AWS.
     *
     * <p>Reduced by stack id, because a stack being deleted is briefly in both maps: it is
     * retained before it is removed from the live one, so that it is never in neither.
     *
     * <p>The maps are read one after the other, the live one first and in full, rather than as one
     * concatenated pipeline. A delete retains before it removes, so reading in that order leaves a
     * stack mid-handover in at least one of the two views. Building both views up front breaks
     * that: a {@link ConcurrentHashMap} view reflects the table at some point at or since its own
     * creation and is not guaranteed to reflect a modification made after it, so a retained view
     * created before the retain need never show the stack, while a live view created after it can
     * already miss it. Traversing the retained view second does not rescue this, because it is
     * creation and not traversal that bounds the guarantee.
     */
    public List<Stack> listStacks(String region) {
        String accountId = currentAccount();
        Instant current = now();
        Map<String, Stack> byStackId = new LinkedHashMap<>();
        stacks.values().stream()
                .filter(s -> accountId.equals(ownerAccount(s)) && region.equals(s.getRegion()))
                .forEach(s -> byStackId.putIfAbsent(s.getStackId(), s));
        deletedStacks.values().stream()
                .filter(entry -> !entry.isExpired(current))
                .map(DeletedStackEntry::stack)
                .filter(s -> accountId.equals(ownerAccount(s)) && region.equals(s.getRegion()))
                .forEach(s -> byStackId.putIfAbsent(s.getStackId(), s));
        return byStackId.values().stream()
                .sorted(Comparator.comparing(Stack::getCreationTime))
                .toList();
    }

    // ── ListExports ─────────────────────────────────────────────────────────

    public Map<String, ExportEntry> listExports(String region) {
        Map<String, ExportEntry> result = new LinkedHashMap<>();
        String accountId = currentAccount();
        for (Stack stack : stacks.values()) {
            if (!accountId.equals(ownerAccount(stack)) || !region.equals(stack.getRegion())) {
                continue;
            }
            for (var entry : stack.exportsSnapshot().entrySet()) {
                result.put(entry.getKey(), new ExportEntry(entry.getKey(), entry.getValue(), stack.getStackId()));
            }
        }
        return result;
    }

    public record ExportEntry(String name, String value, String exportingStackId) {}

    // ── Private ───────────────────────────────────────────────────────────────

    private static Set<String> obsoleteExportNames(Set<String> former, Set<String> retained) {
        Set<String> obsolete = new LinkedHashSet<>(former);
        obsolete.removeAll(retained);
        return obsolete;
    }

    private void removeExports(String accountId, String region, Set<String> names) {
        for (String name : names) {
            removeExport(accountId, region, name);
        }
    }

    private void removeExport(String accountId, String region, String exportName) {
        String logicalKey = exportKey(region, exportName);
        exports.remove(accountExportKey(accountId, logicalKey));
        exportBackend.deleteForAccount(accountId, logicalKey);
    }

    private String exportKey(String region, String exportName) {
        return region + ":" + exportName;
    }
    private String accountExportKey(String accountId, String logicalKey) {
        return accountId + ":" + logicalKey;
    }


    private void validateExportNameAvailable(String region, String exportName,
                                             Map<String, String> oldExports,
                                             Map<String, String> newExports) {
        if (newExports.containsKey(exportName)) {
            throw new AwsException("ValidationError",
                    "Export with name " + exportName + " is already defined by this stack", 400);
        }
        if (!oldExports.containsKey(exportName) && exports.containsKey(accountExportKey(currentAccount(), region + ":" + exportName))) {
            throw new AwsException("ValidationError",
                    "Export with name " + exportName + " is already exported by another stack", 400);
        }
    }

    static Map<String, String> resolveDefaultParameters(JsonNode template, Map<String, String> callerParams) {
        Map<String, String> resolved = new HashMap<>(callerParams != null ? callerParams : Map.of());
        JsonNode paramDefs = template.path("Parameters");
        if (paramDefs.isObject()) {
            paramDefs.properties().iterator().forEachRemaining(e -> {
                String paramName = e.getKey();
                JsonNode paramDef = e.getValue();
                if (!resolved.containsKey(paramName) && paramDef.has("Default")) {
                    resolved.put(paramName, JsonNodes.asText(paramDef.path("Default")));
                }
            });
        }
        return resolved;
    }

    private record ChangeSetIncludes(String body, String failureReason) {
        private static final ChangeSetIncludes NONE = new ChangeSetIncludes(null, null);
    }

    private ChangeSetIncludes captureChangeSetIncludes(JsonNode submitted, Map<String, String> params,
                                                       String region, String accountId, String stackName, String stackId) {
        try {
            JsonNode included = mergeAwsIncludes(submitted, params, region, accountId, stackName, stackId);
            if (included == submitted) {
                return ChangeSetIncludes.NONE;
            }
            String body = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(included);
            return new ChangeSetIncludes(body, null);
        } catch (AwsException e) {
            return new ChangeSetIncludes(null, e.getMessage());
        }
    }

    private JsonNode mergeAwsIncludes(JsonNode template, Map<String, String> params, String region,
                                      String accountId, String stackName, String stackId) {
        if (!awsIncludeProcessor.containsAwsInclude(template)) {
            return template;
        }
        return awsIncludeProcessor.mergeIncludes(template, includeParameters(template, params, region),
                region, accountId, stackName, stackId, exportResolver(accountId, region));
    }

    /**
     * The parameter values {@code AWS::Include} sees: the given ones over each {@code Default}, with
     * readable {@code AWS::SSM::Parameter::Value<String>} parameters read from Parameter Store and
     * unreadable ones omitted so an include that does not reference them still expands (for example
     * during {@code DescribeChangeSet}) while a {@code Location} that does reference one is rejected
     * as unresolved.
     */
    private Map<String, String> includeParameters(JsonNode template, Map<String, String> params, String region) {
        Map<String, String> resolved = resolveDefaultParameters(template, params);
        JsonNode paramDefs = template.path("Parameters");
        if (!paramDefs.isObject()) {
            return resolved;
        }
        paramDefs.properties().iterator().forEachRemaining(e -> {
            if (!"AWS::SSM::Parameter::Value<String>".equals(JsonNodes.asText(e.getValue().path("Type")))) {
                return;
            }
            String parameterName = resolved.get(e.getKey());
            if (parameterName == null || parameterName.isBlank()) {
                resolved.remove(e.getKey());
                return;
            }
            try {
                resolved.put(e.getKey(), ssmService.getParameter(parameterName, false, region).getValue());
            } catch (AwsException ex) {
                LOG.debugv("Omitting unreadable SSM parameter {0} from AWS::Include context: {1}",
                        e.getKey(), ex.getMessage());
                resolved.remove(e.getKey());
            }
        });
        return resolved;
    }

    /**
     * The parameter values the SAM transform sees: the given ones over each {@code Default}, with
     * {@code AWS::SSM::Parameter::Value<String>} parameters and their list forms already read from
     * Parameter Store, as CloudFormation resolves them before it runs the transform. A parameter
     * that cannot be fetched leaves the values unresolved here; the execution path reports that
     * failure with its own error.
     */
    private Map<String, String> samTransformParameters(JsonNode template, Map<String, String> params, String region) {
        Map<String, String> given = resolveDefaultParameters(template, params);
        try {
            return resolveSsmParameters(template, given, region);
        } catch (AwsException e) {
            LOG.debugv("SAM transform sees unresolved parameters: {0}", e.getMessage());
            return given;
        }
    }

    /**
     * Substitutes the values of {@code AWS::SSM::Parameter::Value<String>} parameters and of its
     * list forms, which carry an SSM parameter <em>name</em>, with the value stored in Parameter
     * Store for the stack's account and region, as real CloudFormation does before template
     * processing. A list form's stored value is a comma-separated string, which the template
     * engine splits like a {@code CommaDelimitedList}. Missing parameters fail the stack operation
     * with the real AWS ValidationError. {@code AWS::SSM::Parameter::Name} and the other
     * {@code AWS::SSM::Parameter::Value<...>} types are not resolved and pass through verbatim.
     */
    private Map<String, String> resolveSsmParameters(JsonNode template, Map<String, String> params, String region) {
        JsonNode paramDefs = template.path("Parameters");
        if (!paramDefs.isObject()) {
            return params;
        }
        Map<String, String> resolved = new HashMap<>(params);
        List<String> missing = new ArrayList<>();
        paramDefs.properties().iterator().forEachRemaining(e -> {
            if (!readsParameterStore(JsonNodes.asText(e.getValue().path("Type")))) {
                return;
            }
            String parameterName = resolved.get(e.getKey());
            if (parameterName == null || parameterName.isBlank()) {
                return;
            }
            try {
                // A plaintext type: a Secrets Manager reference needs decryption, so it is refused.
                resolved.put(e.getKey(), ssmService.getParameter(parameterName, false, region).getValue());
            } catch (AwsException ex) {
                missing.add(parameterName);
            }
        });
        if (!missing.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Unable to fetch parameters [" + String.join(",", missing)
                            + "] from parameter store for this account", 400);
        }
        return resolved;
    }

    /**
     * The SSM parameter types resolveSsmParameters reads: the String form and the list forms the
     * template engine splits.
     */
    private static boolean readsParameterStore(String type) {
        return "AWS::SSM::Parameter::Value<String>".equals(type)
                || type.startsWith("AWS::SSM::Parameter::Value<")
                        && CloudFormationTemplateEngine.isListParameterType(type);
    }

    /**
     * Whether an update creates the resource again: its create failed and was kept. A nested stack that failed is
     * updated in place instead, and creates its own failed resources again.
     */
    private static boolean retriesCreate(StackResource resource) {
        return "CREATE_FAILED".equals(resource.getStatus())
                && (!STACK_TYPE.equals(resource.getResourceType()) || resource.getPhysicalId() == null);
    }

    /**
     * Takes the resources whose create failed out of the stack, so the update creates them as new ones, after
     * deleting what a failed create left behind. An entity the stack did not create is left alone.
     *
     * @return why one could not be deleted, or null
     */
    private String dropFailedCreates(Stack stack, String region) {
        List<StackResource> failedCreates = new ArrayList<>(stack.resourcesSnapshot().values());
        failedCreates.removeIf(resource -> !retriesCreate(resource));
        Collections.reverse(failedCreates);
        for (StackResource resource : failedCreates) {
            if (resource.getPhysicalId() != null && isDeletableOnStackDelete(resource)) {
                try {
                    deleteResourcePhysically(stack, resource, region, ownerAccount(stack));
                } catch (Exception e) {
                    if (!isAlreadyDeleted(e)) {
                        LOG.warnv("Could not delete {0} ({1}), left by a failed create in stack {2}: {3}",
                                resource.getResourceType(), resource.getPhysicalId(), stack.getStackName(),
                                e.getMessage());
                        return "Could not delete " + resource.getLogicalId() + ", left by a failed create: "
                                + e.getMessage();
                    }
                }
            }
            stack.getResources().remove(resource.getLogicalId());
        }
        return null;
    }

    private void executeTemplate(Stack stack, String submittedBody, String templateBody,
                                 Map<String, String> params, Map<String, String> tags,
                                 boolean isCreate, String region, String accountId, String stackPolicy,
                                 List<String> resourceTypes) {
        Map<String, String> previousTags = stack.tagsSnapshot();
        Map<String, String> operationTags = tags == null ? previousTags : new LinkedHashMap<>(tags);
        boolean stackTagsChanged = !operationTags.equals(previousTags);
        String undeletedFailedCreate = isCreate ? null : dropFailedCreates(stack, region);
        // Taken before the replacement below, so the snapshot carries the prior tags for a rollback.
        StackUpdateSnapshot previousState = snapshotForUpdate(stack);
        if (tags != null) {
            stack.replaceTags(tags);
        }
        RollbackDeployment rollbackDeployment = null;
        boolean updateCommitted = false;
        Set<String> attemptedResourceIds = new LinkedHashSet<>();
        try {
            if (undeletedFailedCreate != null) {
                rollbackFailedExecution(stack, region, isCreate, undeletedFailedCreate, previousState,
                        attemptedResourceIds, null);
                return;
            }
            Map<String, JsonNode[]> comparedProperties = new HashMap<>();
            Set<String> replacedResourceIds = new HashSet<>();
            Set<String> changedResourceIds = isCreate
                    ? Set.of()
                    : changedResourceIds(stack, templateBody, params, region, comparedProperties,
                            replacedResourceIds);
            // An update that resumes one paused in UPDATE_FAILED also updates what that one did not get to. The
            // stack already holds the failed template, so those compare with the last stable one instead.
            StackUpdateSnapshot stableState = isCreate ? null : stack.getUpdateRollbackSnapshot();
            Set<String> pendingResourceIds = pendingResourceIds(stack, stableState, region, accountId);
            PreviousDeployment stable = stableState == null ? null
                    : previousDeployment(stack, stableState, region, accountId);
            // The state the update started from, so a resolved value can be compared with what the
            // previous template resolved to while the loop below changes ids and attributes.
            PreviousDeployment previous = isCreate ? new PreviousDeployment(objectMapper.missingNode(), null, objectMapper.missingNode())
                    : previousDeployment(stack, previousState, region, accountId);
            JsonNode previousResources = previous.resources();
            JsonNode template = parseTemplate(templateBody);
            stack.setOriginalTemplateBody(submittedBody);

            // Merge Fn::Transform/AWS::Include snippets before SAM expansion, matching AWS order:
            // an included fragment may itself carry SAM resources. mergeIncludes returns the same
            // reference, unchanged, when the template carries no AWS::Include, which is what lets
            // the check below tell a real merge apart from a no-op one.
            JsonNode beforeInclude = template;
            template = mergeAwsIncludes(template, params, region, accountId,
                    stack.getStackName(), stack.getStackId());
            boolean includeMerged = template != beforeInclude;

            // Apply SAM transform if the template declares AWS::Serverless-2016-10-31
            boolean hasSamTransform = samTransformProcessor.hasSamTransform(template);
            if (hasSamTransform) {
                LOG.infov("Applying SAM transform for stack {0}", stack.getStackName());
                template = samTransformProcessor.expandSamTemplate(template,
                        samTransformParameters(template, params, region), regionResolver.partitionForRegion(region));
            }

            // Persist the merged/expanded tree, not the raw submitted body, whenever either
            // processor actually changed it, so the change-set baseline diffs against it instead of
            // against a stale Fn::Transform node. A template neither processor touched keeps its
            // submitted body byte for byte.
            // A template CloudFormation rejects outright fails before the stack takes it on, as the
            // synchronous check does for a template no transform touched.
            requireStringConditionReferencesIn(template);
            if (includeMerged || hasSamTransform) {
                templateBody = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(template);
            }
            Map<String, Set<String>> removedDependencies =
                    removedResourceDependencies(stack, template.path("Resources"), region);
            stack.setTemplateBody(templateBody);
            if (!isCreate) {
                changedResourceIds.addAll(pendingResourceIds);
                stack.setPendingUpdateResourceIds(List.copyOf(changedResourceIds));
            }

            // Merge default parameter values from the template with caller-supplied params
            Map<String, String> givenParams = resolveDefaultParameters(template, params);
            stack.replaceParameters(givenParams);
            Map<String, String> resolvedParams = resolveSsmParameters(template, givenParams, region);
            Map<String, String> parameterTypes = parameterTypes(template);
            stack.setResolvedParameters(new LinkedHashMap<>(resolvedParams));

            // Resolve conditions first
            Map<String, Boolean> conditions = resolveConditions(template, resolvedParams, stack, region, accountId);

            // A resource of a type the request's ResourceTypes leaves out fails the stack before anything is
            // provisioned, as a failure that is no one resource's.
            String undeclaredType = undeclaredResourceType(template.path("Resources"), conditions, resourceTypes);
            if (undeclaredType != null) {
                rollbackFailedExecution(stack, region, isCreate, undeclaredType, previousState, attemptedResourceIds, null);
                return;
            }

            // Mappings
            Map<String, JsonNode> mappings = templateMappings(template);

            // Process resources in order
            JsonNode resources = template.path("Resources");
            if (!isCreate && stackTagsChanged && resources.isObject()) {
                resources.properties().iterator().forEachRemaining(entry -> {
                    if (STACK_TYPE.equals(JsonNodes.asText(entry.getValue().path("Type")))) {
                        changedResourceIds.add(entry.getKey());
                    }
                });
            }
            Map<String, String> physicalIds = new LinkedHashMap<>();
            Map<String, Map<String, String>> resourceAttrs = new LinkedHashMap<>();

            // First pass: collect existing physicalIds
            collectResourceReferences(stack.resourcesSnapshot(), physicalIds, resourceAttrs);

            BiFunction<Map<String, String>, Map<String, Map<String, String>>, CloudFormationTemplateEngine> engineFor =
                    (ids, attributes) -> deploymentEngine(stack, region, accountId, resolvedParams, ids, attributes,
                            conditions, mappings, parameterTypes, resources);
            // What the previous template resolved to under the deployment it ran in, over the state
            // the update started from; null when that deployment is not known.
            CloudFormationTemplateEngine previousEngine = previous.engine();
            rollbackDeployment = previousEngine == null ? null : new RollbackDeployment(previous, resources,
                    comparedProperties, engineFor.apply(physicalIds, resourceAttrs), false);

            List<StackResource> failedResources = new ArrayList<>();
            Set<String> updatedResourceIds = new HashSet<>();
            if (resources.isObject()) {
                CfnResourceClaims claims = new CfnResourceClaims();
                if (!isCreate) {
                    claims.seed(previousState.resources(), previousResources, previousEngine);
                }
                CreationOrder order = topologicalSort(resources, conditions);
                List<String> sortedLogicalIds = order.sorted();
                Set<String> templateIds = new LinkedHashSet<>();
                resources.propertyNames().iterator().forEachRemaining(templateIds::add);

                if (!isCreate) {
                    for (String logicalId : sortedLogicalIds) {
                        StackResource existing = stack.getResources().get(logicalId);
                        if (existing != null && dispatcher.requiresUpdateRecovery(existing)) {
                            changedResourceIds.add(logicalId);
                        }
                    }
                }

                CloudFormationTemplateEngine readsEngine = engineFor.apply(physicalIds, resourceAttrs);
                // An update also updates what reads an attribute that moved, which the preview did not list.
                BiConsumer<String, Set<String>> updateReaders = (changedId, attributeNames) -> {
                    for (String candidateId : sortedLogicalIds) {
                        if (!changedResourceIds.contains(candidateId)
                                && referencesAnyAttribute(resources.path(candidateId).path("Properties"),
                                        changedId, attributeNames, conditions, readsEngine)) {
                            changedResourceIds.add(candidateId);
                        }
                    }
                };
                Runnable recordMovedAttributes = () -> recordCurrentAttributes(stack, region).forEach((movedId, names) -> {
                    resourceAttrs.replace(movedId, stack.getResources().get(movedId).getAttributes());
                    if (!isCreate) {
                        updateReaders.accept(movedId, names);
                    }
                });
                recordMovedAttributes.run();

                class ResourceOperation {
                    private final String logicalId;
                    private final JsonNode resDef;
                    private final String type;
                    private final StackResource previousResource;
                    private final CloudFormationTemplateEngine engine;
                    private final Map<String, String> priorAttrs = new HashMap<>();
                    private final boolean changedWhilePaused;
                    /** Whether two paused updates changed the resource, so its snapshot is not the stable state. */
                    private final boolean updatedSincePause;
                    /** Whether the stack decided this update's call to the resource's update handler, in place. */
                    private boolean updatesHandlerInPlace;

                    ResourceOperation(String id) {
                        logicalId = id;
                        resDef = resources.get(id);
                        type = JsonNodes.asText(resDef.path("Type"));
                        previousResource = stack.getResources().get(id);
                        updatedSincePause = stableState != null && previousResource != null
                                && previousResource.getAttributes().containsKey(CfnRollback.UPDATED_SINCE_PAUSE_ATTR);
                        changedWhilePaused = stableState != null && previousResource != null
                                && prepareResumedUpdate(stack, stableState, previousResource);
                        engine = isCreate
                                ? engineFor.apply(new HashMap<>(physicalIds), new HashMap<>(resourceAttrs))
                                : engineFor.apply(physicalIds, resourceAttrs);
                        if (previousResource == null) {
                            StackResource pending = new StackResource();
                            pending.setLogicalId(id);
                            pending.setResourceType(type);
                            stack.getResources().put(id, pending);
                        } else if (previousResource.getAttributes() != null) {
                            previousResource.getAttributes().forEach((key, value) -> {
                                if (value != null) {
                                    priorAttrs.put(key, value);
                                }
                            });
                        }
                        addEvent(stack, id, previousResource == null ? null : previousResource.getPhysicalId(), type,
                                isCreate || previousResource == null ? "CREATE_IN_PROGRESS" : "UPDATE_IN_PROGRESS", null);
                        attemptedResourceIds.add(id);
                    }

                    void report(StackEvent event) {
                        addEvent(stack, logicalId, event.getPhysicalResourceId(), type,
                                event.getResourceStatus(), event.getResourceStatusReason());
                    }

                    StackResource provision() {
                        // AWS::NoValue removes the property, wherever the template puts it, so no
                        // provisioner sees it: not a member, a list item or a whole property.
                        JsonNode props = engine.omitNoValue(resDef.path("Properties"));
                        String priorId = previousResource == null ? null : previousResource.getPhysicalId();
                        CfnResourceClaims.Identity identity = CfnResourceClaims.identity(type, logicalId, props, engine);
                        String conflictingId = claims.claim(identity, logicalId, priorId, stack.getResources());
                        if (conflictingId != null) {
                            StackResource failure = failed(conflictingId + " already exists in stack " + stack.getStackId());
                            failure.setPhysicalId(priorId);
                            return failure;
                        }
                        if (STACK_TYPE.equals(type)) {
                            Optional<String> refusedPass = passRoleRefusal(type,
                                    ProvisionContext.isUpdate(priorId) ? Handler.UPDATE : Handler.CREATE, props);
                            if (refusedPass.isPresent()) {
                                return refusedCall(refusedPass.get(), priorId);
                            }
                            return executeNestedStack(stack, logicalId,
                                    props.isMissingNode() ? null : props,
                                    engine, operationTags, region, accountId, isCreate, previousResource);
                        }
                        PreviousDeployment baseline = pendingResourceIds.contains(logicalId) ? stable : previous;
                        JsonNode previousDefinition = baseline.resources().path(logicalId);
                        JsonNode priorProps = type.equals(JsonNodes.asText(previousDefinition.path("Type")))
                                && previousDefinition.path("Properties").isObject()
                                ? previousDefinition.path("Properties") : null;
                        JsonNode provisionProps = props.isMissingNode() ? null : props;
                        JsonNode[] comparedForms = comparedProperties.get(logicalId);
                        boolean updating = ProvisionContext.isUpdate(priorId);
                        // The preview's Replacement, or a create-only value that resolves differently now
                        // than it did when the stack was last updated: a resource this update changed
                        // after the preview was computed (a GetAtt of a resource whose attributes moved).
                        boolean replaces = replacedResourceIds.contains(logicalId)
                                || (updating && resolvedCreateOnlyChanged(type, logicalId, priorProps, provisionProps, engine,
                                        baseline.engine()));
                        PropertyChanges changes = PropertyChanges.between(type,
                                updating, priorProps,
                                provisionProps,
                                comparedForms != null ? comparedForms[0] : null,
                                comparedForms != null ? comparedForms[1] : null,
                                updating ? replaces : null);
                        if (changedWhilePaused && baseline == stable) {
                            changes = changes.rewritingUnchanged();
                        }
                        if (dispatcher.provisions(type)) {
                            Optional<String> refusedPass = passRoleRefusal(type,
                                    !updating || replaces ? Handler.CREATE : Handler.UPDATE, provisionProps);
                            if (refusedPass.isPresent()) {
                                return refusedCall(refusedPass.get(), priorId);
                            }
                        }
                        HandlerPrincipal acting = stackHandlers == null || !StackHandlerAuthorizer.decides(type) ? null
                                : stack.getHandlerPrincipal();
                        JsonNode decided = acting == null ? null : handlerState(provisionProps, engine);
                        StackHandlerAuthorizer.CreateCheck createCheck = null;
                        updatesHandlerInPlace = acting != null && updating && !replaces;
                        if (acting != null) {
                            Optional<String> refused;
                            if (!updating || replaces) {
                                createCheck = stackHandlers.create(type, logicalId, decided, acting, region,
                                        accountId, generated -> dispatcher.generatedName(type, decided, generated));
                                refused = createCheck.beforeProvision();
                            } else {
                                refused = stackHandlers.refusal(type, Handler.UPDATE, priorId, decided, acting,
                                        region, accountId);
                                if (refused.isEmpty() && priorProps != null && baseline.engine() != null) {
                                    refused = stackHandlers.taggingRefusal(type, priorId, decided,
                                            handlerState(baseline.engine().omitNoValue(priorProps),
                                                    baseline.engine()), decided, acting, region, accountId);
                                }
                            }
                            if (refused.isPresent()) {
                                return refusedCall(refused.get(), priorId);
                            }
                        }
                        StackResource provisioned = dispatcher.provision(logicalId, type, provisionProps,
                                engine, region, accountId, stack.getStackName(),
                                priorId, previousResource == null ? Map.of() : previousResource.getAttributes(),
                                this::report,
                                priorProps, changes, stack.getDelegatedRoleBoundaryArn(), baseline.engine(),
                                stack.getCallerPrincipalArn(), createCheck == null ? null : createCheck::generated);
                        if (createCheck != null && createCheck.refusal().isPresent()) {
                            return refusedCall(createCheck.refusal().get(), priorId);
                        }
                        if (decided != null) {
                            recordHandlerModel(provisioned, type, decided, priorId, priorAttrs);
                        }
                        markFailedUpdate(provisioned);
                        return provisioned;
                    }

                    /**
                     * Why the stack's principal may not hand the roles {@code properties} name to the service behind
                     * {@code type}, before the call of {@code handler}, or empty: decided before the type's
                     * provisioner, or the nested stack, is asked for anything, as AWS's emulator decides it before
                     * the create or update it carries out.
                     */
                    private Optional<String> passRoleRefusal(String type, Handler handler, JsonNode properties) {
                        HandlerPrincipal passing = stackHandlers == null ? null : stack.getHandlerPrincipal();
                        return passing == null ? Optional.empty() : stackHandlers.passRoleRefusal(type, handler,
                                handlerState(properties, engine), passing);
                    }

                    /** The resource whose handler was refused its call, which keeps what it had. */
                    private StackResource refusedCall(String reason, String priorId) {
                        StackResource failure = failed(reason);
                        failure.setPhysicalId(priorId);
                        return failure;
                    }

                    StackResource create() {
                        try {
                            return RequestScopes.callAs(accountId, region, this::provision);
                        } catch (RuntimeException e) {
                            // Resolution and nested stacks can fail before the dispatcher returns a result.
                            return failed(e.getMessage());
                        }
                    }

                    CompletableFuture<StackResource> start() {
                        // Nested stacks recurse on the operation thread. Leaf work never queues behind it.
                        if (STACK_TYPE.equals(type)) {
                            return CompletableFuture.completedFuture(create());
                        }
                        try {
                            return CompletableFuture.supplyAsync(this::create, createWorkers);
                        } catch (RejectedExecutionException ignored) {
                            // Shutting down. As a failed create it still lets the running ones finish and roll back.
                            return CompletableFuture.completedFuture(failed("Resource creation cancelled"));
                        }
                    }

                    private StackResource failed(String reason) {
                        StackResource failed = new StackResource();
                        failed.setLogicalId(logicalId);
                        failed.setResourceType(type);
                        failed.setStatus("CREATE_FAILED");
                        failed.setStatusReason(reason);
                        markFailedUpdate(failed);
                        return failed;
                    }

                    /**
                     * Marks {@code result}, where it failed an update in place whose handler call the stack decided,
                     * so the rollback that puts it back decides that call again; the mark of an earlier operation
                     * goes.
                     */
                    private void markFailedUpdate(StackResource result) {
                        result.getAttributes().remove(StackHandlerAuthorizer.FAILED_UPDATE_ATTR);
                        if (updatesHandlerInPlace && ("CREATE_FAILED".equals(result.getStatus())
                                || "UPDATE_FAILED".equals(result.getStatus()))) {
                            result.getAttributes().put(StackHandlerAuthorizer.FAILED_UPDATE_ATTR, "true");
                        }
                    }
                }

                LinkedHashSet<String> pending = new LinkedHashSet<>(sortedLogicalIds);
                Set<String> parallel = new HashSet<>();
                if (isCreate) {
                    for (String id : pending) {
                        if (dispatcher.createsInParallel(JsonNodes.asText(resources.get(id).path("Type")))) {
                            parallel.add(id);
                        }
                    }
                }
                Map<ResourceOperation, CompletableFuture<StackResource>> running = new LinkedHashMap<>();
                String lastUpdatedId = null;
                while (!pending.isEmpty() || !running.isEmpty()) {
                    ResourceOperation operation;
                    StackResource resource;
                    if (isCreate) {
                        while (failedResources.isEmpty() && running.size() < MAX_PARALLEL_CREATES
                                && running.values().stream().noneMatch(CompletableFuture::isDone)) {
                            String id = order.nextReady(pending, physicalIds.keySet(), parallel);
                            if (id == null || deferredDeletes.containsKey(stack.getStackId())) {
                                break;
                            }
                            pending.remove(id);
                            ResourceOperation next = new ResourceOperation(id);
                            running.put(next, next.start());
                        }
                        if (running.isEmpty()) {
                            break;
                        }
                        CompletableFuture.anyOf(running.values().toArray(CompletableFuture[]::new)).join();
                        operation = running.entrySet().stream().filter(entry -> entry.getValue().isDone())
                                .findFirst().orElseThrow().getKey();
                        resource = running.remove(operation).join();
                    } else {
                        String id = nextChanged(sortedLogicalIds, lastUpdatedId, pending, changedResourceIds);
                        if (id == null) {
                            break;
                        }
                        pending.remove(id);
                        lastUpdatedId = id;
                        operation = new ResourceOperation(id);
                        resource = operation.provision();
                    }
                    String logicalId = operation.logicalId;
                    String type = operation.type;
                    JsonNode resDef = operation.resDef;
                    CloudFormationTemplateEngine engine = operation.engine;
                    StackResource previousResource = operation.previousResource;
                    String priorId = previousResource == null ? null : previousResource.getPhysicalId();
                    Map<String, String> priorAttrs = operation.priorAttrs;
                    boolean creating = isCreate || previousResource == null;
                    resource.setUpdateReplacePolicy(JsonNodes.asText(resDef.path("UpdateReplacePolicy"), null));
                    if (!creating) {
                        if ("CREATE_COMPLETE".equals(resource.getStatus())) {
                            resource.setStatus("UPDATE_COMPLETE");
                        } else if ("CREATE_FAILED".equals(resource.getStatus())) {
                            resource.setStatus("UPDATE_FAILED");
                        }
                    }
                    // Both branches return a fresh StackResource, so the policy is carried over here
                    // rather than on the instance the loop started with.
                    resource.setDeletionPolicy(JsonNodes.asText(resDef.path("DeletionPolicy"), null));
                    if (STACK_TYPE.equals(type) || dispatcher.isCustomResourceType(type)) {
                        recordTemplateUses(resource, collectResourceDependencies(resDef, templateIds, conditions),
                                physicalIds);
                    }
                    stack.getResources().put(logicalId, resource);

                    physicalIds.put(logicalId, resource.getPhysicalId());
                    resourceAttrs.put(logicalId, resource.getAttributes());

                    if (!isCreate) {
                        boolean replaced = dispatcher.hasReplacementUpdate(resource)
                                || (priorId != null && !priorId.equals(resource.getPhysicalId()));
                        if (replaced) {
                            for (String candidateId : sortedLogicalIds) {
                                if (!changedResourceIds.contains(candidateId)) {
                                    Set<String> deps = new LinkedHashSet<>();
                                    collectDependencies(resources.path(candidateId).path("Properties"),
                                            templateIds, deps, conditions);
                                    if (deps.contains(logicalId)) {
                                        changedResourceIds.add(candidateId);
                                    }
                                }
                            }
                        } else {
                            // In-place updates can still change attributes (e.g. LatestVersionNumber of LaunchTemplate)
                            Map<String, String> newAttrs = resource.getAttributes();
                            Set<String> changedAttrNames = new HashSet<>();
                            if (newAttrs != null) {
                                for (Map.Entry<String, String> entry : newAttrs.entrySet()) {
                                    if (!Objects.equals(entry.getValue(), priorAttrs.get(entry.getKey()))) {
                                        changedAttrNames.add(entry.getKey());
                                    }
                                }
                            }
                            for (String priorKey : priorAttrs.keySet()) {
                                if (newAttrs == null || !newAttrs.containsKey(priorKey)) {
                                    changedAttrNames.add(priorKey);
                                }
                            }
                            if (!changedAttrNames.isEmpty()) {
                                updateReaders.accept(logicalId, changedAttrNames);
                            }
                        }
                    }

                    addEvent(stack, logicalId, resource.getPhysicalId(), type,
                            resource.getStatus(), resource.getStatusReason());

                    if ("CREATE_FAILED".equals(resource.getStatus())
                            || "UPDATE_FAILED".equals(resource.getStatus())) {
                        // More than one create can fail while the running ones finish.
                        failedResources.add(resource);
                        // A provisioner that keeps the failed attempt's identity and tracking for
                        // its own rollback is not restored here; the rollback walker owns it. With
                        // rollback disabled none may follow, so what failed is put back at once.
                        if (!isCreate && previousResource != null
                                && (!dispatcher.retainsFailedUpdateState(resource)
                                        || undoKeptAttempt(stack, previousResource, resource))) {
                            // Provisioners work on a copy of the stored resource metadata. Keep the
                            // last known-good identity and status when an update attempt fails so a
                            // later retry or stack deletion still manages the original resource.
                            // Preserve any additional resources that the failed attempt could not
                            // clean up, otherwise restoring this object would orphan them.
                            dispatcher.mergeFailedUpdateResourceTracking(previousResource, resource);
                            if (resource.getAttributes().containsKey(StackHandlerAuthorizer.FAILED_UPDATE_ATTR)) {
                                previousResource.getAttributes().put(StackHandlerAuthorizer.FAILED_UPDATE_ATTR, "true");
                            }
                            String rollbackFailure = resource.getAttributes().get(
                                    CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
                            if (rollbackFailure == null) {
                                // The rollback walker must know this resource is already restored;
                                // otherwise an earlier UPDATE_COMPLETE status looks like an
                                // unhandled mutation and incorrectly becomes ROLLBACK_FAILED. One an
                                // earlier paused update changed is back at what that one gave it, with the
                                // snapshot from which the rollback still has to undo it.
                                if (!operation.changedWhilePaused) {
                                    previousResource.getAttributes().put(
                                            CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR,
                                            "true");
                                } else if (!operation.updatedSincePause) {
                                    previousResource.getAttributes().remove(CfnRollback.UPDATED_SINCE_PAUSE_ATTR);
                                }
                            } else {
                                // Restoration was attempted eagerly by the provisioner but did not
                                // complete. Carry that failure onto the committed resource so the
                                // rollback walker reports UPDATE_ROLLBACK_FAILED rather than claiming
                                // the stale snapshot is live.
                                previousResource.getAttributes().put(
                                        CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                                        rollbackFailure);
                            }
                            if (stack.isRollbackDisabled()) {
                                previousResource.setStatus(resource.getStatus());
                                previousResource.setStatusReason(resource.getStatusReason());
                            }
                            stack.getResources().put(logicalId, previousResource);
                        }
                        if (!isCreate) {
                            break;
                        }
                    } else {
                        updatedResourceIds.add(logicalId);
                        recordMovedAttributes.run();
                        if (stableState != null && !pendingResourceIds.contains(logicalId)
                                && returnsToStable(resource, stableState, stable, resDef, engine)) {
                            dispatcher.clearUpdate(resource);
                            resource.getAttributes().remove(CfnRollback.UPDATED_SINCE_PAUSE_ATTR);
                            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
                        }
                    }
                }
                if (isCreate && deferredDeletes.containsKey(stack.getStackId())) {
                    return;
                }
            }

            if (!isCreate) {
                stack.setPendingUpdateResourceIds(changedResourceIds.stream()
                        .filter(id -> !updatedResourceIds.contains(id)).toList());
            }

            // A resource failed to provision: stop, and (on create, unless OnFailure says otherwise) roll
            // back what we built so a corrected re-deploy starts from a clean slate (acceptance criterion #9).
            if (!failedResources.isEmpty()) {
                rollbackFailedExecution(
                        stack, region, isCreate, failedResources, previousState,
                        attemptedResourceIds, rollbackDeployment);
                return;
            }

            CloudFormationTemplateEngine finalEngine = new CloudFormationTemplateEngine(
                    accountId, region, stack.getStackName(),
                    stack.getStackId(), resolvedParams, physicalIds, resourceAttrs, conditions, mappings, objectMapper,
                    exportResolver(accountId, region),
                    value -> dynamicReferences.resolveDynamicReferences(value, region, false),
                    (name, output, outputRegion, roleArn) ->
                            resolveStackOutput(accountId, name, output, outputRegion, roleArn),
                    parameterTypes,
                    (id, attribute, value) -> dispatcher.attributeValue(
                            JsonNodes.asText(resources.path(id).path("Type")), attribute, value));

            // Resolve outputs before mutating stack/global export state, so failed updates do not
            // leave stale or partially registered exports behind.
            Map<String, String> oldExports = stack.exportsSnapshot();
            Map<String, String> newOutputs = new LinkedHashMap<>();
            Map<String, String> newExports = new LinkedHashMap<>();
            Map<String, String> newOutputExportNames = new LinkedHashMap<>();
            // An output whose Condition is false is left out unresolved, as on AWS: DescribeStacks
            // does not list it, and what it reads is never read (measured, eu-west-1, 2026-10-16).
            Map<String, JsonNode> outputs = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> output : template.path("Outputs").properties()) {
                String condition = JsonNodes.asText(output.getValue().path("Condition"), null);
                if (condition == null || conditions.getOrDefault(condition, false)) {
                    outputs.put(output.getKey(), output.getValue());
                }
            }
            Map<String, String> outputValues = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> output : outputs.entrySet()) {
                try {
                    outputValues.put(output.getKey(), finalEngine.resolveString(output.getValue().path("Value"),
                            "Template format error: Every Value member must be a string."));
                } catch (AwsException e) {
                    LOG.warnv("Stack {0} output {1} failed: {2}", stack.getStackName(), output.getKey(),
                            e.getMessage());
                    rollbackFailedExecution(stack, region, isCreate, e.getMessage(), previousState,
                            attemptedResourceIds, rollbackDeployment);
                    return;
                }
            }
            outputs.forEach((key, outputDef) -> {
                String value = outputValues.get(key);
                newOutputs.put(key, value);

                // Register exports
                JsonNode exportNode = outputDef.path("Export").path("Name");
                if (!exportNode.isMissingNode()) {
                    String exportName = finalEngine.resolve(exportNode);
                    validateExportNameAvailable(region, exportName, oldExports, newExports);
                    newExports.put(exportName, value);
                    newOutputExportNames.put(key, exportName);
                }
            });

            stack.replaceOutputs(newOutputs);
            stack.replaceExports(newExports);
            stack.replaceOutputExportNames(newOutputExportNames);
            recordDynamicReferenceDigests(stack, template, region);
            newExports.forEach((exportName, value) -> {
                String logicalKey = exportKey(region, exportName);
                exports.put(accountExportKey(accountId, logicalKey), value);
                exportBackend.putForAccount(accountId, logicalKey, value);
                LOG.infov("Registered export {0} = {1} from stack {2}",
                        exportName, value, stack.getStackName());
            });
            removeExports(accountId, region, obsoleteExportNames(oldExports.keySet(), newExports.keySet()));

            if (isCreate) {
                stack.replaceTags(operationTags);
            }

            if (!isCreate) {
                updateCommitted = true;
                if (stackPolicy != null) {
                    stack.setStackPolicyBody(stackPolicy);
                }
                stack.replaceTags(operationTags);
                stack.getResources().values().forEach(resource -> {
                    resource.getAttributes().remove(CfnRollback.NESTED_STACK_UPDATE_SNAPSHOT_ATTR);
                    resource.getAttributes().remove(CfnRollback.UPDATED_SINCE_PAUSE_ATTR);
                    resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
                    CfnRollback.commitCreate(resource);
                });
                stack.setUpdateRollbackSnapshot(null);
                stack.setUpdateRollbackResourceIds(null);
                stack.setPendingUpdateResourceIds(null);
                refreshTemplateUses(stack, resources, conditions, physicalIds);
                removedDependencies.forEach((id, uses) -> {
                    StackResource removed = stack.getResources().get(id);
                    if (removed != null) {
                        addTemplateUses(removed, uses, physicalIds);
                    }
                });
                if (hasReplacementUpdates(stack) || hasRemovedOrConditionFalseResources(stack, resources, conditions)) {
                    stack.setStatus("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS");
                    stack.setLastUpdatedTime(now());
                    addEvent(stack, stack.getStackName(), stack.getStackId(),
                            STACK_TYPE,
                            "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS", null);
                    // The committed template and new physical IDs must be durable before old
                    // resources are deleted during post-update cleanup.
                    persistStack(stack);
                }
                // Both cleanup paths feed the single final status/reason writer. A removed resource
                // whose delete failed is tried once more after the replacement cleanup, as an entity
                // a replacement displaced can still use it: an old load balancer on a subnet the same
                // update removed.
                List<StackResource> removed = removedOrConditionFalseResources(stack, resources, conditions, region);
                List<StackResource> retried = deleteRemovedOrConditionFalseResources(
                        stack, resources, conditions, region);
                // A resource now gone from the stack can still owe a delete a skipped rollback left,
                // whatever its DeletionPolicy says about its own entity. It shares the rounds of the
                // others, as what it owes can still use what they owe.
                removed.removeAll(stack.getResources().values());
                List<UpdateCleanupFailure> displacedFailures = finishCommittedResourceCleanup(stack, region, removed);
                List<UpdateCleanupFailure> cleanupFailures = new ArrayList<>();
                for (StackResource resource : retried) {
                    UpdateCleanupFailure failure = deleteRemovedResource(stack, resource, region, true);
                    if (failure != null) {
                        cleanupFailures.add(failure);
                    }
                }
                cleanupFailures.addAll(displacedFailures);
                finishCommittedStackUpdate(stack, cleanupFailures);
                return;
            }

            stack.getResources().values().forEach(CfnRollback::commitCreate);
            // Recorded before the status, as the failed paths do: once the status is terminal another
            // operation may take the stack and its token, and this event carries this operation's.
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "CREATE_COMPLETE", null);
            stack.setLastUpdatedTime(now());
            stack.setStatus("CREATE_COMPLETE");
            persistStack(stack);
            LOG.infov("Stack {0} execution complete: CREATE_COMPLETE", stack.getStackName());

        } catch (Exception e) {
            if (!isCreate && updateCommitted) {
                LOG.errorv(
                        "Stack {0} update cleanup could not finish: {1}",
                        stack.getStackName(), e.getMessage());
                stack.setStatus("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS");
                stack.setStatusReason(e.getMessage());
                stack.setLastUpdatedTime(now());
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE,
                        "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS", e.getMessage());
                persistStack(stack);
                return;
            }
            LOG.errorv("Stack {0} execution failed: {1}", stack.getStackName(), e.getMessage());
            if (isCreate) {
                stack.setStatusReason(e.getMessage());
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "CREATE_FAILED", e.getMessage());
                stack.setStatus("CREATE_FAILED");
                stack.replaceTags(operationTags);
                settleFailedCreate(stack);
                persistStack(stack);
            } else {
                if (!pausesFailedUpdate(stack, previousState)) {
                    stack.replaceTags(previousTags);
                }
                rollbackFailedUpdate(
                        stack, region, previousState, attemptedResourceIds, e.getMessage(), rollbackDeployment);
            }
        }
    }

    /**
     * Why the stack fails for a resource of a type {@code declared}, the request's {@code ResourceTypes}, leaves out,
     * or null when the request names none or names every type the template creates. The API reference: "If the list
     * of resource types doesn't include a resource that you're creating, the stack creation fails", and for an update
     * "the stack update fails"; the User Guide: "users must specify all the resource types that are in their
     * template". A resource whose condition is false is not created, so its type needs no naming.
     */
    static String undeclaredResourceType(JsonNode resources, Map<String, Boolean> conditions, List<String> declared) {
        if (declared == null || declared.isEmpty() || !resources.isObject()) {
            return null;
        }
        for (Map.Entry<String, JsonNode> resource : resources.properties()) {
            String condition = JsonNodes.asText(resource.getValue().path("Condition"), null);
            String type = JsonNodes.asText(resource.getValue().path("Type"), null);
            if (type != null && (condition == null || conditions.getOrDefault(condition, false))
                    && !declaresResourceType(declared, type)) {
                return "Resource type " + type + " of resource " + resource.getKey()
                        + " is not among the ResourceTypes the request specified.";
            }
        }
        return null;
    }

    /**
     * Whether {@code declared}, a request's {@code ResourceTypes}, names {@code type}: the type itself, or a name
     * ending in {@code ::*} for every type under it, as {@code AWS::*}, {@code AWS::EC2::*} and {@code Custom::*} do
     * in the User Guide's three-part naming.
     */
    static boolean declaresResourceType(List<String> declared, String type) {
        return declared.stream().anyMatch(name -> name.equals(type)
                || name.endsWith("::*") && type.startsWith(name.substring(0, name.length() - 1)));
    }

    /**
     * The ids of the resources an update adds or modifies. {@code comparedProperties} receives, for
     * the modified ones the diff compared, the {@code Properties} of the compared forms, previous
     * then current; see the change-set diff it comes from. {@code replacedIds} receives the modified
     * ones whose change says {@code Replacement: True}, so an update replaces exactly what the
     * preview said it would.
     */
    private Set<String> changedResourceIds(Stack stack, String templateBody, Map<String, String> params,
                                           String region, Map<String, JsonNode[]> comparedProperties,
                                           Set<String> replacedIds) {
        ChangeSet changeSet = new ChangeSet();
        changeSet.setStackName(stack.getStackName());
        changeSet.setStackId(stack.getStackId());
        changeSet.setChangeSetType("UPDATE");
        changeSet.setTemplateBody(templateBody);
        changeSet.setParameters(params);

        Set<String> changedResourceIds = new LinkedHashSet<>();
        for (ResourceChange change : computeChangeSetChanges(changeSet, region, comparedProperties)) {
            if ("Add".equals(change.action()) || "Modify".equals(change.action())) {
                changedResourceIds.add(change.logicalResourceId());
                if (REPLACEMENT_TRUE.equals(change.replacement())) {
                    replacedIds.add(change.logicalResourceId());
                }
            }
        }
        return changedResourceIds;
    }


    /**
     * Handles a resource that failed to provision.
     *
     * <p>On a <b>create</b>, follows the stack's {@code OnFailure}: by default it rolls back by deleting
     * resources created by the failed execution, and with {@code DO_NOTHING} or {@code DELETE} it leaves the
     * stack {@code CREATE_FAILED} (see {@link #settleFailedCreate}). On an <b>update</b>, restores the prior
     * resource, template, output, and export state.
     */
    void rollbackFailedExecution(
            Stack stack,
            String region,
            boolean isCreate,
            StackResource failedResource,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds, RollbackDeployment deployment) {
        rollbackFailedExecution(stack, region, isCreate, List.of(failedResource), previousState,
                attemptedResourceIds, deployment);
    }

    /** As above, for every resource that failed, in the order they did. */
    private void rollbackFailedExecution(
            Stack stack,
            String region,
            boolean isCreate,
            List<StackResource> failedResources,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds, RollbackDeployment deployment) {
        for (StackResource failed : failedResources) {
            LOG.warnv("Stack {0} resource {1} failed: {2}", stack.getStackName(),
                    failed.getLogicalId(), failed.getStatusReason());
        }
        rollbackFailedExecution(stack, region, isCreate,
                rollbackReason(isCreate && stack.getParentId() == null && rollsBackCreate(stack), failedResources),
                previousState,
                attemptedResourceIds, deployment);
    }

    /** As above, for a failure that is not one resource's: the reason is the stack's. */
    private void rollbackFailedExecution(
            Stack stack,
            String region,
            boolean isCreate,
            String reason,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds, RollbackDeployment deployment) {
        stack.setStatusReason(reason);

        if (isCreate && stack.getParentId() != null) {
            // CloudFormation reports a nested stack's failed create as CREATE_FAILED and its rollback
            // as the delete its parent's rollback gives it; the nested stack has no ROLLBACK_* status.
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "CREATE_FAILED", reason);
            stack.setLastUpdatedTime(now());
            stack.setStatus("CREATE_FAILED");
        } else if (isCreate && !rollsBackCreate(stack)) {
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "CREATE_FAILED", reason);
            stack.setLastUpdatedTime(now());
            stack.setStatus("CREATE_FAILED");
            settleFailedCreate(stack);
        } else if (isCreate) {
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "ROLLBACK_IN_PROGRESS", reason);
            stack.setStatus("ROLLBACK_IN_PROGRESS");
            List<String> rollbackFailures = rollbackCreatedResources(stack, region);
            stack.setLastUpdatedTime(now());
            if (rollbackFailures.isEmpty()) {
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "ROLLBACK_COMPLETE", null);
                stack.setStatus("ROLLBACK_COMPLETE");
                LOG.infov("Stack {0} rolled back to a clean slate (ROLLBACK_COMPLETE)", stack.getStackName());
            } else {
                String rollbackReason = "The following resource(s) failed to roll back: ["
                        + String.join(", ", rollbackFailures) + "].";
                stack.setStatusReason(rollbackReason);
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "ROLLBACK_FAILED", rollbackReason);
                stack.setStatus("ROLLBACK_FAILED");
                LOG.errorv("Stack {0} rollback failed: {1}", stack.getStackName(), rollbackReason);
            }
        } else {
            if (previousState.tags() != null && !pausesFailedUpdate(stack, previousState)) {
                stack.replaceTags(previousState.tags());
            }
            rollbackFailedUpdate(
                    stack, region, previousState, attemptedResourceIds,
                    reason, deployment);
            return;
        }
        persistStack(stack);
    }

    private static boolean rollsBackCreate(Stack stack) {
        return stack.getOnFailure() == null || "ROLLBACK".equals(stack.getOnFailure());
    }

    /**
     * Finishes a create left {@code CREATE_FAILED} by its {@code OnFailure}. Nothing rolls it back, so what the
     * create overwrote is not put back. {@code DO_NOTHING} keeps the resources. {@code DELETE} deletes the stack
     * once the execution ends, unless termination protection keeps it.
     */
    private void settleFailedCreate(Stack stack) {
        if (rollsBackCreate(stack)) {
            return;
        }
        commitFailedCreate(stack);
        if ("DELETE".equals(stack.getOnFailure()) && !stack.isEnableTerminationProtection()) {
            deferredDeletes.putIfAbsent(stack.getStackId(), new DeferredDelete(List.of(), RETAINED_ON_DELETE,
                    stack.getClientRequestToken(), true, stack.getRoleArn(), stack.getHandlerPrincipal()));
        }
    }

    /**
     * A nested stack that failed to create rolls nothing back itself. It takes the {@code OnFailure} of the parent
     * that does not roll back either, so its delete is not taken for the rollback of its create.
     */
    private void commitFailedCreate(Stack stack) {
        stack.getResources().values().forEach(CfnRollback::commitCreate);
        stacks.values().stream()
                .filter(child -> stack.getStackId().equals(child.getParentId()))
                .forEach(child -> {
                    child.setOnFailure(stack.getOnFailure());
                    commitFailedCreate(child);
                    persistStack(child);
                });
    }

    /**
     * The stack's reason for rolling back: a summary naming the failed resources, whose own messages
     * stay on their own events. A resource an update adds failed to create, and only a create
     * rollback says the rollback was requested, the default OnFailure counting as the request.
     */
    private static String rollbackReason(boolean isCreate, List<StackResource> failedResources) {
        String operation = "UPDATE_FAILED".equals(failedResources.getFirst().getStatus()) ? "update" : "create";
        String summary = "The following resource(s) failed to " + operation + ": ["
                + failedResources.stream().map(StackResource::getLogicalId).collect(Collectors.joining(", ")) + "].";
        return isCreate ? summary + " Rollback requested by user." : summary;
    }

    /**
     * The stack's reason, or, while that is still the rollback summary, the first failed resource's
     * own message, which is what a stack set instance reports as the cause.
     */
    static String failureCause(Stack stack) {
        String reason = stack.getStatusReason();
        List<StackEvent> events = stack.eventsSnapshot();
        int rollbackStart = events.size() - 1;
        while (rollbackStart >= 0 && !isStackEvent(stack, events.get(rollbackStart), ROLLBACK_STARTS)) {
            if (isStackEvent(stack, events.get(rollbackStart), OPERATION_STARTS)) {
                return reason;
            }
            rollbackStart--;
        }
        if (rollbackStart < 0 || !Objects.equals(reason, events.get(rollbackStart).getResourceStatusReason())) {
            return reason;
        }
        String cause = reason;
        for (int i = rollbackStart - 1; i >= 0; i--) {
            StackEvent event = events.get(i);
            if (isOwnEvent(stack, event)) {
                break;
            }
            if ("CREATE_FAILED".equals(event.getResourceStatus()) || "UPDATE_FAILED".equals(event.getResourceStatus())) {
                cause = event.getResourceStatusReason();
            }
        }
        return cause;
    }

    private static boolean isStackEvent(Stack stack, StackEvent event, Set<String> statuses) {
        return isOwnEvent(stack, event) && statuses.contains(event.getResourceStatus());
    }

    /** The stack's own event: a resource may share the stack's name, but never its stack ID. */
    private static boolean isOwnEvent(Stack stack, StackEvent event) {
        return stack.getStackName().equals(event.getLogicalResourceId())
                && Objects.equals(stack.getStackId(), event.getPhysicalResourceId());
    }

    private List<UpdateCleanupFailure> finishCommittedResourceCleanup(Stack stack, String region,
                                                                      List<StackResource> removed) {
        // Dependents go before what they depend on, as when the stack is deleted: a displaced
        // listener has to go before the displaced target group it still forwards to, or that
        // delete fails ResourceInUse three times and leaves the group behind. The template's
        // order, not the map's: a resource a later update added sits after the resources that
        // depend on it, so reversing the map would delete it first.
        List<StackResource> resources = resourcesInCreationOrder(stack, region);
        Collections.reverse(resources);
        resources.addAll(removed);
        return finishCommittedResourceCleanup(stack, resources, removed::contains);
    }

    /**
     * Walks {@code resources} in the order given, one attempt per resource in each round: a delete that
     * failed is retried only after every other resource has had its attempt, so a displaced target
     * group can go once the listener that forwarded to it is gone. {@code deleting} tells a resource
     * that leaves with its stack or its template from one whose update committed.
     */
    private List<UpdateCleanupFailure> finishCommittedResourceCleanup(Stack stack, List<StackResource> resources,
                                                                      Predicate<StackResource> deleting) {
        Map<StackResource, String> announced = new HashMap<>();
        Map<StackResource, UpdateCleanupFailure> failed = new HashMap<>();
        for (StackResource resource : resources) {
            String cleanupPhysicalId = dispatcher.updateCleanupPhysicalId(resource);
            if (cleanupPhysicalId != null) {
                announced.put(resource, cleanupPhysicalId);
                addEvent(
                        stack,
                        resource.getLogicalId(),
                        cleanupPhysicalId,
                        resource.getResourceType(),
                        "DELETE_IN_PROGRESS",
                        null);
            }
        }
        List<StackResource> pending = new ArrayList<>(resources);
        for (StackResource resource : resources) {
            String cleanupPhysicalId = announced.get(resource);
            // The resource an update replaced, which its delete handler deletes as the stack's operation.
            Optional<String> refused = cleanupPhysicalId == null || deleting.test(resource) ? Optional.empty()
                    : deleteRefusal(stack, resource, cleanupPhysicalId, StackHandlerAuthorizer.REPLACED_MODEL_ATTR,
                            stack.getRegion(), ownerAccount(stack));
            resource.getAttributes().remove(StackHandlerAuthorizer.REPLACED_MODEL_ATTR);
            if (refused.isPresent()) {
                failed.put(resource, new UpdateCleanupFailure(resource.getLogicalId(), cleanupPhysicalId,
                        refused.get()));
                addEvent(stack, resource.getLogicalId(), cleanupPhysicalId, resource.getResourceType(),
                        "DELETE_FAILED", refused.get());
                dispatcher.clearUpdate(resource);
                pending.remove(resource);
            }
        }
        while (!pending.isEmpty()) {
            for (StackResource resource : List.copyOf(pending)) {
                String cleanupPhysicalId = announced.get(resource);
                UpdateCleanupResult result = deleting.test(resource) ? dispatcher.completeDeleteCleanup(resource)
                        : dispatcher.completeUpdate(resource);
                if (!result.applicable()) {
                    pending.remove(resource);
                    continue;
                }
                if (result.complete()) {
                    if (cleanupPhysicalId != null) {
                        addEvent(
                                stack,
                                resource.getLogicalId(),
                                cleanupPhysicalId,
                                resource.getResourceType(),
                                "DELETE_COMPLETE",
                                null);
                    }
                    if (deleting.test(resource)) {
                        dispatcher.clearDeleteCleanup(resource);
                    } else {
                        dispatcher.clearUpdate(resource);
                    }
                    pending.remove(resource);
                    continue;
                }
                if (result.attempts() < 3) {
                    continue;
                }

                String reason = result.failureReason() != null
                        ? result.failureReason()
                        : "Resource deletion failed during update cleanup";
                failed.put(resource, new UpdateCleanupFailure(
                        resource.getLogicalId(), result.previousPhysicalId(), reason));
                addEvent(
                        stack,
                        resource.getLogicalId(),
                        result.previousPhysicalId(),
                        resource.getResourceType(),
                        "DELETE_FAILED",
                        reason);
                if (deleting.test(resource)) {
                    dispatcher.clearDeleteCleanup(resource);
                } else {
                    dispatcher.clearUpdate(resource);
                }
                pending.remove(resource);
            }
        }
        List<UpdateCleanupFailure> failures = new ArrayList<>();
        for (StackResource resource : resources) {
            UpdateCleanupFailure failure = failed.get(resource);
            if (failure != null) {
                failures.add(failure);
            }
        }
        return failures;
    }

    private void finishCommittedStackUpdate(
            Stack stack, List<UpdateCleanupFailure> cleanupFailures) {
        String statusReason = null;
        if (!cleanupFailures.isEmpty()) {
            statusReason = "The following resource(s) could not be deleted during update cleanup: ["
                    + cleanupFailures.stream()
                            .map(failure -> failure.logicalId()
                                    + " (" + failure.physicalId() + ")")
                            .collect(java.util.stream.Collectors.joining(", "))
                    + "].";
        }
        addEvent(stack, stack.getStackName(), stack.getStackId(),
                STACK_TYPE, "UPDATE_COMPLETE", statusReason);
        stack.setStatusReason(statusReason);
        stack.setLastUpdatedTime(now());
        stack.setStatus("UPDATE_COMPLETE");
        persistStack(stack);
        LOG.infov("Stack {0} execution complete: UPDATE_COMPLETE", stack.getStackName());
    }

    private boolean hasReplacementUpdates(Stack stack) {
        return stack.resourcesSnapshot().values().stream()
                .anyMatch(dispatcher::hasReplacementUpdate);
    }

    private boolean hasRemovedOrConditionFalseResources(Stack stack, JsonNode resources, Map<String, Boolean> conditions) {
        if (!resources.isObject()) {
            return false;
        }
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            JsonNode resDef = resources.get(resource.getLogicalId());
            if (resDef == null) {
                return true;
            }
            String condition = JsonNodes.asText(resDef.path("Condition"), null);
            if (condition != null && !conditions.getOrDefault(condition, false)) {
                return true;
            }
        }
        return false;
    }

    private void deleteResourcePhysically(Stack stack, StackResource resource, String region, String accountId)
            throws Exception {
        if (STACK_TYPE.equals(resource.getResourceType())) {
            Stack child = resolveStack(resource.getPhysicalId(), region, accountId);
            if (child == null) {
                return;
            }
            if (child.isEnableTerminationProtection()) {
                throw new AwsException("ValidationError",
                        "Stack [" + child.getStackId()
                                + "] cannot be deleted while TerminationProtection is enabled", 400);
            }
            // A child in CREATE_FAILED is deleted as the rollback of its create, so what
            // RetainExceptOnCreate marks goes with it, as it does when a root rolls back, unless
            // the parent's OnFailure left the create as it was.
            boolean createRollback = "CREATE_FAILED".equals(child.getStatus())
                    && rollsBackCreate(child);
            child.setRetainResources(List.of());
            child.setStatus("DELETE_IN_PROGRESS");
            addEvent(child, child.getStackName(), child.getStackId(),
                    STACK_TYPE, "DELETE_IN_PROGRESS", null);
            deleteStackResources(child, List.of(), region, accountId,
                    createRollback ? RETAINED_ON_CREATE_ROLLBACK : RETAINED_ON_DELETE);
        } else if (!dispatcher.isDeclaredElsewhere(resource, region, stack.resourcesSnapshot().values())) {
            Optional<String> refused = deleteRefusal(stack, resource, resource.getPhysicalId(),
                    StackHandlerAuthorizer.MODEL_ATTR, region, accountId);
            if (refused.isPresent()) {
                throw new IllegalStateException(refused.get());
            }
            dispatcher.delete(resource, region);
        }
    }

    /**
     * Why the stack's current operation may not make the call the delete handler of {@code resource}'s type makes for
     * {@code physicalId}, with the model its attributes hold under {@code modelAttribute}, or empty; see
     * {@link StackHandlerAuthorizer}.
     */
    private Optional<String> deleteRefusal(Stack stack, StackResource resource, String physicalId,
                                           String modelAttribute, String region, String accountId) {
        HandlerPrincipal acting = stack.getHandlerPrincipal();
        if (stackHandlers == null || acting == null || physicalId == null) {
            return Optional.empty();
        }
        return stackHandlers.refusal(resource.getResourceType(), Handler.DELETE, physicalId,
                StackHandlerAuthorizer.model(resource.getAttributes(), modelAttribute), acting, region, accountId);
    }

    /**
     * Why the stack's current operation may not make the call rolling {@code resource}'s update back makes, or empty:
     * a rollback's own calls are made as the stack's operation makes its others, and one refused fails the rollback
     * ("Insufficient permissions" is a cause of {@code UPDATE_ROLLBACK_FAILED} the CloudFormation User Guide gives).
     * Put back where the update kept it, it is the update handler's call on it with the properties it had before
     * ({@code previous}), which the stack makes even for a resource whose update failed and was put back already
     * ({@link StackHandlerAuthorizer#FAILED_UPDATE_ATTR}), then the calls putting back the tags the update changed, from
     * those it gave to those it had, where both are known and the update applied them. Replaced, it is the delete
     * handler's call on the replacement, unless the update took that over rather than created it.
     */
    private Optional<String> rollbackCallRefusal(Stack stack, StackResource resource, StackResource previous,
                                                 RollbackDeployment deployment, String region) {
        HandlerPrincipal acting = stack.getHandlerPrincipal();
        String physicalId = resource.getPhysicalId();
        if (stackHandlers == null || acting == null || physicalId == null
                || !StackHandlerAuthorizer.decides(resource.getResourceType())) {
            return Optional.empty();
        }
        if ("true".equals(resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR))
                && !resource.getAttributes().containsKey(StackHandlerAuthorizer.FAILED_UPDATE_ATTR)) {
            return Optional.empty();
        }
        if (!physicalId.equals(previous.getPhysicalId())) {
            return ReplacementCleanup.keepsReplacementOnRollback(resource) ? Optional.empty()
                    : deleteRefusal(stack, resource, physicalId, StackHandlerAuthorizer.MODEL_ATTR, region,
                    ownerAccount(stack));
        }
        JsonNode prior = priorHandlerState(resource, previous, deployment);
        Optional<String> refused = stackHandlers.refusal(resource.getResourceType(), Handler.UPDATE, physicalId,
                prior, acting, region, ownerAccount(stack));
        if (refused.isPresent() || resource.getAttributes().containsKey(StackHandlerAuthorizer.FAILED_UPDATE_ATTR)
                || deployment == null || deployment.previous().engine() == null
                || deployment.attemptedEngine() == null || deployment.attemptedResources() == null) {
            return refused;
        }
        JsonNode attempted = handlerState(deployment.attemptedEngine().omitNoValue(
                deployment.attemptedResources().path(resource.getLogicalId()).path("Properties")),
                deployment.attemptedEngine());
        return stackHandlers.taggingRefusal(resource.getResourceType(), physicalId, prior, attempted, prior, acting,
                region, ownerAccount(stack));
    }

    /**
     * The properties {@code resource} had before the update, resolved under the deployment they ran in, or, where that
     * is not known, the identifier values it was provisioned with.
     */
    private JsonNode priorHandlerState(StackResource resource, StackResource previous, RollbackDeployment deployment) {
        if (deployment != null && deployment.previous().engine() != null) {
            PreviousDeployment prior = deployment.previous();
            return handlerState(prior.engine().omitNoValue(
                    prior.resources().path(resource.getLogicalId()).path("Properties")), prior.engine());
        }
        return StackHandlerAuthorizer.model(previous.getAttributes(), StackHandlerAuthorizer.MODEL_ATTR);
    }

    /**
     * Gives {@code resource}, which a rollback put back, the identifier values of the resource it names again
     * ({@code previous}), in place of those of a replacement it no longer names.
     */
    private static void restoreHandlerModel(StackResource resource, StackResource previous) {
        Map<String, String> attributes = resource.getAttributes();
        attributes.remove(StackHandlerAuthorizer.FAILED_UPDATE_ATTR);
        attributes.remove(StackHandlerAuthorizer.REPLACED_MODEL_ATTR);
        String model = previous.getAttributes() == null ? null
                : previous.getAttributes().get(StackHandlerAuthorizer.MODEL_ATTR);
        if (model == null) {
            attributes.remove(StackHandlerAuthorizer.MODEL_ATTR);
        } else {
            attributes.put(StackHandlerAuthorizer.MODEL_ATTR, model);
        }
    }

    /**
     * {@code properties}, a resource's in the template, each resolved as its provisioner resolves it; one that does not
     * resolve is left out, and its provisioner reports it.
     */
    private JsonNode handlerState(JsonNode properties, CloudFormationTemplateEngine engine) {
        ObjectNode state = objectMapper.createObjectNode();
        if (properties == null || !properties.isObject()) {
            return state;
        }
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            try {
                JsonNode resolved = engine.resolveKnownNode(property.getValue());
                if (resolved != null && !resolved.isMissingNode()) {
                    state.set(property.getKey(), resolved);
                }
            } catch (RuntimeException e) {
                // The provisioner resolves it again, and fails the resource with the reason.
                LOG.debugv(e, "Property {0} did not resolve, so its handler''s calls are decided without it",
                        property.getKey());
            }
        }
        return state;
    }

    /**
     * Records on {@code provisioned} the identifier values its delete is decided with, and on a replacement those of
     * the resource it replaced, which the update's cleanup deletes.
     */
    private void recordHandlerModel(StackResource provisioned, String type, JsonNode decided, String priorId,
                                    Map<String, String> priorAttrs) {
        if (!"CREATE_COMPLETE".equals(provisioned.getStatus())) {
            return;
        }
        String model = StackHandlerAuthorizer.model(type, decided);
        if (model == null) {
            provisioned.getAttributes().remove(StackHandlerAuthorizer.MODEL_ATTR);
        } else {
            provisioned.getAttributes().put(StackHandlerAuthorizer.MODEL_ATTR, model);
        }
        String replacedModel = priorAttrs.get(StackHandlerAuthorizer.MODEL_ATTR);
        boolean replaced = priorId != null && (!priorId.equals(provisioned.getPhysicalId())
                || dispatcher.hasReplacementUpdate(provisioned));
        if (replaced && replacedModel != null) {
            provisioned.getAttributes().put(StackHandlerAuthorizer.REPLACED_MODEL_ATTR, replacedModel);
        }
    }

    /**
     * The body of ContinueUpdateRollback, on a stack already moved to UPDATE_ROLLBACK_IN_PROGRESS:
     * checks {@code resourcesToSkip}, reports each skipped resource UPDATE_COMPLETE, runs the
     * rollback walker again over the resources still owed a rollback, and finishes as the rollback
     * of the failed update does. A bad skip touches no resource: the stack returns to
     * UPDATE_ROLLBACK_FAILED with the reason, keeping what a later retry needs. A forced rollback
     * skips every UPDATE_FAILED resource of the stack instead, and says so when it completes.
     */
    void resumeUpdateRollback(Stack stack, List<String> resourcesToSkip, boolean forceRollback, String region) {
        try {
            List<String> skips = forceRollback
                    ? stack.resourcesSnapshot().values().stream()
                            .filter(resource -> "UPDATE_FAILED".equals(resource.getStatus()))
                            .map(StackResource::getLogicalId)
                            .toList()
                    : resourcesToSkip;
            String invalidSkip = invalidSkipReason(stack, skips);
            if (invalidSkip != null) {
                // Reason and event before the status, which is the volatile publishing write.
                stack.setStatusReason(invalidSkip);
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "UPDATE_ROLLBACK_FAILED", invalidSkip);
                stack.setStatus("UPDATE_ROLLBACK_FAILED");
                persistStack(stack);
                LOG.warnv("Stack {0} update rollback not continued: {1}", stack.getStackName(), invalidSkip);
                return;
            }
            StackUpdateSnapshot previousState = stack.getUpdateRollbackSnapshot();
            List<String> owedResourceIds = stack.getUpdateRollbackResourceIds();
            boolean hasStoredSnapshot = previousState != null && owedResourceIds != null;
            if (!hasStoredSnapshot) {
                // A stack stored before the snapshot was kept: every UPDATE_FAILED resource is owed a
                // rollback, and the template the stack holds now is the one it keeps.
                previousState = snapshotForUpdate(stack);
                owedResourceIds = new ArrayList<>();
                for (StackResource previous : previousState.resources().values()) {
                    if ("UPDATE_FAILED".equals(previous.getStatus())) {
                        owedResourceIds.add(previous.getLogicalId());
                        previous.setStatus("UPDATE_COMPLETE");
                        previous.setStatusReason(null);
                    }
                }
            }
            Set<String> owed = new LinkedHashSet<>(owedResourceIds);
            for (String logicalId : skips) {
                StackResource resource = stack.getResources().get(logicalId);
                resource.setStatus("UPDATE_COMPLETE");
                resource.setStatusReason(SKIPPED_RESOURCE_REASON);
                resource.getAttributes().remove(CfnRollback.UPDATED_SINCE_PAUSE_ATTR);
                // A resource whose rollback's call was refused, after the stack had put it back, is skipped as it is.
                resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
                resource.getAttributes().remove(StackHandlerAuthorizer.FAILED_UPDATE_ATTR);
                addEvent(stack, logicalId, resource.getPhysicalId(), resource.getResourceType(),
                        "UPDATE_COMPLETE", SKIPPED_RESOURCE_REASON);
                owed.remove(logicalId);
            }
            // Recorded before and after the walker, so an unexpected failure never re-runs a skip or a done rollback.
            stack.setUpdateRollbackSnapshot(hasStoredSnapshot ? previousState : null);
            stack.setUpdateRollbackResourceIds(List.copyOf(owed));
            RollbackDeployment deployment = null;
            Function<StackResource, String> failureReason = CloudFormationService::unsupportedRollbackReason;
            try {
                // Older retries could save a snapshot of the failed deployment itself. Replaying it would reapply that update.
                if (hasStoredSnapshot && previousState.storedByFailedUpdate()) {
                    PreviousDeployment previous = previousDeployment(stack, previousState, region, ownerAccount(stack));
                    if (previous.engine() != null) {
                        deployment = new RollbackDeployment(previous, null, Map.of(), null, true);
                    } else {
                        failureReason = replayFailureReason("Could not rebuild the previous deployment: "
                                + "the previous template or its conditions did not resolve");
                    }
                } else if (hasStoredSnapshot) {
                    LOG.infov("Stack {0} skips replay of previous properties because its snapshot lacks the failed update marker",
                            stack.getStackName());
                    failureReason = replayFailureReason("Previous properties were not replayed: "
                            + "the stored snapshot was not saved by the failed update");
                }
            } catch (Exception e) {
                LOG.errorv(e, "Could not build the previous deployment for stack {0}", stack.getStackName());
                String cause = Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName());
                failureReason = replayFailureReason("Could not rebuild the previous deployment: " + cause);
            }
            List<String> rollbackFailures = rollbackUpdatedResources(
                    stack, previousState.resources(), owed, region, deployment, failureReason);
            stack.setUpdateRollbackResourceIds(List.copyOf(rollbackFailures));
            finishUpdateRollback(stack, region, previousState, rollbackFailures,
                    forceRollback && !skips.isEmpty() ? FORCED_ROLLBACK_COMPLETE_REASON : null, false);
        } catch (Exception e) {
            // Nobody reads this worker's future: a stack left UPDATE_ROLLBACK_IN_PROGRESS here could
            // never be continued. The snapshot and the resources still owed a rollback are kept.
            LOG.errorv("Stack {0} update rollback could not continue: {1}",
                    stack.getStackName(), e.getMessage());
            stack.setStatusReason(e.getMessage());
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "UPDATE_ROLLBACK_FAILED", e.getMessage());
            stack.setStatus("UPDATE_ROLLBACK_FAILED");
            persistStack(stack);
        }
    }

    /**
     * Why AWS would fail the rollback over {@code resourcesToSkip}, or {@code null} when every
     * skip is an UPDATE_FAILED resource of this stack. AWS names a nested stack's resource
     * {@code NestedStackName.ResourceLogicalID}; Floci does not support skipping one.
     */
    private static String invalidSkipReason(Stack stack, List<String> resourcesToSkip) {
        List<String> notInStack = new ArrayList<>();
        boolean notUpdateFailed = false;
        for (String logicalId : resourcesToSkip) {
            int dot = logicalId.indexOf('.');
            if (dot >= 0) {
                String nestedStackId = logicalId.substring(0, dot);
                StackResource nested = stack.getResources().get(nestedStackId);
                if (nested == null || !STACK_TYPE.equals(nested.getResourceType())) {
                    return SKIP_NESTED_STACK_MISSING.formatted(nestedStackId);
                }
                return SKIP_NESTED_UNSUPPORTED.formatted(logicalId);
            }
            StackResource resource = stack.getResources().get(logicalId);
            if (resource == null) {
                notInStack.add(logicalId);
            } else if (!"UPDATE_FAILED".equals(resource.getStatus())) {
                notUpdateFailed = true;
            }
        }
        if (!notInStack.isEmpty()) {
            return SKIP_NOT_IN_STACK.formatted(String.join(", ", notInStack), stack.getStackName());
        }
        return notUpdateFailed ? SKIP_NOT_UPDATE_FAILED : null;
    }

    private void rollbackFailedUpdate(
            Stack stack,
            String region,
            StackUpdateSnapshot previousState,
            Set<String> attemptedResourceIds,
            String failureReason, RollbackDeployment deployment) {
        boolean resumed = stack.getUpdateRollbackSnapshot() != null;
        boolean pauses = pausesFailedUpdate(stack, previousState);
        if (resumed || pauses) {
            keepForRollback(stack, previousState, attemptedResourceIds);
        }
        stack.setStatusReason(failureReason);
        if (pauses) {
            addEvent(stack, stack.getStackName(), stack.getStackId(), STACK_TYPE, "UPDATE_FAILED", failureReason);
            stack.setLastUpdatedTime(now());
            stack.setStatus("UPDATE_FAILED");
            persistStack(stack);
            return;
        }
        addEvent(stack, stack.getStackName(), stack.getStackId(),
                STACK_TYPE, "UPDATE_ROLLBACK_IN_PROGRESS", failureReason);
        stack.setStatus("UPDATE_ROLLBACK_IN_PROGRESS");
        if (resumed) {
            // Back to the state from before the first of the failed updates, not to the paused one between them.
            resumeUpdateRollback(stack, List.of(), false, region);
            return;
        }

        List<String> rollbackFailures = rollbackUpdatedResources(
                stack, previousState.resources(), attemptedResourceIds, region, deployment,
                CloudFormationService::unsupportedRollbackReason);
        finishUpdateRollback(stack, region, previousState, rollbackFailures, null, true);
    }

    /**
     * With rollback disabled, undoes a failed update whose attempt its provisioner keeps for the rollback. The
     * resource is then at what {@code previous} says, which has the snapshot that an earlier paused update left.
     *
     * @return false when it is not undone; the attempt then stays, for the rollback to undo it
     */
    private boolean undoKeptAttempt(Stack stack, StackResource previous, StackResource attempted) {
        if (!stack.isRollbackDisabled()
                || attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
            return false;
        }
        try {
            return (attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR)
                    || dispatcher.rollbackUpdate(attempted))
                    && Objects.equals(previous.getPhysicalId(), attempted.getPhysicalId());
        } catch (RuntimeException e) {
            LOG.errorv("Could not undo the failed update of resource {0}: {1}", attempted.getLogicalId(),
                    e.getMessage());
            return false;
        }
    }

    /**
     * Whether a failed update stops in {@code UPDATE_FAILED} instead of rolling back: the request disabled rollback,
     * and the update replaced no resource, as "Disabling rollback isn't supported for immutable update operations"
     * (CloudFormation User Guide, stack failure options).
     */
    private boolean pausesFailedUpdate(Stack stack, StackUpdateSnapshot previousState) {
        return stack.isRollbackDisabled() && !hasReplacementUpdates(stack)
                && stack.resourcesSnapshot().values().stream().noneMatch(resource -> {
                    StackResource previous = previousState.resources().get(resource.getLogicalId());
                    return previous != null && previous.getPhysicalId() != null
                            && !previous.getPhysicalId().equals(resource.getPhysicalId());
                });
    }

    /**
     * Keeps on the stack what a later rollback needs, adding to what an earlier paused update kept: the state from
     * before the first of them, and every resource one of them attempted, in the order they were first attempted.
     */
    private static void keepForRollback(Stack stack, StackUpdateSnapshot previousState,
                                        Set<String> attemptedResourceIds) {
        Set<String> owed = new LinkedHashSet<>();
        if (stack.getUpdateRollbackSnapshot() == null) {
            stack.setUpdateRollbackSnapshot(previousState.storedByTheFailedUpdate());
        } else if (stack.getUpdateRollbackResourceIds() != null) {
            owed.addAll(stack.getUpdateRollbackResourceIds());
        }
        owed.addAll(attemptedResourceIds);
        stack.setUpdateRollbackResourceIds(List.copyOf(owed));
    }

    /**
     * The resources that the update paused in {@code UPDATE_FAILED} left as the last stable deployment had them:
     * those it did not get to, and those of that deployment it has no active definition for. An update that changes
     * one or brings one back compares it with the stable template and not with the failed one.
     *
     * @param stableState that deployment, or null when no update is paused
     */
    private Set<String> pendingResourceIds(Stack stack, StackUpdateSnapshot stableState, String region,
                                           String accountId) {
        if (stableState == null) {
            return Set.of();
        }
        // Read once: an update that ends beside a preview clears it.
        List<String> notReached = stack.getPendingUpdateResourceIds();
        Set<String> pending = notReached == null ? new LinkedHashSet<>() : new LinkedHashSet<>(notReached);
        JsonNode template = parsePreviousTemplate(stack, stack.getTemplateBody());
        Map<String, Boolean> conditions = template.isMissingNode() ? null
                : previousConditions(stack, template, deployedParameters(stack), region, accountId);
        if (conditions != null) {
            stableState.resources().keySet().stream()
                    .filter(id -> !isActive(template.path("Resources").path(id), conditions))
                    .forEach(pending::add);
        }
        return pending;
    }

    private static boolean isActive(JsonNode definition, Map<String, Boolean> conditions) {
        String condition = JsonNodes.asText(definition.path("Condition"), null);
        return definition.isObject() && (condition == null || conditions.getOrDefault(condition, false));
    }

    /**
     * Whether an update left {@code resource}, which an update paused before it had changed, as the stable deployment
     * had it: the same entity, with properties that resolve to the same values. A nested stack is never taken for
     * one, as its template can change behind the same URL.
     */
    private static boolean returnsToStable(StackResource resource, StackUpdateSnapshot stableState,
                                           PreviousDeployment stable, JsonNode definition,
                                           CloudFormationTemplateEngine engine) {
        String logicalId = resource.getLogicalId();
        if (!resource.getAttributes().containsKey(CfnRollback.UPDATED_SINCE_PAUSE_ATTR) || stable.engine() == null
                || STACK_TYPE.equals(resource.getResourceType())
                || !Objects.equals(resource.getPhysicalId(), stableState.resources().get(logicalId).getPhysicalId())) {
            return false;
        }
        try {
            return stable.engine().resolveNodeOmittingNoValue(stable.resources().path(logicalId).path("Properties"))
                    .equals(engine.resolveNodeOmittingNoValue(definition.path("Properties")));
        } catch (RuntimeException e) {
            LOG.warnv("Properties of {0} could not be compared with the last stable ones: {1}", logicalId,
                    e.getMessage());
            return false;
        }
    }

    /**
     * Readies {@code resource}, which an update paused in {@code UPDATE_FAILED} may have attempted, to be updated
     * again. One that update left at its stable state starts over. One it changed gets a snapshot of the state
     * between both updates, which is marked so a rollback does not take it for the stable one.
     *
     * @return whether the resource holds what a paused update gave it and not its stable state
     */
    private boolean prepareResumedUpdate(Stack stack, StackUpdateSnapshot stableState, StackResource resource) {
        boolean changed = changedWhilePaused(stack, stableState, resource);
        resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
        resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
        if (changed && !dispatcher.rollsBackByPreviousProperties(resource)) {
            resource.getAttributes().put(CfnRollback.UPDATED_SINCE_PAUSE_ATTR, "true");
        }
        return changed;
    }

    /** Whether {@code resource} holds what a paused update gave it and not its stable state. */
    private static boolean changedWhilePaused(Stack stack, StackUpdateSnapshot stableState, StackResource resource) {
        List<String> attempted = stack.getUpdateRollbackResourceIds();
        return !resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR)
                && attempted != null && attempted.contains(resource.getLogicalId())
                && stableState.resources().containsKey(resource.getLogicalId());
    }

    /**
     * Ends an update rollback, the first one and every ContinueUpdateRollback retry alike: restores
     * the parameters, outputs and exports, and the template once every resource rolled back, then
     * settles the stack in UPDATE_ROLLBACK_COMPLETE, with {@code completionReason} as its reason, or
     * UPDATE_ROLLBACK_FAILED. The first rollback reports UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS on
     * the way, as CloudFormation was read to; a retry was not read. A rollback that fails keeps the snapshot and the resources still owed
     * a rollback on the stack for a retry.
     */
    private void finishUpdateRollback(
            Stack stack,
            String region,
            StackUpdateSnapshot previousState,
            List<String> rollbackFailures,
            String completionReason,
            boolean reportsCleanup) {
        List<String> owedResourceIds = List.copyOf(rollbackFailures);
        // Parameters are independent of resource-rollback outcome - always restore them to the last
        // successfully deployed values, even when resource rollback itself fails and the stack lands
        // in UPDATE_ROLLBACK_FAILED, so DescribeStacks and later change-set previews don't keep
        // serving the failed update's attempted values.
        stack.replaceParameters(previousState.parameters());
        stack.replaceResolvedParameters(previousState.resolvedParameters());
        // Older persisted snapshots have no tag state to restore. An explicit empty map still clears tags.
        if (previousState.tags() != null) {
            stack.replaceTags(previousState.tags());
        }
        if (rollbackFailures.isEmpty()) {
            stack.setTemplateBody(previousState.templateBody());
            // GetTemplate reads originalTemplateBody for TemplateStage=Original and templateBody
            // for TemplateStage=Processed: without restoring originalTemplateBody here too, a
            // rolled-back update would keep serving the failed attempt's submitted body under
            // Original even though every other piece of state (resources, parameters, outputs)
            // was restored.
            stack.setOriginalTemplateBody(previousState.originalTemplateBody());
        }
        try {
            restoreOutputAndExportState(stack, region, previousState);
        } catch (Exception e) {
            rollbackFailures.add("Outputs");
            LOG.errorv("Could not restore outputs and exports for stack {0}: {1}",
                    stack.getStackName(), e.getMessage());
        }
        stack.setLastUpdatedTime(now());
        if (rollbackFailures.isEmpty()) {
            restoreRecordedAttributes(stack, previousState, region);
            stack.setUpdateRollbackSnapshot(null);
            stack.setUpdateRollbackResourceIds(null);
            stack.setPendingUpdateResourceIds(null);
            if (reportsCleanup) {
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS", null);
                stack.setStatus("UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS");
            }
            // Reason and event before the status, which is the volatile publishing write.
            stack.setStatusReason(completionReason);
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "UPDATE_ROLLBACK_COMPLETE", completionReason);
            stack.setStatus("UPDATE_ROLLBACK_COMPLETE");
            LOG.infov("Stack {0} update rolled back (UPDATE_ROLLBACK_COMPLETE)",
                    stack.getStackName());
        } else {
            String reason = "The following resource(s) failed to roll back: ["
                    + String.join(", ", rollbackFailures) + "].";
            if (reportsCleanup) {
                stack.setUpdateRollbackSnapshot(previousState.storedByTheFailedUpdate());
            }
            stack.setUpdateRollbackResourceIds(owedResourceIds);
            stack.setStatusReason(reason);
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "UPDATE_ROLLBACK_FAILED", reason);
            stack.setStatus("UPDATE_ROLLBACK_FAILED");
            LOG.errorv("Stack {0} update rollback failed: {1}", stack.getStackName(), reason);
        }
        persistStack(stack);
    }

    record RollbackDeployment(PreviousDeployment previous, JsonNode attemptedResources, Map<String, JsonNode[]> comparedProperties,
                              CloudFormationTemplateEngine attemptedEngine, boolean retry) {}

    /**
     * Replay resolves the previous properties again, so anything read live at that point could target another
     * resource or restore a newer value than the one the update replaced: {@code Fn::GetStackOutput} and
     * {@code Fn::ImportValue} in the raw properties or in the Mappings entries a {@code Fn::FindInMap} of the
     * properties reads. A non-literal map name checks all of Mappings, a non-literal later key the level
     * reached so far, and a {@code Fn::FindInMap} inside the arguments or in the entry reached checks all of Mappings.
     * Also a dynamic reference anywhere in the properties once intrinsics are resolved (a parameter, mapping or
     * {@code Fn::Sub} can carry one). Such a resource, or one whose properties no longer resolve, is not replayed.
     * AWS forbids intrinsic functions in Mappings (CloudFormation User Guide, Mappings syntax). Floci resolves
     * them, so replaying a {@code Fn::FindInMap} against a mapping with an external lookup could read a new value.
     */
    private boolean canRestorePreviousProperties(StackResource previous, StackResource resource, RollbackDeployment deployment) {
        if (deployment == null) {
            return false;
        }
        JsonNode previousProperties = deployment.previous().resources().path(resource.getLogicalId()).path("Properties");
        boolean retryingFailedResource = deployment.retry() && "UPDATE_FAILED".equals(resource.getStatus());
        if (!("UPDATE_COMPLETE".equals(resource.getStatus()) || retryingFailedResource)
                || !resource.getResourceType().equals(previous.getResourceType()) || !dispatcher.rollsBackByPreviousProperties(previous)
                || !ProvisionContext.isUpdate(previous.getPhysicalId()) || !previous.getPhysicalId().equals(resource.getPhysicalId())
                || containsExternalLookup(previousProperties)
                || findInMapReadsExternalLookup(previousProperties, deployment.previous().mappings())) {
            return false;
        }
        try {
            JsonNode resolved = deployment.previous().engine().resolveNodeWithoutDynamicReferences(previousProperties);
            return !CfnDynamicReferences.holdsDynamicReference(resolved.toString());
        } catch (RuntimeException e) {
            LOG.warnv("Could not resolve the previous properties of {0} for rollback: {1}",
                    resource.getLogicalId(), e.getMessage());
            return false;
        }
    }

    private static boolean findInMapReadsExternalLookup(JsonNode properties, JsonNode mappings) {
        for (JsonNode args : properties.findValues("Fn::FindInMap")) {
            JsonNode scope = mappings;
            for (int i = 0; i < 3; i++) {
                JsonNode key = args.isArray() ? args.path(i) : null;
                if (key != null && key.isTextual() && !scope.path(key.asText()).isMissingNode()) {
                    scope = scope.path(key.asText());
                } else if (key != null && key.isTextual()) {
                    scope = null;
                    break;
                } else {
                    break;
                }
            }
            boolean chained = !args.findValues("Fn::FindInMap").isEmpty()
                    || (scope != null && !scope.findValues("Fn::FindInMap").isEmpty());
            if (chained ? containsExternalLookup(mappings) : scope != null && containsExternalLookup(scope)) {
                return true;
            }
        }
        return false;
    }

    private Function<StackResource, String> replayFailureReason(String message) {
        return resource -> dispatcher.rollsBackByPreviousProperties(resource) ? message : unsupportedRollbackReason(resource);
    }

    private static boolean containsExternalLookup(JsonNode node) {
        return CloudFormationTemplateEngine.containsGetStackOutput(node) || !node.findValues("Fn::ImportValue").isEmpty();
    }

    private boolean restoreByPreviousProperties(Stack stack, StackResource resource, StackResource previous,
                                                RollbackDeployment deployment, String region) {
        if (!canRestorePreviousProperties(previous, resource, deployment)) {
            return false;
        }
        String id = resource.getLogicalId();
        String type = resource.getResourceType();
        PreviousDeployment prior = deployment.previous();
        JsonNode props = prior.engine().omitNoValue(prior.resources().path(id).path("Properties"));
        JsonNode attempted = deployment.retry() ? null
                : deployment.attemptedEngine().omitNoValue(deployment.attemptedResources().path(id).path("Properties"));
        JsonNode[] compared = deployment.comparedProperties().get(id);
        PropertyChanges changes = PropertyChanges.between(type, true, attempted, props,
                compared == null ? null : compared[1], compared == null ? null : compared[0], false);
        StackResource result = dispatcher.provisionPreviousProperties(previous, props.isMissingNode() ? null : props,
                prior.engine(), region, ownerAccount(stack), stack.getStackName(),
                event -> addEvent(stack, id, event.getPhysicalResourceId(), type,
                        event.getResourceStatus(), event.getResourceStatusReason()),
                attempted, changes, stack.getDelegatedRoleBoundaryArn(), deployment.attemptedEngine(),
                stack.getCallerPrincipalArn());
        if ("CREATE_FAILED".equals(result.getStatus())) {
            throw new IllegalStateException(result.getStatusReason());
        }
        String priorId = previous.getPhysicalId();
        if (priorId != null && !priorId.equals(result.getPhysicalId())) {
            // The original is gone, and the provisioner created a new object under a new id that the
            // stack does not know. AWS fails the rollback here, so the new object goes again.
            IllegalStateException failure = new IllegalStateException("Could not roll back to " + priorId
                    + ": it no longer exists, and the replay created " + result.getPhysicalId() + " instead");
            try {
                dispatcher.delete(result, region);
            } catch (RuntimeException e) {
                failure.addSuppressed(e);
                ReplacementCleanup.recordOrphan(resource, result.getPhysicalId(), type, region);
            }
            throw failure;
        }
        resource.setAttributes(result.getAttributes());
        return true;
    }

    private static String unsupportedRollbackReason(StackResource resource) {
        return "Rollback is not implemented for " + resource.getResourceType();
    }

    private List<String> rollbackUpdatedResources(
            Stack stack,
            Map<String, StackResource> previousResources,
            Set<String> attemptedResourceIds,
            String region, RollbackDeployment deployment, Function<StackResource, String> failureReason) {
        // The reverse of the order the update provisioned them in, which is also how the owed ids are
        // stored for a retry. Not the template's order: both branches of an Fn::If count there, so it
        // can differ. A resource the update added was provisioned before its dependents, so a load
        // balancer is moved back before the subnet the update moved it onto is deleted.
        List<String> walkOrder = new ArrayList<>(attemptedResourceIds);
        Collections.reverse(walkOrder);
        List<String> failures = new ArrayList<>();
        List<String> removedResources = new ArrayList<>();
        for (String attemptedId : walkOrder) {
            StackResource resource = stack.getResources().get(attemptedId);
            if (resource == null) {
                continue;
            }
            try {
                StackResource previous = previousResources.get(resource.getLogicalId());
                boolean restoredByPreviousProperties = false;
                Optional<String> refusedRollback;
                if (previous == null) {
                    boolean rollbackOwned = "true".equals(resource.getAttributes().get(
                            CfnRollback.ROLLBACK_OWNED_ATTR));
                    if (resource.getPhysicalId() != null || rollbackOwned) {
                        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                                resource.getResourceType(), "DELETE_IN_PROGRESS",
                                "Resource creation cancelled during update rollback");
                        deleteResourcePhysically(stack, resource, region, ownerAccount(stack));
                    }
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "DELETE_COMPLETE",
                            "Resource creation cancelled during update rollback");
                    removedResources.add(resource.getLogicalId());
                } else if (resource.getAttributes().containsKey(CfnRollback.UPDATED_SINCE_PAUSE_ATTR)) {
                    failures.add(resource.getLogicalId());
                    resource.setStatus("UPDATE_FAILED");
                    resource.setStatusReason(UPDATED_SINCE_PAUSE_REASON);
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "UPDATE_FAILED", UPDATED_SINCE_PAUSE_REASON);
                } else if (resource.getAttributes().containsKey(
                        CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
                    String reason = resource.getAttributes().remove(
                            CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
                    failures.add(resource.getLogicalId());
                    resource.setStatus("UPDATE_FAILED");
                    resource.setStatusReason(reason);
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "UPDATE_FAILED", reason);
                } else if ((refusedRollback = rollbackCallRefusal(stack, resource, previous, deployment, region))
                        .isPresent()) {
                    failures.add(resource.getLogicalId());
                    resource.setStatus("UPDATE_FAILED");
                    resource.setStatusReason(refusedRollback.get());
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "UPDATE_FAILED", refusedRollback.get());
                } else if (rollbackNestedStackTags(resource, region, ownerAccount(stack))
                        || "true".equals(resource.getAttributes().remove(
                        CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR))
                        || dispatcher.rollbackUpdate(resource,
                                event -> addEvent(stack, resource.getLogicalId(), event.getPhysicalResourceId(),
                                        resource.getResourceType(), event.getResourceStatus(), event.getResourceStatusReason()))
                        || (restoredByPreviousProperties = restoreByPreviousProperties(stack, resource, previous, deployment, region))) {
                    boolean recoveredPendingUpdate = dispatcher.requiresUpdateRecovery(previous);
                    resource.setStatus(recoveredPendingUpdate || restoredByPreviousProperties ? "UPDATE_COMPLETE" : previous.getStatus());
                    resource.setStatusReason(recoveredPendingUpdate ? null : previous.getStatusReason());
                    resource.setDeletionPolicy(previous.getDeletionPolicy());
                    resource.setUpdateReplacePolicy(previous.getUpdateReplacePolicy());
                    restoreTemplateUses(resource, previous);
                    restoreHandlerModel(resource, previous);
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "UPDATE_COMPLETE",
                            "Resource update rolled back");
                } else if (resource.getStatus() != null
                        && resource.getStatus().startsWith("UPDATE_")) {
                    String reason = failureReason.apply(resource);
                    failures.add(resource.getLogicalId());
                    resource.setStatus("UPDATE_FAILED");
                    resource.setStatusReason(reason);
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "UPDATE_FAILED", reason);
                }
            } catch (Exception e) {
                failures.add(resource.getLogicalId());
                resource.setStatus("UPDATE_FAILED");
                resource.setStatusReason(e.getMessage());
                addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                        resource.getResourceType(), "UPDATE_FAILED", e.getMessage());
                LOG.errorv("Could not roll back resource {0}: {1}",
                        resource.getLogicalId(), e.getMessage());
            }
        }
        removedResources.forEach(stack.getResources()::remove);
        // Back to update order, as the ids are stored on the stack.
        Collections.reverse(failures);
        return failures;
    }

    /**
     * Restores the tags a nested stack carried before an in-flight update re-provisioned it, along
     * with the inherited tags its descendants took from each changed level. The resource's saved
     * record holds the child's deployment from before that call, so a template the update replaced
     * in S3 cannot carry the restore unseen: a child whose template body or given parameters now
     * differ from it is owed a deployment rollback this build does not implement, and reports false
     * so the walker's own arms settle the stack in UPDATE_ROLLBACK_FAILED rather than claiming the
     * prior deployment is live. A resource carrying no record was not touched by this update, and
     * one whose child is gone cannot be compared; both fall through the same way.
     */
    private boolean rollbackNestedStackTags(StackResource resource, String region, String accountId) {
        JsonNode saved = CfnRollback.updateSnapshot(
                resource, CfnRollback.NESTED_STACK_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return false;
        }
        Stack childStack = resource.getPhysicalId() == null ? null
                : resolveStack(resource.getPhysicalId(), region, accountId);
        if (childStack == null) {
            return false;
        }
        Map<String, String> priorTags;
        try {
            if (!savedChildDeploymentMatches(childStack, saved)) {
                return false;
            }
            priorTags = objectMapper.convertValue(
                    saved.path("tags"), new TypeReference<Map<String, String>>() {});
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the saved nested stack deployment for {0}: {1}",
                    resource.getLogicalId(), e.getMessage());
            return false;
        }
        if (priorTags == null || !restoreSavedDescendantTags(saved, region, accountId)) {
            return false;
        }
        childStack.replaceTags(priorTags);
        persistStack(childStack);
        resource.getAttributes().remove(CfnRollback.NESTED_STACK_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Whether the child still runs the deployment the record saved: its template body and the
     * parameter values it was given match, so only its tags moved and restoring them is the whole
     * rollback owed. A saved field that will not read as the map or string this comparison needs
     * throws, which the caller settles as an unrestorable record.
     */
    private boolean savedChildDeploymentMatches(Stack childStack, JsonNode saved) {
        if (!JsonNodes.asText(saved.path("templateBody"), "").equals(childStack.getTemplateBody())) {
            return false;
        }
        Map<String, String> savedParameters = objectMapper.convertValue(
                saved.path("parameters"), new TypeReference<Map<String, String>>() {});
        return savedParameters.equals(childStack.parametersSnapshot());
    }

    /** Restores captured tags without inferring whether an equal value was explicit or inherited. */
    private boolean restoreSavedDescendantTags(JsonNode saved, String region, String accountId) {
        Map<String, Map<String, String>> priorTags;
        Map<String, String> priorDeployments;
        try {
            priorTags = objectMapper.convertValue(saved.path("descendantTags"), new TypeReference<>() {});
            priorDeployments = objectMapper.convertValue(saved.path("descendantDeployments"), new TypeReference<>() {});
        } catch (RuntimeException e) {
            LOG.warnv("Could not read saved descendant tags: {0}", e.getMessage());
            return false;
        }
        if (priorTags == null || priorDeployments == null || priorTags.values().stream().anyMatch(Objects::isNull)) {
            return false;
        }
        Map<Stack, Map<String, String>> restores = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> entry : priorTags.entrySet()) {
            Stack descendant = resolveStack(entry.getKey(), region, accountId);
            if (descendant == null || "DELETE_COMPLETE".equals(descendant.getStatus())
                    || !nestedDeploymentFingerprint(descendant).equals(priorDeployments.get(entry.getKey()))) {
                return false;
            }
            restores.put(descendant, entry.getValue());
        }
        restores.forEach((descendant, tags) -> {
            descendant.replaceTags(tags);
            persistStack(descendant);
        });
        return true;
    }

    private void restoreOutputAndExportState(
            Stack stack, String region, StackUpdateSnapshot previousState) {
        RuntimeException storageFailure = null;
        String accountId = ownerAccount(stack);
        Set<String> attemptedExports = stack.exportsSnapshot().keySet();
        stack.replaceOutputs(previousState.outputs());
        stack.replaceExports(previousState.exports());
        stack.replaceOutputExportNames(previousState.outputExportNames());

        for (Map.Entry<String, String> entry : previousState.exports().entrySet()) {
            String logicalKey = exportKey(region, entry.getKey());
            String key = accountExportKey(accountId, logicalKey);
            exports.put(key, entry.getValue());
            try {
                exportBackend.putForAccount(accountId, logicalKey, entry.getValue());
            } catch (RuntimeException e) {
                storageFailure = appendFailure(storageFailure, e);
            }
        }
        for (String exportName : obsoleteExportNames(attemptedExports, previousState.exports().keySet())) {
            try {
                removeExport(accountId, region, exportName);
            } catch (RuntimeException e) {
                storageFailure = appendFailure(storageFailure, e);
            }
        }
        if (storageFailure != null) {
            throw storageFailure;
        }
    }

    private static RuntimeException appendFailure(
            RuntimeException existing, RuntimeException additional) {
        if (existing == null) {
            return additional;
        }
        existing.addSuppressed(additional);
        return existing;
    }

    private record PreviousDeployment(JsonNode resources, CloudFormationTemplateEngine engine, JsonNode mappings) {}

    private PreviousDeployment previousDeployment(Stack stack, StackUpdateSnapshot previousState,
                                                  String region, String accountId) {
        // The previous deployment: its template, parameters (as the change-set preview takes
        // them: raw ones for a stack persisted before resolvedParameters existed) and conditions.
        JsonNode template = parsePreviousTemplate(stack, previousState.templateBody());
        Map<String, String> params = previousState.deployedParameters();
        Map<String, Boolean> conditions = template.isMissingNode() ? null
                : previousConditions(stack, template, params, region, accountId);
        if (conditions == null) {
            return new PreviousDeployment(objectMapper.missingNode(), null, objectMapper.missingNode());
        }
        Map<String, String> physicalIds = new LinkedHashMap<>();
        Map<String, Map<String, String>> attributes = new LinkedHashMap<>();
        collectResourceReferences(previousState.resources(), physicalIds, attributes);
        attributes.replaceAll((logicalId, resourceAttributes) -> new HashMap<>(resourceAttributes));
        CloudFormationTemplateEngine engine = deploymentEngine(stack, region, accountId, params, physicalIds, attributes,
                conditions, templateMappings(template), parameterTypes(template), template.path("Resources"))
                .readingDeployedTemplate();
        return new PreviousDeployment(previousResources(template, conditions), engine,
                template.path("Mappings"));
    }

    /**
     * Records on each of the stack's resources the attributes that another resource can have changed since it was
     * provisioned, and returns the names of those that moved, by logical id. The resource gets a new map, as a create
     * still running can be reading the old one.
     */
    private Map<String, Set<String>> recordCurrentAttributes(Stack stack, String region) {
        Map<String, Set<String>> moved = new LinkedHashMap<>();
        stack.resourcesSnapshot().forEach((logicalId, resource) -> {
            if (resource.getPhysicalId() == null) {
                return;
            }
            Map<String, String> current = new HashMap<>(dispatcher.currentAttributes(resource, region));
            current.entrySet().removeAll(resource.getAttributes().entrySet());
            if (!current.isEmpty()) {
                Map<String, String> attributes = new HashMap<>(resource.getAttributes());
                attributes.putAll(current);
                resource.setAttributes(attributes);
                moved.put(logicalId, current.keySet());
            }
        });
        return moved;
    }

    /**
     * Puts the attributes that {@link #recordCurrentAttributes} records back to what {@code previousState} has, which
     * is what the rolled back readers hold: one that moved before the update still has to reach them.
     */
    private void restoreRecordedAttributes(Stack stack, StackUpdateSnapshot previousState, String region) {
        previousState.resources().forEach((logicalId, previous) -> {
            StackResource resource = stack.getResources().get(logicalId);
            if (resource == null || resource.getPhysicalId() == null
                    || !resource.getPhysicalId().equals(previous.getPhysicalId())) {
                return;
            }
            Map<String, String> attributes = new HashMap<>(resource.getAttributes());
            dispatcher.currentAttributes(resource, region).keySet()
                    .forEach(name -> attributes.computeIfPresent(name, (key, value) -> previous.getAttributes().get(key)));
            resource.setAttributes(attributes);
        });
    }

    /**
     * The next resource an update provisions: the first changed one after {@code lastId} in the sorted order. When
     * none is left, the first one before it, which a later resource made change after its turn had passed.
     */
    private static String nextChanged(List<String> sortedIds, String lastId, Set<String> pending, Set<String> changed) {
        int last = sortedIds.indexOf(lastId);
        String earlier = null;
        for (int i = 0; i < sortedIds.size(); i++) {
            String id = sortedIds.get(i);
            if (pending.contains(id) && changed.contains(id)) {
                if (i > last) {
                    return id;
                }
                earlier = earlier == null ? id : earlier;
            }
        }
        return earlier;
    }

    private static void collectResourceReferences(Map<String, StackResource> resources, Map<String, String> physicalIds,
                                                  Map<String, Map<String, String>> attributes) {
        for (StackResource resource : resources.values()) {
            if (resource.getPhysicalId() != null) {
                physicalIds.put(resource.getLogicalId(), resource.getPhysicalId());
                attributes.put(resource.getLogicalId(), resource.getAttributes());
            }
        }
    }

    /**
     * The resources of the processed template an update replaces, so a provisioner can tell a
     * property the update removes from one the stack never declared. All of them, since an update
     * can provision a resource whose own definition did not change. Evaluated under the previous
     * deployment's conditions: a top-level property whose {@code Fn::If} chose {@code AWS::NoValue}
     * was never applied and is left out. Missing when there is no previous template, and when it no
     * longer parses: the update then proceeds as if nothing had been declared.
     */
    private JsonNode previousResources(JsonNode previousTemplate, Map<String, Boolean> conditions) {
        if (previousTemplate.isMissingNode()) {
            return previousTemplate;
        }
        ObjectNode resources = objectMapper.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : previousTemplate.path("Resources").properties()) {
            JsonNode definition = entry.getValue();
            ObjectNode applied = resources.putObject(entry.getKey());
            applied.set("Type", definition.path("Type"));
            if (definition.path("Properties").isObject()) {
                applied.set("Properties", appliedProperties(definition.path("Properties"), conditions));
            }
        }
        return resources;
    }

    /** The previous template, or a missing node when the stack has none or it no longer parses. */
    private JsonNode parsePreviousTemplate(Stack stack, String body) {
        if (body == null) {
            return objectMapper.missingNode();
        }
        try {
            return parseTemplate(body);
        } catch (Exception e) {
            LOG.warnv("Previous template of stack {0} could not be evaluated ({1}); its updated resources see no prior properties",
                    stack.getStackName(), e.getMessage());
            return objectMapper.missingNode();
        }
    }

    /** The previous template's conditions under its own parameters; null when they do not evaluate. */
    private Map<String, Boolean> previousConditions(Stack stack, JsonNode previousTemplate,
                                                    Map<String, String> previousParams, String region,
                                                    String accountId) {
        try {
            return resolveConditions(previousTemplate, previousParams, stack, region, accountId);
        } catch (Exception e) {
            LOG.warnv("Conditions of the previous template of stack {0} could not be resolved ({1}); its updated "
                    + "resources see no prior properties", stack.getStackName(), e.getMessage());
            return null;
        }
    }

    static Map<String, JsonNode> templateMappings(JsonNode template) {
        Map<String, JsonNode> mappings = new HashMap<>();
        if (template != null) {
            template.path("Mappings").properties().iterator().forEachRemaining(e -> mappings.put(e.getKey(), e.getValue()));
        }
        return mappings;
    }

    private Function<String, String> exportResolver(String accountId, String region) {
        return name -> exports.get(accountExportKey(accountId, exportKey(region, name)));
    }

    /** An engine for one deployment's template: its parameters, conditions, mappings and resource types. */
    private CloudFormationTemplateEngine deploymentEngine(Stack stack, String region, String accountId,
                                                          Map<String, String> params, Map<String, String> ids,
                                                          Map<String, Map<String, String>> attributes,
                                                          Map<String, Boolean> conditions,
                                                          Map<String, JsonNode> mappings,
                                                          Map<String, String> parameterTypes, JsonNode resources) {
        return new CloudFormationTemplateEngine(
                accountId, region, stack.getStackName(),
                stack.getStackId(), params, ids, attributes, conditions, mappings, objectMapper,
                exportResolver(accountId, region),
                value -> dynamicReferences.resolveDynamicReferences(value, region, false),
                (name, output, outputRegion, roleArn) ->
                        resolveStackOutput(accountId, name, output, outputRegion, roleArn),
                parameterTypes,
                (id, attribute, value) -> dispatcher.attributeValue(
                        JsonNodes.asText(resources.path(id).path("Type")), attribute, value),
                id -> JsonNodes.asText(resources.path(id).path("Type"), null));
    }

    /**
     * The top-level properties left after each one's {@code Fn::If} is decided, without those that
     * chose {@code AWS::NoValue}. Decided as the template engine decides it: a condition the
     * template does not define is false.
     */
    private ObjectNode appliedProperties(JsonNode properties, Map<String, Boolean> conditions) {
        ObjectNode applied = objectMapper.createObjectNode();
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            JsonNode value = decideIf(property.getValue(), conditions);
            boolean noValue = value.isObject() && value.size() == 1 && "AWS::NoValue".equals(JsonNodes.asText(value.path("Ref")));
            if (!noValue) {
                applied.set(property.getKey(), property.getValue());
            }
        }
        return applied;
    }

    /** The branch an {@code Fn::If} chose, following nested ones; any other value as it is. */
    private static JsonNode decideIf(JsonNode value, Map<String, Boolean> conditions) {
        while (value.isObject() && value.size() == 1 && value.path("Fn::If").isArray()
                && value.path("Fn::If").size() >= 3) {
            JsonNode branches = value.path("Fn::If");
            value = conditions.getOrDefault(JsonNodes.asText(branches.get(0)), false) ? branches.get(1) : branches.get(2);
        }
        return value;
    }

    private StackUpdateSnapshot snapshotForUpdate(Stack stack) {
        return new StackUpdateSnapshot(
                stack.getTemplateBody(),
                stack.getOriginalTemplateBody(),
                stack.parametersSnapshot(),
                stack.resolvedParametersSnapshot(),
                stack.outputsSnapshot(),
                stack.exportsSnapshot(),
                stack.outputExportNamesSnapshot(),
                copyResources(stack.resourcesSnapshot()),
                stack.tagsSnapshot());
    }

    private Map<String, StackResource> copyResources(
            Map<String, StackResource> resources) {
        Map<String, StackResource> copies = new LinkedHashMap<>();
        resources.forEach((logicalId, resource) ->
                copies.put(logicalId, copyResource(resource)));
        return copies;
    }

    private StackResource copyResource(StackResource source) {
        StackResource copy = new StackResource();
        copy.setLogicalId(source.getLogicalId());
        copy.setPhysicalId(source.getPhysicalId());
        copy.setResourceType(source.getResourceType());
        copy.setStatus(source.getStatus());
        copy.setStatusReason(source.getStatusReason());
        copy.setDeletionPolicy(source.getDeletionPolicy());
        copy.setUpdateReplacePolicy(source.getUpdateReplacePolicy());
        copy.setTimestamp(source.getTimestamp());
        copy.setAttributes(new HashMap<>(source.getAttributes()));
        return copy;
    }

    private record UpdateCleanupFailure(
            String logicalId, String physicalId, String failureReason) {
    }

    /** Deletes every resource created in this execution, in reverse order. */
    private List<String> rollbackCreatedResources(Stack stack, String region) {
        List<StackResource> resources = new ArrayList<>(stack.resourcesSnapshot().values());
        Collections.reverse(resources);
        List<String> failedResources = new ArrayList<>();
        for (StackResource resource : resources) {
            boolean completed = "CREATE_COMPLETE".equals(resource.getStatus());
            boolean ownedFailedResource = "CREATE_FAILED".equals(resource.getStatus())
                    && "true".equals(resource.getAttributes().get(
                            CfnRollback.ROLLBACK_OWNED_ATTR));
            if (resource.getPhysicalId() == null || (!completed && !ownedFailedResource)) {
                continue;
            }
            if (skipRetainedResource(stack, resource, RETAINED_ON_CREATE_ROLLBACK)) {
                continue;
            }
            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                    resource.getResourceType(), "DELETE_IN_PROGRESS", null);
            try {
                deleteResourcePhysically(stack, resource, region, ownerAccount(stack));
                completeResourceDeletion(stack, resource);
            } catch (Exception e) {
                if (isAlreadyDeleted(e)) {
                    completeResourceDeletion(stack, resource);
                    LOG.debugv("Resource {0} ({1}) was already deleted while rolling back stack {2}",
                            resource.getResourceType(), resource.getPhysicalId(), stack.getStackName());
                    continue;
                }
                failedResources.add(resource.getLogicalId());
                resource.setStatus("DELETE_FAILED");
                resource.setStatusReason(e.getMessage());
                addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                        resource.getResourceType(), "DELETE_FAILED", e.getMessage());
                LOG.warnv("Failed to roll back {0} ({1}) in stack {2}: {3}",
                        resource.getResourceType(), resource.getPhysicalId(),
                        stack.getStackName(), e.getMessage());
            }
        }
        return failedResources;
    }

    /**
     * Removes resources that were provisioned by an earlier execution but whose resource-level
     * {@code Condition} is false in the current template, or that were removed from the template entirely.
     * Physical deletion honors the resource's retention policy ({@code Retain}, {@code RetainExceptOnCreate}).
     * A failed physical deletion leaves the resource in the underlying service and keeps it under stack management
     * as {@code DELETE_FAILED}, so a later {@code DeleteStack} or {@code UpdateStack} can retry the cleanup
     * instead of orphaning the backing resource.
     *
     * <p>Dependents go first, in the order {@link #resourcesInCreationOrder} gives rather than the map's:
     * a subnet an earlier update added sits after the load balancer it moved onto it, and the template
     * that named what a removed resource uses is gone. A failed delete is not reported here, since the
     * caller tries it again after the replacement cleanup.
     *
     * @return the resources whose physical deletion failed, for {@link #deleteRemovedResource} to try again
     */
    private List<StackResource> deleteRemovedOrConditionFalseResources(Stack stack, JsonNode resources,
                                                           Map<String, Boolean> conditions, String region) {
        if (!resources.isObject()) {
            return List.of();
        }

        List<StackResource> failed = new ArrayList<>();
        for (StackResource resource : removedOrConditionFalseResources(stack, resources, conditions, region)) {
            if (resource.getPhysicalId() == null || skipRetainedResource(stack, resource, RETAINED_ON_DELETE)) {
                stack.getResources().remove(resource.getLogicalId());
                continue;
            }

            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                    resource.getResourceType(), "DELETE_IN_PROGRESS", null);
            if (deleteRemovedResource(stack, resource, region, false) != null) {
                failed.add(resource);
            }
        }

        return failed;
    }

    /** The resources the template no longer names or whose condition is now false, dependents first. */
    private List<StackResource> removedOrConditionFalseResources(Stack stack, JsonNode resources,
                                                                 Map<String, Boolean> conditions, String region) {
        if (!resources.isObject()) {
            return new ArrayList<>();
        }
        List<StackResource> ordered = resourcesInCreationOrder(stack, region);
        Collections.reverse(ordered);
        ordered.removeIf(resource -> {
            JsonNode resDef = resources.get(resource.getLogicalId());
            if (resDef == null) {
                return false;
            }
            String condition = JsonNodes.asText(resDef.path("Condition"), null);
            return condition == null || conditions.getOrDefault(condition, false);
        });
        return ordered;
    }

    /**
     * Deletes one removed or condition-disabled resource, and reports a failure only on the last
     * attempt.
     *
     * @return the failure, or null once the resource is deleted
     */
    private UpdateCleanupFailure deleteRemovedResource(Stack stack, StackResource resource, String region,
                                                       boolean lastAttempt) {
        try {
            deleteResourcePhysically(stack, resource, region, ownerAccount(stack));
            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                    resource.getResourceType(), "DELETE_COMPLETE", null);
            stack.getResources().remove(resource.getLogicalId());
            return null;
        } catch (Exception e) {
            String reason = e.getMessage() != null
                    ? e.getMessage()
                    : "Resource deletion failed during update cleanup";
            UpdateCleanupFailure failure = new UpdateCleanupFailure(
                    resource.getLogicalId(), resource.getPhysicalId(), reason);
            if (!lastAttempt) {
                return failure;
            }
            // Keep the resource under stack management as DELETE_FAILED. Removing it here would
            // drop it from DescribeStackResources while the backing resource still exists,
            // orphaning it and preventing a later DeleteStack/UpdateStack from retrying cleanup.
            resource.setStatus("DELETE_FAILED");
            resource.setStatusReason(reason);
            addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                    resource.getResourceType(), "DELETE_FAILED", reason);
            LOG.warnv("Failed to delete removed or condition-disabled {0} ({1}) in stack {2}: {3}",
                    resource.getResourceType(), resource.getPhysicalId(),
                    stack.getStackName(), reason);
            return failure;
        }
    }

    /**
     * The stack's resources in the order the current template creates them, for a delete, an update
     * cleanup or an update rollback that walks them backwards. The resource map keeps insertion
     * order, and a resource added by a later update sits after the resources that depend on it, so
     * reversing the map would delete it first: a certificate still used by a user pool domain, for
     * one. Resources the template no longer names, left behind by a failed cleanup or skipped by
     * ContinueUpdateRollback, are deleted as late as possible, after anything that might still use
     * them, but before any held resource they use: one whose physical id their record names, such
     * as a subnet's {@code VpcId}, one whose id theirs extends, or for a type that takes its
     * parent's id, the parent (see {@link #leftoverPosition}). With their template entry gone, that
     * is the only record of what they depend on, so a leftover that uses nothing held is still
     * deleted last.
     * Conditions are ignored, both on resources and in {@code Fn::If}: a resource depends on what
     * every branch names. The conditions read now need not be the ones a held resource was
     * provisioned under, since a failed rollback restores the parameters but can leave a resource
     * on the branch the failed update chose. When counting every branch closes a cycle, the walk
     * starts from the branches chosen now, evaluated with the SSM-resolved parameter values when
     * there are any, and adds each other-branch dependency that closes no cycle. Insertion order
     * is the fallback when the template cannot be read.
     */
    private List<StackResource> resourcesInCreationOrder(Stack stack, String region) {
        List<StackResource> ordered = new ArrayList<>(stack.resourcesSnapshot().values());
        try {
            JsonNode template = parseTemplate(stack.getTemplateBody());
            JsonNode resources = template.path("Resources");
            if (!resources.isObject()) {
                return ordered;
            }
            List<String> creationOrder = cleanupOrder(stack, template, region).sorted();
            Map<String, Integer> rank = new HashMap<>();
            for (int i = 0; i < creationOrder.size(); i++) {
                rank.put(creationOrder.get(i), i);
            }
            Map<String, List<StackResource>> holdersByPhysicalId = new HashMap<>();
            Map<String, StackResource> held = new HashMap<>();
            int leftovers = 0;
            for (StackResource resource : ordered) {
                if (!rank.containsKey(resource.getLogicalId())) {
                    leftovers++;
                }
                if (resource.getPhysicalId() != null) {
                    holdersByPhysicalId.computeIfAbsent(resource.getPhysicalId(), id -> new ArrayList<>())
                            .add(resource);
                }
                held.put(resource.getLogicalId(), resource);
            }
            double step = 1.0 / (leftovers + 1);
            Map<String, Double> position = new HashMap<>();
            Map<String, LeftoverReferences> read = new HashMap<>();
            Function<StackResource, LeftoverReferences> references = resource -> read.computeIfAbsent(
                    resource.getLogicalId(), id -> leftoverReferences(resource, held));
            for (StackResource resource : ordered) {
                position.put(resource.getLogicalId(),
                        leftoverPosition(resource, rank, holdersByPhysicalId, step, position, new HashSet<>(),
                                references));
            }
            ordered.sort(Comparator.comparingDouble(r -> position.get(r.getLogicalId())));
        } catch (Exception e) {
            LOG.debugv("Walking stack {0} in insertion order, its template could not be ordered: {1}",
                    stack.getStackName(), e.getMessage());
        }
        return ordered;
    }

    /** Reads dependencies before the new template replaces the definitions needed to order cleanup. */
    private Map<String, Set<String>> removedResourceDependencies(Stack stack, JsonNode newResources, String region) {
        Set<String> held = stack.resourcesSnapshot().keySet();
        Set<String> removed = new LinkedHashSet<>(held);
        removed.removeIf(newResources::has);
        if (removed.isEmpty()) {
            return Map.of();
        }
        JsonNode priorTemplate = parsePreviousTemplate(stack, stack.getTemplateBody());
        removed.retainAll(priorTemplate.path("Resources").propertyNames());
        if (removed.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> dependencies = cleanupOrder(stack, priorTemplate, region).dependencies();
        Map<String, Set<String>> uses = new LinkedHashMap<>();
        for (String id : removed) {
            Set<String> targets = new LinkedHashSet<>(dependencies.get(id));
            targets.retainAll(held);
            if (!targets.isEmpty()) {
                uses.put(id, targets);
            }
        }
        return uses;
    }

    private CreationOrder cleanupOrder(Stack stack, JsonNode template, String region) {
        ObjectNode unconditional = (ObjectNode) template.path("Resources").deepCopy();
        for (JsonNode resource : unconditional) {
            if (resource instanceof ObjectNode definition) {
                definition.remove("Condition");
            }
        }
        JsonNode everyBranch = everyIfBranch(unconditional);
        CreationOrder order = creationOrder(everyBranch, Map.of());
        if (order.circular().isEmpty()) {
            return order;
        }
        return cleanupOrderDespiteCycles(order, stack, template, unconditional, everyBranch, region);
    }

    /**
     * A saved stack may contain a metadata cycle, or two mutually exclusive branches may depend
     * on each other. Preserve the chosen property and explicit dependencies first, then accept
     * chosen metadata reads and finally other-branch reads wherever they do not close a cycle.
     */
    private CreationOrder cleanupOrderDespiteCycles(CreationOrder everyBranch, Stack stack, JsonNode template,
                                                   JsonNode unconditional, JsonNode everyBranchResources,
                                                   String region) {
        JsonNode chosenResources = unconditional;
        Map<String, Boolean> conditions;
        try {
            Map<String, String> resolvedParameters = stack.resolvedParametersSnapshot();
            conditions = resolveConditions(template,
                    resolvedParameters.isEmpty() ? stack.parametersSnapshot() : resolvedParameters,
                    stack, region, regionResolver.getAccountId());
        } catch (RuntimeException e) {
            LOG.debugv("Ordering stack {0} by every Fn::If branch, its conditions could not be read: {1}",
                    stack.getStackName(), e.getMessage());
            chosenResources = everyBranchResources;
            conditions = Map.of();
        }

        Set<String> ids = new LinkedHashSet<>(unconditional.propertyNames());
        Map<String, Set<String>> dependencies = new HashMap<>();
        for (String id : ids) {
            Set<String> chosen = collectResourceDependencies(chosenResources.get(id), ids, conditions);
            chosen.retainAll(ids);
            dependencies.put(id, chosen);
        }
        for (String id : ids) {
            Set<String> metadata = new LinkedHashSet<>();
            collectDependencies(chosenResources.get(id).path("Metadata"), ids, metadata, conditions);
            addAcyclicDependencies(dependencies, id, metadata);
        }
        for (String id : ids) {
            addAcyclicDependencies(dependencies, id, everyBranch.dependencies().get(id));
        }
        return orderByDependencies(unconditional, ids, dependencies);
    }

    private static void addAcyclicDependencies(Map<String, Set<String>> dependencies, String id,
                                              Set<String> candidates) {
        Set<String> existing = dependencies.get(id);
        for (String candidate : candidates) {
            if (dependencies.containsKey(candidate) && !existing.contains(candidate)
                    && !dependsOn(dependencies, candidate, id)) {
                existing.add(candidate);
            }
        }
    }

    /** Whether {@code from} depends on {@code to}, directly or through other resources. */
    private static boolean dependsOn(Map<String, Set<String>> dependencies, String from, String to) {
        Deque<String> pending = new ArrayDeque<>(List.of(from));
        Set<String> seen = new HashSet<>();
        while (!pending.isEmpty()) {
            String current = pending.pop();
            if (current.equals(to)) {
                return true;
            }
            if (seen.add(current)) {
                pending.addAll(dependencies.getOrDefault(current, Set.of()));
            }
        }
        return false;
    }

    /**
     * A copy of a template value with each {@code Fn::If} replaced by a list of both its branches,
     * so the dependencies collected from it are what either branch names.
     */
    private static JsonNode everyIfBranch(JsonNode node) {
        return replacingIfs(node, fnIf -> {
            ArrayNode branches = JsonNodeFactory.instance.arrayNode();
            branches.add(everyIfBranch(fnIf.get(1)));
            branches.add(everyIfBranch(fnIf.get(2)));
            return branches;
        });
    }

    /**
     * A copy of a template value with each {@code Fn::If} replaced by an empty list, so the
     * dependencies collected from it are those it names whatever the conditions hold.
     */
    private static JsonNode withoutIfBranches(JsonNode node) {
        return replacingIfs(node, fnIf -> JsonNodeFactory.instance.arrayNode());
    }

    /**
     * A copy of a template value with each {@code Fn::If} replaced by what {@code replacement}
     * makes of its operands: the condition name and the two branches.
     */
    private static JsonNode replacingIfs(JsonNode node, Function<JsonNode, JsonNode> replacement) {
        if (node.isObject()) {
            JsonNode fnIf = node.path("Fn::If");
            if (fnIf.isArray() && fnIf.size() == 3) {
                return replacement.apply(fnIf);
            }
            ObjectNode copy = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(e -> copy.set(e.getKey(), replacingIfs(e.getValue(), replacement)));
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> copy.add(replacingIfs(item, replacement)));
            return copy;
        }
        return node;
    }

    /**
     * A resource's place in {@link #resourcesInCreationOrder}: its template rank, or for a leftover
     * one step after the latest held resource it uses, leftovers included, or else -1. A chain of
     * leftovers stays below the next template rank, and a cycle among them is cut where it closes.
     * A leftover uses what its definition named, and a held resource whose physical id one of its
     * values names (both per {@link #leftoverReferences}), unless that resource's id extends the
     * leftover's. A value equal to the leftover's own id names the leftover itself, so it does not
     * make the leftover use a dependent that takes the same id, such as its bucket policy. It still
     * names any other resource that shares the id, such as the event bus of a rule with the bus's
     * name. A leftover also uses the resource whose id its own extends, {@code parent-1} for
     * {@code parent-1/child-1}, unless its provisioner says its id names no parent, and a type whose
     * provisioner says it takes its parent's id, such as a bucket policy, uses whatever else holds
     * that id. None of these three counts a resource whose own definition named the leftover: that
     * one depends on it.
     */
    private static double leftoverPosition(StackResource resource, Map<String, Integer> rank,
                                           Map<String, List<StackResource>> holdersByPhysicalId,
                                           double step, Map<String, Double> position, Set<String> visiting,
                                           Function<StackResource, LeftoverReferences> references) {
        Integer resourceRank = rank.get(resource.getLogicalId());
        if (resourceRank != null) {
            return resourceRank;
        }
        Double known = position.get(resource.getLogicalId());
        if (known != null) {
            return known;
        }
        // A depth-first walk on an explicit stack rather than recursion, so a long chain of
        // leftovers, each naming the next, cannot overflow the thread's stack.
        Deque<LeftoverVisit> path = new ArrayDeque<>();
        path.push(new LeftoverVisit(resource, leftoverUses(resource, holdersByPhysicalId, references)));
        visiting.add(resource.getLogicalId());
        while (true) {
            LeftoverVisit current = path.peek();
            if (current.next < current.uses.size()) {
                StackResource holder = current.uses.get(current.next++);
                Integer holderRank = rank.get(holder.getLogicalId());
                Double holderPosition = holderRank != null
                        ? Double.valueOf(holderRank) : position.get(holder.getLogicalId());
                if (holderPosition != null) {
                    current.placed = Math.max(current.placed, holderPosition + step);
                } else if (!visiting.contains(holder.getLogicalId())) {
                    // A holder already on the path closes a cycle, which is cut here.
                    visiting.add(holder.getLogicalId());
                    path.push(new LeftoverVisit(holder, leftoverUses(holder, holdersByPhysicalId, references)));
                }
                continue;
            }
            path.pop();
            visiting.remove(current.resource.getLogicalId());
            position.put(current.resource.getLogicalId(), current.placed);
            LeftoverVisit parent = path.peek();
            if (parent == null) {
                return current.placed;
            }
            parent.placed = Math.max(parent.placed, current.placed + step);
        }
    }

    /** One leftover on the walk's path: the held resources it uses, how many are done, its place so far. */
    private static final class LeftoverVisit {
        private final StackResource resource;
        private final List<StackResource> uses;
        private int next;
        private double placed = -1;

        private LeftoverVisit(StackResource resource, List<StackResource> uses) {
            this.resource = resource;
            this.uses = uses;
        }
    }

    /** The held resources a leftover uses, per {@link #leftoverPosition}. */
    private static List<StackResource> leftoverUses(StackResource resource,
                                                    Map<String, List<StackResource>> holdersByPhysicalId,
                                                    Function<StackResource, LeftoverReferences> references) {
        LeftoverReferences named = references.apply(resource);
        String own = resource.getPhysicalId();
        List<StackResource> uses = new ArrayList<>(named.declared());
        for (String value : named.values()) {
            if (value == null) {
                continue;
            }
            boolean ownId = value.equals(own);
            for (StackResource holder : holdersByPhysicalId.getOrDefault(value, List.of())) {
                // Its own id names the leftover, not a dependent that takes the same id.
                if (holder != resource && !extendsId(holder.getPhysicalId(), own)
                        && !(ownId && takesParentId(holder, references))
                        && !declares(holder, resource, references)) {
                    uses.add(holder);
                }
            }
        }
        for (String prefix : named.idPrefixNamesParent() ? idPrefixes(own) : List.<String>of()) {
            for (StackResource holder : holdersByPhysicalId.getOrDefault(prefix, List.of())) {
                if (!declares(holder, resource, references)) {
                    uses.add(holder);
                }
            }
        }
        if (named.takesParentId()) {
            // A type that takes its parent's id as its own uses whatever else holds that id.
            for (StackResource holder : holdersByPhysicalId.getOrDefault(own, List.of())) {
                if (holder != resource && !takesParentId(holder, references)
                        && !declares(holder, resource, references)) {
                    uses.add(holder);
                }
            }
        }
        return uses;
    }

    /** Whether {@code holder}'s definition named {@code resource}: then it depends on it, not the reverse. */
    private static boolean declares(StackResource holder, StackResource resource,
                                    Function<StackResource, LeftoverReferences> references) {
        return references.apply(holder).declared().contains(resource);
    }

    /**
     * What a resource's record says it uses; see {@link #leftoverReferences}. {@code takesParentId}
     * and {@code idPrefixNamesParent} are what its type's provisioner says of its physical id, per
     * {@link CfnResourceDispatcher#takesParentPhysicalId} and
     * {@link CfnResourceDispatcher#idPrefixCanNameParent}.
     */
    private record LeftoverReferences(List<String> values, List<StackResource> declared,
                                      boolean takesParentId, boolean idPrefixNamesParent) {
    }

    /** Whether a resource's type takes the physical id of the resource it depends on as its own. */
    private static boolean takesParentId(StackResource resource,
                                         Function<StackResource, LeftoverReferences> references) {
        return references.apply(resource).takesParentId();
    }

    /** The characters after which a physical id may continue as a child's: {@code /}, {@code :} and {@code |}. */
    private static final String ID_SEPARATORS = "/:|";

    /**
     * Whether {@code id} extends {@code parent} past a separator, as {@code parent-1/child-1} does
     * {@code parent-1}: a resource named under another's id belongs to it.
     */
    private static boolean extendsId(String id, String parent) {
        return id != null && parent != null && id.length() > parent.length() && id.startsWith(parent)
                && ID_SEPARATORS.indexOf(id.charAt(parent.length())) >= 0;
    }

    /** Every proper prefix of {@code id} that ends just before a separator, which {@code id} extends. */
    private static List<String> idPrefixes(String id) {
        List<String> prefixes = new ArrayList<>();
        if (id != null) {
            for (int i = 1; i < id.length(); i++) {
                if (ID_SEPARATORS.indexOf(id.charAt(i)) >= 0) {
                    prefixes.add(id.substring(0, i));
                }
            }
        }
        return prefixes;
    }

    /**
     * What a resource's record says it uses, for leftover ordering. Its {@code values} may name a
     * held resource by physical id: for most resources that is every attribute value, as some, such
     * as a subnet's {@code VpcId}, say what the resource was given and the rest describe the
     * resource itself. Two kinds of resource hold attributes that can as easily name a resource
     * depending on them: a custom resource's are its handler's response Data, and a nested stack's
     * {@code Outputs.*} are its child's outputs. Those do not count. A custom resource gives only
     * Floci's own {@code __Floci} values, such as its ServiceToken, with the name of any Lambda
     * function one gives by ARN, a function's physical id being its name.
     *
     * <p>Any removed resource can retain dependencies from its previous template. Its
     * {@code declared} references resolve those logical ids against the resources currently
     * {@code held}, since a later update may have replaced a dependency without changing the
     * resource that declared it. A nested stack falls back to its outputs when its definition
     * names no resources or when it was saved before Floci recorded these references.
     */
    private LeftoverReferences leftoverReferences(StackResource resource, Map<String, StackResource> held) {
        List<String> values = new ArrayList<>();
        List<StackResource> declared = new ArrayList<>();
        boolean recorded = false;
        for (String key : resource.getAttributes().keySet()) {
            if (key.startsWith(TEMPLATE_USES_PREFIX)) {
                recorded = true;
                StackResource named = held.get(key.substring(TEMPLATE_USES_PREFIX.length()));
                if (named != null && named != resource) {
                    declared.add(named);
                }
            }
        }
        boolean custom = dispatcher.isCustomResourceType(resource.getResourceType());
        boolean skipOutputs = recorded && STACK_TYPE.equals(resource.getResourceType());
        for (Map.Entry<String, String> attribute : resource.getAttributes().entrySet()) {
            String key = attribute.getKey();
            if (key.startsWith(TEMPLATE_USES_PREFIX)
                    || (custom ? !key.startsWith("__Floci") : skipOutputs && key.startsWith("Outputs."))) {
                continue;
            }
            values.add(attribute.getValue());
            if (custom) {
                String function = lambdaFunctionName(attribute.getValue());
                if (function != null) {
                    values.add(function);
                }
            }
        }
        String type = resource.getResourceType();
        return new LeftoverReferences(values, declared, dispatcher.takesParentPhysicalId(type),
                dispatcher.idPrefixCanNameParent(type));
    }

    /** The name of the Lambda function {@code value} gives by ARN, qualified or not, or else null. */
    private static String lambdaFunctionName(String value) {
        return AwsArnUtils.resourceIfArnFor(value, "lambda")
                .filter(resource -> resource.startsWith("function:"))
                .map(resource -> resource.substring("function:".length()).split(":", 2)[0])
                .orElse(null);
    }

    void deleteStackResources(Stack stack, String region, String accountId) {
        deleteStackResources(stack, List.of(), region, accountId);
    }

    /** Deletes the stack's resources, except those {@code retainResources} names or a policy retains. */
    void deleteStackResources(Stack stack, List<String> retainResources, String region, String accountId) {
        deleteStackResources(stack, retainResources, region, accountId, RETAINED_ON_DELETE);
    }

    /**
     * As {@link #deleteStackResources(Stack, List, String, String)}, with the {@code DeletionPolicy} values that
     * keep a resource: a delete that rolls back the stack's create passes fewer of them.
     */
    private void deleteStackResources(Stack stack, List<String> retainResources, String region, String accountId,
                                      Set<String> retainingPolicies) {
        try {
            List<StackResource> resources = resourcesInCreationOrder(stack, region);
            Collections.reverse(resources); // Dependents go before what they depend on

            List<String> failedResources = new ArrayList<>();
            // The walk below addresses each resource by its physical id, which names the entity the
            // last update left in place. An entity displaced by a replacement whose cleanup phase
            // never ended is named only by the cleanup the resource still carries, so the stack
            // deletes that one too: nothing else ever will.
            for (UpdateCleanupFailure displacedFailure : finishCommittedResourceCleanup(stack, resources, resource -> true)) {
                failedResources.add(displacedFailure.logicalId());
            }
            for (StackResource resource : resources) {
                if (retainResources.contains(resource.getLogicalId())) {
                    resource.setStatus("DELETE_SKIPPED");
                    resource.setStatusReason(null);
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "DELETE_SKIPPED", null);
                    continue;
                }
                if (resource.getPhysicalId() == null || !isDeletableOnStackDelete(resource)) {
                    continue;
                }
                if (skipRetainedResource(stack, resource, retainingPolicies)) {
                    continue;
                }
                addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                        resource.getResourceType(), "DELETE_IN_PROGRESS", null);
                try {
                    deleteResourcePhysically(stack, resource, region, accountId);
                    completeResourceDeletion(stack, resource);
                } catch (Exception e) {
                    if (isAlreadyDeleted(e)) {
                        completeResourceDeletion(stack, resource);
                        LOG.debugv("Resource {0} ({1}) was already deleted while deleting stack {2}",
                                resource.getResourceType(), resource.getPhysicalId(), stack.getStackName());
                        continue;
                    }
                    // AWS leaves the stack in DELETE_FAILED when a managed resource cannot be
                    // deleted (e.g. a non-empty S3 bucket raises BucketNotEmpty). The stack must
                    // not be reported as a successful deletion while the resource still exists.
                    // Remaining resources are still attempted, matching AWS.
                    failedResources.add(resource.getLogicalId());
                    resource.setStatus("DELETE_FAILED");
                    resource.setStatusReason(e.getMessage());
                    addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                            resource.getResourceType(), "DELETE_FAILED", e.getMessage());
                    LOG.warnv("Failed to delete {0} ({1}) in stack {2}: {3}",
                            resource.getResourceType(), resource.getPhysicalId(),
                            stack.getStackName(), e.getMessage());
                }
            }

            if (!failedResources.isEmpty()) {
                String reason = "The following resource(s) failed to delete: ["
                        + String.join(", ", failedResources) + "].";
                // A retry can start as soon as it sees DELETE_FAILED. Capture this delete's event first.
                addEvent(stack, stack.getStackName(), stack.getStackId(),
                        STACK_TYPE, "DELETE_FAILED", reason);
                throw new IllegalStateException(reason);
            }

            stack.setUpdateRollbackSnapshot(null);
            stack.setUpdateRollbackResourceIds(null);
            // Before the status, never after. Status is the volatile publishing write, so a reader
            // that observes DELETE_COMPLETE is guaranteed to observe every write that preceded it.
            // Assigned afterwards, a concurrent DescribeStacks can report the terminal status with
            // no DeletionTime at all.
            stack.setDeletionTime(now());
            stack.setStatus("DELETE_COMPLETE");
            addEvent(stack, stack.getStackName(), stack.getStackId(),
                    STACK_TYPE, "DELETE_COMPLETE", null);
            removeExports(ownerAccount(stack), region, stack.exportsSnapshot().keySet());
            // Retained before it leaves the live map, never after: the other order leaves a window
            // in which the stack is in neither, and a ListStacks landing there loses it entirely.
            // Overlapping instead is harmless, since both maps hold this same Stack and listStacks
            // reduces by stack id.
            deletedStacks.put(stack.getStackId(), new DeletedStackEntry(
                    stack,
                    now().plusSeconds(config.services().cloudformation().deletedStackRetentionSeconds())));
            stacks.remove(stackKey(ownerAccount(stack), stack.getStackName(), region));
            unpersistStack(ownerAccount(stack), stack.getStackName(), region);
            LOG.infov("Stack {0} deleted", stack.getStackName());

        } catch (Exception e) {
            LOG.errorv("Stack {0} delete failed: {1}", stack.getStackName(), e.getMessage());
            stacks.compute(stackKey(ownerAccount(stack), stack.getStackName(), region), (key, existing) -> {
                stack.setStatusReason(e.getMessage());
                stack.setStatus("DELETE_FAILED");
                persistStack(stack);
                return existing;
            });
            throw (e instanceof RuntimeException re ? re : new RuntimeException(e));
        }
    }

    /**
     * Whether {@code DeleteStack} owes a delete to a resource that has a physical id. AWS deletes
     * everything the stack manages, whatever status the last operation left it in.
     *
     * <p>{@code UPDATE_FAILED} is what a failed update rollback leaves on a resource it could not
     * restore; its physical id names the committed entity, or an entity a cancelled create made
     * and the rollback already tried to delete. {@code DELETE_FAILED} is a delete to retry.
     * {@code CREATE_FAILED} is deleted only when the provisioner marked the entity as created by
     * this stack, as the create rollback does: a failed create can carry the physical id of an
     * entity that already existed, which the stack must not delete.
     */
    private static boolean isDeletableOnStackDelete(StackResource resource) {
        return switch (resource.getStatus() == null ? "" : resource.getStatus()) {
            case "CREATE_COMPLETE", "UPDATE_COMPLETE", "UPDATE_FAILED", "DELETE_FAILED" -> true;
            case "CREATE_FAILED" -> "true".equals(resource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
            default -> false;
        };
    }

    /**
     * Applies a resource's {@code DeletionPolicy}. {@code Retain} keeps the resource on every stack
     * operation; {@code RetainExceptOnCreate} keeps it too, except when the create that made it is
     * rolled back. Every other value — including {@code Snapshot}, which floci cannot snapshot —
     * falls through to a normal delete, matching the default.
     *
     * @return {@code true} when the resource was kept and reported as {@code DELETE_SKIPPED}
     */
    private boolean skipRetainedResource(Stack stack, StackResource resource, Set<String> retainingPolicies) {
        String policy = resource.getDeletionPolicy();
        if (policy == null || !retainingPolicies.contains(policy)) {
            return false;
        }
        resource.setStatus("DELETE_SKIPPED");
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                resource.getResourceType(), "DELETE_SKIPPED", null);
        LOG.infov("Retained {0} ({1}) in stack {2}: DeletionPolicy {3}",
                resource.getResourceType(), resource.getPhysicalId(), stack.getStackName(), policy);
        return true;
    }

    private void completeResourceDeletion(Stack stack, StackResource resource) {
        resource.setStatus("DELETE_COMPLETE");
        resource.setStatusReason(null);
        addEvent(stack, resource.getLogicalId(), resource.getPhysicalId(),
                resource.getResourceType(), "DELETE_COMPLETE", null);
    }

    /** Returns whether a resource deletion failed solely because the resource is already gone. */
    private static boolean isAlreadyDeleted(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof AwsException awsException
                    && (awsException.getHttpStatus() == 404
                    || (awsException.getErrorCode() != null
                    && awsException.getErrorCode().endsWith("NotFoundException")))) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Boolean> resolveConditions(JsonNode template, Map<String, String> params,
                                                   Stack stack, String region, String accountId) {
        return resolveConditions(template, params, stack.getStackName(), stack.getStackId(), region, accountId);
    }

    /**
     * Evaluates the template's {@code Conditions} through the template engine, so an operand of
     * {@code Fn::Equals} can be any intrinsic the engine resolves, {@code Fn::FindInMap} and the
     * pseudo parameters included. {@code AWS::StackName} and {@code AWS::StackId} resolve to the
     * name and id given, so every evaluation of one stack's template passes the stack's own; a
     * create's preflight passes the id createChangeSet allocates for the stack it then creates.
     */
    private Map<String, Boolean> resolveConditions(JsonNode template, Map<String, String> params,
                                                   String stackName, String stackId, String region,
                                                   String accountId) {
        Map<String, Boolean> conditions = new HashMap<>();
        JsonNode condNode = template.path("Conditions");
        if (!condNode.isObject()) {
            return conditions;
        }
        Map<String, JsonNode> mappings = new HashMap<>();
        template.path("Mappings").properties().iterator().forEachRemaining(e -> mappings.put(e.getKey(), e.getValue()));
        // Every declared parameter has a value or a Default once a template is deployed, but a stack
        // stored by an older Floci may lack one. It compares as "", as it did when that stack was
        // deployed, rather than as its own name, which is how the engine answers a Ref it cannot resolve.
        Map<String, String> conditionParams = new HashMap<>(params);
        template.path("Parameters").propertyNames().iterator().forEachRemaining(name -> conditionParams.putIfAbsent(name, ""));
        // A template being deployed with an import in a condition is refused up front
        // (requireStringConditionReferences); one here is a stored template's, which reads it as "".
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(
                accountId, region, stackName, stackId, conditionParams, Map.of(), Map.of(),
                conditions, mappings, objectMapper, name -> "");
        // Two-pass: collect all names first, then evaluate (handles forward references)
        condNode.properties().iterator().forEachRemaining(e -> conditions.put(e.getKey(), false));
        condNode.properties().iterator().forEachRemaining(e ->
                conditions.put(e.getKey(), evaluateCondition(e.getValue(), conditions, engine)));
        return conditions;
    }

    private static final String NON_STRING_CONDITION_REFERENCE =
            "Template error: every Condition object must have a single String value.";
    private static final String IMPORT_VALUE_IN_CONDITION =
            "Template error: Cannot use Fn::ImportValue in Conditions.";

    /**
     * Rejects a template whose conditions name another one with anything but a string, as
     * CloudFormation does before evaluating any of them: {@code Fn::And}, {@code Fn::Or} and
     * {@code Fn::Not} stop early, so evaluation alone would read such an operand as false or never
     * reach it. SAM's translator emits this shape when a conditional function's event invoke
     * destination is itself conditional. Also rejects {@code Fn::ImportValue} anywhere in a
     * condition, which CloudFormation does not allow there. Checked on the template being deployed
     * only, so a stored template read as the old side of a diff, a rollback or a delete ordering is
     * never a reason an update cannot proceed.
     */
    private static void requireStringConditionReferencesIn(JsonNode template) {
        template.path("Conditions").forEach(CloudFormationService::requireStringConditionReferences);
    }

    private static void requireStringConditionReferences(JsonNode expression) {
        if (expression.isArray()) {
            expression.forEach(CloudFormationService::requireStringConditionReferences);
            return;
        }
        if (!expression.isObject()) {
            return;
        }
        if (expression.has("Condition") && !expression.get("Condition").isString()) {
            throw new AwsException("ValidationError", NON_STRING_CONDITION_REFERENCE, 400);
        }
        if (expression.has("Fn::ImportValue")) {
            throw new AwsException("ValidationError", IMPORT_VALUE_IN_CONDITION, 400);
        }
        expression.forEach(CloudFormationService::requireStringConditionReferences);
    }

    /**
     * Refuses a template that declares a parameter the request gives no value and the template no
     * {@code Default}, as CloudFormation refuses CreateStack, UpdateStack and CreateChangeSet,
     * naming every such parameter in the order the template declares them. An empty value is a
     * value. {@code UsePreviousValue} is one too: the request handler has already replaced it with
     * the deployed value, or left the parameter without one when nothing was deployed. A template
     * that does not parse is left for the paths that report that, and so is what an
     * {@code AWS::Include} supplies, which only execution merges: a parameter whose definition uses
     * one, or every parameter when the section itself is one.
     */
    void requireParameterValues(String templateBody, Map<String, String> params) {
        JsonNode template;
        try {
            template = parseTemplate(templateBody);
        } catch (Exception ignored) {
            // No Parameters section to check; executing the change set reports the parse error.
            return;
        }
        requireNoMissingParameters(missingParameterNames(template, params));
    }

    private List<String> missingParameterNames(JsonNode template, Map<String, String> params) {
        JsonNode declared = template.path("Parameters");
        if (AwsIncludeProcessor.AWS_INCLUDE.equals(JsonNodes.asText(declared.path("Fn::Transform").path("Name"), ""))) {
            return List.of();
        }
        Map<String, String> given = resolveDefaultParameters(template, params);
        List<String> missing = new ArrayList<>();
        declared.properties().forEach(parameter -> {
            String name = parameter.getKey();
            if (!"Fn::Transform".equals(name) && !awsIncludeProcessor.containsAwsInclude(parameter.getValue())
                    && !given.containsKey(name)) {
                missing.add(name);
            }
        });
        return missing;
    }

    private static void requireNoMissingParameters(List<String> missing) {
        if (!missing.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Parameters: [" + String.join(", ", missing) + "] must have values", 400);
        }
    }

    /**
     * The values a template deploys with: {@code params} over each parameter's {@code Default}, or
     * {@code params} alone when the template does not parse. UpdateStackSet resolves
     * {@code UsePreviousValue} against these, since a stack set keeps only the values it was given.
     */
    Map<String, String> parametersWithDefaults(String templateBody, Map<String, String> params) {
        try {
            return resolveDefaultParameters(parseTemplate(templateBody), params);
        } catch (Exception ignored) {
            // No Defaults to add from a template that does not parse; the given values stand.
            return params != null ? params : Map.of();
        }
    }

    /**
     * Fails a create/update before any stack state is mutated when a resource that will be created
     * depends on an undefined or condition-disabled resource, when a resource's properties read a
     * logical ID the template does not declare, or when resources depend on each other in a cycle.
     * Real CloudFormation rejects such a template synchronously ("Template format error: Unresolved
     * resource dependencies [...]" or "Circular dependency between resources: [...]") rather than
     * skipping the dependent or picking an arbitrary order, so mirror that.
     * Malformed or SAM templates are left for the execution path, which surfaces their own errors.
     * A template carrying an unexpanded {@code Fn::Transform}/{@code AWS::Include} is left for the
     * same reason: a {@code Conditions} section spliced in from a snippet is invisible here, since
     * the merge has not run yet, and treating it as absent would fail a template whose dependency
     * graph the execution path resolves correctly.
     */
    private void validateResourceDependencies(String templateBody, Map<String, String> params,
                                               String stackName, String stackId, String region,
                                               String accountId) {
        JsonNode template;
        try {
            template = parseTemplate(templateBody);
        } catch (Exception e) {
            LOG.debugv("Skipping condition-dependency validation; template did not parse: {0}",
                    e.getMessage());
            return;
        }
        JsonNode resources = resourcesCheckedAsSubmitted(template);
        if (resources == null) {
            return;
        }

        requireDeclaredReadTargets(template, resources);
        requireStringConditionReferencesIn(template);
        Map<String, String> resolvedParams = resolveDefaultParameters(template, params);
        // Against the stack name and id the execution will use, which createChangeSet decides.
        Map<String, Boolean> conditions =
                resolveConditions(template, resolvedParams, stackName, stackId, region, accountId);

        // Throws the ValidationError for either case; the order itself is computed again on execution.
        topologicalSort(resources, conditions);
        requireValidCidrCounts(template, resolvedParams, conditions, stackName, stackId, region, accountId);
    }

    /**
     * Refuses an active resource or output whose {@code Fn::Cidr} asks for a count out of range, as far as the
     * request's parameter values tell. An {@code AWS::SSM::Parameter::Value} parameter still holds the name of its
     * value here, so a count that reads one is checked when the stack is deployed.
     */
    private void requireValidCidrCounts(JsonNode template, Map<String, String> params, Map<String, Boolean> conditions,
                                        String stackName, String stackId, String region, String accountId) {
        Map<String, String> known = new HashMap<>(params);
        parameterTypes(template).forEach((name, type) -> {
            if (type.startsWith("AWS::SSM::Parameter::Value<")) {
                known.remove(name);
            }
        });
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(accountId, region, stackName, stackId,
                known, Map.of(), Map.of(), conditions, templateMappings(template), objectMapper, name -> null);
        for (JsonNode resource : template.path("Resources")) {
            if (isActive(resource, conditions)) {
                engine.requireValidCidrCounts(resource.path("Properties"));
            }
        }
        for (JsonNode output : template.path("Outputs")) {
            if (isActive(output, conditions)) {
                engine.requireValidCidrCounts(output);
            }
        }
    }

    /**
     * The template's resources when their names can be checked as submitted, or {@code null}: a SAM
     * template and one carrying an unexpanded {@code AWS::Include} declare theirs once expanded.
     */
    private JsonNode resourcesCheckedAsSubmitted(JsonNode template) {
        if (samTransformProcessor.hasSamTransform(template) || awsIncludeProcessor.containsAwsInclude(template)) {
            return null;
        }
        JsonNode resources = template.path("Resources");
        return resources.isObject() ? resources : null;
    }

    private boolean evaluateCondition(JsonNode expr, Map<String, Boolean> conditions,
                                      CloudFormationTemplateEngine engine) {
        if (expr == null || expr.isNull()) {
            return false;
        }
        if (expr.isBoolean()) {
            return expr.booleanValue();
        }
        if (expr.isObject()) {
            if (expr.has("Condition")) {
                return conditions.getOrDefault(JsonNodes.asText(expr.get("Condition")), false);
            }
            if (expr.has("Fn::Equals")) {
                JsonNode args = expr.get("Fn::Equals");
                if (args.isArray() && args.size() == 2) {
                    return conditionOperand(args.get(0), engine).equals(conditionOperand(args.get(1), engine));
                }
            }
            if (expr.has("Fn::Not")) {
                JsonNode args = expr.get("Fn::Not");
                if (args.isArray() && !args.isEmpty()) {
                    return !evaluateCondition(args.get(0), conditions, engine);
                }
            }
            if (expr.has("Fn::And")) {
                for (JsonNode item : expr.get("Fn::And")) {
                    if (!evaluateCondition(item, conditions, engine)) {
                        return false;
                    }
                }
                return true;
            }
            if (expr.has("Fn::Or")) {
                for (JsonNode item : expr.get("Fn::Or")) {
                    if (evaluateCondition(item, conditions, engine)) {
                        return true;
                    }
                }
                return false;
            }
        }
        return false;
    }

    /**
     * An {@code Fn::Equals} operand as the template engine resolves it. One the engine cannot
     * resolve, such as an {@code Fn::Sub} whose template is not a string, compares as an empty
     * string, as every function did before conditions went through the engine, so a template that
     * evaluated then, stored or new, still evaluates and gets its dependency checks.
     */
    private static String conditionOperand(JsonNode operand, CloudFormationTemplateEngine engine) {
        try {
            return engine.resolve(operand);
        } catch (AwsException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.debugv("Condition operand {0} did not resolve and compares as an empty string: {1}",
                    operand, e.getMessage());
            return "";
        }
    }

    private JsonNode parseTemplate(String templateBody) throws CloudFormationTemplateParser.TemplateFormatException {
        return new CloudFormationTemplateParser(objectMapper).parse(templateBody);
    }

    /**
     * {@code templateBody} parsed, refused as CloudFormation refuses a body that is no template
     * (measured, eu-west-1, 2026-10-21, for ValidateTemplate, CreateStack, UpdateStack,
     * CreateChangeSet, GetTemplateSummary, CreateStackSet and UpdateStackSet):
     * one that reads as neither JSON nor YAML, with the parser's position, and one that reads as a
     * scalar or a list. A null template passes, for the checks that answer it.
     */
    private JsonNode readTemplate(String templateBody) {
        JsonNode parsed;
        try {
            parsed = parseTemplate(templateBody);
        } catch (CloudFormationTemplateParser.TemplateFormatException e) {
            throw new AwsException("ValidationError", "Template format error: " + e.getMessage(), 400);
        }
        if (parsed != null && !parsed.isNull() && !parsed.isObject()) {
            throw new AwsException("ValidationError", "Template format error: unsupported structure.", 400);
        }
        return parsed;
    }

    private String resolveTemplate(String templateBody, String templateUrl) {
        if (templateBody != null && !templateBody.isBlank()) {
            return templateBody;
        }
        if (templateUrl != null && !templateUrl.isBlank()) {
            return fetchTemplateFromS3(templateUrl);
        }
        return "{}";
    }

    /**
     * Resolves a template body from an inline body or a TemplateURL (fetched from S3), for callers
     * outside this service such as the StackSets handler. Returns {@code null} when neither is given.
     */
    public String resolveTemplateBody(String templateBody, String templateUrl) {
        if ((templateBody == null || templateBody.isBlank())
                && (templateUrl == null || templateUrl.isBlank())) {
            return null;
        }
        return resolveTemplate(templateBody, templateUrl);
    }

    private String fetchTemplateFromS3(String url) {
        // Measured (us-east-1, 2026-12-17), alike for CreateStack and ValidateTemplate; no message echoes the URL, whose
        // query may hold a presigned URL's token and signature.
        if (!url.contains("://")) {
            throw new AwsException("ValidationError", "The location for an Amazon S3 bucket must start with https://",
                    400);
        }
        S3Uri ref;
        try {
            // The raw authority, not the host: Java reads no host from a name with an underscore, such as a
            // docker-compose service, and such a URL is read path-style.
            if (URI.create(url).getRawAuthority() == null) {
                throw new IllegalArgumentException("no host");
            }
            ref = S3HttpUrl.parse(url, config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX));
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("ValidationError", "TemplateURL must be a supported URL.", 400);
        }
        // Only the bucket and key are reported: a TemplateURL is often presigned, and its query carries the signature,
        // the security token and the credential.
        String source = ref.bucket() + "/" + ref.key();
        try {
            S3Object obj = s3Service.getObject(ref.bucket(), ref.key());
            return new String(obj.getData());
        } catch (AwsException e) {
            // Measured (eu-west-1, 2026-10-20), alike for ValidateTemplate, CreateStack and GetTemplateSummary.
            if ("NoSuchBucket".equals(e.getErrorCode())) {
                throw new AwsException("ValidationError", "S3 error: The specified bucket does not exist\nFor more"
                        + " information check http://docs.aws.amazon.com/AmazonS3/latest/API/ErrorResponses.html", 400);
            }
            if ("NoSuchKey".equals(e.getErrorCode())) {
                throw new AwsException("ValidationError", "S3 object does not exist. Bucket: " + ref.bucket()
                        + ", Key: " + ref.key() + ". Error: NoSuchKey", 400);
            }
            if ("AccessDenied".equals(e.getErrorCode())) {
                // Measured (us-east-1, 2026-12-17): an object the caller may not read.
                throw new AwsException("ValidationError", "S3 error: Access Denied\nFor more information check"
                        + " http://docs.aws.amazon.com/AmazonS3/latest/API/ErrorResponses.html", 400);
            }
            LOG.errorv("Failed to fetch CloudFormation template from {0}: {1}", source, e.getMessage());
            throw new RuntimeException("Failed to fetch CloudFormation template from " + source + ": "
                    + e.getMessage(), e);
        } catch (Exception e) {
            LOG.errorv("Failed to fetch CloudFormation template from {0}: {1}", source, e.getMessage());
            throw new RuntimeException("Failed to fetch CloudFormation template from " + source + ": "
                    + e.getMessage(), e);
        }
    }

    private static final Set<String> ROLLBACK_STARTS = Set.of("ROLLBACK_IN_PROGRESS", "UPDATE_ROLLBACK_IN_PROGRESS");

    private static final Set<String> OPERATION_STARTS = Set.of("CREATE_IN_PROGRESS", "UPDATE_IN_PROGRESS");

    /**
     * The statuses in which {@link #executeTemplate} leaves a nested stack whose resources and Outputs
     * it committed. {@code UPDATE_COMPLETE_CLEANUP_IN_PROGRESS} is one of them: the update is committed,
     * and only the deletion of what it replaced or removed is unfinished.
     *
     * <p>Any other status means the operation failed. A nested stack whose create failed ends in
     * {@code CREATE_FAILED}, and one whose update failed ends in one of the
     * {@code UPDATE_ROLLBACK_*} statuses. This is deliberately an allow-list rather than a
     * deny-list of failure strings: checking for the FAILED strings here would set the parent's
     * resource to {@code CREATE_COMPLETE} although the nested stack's update rolled back.
     */
    private static final Set<String> NESTED_STACK_SUCCESS_STATUSES = Set.of(
            "CREATE_COMPLETE", "UPDATE_COMPLETE", "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS");

    private StackResource executeNestedStack(Stack parentStack, String logicalId, JsonNode props,
                                             CloudFormationTemplateEngine engine,
                                             Map<String, String> inheritedTags, String region,
                                             String accountId, boolean isCreate,
                                             StackResource previousResource) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(STACK_TYPE);

        String templateUrl = props != null ? engine.resolve(props.path("TemplateURL")) : null;
        if (templateUrl == null || templateUrl.isBlank()) {
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason("Missing TemplateURL");
            return resource;
        }

        Stack childStack = previousResource == null || previousResource.getPhysicalId() == null ? null
                : resolveStack(previousResource.getPhysicalId(), region, accountId);
        boolean childCreate = isCreate || childStack == null;
        String childStackName = parentStack.getStackName() + "-" + logicalId;

        // Resolved as a property value: Parameters may be an Fn::If choosing between whole maps,
        // and a value that is AWS::NoValue passes nothing, so the child's Default applies. A list,
        // such as an Fn::GetAZs resolves to, is passed joined with commas, and a null as an empty
        // string, as before.
        Map<String, String> childParams = new LinkedHashMap<>();
        JsonNode parameters = props == null ? null : engine.resolveNodeOmittingNoValue(props.get("Parameters"));
        if (parameters != null && parameters.isObject()) {
            parameters.properties().iterator().forEachRemaining(e -> {
                JsonNode value = e.getValue();
                if (value.isArray()) {
                    List<String> items = new ArrayList<>();
                    value.forEach(item -> items.add(JsonNodes.asText(item)));
                    childParams.put(e.getKey(), String.join(",", items));
                } else {
                    childParams.put(e.getKey(), value.isNull() ? "" : JsonNodes.asText(value));
                }
            });
        }
        Map<String, String> childTags = new LinkedHashMap<>(inheritedTags);
        childTags.putAll(ProvisionContext.resolveTags(props, "Tags", engine));
        String childTemplate;
        try {
            childTemplate = fetchTemplateFromS3(templateUrl);
        } catch (RuntimeException e) {
            if (childCreate) {
                throw e;
            }
            return unappliedNestedUpdate(previousResource, e);
        }
        // CloudFormation creates or updates the child with these values, so the call fails as a
        // CreateStack or UpdateStack would, before the child is created or changed: a parameter
        // without a value, or a Fn::GetStackOutput where the child's template may not hold one
        // (measured: the Child resource fails with the template error, and the parent rolls back).
        String childStackId = childCreate ? newStackId(childStackName, region, accountId) : childStack.getStackId();
        try {
            requireParameterValues(childTemplate, childParams);
            validateGetStackOutputPlacement(childTemplate, childParams, childStackName,
                    childStackId, region, accountId);
        } catch (AwsException e) {
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason(e.getMessage());
            return resource;
        }

        if (childCreate) {
            childStack = newStack(childStackName, childStackId, region, accountId);
            childStack.setParentId(parentStack.getStackId());
            childStack.setStatus("CREATE_IN_PROGRESS");
            stacks.put(stackKey(accountId, childStackName, region), childStack);
        } else {
            try {
                claimNestedUpdate(childStack, accountId, region);
            } catch (AwsException e) {
                return unappliedNestedUpdate(previousResource, e);
            }
        }
        // A nested stack's operation is its parent's, acting for the same caller.
        childStack.setCallerPrincipalArn(parentStack.getCallerPrincipalArn());
        childStack.setHandlerPrincipal(parentStack.getHandlerPrincipal());
        addEvent(childStack, childStack.getStackName(), childStack.getStackId(),
                STACK_TYPE, childCreate ? "CREATE_IN_PROGRESS" : "UPDATE_IN_PROGRESS", null);

        if (!childCreate) {
            resource.getAttributes().put(CfnRollback.NESTED_STACK_UPDATE_SNAPSHOT_ATTR,
                    savedChildDeployment(childStack, region, accountId).toString());
            if ("true".equals(previousResource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR))) {
                resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            }
        }

        // The child runs on this execution's thread, so a cancellation of the parent ends its waits too.
        waitConditionSignals.nestedStackStarted(childStack.getStackId(), parentStack.getStackId());
        try {
            executeTemplate(childStack, childTemplate, childTemplate, childParams, childTags,
                    childCreate, region, accountId, null, List.of());
        } finally {
            waitConditionSignals.nestedStackEnded(childStack.getStackId());
        }

        resource.setPhysicalId(childStack.getStackId());
        resource.getAttributes().put("Arn", childStack.getStackId());
        childStack.getOutputs().forEach((k, v) -> resource.getAttributes().put("Outputs." + k, v));

        if (NESTED_STACK_SUCCESS_STATUSES.contains(childStack.getStatus())) {
            resource.setStatus("CREATE_COMPLETE");
        } else {
            resource.setStatus("CREATE_FAILED");
            if (childCreate) {
                // This operation created the child, so rolling back or deleting the parent owes it
                // a delete; a child an update only re-applied stays tracked by the prior resource.
                resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            }
            String reason = childStack.getStatusReason();
            if (reason == null || reason.isBlank()) {
                reason = "Nested stack " + childStackName + " rolled back or failed with status " + childStack.getStatus();
            } else {
                reason = "Nested stack " + childStackName + " failed: " + reason;
            }
            resource.setStatusReason(reason);
        }

        return resource;
    }

    private void claimNestedUpdate(Stack child, String accountId, String region) {
        stacks.compute(stackKey(accountId, child.getStackName(), region), (key, current) -> {
            if (current != child) {
                throw new AwsException("ValidationError", CONTINUE_STACK_MISSING.formatted(child.getStackId()), 400);
            }
            String status = reportedStackStatus(current);
            if (deletionPreventsUpdate(status)) {
                throw cannotBeUpdated(child.getStackId(), status);
            }
            current.setRollbackDisabled(false);
            current.setStatus("UPDATE_IN_PROGRESS");
            return current;
        });
    }

    /** The parent still owns the previous child, whose deployment needs no undo. */
    private StackResource unappliedNestedUpdate(StackResource previousResource, RuntimeException failure) {
        StackResource resource = copyResource(previousResource);
        resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
        resource.setStatus("CREATE_FAILED");
        resource.setStatusReason(failure.getMessage());
        return resource;
    }

    /**
     * The child stack's own deployment before an update re-provisions it: the tags it ran with, its
     * template body and the parameter values it was given. Descendant tags are captured separately;
     * their templates, parameters and resources are not restored here.
     */
    private ObjectNode savedChildDeployment(Stack stack, String region, String accountId) {
        ObjectNode saved = objectMapper.createObjectNode();
        saved.put("templateBody", stack.getTemplateBody());
        saved.set("parameters", objectMapper.valueToTree(stack.parametersSnapshot()));
        saved.set("tags", objectMapper.valueToTree(stack.tagsSnapshot()));
        Map<String, Map<String, String>> descendantTags = new LinkedHashMap<>();
        Map<String, String> descendantDeployments = new LinkedHashMap<>();
        collectDescendantTags(stack, descendantTags, descendantDeployments, region, accountId);
        saved.set("descendantTags", objectMapper.valueToTree(descendantTags));
        saved.set("descendantDeployments", objectMapper.valueToTree(descendantDeployments));
        return saved;
    }

    /** Captures tags and comparison fingerprints, never descendant state to re-provision. */
    private void collectDescendantTags(Stack stack, Map<String, Map<String, String>> tags,
                                       Map<String, String> deployments,
                                       String region, String accountId) {
        for (StackResource resource : stack.resourcesSnapshot().values()) {
            if (!STACK_TYPE.equals(resource.getResourceType())) {
                continue;
            }
            Stack descendant = resource.getPhysicalId() == null ? null
                    : resolveStack(resource.getPhysicalId(), region, accountId);
            if (descendant != null && !tags.containsKey(descendant.getStackId())) {
                tags.put(descendant.getStackId(), descendant.tagsSnapshot());
                deployments.put(descendant.getStackId(), nestedDeploymentFingerprint(descendant));
                collectDescendantTags(descendant, tags, deployments, region, accountId);
            }
        }
    }

    private String nestedDeploymentFingerprint(Stack stack) {
        ObjectNode deployment = objectMapper.createObjectNode();
        deployment.put("templateBody", stack.getTemplateBody());
        deployment.set("parameters", objectMapper.valueToTree(new TreeMap<>(stack.parametersSnapshot())));
        return Digests.sha256Hex(deployment.toString());
    }

    /** Prefixes the keys {@link #recordTemplateUses} keeps, one per resource a definition names. */
    private static final String TEMPLATE_USES_PREFIX = CfnRollback.USES_ATTR_PREFIX + "Resource.";

    /**
     * Keeps, under {@link CfnRollback#USES_ATTR_PREFIX} keys, one key per resource a definition
     * names through {@code Ref}, {@code Fn::GetAtt}, {@code Fn::Sub} or {@code DependsOn}, in place of
     * what an earlier operation kept. Custom resources and nested stacks record these keys during
     * provisioning. When an update removes a resource of any type, cleanup adds dependencies from
     * its previous definition with {@link #addTemplateUses}. For custom resources and nested stacks,
     * whose attributes can be outputs, the keys order deletion before the resources they use.
     * A literal property matching another resource's name does not establish a dependency. The key's
     * logical id decides, and its value, that resource's physical id then, is kept as a record. One
     * provisioned before these keys were kept has none until it changes or an update of its stack
     * commits ({@link #refreshTemplateUses}), so as a leftover before then a custom resource orders
     * by its ServiceToken alone, and a nested stack by its outputs.
     */
    private static void recordTemplateUses(StackResource resource, Set<String> dependencies,
                                           Map<String, String> physicalIds) {
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(TEMPLATE_USES_PREFIX));
        addTemplateUses(resource, dependencies, physicalIds);
    }

    private static void addTemplateUses(StackResource resource, Set<String> dependencies,
                                        Map<String, String> physicalIds) {
        for (String dependency : dependencies) {
            String physicalId = physicalIds.get(dependency);
            if (physicalId != null && !dependency.equals(resource.getLogicalId())) {
                resource.getAttributes().put(TEMPLATE_USES_PREFIX + dependency, physicalId);
            }
        }
    }

    /**
     * Keeps again, as an update commits, what each custom resource and nested stack the template
     * names now names: one whose only change is its {@code DependsOn} is not re-provisioned, so
     * {@link #recordTemplateUses} did not run for it. An update that rolls back never gets here,
     * so the keys from before stay. One whose condition is now false keeps what it was provisioned
     * with: the cleanup about to delete it may fail and leave it held. The update has committed, so
     * a failure here is logged and costs only these keys, not the cleanup that follows.
     */
    private void refreshTemplateUses(Stack stack, JsonNode resources, Map<String, Boolean> conditions,
                                     Map<String, String> physicalIds) {
        if (!resources.isObject()) {
            return;
        }
        try {
            Set<String> templateIds = new LinkedHashSet<>();
            resources.propertyNames().iterator().forEachRemaining(templateIds::add);
            for (String logicalId : templateIds) {
                JsonNode definition = resources.get(logicalId);
                String type = JsonNodes.asText(definition.path("Type"));
                String condition = JsonNodes.asText(definition.path("Condition"), null);
                StackResource resource = stack.getResources().get(logicalId);
                if (resource == null || (condition != null && !conditions.getOrDefault(condition, false))) {
                    continue;
                }
                if (STACK_TYPE.equals(type) || dispatcher.isCustomResourceType(type)) {
                    recordTemplateUses(resource, collectResourceDependencies(definition, templateIds, conditions),
                            physicalIds);
                } else {
                    // A failed removal may have kept dependencies from an older definition.
                    resource.getAttributes().keySet().removeIf(key -> key.startsWith(TEMPLATE_USES_PREFIX));
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Stack {0} keeps the uses its resources recorded before this update: {1}",
                    stack.getStackName(), e.getMessage());
        }
    }

    /** Puts back the {@link #recordTemplateUses} keys a resource held before an update now rolled back. */
    private static void restoreTemplateUses(StackResource resource, StackResource previous) {
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(TEMPLATE_USES_PREFIX));
        previous.getAttributes().forEach((key, value) -> {
            if (key.startsWith(TEMPLATE_USES_PREFIX)) {
                resource.getAttributes().put(key, value);
            }
        });
    }

    private static String newStackId(String stackName, String region, String accountId) {
        return AwsArnUtils.Arn.of("cloudformation", region, accountId, "stack/" + stackName + "/" + UUID.randomUUID()).toString();
    }

    private Stack newStack(String stackName, String stackId, String region, String accountId) {
        Stack stack = new Stack();
        stack.setStackName(stackName);
        stack.setRegion(region);
        stack.setAccountId(accountId);
        stack.setStatus("REVIEW_IN_PROGRESS");
        stack.setStackId(stackId);
        stack.setCreationTime(now());
        return stack;
    }

    private void addEvent(Stack stack, String logicalId, String physicalId,
                          String resourceType, String status, String reason) {
        recordEvent(stack, logicalId, physicalId, resourceType, status, reason);
        // A stack's own record: a parent's record of a nested stack has the resource's logical id.
        if (stack.getStackName().equals(logicalId) && stack.getStackId().equals(physicalId)) {
            publishStackStatus(stack, status, reason);
        }
    }

    /**
     * Records the event without sending it to the bus. The status an operation starts with is
     * recorded under the stack's lock before the operation is submitted, and the executor may refuse
     * it; the operation then sends that status as its first act, so a rule never sees a start that
     * does not run.
     */
    private void recordEvent(Stack stack, String logicalId, String physicalId,
                             String resourceType, String status, String reason) {
        StackEvent event = new StackEvent();
        event.setStackId(stack.getStackId());
        event.setStackName(stack.getStackName());
        event.setLogicalResourceId(logicalId);
        event.setPhysicalResourceId(physicalId);
        event.setResourceType(resourceType);
        event.setResourceStatus(status);
        event.setResourceStatusReason(reason);
        event.setClientRequestToken(stack.getClientRequestToken());
        stack.getEvents().add(event);
    }

    private void publishStackStatus(Stack stack, String status, String reason) {
        if (eventPublisher != null) {
            eventPublisher.stackStatusChanged(stack, ownerAccount(stack), status, reason);
        }
    }

    private Stack getStackOrThrow(String stackNameOrArn, String region) {
        return getStackOrThrow(stackNameOrArn, region, currentAccount());
    }

    private Stack getStackOrThrow(String stackNameOrArn, String region, String accountId) {
        Stack stack = resolveStack(stackNameOrArn, region, accountId);
        if (stack == null) {
            throw new AwsException("ValidationError",
                    "Stack with id " + stackNameOrArn + " does not exist", 400);
        }
        return stack;
    }

    private Stack resolveStackForDescribe(String stackNameOrArn, String region) {
        return resolveStackForDescribe(stackNameOrArn, region, currentAccount());
    }

    private Stack resolveStackForDescribe(String stackNameOrArn, String region, String accountId) {
        Stack stack = resolveStack(stackNameOrArn, region, accountId);
        if (stack != null) {
            return stack;
        }
        return resolveDeletedStack(stackNameOrArn, region, accountId);
    }

    private Stack resolveDeletedStack(String stackNameOrArn, String region, String accountId) {
        if (AwsArnUtils.isArn(stackNameOrArn)) {
            DeletedStackEntry deleted = deletedStacks.get(stackNameOrArn);
            if (deleted != null) {
                if (deleted.isExpired(now())) {
                    deletedStacks.remove(stackNameOrArn, deleted);
                    return null;
                }
                if (accountId.equals(ownerAccount(deleted.stack()))
                        && region.equals(deleted.stack().getRegion())) {
                    return deleted.stack();
                }
            }
        }
        return null;
    }

    private Instant now() {
        return Instant.now(clock);
    }

    private void purgeExpiredDeletedStacks() {
        Instant current = now();
        deletedStacks.entrySet().removeIf(entry -> entry.getValue().isExpired(current));
    }

    private record DeletedStackEntry(Stack stack, Instant expiresAt) {
        private boolean isExpired(Instant now) {
            return now.isAfter(expiresAt);
        }
    }

    /**
     * Resolves a changeset name from either a short name or a full ARN.
     * The AWS CLI passes the full ARN (arn:aws:cloudformation:…:changeSet/<name>/<uuid>)
     * when referencing a changeset by the ID returned from CreateChangeSet.
     */
    private String resolveChangeSetName(String changeSetNameOrArn, String region, String accountId) {
        if (!AwsArnUtils.looksLikeArn(changeSetNameOrArn)) {
            return changeSetNameOrArn;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(changeSetNameOrArn);
            if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())) {
                throw new AwsException("ValidationError",
                        "Change set " + changeSetNameOrArn + " does not belong to this account or region", 400);
            }
            String resource = arn.resource();
            String[] parts = resource.split("/");
            if (parts.length >= 2 && "changeSet".equals(parts[0])) {
                return parts[1];
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationError",
                    "Invalid change set ARN: " + changeSetNameOrArn, 400);
        }
        throw new AwsException("ValidationError",
                "Invalid change set ARN: " + changeSetNameOrArn, 400);
    }

    private Stack getStackForChangeSet(String stackNameOrArn, String changeSetNameOrArn,
                                       String region, String accountId) {
        if (stackNameOrArn != null && !stackNameOrArn.isBlank()) {
            return getStackOrThrow(stackNameOrArn, region, accountId);
        }
        if (!AwsArnUtils.looksLikeArn(changeSetNameOrArn)) {
            throw new AwsException("ValidationError", "StackName is required when ChangeSetName is not an ARN", 400);
        }
        Stack stack = findStackForChangeSetArn(changeSetNameOrArn, region, accountId);
        if (stack == null) {
            throw new AwsException("ChangeSetNotFoundException",
                    "ChangeSet [" + changeSetNameOrArn + "] does not exist", 400);
        }
        return stack;
    }

    /** The stack holding the change set {@code changeSetArn} names, or {@code null}. */
    private Stack findStackForChangeSetArn(String changeSetArn, String region, String accountId) {
        // A change-set ARN contains its name and UUID, but not its stack name. Search only
        // stacks in the caller's account and region, and match the complete ARN so another
        // stack's change set with the same short name cannot be selected accidentally.
        String changeSetName = resolveChangeSetName(changeSetArn, region, accountId);
        for (Stack stack : stacks.values()) {
            if (accountId.equals(ownerAccount(stack)) && region.equals(stack.getRegion())) {
                ChangeSet changeSet = stack.getChangeSets().get(changeSetName);
                if (changeSet != null && changeSetArn.equals(changeSet.getChangeSetId())) {
                    return stack;
                }
            }
        }
        return null;
    }

    private ChangeSet getChangeSetOrThrow(Stack stack, String changeSetNameOrArn,
                                          String region, String accountId) {
        ChangeSet changeSet = findChangeSet(stack, changeSetNameOrArn, region, accountId);
        if (changeSet == null) {
            throw new AwsException("ChangeSetNotFoundException",
                    "ChangeSet [" + changeSetNameOrArn + "] does not exist", 400);
        }
        return changeSet;
    }

    private ChangeSet findChangeSet(Stack stack, String changeSetNameOrArn,
                                    String region, String accountId) {
        ChangeSet changeSet = stack.getChangeSets().get(
                resolveChangeSetName(changeSetNameOrArn, region, accountId));
        if (changeSet == null || (AwsArnUtils.isArn(changeSetNameOrArn)
                && !changeSetNameOrArn.equals(changeSet.getChangeSetId()))) {
            return null;
        }
        return changeSet;
    }

    /**
     * Reads the output a {@code Fn::GetStackOutput} names, as DescribeStacks does in the
     * referenced account and Region: the consuming stack's account, or the account of
     * {@code roleArn}, a role CloudFormation has to be able to assume, which
     * {@link GetStackOutputRoleAuthorizer} decides. The failures carry the messages AWS reports for
     * them: STS's or DescribeStacks' AccessDenied for the role, DescribeStacks' ValidationError for a
     * missing stack, and a template error for a missing output.
     */
    private String resolveStackOutput(String accountId, String stackName, String outputName,
                                      String region, String roleArn) {
        String partition = AwsRegions.partitionFor(region);
        String ownerAccount = roleArn == null ? accountId : stackOutputRoles.assume(roleArn, accountId, partition);
        // CloudFormation hands the stack name to DescribeStacks as written, a dynamic reference
        // included (it resolves none inside Fn::GetStackOutput), and DescribeStacks validates it.
        if (!STACK_NAME.matcher(stackName).matches()) {
            throw new AwsException("ValidationError", CloudFormationTemplateEngine.sdkErrorMessage(
                    "1 validation error detected: Value '" + stackName + "' at 'stackName' failed to satisfy"
                            + " constraint: Member must satisfy regular expression pattern: "
                            + STACK_NAME.pattern(),
                    "AmazonCloudFormation", 400, "ValidationError"), 400);
        }
        Stack referenced = resolveStack(stackName, region, ownerAccount);
        if (referenced == null) {
            throw new AwsException("ValidationError", CloudFormationTemplateEngine.sdkErrorMessage(
                    "Stack with id " + stackName + " does not exist", "AmazonCloudFormation", 400,
                    "ValidationError"), 400);
        }
        if (roleArn != null) {
            stackOutputRoles.requireDescribeStacks(roleArn, referenced.getStackId(), partition);
        }
        String value = referenced.outputsSnapshot().get(outputName);
        if (value == null) {
            throw new AwsException("ValidationError", "TemplateError: Fn::GetStackOutput references output "
                    + outputName + " from stack " + stackName
                    + ", but this output was not found. The output may have been deleted.", 400);
        }
        return value;
    }

    /**
     * ValidateTemplate's check of a template: one that is no template, the null values AWS refuses
     * there, the logical IDs it reads or its resources depend on without the template declaring
     * them, and a dependency cycle no condition opens. None needs a parameter value, so each is
     * refused as CreateStack refuses it.
     */
    public void validateTemplate(String templateBody, String templateUrl) {
        String resolvedBody = resolveTemplateBody(templateBody, templateUrl);
        if (resolvedBody == null) {
            return;
        }
        JsonNode template = requireValidTemplate(resolvedBody);
        JsonNode resources = resourcesCheckedAsSubmitted(template);
        if (resources != null) {
            requireDeclaredReadTargets(template, resources);
            // Reported with the reads above, unless a Transform left those to its macro.
            requireDefinedDependencies(resources);
            requireNoUnconditionalCycle(resources);
        }
    }

    /**
     * The checks ValidateTemplate, CreateStack, UpdateStack, CreateChangeSet, CreateStackSet and
     * UpdateStackSet make of a template before anything is created or kept: a body that is no
     * template ({@link #readTemplate}), then its null values ({@link #requireNoNullValues}).
     */
    JsonNode requireValidTemplate(String templateBody) {
        JsonNode template = readTemplate(templateBody);
        requireNoNullValues(template);
        return template;
    }

    /**
     * Refuses a template that holds a null value anywhere, as AWS does when ValidateTemplate,
     * CreateStack, UpdateStack or CreateChangeSet is requested, before anything is created
     * (measured, eu-west-1, 2026-10-20): ValidationError "[path] 'null' values are not allowed in
     * templates", naming the first null in document order. Below a resource's Properties the path
     * says Type where Properties would be, as AWS's does; a null Properties is named as it is.
     */
    private static void requireNoNullValues(JsonNode parsed) {
        if (parsed == null || parsed.isNull()) {
            // Measured: a template that is null as a whole ("null", "~") lacks its resources first.
            throw new AwsException("ValidationError",
                    "Template format error: At least one Resources member must be defined.", 400);
        }
        String path = firstNullPath(parsed, "", false);
        if (path != null) {
            throw new AwsException("ValidationError",
                    "[" + path + "] 'null' values are not allowed in templates", 400);
        }
    }

    private static String firstNullPath(JsonNode node, String path, boolean isResource) {
        if (node.isNull()) {
            return path;
        }
        if (node.isObject()) {
            boolean childIsResource = "/Resources".equals(path);
            for (Map.Entry<String, JsonNode> member : node.properties()) {
                String name = isResource && "Properties".equals(member.getKey()) && !member.getValue().isNull()
                        ? "Type" : member.getKey();
                String found = firstNullPath(member.getValue(), path + "/" + name, childIsResource);
                if (found != null) {
                    return found;
                }
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                String found = firstNullPath(node.get(i), path + "/" + i, false);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * The places AWS refuses {@code Fn::GetStackOutput} when the stack operation is requested,
     * before anything runs (measured, eu-west-1, 2026-10-04 and 2026-10-17): anywhere in the
     * Conditions section, inside an {@code Fn::ImportValue}, and in an output's
     * {@code Export.Name}, neither of which may depend on another stack. A nested stack's template
     * is checked when the child is created, and the child's resource fails with the same message.
     */
    private void validateGetStackOutputPlacement(String templateBody, Map<String, String> params,
                                                 String stackName, String stackId, String region,
                                                 String accountId) {
        JsonNode parsed;
        try {
            parsed = parseTemplate(templateBody);
        } catch (Exception e) {
            // As validateResourceDependencies: a template that does not parse fails where it is
            // processed, with the parser's error.
            LOG.debugv("Skipping Fn::GetStackOutput placement validation; template did not parse: {0}",
                    e.getMessage());
            return;
        }
        JsonNode template;
        try {
            // The rules hold for the template as processed: an AWS::Include fragment can carry it.
            template = mergeAwsIncludes(parsed, params, region, accountId, stackName, stackId);
        } catch (AwsException e) {
            // A fragment that cannot be read fails the operation as the transform does, where the
            // includes are processed; the request itself is not refused for it on AWS.
            LOG.debugv("Skipping Fn::GetStackOutput placement validation; an AWS::Include failed: {0}",
                    e.getMessage());
            return;
        }
        if (CloudFormationTemplateEngine.containsGetStackOutput(template.path("Conditions"))) {
            throw new AwsException("ValidationError",
                    "Template error: Cannot use Fn::GetStackOutput in Conditions.", 400);
        }
        if (template.findValues("Fn::ImportValue").stream()
                .anyMatch(CloudFormationTemplateEngine::containsGetStackOutput)) {
            throw new AwsException("ValidationError", "Template error: the attribute in Fn::ImportValue must not"
                    + " depend on any resources, imported values, or Fn::GetAZs", 400);
        }
        for (Map.Entry<String, JsonNode> output : template.path("Outputs").properties()) {
            if (CloudFormationTemplateEngine.containsGetStackOutput(output.getValue().path("Export").path("Name"))) {
                throw new AwsException("ValidationError", "Template format error: Output " + output.getKey()
                        + " is malformed.  The Name field of Export must not depend on any resources, imported"
                        + " values, or Fn::GetAZs.", 400);
            }
        }
        requireGetStackOutputArguments(template);
    }

    /**
     * Refuses a {@code Fn::GetStackOutput} without the map of parameters it takes, or without its
     * StackName or OutputName, when the stack operation is requested, with the messages AWS gives
     * (measured, eu-west-1, 2026-10-16). A value of the wrong type is DescribeStacks' to refuse.
     */
    private static void requireGetStackOutputArguments(JsonNode template) {
        for (JsonNode arguments : template.findValues("Fn::GetStackOutput")) {
            if (!arguments.isObject()) {
                throw new AwsException("ValidationError",
                        "TemplateError: Fn::GetStackOutput requires a map of named parameters", 400);
            }
            for (String required : List.of("StackName", "OutputName")) {
                if (!arguments.has(required)) {
                    throw new AwsException("ValidationError", "GetStackOutput: " + required + " is required", 400);
                }
            }
            // findValues does not look inside what it found; a parameter may hold another reference.
            requireGetStackOutputArguments(arguments);
        }
    }

    /**
     * Resolves a live stack by name or ARN. An ARN is a stack id and resolves only to the stack
     * carrying that exact id, never to a newer stack that reused the name.
     */
    private Stack resolveStack(String stackNameOrArn, String region) {
        return resolveStack(stackNameOrArn, region, currentAccount());
    }

    private Stack resolveStack(String stackNameOrArn, String region, String accountId) {
        // Try direct name lookup first (fast path)
        Stack stack = stacks.get(stackKey(accountId, stackNameOrArn, region));
        if (stack != null) {
            return stack;
        }

        // If input looks like an ARN, extract the stack name and retry
        if (AwsArnUtils.isArn(stackNameOrArn)) {
            try {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(stackNameOrArn);
                if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())) {
                    return null;
                }
            } catch (IllegalArgumentException e) {
                return null;
            }
            String extractedName = extractStackNameFromArn(stackNameOrArn);
            if (extractedName != null) {
                stack = stacks.get(stackKey(accountId, extractedName, region));
                // A stack id names one stack: a live stack that reused the name is a different
                // stack, so the id resolves to it only when the ids match.
                if (stack != null && stackNameOrArn.equals(stack.getStackId())) {
                    return stack;
                }
            }
            // Fallback: scan by stackId in case the ARN format is unexpected
            for (Stack s : stacks.values()) {
                if (accountId.equals(ownerAccount(s)) && stackNameOrArn.equals(s.getStackId())) {
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * Extracts the stack name from a CloudFormation stack ARN.
     * Expected format: {@code arn:aws:cloudformation:REGION:ACCOUNT:stack/STACK_NAME/UUID}
     */
    private static String extractStackNameFromArn(String arn) {
        try {
            // resource is "stack/<name>/<uuid>"; split on "/" to get the name
            String resource = AwsArnUtils.parse(arn).resource();
            if (!resource.startsWith("stack/")) {
                return null;
            }
            String afterStack = resource.substring("stack/".length());
            int slash = afterStack.indexOf('/');
            return slash > 0 ? afterStack.substring(0, slash) : afterStack;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private CreationOrder topologicalSort(JsonNode resources, Map<String, Boolean> conditions) {
        requireDefinedDependencies(resources);

        // A resource left unsorted is in a dependency cycle or depends on one, so no creation
        // order exists; AWS rejects such a template instead of creating it in an arbitrary order.
        CreationOrder order = creationOrder(resources, conditions);
        if (!order.circular().isEmpty()) {
            throw circularDependencyError(order.circular());
        }
        return order;
    }

    /**
     * Refuses a template whose resources depend on each other in a cycle no condition opens: one
     * of resources with no {@code Condition}, closed by {@code DependsOn} targets and by reads
     * outside every {@code Fn::If}. ValidateTemplate is given no parameter values to resolve the
     * conditions with, so any other cycle is left to the stack operations, which are given them.
     */
    private void requireNoUnconditionalCycle(JsonNode resources) {
        ObjectNode unconditional = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> entry : resources.properties()) {
            if (!entry.getValue().has("Condition")) {
                unconditional.set(entry.getKey(), withoutIfBranches(entry.getValue()));
            }
        }
        Set<String> circular = creationOrder(unconditional, Map.of()).circular();
        if (!circular.isEmpty()) {
            throw circularDependencyError(circular);
        }
    }

    private static AwsException circularDependencyError(Set<String> circular) {
        return new AwsException("ValidationError",
                "Circular dependency between resources: [" + String.join(", ", circular) + "]", 400);
    }

    private void requireDefinedDependencies(JsonNode resources) {
        Set<String> undefined = undefinedExplicitDependencies(resources);
        if (!undefined.isEmpty()) {
            throw unresolvedDependenciesError(undefined);
        }
    }

    /** The {@code DependsOn} targets that name no resource of the template, in the order it lists them. */
    private static Set<String> undefinedExplicitDependencies(JsonNode resources) {
        Set<String> undefined = new LinkedHashSet<>();
        for (JsonNode resource : resources) {
            collectExplicitDependencies(resource, undefined);
        }
        undefined.removeAll(resources.propertyNames());
        return undefined;
    }

    /**
     * Refuses a template whose resources read a logical ID it does not declare, whichever branch of
     * an {@code Fn::If} holds the read and whatever the resource's own condition: CloudFormation
     * checks the names before it evaluates anything. A {@code Ref} or a plain {@code Fn::Sub}
     * variable may name a resource, a parameter or a pseudo parameter and is reported with the
     * undefined {@code DependsOn} targets; an {@code Fn::GetAtt} and a {@code Fn::Sub} variable
     * with an attribute must name a resource, and each has its own error. Of {@code Outputs} only
     * the {@code Fn::GetAtt}s are checked, against the same rule. A macro may declare what the
     * submitted template only reads, so a template with a {@code Transform} is not checked.
     */
    private void requireDeclaredReadTargets(JsonNode template, JsonNode resources) {
        if (template.has("Transform")) {
            return;
        }
        Set<String> resourceIds = new HashSet<>(resources.propertyNames());
        Set<String> referable = new HashSet<>(resourceIds);
        JsonNode parameters = template.path("Parameters");
        if (parameters.isObject()) {
            referable.addAll(parameters.propertyNames());
        }
        Set<String> unresolved = undefinedExplicitDependencies(resources);
        Set<String> undefinedGetAtt = new LinkedHashSet<>();
        Set<String> invalidSubAttributes = new LinkedHashSet<>();
        for (JsonNode resource : resources) {
            visitResourceReads(resource.path("Properties"), null, true, (id, getAtt, subAttribute) -> {
                // An operand that is not a name is malformed, which the execution path reports.
                if (id == null || id.isBlank()) {
                    return;
                }
                if (getAtt != null) {
                    if (!resourceIds.contains(id)) {
                        undefinedGetAtt.add(id);
                    }
                } else if (subAttribute != null) {
                    if (!resourceIds.contains(id)) {
                        invalidSubAttributes.add(id + "." + subAttribute);
                    }
                } else if (!CloudFormationTemplateEngine.isPseudoParameter(id) && !referable.contains(id)) {
                    unresolved.add(id);
                }
            });
        }
        for (JsonNode output : template.path("Outputs")) {
            visitResourceReads(output, null, true, (id, getAtt, subAttribute) -> {
                if (getAtt != null && id != null && !id.isBlank() && !resourceIds.contains(id)) {
                    undefinedGetAtt.add(id);
                }
            });
        }
        if (!unresolved.isEmpty()) {
            throw unresolvedDependenciesError(unresolved);
        }
        if (!undefinedGetAtt.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Template error: instance of Fn::GetAtt references undefined resource "
                            + undefinedGetAtt.iterator().next(), 400);
        }
        if (!invalidSubAttributes.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Template error: instance of Fn::Sub references invalid resource attribute "
                            + invalidSubAttributes.iterator().next(), 400);
        }
    }

    /**
     * The template's resources, dependencies first, and those in a dependency cycle. Resources in or
     * depending on a cycle are still placed in {@code sorted}, each cycle after the cycles it depends
     * on, so every dependency outside a cycle keeps its order.
     */
    private record CreationOrder(List<String> sorted, Set<String> circular, Map<String, Set<String>> dependencies) {

        /**
         * The resource whose turn it is in the sorted order, or an opted-in one whose dependencies have
         * completed. Every other resource still starts after all those sorted before it, so a template
         * that names one by a plain string, which declares no dependency, keeps working.
         */
        String nextReady(Set<String> pending, Set<String> completed, Set<String> parallel) {
            String turn = sorted.stream().filter(id -> !completed.contains(id)).findFirst().orElse(null);
            for (String id : pending) {
                if (id.equals(turn) || (parallel.contains(id) && completed.containsAll(dependencies.get(id)))) {
                    return id;
                }
            }
            return null;
        }
    }

    private CreationOrder creationOrder(JsonNode resources, Map<String, Boolean> conditions) {
        Set<String> allIds = new LinkedHashSet<>();
        resources.propertyNames().iterator().forEachRemaining(allIds::add);

        Map<String, Set<String>> dependencies = new HashMap<>();
        Set<String> activeIds = new LinkedHashSet<>();
        for (String logicalId : allIds) {
            JsonNode resDef = resources.get(logicalId);
            String condition = JsonNodes.asText(resDef.path("Condition"), null);
            if (condition == null || conditions.getOrDefault(condition, false)) {
                activeIds.add(logicalId);
            }
            dependencies.put(logicalId, collectResourceDependencies(resDef, allIds, conditions));
        }

        // AWS rejects a template whose created resources depend on a resource excluded by a false
        // condition rather than silently skipping the dependent (verified against real
        // CloudFormation: CreateStack fails synchronously with "Unresolved resource dependencies").
        // Fn::If-guarded references are safe because collectDependencies only walks the selected
        // branch, so a false-branch reference is never recorded as a dependency.
        Set<String> unresolved = unresolvedConditionDependencies(activeIds, allIds, dependencies);
        if (!unresolved.isEmpty()) {
            throw unresolvedDependenciesError(unresolved);
        }
        dependencies.keySet().retainAll(activeIds);

        // Metadata orders the resources participating in this operation. A reference to an
        // inactive resource does not introduce another provisioning prerequisite.
        for (String id : activeIds) {
            collectDependencies(resources.path(id).path("Metadata"), activeIds, dependencies.get(id), conditions);
        }
        return orderByDependencies(resources, activeIds, dependencies);
    }

    private static CreationOrder orderByDependencies(JsonNode resources, Set<String> activeIds,
                                                    Map<String, Set<String>> dependencies) {
        Map<String, Integer> inDegree = new HashMap<>();
        for (String id : activeIds) {
            inDegree.put(id, 0);
        }
        for (var entry : dependencies.entrySet()) {
            for (String dep : entry.getValue()) {
                if (inDegree.containsKey(dep)) {
                    inDegree.put(entry.getKey(), inDegree.get(entry.getKey()) + 1);
                }
            }
        }

        // A wait condition is placed only once nothing else is ready. AWS starts it alongside the
        // resources that do not depend on it, so a resource that signals it, an instance whose
        // UserData names the handle, is created while it waits; the stack here must not wait out the
        // Timeout before creating that resource. Of
        // several ready wait conditions, one whose signaller is still to be placed goes last; see
        // nextWaitCondition.
        Deque<String> queue = new ArrayDeque<>();
        Deque<String> waitConditions = new ArrayDeque<>();
        Consumer<String> ready = id -> (isWaitCondition(resources.get(id)) ? waitConditions : queue).add(id);
        for (String id : activeIds) {
            if (inDegree.get(id) == 0) {
                ready.accept(id);
            }
        }

        List<String> sorted = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        while (!queue.isEmpty() || !waitConditions.isEmpty()) {
            String current = !queue.isEmpty() ? queue.poll()
                    : nextWaitCondition(waitConditions, resources, activeIds, placed, dependencies);
            sorted.add(current);
            placed.add(current);
            for (var entry : dependencies.entrySet()) {
                if (entry.getValue().contains(current)) {
                    int newDegree = inDegree.get(entry.getKey()) - 1;
                    inDegree.put(entry.getKey(), newDegree);
                    if (newDegree == 0) {
                        ready.accept(entry.getKey());
                    }
                }
            }
        }

        // Every resource left waits on another one left. Ordering their strongly connected
        // components dependencies first still respects every dependency outside a cycle; only the
        // components that are cycles themselves are circular.
        Set<String> circular = new LinkedHashSet<>();
        if (sorted.size() < activeIds.size()) {
            for (List<String> component : componentsDependenciesFirst(activeIds, placed, dependencies)) {
                sorted.addAll(component);
                String first = component.get(0);
                if (component.size() > 1 || dependencies.get(first).contains(first)) {
                    circular.addAll(component);
                }
            }
        }
        return new CreationOrder(sorted, circular, dependencies);
    }

    private static boolean isWaitCondition(JsonNode resourceDefinition) {
        return WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE.equals(
                JsonNodes.asText(resourceDefinition.path("Type"), null));
    }

    /**
     * Takes the ready wait condition to place next out of {@code ready}: the first whose handle no
     * resource still to be placed may signal, or the first when every one has such a resource. A
     * resource may signal a handle when it refers to the handle, directly or through another
     * resource, without depending on the wait condition. Such a resource is still to be placed only
     * because it depends on another wait condition, so that one goes first: AWS waits on both at
     * once, and the signaller of the first is created once the second completes.
     */
    private static String nextWaitCondition(Deque<String> ready, JsonNode resources, Set<String> activeIds,
                                            Set<String> placed, Map<String, Set<String>> dependencies) {
        if (ready.size() > 1) {
            Map<String, Set<String>> closures = new HashMap<>();
            for (String wait : ready) {
                if (!hasSignallerToPlace(wait, resources, activeIds, placed, dependencies, closures)) {
                    ready.remove(wait);
                    return wait;
                }
            }
        }
        return ready.poll();
    }

    private static boolean hasSignallerToPlace(String wait, JsonNode resources, Set<String> activeIds,
                                               Set<String> placed, Map<String, Set<String>> dependencies,
                                               Map<String, Set<String>> closures) {
        Set<String> handles = new HashSet<>();
        for (String dependency : dependencies.getOrDefault(wait, Set.of())) {
            if (WaitConditionCfnProvisioner.HANDLE_TYPE.equals(
                    JsonNodes.asText(resources.path(dependency).path("Type"), null))) {
                handles.add(dependency);
            }
        }
        for (String id : activeIds) {
            if (placed.contains(id) || id.equals(wait) || isWaitCondition(resources.get(id))) {
                continue;
            }
            Set<String> reached = dependencyClosure(id, dependencies, closures);
            if (!reached.contains(wait) && reached.stream().anyMatch(handles::contains)) {
                return true;
            }
        }
        return false;
    }

    // Every resource id depends on, directly or through others.
    private static Set<String> dependencyClosure(String id, Map<String, Set<String>> dependencies,
                                                 Map<String, Set<String>> closures) {
        Set<String> known = closures.get(id);
        if (known != null) {
            return known;
        }
        Set<String> reached = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>(dependencies.getOrDefault(id, Set.of()));
        while (!pending.isEmpty()) {
            String dependency = pending.pop();
            if (reached.add(dependency)) {
                pending.addAll(dependencies.getOrDefault(dependency, Set.of()));
            }
        }
        closures.put(id, reached);
        return reached;
    }

    /**
     * The strongly connected components of the resources not yet placed, each after every component
     * it depends on: Tarjan's algorithm completes a component only once those are complete. The
     * search keeps its own stack so a long dependency chain cannot exhaust the thread's.
     */
    private static List<List<String>> componentsDependenciesFirst(Set<String> activeIds, Set<String> placed,
                                                                  Map<String, Set<String>> dependencies) {
        Map<String, Integer> index = new HashMap<>();
        Map<String, Integer> lowLink = new HashMap<>();
        Deque<String> open = new ArrayDeque<>();
        Set<String> onOpen = new HashSet<>();
        List<List<String>> components = new ArrayList<>();
        Deque<Map.Entry<String, Iterator<String>>> path = new ArrayDeque<>();
        for (String root : activeIds) {
            if (placed.contains(root) || index.containsKey(root)) {
                continue;
            }
            String next = root;
            while (next != null || !path.isEmpty()) {
                if (next != null) {
                    index.put(next, index.size());
                    lowLink.put(next, index.get(next));
                    open.push(next);
                    onOpen.add(next);
                    path.push(Map.entry(next, dependencies.get(next).iterator()));
                    next = null;
                }
                String id = path.peek().getKey();
                Iterator<String> deps = path.peek().getValue();
                if (deps.hasNext()) {
                    String dep = deps.next();
                    if (!dependencies.containsKey(dep) || placed.contains(dep)) {
                        continue;
                    }
                    if (!index.containsKey(dep)) {
                        next = dep;
                    } else if (onOpen.contains(dep)) {
                        lowLink.merge(id, index.get(dep), Math::min);
                    }
                    continue;
                }
                path.pop();
                if (!path.isEmpty()) {
                    lowLink.merge(path.peek().getKey(), lowLink.get(id), Math::min);
                }
                if (lowLink.get(id).equals(index.get(id))) {
                    List<String> component = new ArrayList<>();
                    String member;
                    do {
                        member = open.pop();
                        onOpen.remove(member);
                        component.add(member);
                    } while (!member.equals(id));
                    components.add(component);
                }
            }
        }
        return components;
    }

    private static final Pattern SUB_VAR_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    /**
     * Collects the logical IDs this resource depends on, both through its {@code Properties}
     * (Ref/GetAtt/Fn::Sub, and the selected branch of Fn::If) and its explicit {@code DependsOn}.
     */
    private Set<String> collectResourceDependencies(JsonNode resDef, Set<String> allIds,
                                                    Map<String, Boolean> conditions) {
        Set<String> deps = new LinkedHashSet<>();
        collectDependencies(resDef.path("Properties"), allIds, deps, conditions);
        collectExplicitDependencies(resDef, deps);
        return deps;
    }

    private static void collectExplicitDependencies(JsonNode resDef, Set<String> deps) {
        JsonNode dependsOn = resDef.path("DependsOn");
        if (dependsOn.isString()) {
            deps.add(JsonNodes.asText(dependsOn));
        } else if (dependsOn.isArray()) {
            for (JsonNode d : dependsOn) {
                deps.add(JsonNodes.asText(d));
            }
        }
    }

    /**
     * Returns the logical IDs of resources that are excluded by a false condition yet are still
     * depended upon by a resource that will be created. An empty set means the dependency graph is
     * resolvable for the current condition values.
     */
    private Set<String> unresolvedConditionDependencies(Set<String> activeIds, Set<String> allIds,
                                                        Map<String, Set<String>> dependencies) {
        Set<String> unresolved = new LinkedHashSet<>();
        for (String logicalId : activeIds) {
            for (String dependency : dependencies.get(logicalId)) {
                if (allIds.contains(dependency) && !activeIds.contains(dependency)) {
                    unresolved.add(dependency);
                }
            }
        }
        return unresolved;
    }

    private AwsException unresolvedDependenciesError(Set<String> unresolved) {
        return new AwsException("ValidationError",
                "Template format error: Unresolved resource dependencies ["
                        + String.join(", ", unresolved)
                        + "] in the Resources block of the template", 400);
    }

    private void collectDependencies(JsonNode node, Set<String> allIds, Set<String> deps,
                                     Map<String, Boolean> conditions) {
        visitResourceReads(node, conditions, false, (id, getAtt, subAttribute) -> {
            if (allIds.contains(id)) {
                deps.add(id);
            }
        });
    }

    /**
     * Receives one read of a resource: the raw {@code Fn::GetAtt} node when the template reads an attribute that
     * way, so the engine's one attribute rule and its validation apply; the attribute text of a {@code Fn::Sub}
     * variable {@code Id.Attribute}; neither for a Ref and for a Sub variable without an attribute.
     */
    private interface ResourceReadVisitor {
        void read(String logicalId, JsonNode getAtt, String subAttribute);
    }

    /** Attribute matching also checks both branches of a condition that is not known. */
    private void visitResourceReads(JsonNode node, Map<String, Boolean> conditions, boolean bothIfUnknown,
                                    ResourceReadVisitor read) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (node.isObject()) {
            if (node.has("Ref")) {
                read.read(JsonNodes.asText(node.get("Ref")), null, null);
                return;
            }
            if (node.has("Fn::GetAtt")) {
                JsonNode getAtt = node.get("Fn::GetAtt");
                if (getAtt.isArray() && !getAtt.isEmpty()) {
                    read.read(JsonNodes.asText(getAtt.get(0)), getAtt, null);
                    // The attribute operand may itself be a Ref, which is a read of its own.
                    for (int i = 1; i < getAtt.size(); i++) {
                        visitResourceReads(getAtt.get(i), conditions, bothIfUnknown, read);
                    }
                } else {
                    read.read(JsonNodes.asText(getAtt).split("\\.", 2)[0], getAtt, null);
                }
                return;
            }
            if (node.has("Fn::If")) {
                JsonNode fnIf = node.get("Fn::If");
                if (fnIf.isArray() && fnIf.size() == 3) {
                    String name = JsonNodes.asText(fnIf.get(0));
                    if (bothIfUnknown && (conditions == null || !conditions.containsKey(name))) {
                        visitResourceReads(fnIf.get(1), conditions, true, read);
                    }
                    boolean condition = conditions != null && conditions.getOrDefault(name, false);
                    visitResourceReads(fnIf.get(condition ? 1 : 2), conditions, bothIfUnknown, read);
                    return;
                }
            }
            if (node.has("Fn::Sub")) {
                visitSubReads(node.get("Fn::Sub"), conditions, bothIfUnknown, read);
                return;
            }
        }
        node.forEach(child -> visitResourceReads(child, conditions, bothIfUnknown, read));
    }

    private void visitSubReads(JsonNode sub, Map<String, Boolean> conditions, boolean bothIfUnknown,
                              ResourceReadVisitor read) {
        String template;
        Set<String> explicitVars = new HashSet<>();

        if (sub.isString()) {
            template = sub.stringValue(null);
        } else if (sub.isArray() && sub.size() >= 1) {
            template = JsonNodes.asText(sub.get(0));
            if (sub.size() >= 2 && sub.get(1).isObject()) {
                sub.get(1).properties().iterator().forEachRemaining(entry -> {
                    explicitVars.add(entry.getKey());
                    visitResourceReads(entry.getValue(), conditions, bothIfUnknown, read);
                });
            }
        } else {
            return;
        }

        Matcher matcher = SUB_VAR_PATTERN.matcher(template);
        while (matcher.find()) {
            String varName = matcher.group(1);
            // ${!Name} is Fn::Sub's escape for a literal ${Name}, never a read.
            if (varName.startsWith("!") || CloudFormationTemplateEngine.isPseudoParameter(varName)
                    || explicitVars.contains(varName)) {
                continue;
            }
            int dot = varName.indexOf('.');
            String resourcePart = dot > 0 ? varName.substring(0, dot) : varName;
            read.read(resourcePart, null, dot > 0 ? varName.substring(dot + 1) : null);
        }
    }

    private record ResourceRead(String logicalId, String attribute, String evaluation) {
        String source() {
            return attribute == null ? "ResourceReference" : "ResourceAttribute";
        }

        String entity() {
            return attribute == null ? logicalId : logicalId + "." + attribute;
        }
    }

    private Set<ResourceRead> changedResourceReads(JsonNode node, Map<String, String> replacementStates,
                                                   Map<String, Set<String>> changedAttributes,
                                                   Map<String, Boolean> conditions,
                                                   CloudFormationTemplateEngine engine) {
        Set<ResourceRead> reads = new LinkedHashSet<>();
        if (!replacementStates.isEmpty()) {
            visitResourceReads(node, conditions, false, (id, getAtt, subAttribute) -> {
                String replacement = replacementStates.get(id);
                if (replacement != null) {
                    String name = readAttribute(getAtt, subAttribute, engine);
                    if (name == null || !name.isEmpty()) {
                        String evaluation = REPLACEMENT_TRUE.equals(replacement) ? "Static" : "Dynamic";
                        reads.add(new ResourceRead(id, name, evaluation));
                    }
                }
            });
        }
        if (!changedAttributes.isEmpty()) {
            visitResourceReads(node, conditions, true, (id, getAtt, subAttribute) -> {
                String name = readAttribute(getAtt, subAttribute, engine);
                if (name != null && changedAttributes.getOrDefault(id, Set.of()).contains(name)) {
                    String evaluation = REPLACEMENT_TRUE.equals(replacementStates.get(id)) ? "Static" : "Dynamic";
                    reads.add(new ResourceRead(id, name, evaluation));
                }
            });
        }
        return reads;
    }

    /** The attribute of a read by the engine's rule: null for a Ref, empty when a GetAtt names none. */
    private static String readAttribute(JsonNode getAtt, String subAttribute, CloudFormationTemplateEngine engine) {
        return getAtt != null ? engine.getAttAttributeName(getAtt) : subAttribute;
    }

    private Set<String> expectedChangedAttributes(String resourceType, JsonNode oldDef, JsonNode newDef) {
        Set<String> changedAttrs = new HashSet<>();
        if ("AWS::EC2::LaunchTemplate".equals(resourceType)) {
            changedAttrs.add("LatestVersionNumber");
        }
        JsonNode oldProps = oldDef != null ? oldDef.path("Properties") : null;
        JsonNode newProps = newDef != null ? newDef.path("Properties") : null;
        if (oldProps != null && newProps != null && oldProps.isObject() && newProps.isObject()) {
            newProps.propertyNames().iterator().forEachRemaining(field -> {
                if (!Objects.equals(newProps.get(field), oldProps.get(field))) {
                    changedAttrs.add(field);
                }
            });
        }
        return changedAttrs;
    }

    /**
     * Checks whether a template node references any changed attribute of targetLogicalId
     * (via Fn::GetAtt or Fn::Sub). Used to pull in dependent resources when a resource
     * is updated in-place with modified attributes (e.g. LatestVersionNumber of LaunchTemplate).
     */
    private boolean referencesAnyAttribute(JsonNode node, String targetLogicalId, Set<String> targetAttrNames,
                                           Map<String, Boolean> conditions, CloudFormationTemplateEngine engine) {
        boolean[] found = {false};
        visitResourceReads(node, conditions, true, (id, getAtt, subAttribute) -> {
            // The first match ends the check, as before: a GetAtt after it is not validated.
            if (found[0]) {
                return;
            }
            if (getAtt != null) {
                found[0] = engine.referencesGetAttAttribute(getAtt, targetLogicalId, targetAttrNames);
            } else if (subAttribute != null) {
                found[0] = targetLogicalId.equals(id) && targetAttrNames.contains(subAttribute);
            }
        });
        return found[0];
    }

    /** Whether a node reads any of the attributes given for each logical ID. */
    private boolean referencesAnyAttribute(JsonNode node, Map<String, Set<String>> targetAttrNames,
                                           Map<String, Boolean> conditions, CloudFormationTemplateEngine engine) {
        return targetAttrNames.entrySet().stream().anyMatch(target ->
                referencesAnyAttribute(node, target.getKey(), target.getValue(), conditions, engine));
    }

    private static String stackStorageKey(String stackName, String region) {
        return region + ":" + stackName;
    }

    private static String stackKey(String accountId, String stackName, String region) {
        return accountId + ":" + region + ":" + stackName;
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Stack stack : stacks.values()) {
            String arn = stack.getStackId();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "cloudformation:stack", "cloudformation",
                    parsed.region(), parsed.accountId(),
                    stack.getCreationTime() != null ? stack.getCreationTime() : Instant.now(),
                    stack.tagsSnapshot()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("cloudformation:stack", "cloudformation", true));
    }
}
