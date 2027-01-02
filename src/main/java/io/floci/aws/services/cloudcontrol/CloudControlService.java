package io.floci.aws.services.cloudcontrol;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.CreateAuthorization;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.Refusal;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.UpdateAuthorization;
import io.floci.aws.services.cloudformation.CfnCreateOnlyProperties;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRoutingRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.Bucket;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

@ApplicationScoped
public class CloudControlService {

    private static final Logger LOG = Logger.getLogger(CloudControlService.class);
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String CLEANUP_KEY_PREFIX = "cleanup/";

    private final S3Service s3Service;
    private final Ec2Service ec2Service;
    private final IamService iamService;
    private final ApiGatewayService apiGateway;
    private final CfnResourceDispatcher provisioner;
    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<PersistedRequest> requestStore;
    private final AccountAwareStorageBackend<PersistedCreatedResource> createdStore;
    /** How many finished request tokens to keep before evicting the oldest. */
    private static final int MAX_RETAINED_REQUESTS = 1000;
    /** "Resource operation requests expire after 7 days." */
    private static final long REQUEST_LIFETIME_MILLIS = Duration.ofDays(7).toMillis();
    private static final int MAX_NEXT_TOKEN_LENGTH = 2048;
    private static final String CANCEL_MESSAGE = "User Initialized the Cancellation";
    /** The newest request first, and those of one millisecond by their token. */
    private static final Comparator<PersistedRequest> NEWEST_FIRST =
            Comparator.comparingLong(PersistedRequest::createdAt).reversed()
                    .thenComparing(request -> request.event().requestToken());

    /** These deletes need create-time attributes. The identifier alone would silently do nothing. */
    private static final Set<String> ATTRIBUTE_BACKED_DELETES =
            Set.of("AWS::EKS::Nodegroup", "AWS::IAM::Policy");

    /** RequestToken → request. Cloud Control is async; clients poll by token. */
    private final Map<String, PersistedRequest> requests = new ConcurrentHashMap<>();
    /** Held to move a request between waiting, running, cancelled and finished. */
    private final Object requestLock = new Object();
    /** The requests a worker has begun, which a cancellation lets finish. Guarded by {@link #requestLock}. */
    private final Set<String> running = new HashSet<>();
    /** The token of the update or delete acting on a resource, by its key. Guarded by {@link #requestLock}. */
    private final Map<String, String> claims = new HashMap<>();
    private final SignedMarkers listMarkers = new SignedMarkers(MAX_NEXT_TOKEN_LENGTH);
    private final Clock clock;
    /** Token insertion order, so the map can be bounded without losing in-flight requests. */
    private final ConcurrentLinkedQueue<String> requestOrder =
            new ConcurrentLinkedQueue<>();
    /**
     * What CreateResource provisioned, keyed by region/type/identifier. Carries the attributes the
     * delete path needs and the model the read path returns for types outside {@link #listResources}.
     * Entries are dropped when the resource is deleted.
     */
    private final Map<String, CreatedResource> created = new ConcurrentHashMap<>();
    /** Owned partial creates survive request-token eviction until an explicit delete succeeds. */
    private final Map<String, PersistedRequest> partialCreates = new ConcurrentHashMap<>();
    /** For the constructors that take no {@link EmulatorConfig}; match its cloudcontrol defaults. */
    private static final int DEFAULT_WORKER_COUNT = 4;
    private static final int DEFAULT_QUEUE_CAPACITY = 64;

    /**
     * Bounded so a burst of CreateResource calls cannot grow the backlog without limit; a new create
     * that finds the queue full is refused with {@code ThrottlingException}, the async contract's
     * backpressure signal. Startup replay is exempt, see {@link #deferredReplay}.
     */
    private final ThreadPoolExecutor executor;

    /**
     * Replayed creates that did not fit {@link #executor}'s bounded queue during startup recovery.
     * Drained by {@link #drainDeferredReplay()} on a daemon thread: the request that constructs
     * Cloud Control must not wait on a provisioning task to free a slot, since provisioning can take
     * far longer than that request is willing to wait.
     */
    private final ConcurrentLinkedQueue<Runnable> deferredReplay = new ConcurrentLinkedQueue<>();
    /** Ensures only one drainer thread is handing {@link #deferredReplay} to the executor at a time. */
    private final AtomicBoolean replayDrainerRunning = new AtomicBoolean(false);
    /** The drainer thread, so {@link #shutdown()} can interrupt a blocked {@code put}. */
    private volatile Thread replayDrainer;
    /** How many replayed creates were parked because the worker queue was full at recovery time. */
    private final AtomicLong replayOverflowCount = new AtomicLong();

    /** Let interrupted workers save owned resources before the lifecycle observer flushes storage. */
    void onStop(@Observes(notifyObserver = Reception.IF_EXISTS) @Priority(1000) ShutdownEvent event) {
        shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Cloud Control create workers are still running at storage shutdown");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warnv(e, "Interrupted while stopping Cloud Control create workers");
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
        Thread drainer = replayDrainer;
        if (drainer != null) {
            drainer.interrupt();
        }
    }

    private void restorePersistedState() {
        for (AccountAwareStorageBackend.AccountEntry<PersistedCreatedResource> entry
                : createdStore.scanAllAccountEntries(key -> true)) {
            PersistedCreatedResource persisted = entry.value();
            String accountId = persisted.accountId() == null ? DEFAULT_ACCOUNT : persisted.accountId();
            created.put(createdKey(accountId, persisted.region(), persisted.typeName(), persisted.identifier()),
                    new CreatedResource(persisted.requestToken(), accountId,
                            persisted.attributes() == null ? Map.of() : Map.copyOf(persisted.attributes()),
                            persisted.model(), persisted.desiredState(), persisted.physicalId()));
        }
        List<AccountAwareStorageBackend.AccountEntry<PersistedRequest>> persistedRequests = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<PersistedRequest> entry
                : requestStore.scanAllAccountEntries(key -> true)) {
            if (entry.key().startsWith(CLEANUP_KEY_PREFIX)) {
                partialCreates.put(entry.value().event().requestToken(), entry.value());
            } else {
                persistedRequests.add(entry);
            }
        }
        persistedRequests.sort(Comparator.comparingLong(
                        (AccountAwareStorageBackend.AccountEntry<PersistedRequest> entry) -> entry.value().createdAt())
                .thenComparing(entry -> entry.value().event().requestToken()));
        for (AccountAwareStorageBackend.AccountEntry<PersistedRequest> entry : persistedRequests) {
            PersistedRequest persisted = entry.value();
            ProgressEvent event = persisted.event();
            String accountId = event.accountId() == null ? DEFAULT_ACCOUNT : event.accountId();
            ProgressEvent normalized = (event.accountId() == null
                    ? new ProgressEvent(event.typeName(), event.identifier(), event.requestToken(),
                    event.operation(), event.operationStatus(), event.statusMessage(),
                    event.resourceModel(), accountId) : event).at(persisted.createdAt());
            String requestToken = normalized.requestToken();
            CreatedResource recovered = created.values().stream()
                    .filter(resource -> requestToken.equals(resource.requestToken()))
                    .findFirst().orElse(null);
            boolean cancelling = "CANCEL_IN_PROGRESS".equals(normalized.operationStatus());
            if (recovered != null && normalized.unfinished()
                    && "CREATE".equals(normalized.operation())) {
                String identifier = created.entrySet().stream()
                        .filter(resource -> resource.getValue() == recovered)
                        .map(Map.Entry::getKey)
                        // account|region|type|identifier: the identifier is everything after the
                        // third separator, since a compound one holds separators of its own.
                        .map(key -> key.split("\\|", 4)[3])
                        .findFirst().orElse(normalized.identifier());
                normalized = new ProgressEvent(normalized.typeName(), identifier, normalized.requestToken(),
                        normalized.operation(), "SUCCESS", null, recovered.model(), accountId)
                        .at(persisted.createdAt());
                if (cancelling) {
                    normalized = normalized.cancelled("CANCEL_COMPLETE");
                }
                persistRequest(new PersistedRequest(normalized, persisted.region(), persisted.desiredStateJson(),
                        persisted.createdAt()));
            }
            requests.put(normalized.requestToken(), new PersistedRequest(normalized, persisted.region(),
                    persisted.desiredStateJson(), persisted.createdAt(), persisted.deleteAttributes()));
            requestOrder.add(normalized.requestToken());
            if ("CANCEL_IN_PROGRESS".equals(normalized.operationStatus())) {
                record(normalized.cancelled("CANCEL_COMPLETE"), attributesOf(persisted));
                continue;
            }
            if ("IN_PROGRESS".equals(normalized.operationStatus())
                    && ("CREATE".equals(normalized.operation()) || "UPDATE".equals(normalized.operation()))
                    && persisted.desiredStateJson() != null) {
                JsonNode props;
                try {
                    props = mapper.readTree(persisted.desiredStateJson());
                } catch (JacksonException e) {
                    record(normalized.failed("Persisted DesiredState is not valid JSON."), attributesOf(persisted));
                    continue;
                }
                if ("UPDATE".equals(normalized.operation())) {
                    synchronized (requestLock) {
                        claims.put(createdKey(accountId, persisted.region(), normalized.typeName(),
                                normalized.identifier()), requestToken);
                    }
                    submitUpdate(persisted.region(), normalized, props, true);
                } else {
                    submitCreate(persisted.region(), normalized, props, persisted.deleteAttributes(), true);
                }
            }
        }
        trimPersistedRequests();
    }

    private static Map<String, String> attributesOf(PersistedRequest request) {
        return request.deleteAttributes() == null ? Map.of() : request.deleteAttributes();
    }

    private void persistRequest(PersistedRequest persisted) {
        String accountId = persisted.event().accountId() == null ? DEFAULT_ACCOUNT : persisted.event().accountId();
        requestStore.putForAccount(accountId, persisted.event().requestToken(), persisted);
    }

    private void persistCreated(String accountId, String region, String typeName, String identifier,
                                CreatedResource resource) {
        createdStore.putForAccount(accountId, region + "|" + typeName + "|" + identifier,
                new PersistedCreatedResource(resource.requestToken(), accountId, region, typeName, identifier,
                        resource.attributes(), resource.model(), resource.desiredState(), resource.physicalId()));
    }

    private void removePersistedCreated(String accountId, String region, String typeName, String identifier) {
        createdStore.deleteForAccount(accountId, region + "|" + typeName + "|" + identifier);
    }

    /**
     * State of a resource this service provisioned. {@code desiredState} is what an update patches and
     * {@code physicalId} what the provisioner knows the resource by; both are null for a resource an earlier Floci
     * recorded.
     */
    private record CreatedResource(String requestToken, String accountId, Map<String, String> attributes,
                                   String model, String desiredState, String physicalId) {

        CreatedResource withAttributes(Map<String, String> kept) {
            return new CreatedResource(requestToken, accountId, kept, model, desiredState, physicalId);
        }
    }

    @RegisterForReflection
    record PersistedRequest(ProgressEvent event, String region, String desiredStateJson, long createdAt,
                            Map<String, String> deleteAttributes) {
        PersistedRequest(ProgressEvent event, String region, String desiredStateJson, long createdAt) {
            this(event, region, desiredStateJson, createdAt, null);
        }

        PersistedRequest(ProgressEvent event, String region, String desiredStateJson) {
            this(event, region, desiredStateJson, 0L);
        }
    }

    @RegisterForReflection
    record PersistedCreatedResource(String requestToken, String accountId, String region, String typeName,
                                            String identifier, Map<String, String> attributes,
                                            String model,
                                            @JsonInclude(JsonInclude.Include.NON_NULL) String desiredState,
                                            @JsonInclude(JsonInclude.Include.NON_NULL) String physicalId) {
        PersistedCreatedResource(String requestToken, String accountId, String region, String typeName,
                                 String identifier, Map<String, String> attributes, String model) {
            this(requestToken, accountId, region, typeName, identifier, attributes, model, null, null);
        }
    }

    private static String createdKey(String accountId, String region, String typeName, String identifier) {
        return accountId + "|" + region + "|" + typeName + "|" + identifier;
    }


    @Inject
    public CloudControlService(S3Service s3Service, Ec2Service ec2Service,
                               IamService iamService, CfnResourceDispatcher provisioner,
                               ObjectMapper mapper, StorageFactory storageFactory, EmulatorConfig config,
                               Clock clock, ApiGatewayService apiGateway) {
        this(s3Service, ec2Service, iamService, provisioner, mapper,
                storageFactory.create("cloudcontrol", "cloudcontrol-requests.json",
                        new TypeReference<Map<String, PersistedRequest>>() {}),
                storageFactory.create("cloudcontrol", "cloudcontrol-created.json",
                        new TypeReference<Map<String, PersistedCreatedResource>>() {}),
                config.services().cloudcontrol().createWorkerThreads(),
                config.services().cloudcontrol().createQueueCapacity(), clock, apiGateway);
    }

    public CloudControlService(S3Service s3Service, Ec2Service ec2Service,
                               IamService iamService, CfnResourceDispatcher provisioner,
                               ObjectMapper mapper) {
        this(s3Service, ec2Service, iamService, provisioner, mapper,
                AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT));
    }

    CloudControlService(S3Service s3Service, Ec2Service ec2Service,
                                IamService iamService, CfnResourceDispatcher provisioner,
                                ObjectMapper mapper,
                                AccountAwareStorageBackend<PersistedRequest> requestStore,
                                AccountAwareStorageBackend<PersistedCreatedResource> createdStore) {
        this(s3Service, ec2Service, iamService, provisioner, mapper, requestStore, createdStore,
                DEFAULT_WORKER_COUNT, DEFAULT_QUEUE_CAPACITY, Clock.systemUTC());
    }

    CloudControlService(S3Service s3Service, Ec2Service ec2Service,
                                IamService iamService, CfnResourceDispatcher provisioner,
                                ObjectMapper mapper,
                                AccountAwareStorageBackend<PersistedRequest> requestStore,
                                AccountAwareStorageBackend<PersistedCreatedResource> createdStore,
                                int workerCount, int queueCapacity, Clock clock) {
        this(s3Service, ec2Service, iamService, provisioner, mapper, requestStore, createdStore,
                workerCount, queueCapacity, clock, null);
    }

    private CloudControlService(S3Service s3Service, Ec2Service ec2Service,
                                IamService iamService, CfnResourceDispatcher provisioner,
                                ObjectMapper mapper,
                                AccountAwareStorageBackend<PersistedRequest> requestStore,
                                AccountAwareStorageBackend<PersistedCreatedResource> createdStore,
                                int workerCount, int queueCapacity, Clock clock, ApiGatewayService apiGateway) {
        this.apiGateway = apiGateway;
        this.s3Service = s3Service;
        this.ec2Service = ec2Service;
        this.iamService = iamService;
        this.provisioner = provisioner;
        this.mapper = mapper;
        this.requestStore = requestStore;
        this.createdStore = createdStore;
        this.clock = clock;
        AtomicInteger workerNumber = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                r -> {
                    Thread t = new Thread(r, "cloudcontrol-worker-" + workerNumber.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        restorePersistedState();
    }

    /**
     * Cloud Control {@code CreateResource}. Cloud Control is asynchronous: the call returns an
     * IN_PROGRESS ProgressEvent + a request token immediately, and provisioning runs in the
     * background. Clients poll {@link #requestStatus} until SUCCESS/FAILED. This matters because
     * some resources (e.g. an EC2 instance, which launches a container) take longer than a client's
     * synchronous-call deadline — a synchronous create would time out on the caller.
     */
    private boolean hasCreatedResourceForAnotherAccount(String region, String typeName,
                                                         String identifier, String accountId) {
        String suffix = "|" + region + "|" + typeName + "|" + identifier;
        return created.entrySet().stream()
                .anyMatch(entry -> entry.getKey().endsWith(suffix)
                        && !accountId.equals(entry.getValue().accountId()));
    }

    /** Compatibility entry point for direct callers without request account context. */
    public ProgressEvent createResource(String region, String typeName, String desiredStateJson) {
        return createResource(region, DEFAULT_ACCOUNT, typeName, desiredStateJson);
    }

    public ProgressEvent createResource(String region, String accountId, String typeName, String desiredStateJson) {
        return createResource(region, accountId, typeName, desiredStateJson, desiredState -> Optional.empty());
    }

    /**
     * {@link #createResource(String, String, String, String)}, with {@code authorization} deciding the call the
     * type's create handler makes for the desired state. A refused create is accepted as any other, ends FAILED and
     * makes nothing, since the handler is what the service it calls refuses.
     */
    ProgressEvent createResource(String region, String accountId, String typeName, String desiredStateJson,
                                 CreateAuthorization authorization) {
        // DesiredState is a required member of CreateResourceInput. Defaulting an absent one to an
        // empty object provisioned a resource the caller never described.
        if (desiredStateJson == null || desiredStateJson.isBlank()) {
            throw new AwsException("InvalidRequestException", "DesiredState is required.", 400);
        }
        JsonNode props;
        try {
            props = mapper.readTree(desiredStateJson);
        } catch (Exception e) {
            throw new AwsException("InvalidRequestException", "DesiredState is not valid JSON.", 400);
        }
        JsonNode named = authorization.named(props);
        Optional<Refusal> refusal = authorization.refusal(named);
        String token = UUID.randomUUID().toString();
        long now = clock.millis();
        ProgressEvent pending = new ProgressEvent(typeName, null, token, "CREATE", "IN_PROGRESS", null, null, accountId)
                .at(now);
        if (refusal.isPresent()) {
            record(region, pending.failed(CloudControlHandlerRefusals.createCode(),
                    CloudControlHandlerRefusals.deniedCreate(refusal.get().request().call(),
                            refusal.get().request().client(), refusal.get().message())));
            return pending;
        }
        PersistedRequest request = new PersistedRequest(pending, region, named.toString(), now);
        // Held until a worker's queue takes the create, so none is cancelled that a full queue then refuses.
        synchronized (requestLock) {
            persistRequest(request);
            remember(request);
            submitCreate(region, pending, named, null, false);
        }
        return pending;
    }

    private void submitCreate(String region, ProgressEvent pending, JsonNode props,
                              Map<String, String> interruptedAttributes, boolean replay) {
        String accountId = pending.accountId();
        String token = pending.requestToken();
        Runnable task = () -> RequestScopes.runAs(accountId, region, () -> {
            if (!begin(token)) {
                return;
            }
            ProgressEvent attempt = pending;
            if (interruptedAttributes != null && !interruptedAttributes.isEmpty()) {
                try {
                    provisioner.deleteStandalone(pending.typeName(), pending.identifier(), region, interruptedAttributes);
                } catch (Exception e) {
                    recordFailure(pending, "Could not clean up the interrupted create: " + e.getMessage(),
                            interruptedAttributes);
                    return;
                }
                attempt = pending.withIdentifier(null);
                if (!continueAfterCleanup(attempt)) {
                    return;
                }
            }
            if (!executor.isShutdown()) {
                provisionCreate(region, attempt, props);
            }
        });
        submit(pending, task, replay);
    }

    /** Hands a request's work to a worker, or refuses the request when no more can wait for one. */
    private void submit(ProgressEvent pending, Runnable task, boolean replay) {
        String accountId = pending.accountId();
        String token = pending.requestToken();
        try {
            executor.submit(task);
        } catch (RejectedExecutionException e) {
            if (replay) {
                // Startup replay is already-accepted, already-persisted work, so it must never be
                // dropped or failed for being unable to reach the queue. Park it and let the drainer
                // hand it to the executor once a slot frees; a blocking put here would block the
                // request that constructs Cloud Control for as long as provisioning takes.
                replayOverflowCount.incrementAndGet();
                deferredReplay.add(task);
                startReplayDrainer();
                return;
            }
            // The queue is full. Drop the pending token so it is not left unfulfillable and report
            // the async API's backpressure error rather than leaking a raw 500.
            forget(accountId, token);
            throw new AwsException("ThrottlingException",
                    "Cloud Control is at capacity; retry the request.", 400);
        }
    }

    /** Drops a request no worker will run. */
    private void forget(String accountId, String token) {
        release(token);
        requests.remove(token);
        requestOrder.remove(token);
        requestStore.deleteForAccount(accountId == null ? DEFAULT_ACCOUNT : accountId, token);
    }

    /**
     * Cloud Control {@code UpdateResource}: {@code patchDocument} is applied to the desired state the resource has,
     * and a worker then takes the resource to the result. As in AWS, a patch that cannot be carried out is refused at
     * once, a failure of the type's handler ends the request FAILED, and what the handler had changed is not rolled
     * back.
     *
     * <p>Only a resource {@code CreateResource} made can be updated: the provisioner is given every property, and Floci
     * does not know all of those of a resource made another way.
     */
    ProgressEvent updateResource(String region, String accountId, String typeName, String identifier,
                                 String patchDocument, UpdateAuthorization authorization) {
        requireUpdatable(typeName);
        CloudControlPatch patch = CloudControlPatch.parse(patchDocument);
        String key = createdKey(accountId, region, typeName, identifier);
        CreatedResource state = created.get(key);
        String reported = requireHeld(region, accountId, typeName, identifier, state);
        ObjectNode before = (ObjectNode) mapper.readTree(state.desiredState());
        ObjectNode after = patch.desiredState(typeName, before,
                (ObjectNode) mapper.readTree(reported));
        Optional<Refusal> refusal = authorization.refusal(modelOf(state), before, after);
        String token = UUID.randomUUID().toString();
        long now = clock.millis();
        ProgressEvent pending = new ProgressEvent(typeName, identifier, token, "UPDATE", "IN_PROGRESS", null, null,
                accountId).at(now);
        synchronized (requestLock) {
            claim(key, identifier, token);
            boolean accepted = false;
            try {
                if (created.get(key) != state) {
                    // Another request changed or deleted the resource since the patch was applied to it.
                    throw concurrentOperation(identifier, null);
                }
                if (refusal.isPresent()) {
                    release(token);
                    record(region, pending.failed(CloudControlHandlerRefusals.failedCallCode(),
                            CloudControlHandlerRefusals.failedCall(refusal.get().request().call())));
                } else {
                    PersistedRequest request = new PersistedRequest(pending, region, after.toString(), now);
                    persistRequest(request);
                    remember(request);
                    submitUpdate(region, pending, after, false);
                }
                accepted = true;
            } finally {
                if (!accepted) {
                    forget(accountId, token);
                }
            }
        }
        return pending.withModel(submittedModel(typeName, identifier, after));
    }

    private void requireUpdatable(String typeName) {
        boolean published = CfnHandlerPermissions.isPublished(typeName);
        if (published && CfnHandlerPermissions.of(typeName, Handler.UPDATE).isEmpty()) {
            throw new AwsException("UnsupportedActionException",
                    "Resource type " + typeName + " does not support UPDATE action", 400);
        }
        if (!provisioner.provisions(typeName)) {
            throw published
                    ? new AwsException("UnsupportedActionException",
                            "UpdateResource is not supported for resource type " + typeName + ".", 400)
                    : new AwsException("TypeNotFoundException", "The type '" + typeName + "' cannot be found.", 400);
        }
    }

    /** The model of a resource whose desired state Floci holds, as a read reports it. */
    private String requireHeld(String region, String accountId, String typeName, String identifier,
                               CreatedResource state) {
        List<ResourceDescription> listed = RequestScopes.callAs(accountId, () -> resourcesForType(region, typeName));
        String reported = listed == null ? (state == null ? null : state.model())
                : listed.stream().filter(resource -> identifier.equals(resource.identifier()))
                        .map(ResourceDescription::properties).findFirst().orElse(null);
        if (reported == null) {
            throw CloudControlHandlerRefusals.notFound(typeName, identifier);
        }
        if (state == null || state.desiredState() == null || !mapper.readTree(state.desiredState()).isObject()) {
            throw new AwsException("UnsupportedActionException", "UpdateResource is not supported for " + identifier
                    + ": Floci holds no desired state for a resource that CreateResource did not make.", 400);
        }
        return reported;
    }

    /** Takes the resource for the request {@code token}, "one resource operation at a time". */
    private void claim(String key, String identifier, String token) {
        synchronized (requestLock) {
            String holding = claims.putIfAbsent(key, token);
            if (holding != null) {
                throw concurrentOperation(identifier, holding);
            }
        }
    }

    private void release(String token) {
        synchronized (requestLock) {
            claims.values().remove(token);
        }
    }

    private static AwsException concurrentOperation(String identifier, String holding) {
        return new AwsException("ConcurrentOperationException", "Concurrent operation found for resource " + identifier
                + (holding == null ? "" : " with RequestToken " + holding), 400);
    }

    /**
     * The model an update asks for, as its first event reports it: the desired state without what no read reports, and
     * with the identifier where it is one property the desired state leaves out.
     */
    private String submittedModel(String typeName, String identifier, ObjectNode desiredState) {
        CfnUpdateRules rules = CfnUpdateRules.of(typeName);
        ObjectNode model = desiredState.deepCopy();
        rules.writeOnly().forEach(property -> CfnCreateOnlyProperties.removeAt(property, model));
        if (rules.primaryIdentifier().size() == 1 && !rules.primaryIdentifier().getFirst().contains("/")
                && !model.has(rules.primaryIdentifier().getFirst())) {
            model.put(rules.primaryIdentifier().getFirst(), identifier);
        }
        return propertiesString(model);
    }

    private void submitUpdate(String region, ProgressEvent pending, JsonNode desiredState, boolean replay) {
        submit(pending, () -> RequestScopes.runAs(pending.accountId(), region, () -> {
            if (begin(pending.requestToken()) && !executor.isShutdown()) {
                provisionUpdate(region, pending, desiredState);
            }
        }), replay);
    }

    private void provisionUpdate(String region, ProgressEvent pending, JsonNode desiredState) {
        String typeName = pending.typeName();
        String accountId = pending.accountId();
        String key = createdKey(accountId, region, typeName, pending.identifier());
        CreatedResource state = created.get(key);
        try {
            if (state == null || state.desiredState() == null) {
                recordFailure(pending, "Resource of type '" + typeName + "' with identifier '" + pending.identifier()
                        + "' was not found.", Map.of());
                return;
            }
            JsonNode before = mapper.readTree(state.desiredState());
            String identifier = pending.identifier();
            if (!before.equals(desiredState)) {
                StackResource resource = provisioner.updateStandalone(typeName, desiredState, before, region, accountId,
                        state.physicalId(), state.attributes());
                Map<String, String> attributes = Map.copyOf(resource.getAttributes());
                if ("CREATE_FAILED".equals(resource.getStatus())) {
                    keep(region, typeName, identifier, state.withAttributes(attributes));
                    recordFailure(pending, resource.getStatusReason(), Map.of());
                    return;
                }
                identifier = identifierOf(typeName, resource.getPhysicalId(), desiredState);
                keep(region, typeName, identifier, new CreatedResource(state.requestToken(), accountId, attributes,
                        resourceModel(region, typeName, resource, desiredState),
                        desiredState.toString(), resource.getPhysicalId()));
                if (!identifier.equals(pending.identifier())) {
                    created.remove(key);
                    removePersistedCreated(accountId, region, typeName, pending.identifier());
                }
            }
            settle(new ProgressEvent(typeName, identifier, pending.requestToken(), "UPDATE", "SUCCESS", null, null,
                    accountId), Map.of());
        } catch (Exception e) {
            recordFailure(pending, e.getMessage() == null ? e.toString() : e.getMessage(), Map.of());
        }
    }

    private void keep(String region, String typeName, String identifier, CreatedResource resource) {
        created.put(createdKey(resource.accountId(), region, typeName, identifier), resource);
        persistCreated(resource.accountId(), region, typeName, identifier, resource);
    }

    /** Whether a worker may run the request, which it may not once the request was cancelled while it waited. */
    private boolean begin(String token) {
        synchronized (requestLock) {
            return "IN_PROGRESS".equals(statusOf(token)) && running.add(token);
        }
    }

    /**
     * Records that nothing is left of the attempt a restart interrupted. A create cancelled during that cleanup ends
     * here, before anything is made again.
     */
    private boolean continueAfterCleanup(ProgressEvent attempt) {
        synchronized (requestLock) {
            if (cancelling(attempt.requestToken())) {
                settle(attempt, Map.of());
                return false;
            }
            record(attempt);
            return true;
        }
    }

    /** Records how a running request ended, as cancelled when it was cancelled meanwhile. */
    private void settle(ProgressEvent outcome, Map<String, String> deleteAttributes) {
        synchronized (requestLock) {
            ProgressEvent settled = cancelling(outcome.requestToken())
                    ? outcome.cancelled("CANCEL_COMPLETE") : outcome;
            record(settled, deleteAttributes);
            running.remove(outcome.requestToken());
            release(outcome.requestToken());
        }
    }

    private boolean cancelling(String token) {
        return "CANCEL_IN_PROGRESS".equals(statusOf(token));
    }

    private String statusOf(String token) {
        PersistedRequest request = requests.get(token);
        return request == null ? null : request.event().operationStatus();
    }

    private void provisionCreate(String region, ProgressEvent pending, JsonNode props) {
        String typeName = pending.typeName();
        String accountId = pending.accountId();
        try {
            StackResource resource = provisioner.provisionStandalone(typeName, props, region, accountId);
            if (resource != null && "CREATE_FAILED".equals(resource.getStatus())) {
                recordProvisioningFailure(pending, resource, props);
            } else if (resource == null || resource.getPhysicalId() == null) {
                recordFailure(pending, "CreateResource is not supported for " + typeName + ".", Map.of());
            } else {
                String identifier = identifierOf(typeName, resource.getPhysicalId(), props);
                String model = resourceModel(region, typeName, resource, props);
                keep(region, typeName, identifier, new CreatedResource(pending.requestToken(), accountId,
                        resource.getAttributes() == null ? Map.of() : Map.copyOf(resource.getAttributes()), model,
                        props.toString(), resource.getPhysicalId()));
                settle(new ProgressEvent(typeName, identifier, pending.requestToken(),
                        "CREATE", "SUCCESS", null, model, accountId), Map.of());
            }
        } catch (Exception e) {
            recordFailure(pending, e.getMessage() == null ? e.toString() : e.getMessage(), Map.of());
        }
    }

    private void recordProvisioningFailure(ProgressEvent pending, StackResource resource, JsonNode props) {
        Map<String, String> attributes = resource.getAttributes();
        if (resource.getPhysicalId() == null || attributes == null
                || !"true".equals(attributes.get(CfnRollback.ROLLBACK_OWNED_ATTR))) {
            recordFailure(pending, resource.getStatusReason(), Map.of());
            return;
        }
        String identifier = identifierOf(pending.typeName(), resource.getPhysicalId(), props);
        recordFailure(pending.withIdentifier(identifier), resource.getStatusReason(), Map.copyOf(attributes));
    }

    /**
     * Records a create or an update as FAILED, unless Cloud Control is shutting down. Shutdown interrupts in-flight
     * provisioning, so a failure then is the shutdown's, not the request's: the request stays
     * persisted as IN_PROGRESS and replays on the next start, like a request still in the queue. A
     * cancelled one has nothing to replay, so it ends here either way.
     */
    private void recordFailure(ProgressEvent pending, String message, Map<String, String> deleteAttributes) {
        // A worker interrupted by the shutdown may need a file channel to persist its state.
        boolean interrupted = executor.isShutdown() && Thread.interrupted();
        try {
            synchronized (requestLock) {
                if (!executor.isShutdown() || cancelling(pending.requestToken())) {
                    settle(pending.failed(message), deleteAttributes);
                } else if (!deleteAttributes.isEmpty()) {
                    record(pending, deleteAttributes);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Starts the single replay drainer if one is not already running. Concurrent parks are safe:
     * only the thread that flips {@link #replayDrainerRunning} from false to true spawns a drainer.
     */
    private void startReplayDrainer() {
        if (replayDrainerRunning.compareAndSet(false, true)) {
            Thread drainer = new Thread(this::drainDeferredReplay, "cloudcontrol-replay-drainer");
            drainer.setDaemon(true);
            replayDrainer = drainer;
            drainer.start();
        }
    }

    /**
     * Hands parked replay tasks to {@link #executor} as slots free. {@code put} blocks only this
     * daemon thread, so the constructing thread has already returned. The drainer exits once the
     * backlog is empty, but re-checks after clearing the running flag so a task parked in that window
     * is not stranded. It also exits on shutdown: an interrupted {@code put} re-parks its task, and
     * every parked task stays persisted and replays on the next start.
     *
     * <p>Putting straight into the queue skips {@code execute}'s worker start, which is safe here: a
     * task is only parked after a rejection, and with core size equal to max size a rejection means
     * every worker thread is already running.
     */
    private void drainDeferredReplay() {
        while (!executor.isShutdown()) {
            Runnable next = deferredReplay.poll();
            if (next == null) {
                replayDrainerRunning.set(false);
                if (deferredReplay.isEmpty() || !replayDrainerRunning.compareAndSet(false, true)) {
                    return;
                }
                continue;
            }
            try {
                executor.getQueue().put(next);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                deferredReplay.add(next);
                replayDrainerRunning.set(false);
                return;
            }
        }
        replayDrainerRunning.set(false);
    }

    /** Number of replayed creates parked because the worker queue was full at recovery time. */
    long replayOverflowCount() {
        return replayOverflowCount.get();
    }

    /** The replay drainer thread, or null if recovery never overflowed the worker queue. */
    Thread replayDrainer() {
        return replayDrainer;
    }

    /** Waits for the workers to finish after {@link #shutdown()}; true once they all have. */
    boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return executor.awaitTermination(timeout, unit);
    }

    /**
     * The created resource's state, as Cloud Control returns in a ProgressEvent's ResourceModel —
     * clients read it to resolve references (e.g. a subnet's SubnetId) without a second call. Prefer
     * the read side (which carries the schema property names); fall back to the desired state echoed
     * with the primary identifier, which is what dependents key on.
     */
    private String resourceModel(String region, String typeName, StackResource resource, JsonNode desiredState) {
        String physicalId = resource.getPhysicalId();
        try {
            List<ResourceDescription> listed = resourcesForType(region, typeName);
            if (listed != null) {
                for (ResourceDescription d : listed) {
                    if (physicalId.equals(d.identifier())) {
                        return d.properties();
                    }
                }
            }
        } catch (Exception ignored) {
            // fall through to the desired-state echo
        }
        ObjectNode model = desiredState != null && desiredState.isObject()
                ? ((ObjectNode) desiredState).deepCopy() : mapper.createObjectNode();
        if ("AWS::IAM::ServiceLinkedRole".equals(typeName)) {
            // The registry marks both creation inputs as write-only.
            model.remove(List.of("AWSServiceName", "CustomSuffix"));
        }
        if (ApiGatewayRoutingRuleCfnProvisioner.TYPE.equals(typeName)) {
            model.put("RoutingRuleId", resource.getAttributes().get("RoutingRuleId"));
        }
        // A policy template's physical id is <PolicyStoreId>|<PolicyTemplateId>; its model names the template alone.
        int separator = physicalId.indexOf('|');
        // A namespace is identified by two of its own properties, which the desired state already names.
        if (!"AWS::S3Tables::Namespace".equals(typeName)) {
            model.put(primaryIdentifierField(typeName),
                    "AWS::VerifiedPermissions::PolicyTemplate".equals(typeName) && separator >= 0
                            ? physicalId.substring(separator + 1) : physicalId);
        }
        return propertiesString(model);
    }

    /**
     * The identifier Cloud Control hands out for a created resource: the type's primary identifier,
     * which for most types is the physical id. A compound one joins its parts with {@code |}, as
     * Cloud Control does; an {@code AWS::ApiGatewayV2::ApiMapping} is {@code <ApiMappingId>|<DomainName>}
     * and an {@code AWS::VerifiedPermissions::Policy} {@code <PolicyId>|<PolicyStoreId>}, where
     * CloudFormation's {@code Ref} is the bare id.
     */
    private static String identifierOf(String typeName, String physicalId, JsonNode desiredState) {
        if ("AWS::ApiGatewayV2::ApiMapping".equals(typeName) && desiredState != null
                && desiredState.path("DomainName").isString()) {
            return physicalId + "|" + JsonNodes.asText(desiredState.path("DomainName"));
        }
        if ("AWS::VerifiedPermissions::Policy".equals(typeName) && desiredState != null
                && desiredState.path("PolicyStoreId").isString()) {
            return physicalId + "|" + JsonNodes.asText(desiredState.path("PolicyStoreId"));
        }
        return physicalId;
    }

    /** The read-only primary identifier property name for the common EC2/IAM types. */
    private static String primaryIdentifierField(String typeName) {
        return switch (typeName) {
            case "AWS::EC2::VPC" -> "VpcId";
            case "AWS::EC2::Subnet" -> "SubnetId";
            case "AWS::EC2::SecurityGroup" -> "GroupId";
            case "AWS::EC2::Instance" -> "InstanceId";
            case "AWS::EC2::InternetGateway" -> "InternetGatewayId";
            case "AWS::EC2::RouteTable" -> "RouteTableId";
            case "AWS::EC2::LaunchTemplate" -> "LaunchTemplateId";
            case "AWS::IAM::ServiceLinkedRole" -> "RoleName";
            case "AWS::ApiGatewayV2::ApiMapping" -> "ApiMappingId";
            case ApiGatewayRoutingRuleCfnProvisioner.TYPE -> "RoutingRuleArn";
            case "AWS::VerifiedPermissions::PolicyStore" -> "PolicyStoreId";
            case "AWS::VerifiedPermissions::PolicyTemplate" -> "PolicyTemplateId";
            case "AWS::VerifiedPermissions::Policy" -> "PolicyId";
            case "AWS::S3Tables::TableBucket" -> "TableBucketARN";
            case "AWS::ECR::RegistryScanningConfiguration", "AWS::ECR::ReplicationConfiguration" -> "RegistryId";
            case "AWS::ECR::PullTimeUpdateExclusion" -> "PrincipalArn";
            default -> "Id";
        };
    }

    /** Compatibility entry point for direct callers without request account context. */
    public ProgressEvent deleteResource(String region, String typeName, String identifier) {
        return deleteResource(region, DEFAULT_ACCOUNT, typeName, identifier);
    }

    /** Cloud Control {@code DeleteResource}. Deletes are quick, so this stays synchronous. */
    public ProgressEvent deleteResource(String region, String accountId, String typeName, String identifier) {
        return deleteResource(region, accountId, typeName, identifier, model -> Optional.empty());
    }

    /**
     * {@link #deleteResource(String, String, String, String)}, with {@code authorization} deciding the call the
     * type's delete handler makes, given the model the resource was created with, or null when Cloud Control holds
     * none. A refused delete ends FAILED and leaves the resource as it is.
     */
    ProgressEvent deleteResource(String region, String accountId, String typeName, String identifier,
                                 Function<JsonNode, Optional<Refusal>> authorization) {
        String token = UUID.randomUUID().toString();
        claim(createdKey(accountId, region, typeName, identifier), identifier, token);
        try {
            return deleteClaimed(region, accountId, typeName, identifier, token, authorization);
        } finally {
            release(token);
        }
    }

    private ProgressEvent deleteClaimed(String region, String accountId, String typeName, String identifier,
                                        String token, Function<JsonNode, Optional<Refusal>> authorization) {
        String key = createdKey(accountId, region, typeName, identifier);
        CreatedResource state = created.get(key);
        Optional<Refusal> refusal = authorization.apply(modelOf(state));
        if (refusal.isPresent()) {
            return record(region, new ProgressEvent(typeName, identifier, token, "DELETE",
                    "IN_PROGRESS", null, null, accountId)
                    .failed(CloudControlHandlerRefusals.failedCallCode(),
                            CloudControlHandlerRefusals.failedCall(refusal.get().request().call())));
        }
        Map<String, String> attributes = state == null ? Map.of() : state.attributes();
        List<PersistedRequest> matching = partialCreates.values().stream()
                .filter(request -> region.equals(request.region()) && typeName.equals(request.event().typeName())
                        && identifier.equals(request.event().identifier()))
                .toList();
        List<PersistedRequest> owned = matching.stream()
                .filter(request -> accountId.equals(request.event().accountId())).toList();
        if (state == null && owned.isEmpty() && (!matching.isEmpty()
                || hasCreatedResourceForAnotherAccount(region, typeName, identifier, accountId))) {
            return record(region, new ProgressEvent(typeName, identifier, token,
                    "DELETE", "FAILED", "Resource belongs to another account.", null, accountId));
        }
        boolean custom = typeName != null
                && (typeName.startsWith("Custom::") || "AWS::CloudFormation::CustomResource".equals(typeName));
        boolean deleteFromCreatedStateOrIdentifier = state != null || owned.isEmpty();
        if (deleteFromCreatedStateOrIdentifier && attributes.isEmpty()
                && (custom || ATTRIBUTE_BACKED_DELETES.contains(typeName))) {
            // The delete would no-op. Reporting SUCCESS over a resource that is still there is the
            // worse failure, so surface it instead.
            return record(region, new ProgressEvent(typeName, identifier, token,
                    "DELETE", "FAILED",
                    "DeleteResource for " + typeName + " needs create-time state that Cloud Control does "
                    + "not hold for " + identifier + ".", null, accountId));
        }

        for (PersistedRequest partial : owned) {
            RequestScopes.runAs(accountId, region,
                    () -> provisioner.deleteStandalone(typeName, identifier, region, partial.deleteAttributes()));
            String createToken = partial.event().requestToken();
            requestStore.deleteForAccount(accountId, CLEANUP_KEY_PREFIX + createToken);
            partialCreates.remove(createToken);
        }
        if (deleteFromCreatedStateOrIdentifier) {
            RequestScopes.runAs(accountId, region,
                    () -> provisioner.deleteStandalone(typeName, identifier, region, attributes));
            created.remove(key);
            removePersistedCreated(accountId, region, typeName, identifier);
        }
        return record(region, new ProgressEvent(typeName, identifier,
                token, "DELETE", "SUCCESS", null, null, accountId));
    }

    private JsonNode modelOf(CreatedResource state) {
        return state == null || state.model() == null ? null : mapper.readTree(state.model());
    }

    /** Compatibility entry point for direct callers without request account context. */
    public ProgressEvent requestStatus(String requestToken) {
        return requestStatus(DEFAULT_ACCOUNT, requestToken);
    }

    /** Compatibility entry point for direct callers without a region, which finds the token in any. */
    public ProgressEvent requestStatus(String accountId, String requestToken) {
        return requestStatus(null, accountId, requestToken);
    }

    /** Cloud Control {@code GetResourceRequestStatus}. */
    public ProgressEvent requestStatus(String region, String accountId, String requestToken) {
        return trackedRequest(region, accountId, requestToken).event();
    }

    private PersistedRequest trackedRequest(String region, String accountId, String requestToken) {
        dropExpiredRequests();
        PersistedRequest request = requests.get(requestToken);
        if (request == null || !accountId.equals(request.event().accountId()) || expired(request)
                || (region != null && request.region() != null && !region.equals(request.region()))) {
            throw new AwsException("RequestTokenNotFoundException",
                    "Request with token " + requestToken + " was not found", 400);
        }
        return request;
    }

    private boolean expired(PersistedRequest request) {
        return !request.event().unfinished() && clock.millis() - request.createdAt() >= REQUEST_LIFETIME_MILLIS;
    }

    /**
     * Cloud Control {@code CancelResourceRequest}. A create or update still waiting for a worker is cancelled at once
     * and makes nothing. One a worker is running cannot be interrupted safely, so it is CANCEL_IN_PROGRESS until the
     * call to the service returns, then CANCEL_COMPLETE, and what that call made stays, as nothing is rolled back.
     */
    ProgressEvent cancelRequest(String region, String accountId, String requestToken) {
        synchronized (requestLock) {
            PersistedRequest request = trackedRequest(region, accountId, requestToken);
            ProgressEvent event = request.event();
            return switch (event.operationStatus()) {
                case "CANCEL_IN_PROGRESS", "CANCEL_COMPLETE" -> event;
                case "IN_PROGRESS" -> {
                    boolean begun = running.contains(requestToken);
                    if (!begun) {
                        release(requestToken);
                    }
                    yield record(event.cancelled(begun ? "CANCEL_IN_PROGRESS" : "CANCEL_COMPLETE"),
                            attributesOf(request));
                }
                default -> throw new AwsException("ValidationException",
                        "Request " + requestToken + " is already in status " + event.operationStatus(), 400);
            };
        }
    }

    /**
     * One page of Cloud Control {@code ListResourceRequests}, the newest request first. An empty set of operations or
     * statuses keeps every one.
     */
    RequestPage listRequests(String region, String accountId, Set<String> operations, Set<String> statuses,
                             int maxResults, String nextToken) {
        dropExpiredRequests();
        String scope = String.join("|", accountId, region, operations.toString(), statuses.toString());
        PersistedRequest last = nextToken == null ? null : lastListed(scope, nextToken);
        List<PersistedRequest> remaining = requests.values().stream()
                .filter(request -> accountId.equals(request.event().accountId()) && region.equals(request.region())
                        && !expired(request))
                .filter(request -> operations.isEmpty() || operations.contains(request.event().operation()))
                .filter(request -> statuses.isEmpty() || statuses.contains(request.event().operationStatus()))
                .filter(request -> last == null || NEWEST_FIRST.compare(request, last) > 0)
                .sorted(NEWEST_FIRST)
                .limit(maxResults + 1L)
                .toList();
        boolean more = remaining.size() > maxResults;
        List<PersistedRequest> page = more ? remaining.subList(0, maxResults) : remaining;
        String next = null;
        if (more) {
            PersistedRequest end = page.getLast();
            // The token alphabet Cloud Control models has a slash where base64url has an underscore.
            next = listMarkers.issue(scope, end.createdAt() + "|" + end.event().requestToken()).replace('_', '/');
        }
        return new RequestPage(page.stream().map(PersistedRequest::event).toList(), next);
    }

    /** The position the page before ended on, which holds even when that request is no longer kept. */
    private PersistedRequest lastListed(String scope, String nextToken) {
        String cursor = listMarkers.cursorOf(scope, nextToken.replace('/', '_'));
        if (cursor == null) {
            throw new AwsException("ValidationException", "Invalid NextToken", 400);
        }
        int separator = cursor.indexOf('|');
        return new PersistedRequest(new ProgressEvent(null, null, cursor.substring(separator + 1), null, null, null,
                null), null, null, Long.parseLong(cursor.substring(0, separator)));
    }

    record RequestPage(List<ProgressEvent> requests, String nextToken) {}

    /** Compatibility entry point for direct callers without request account context. */
    public ResourceDescription getResource(String region, String typeName, String identifier) {
        return getResource(region, DEFAULT_ACCOUNT, typeName, identifier);
    }

    /** Cloud Control {@code GetResource}: a single resource from the read side, by identifier. */
    public ResourceDescription getResource(String region, String accountId, String typeName, String identifier) {
        return getResource(region, accountId, typeName, identifier, model -> Optional.empty());
    }

    /**
     * {@link #getResource(String, String, String, String)}, with {@code authorization} deciding the call the type's
     * read handler makes, asked before the resource is looked for, so a refusal does not say whether it exists.
     */
    ResourceDescription getResource(String region, String accountId, String typeName, String identifier,
                                    Function<JsonNode, Optional<Refusal>> authorization) {
        authorization.apply(modelOf(created.get(createdKey(accountId, region, typeName, identifier))))
                .ifPresent(refusal -> {
                    throw CloudControlHandlerRefusals.deniedRead(typeName, refusal.request().call());
                });
        List<ResourceDescription> listed = RequestScopes.callAs(accountId,
                () -> resourcesForType(region, typeName));
        if (listed != null) {
            for (ResourceDescription d : listed) {
                if (d.identifier().equals(identifier)) {
                    return d;
                }
            }
        }
        // CreateResource provisions the whole CFN type set while the read side lists six types, so
        // fall back to what the create recorded — otherwise a successful create is unreadable.
        CreatedResource state = created.get(createdKey(accountId, region, typeName, identifier));
        if (state != null && !ApiGatewayRoutingRuleCfnProvisioner.TYPE.equals(typeName)) {
            return new ResourceDescription(identifier, state.model());
        }
        throw new AwsException("ResourceNotFoundException",
                "Resource " + identifier + " of type " + typeName + " was not found.", 404);
    }

    /**
     * Stores a request's latest state, evicting the oldest finished tokens once the map grows past
     * {@link #MAX_RETAINED_REQUESTS}. In-flight tokens are never evicted — a client still polling
     * must not get RequestTokenNotFound.
     */
    private ProgressEvent record(ProgressEvent event) {
        return record(event, Map.of());
    }

    private ProgressEvent record(ProgressEvent event, Map<String, String> deleteAttributes) {
        return record(null, event, deleteAttributes);
    }

    /** As {@link #record(ProgressEvent)}, for a request made in {@code region} that ends as it is made. */
    private ProgressEvent record(String region, ProgressEvent event) {
        return record(region, event, Map.of());
    }

    private ProgressEvent record(String requestRegion, ProgressEvent latest, Map<String, String> deleteAttributes) {
        String accountId = latest.accountId() == null ? DEFAULT_ACCOUNT : latest.accountId();
        String token = latest.requestToken();
        PersistedRequest previous = requestStore.getForAccount(accountId, token).orElse(null);
        String region = previous == null ? requestRegion : previous.region();
        String desiredState = previous == null ? null : previous.desiredStateJson();
        long createdAt = previous == null ? clock.millis() : previous.createdAt();
        ProgressEvent event = latest.at(createdAt);
        PersistedRequest next;
        if (deleteAttributes.isEmpty() || event.unfinished()) {
            next = new PersistedRequest(event, region, desiredState, createdAt,
                    deleteAttributes.isEmpty() ? null : deleteAttributes);
            persistRequest(next);
        } else {
            next = new PersistedRequest(event, region, desiredState, createdAt);
            PersistedRequest cleanup = new PersistedRequest(event, region, null, createdAt, deleteAttributes);
            requestStore.putAllAtomicallyForAccount(accountId,
                    Map.of(token, next, CLEANUP_KEY_PREFIX + token, cleanup));
            partialCreates.put(token, cleanup);
        }
        remember(next);
        return event;
    }

    private void remember(PersistedRequest request) {
        String token = request.event().requestToken();
        if (requests.put(token, request) == null) {
            requestOrder.add(token);
        }
        trimPersistedRequests();
    }

    /** An unfinished request does not expire, so the finished ones made after it are looked at all the same. */
    private void dropExpiredRequests() {
        for (Iterator<String> oldest = requestOrder.iterator(); oldest.hasNext(); ) {
            PersistedRequest request = requests.get(oldest.next());
            if (request != null) {
                if (request.event().unfinished()) {
                    continue;
                }
                if (!expired(request)) {
                    break;
                }
                forget(request);
            }
            oldest.remove();
        }
    }

    private void trimPersistedRequests() {
        dropExpiredRequests();
        int inspected = 0;
        int candidates = requestOrder.size();
        while (requests.size() > MAX_RETAINED_REQUESTS && inspected < candidates) {
            String oldest = requestOrder.poll();
            if (oldest == null) {
                break;
            }
            PersistedRequest existing = requests.get(oldest);
            inspected++;
            if (existing != null && existing.event().unfinished()) {
                requestOrder.add(oldest); // still running — keep it and move on
                continue;
            }
            if (existing != null) {
                forget(existing);
            }
        }
    }

    private void forget(PersistedRequest request) {
        String token = request.event().requestToken();
        requests.remove(token);
        String accountId = request.event().accountId() == null ? DEFAULT_ACCOUNT : request.event().accountId();
        requestStore.deleteForAccount(accountId, token);
    }

    @RegisterForReflection
    public record ProgressEvent(String typeName, String identifier, String requestToken,
                                String operation, String operationStatus, String statusMessage,
                                String resourceModel, String accountId, String errorCode,
                                @JsonInclude(JsonInclude.Include.NON_NULL) Long eventTime) {
        public ProgressEvent(String typeName, String identifier, String requestToken,
                             String operation, String operationStatus, String statusMessage,
                             String resourceModel, String accountId) {
            this(typeName, identifier, requestToken, operation, operationStatus, statusMessage,
                    resourceModel, accountId, null, null);
        }

        public ProgressEvent(String typeName, String identifier, String requestToken,
                             String operation, String operationStatus, String statusMessage,
                             String resourceModel) {
            this(typeName, identifier, requestToken, operation, operationStatus, statusMessage,
                    resourceModel, DEFAULT_ACCOUNT);
        }

        ProgressEvent failed(String message) {
            return failed(null, message);
        }

        /** The event ended FAILED with {@code handlerErrorCode}, or with none when the failure gives none. */
        ProgressEvent failed(String handlerErrorCode, String message) {
            return new ProgressEvent(typeName, identifier, requestToken, operation, "FAILED", message, resourceModel,
                    accountId, handlerErrorCode, eventTime);
        }

        /** The event as {@code CancelResourceRequest} leaves it, in {@code status}. */
        ProgressEvent cancelled(String status) {
            return new ProgressEvent(typeName, identifier, requestToken, operation, status, CANCEL_MESSAGE,
                    resourceModel, accountId, null, eventTime);
        }

        /** The event of a request made at {@code epochMillis}. */
        ProgressEvent at(long epochMillis) {
            return new ProgressEvent(typeName, identifier, requestToken, operation, operationStatus, statusMessage,
                    resourceModel, accountId, errorCode, epochMillis);
        }

        ProgressEvent withModel(String model) {
            return new ProgressEvent(typeName, identifier, requestToken, operation, operationStatus, statusMessage,
                    model, accountId, errorCode, eventTime);
        }

        boolean unfinished() {
            return "IN_PROGRESS".equals(operationStatus) || "CANCEL_IN_PROGRESS".equals(operationStatus);
        }

        ProgressEvent withIdentifier(String resourceIdentifier) {
            return new ProgressEvent(typeName, resourceIdentifier, requestToken, operation, operationStatus,
                    statusMessage, resourceModel, accountId, errorCode, eventTime);
        }
    }

    /**
     * Cloud Control {@code ListResources}. A type this read side does not enumerate reports
     * {@code UnsupportedActionException} rather than an empty list: an empty {@code
     * ResourceDescriptions} is indistinguishable from "supported type, zero resources", which
     * defeats a caller sweeping type names to discover inventory. Floci provisions many more types
     * than {@link #resourcesForType} lists (see {@link #getResource} and {@link #createResource}),
     * so this is a statement about read-side enumeration support, not about the type existing in
     * AWS at all.
     */
    public List<ResourceDescription> listResources(String region, String typeName) {
        return listResources(region, DEFAULT_ACCOUNT, typeName);
    }

    public List<ResourceDescription> listResources(String region, String accountId, String typeName) {
        return listResources(region, accountId, typeName, Optional::empty);
    }

    /**
     * {@link #listResources(String, String, String)}, with {@code authorization} deciding the call the type's list
     * handler makes, asked before anything is listed, as AWS's emulator decides it before it enumerates.
     */
    List<ResourceDescription> listResources(String region, String accountId, String typeName,
                                            Supplier<Optional<Refusal>> authorization) {
        authorization.get().ifPresent(refusal -> {
            throw CloudControlHandlerRefusals.deniedListing(typeName, refusal.request().call(),
                    CloudControlHandlerRequests.account(typeName).orElse(null), refusal.message());
        });
        List<ResourceDescription> resources = RequestScopes.callAs(accountId,
                () -> resourcesForType(region, typeName));
        if (resources == null) {
            throw new AwsException("UnsupportedActionException",
                    "ListResources is not supported for resource type " + typeName + ".", 400);
        }
        return resources;
    }

    /** The types {@link #listResources} and {@link #getResource} can enumerate, or {@code null}. */
    private List<ResourceDescription> resourcesForType(String region, String typeName) {
        return switch (typeName) {
            case ApiGatewayRoutingRuleCfnProvisioner.TYPE -> apiGateway.getDomainNames(region).stream()
                    .flatMap(domain -> domain.getRoutingRules().stream().map(rule -> new ResourceDescription(
                            rule.routingRuleArn(), ApiGatewayRoutingRuleCfnProvisioner.resourceModel(
                                    apiGateway.domainNameArn(region, domain), rule))))
                    .toList();
            case "AWS::S3::Bucket" -> s3Buckets();
            case "AWS::EC2::VPC" -> vpcs(region);
            case "AWS::EC2::Subnet" -> subnets(region);
            case "AWS::EC2::SecurityGroup" -> securityGroups(region);
            case "AWS::IAM::Role" -> roles();
            case "AWS::IAM::User" -> users();
            case "AWS::EC2::Instance" -> instances(region);
            case "AWS::EC2::LaunchTemplate" -> launchTemplates(region);
            case "AWS::IAM::InstanceProfile" -> instanceProfiles();
            default -> null;
        };
    }

    /**
     * Cloud Control reports a resource's current model, not an echo of what was asked for, so an
     * instance has to carry the values only the running resource has — its addresses, its state,
     * and the subnet and security groups it actually landed in. A caller that provisions through
     * Cloud Control and then reads the resource back has no other way to reach them.
     */
    private List<ResourceDescription> instances(String region) {
        List<ResourceDescription> resources = new ArrayList<>();
        for (Reservation reservation : ec2Service.describeInstances(region, List.of(), Map.of())) {
            for (Instance instance : reservation.getInstances()) {
                ObjectNode properties = mapper.createObjectNode();
                properties.put("InstanceId", instance.getInstanceId());
                putIfPresent(properties, "ImageId", instance.getImageId());
                putIfPresent(properties, "InstanceType", instance.getInstanceType());
                putIfPresent(properties, "SubnetId", instance.getSubnetId());
                putIfPresent(properties, "VpcId", instance.getVpcId());
                putIfPresent(properties, "PrivateIp", instance.getPrivateIpAddress());
                putIfPresent(properties, "PublicIp", instance.getPublicIpAddress());
                putIfPresent(properties, "AvailabilityZone",
                        instance.getPlacement() == null ? null : instance.getPlacement().getAvailabilityZone());
                if (instance.getState() != null) {
                    putIfPresent(properties, "State", instance.getState().getName());
                }
                if (instance.getSecurityGroups() != null && !instance.getSecurityGroups().isEmpty()) {
                    ArrayNode groups = properties.putArray("SecurityGroupIds");
                    for (GroupIdentifier g : instance.getSecurityGroups()) {
                        if (g.getGroupId() != null) groups.add(g.getGroupId());
                    }
                }
                resources.add(new ResourceDescription(instance.getInstanceId(), propertiesString(properties)));
            }
        }
        return resources;
    }

    private List<ResourceDescription> launchTemplates(String region) {
        List<ResourceDescription> resources = new ArrayList<>();
        for (LaunchTemplate lt : ec2Service.describeLaunchTemplates(region, List.of(), List.of(), Map.of())) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("LaunchTemplateId", lt.getLaunchTemplateId());
            putIfPresent(properties, "LaunchTemplateName", lt.getLaunchTemplateName());
            putIfPresent(properties, "LatestVersionNumber", lt.getLatestVersionNumber());
            putIfPresent(properties, "DefaultVersionNumber", lt.getDefaultVersionNumber());
            resources.add(new ResourceDescription(lt.getLaunchTemplateId(), propertiesString(properties)));
        }
        return resources;
    }

    private List<ResourceDescription> instanceProfiles() {
        List<ResourceDescription> resources = new ArrayList<>();
        for (InstanceProfile profile : iamService.listInstanceProfiles("/")) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("InstanceProfileName", profile.getInstanceProfileName());
            putIfPresent(properties, "Arn", profile.getArn());
            putIfPresent(properties, "Path", profile.getPath());
            resources.add(new ResourceDescription(profile.getInstanceProfileName(), propertiesString(properties)));
        }
        return resources;
    }

    /** Cloud Control omits a property it has no value for rather than reporting a null. */
    private static void putIfPresent(ObjectNode node, String name, String value) {
        if (value != null && !value.isBlank()) node.put(name, value);
    }

    private List<ResourceDescription> s3Buckets() {
        List<ResourceDescription> resources = new ArrayList<>();
        for (Bucket bucket : s3Service.listBuckets()) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("BucketName", bucket.getName());
            resources.add(new ResourceDescription(bucket.getName(), propertiesString(properties)));
        }
        return resources;
    }

    private List<ResourceDescription> vpcs(String region) {
        List<ResourceDescription> resources = new ArrayList<>();
        for (Vpc vpc : ec2Service.describeVpcs(region, List.of(), Map.of())) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("VpcId", vpc.getVpcId());
            properties.put("CidrBlock", vpc.getCidrBlock());
            properties.put("InstanceTenancy", vpc.getInstanceTenancy());
            addTags(properties, vpc.getTags());
            resources.add(new ResourceDescription(vpc.getVpcId(), propertiesString(properties)));
        }
        return resources;
    }

    private List<ResourceDescription> subnets(String region) {
        List<ResourceDescription> resources = new ArrayList<>();
        for (Subnet subnet : ec2Service.describeSubnets(region, List.of(), Map.of())) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("SubnetId", subnet.getSubnetId());
            properties.put("VpcId", subnet.getVpcId());
            properties.put("CidrBlock", subnet.getCidrBlock());
            properties.put("AvailabilityZone", subnet.getAvailabilityZone());
            addTags(properties, subnet.getTags());
            resources.add(new ResourceDescription(subnet.getSubnetId(), propertiesString(properties)));
        }
        return resources;
    }

    private List<ResourceDescription> securityGroups(String region) {
        List<ResourceDescription> resources = new ArrayList<>();
        for (SecurityGroup group : ec2Service.describeSecurityGroups(region, List.of(), List.of(), Map.of())) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("GroupId", group.getGroupId());
            properties.put("GroupName", group.getGroupName());
            properties.put("GroupDescription", group.getDescription());
            properties.put("VpcId", group.getVpcId());
            addTags(properties, group.getTags());
            resources.add(new ResourceDescription(group.getGroupId(), propertiesString(properties)));
        }
        return resources;
    }

    private List<ResourceDescription> roles() {
        List<ResourceDescription> resources = new ArrayList<>();
        for (IamRole role : iamService.listRoles("/")) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("Arn", role.getArn());
            properties.put("RoleName", role.getRoleName());
            properties.put("Path", role.getPath());
            resources.add(new ResourceDescription(role.getRoleName(), propertiesString(properties)));
        }
        return resources;
    }

    private List<ResourceDescription> users() {
        List<ResourceDescription> resources = new ArrayList<>();
        for (IamUser user : iamService.listUsers("/")) {
            ObjectNode properties = mapper.createObjectNode();
            properties.put("Arn", user.getArn());
            properties.put("UserName", user.getUserName());
            properties.put("Path", user.getPath());
            resources.add(new ResourceDescription(user.getUserName(), propertiesString(properties)));
        }
        return resources;
    }

    private String propertiesString(ObjectNode properties) {
        try {
            return mapper.writeValueAsString(properties);
        } catch (JacksonException e) {
            throw new AwsException("InternalFailure",
                    "Failed to serialize CloudControl resource properties.", 500);
        }
    }

    private void addTags(ObjectNode properties, List<Tag> tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        List<Tag> validTags = tags.stream()
                .filter(tag -> tag != null && tag.getKey() != null && !tag.getKey().isBlank())
                .toList();
        if (validTags.isEmpty()) {
            return;
        }
        ArrayNode tagArray = properties.putArray("Tags");
        for (Tag tag : validTags) {
            tagArray.addObject()
                    .put("Key", tag.getKey())
                    .put("Value", tag.getValue() == null ? "" : tag.getValue());
        }
    }

    public record ResourceDescription(String identifier, String properties) {}
}
