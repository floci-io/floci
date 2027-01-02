package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.eventbridgev2.model.EventSourceV2;
import io.floci.aws.services.eventbridgev2.model.RetainedEventV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiFunction;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * EventBridge V2: the {@code AWSEventsV2} Smithy RPC v2 CBOR service, distinct from EventBridge's
 * {@code event-bus} resources and sharing nothing with them but the {@code events} signing name. Its event buses
 * accept events with {@code PutEvents} and deliver each to every running subscriber whose filters it matches.
 */
@ApplicationScoped
public class EventBridgeV2Service implements Resettable {
    static final String ACTIVE = "ACTIVE";
    static final String RUNNING = "RUNNING";

    private static final Logger LOG = Logger.getLogger(EventBridgeV2Service.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ObjectMapper CANONICAL = JacksonConfig.jsonMapperBuilder()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .build();
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][.\\-_A-Za-z0-9]*");
    private static final Pattern DESCRIPTION = Pattern.compile("[^\\u0000-\\u001F\\u007F-\\u009F\\u2028\\u2029]*");
    private static final Pattern KMS_KEY_IDENTIFIER = Pattern.compile("[a-zA-Z0-9_\\-/:]*");
    private static final Pattern CLIENT_TOKEN = Pattern.compile("[\\u0021-\\u007E]+");
    private static final Pattern ACCOUNT_ID = Pattern.compile("\\d{12}");
    private static final Pattern TAG_KEY = Pattern.compile("\\S([\\s\\S]*\\S)?");
    private static final Pattern TAG_VALUE = Pattern.compile("(\\S([\\s\\S]*\\S)?)?");
    private static final Pattern ROLE_ARN = Pattern.compile(
            "arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::\\d{12}:role/[\\w+=,.@/-]+");
    private static final List<String> PARAMETER_BLOCKS = List.of("LambdaParameters", "SqsParameters", "SnsParameters",
            "KinesisParameters", "StepFunctionsParameters", "HttpParameters", "UniversalTargetParameters",
            "EventBusV2Parameters", "MskParameters");
    private static final Pattern EXPRESSION_PATTERN = Pattern.compile("\\{%[\\s\\S]+?%\\}(?![\\s\\S]).*");
    private static final Pattern CLASSIC_EVENT_BUS_RESOURCE = Pattern.compile("event-bus/[^/]+");
    private static final Pattern EVENT_BUS_RESOURCE = Pattern.compile("event-busv2/[^/]+/[^/]+");
    private static final int MAX_BUS_METADATA_ENTRIES = 100;
    private static final Pattern LAMBDA_FUNCTION_RESOURCE = Pattern.compile("function:[^:]+(:[^:]+)?");
    private static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    static final int ID_LENGTH = 25;
    private static final int MAX_TAGS = 200;
    private static final int MAX_STORED_TAGS = 50;
    static final int MAX_LIST_RESULTS = 100;
    private static final List<String> UPDATABLE_SETTINGS = List.of("Description", "State", "FilterConfiguration",
            "BatchConfiguration", "Transformer", "RetryPolicy", "OnFailureConfiguration", "LogConfiguration");
    private static final String DEFAULT_POLICY = "default";
    private static final String AWS_RAM_POLICY = "AWS_RAM";
    private static final String NO_POLICY = "NO_POLICY";
    private static final String POLICY_CONFLICT = "The resource policy revision does not match ExpectedRevisionId, "
            + "or the event bus was recreated since that revision was read. Re-read the policy and re-evaluate "
            + "before retrying. A recent policy change can take up to a minute to be reflected on all endpoints, "
            + "so a read taken immediately after one may still return the earlier revision.";
    static final String PUT_EVENTS_CONTENT_TYPE = "application/eventbridge+json";

    private final AccountAwareStorageBackend<EventBusV2> buses;
    private final AccountAwareStorageBackend<SubscriberV2> subscribers;
    private final RetainedEvents retained;
    private final RegionResolver regionResolver;
    private final EventBridgeV2Delivery delivery;
    private final EventBridgeV2EventSources eventSources;
    private final Clock clock;
    private final boolean enabled;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentMap<String, OrderedQueue<BusDelivery>> deliveriesByBus = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, OrderedQueue<EventBridgeV2Delivery.Batch>> invocationsBySubscriber =
            new ConcurrentHashMap<>();
    private final Object invocationsLock = new Object();
    private final WebhookDeduplication serviceEventDeduplication;
    private final DeduplicationWindow<EventIds, PutEventsResult> putEventsDeduplication;
    // Keeps the principals a bus policy names by unique id; none outside a running emulator.
    private IamService iamService;

    @Inject
    public EventBridgeV2Service(StorageFactory storageFactory, RegionResolver regionResolver,
                                EventBridgeV2Delivery delivery, EventBridgeV2EventSources eventSources,
                                EmulatorConfig config, IamService iamService) {
        this(storageFactory, regionResolver, delivery, eventSources, config);
        this.iamService = iamService;
    }

    public EventBridgeV2Service(StorageFactory storageFactory, RegionResolver regionResolver,
                                EventBridgeV2Delivery delivery, EventBridgeV2EventSources eventSources,
                                EmulatorConfig config) {
        this(storageFactory.create("eventbridgev2", "eventbridgev2-buses.json",
                        new TypeReference<Map<String, EventBusV2>>() {}),
                storageFactory.create("eventbridgev2", "eventbridgev2-subscribers.json",
                        new TypeReference<Map<String, SubscriberV2>>() {}),
                storageFactory.create("eventbridgev2", "eventbridgev2-retained-events.json",
                        new TypeReference<Map<String, RetainedEventV2>>() {}, WriteProfile.APPEND_HEAVY),
                regionResolver, delivery, eventSources, Clock.systemUTC(), config.services().eventbridgev2().enabled());
    }

    EventBridgeV2Service(AccountAwareStorageBackend<EventBusV2> buses,
                         AccountAwareStorageBackend<SubscriberV2> subscribers,
                         AccountAwareStorageBackend<RetainedEventV2> retained, RegionResolver regionResolver,
                         EventBridgeV2Delivery delivery, EventBridgeV2EventSources eventSources, Clock clock,
                         boolean enabled) {
        this.buses = buses;
        this.subscribers = subscribers;
        this.retained = new RetainedEvents(retained);
        this.regionResolver = regionResolver;
        this.delivery = delivery;
        this.eventSources = eventSources;
        this.clock = clock;
        this.enabled = enabled;
        this.serviceEventDeduplication = new WebhookDeduplication(clock);
        this.putEventsDeduplication = new DeduplicationWindow<>(clock);
    }

    /** Drops the deduplication keys past their window, which the buses and event sources hold. */
    public void forgetExpiredDeduplication() {
        putEventsDeduplication.forgetExpired();
        serviceEventDeduplication.forgetExpired();
        eventSources.forgetExpiredSeen();
    }

    /** Whether {@code floci.services.eventbridgev2.enabled} turns the service off. */
    public boolean isDisabled() {
        return !enabled;
    }

    // ──────────────────────────── Event buses ────────────────────────────

    /**
     * Creates an event bus, {@code ACTIVE} at once. A retry with the {@code ClientToken} of an earlier create
     * returns that bus when it repeats the request, and fails when it changes it.
     */
    public synchronized EventBusV2 createEventBus(JsonNode request, String region) {
        String name = requireName(request);
        String description = optionalDescription(request);
        String kmsKeyIdentifier = optionalKmsKeyIdentifier(request);
        Integer retentionPeriodInDays = optionalRetentionPeriodInDays(request);
        Map<String, String> tags = readTags(request.get("Tags"));
        String clientToken = optionalClientToken(request);
        String createRequest = withoutClientToken(request);
        refuseReservedTagKeys(tags.keySet());
        eventSources.requireBusKey(kmsKeyIdentifier, region);

        List<EventBusV2> inRegion = clientToken == null ? List.of() : buses.scan(key -> key.startsWith(region + "::"));
        requireTagLimitBeforeMismatch(inRegion, clientToken, EventBusV2::getClientToken, EventBusV2::getName, name,
                tags.size());
        Optional<EventBusV2> retried = retried(() -> inRegion, clientToken,
                createRequest, EventBusV2::getClientToken, EventBusV2::getCreateRequest,
                () -> idempotentMismatch(clientToken));
        if (retried.isPresent()) {
            return retried.get();
        }
        String key = storageKey(region, name);
        if (buses.get(key).isPresent()) {
            throw resourceAlreadyExists();
        }
        requireStoredTagLimit(tags.size());

        Instant now = clock.instant();
        EventBusV2 bus = new EventBusV2();
        bus.setName(name);
        bus.setArn(regionResolver.buildArn("events", region, "event-busv2/" + name + "/" + newId()));
        bus.setDescription(description);
        bus.setKmsKeyIdentifier(kmsKeyIdentifier);
        bus.setRetentionPeriodInDays(retentionPeriodInDays);
        bus.setState(ACTIVE);
        bus.setCreationTime(now);
        bus.setLastModifiedTime(now);
        bus.setTags(tags);
        bus.setClientToken(clientToken);
        bus.setCreateRequest(createRequest);
        buses.put(key, bus);
        return bus;
    }

    /**
     * Sets a bus's description, KMS key, retention and tags to what the request gives, clearing those it leaves
     * out, as a CloudFormation update of the bus's template does. The name is the bus's identity and is not read.
     */
    public synchronized EventBusV2 replaceEventBusSettings(String eventBusArn, JsonNode request, String region) {
        EventBusV2 bus = requireEventBus(eventBusArn, region);
        String description = optionalDescription(request);
        String kmsKeyIdentifier = optionalKmsKeyIdentifier(request);
        Integer retentionPeriodInDays = optionalRetentionPeriodInDays(request);
        Map<String, String> tags = readTags(request.get("Tags"));
        refuseReservedTagKeys(tags.keySet());
        eventSources.requireBusKey(kmsKeyIdentifier, region);
        requireStoredTagLimit(tags.size());
        bus.setDescription(description);
        bus.setKmsKeyIdentifier(kmsKeyIdentifier);
        bus.setRetentionPeriodInDays(retentionPeriodInDays);
        bus.setTags(tags);
        bus.setLastModifiedTime(clock.instant());
        buses.put(storageKey(region, bus.getName()), bus);
        return bus;
    }

    /**
     * Puts back the settings {@code snapshot} records for a bus, as a CloudFormation rollback does for an update that
     * changed them in place. The bus keeps its sequence number, so events published since the snapshot keep theirs
     * and later ones never repeat them. The restore fails when the bus is no longer the one {@code snapshot} records.
     */
    public synchronized EventBusV2 restoreEventBus(EventBusV2 snapshot, String region) {
        EventBusV2 bus = requireEventBus(snapshot.getArn(), region);
        bus.setDescription(snapshot.getDescription());
        bus.setKmsKeyIdentifier(snapshot.getKmsKeyIdentifier());
        bus.setRetentionPeriodInDays(snapshot.getRetentionPeriodInDays());
        bus.setTags(snapshot.getTags());
        bus.setLastModifiedTime(snapshot.getLastModifiedTime());
        buses.put(storageKey(region, bus.getName()), bus);
        return bus;
    }

    /** The bus {@code EventBusArn} names. */
    public EventBusV2 describeEventBus(JsonNode request, String region) {
        return requireEventBus(requireText(request, "EventBusArn"), region);
    }

    public synchronized EventBusV2 updateEventBus(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("UpdateEventBus", request);
        String eventBusArn = text(request, "EventBusArn");
        checkOwnBus(eventBusArn, region);
        EventBusV2 bus = EventBridgeV2EventSources.requireBus(eventBusArn,
                name -> buses.get(storageKey(region, name)));
        String description = text(request, "Description");
        JsonNode encryption = request.get("EncryptionConfiguration");
        String kmsKeyIdentifier = encryption == null || encryption.isNull() ? null
                : Objects.requireNonNullElse(text(encryption, "KmsKeyIdentifier"), "");
        JsonNode storage = request.get("StorageConfiguration");
        JsonNode retention = storage == null ? null : storage.get("RetentionPeriodInDays");
        eventSources.requireBusKey(kmsKeyIdentifier, region);

        EventBusV2 changed = copyOf(bus);
        boolean modified = false;
        if (description != null && !description.equals(Objects.requireNonNullElse(bus.getDescription(), ""))) {
            changed.setDescription(description);
            modified = true;
        }
        if (kmsKeyIdentifier != null
                && !kmsKeyIdentifier.equals(Objects.requireNonNullElse(bus.getKmsKeyIdentifier(), ""))) {
            changed.setKmsKeyIdentifier(kmsKeyIdentifier.isEmpty() ? null : kmsKeyIdentifier);
            modified = true;
        }
        if (retention != null && !retention.isNull()) {
            int days = JsonNodes.intValue(retention);
            if (days != Objects.requireNonNullElse(bus.getRetentionPeriodInDays(), 1)) {
                retained.expire(bus.getArn(), retentionCutoff(bus));
                changed.setRetentionPeriodInDays(days);
                modified = true;
            }
        }
        if (!modified) {
            return bus;
        }
        changed.setLastModifiedTime(clock.instant());
        buses.put(storageKey(region, bus.getName()), changed);
        return changed;
    }

    /** Deletes the bus {@code EventBusArn} names. */
    public void deleteEventBus(JsonNode request, String region) {
        deleteEventBus(requireText(request, "EventBusArn"), region);
    }

    /** Deletes a bus, which must have no subscribers or event sources left that are not revoked. */
    public synchronized void deleteEventBus(String eventBusArn, String region) {
        EventBusV2 bus = requireEventBus(eventBusArn, region);
        boolean hasSubscribers = subscribersOf(bus, region).stream().anyMatch(subscriber -> !subscriber.isRevoked());
        if (eventSources.hasSourcesOn(bus.getArn(), region)) {
            throw new AwsException("ResourceInUseException", "The event bus cannot be deleted because it has "
                    + (hasSubscribers ? "subscribers and event sources" : "one or more event sources")
                    + " that are not revoked. Delete or revoke them and retry.", 409);
        }
        if (hasSubscribers) {
            throw new AwsException("ResourceInUseException",
                    "Event bus " + bus.getName() + " still has subscribers; delete them first.", 409);
        }
        for (SubscriberV2 orphan : subscribersOf(bus, region)) {
            // Written before the old entry goes, so a stop between the two writes loses nothing.
            subscribers.put(orphanKey(region, orphan), orphan);
            subscribers.delete(subscriberKey(region, bus.getName(), orphan.getName()));
        }
        buses.delete(storageKey(region, bus.getName()));
        retained.forget(bus.getArn());
        deliveriesByBus.remove(bus.getArn());
        serviceEventDeduplication.forget(bus.getArn());
        putEventsDeduplication.forget(bus.getArn());
    }

    /**
     * One page of the Region's buses in name order, those whose name starts with {@code NamePrefix}. Every bus is
     * the caller's own, so an {@code EventBusAccountId} naming another account lists none.
     */
    public PaginatedResult<EventBusV2> listEventBuses(JsonNode request, String region) {
        String namePrefix = optionalNamePrefix(request);
        String accountId = text(request, "EventBusAccountId");
        if (accountId != null && !ACCOUNT_ID.matcher(accountId).matches()) {
            throw invalidInput("EventBusAccountId must be 12 digits.");
        }
        List<EventBusV2> listed = accountId != null && !accountId.equals(regionResolver.getAccountId())
                ? List.of()
                : buses.scan(key -> key.startsWith(region + "::")).stream()
                        .filter(bus -> namePrefix == null || bus.getName().startsWith(namePrefix))
                        .toList();
        return page(listed, EventBusV2::getName, request, "event-busv2");
    }

    // ──────────────────────────── Resource policies ────────────────────────────

    public record BusPolicy(String resourceArn, String policyName, String policyDocument, String revisionId) {
    }

    public synchronized BusPolicy putResourcePolicy(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("PutResourcePolicy", request);
        String policyName = policyName(request);
        requireModifiablePolicy(policyName);
        EventBusV2 bus = requirePolicyBus(request, region);
        String kept = BusPolicyDocuments.keep(MAPPER, text(request, "PolicyDocument"),
                AwsArnUtils.parse(bus.getArn()).partition());
        String expected = text(request, "ExpectedRevisionId");
        if (NO_POLICY.equals(expected) ? bus.getPolicyDocument() != null : !matchesRevision(expected, bus)) {
            throw policyConflict();
        }
        EventBusV2 changed = copyOf(bus);
        changed.setPolicyDocument(kept);
        changed.setPolicyPrincipalIds(iamService == null ? null : iamService.keptPolicyPrincipals(kept));
        changed.setPolicyRevisionId(UUID.randomUUID().toString());
        buses.put(storageKey(region, bus.getName()), changed);
        return new BusPolicy(bus.getArn(), DEFAULT_POLICY, kept, changed.getPolicyRevisionId());
    }

    public BusPolicy getResourcePolicy(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("GetResourcePolicy", request);
        String policyName = policyName(request);
        EventBusV2 bus = requirePolicyBus(request, region);
        if (AWS_RAM_POLICY.equals(policyName) || bus.getPolicyDocument() == null) {
            throw new AwsException("ResourceNotFoundException",
                    "No '" + policyName + "' resource policy is attached to this event bus", 404);
        }
        return new BusPolicy(bus.getArn(), DEFAULT_POLICY, policyAsKept(bus), bus.getPolicyRevisionId());
    }

    public List<BusPolicy> listResourcePolicies(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("ListResourcePolicies", request);
        policyName(request);
        EventBusV2 bus = requirePolicyBus(request, region);
        if (bus.getPolicyDocument() == null) {
            return List.of();
        }
        return List.of(new BusPolicy(bus.getArn(), DEFAULT_POLICY, policyAsKept(bus), bus.getPolicyRevisionId()));
    }

    public synchronized String deleteResourcePolicy(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("DeleteResourcePolicy", request);
        String policyName = policyName(request);
        requireModifiablePolicy(policyName);
        String expected = text(request, "ExpectedRevisionId");
        if (NO_POLICY.equals(expected)) {
            throw invalidInput("ExpectedRevisionId NO_POLICY is not valid on a request that removes the resource "
                    + "policy. Omit ExpectedRevisionId, or supply the policy's current revision ID.");
        }
        if (expected == null && findEventBus(text(request, "ResourceArn"), region).isEmpty()) {
            return null;
        }
        EventBusV2 bus = requirePolicyBus(request, region);
        if (!matchesRevision(expected, bus)) {
            throw policyConflict();
        }
        if (bus.getPolicyDocument() == null) {
            return null;
        }
        EventBusV2 changed = copyOf(bus);
        changed.setPolicyDocument(null);
        changed.setPolicyPrincipalIds(null);
        changed.setPolicyRevisionId(null);
        buses.put(storageKey(region, bus.getName()), changed);
        return bus.getPolicyRevisionId();
    }

    /** The policy document of the bus the exact ARN names, in the account and Region it names. */
    public Optional<String> resourcePolicy(String eventBusArn) {
        if (busName(eventBusArn) == null) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(eventBusArn);
        return findEventBus(eventBusArn, arn.region(), arn.accountId()).filter(bus -> bus.getPolicyDocument() != null)
                .map(this::policyAsKept);
    }

    /** Package-private for tests: the IAM that keeps the principals a bus policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * The policy of {@code bus} as it is shown and decided, by the ids it keeps: a role or user deleted since by its
     * unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(EventBusV2 bus) {
        return iamService == null || bus.getPolicyDocument() == null ? bus.getPolicyDocument()
                : iamService.resourcePolicyAsKept(bus.getPolicyDocument(), bus.getPolicyPrincipalIds());
    }

    private static String policyName(JsonNode request) {
        String name = text(request, "PolicyName");
        if (name == null) {
            return DEFAULT_POLICY;
        }
        if (!DEFAULT_POLICY.equals(name) && !AWS_RAM_POLICY.equals(name)) {
            throw invalidInput("PolicyName '" + name + "' is not a valid resource policy name. "
                    + "Valid values are 'default' and 'AWS_RAM'.");
        }
        return name;
    }

    private static void requireModifiablePolicy(String policyName) {
        if (AWS_RAM_POLICY.equals(policyName)) {
            throw new AwsException("AccessDeniedException",
                    "Only AWS Resource Access Manager can modify the AWS_RAM resource policy", 403);
        }
    }

    private EventBusV2 requirePolicyBus(JsonNode request, String region) {
        String arn = text(request, "ResourceArn");
        return findEventBus(arn, region).orElseThrow(() -> EventBridgeV2EventSources.busNotFound(
                busName(arn) == null ? arn : busName(arn)));
    }

    private static boolean matchesRevision(String expected, EventBusV2 bus) {
        return expected == null || bus.getPolicyDocument() != null && expected.equals(bus.getPolicyRevisionId());
    }

    private static AwsException policyConflict() {
        return new AwsException("ConflictException", POLICY_CONFLICT, 409);
    }

    // ──────────────────────────── Subscribers ────────────────────────────

    /**
     * Creates a subscriber on a bus of the caller's, delivering each event it accepts that matches every filter
     * to its target, an Amazon SQS queue of the caller's. A retry with the {@code ClientToken} of an earlier create
     * returns that subscriber when it repeats the request, and fails when it changes it.
     */
    public SubscriberV2 createSubscriber(JsonNode request, String region) {
        return started(storeSubscriber(request, region));
    }

    private record StoredSubscriber(SubscriberV2 subscriber, OrderedQueue<BusDelivery> queued) {
    }

    private SubscriberV2 started(StoredSubscriber stored) {
        if (stored.queued() != null) {
            send(stored.queued());
        }
        return stored.subscriber();
    }

    private synchronized StoredSubscriber storeSubscriber(JsonNode request, String region) {
        String name = requireName(request);
        String eventBusArn = requireText(request, "EventBusArn");
        Map<String, String> tags = readTags(request.get("Tags"));
        String clientToken = optionalClientToken(request);
        refuseReservedTagKeys(tags.keySet());
        JsonNode filterConfiguration = optionalStructure(request, "FilterConfiguration");
        requirePointType(request);
        String createRequest = withoutClientToken(request);
        List<SubscriberV2> inRegion = clientToken == null ? List.of()
                : subscribers.scan(key -> key.startsWith(region + "::"));
        requireTagLimitBeforeMismatch(inRegion, clientToken, SubscriberV2::getClientToken, SubscriberV2::getName,
                name, tags.size());
        Optional<SubscriberV2> retried = retried(() -> inRegion,
                clientToken, createRequest, SubscriberV2::getClientToken, SubscriberV2::getCreateRequest,
                () -> idempotentMismatch(clientToken));
        if (retried.isPresent()) {
            return new StoredSubscriber(retried.get(), null);
        }
        EventBusV2 bus = requireEventBus(eventBusArn, region);
        String key = subscriberKey(region, bus.getName(), name);
        if (subscribers.get(key).isPresent()) {
            throw resourceAlreadyExists();
        }

        Instant now = clock.instant();
        SubscriberV2 subscriber = new SubscriberV2();
        subscriber.setName(name);
        subscriber.setArn(regionResolver.buildArn("events", region, "subscriber/" + name + "/" + newId()));
        subscriber.setEventBusArn(bus.getArn());
        subscriber.setType(optionalEnum(request, "Type", Set.of("FIFO", "UNORDERED"), "UNORDERED"));
        subscriber.setStartingPosition(optionalEnum(request, "StartingPosition", Set.of("LATEST", "POINT_IN_TIME"),
                "LATEST"));
        subscriber.setPointInTimeConfiguration(pointInTimeConfiguration(request));
        applySettings(subscriber, request, filterConfiguration, region);
        requireFilters(filterConfiguration);
        requirePointInTime(request, subscriber, bus);
        requireStoredTagLimit(tags.size());
        requireDeliverable(subscriber);
        subscriber.setCreationTime(now);
        subscriber.setLastModifiedTime(now);
        subscriber.setClientToken(clientToken);
        subscriber.setCreateRequest(createRequest);
        boolean pointInTime = "POINT_IN_TIME".equals(subscriber.getStartingPosition());
        if (!RUNNING.equals(subscriber.getState())) {
            subscriber.setResumeSequenceNumber(followingSequenceNumber(bus));
            subscriber.setReplayPending(pointInTime);
        }
        List<PublishedEvent> replay = pointInTime && RUNNING.equals(subscriber.getState())
                ? replayRange(bus, subscriber, null) : List.of();
        subscribers.put(key, subscriber);
        return new StoredSubscriber(subscriber, enqueueRetained(bus, subscriber, replay));
    }

    /**
     * Sets a subscriber's description, target, filters, transformer, delivery settings, state and tags to what the
     * request gives, clearing those it leaves out, as a CloudFormation update of the subscriber's template does.
     * Its name, bus, type and starting position are its identity and are not read. Its {@code ResumePosition} applies
     * only to an update that moves {@code State} from {@code STOPPED} to {@code RUNNING}, as the resource type says.
     */
    public SubscriberV2 replaceSubscriberSettings(String subscriberArn, JsonNode request, String region) {
        return started(replaceSettings(subscriberArn, request, region));
    }

    private synchronized StoredSubscriber replaceSettings(String subscriberArn, JsonNode request, String region) {
        SubscriberV2 subscriber = requireSubscriber(subscriberArn, region);
        Map<String, String> tags = readTags(request.get("Tags"));
        refuseReservedTagKeys(tags.keySet());
        requireStoredTagLimit(tags.size());
        boolean resuming = !RUNNING.equals(subscriber.getState()) && !"STOPPED".equals(text(request, "State"));
        return changeSettings(subscriber, request, region, resuming ? text(request, "ResumePosition") : null);
    }

    /**
     * Changes the settings an {@code UpdateSubscriber} request gives and leaves those it omits as they are. The
     * target stays the subscriber's own: the request's {@code InvokeConfiguration} carries the role and target
     * parameters but no {@code TargetArn}.
     */
    public SubscriberV2 updateSubscriber(JsonNode request, String region) {
        return started(storeUpdate(request, region));
    }

    private synchronized StoredSubscriber storeUpdate(JsonNode request, String region) {
        String resumePosition = text(request, "ResumePosition");
        List<String> resumePositions = List.of("LAST_PROCESSED", "LATEST");
        if (resumePosition != null && !resumePositions.contains(resumePosition)) {
            throw SmithyValidationErrors.exception("InvalidInputException",
                    SmithyValidationErrors.notInEnum(resumePosition, "resumePosition", resumePositions));
        }
        SubscriberV2 subscriber = requireSubscriber(requireText(request, "SubscriberArn"), region);
        JsonNode invokeConfiguration = optionalStructure(request, "InvokeConfiguration");
        if (invokeConfiguration != null && invokeConfiguration.has("TargetArn")) {
            throw invalidInput("InvokeConfiguration.TargetArn cannot be updated.");
        }

        ObjectNode settings = currentSettings(subscriber);
        for (String field : UPDATABLE_SETTINGS) {
            if (request.hasNonNull(field)) {
                settings.set(field, request.get(field));
            }
        }
        if (invokeConfiguration != null) {
            ObjectNode invoke = (ObjectNode) invokeConfiguration.deepCopy();
            invoke.set("TargetArn", subscriber.getInvokeConfiguration().get("TargetArn"));
            settings.set("InvokeConfiguration", invoke);
        }
        return changeSettings(subscriber, settings, region, resumePosition);
    }

    /**
     * Stores a new subscriber with {@code subscriber}'s identity and {@code settings}, so a refused change changes
     * nothing and a reader sees the subscriber before or after the change, never part way through it.
     */
    private StoredSubscriber changeSettings(SubscriberV2 subscriber, JsonNode settings, String region,
                                            String resumePosition) {
        JsonNode filterConfiguration = optionalStructure(settings, "FilterConfiguration");
        SubscriberV2 changed = copyOf(subscriber);
        applySettings(changed, settings, filterConfiguration, region);
        requireFilters(filterConfiguration);
        if (subscriber.isRevoked()) {
            throw new AwsException("InvalidStateException", "Subscriber is revoked and cannot be updated", 409);
        }
        boolean stopped = !RUNNING.equals(subscriber.getState());
        boolean resuming = stopped && RUNNING.equals(changed.getState());
        if (resumePosition != null && !resuming) {
            throw invalidInput("ResumePosition may only be provided on an UpdateSubscriber call that transitions "
                    + "State from STOPPED to RUNNING");
        }
        if ("LATEST".equals(resumePosition) && subscriber.isReplayPending()) {
            throw invalidInput("ResumePosition LATEST is not allowed while the subscriber is still catching up to the "
                    + "latest events. Use LAST_PROCESSED to resume delivery"
                    + (hasEndPoint(subscriber) ? "." : ", or use LATEST once the subscriber has caught up."));
        }
        requireDeliverable(changed);
        if (!stopped && !RUNNING.equals(changed.getState())) {
            changed.setResumeSequenceNumber(followingSequenceNumber(requireEventBus(subscriber.getEventBusArn(),
                    region)));
        }
        EventBusV2 bus = null;
        List<PublishedEvent> backlog = List.of();
        if (resuming) {
            bus = requireEventBus(subscriber.getEventBusArn(), region);
            backlog = backlog(subscriber, changed, bus, !"LATEST".equals(resumePosition));
            changed.setResumeSequenceNumber(null);
            changed.setReplayPending(false);
        }
        changed.setLastModifiedTime(clock.instant());
        subscribers.put(keyOf(subscriber, region), changed);
        return new StoredSubscriber(changed, backlog.isEmpty() ? null : enqueueRetained(bus, changed, backlog));
    }

    /**
     * The events a stopped subscriber receives when it resumes. One created {@code STOPPED} at a point in time first
     * replays the events retained before its create. With {@code LAST_PROCESSED}, it then receives the events
     * published while it was stopped, as live events.
     */
    private List<PublishedEvent> backlog(SubscriberV2 stopped, SubscriberV2 resumed, EventBusV2 bus,
                                         boolean lastProcessed) {
        String from = stopped.getResumeSequenceNumber();
        if (from == null) {
            return List.of();
        }
        retained.expire(bus.getArn(), retentionCutoff(bus));
        List<PublishedEvent> events = new ArrayList<>(
                stopped.isReplayPending() ? replayRange(bus, resumed, from) : List.of());
        if (lastProcessed && !hasEndPoint(resumed)) {
            retained.from(bus.getArn(), from).forEach(kept -> events.add(retainedAs(kept, "LIVE")));
        }
        return events;
    }

    /** The subscriber {@code SubscriberArn} names. */
    public SubscriberV2 describeSubscriber(JsonNode request, String region) {
        return requireSubscriber(requireText(request, "SubscriberArn"), region);
    }

    /**
     * One page of the Region's subscribers, or those of the bus {@code EventBusArn} names, whose name starts with
     * {@code NamePrefix}, in order of bus and then subscriber name.
     */
    public PaginatedResult<SubscriberV2> listSubscribers(JsonNode request, String region) {
        String namePrefix = optionalNamePrefix(request);
        String eventBusArn = text(request, "EventBusArn");
        EventBusV2 bus = eventBusArn == null ? null : requireEventBus(eventBusArn, region);
        List<SubscriberV2> listed = (bus == null ? subscribers.scan(key -> key.startsWith(region + "::"))
                : subscribersOf(bus, region)).stream()
                .filter(subscriber -> namePrefix == null || subscriber.getName().startsWith(namePrefix))
                .toList();
        // A revoked subscriber of a deleted bus can share both names with one on the new bus of that name.
        return page(listed, subscriber -> busName(subscriber.getEventBusArn()) + "::" + subscriber.getName() + "::"
                + subscriber.getArn(), request, "subscriber");
    }

    /**
     * Puts a subscriber back exactly as {@code snapshot} records it, under its own ARN, as a CloudFormation rollback
     * does for one its update deleted or changed in place. A subscriber under that ARN is overwritten; the restore
     * fails when its bus is gone or another subscriber holds its name on the bus.
     */
    public synchronized SubscriberV2 restoreSubscriber(SubscriberV2 snapshot, String region) {
        EventBusV2 bus = requireEventBus(snapshot.getEventBusArn(), region);
        String key = subscriberKey(region, bus.getName(), snapshot.getName());
        Optional<SubscriberV2> existing = subscribers.get(key);
        if (existing.isPresent() && !existing.get().getArn().equals(snapshot.getArn())) {
            throw resourceAlreadyExists();
        }
        subscribers.put(key, snapshot);
        return snapshot;
    }

    /** Deletes the subscriber {@code SubscriberArn} names. */
    public void deleteSubscriber(JsonNode request, String region) {
        deleteSubscriber(requireText(request, "SubscriberArn"), region);
    }

    public synchronized void deleteSubscriber(String subscriberArn, String region) {
        SubscriberV2 subscriber = requireSubscriber(subscriberArn, region);
        subscribers.delete(keyOf(subscriber, region));
        synchronized (invocationsLock) {
            OrderedQueue<EventBridgeV2Delivery.Batch> invocations = invocationsBySubscriber.remove(subscriberArn);
            if (invocations != null) {
                invocations.close();
            }
        }
    }

    public Optional<SubscriberV2> findSubscriber(String subscriberArn, String region) {
        return findSubscriber(subscriberArn, region, subscribers.accountId());
    }

    private Optional<SubscriberV2> findSubscriber(String subscriberArn, String region, String accountId) {
        return subscribers.scanForAccount(accountId, key -> key.startsWith(region + "::")).stream()
                .filter(subscriber -> subscriber.getArn().equals(subscriberArn))
                .findFirst();
    }

    public Optional<EventBusV2> findEventBus(String eventBusArn, String region) {
        return findEventBus(eventBusArn, region, buses.accountId());
    }

    private Optional<EventBusV2> findEventBus(String eventBusArn, String region, String accountId) {
        return Optional.ofNullable(busName(eventBusArn))
                .flatMap(name -> buses.getForAccount(accountId, storageKey(region, name)))
                .filter(bus -> bus.getArn().equals(eventBusArn));
    }

    /** The tags of the bus, subscriber or event source the exact ARN names, in the account and Region it names. */
    public Map<String, String> storedTags(String resourceArn) {
        if (!AwsArnUtils.isArnFor(resourceArn, "events")) {
            return Map.of();
        }
        return taggable(resourceArn).map(found -> new LinkedHashMap<>(found.tags())).orElseGet(LinkedHashMap::new);
    }

    /** Adds the tags {@code Tags} gives to the bus, subscriber or event source {@code ResourceArn} names. */
    public synchronized void tagResource(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("TagResource", request);
        JsonNode tags = request.get("Tags");
        List<String> keys = new ArrayList<>(tags.size());
        tags.propertyNames().iterator().forEachRemaining(keys::add);
        Taggable resource = findTaggable(request, region, keys, "tagged");
        if (tags.size() > MAX_TAGS) {
            throw SmithyValidationErrors.exception("InvalidInputException", "Value '"
                    + RequestConstraintCheck.hashOrderedMapText(tags)
                    + "' at 'addedTags' failed to satisfy constraint: Member must have length less than or equal to "
                    + MAX_TAGS);
        }
        Map<String, String> merged = new LinkedHashMap<>(resource.tags());
        tags.properties().forEach(tag -> merged.put(tag.getKey(), tag.getValue().stringValue(null)));
        requireStoredTagLimit(merged.size());
        resource.store().accept(merged);
    }

    /** Removes the tags {@code TagKeys} lists from the bus, subscriber or event source {@code ResourceArn} names. */
    public synchronized void untagResource(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("UntagResource", request);
        List<String> keys = new ArrayList<>(request.get("TagKeys").size());
        request.get("TagKeys").forEach(key -> keys.add(key.stringValue(null)));
        Taggable resource = findTaggable(request, region, keys, "untagged");
        if (keys.size() > MAX_TAGS) {
            throw SmithyValidationErrors.exception("InvalidInputException", "Value '" + keys
                    + "' at 'removedTagKeys' failed to satisfy constraint: Member must have length less than or equal to "
                    + MAX_TAGS);
        }
        Map<String, String> remaining = new LinkedHashMap<>(resource.tags());
        remaining.keySet().removeAll(keys);
        resource.store().accept(remaining);
    }

    /** The tags of the resource {@code ResourceArn} names, in the order AWS answers in. */
    public Map<String, String> listTagsForResource(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("ListTagsForResource", request);
        Map<String, String> stored = findTaggable(request, region, List.of(), null).tags();
        // AWS answers a copy of a HashMap filled in key order.
        Map<String, String> filled = new HashMap<>();
        stored.keySet().stream().sorted().forEach(key -> filled.put(key, stored.get(key)));
        return new HashMap<>(filled);
    }

    private record Taggable(Map<String, String> tags, boolean revoked, Consumer<Map<String, String>> store) {
    }

    /** {@code revokedVerb} is null for a read, which a revoked resource allows. */
    private Taggable findTaggable(JsonNode request, String region, List<String> keys, String revokedVerb) {
        String arn = request.get("ResourceArn").stringValue(null);
        eventSources.requireEndpointRegion(arn, region, "ResourceArn");
        refuseReservedTagKeys(keys);
        eventSources.requireOwnAccount(arn);
        Taggable resource = taggable(arn).orElseThrow(() -> taggableNotFound(arn, region));
        if (resource.revoked() && revokedVerb != null) {
            throw new AwsException("InvalidStateException", "Resource is revoked and cannot be " + revokedVerb, 409);
        }
        return resource;
    }

    static void refuseReservedTagKeys(Collection<String> keys) {
        if (keys.stream().anyMatch(key -> key.toLowerCase(Locale.ROOT).startsWith("aws:"))) {
            throw new AwsException("AccessDeniedException",
                    "Not authorized to set or remove tag keys with the reserved 'aws:' prefix", 403);
        }
    }

    static void requireStoredTagLimit(int count) {
        if (count > MAX_STORED_TAGS) {
            throw new AwsException("LimitExceededException",
                    "The maximum number of tags for this resource was exceeded.", 400);
        }
    }

    /** AWS answers the tag limit, not the mismatch, for a ClientToken an earlier create used for another name. */
    private static <T> void requireTagLimitBeforeMismatch(List<T> candidates, String clientToken,
                                                          Function<T, String> tokenOf, Function<T, String> nameOf,
                                                          String name, int tagCount) {
        if (clientToken != null && candidates.stream().anyMatch(
                candidate -> clientToken.equals(tokenOf.apply(candidate)) && !name.equals(nameOf.apply(candidate)))) {
            requireStoredTagLimit(tagCount);
        }
    }

    /** The bus, subscriber or event source the exact ARN names, in the account and Region the ARN names. */
    private Optional<Taggable> taggable(String resourceArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        String region = arn.region();
        String account = arn.accountId();
        return switch (arn.resource().split("/")[0]) {
            case "event-busv2" -> findEventBus(resourceArn, region, account).map(bus -> new Taggable(bus.getTags(),
                    false, tags -> {
                        EventBusV2 changed = copyOf(bus);
                        changed.setTags(tags);
                        buses.putForAccount(account, storageKey(region, bus.getName()), changed);
                    }));
            case "subscriber" -> findSubscriber(resourceArn, region, account).map(subscriber -> new Taggable(
                    subscriber.getTags(), subscriber.isRevoked(), tags -> {
                        SubscriberV2 changed = copyOf(subscriber);
                        changed.setTags(tags);
                        subscribers.putForAccount(account, keyOf(subscriber, region, account), changed);
                    }));
            case "event-sourcev2" -> eventSources.lookup(resourceArn, region, account).map(source -> new Taggable(
                    source.getTags(), source.isRevoked(), tags -> eventSources.storeTags(source, tags, region,
                    account)));
            default -> Optional.empty();
        };
    }

    /** What AWS answers for an ARN {@link #taggable} finds nothing under, which depends on the resource kind. */
    private AwsException taggableNotFound(String arn, String region) {
        return switch (AwsArnUtils.parse(arn).resource().split("/")[0]) {
            case "event-busv2" -> buses.get(storageKey(region, busName(arn))).isPresent()
                    ? EventBridgeV2EventSources.busNotFound(busName(arn)) : EventBridgeV2EventSources.busMissing();
            case "subscriber" -> new AwsException("ResourceNotFoundException", "Subscriber not found: " + arn, 404);
            default -> EventBridgeV2EventSources.notFound(arn);
        };
    }

    // ──────────────────────────── Event sources ────────────────────────────

    public EventSourceV2 createEventSource(JsonNode request, String region) {
        EventSourceV2 source = storeEventSource(request, region);
        if (source.getWebhookHostId() != null) {
            eventSources.coverWebhookHosts(region);
        }
        return source;
    }

    private synchronized EventSourceV2 storeEventSource(JsonNode request, String region) {
        return eventSources.create(request, region, name -> buses.get(storageKey(region, name)));
    }

    public EventSourceV2 describeEventSource(JsonNode request, String region) {
        EventSourceV2 source = findEventSource(request, region);
        if (source.getWebhookHostId() != null) {
            eventSources.coverWebhookHosts(region);
        }
        return source;
    }

    private synchronized EventSourceV2 findEventSource(JsonNode request, String region) {
        EventSourceV2 source = eventSources.describe(request, region);
        if ("CREATE_FAILED".equals(source.getState()) && findEventBus(source.getEventBusArn(), region).isEmpty()) {
            throw EventBridgeV2EventSources.busMissing();
        }
        return source;
    }

    public synchronized EventSourceV2 updateEventSource(JsonNode request, String region) {
        return eventSources.update(request, region, name -> buses.get(storageKey(region, name)));
    }

    public synchronized String rotateWebhookCredentials(JsonNode request, String region) {
        return eventSources.rotateCredentials(request, region);
    }

    public synchronized void deleteEventSource(JsonNode request, String region) {
        eventSources.delete(request, region);
    }

    /**
     * One page of the Region's event sources, or those of the bus {@code EventBusArn} names, whose name starts
     * with {@code NamePrefix}, in order of the ids in their ARNs.
     */
    public synchronized PaginatedResult<EventSourceV2> listEventSources(JsonNode request, String region) {
        return eventSources.list(request, region, name -> buses.get(storageKey(region, name)));
    }

    /**
     * Revokes the event source or the subscriber {@code Arn} names, for good. The resource stays and can be
     * described, listed and deleted, but it takes no more events and cannot be updated.
     */
    public synchronized String revokeResource(JsonNode request, String region) {
        EventBridgeV2RequestShapes.check("RevokeResource", request);
        String arn = request.get("Arn").stringValue(null);
        eventSources.checkArn(arn, region, "Arn");
        if (AwsArnUtils.parse(arn).resource().startsWith("subscriber/")) {
            revokeSubscriber(arn, region);
        } else {
            eventSources.revoke(arn, region);
        }
        return arn;
    }

    private void revokeSubscriber(String subscriberArn, String region) {
        SubscriberV2 subscriber = findSubscriber(subscriberArn, region)
                .orElseThrow(EventBridgeV2EventSources::accessDenied);
        if (subscriber.isRevoked()) {
            return;
        }
        SubscriberV2 revoked = copyOf(subscriber);
        revoked.setRevoked(true);
        revoked.setLastModifiedTime(clock.instant());
        subscribers.put(keyOf(subscriber, region), revoked);
    }

    private static EventBusV2 copyOf(EventBusV2 bus) {
        EventBusV2 copy = new EventBusV2();
        copy.setName(bus.getName());
        copy.setArn(bus.getArn());
        copy.setDescription(bus.getDescription());
        copy.setKmsKeyIdentifier(bus.getKmsKeyIdentifier());
        copy.setRetentionPeriodInDays(bus.getRetentionPeriodInDays());
        copy.setState(bus.getState());
        copy.setCreationTime(bus.getCreationTime());
        copy.setLastModifiedTime(bus.getLastModifiedTime());
        copy.setTags(bus.getTags());
        copy.setClientToken(bus.getClientToken());
        copy.setCreateRequest(bus.getCreateRequest());
        copy.setSequenceNumber(bus.getSequenceNumber());
        copy.setPolicyDocument(bus.getPolicyDocument());
        copy.setPolicyPrincipalIds(bus.getPolicyPrincipalIds());
        copy.setPolicyRevisionId(bus.getPolicyRevisionId());
        return copy;
    }

    private static SubscriberV2 copyOf(SubscriberV2 subscriber) {
        SubscriberV2 copy = new SubscriberV2();
        copy.setName(subscriber.getName());
        copy.setArn(subscriber.getArn());
        copy.setEventBusArn(subscriber.getEventBusArn());
        copy.setDescription(subscriber.getDescription());
        copy.setType(subscriber.getType());
        copy.setStartingPosition(subscriber.getStartingPosition());
        copy.setState(subscriber.getState());
        copy.setPointInTimeConfiguration(subscriber.getPointInTimeConfiguration());
        copy.setInvokeConfiguration(subscriber.getInvokeConfiguration());
        copy.setFilterConfiguration(subscriber.getFilterConfiguration());
        copy.setTransformer(subscriber.getTransformer());
        copy.setBatchConfiguration(subscriber.getBatchConfiguration());
        copy.setRetryPolicy(subscriber.getRetryPolicy());
        copy.setOnFailureConfiguration(subscriber.getOnFailureConfiguration());
        copy.setLogConfiguration(subscriber.getLogConfiguration());
        copy.setCreationTime(subscriber.getCreationTime());
        copy.setLastModifiedTime(subscriber.getLastModifiedTime());
        copy.setTags(subscriber.getTags());
        copy.setClientToken(subscriber.getClientToken());
        copy.setCreateRequest(subscriber.getCreateRequest());
        copy.setRevoked(subscriber.isRevoked());
        copy.setResumeSequenceNumber(subscriber.getResumeSequenceNumber());
        copy.setReplayPending(subscriber.isReplayPending());
        return copy;
    }

    public String webhookUrl(EventSourceV2 source) {
        return eventSources.webhookUrl(source);
    }

    // ──────────────────────────── Events ────────────────────────────

    /** The outcome of one {@code PutEvents} entry: its id and sequence number, or why it was refused. */
    public record PutEventsResult(String eventId, String sequenceNumber, String successCode, String errorCode,
                                  String errorMessage) {
        PutEventsResult deduplicated() {
            return new PutEventsResult(eventId, sequenceNumber, "DEDUPLICATED", null, null);
        }
    }

    /**
     * Accepts each entry as an event in the EventBridge envelope and delivers it to every running subscriber of the
     * bus whose filters it matches. An entry without {@code Detail}, or with one that is not a JSON object, is
     * refused on its own.
     */
    public List<PutEventsResult> putEvents(JsonNode request, String region) {
        JsonNode entries = request.path("Entries");
        for (JsonNode entry : entries) {
            if (entry.isObject() && entry.hasNonNull("Time") && !entry.get("Time").isNumber()) {
                throw new AwsException("SerializationException", null, 400);
            }
        }
        EventBridgeV2RequestShapes.check("PutEvents", request);
        String eventBusArn = text(request, "EventBusArn");
        checkOwnBus(eventBusArn, region);
        List<Instant> times = new ArrayList<>();
        for (JsonNode entry : entries) {
            times.add(AwsJsonTimestamp.epochSeconds(entry, "Time", "InvalidInputException"));
        }
        boolean contentBased = contentBasedDeduplication(request);
        List<Draft> drafts = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            JsonNode entry = entries.get(i);
            if (!entry.hasNonNull("Detail")) {
                drafts.add(Draft.refused("ValidationError", "PutEvents entry requires Detail"));
                continue;
            }
            JsonNode detail = detail(entry);
            if (detail == null) {
                drafts.add(Draft.refused("MalformedDetail", "Detail is not valid JSON"));
                continue;
            }
            Instant time = times.get(i);
            EventIds ids = idsOf(entry, contentBased, () -> contentHash(entry));
            drafts.add(new Draft(null, ids, (bus, sequenceNumber) -> envelope(bus, entry, time, detail,
                    sequenceNumber, ids.deduplicationId(), ids.eventGroupId())));
        }
        return publish(eventBusArn, region, drafts);
    }

    /** As {@link #putRawEvents(JsonNode, String, RawEvents.OpenFormat)}, for a request without a schema registry. */
    public List<PutEventsResult> putRawEvents(JsonNode request, String region) {
        return putRawEvents(request, region, (registry, contentType, data) ->
                RawEvents.Entry.refused("SchemaRegistryConfiguration is required for open-format events"));
    }

    /** Publishes each entry's JSON or bytes as an event of its own shape. An invalid entry is refused on its own. */
    public List<PutEventsResult> putRawEvents(JsonNode request, String region, RawEvents.OpenFormat openFormat) {
        EventBridgeV2RequestShapes.check("PutRawEvents", request);
        String eventBusArn = text(request, "EventBusArn");
        checkOwnBus(eventBusArn, region);
        JsonNode entries = request.path("Entries");
        long rawSize = 0;
        for (JsonNode entry : entries) {
            rawSize += RawEvents.size(entry);
        }
        requireTotalSize(rawSize);
        List<RawEvents.Entry> reads = new ArrayList<>();
        long totalSize = 0;
        for (JsonNode entry : entries) {
            RawEvents.Entry read = RawEvents.read(request, entry, openFormat);
            reads.add(read);
            if (read.size() != RawEvents.NOT_COUNTED) {
                totalSize += read.size() + RawEvents.metadataSize(RawEvents.metadata(entry));
            }
        }
        requireTotalSize(totalSize);
        boolean contentBased = contentBasedDeduplication(request);
        List<Draft> drafts = new ArrayList<>();
        for (int i = 0; i < reads.size(); i++) {
            JsonNode entry = entries.get(i);
            RawEvents.Entry read = reads.get(i);
            if (read.refusal() != null) {
                drafts.add(Draft.refused("ValidationError", read.refusal()));
                continue;
            }
            EventIds ids = idsOf(entry, contentBased, () -> RawEvents.contentHash(entry));
            drafts.add(new Draft(null, ids, (bus, sequenceNumber) -> RawEvents.event(read, entry, ids,
                    clock.instant(), UUID.randomUUID().toString(), sequenceNumber)));
        }
        return publish(eventBusArn, region, drafts);
    }

    /** Publishes events a subscriber forwards from another bus, as {@code PutRawEvents} publishes its entries. */
    List<PutEventsResult> forwardEvents(String eventBusArn, List<ForwardedEvent> events, boolean contentBased) {
        String region = AwsArnUtils.parse(eventBusArn).region();
        long totalSize = 0;
        for (ForwardedEvent forwarded : events) {
            totalSize += RawEvents.size(forwarded.data(), forwarded.metadata());
        }
        requireTotalSize(totalSize);
        List<Draft> drafts = new ArrayList<>();
        for (ForwardedEvent forwarded : events) {
            RawEvents.Entry read = RawEvents.readForwarded(forwarded.contentType(), forwarded.data());
            if (read.refusal() != null) {
                drafts.add(Draft.refused("ValidationError", read.refusal()));
                continue;
            }
            String deduplicationId;
            if (contentBased) {
                deduplicationId = WebhookEvents.contentHash(forwarded.data(), forwarded.metadata());
            } else if (forwarded.deduplicationId() != null) {
                deduplicationId = forwarded.deduplicationId();
            } else {
                deduplicationId = UUID.randomUUID().toString();
            }
            EventIds ids = new EventIds(forwarded.groupId() == null ? deduplicationId : forwarded.groupId(),
                    deduplicationId);
            drafts.add(new Draft(null, ids, (bus, sequenceNumber) -> {
                Map<String, String> afterIngestion = new LinkedHashMap<>();
                if (forwarded.source() != null) {
                    afterIngestion.put("aws:Source", forwarded.source());
                }
                if (forwarded.detailType() != null) {
                    afterIngestion.put("aws:DetailType", forwarded.detailType());
                }
                PublishedEvent event = WebhookEvents.event(read.data(), read.rawData(), forwarded.metadata(), ids,
                        forwarded.contentType(), afterIngestion, clock.instant(),
                        UUID.randomUUID().toString(), sequenceNumber);
                return new PublishedEvent(event.data(), event.metadata(), event.systemMetadata(), event.rawData(),
                        forwarded.forwardedFrom(), forwarded.awsService(), false);
            }));
        }
        if (drafts.stream().anyMatch(draft -> draft.refusal() == null)) {
            EventBridgeV2EventSources.requireBus(eventBusArn, name -> buses.get(storageKey(region, name)));
        }
        return publish(eventBusArn, region, drafts);
    }

    private static void requireTotalSize(long totalSize) {
        if (totalSize > RawEvents.MAX_TOTAL_BYTES) {
            throw RawEvents.overTheSizeLimit();
        }
    }

    /** An entry ready to publish, or the refusal that stands for it in the results. */
    private record Draft(PutEventsResult refusal, EventIds ids,
                         BiFunction<EventBusV2, String, PublishedEvent> build) {

        static Draft refused(String errorCode, String errorMessage) {
            return new Draft(new PutEventsResult(null, null, null, errorCode, errorMessage), null, null);
        }
    }

    private static EventIds idsOf(JsonNode entry, boolean contentBased, Supplier<String> contentHash) {
        JsonNode supplied = entry.path("SystemMetadata");
        String deduplicationId;
        if (contentBased) {
            deduplicationId = contentHash.get();
        } else if (supplied.hasNonNull("DeduplicationId")) {
            deduplicationId = JsonNodes.asText(supplied.get("DeduplicationId"));
        } else {
            deduplicationId = UUID.randomUUID().toString();
        }
        String eventGroupId = supplied.hasNonNull("EventGroupId")
                ? JsonNodes.asText(supplied.get("EventGroupId")) : deduplicationId;
        return new EventIds(eventGroupId, deduplicationId);
    }

    private void checkOwnBus(String eventBusArn, String region) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(eventBusArn);
        if (!arn.region().equals(region) || !regionResolver.partitionForRegion(region).equals(arn.partition())) {
            throw new AwsException("InvalidInputException",
                    "The region or partition in EventBusArn does not match this endpoint", 400);
        }
        if (!arn.accountId().equals(buses.accountId())) {
            throw new AwsException("AccessDeniedException", "Access denied.", 403);
        }
    }

    private List<PutEventsResult> publish(String eventBusArn, String region, List<Draft> drafts) {
        if (drafts.stream().allMatch(draft -> draft.refusal() != null)) {
            return drafts.stream().map(Draft::refusal).toList();
        }
        List<PutEventsResult> results = new ArrayList<>();
        List<Map.Entry<SubscriberV2, PublishedEvent>> deliveries = new ArrayList<>();
        List<PublishedEvent> accepted = new ArrayList<>();
        OrderedQueue<BusDelivery> ordered;
        synchronized (this) {
            EventBusV2 bus = requireEventBus(eventBusArn, region);
            List<SubscriberV2> running = takingLiveEvents(bus, region);
            Map<EventIds, PutEventsResult> publishedInCall = new LinkedHashMap<>();
            long block = 0;
            for (Draft draft : drafts) {
                if (draft.refusal() != null) {
                    results.add(draft.refusal());
                    continue;
                }
                EventIds key = draft.ids();
                PutEventsResult first = publishedInCall.get(key);
                if (first == null) {
                    first = putEventsDeduplication.seen(bus.getArn(), key);
                }
                if (first != null) {
                    results.add(first.deduplicated());
                    continue;
                }
                if (publishedInCall.isEmpty()) {
                    block = nextSequenceBlock(bus);
                }
                String sequenceNumber = sequenceNumberOf(block + publishedInCall.size());
                PublishedEvent event = accept(running, deliveries, draft.build().apply(bus, sequenceNumber));
                accepted.add(event);
                PutEventsResult published = new PutEventsResult(
                        JsonNodes.asText(event.systemMetadata().get("aws:EventId")),
                        JsonNodes.asText(event.systemMetadata().get("aws:SequenceNumber")), "PUBLISHED", null, null);
                publishedInCall.put(key, published);
                results.add(published);
            }
            ordered = enqueue(bus, region, deliveries);
            accepted.forEach(kept -> retain(bus, kept));
            publishedInCall.forEach((key, result) -> putEventsDeduplication.record(bus.getArn(), key, result));
        }
        send(ordered);
        return results;
    }

    /**
     * Accepts an event a webhook event source received on the bus and delivers it to every running subscriber whose
     * filters it matches, as {@code PutEvents} does. {@code build} makes the event from the sequence number the bus
     * gives it.
     */
    PublishedEvent publishWebhookEvent(String eventBusArn, String region, Function<String, PublishedEvent> build) {
        List<Map.Entry<SubscriberV2, PublishedEvent>> deliveries = new ArrayList<>();
        PublishedEvent event;
        OrderedQueue<BusDelivery> ordered;
        synchronized (this) {
            EventBusV2 bus = requireEventBus(eventBusArn, region);
            List<SubscriberV2> running = takingLiveEvents(bus, region);
            event = accept(running, deliveries, build.apply(sequenceNumberOf(nextSequenceBlock(bus))));
            ordered = enqueue(bus, region, deliveries);
            retain(bus, event);
        }
        send(ordered);
        return event;
    }

    /**
     * Accepts an event that an AWS service sent to the default bus and that the managed rule of the event source
     * {@code ruleArn} names forwards here. A source that is gone or revoked takes nothing, and a bus takes one event per
     * event id, as AWS delivered one when several sources of a service shared a bus.
     */
    public void forwardServiceEvent(String eventBusArn, String ruleArn, String eventJson) {
        AwsArnUtils.Arn bus = AwsArnUtils.parse(eventBusArn);
        RequestScopes.runAs(bus.accountId(), bus.region(), () -> {
            if (!eventSources.takesServiceEvents(eventBusArn, bus.region(), ruleArn)) {
                LOG.debugv("Rule {0} is not the managed rule of an event source of {1}", ruleArn, eventBusArn);
                return;
            }
            JsonNode data = parseServiceEvent(eventJson);
            String eventId = JsonNodes.asText(data.path("id"));
            if (!serviceEventDeduplication.firstSeen(eventBusArn, eventId)) {
                return;
            }
            try {
                publishWebhookEvent(eventBusArn, bus.region(), sequenceNumber -> serviceEvent(data, sequenceNumber));
            } catch (RuntimeException e) {
                serviceEventDeduplication.forget(eventBusArn, eventId);
                throw e;
            }
        });
    }

    private static JsonNode parseServiceEvent(String eventJson) {
        try {
            return MAPPER.readTree(eventJson);
        } catch (JacksonException e) {
            throw new IllegalStateException("The event a rule forwards is not JSON", e);
        }
    }

    private PublishedEvent serviceEvent(JsonNode data, String sequenceNumber) {
        String eventId = JsonNodes.asText(data.path("id"));
        ObjectNode system = JsonNodeFactory.instance.objectNode();
        system.put("EventGroupId", eventId);
        system.put("DeduplicationId", eventId);
        system.put("ContentType", PUT_EVENTS_CONTENT_TYPE);
        system.put("aws:IngestionTime", WebhookEvents.INGESTION_TIME.format(clock.instant()));
        system.put("aws:Source", JsonNodes.asText(data.path("source")));
        system.put("aws:DetailType", JsonNodes.asText(data.path("detail-type")));
        system.put("aws:EventId", UUID.randomUUID().toString());
        system.put("aws:SequenceNumber", sequenceNumber);
        system.put("aws:DeliveryType", "LIVE");
        return new PublishedEvent(data, JsonNodeFactory.instance.objectNode(), system, null, List.of(), true, false);
    }

    /** AWS starts a new bus at 3000 and moves it by 1000 per publish. */
    private static long nextSequenceBlock(EventBusV2 bus) {
        long block = followingSequenceBlock(bus);
        bus.setSequenceNumber(block);
        return block;
    }

    private static long followingSequenceBlock(EventBusV2 bus) {
        return Math.max(bus.getSequenceNumber() + 1000, 3000);
    }

    private static String followingSequenceNumber(EventBusV2 bus) {
        return sequenceNumberOf(followingSequenceBlock(bus));
    }

    private static String sequenceNumberOf(long counter) {
        return "1" + String.format(Locale.ROOT, "%019d", counter);
    }

    private List<SubscriberV2> takingLiveEvents(EventBusV2 bus, String region) {
        return subscribersOf(bus, region).stream()
                .filter(subscriber -> RUNNING.equals(subscriber.getState()) && !subscriber.isRevoked()
                        && !hasEndPoint(subscriber))
                .toList();
    }

    private static boolean hasEndPoint(SubscriberV2 subscriber) {
        JsonNode configuration = subscriber.getPointInTimeConfiguration();
        return "POINT_IN_TIME".equals(subscriber.getStartingPosition())
                && configuration != null && configuration.hasNonNull("EndPoint");
    }

    private Instant retentionCutoff(EventBusV2 bus) {
        return clock.instant().minus(Objects.requireNonNullElse(bus.getRetentionPeriodInDays(), 1), ChronoUnit.DAYS);
    }

    Instant retentionWindowStart(EventBusV2 bus) {
        Instant cutoff = retentionCutoff(bus);
        return bus.getCreationTime().isAfter(cutoff) ? bus.getCreationTime() : cutoff;
    }

    private void retain(EventBusV2 bus, PublishedEvent event) {
        String sequenceNumber = JsonNodes.asText(event.systemMetadata().get("aws:SequenceNumber"));
        RetainedEventV2 kept = new RetainedEventV2();
        kept.setEventBusArn(bus.getArn());
        kept.setSequenceNumber(sequenceNumber);
        kept.setIngestionTime(Instant.parse(JsonNodes.asText(event.systemMetadata().get("aws:IngestionTime"))));
        kept.setData(event.data());
        kept.setMetadata(event.metadata());
        kept.setSystemMetadata(event.systemMetadata());
        kept.setRawData(event.rawData());
        kept.setForwardedFrom(event.forwardedFrom());
        kept.setAwsService(event.awsService());
        retained.add(bus.getArn(), kept);
        retained.expire(bus.getArn(), retentionCutoff(bus));
    }

    private List<PublishedEvent> replayRange(EventBusV2 bus, SubscriberV2 subscriber, String before) {
        JsonNode configuration = subscriber.getPointInTimeConfiguration();
        Instant start = "HORIZON".equals(configuration.path("PointType").stringValue(null)) ? null
                : AwsJsonTimestamp.epochSeconds(configuration, "StartingPoint", "InvalidInputException");
        Instant end = AwsJsonTimestamp.epochSeconds(configuration, "EndPoint", "InvalidInputException");
        retained.expire(bus.getArn(), retentionCutoff(bus));
        return retained.range(bus.getArn(), start, end, before).stream()
                .map(kept -> retainedAs(kept, "REPLAY"))
                .toList();
    }

    /** Queues the events behind the bus's earlier live deliveries, so a FIFO subscriber gets them in sequence order. */
    private OrderedQueue<BusDelivery> enqueueRetained(EventBusV2 bus, SubscriberV2 subscriber,
                                                      List<PublishedEvent> events) {
        Map<String, List<PublishedEvent>> blocks = new LinkedHashMap<>();
        for (PublishedEvent event : events) {
            if (SubscriberFilters.matches(subscriber.getFilterConfiguration(), event)) {
                String sequenceNumber = JsonNodes.asText(event.systemMetadata().get("aws:SequenceNumber"));
                blocks.computeIfAbsent(sequenceNumber.substring(0, sequenceNumber.length() - 3),
                        block -> new ArrayList<>()).add(event);
            }
        }
        if (blocks.isEmpty()) {
            return null;
        }
        OrderedQueue<EventBridgeV2Delivery.Batch> invocations = invocationsOf(subscriber);
        OrderedQueue<BusDelivery> ordered = deliveriesOf(bus);
        ordered.addAll(blocks.values().stream().map(block -> new BusDelivery(subscriber, block, invocations)).toList());
        return ordered;
    }

    private OrderedQueue<BusDelivery> deliveriesOf(EventBusV2 bus) {
        return deliveriesByBus.computeIfAbsent(bus.getArn(), arn -> new OrderedQueue<>());
    }

    private static PublishedEvent retainedAs(RetainedEventV2 kept, String deliveryType) {
        ObjectNode system = ((ObjectNode) kept.getSystemMetadata()).deepCopy();
        system.put("aws:DeliveryType", deliveryType);
        return new PublishedEvent(kept.getData(), (ObjectNode) kept.getMetadata(), system, kept.getRawData(),
                kept.getForwardedFrom(), kept.isAwsService(), true);
    }

    private PublishedEvent accept(List<SubscriberV2> running,
                                  List<Map.Entry<SubscriberV2, PublishedEvent>> deliveries, PublishedEvent event) {
        for (SubscriberV2 subscriber : running) {
            if (SubscriberFilters.matches(subscriber.getFilterConfiguration(), event)) {
                deliveries.add(Map.entry(subscriber, event));
            }
        }
        return event;
    }

    private OrderedQueue<BusDelivery> enqueue(EventBusV2 bus, String region,
            List<Map.Entry<SubscriberV2, PublishedEvent>> deliveries) {
        buses.put(storageKey(region, bus.getName()), bus);
        OrderedQueue<BusDelivery> ordered = deliveriesOf(bus);
        Map<String, BusDelivery> perSubscriber = new LinkedHashMap<>();
        for (Map.Entry<SubscriberV2, PublishedEvent> delivered : deliveries) {
            perSubscriber.computeIfAbsent(delivered.getKey().getArn(),
                    arn -> new BusDelivery(delivered.getKey(), new ArrayList<>(), null)).events()
                    .add(delivered.getValue());
        }
        ordered.addAll(perSubscriber.values());
        return ordered;
    }

    /**
     * Sends a bus's queued deliveries, each subscriber's events of one publish together, in the order {@code PutEvents}
     * queued them, which is sequence order, holding the bus's sending lock, so a request that took later sequence
     * numbers never sends ahead of an earlier one. Every
     * caller drains after queueing its own deliveries, so none is left queued, and a caller returns only once its own
     * have been sent, by itself or by the caller that held the lock before it. Sending a queue's batches means its
     * first attempt. A topic's or a function's batches, and the retained events a subscriber starts with, are queued
     * to be sent in the background.
     */
    private void send(OrderedQueue<BusDelivery> ordered) {
        ordered.drain(next -> {
            try {
                if (next.invocations() != null) {
                    handOff(next.subscriber(), next.invocations(),
                            List.of(EventBridgeV2Delivery.waiting(next.subscriber(), next.events())));
                } else {
                    deliverBatches(next.subscriber(), delivery.deliver(next.subscriber(), next.events()));
                }
            } catch (RuntimeException e) {
                LOG.warnv(e, "EventBridge V2 subscriber {0} failed to deliver {1} events", next.subscriber().getArn(),
                        next.events().size());
            }
        });
    }

    /**
     * Retained events carry the queue the subscriber had when they were queued, so deleting the subscriber
     * meanwhile drops them. Live events carry none.
     */
    private record BusDelivery(SubscriberV2 subscriber, List<PublishedEvent> events,
                               OrderedQueue<EventBridgeV2Delivery.Batch> invocations) {
    }

    private void deliverBatches(SubscriberV2 subscriber, List<EventBridgeV2Delivery.Batch> batches) {
        if (batches.isEmpty()) {
            return;
        }
        if (TargetType.of(subscriber) == TargetType.QUEUE) {
            sendToQueue(subscriber, batches);
        } else {
            queueInvocations(subscriber, batches);
        }
    }

    private void queueInvocations(SubscriberV2 subscriber, List<EventBridgeV2Delivery.Batch> batches) {
        OrderedQueue<EventBridgeV2Delivery.Batch> invocations = invocationsFor(subscriber, batches);
        startWorker(subscriber, invocations);
    }

    private void startWorker(SubscriberV2 subscriber, OrderedQueue<EventBridgeV2Delivery.Batch> invocations) {
        String name = switch (TargetType.of(subscriber)) {
            case FUNCTION -> "eventbridgev2-lambda-delivery";
            case QUEUE -> "eventbridgev2-queue-delivery";
            case TOPIC -> "eventbridgev2-topic-delivery";
            case BUS -> "eventbridgev2-bus-delivery";
            case CLASSIC_BUS -> "eventbridgev2-classic-bus-delivery";
            case UNIVERSAL -> "eventbridgev2-universal-delivery";
        };
        invocations.drainInBackground(batch -> delivery.invoke(batch, invocations), name);
    }

    /**
     * Makes the first attempt of a queue's batches on the calling thread, so the messages are in the queue when the
     * publish returns. A failed batch retries in the background. An UNORDERED subscriber's later batches are still
     * attempted at once. A FIFO subscriber's failed batch and the batches after it go to its worker, which also takes
     * the batches of later publishes until it is idle, so no batch is attempted ahead of one that is waiting.
     */
    private void sendToQueue(SubscriberV2 subscriber, List<EventBridgeV2Delivery.Batch> batches) {
        boolean ordered = "FIFO".equals(subscriber.getType());
        OrderedQueue<EventBridgeV2Delivery.Batch> scope;
        boolean joined;
        synchronized (invocationsLock) {
            scope = invocationsBySubscriber.computeIfAbsent(subscriber.getArn(), arn -> new OrderedQueue<>());
            joined = ordered && scope.isBusy();
            if (joined) {
                scope.addAll(batches);
            }
        }
        if (joined) {
            startWorker(subscriber, scope);
            return;
        }
        Deque<EventBridgeV2Delivery.Batch> pending = new ArrayDeque<>(batches);
        while (!pending.isEmpty()) {
            if (scope.isClosed()) {
                LOG.debugv("EventBridge V2 subscriber {0} dropped its batches: the subscriber is gone",
                        subscriber.getArn());
                return;
            }
            EventBridgeV2Delivery.Batch batch = pending.poll();
            if (batch.waiting()) {
                pending.addAll(delivery.split(subscriber, batch.published()));
                continue;
            }
            Instant firstAttempt = clock.instant();
            EventBridgeV2Delivery.Failure failure = delivery.attempt(batch);
            if (failure == null) {
                continue;
            }
            if (ordered) {
                List<EventBridgeV2Delivery.Batch> remaining = new ArrayList<>();
                remaining.add(batch.withFailure(failure, firstAttempt));
                remaining.addAll(pending);
                handOff(subscriber, scope, remaining);
                return;
            }
            delivery.retryInBackground(batch, scope, failure);
        }
    }

    private void handOff(SubscriberV2 subscriber, OrderedQueue<EventBridgeV2Delivery.Batch> scope,
                         List<EventBridgeV2Delivery.Batch> batches) {
        synchronized (invocationsLock) {
            if (scope.isClosed()) {
                LOG.debugv("EventBridge V2 subscriber {0} dropped its batches: the subscriber is gone",
                        subscriber.getArn());
                return;
            }
            scope.addAll(batches);
        }
        startWorker(subscriber, scope);
    }

    private OrderedQueue<EventBridgeV2Delivery.Batch> invocationsFor(SubscriberV2 subscriber,
                                                                     List<EventBridgeV2Delivery.Batch> batches) {
        synchronized (invocationsLock) {
            OrderedQueue<EventBridgeV2Delivery.Batch> invocations = invocationsOf(subscriber);
            invocations.addAll(batches);
            return invocations;
        }
    }

    private OrderedQueue<EventBridgeV2Delivery.Batch> invocationsOf(SubscriberV2 subscriber) {
        synchronized (invocationsLock) {
            return invocationsBySubscriber.computeIfAbsent(subscriber.getArn(), arn -> new OrderedQueue<>());
        }
    }

    OrderedQueue<EventBridgeV2Delivery.Batch> waitingInvocations(String subscriberArn) {
        return invocationsBySubscriber.get(subscriberArn);
    }

    private PublishedEvent envelope(EventBusV2 bus, JsonNode entry, Instant time, JsonNode detail,
                                    String sequenceNumber, String deduplicationId, String eventGroupId) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(bus.getArn());
        Instant ingested = clock.instant();
        String eventId = UUID.randomUUID().toString();

        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("version", "0");
        data.put("id", eventId);
        data.put("detail-type", JsonNodes.asText(entry.get("DetailType")));
        data.put("source", JsonNodes.asText(entry.get("Source")));
        data.put("account", arn.accountId());
        data.put("time", (time == null ? ingested : time).truncatedTo(ChronoUnit.SECONDS).toString());
        data.put("region", arn.region());
        data.set("resources", entry.has("Resources") && entry.get("Resources").isArray()
                ? entry.get("Resources") : JsonNodeFactory.instance.arrayNode());
        data.set("detail", detail);

        ObjectNode system = JsonNodeFactory.instance.objectNode();
        system.put("EventGroupId", eventGroupId);
        system.put("DeduplicationId", deduplicationId);
        system.put("ContentType", PUT_EVENTS_CONTENT_TYPE);
        system.put("aws:IngestionTime", WebhookEvents.INGESTION_TIME.format(ingested));
        system.put("aws:Source", JsonNodes.asText(entry.get("Source")));
        system.put("aws:DetailType", JsonNodes.asText(entry.get("DetailType")));
        system.put("aws:EventId", eventId);
        system.put("aws:SequenceNumber", sequenceNumber);
        system.put("aws:DeliveryType", "LIVE");
        return new PublishedEvent(data, JsonNodeFactory.instance.objectNode(), system);
    }

    /** Whether {@code DeduplicationConfiguration} asks for {@code CONTENT_BASED}. */
    private static boolean contentBasedDeduplication(JsonNode request) {
        return request.hasNonNull("DeduplicationConfiguration");
    }

    /** The hash of the entry's Source, DetailType, Detail as sent and Resources. Time is left out. */
    private static String contentHash(JsonNode entry) {
        ContentHashEncoder encoded = new ContentHashEncoder()
                .text(JsonNodes.asText(entry.get("Source")))
                .text(JsonNodes.asText(entry.get("DetailType")))
                .text(JsonNodes.asText(entry.get("Detail")));
        JsonNode resources = entry.get("Resources");
        if (resources == null || resources.isNull()) {
            encoded.count(-1);
        } else {
            encoded.count(resources.size());
            for (JsonNode resource : resources) {
                encoded.text(JsonNodes.asText(resource));
            }
        }
        return encoded.sha256Hex();
    }

    /** The entry's detail as a JSON object, or null when it is not one. */
    private static JsonNode detail(JsonNode entry) {
        JsonNode detail = entry.get("Detail");
        try {
            JsonNode parsed = MAPPER.readTree(JsonNodes.asText(detail));
            return parsed != null && parsed.isObject() ? parsed : null;
        } catch (Exception ignored) {
            // A Detail that is not JSON is the caller's error, reported as that entry's MalformedDetail result.
            return null;
        }
    }

    @Override
    public void clear() {
        buses.clear();
        subscribers.clear();
        retained.clear();
        deliveriesByBus.values().forEach(OrderedQueue::clear);
        deliveriesByBus.clear();
        synchronized (invocationsLock) {
            invocationsBySubscriber.values().forEach(OrderedQueue::close);
            invocationsBySubscriber.clear();
        }
        serviceEventDeduplication.clear();
        putEventsDeduplication.clear();
    }

    // ──────────────────────────── Subscriber settings ────────────────────────────

    /**
     * A subscriber's settings in the shape of the request that sets them, for an update to overlay and for a delivery
     * to read as the request condition key table names their members.
     */
    static ObjectNode currentSettings(SubscriberV2 subscriber) {
        ObjectNode settings = JsonNodeFactory.instance.objectNode();
        if (subscriber.getDescription() != null) {
            settings.put("Description", subscriber.getDescription());
        }
        settings.set("InvokeConfiguration", subscriber.getInvokeConfiguration());
        settings.set("FilterConfiguration", subscriber.getFilterConfiguration());
        settings.set("Transformer", subscriber.getTransformer());
        settings.set("BatchConfiguration", subscriber.getBatchConfiguration());
        settings.set("RetryPolicy", subscriber.getRetryPolicy());
        settings.set("OnFailureConfiguration", subscriber.getOnFailureConfiguration());
        settings.set("LogConfiguration", subscriber.getLogConfiguration());
        settings.put("State", subscriber.getState());
        settings.set("Tags", MAPPER.valueToTree(subscriber.getTags()));
        return settings;
    }

    private static void requireFilters(JsonNode filterConfiguration) {
        if (filterConfiguration != null) {
            SubscriberFilters.validate(filterConfiguration);
        }
    }

    private static void requireDeliverable(SubscriberV2 subscriber) {
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        if (TargetType.of(subscriber) != TargetType.UNIVERSAL) {
            return;
        }
        UniversalTargets.Action action = UniversalTargets.requireAction(AwsArnUtils.parse(targetArn));
        if (!SdkActionCaller.supports(action.service(), action.name())) {
            throw invalidInput("Floci delivers EventBridge V2 events to a universal target only when it serves the "
                    + "target's service. It does not serve that of " + targetArn + ".");
        }
    }

    private void applySettings(SubscriberV2 subscriber, JsonNode request, JsonNode filterConfiguration,
                               String region) {
        subscriber.setDescription(optionalDescription(request));
        subscriber.setInvokeConfiguration(invokeConfiguration(request, region, subscriber.getEventBusArn()));
        subscriber.setFilterConfiguration(filterConfiguration);
        TargetType targetType = TargetType.of(subscriber);
        boolean universal = targetType == TargetType.UNIVERSAL;
        subscriber.setTransformer(transformer(request, universal, targetType == TargetType.CLASSIC_BUS));
        JsonNode batchConfiguration = boundedIntegers(request, "BatchConfiguration",
                Map.of("MaxBatchSize", new int[] {1, 500}, "MaxBatchWindowInSeconds", new int[] {0, 300}));
        if (batchConfiguration != null && !batchConfiguration.equals(subscriber.getBatchConfiguration())) {
            requireTargetMaxBatchSize(TargetType.of(subscriber), batchConfiguration.get("MaxBatchSize"));
        }
        if (universal) {
            requireUniversalBatch(batchConfiguration);
            requireInvocationTimeout(text(subscriber.getInvokeConfiguration().path(UniversalTargets.BLOCK),
                    "InvocationTimeoutSeconds"));
        }
        subscriber.setBatchConfiguration(batchConfiguration);
        JsonNode retryPolicy = boundedIntegers(request, "RetryPolicy",
                Map.of("MaxRetryAttempts", new int[] {0, 185}, "MaxEventAgeInSeconds", new int[] {60, 86400}));
        if (retryPolicy != null) {
            optionalEnum(retryPolicy, "RetryStrategy", Set.of("ALL"), null);
        }
        subscriber.setRetryPolicy(retryPolicy);
        if (targetType == TargetType.CLASSIC_BUS) {
            requireSubscriberAccount(AwsArnUtils.parse(
                    JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"))));
        }
        subscriber.setOnFailureConfiguration(onFailureConfiguration(request, region));
        JsonNode logConfiguration = optionalStructure(request, "LogConfiguration");
        if (logConfiguration != null) {
            optionalEnum(logConfiguration, "Level", Set.of("OFF", "ERROR", "INFO"), null);
            optionalEnum(logConfiguration, "IncludePayload", Set.of("FULL", "ON_ERROR_ONLY"), null);
        }
        subscriber.setLogConfiguration(logConfiguration);
        subscriber.setState(optionalEnum(request, "State", Set.of(RUNNING, "STOPPED"), RUNNING));
        subscriber.setTags(readTags(request.get("Tags")));
    }

    private static void requireUniversalBatch(JsonNode batchConfiguration) {
        if (batchConfiguration == null || !batchConfiguration.hasNonNull("MaxBatchSize")
                || !batchConfiguration.hasNonNull("MaxBatchWindowInSeconds")) {
            throw invalidInput("BatchConfiguration must be provided with valid MaxBatchSize and MaxBatchWindow "
                    + "values for USI targets");
        }
    }

    /**
     * The target and its parameters. Floci delivers to an Amazon SQS queue, an Amazon SNS topic or an AWS Lambda
     * function in the caller's account and Region, to an EventBridge V2 event bus in the caller's account, or to a
     * universal target, so a target of another service is refused, and a parameter block must be the one of the
     * target's service. A parameter is a literal or a JSONata expression.
     */
    private JsonNode invokeConfiguration(JsonNode request, String region, String ownBusArn) {
        JsonNode configuration = optionalStructure(request, "InvokeConfiguration");
        if (configuration == null) {
            throw invalidInput("InvokeConfiguration is required.");
        }
        JsonNode universalParameters = optionalStructure(configuration, UniversalTargets.BLOCK);
        if (universalParameters != null) {
            UniversalTargets.requireInputShape(text(universalParameters, "Input"));
        }
        String roleArn = requireText(configuration, "RoleArn");
        if (roleArn.length() > 1600 || !ROLE_ARN.matcher(roleArn).matches()) {
            throw invalidInput("InvokeConfiguration.RoleArn must be the ARN of an IAM role.");
        }
        String targetArn = requireText(configuration, "TargetArn");
        AwsArnUtils.Arn target = AwsArnUtils.isArn(targetArn) ? AwsArnUtils.parse(targetArn) : null;
        if (target == null) {
            throw invalidInput("InvokeConfiguration.TargetArn must be an ARN.");
        }
        UniversalTargets.Action universalAction = UniversalTargets.isCandidate(target)
                ? UniversalTargets.requireAction(target) : null;
        TargetType type = TargetType.of(target).orElseThrow(() -> invalidInput("Floci delivers EventBridge V2 "
                + "events only to Amazon SQS queues, Amazon SNS topics, AWS Lambda functions, EventBridge V2 "
                + "event buses, EventBridge event buses and universal targets; " + targetArn + " is not one."));
        if (type == TargetType.FUNCTION && !LAMBDA_FUNCTION_RESOURCE.matcher(target.resource()).matches()) {
            throw invalidInput("InvokeConfiguration.TargetArn: TargetArn resource must be of the form "
                    + "function:{name}[:{qualifier}]");
        }
        if (type == TargetType.BUS && !EVENT_BUS_RESOURCE.matcher(target.resource()).matches()) {
            throw invalidInput("InvokeConfiguration.TargetArn: TargetArn resource must be of the form "
                    + "event-busv2/{name}/{id}");
        }
        if ((type == TargetType.QUEUE || type == TargetType.TOPIC)
                && (target.resource().indexOf(':') >= 0 || target.resource().indexOf('/') >= 0)) {
            throw invalidInput("InvokeConfiguration.TargetArn: TargetArn resource must be of the form {"
                    + (type == TargetType.TOPIC ? "topicName" : "queueName") + "}");
        }
        if (type == TargetType.CLASSIC_BUS && !CLASSIC_EVENT_BUS_RESOURCE.matcher(target.resource()).matches()) {
            throw invalidInput("InvokeConfiguration.TargetArn: TargetArn resource must be of the form "
                    + "event-bus/{name}");
        }
        requireCallerPartition(target.partition(), region,
                (given, partition) -> "InvokeConfiguration.TargetArn: TargetArn must be in partition " + partition);
        if (type != TargetType.BUS && type != TargetType.UNIVERSAL && !region.equals(target.region())) {
            throw invalidInput("InvokeConfiguration.TargetArn: TargetArn must be in region " + region);
        }
        if (type != TargetType.UNIVERSAL && type != TargetType.CLASSIC_BUS) {
            requireSubscriberAccount(target);
        }
        String expectedBlock = type.parametersBlock();
        for (String block : PARAMETER_BLOCKS) {
            if (!block.equals(expectedBlock) && configuration.hasNonNull(block)) {
                throw invalidInput(block + " is not supported for target " + targetArn + ". Expected "
                        + (expectedBlock == null ? "no target parameters" : expectedBlock));
            }
        }
        if (type == TargetType.BUS && targetArn.equals(ownBusArn)) {
            throw invalidInput("InvokeConfiguration.TargetArn must not reference the subscriber's own event bus");
        }
        JsonNode parameters = expectedBlock == null ? null : optionalStructure(configuration, expectedBlock);
        switch (type) {
            case CLASSIC_BUS -> {
            }
            case BUS -> requireBusParameters(parameters);
            case UNIVERSAL -> requireUniversalParameters(parameters, universalAction);
            case FUNCTION -> requireLambdaParameters(parameters);
            case QUEUE -> requireMessageParameters(parameters, expectedBlock,
                    List.of("MessageGroupId", "MessageDeduplicationId", "DelaySeconds"),
                    List.of("MessageAttributes", "MessageSystemAttributes"));
            case TOPIC -> requireMessageParameters(parameters, expectedBlock,
                    List.of("MessageGroupId", "MessageDeduplicationId", "MessageStructure", "Subject"),
                    List.of("MessageAttributes"));
        }
        return configuration;
    }

    private void requireSubscriberAccount(AwsArnUtils.Arn target) {
        if (!regionResolver.getAccountId().equals(target.accountId())) {
            throw invalidInput("Target resource account (" + target.accountId() + ") must match the subscriber "
                    + "account (" + regionResolver.getAccountId() + ")");
        }
    }

    private static void requireUniversalParameters(JsonNode parameters, UniversalTargets.Action action) {
        if (parameters == null) {
            throw invalidInput("UniversalTargetParameters is required when TargetArn is a USI target");
        }
        UniversalTargets.requireInput(action, text(parameters, "Input"));
    }

    /** {@code EventBusV2Parameters.Metadata} in the order AWS walks it, that of a hash map sized to it. */
    static Map<String, String> configuredBusMetadata(JsonNode parameters) {
        Map<String, String> configured = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : parameters.path("Metadata").properties()) {
            configured.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
        }
        return new HashMap<>(configured);
    }

    private static void requireBusParameters(JsonNode parameters) {
        if (parameters == null) {
            return;
        }
        List<String> violations = new ArrayList<>();
        JsonNode metadata = parameters.path("Metadata");
        if (metadata.size() > MAX_BUS_METADATA_ENTRIES) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.constraint(
                    "invokeConfiguration.eventBusV2Parameters.metadata", null,
                    "Member must have length less than or equal to " + MAX_BUS_METADATA_ENTRIES));
        }
        JsonNode deduplication = parameters.get("DeduplicationConfiguration");
        if (deduplication != null && !deduplication.isNull()) {
            String path = "invokeConfiguration.eventBusV2Parameters.deduplicationConfiguration.deduplicationType";
            String type = text(deduplication, "DeduplicationType");
            if (type == null) {
                violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.notNull(path));
            } else if (!WebhookEvents.CONTENT_BASED.equals(type)) {
                violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.notInEnum(type, path,
                        List.of(WebhookEvents.CONTENT_BASED)));
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception("InvalidInputException", violations);
        }
        for (Map.Entry<String, String> entry : configuredBusMetadata(parameters).entrySet()) {
            requireTrimmedExpression(entry.getKey());
            requireTrimmedExpression(entry.getValue());
        }
        JsonNode system = parameters.path("SystemMetadata");
        for (String name : List.of("DeduplicationId", "EventGroupId")) {
            String value = text(system, name);
            if (value != null) {
                requireTrimmedExpression(value);
            }
        }
    }

    private static void requireLambdaParameters(JsonNode parameters) {
        if (parameters == null) {
            return;
        }
        String invocationType = text(parameters, "InvocationType");
        if (invocationType != null && !List.of("REQUEST_RESPONSE", "EVENT").contains(invocationType)) {
            throw SmithyValidationErrors.exception("InvalidInputException",
                    SmithyValidationErrors.Violations.WITHOUT_VALUES.notInEnum(invocationType,
                            "invokeConfiguration.lambdaParameters.invocationType", List.of("REQUEST_RESPONSE", "EVENT")));
        }
        requireInvocationTimeout(text(parameters, "InvocationTimeoutSeconds"));
        for (String name : List.of("Qualifier", "DurableExecutionName", "TenantId")) {
            EventExpressions.requireValid(text(parameters, name), "LambdaParameters." + name);
        }
    }

    static void requireExpression(String value) {
        requireTrimmedExpression(value);
        Optional<String> error = JsonataEvaluator.syntaxError(value.strip());
        if (error.isPresent()) {
            throw invalidInput("Invalid JSONata syntax: " + error.get());
        }
    }

    private static void requireInvocationTimeout(String timeout) {
        if (timeout == null) {
            return;
        }
        if (EventExpressions.isExpression(timeout.strip())) {
            requireExpression(timeout);
            return;
        }
        int seconds;
        try {
            seconds = Integer.parseInt(timeout.trim());
        } catch (NumberFormatException e) {
            throw invalidInput("InvocationTimeoutSeconds must be a valid integer or a JSONata expression");
        }
        if (seconds < 1 || seconds > 30) {
            throw invalidInput("InvocationTimeoutSeconds must be between 1 and 30");
        }
    }

    private static void requireTrimmedExpression(String value) {
        if (!EventExpressions.isExpression(value.strip())) {
            return;
        }
        boolean leading = value.stripLeading().length() != value.length();
        boolean trailing = value.stripTrailing().length() != value.length();
        if (leading && trailing) {
            throw invalidInput("Expression must start with '{%' and end with '%}' with no leading or trailing "
                    + "spaces");
        }
        if (leading) {
            throw invalidInput("Expression must start with '{%' with no leading spaces");
        }
        if (trailing) {
            throw invalidInput("Expression must end with '%}' with no trailing spaces");
        }
    }

    private static void requireMessageParameters(JsonNode parameters, String blockName, List<String> names,
                                                 List<String> attributeMaps) {
        if (parameters == null) {
            return;
        }
        for (String name : names) {
            EventExpressions.requireValid(text(parameters, name), blockName + "." + name);
        }
        for (String block : attributeMaps) {
            JsonNode attributes = optionalStructure(parameters, block);
            if (attributes == null) {
                continue;
            }
            for (Map.Entry<String, JsonNode> attribute : attributes.properties()) {
                String name = attribute.getKey();
                EventExpressions.requireValid(name, blockName + "." + block + " key");
                JsonNode stringValue = attribute.getValue().get("StringValue");
                if (stringValue != null && stringValue.isString()) {
                    EventExpressions.requireValid(stringValue.stringValue(null),
                            blockName + "." + block + "." + name + ".StringValue");
                }
                JsonNode binaryValue = attribute.getValue().get("BinaryValue");
                if (binaryValue != null && binaryValue.isString()
                        && EventExpressions.isExpression(binaryValue.stringValue(null).strip())) {
                    throw invalidInput(blockName + "." + block + "." + name + ".BinaryValue must be a literal "
                            + "value, not a JSONata expression: Nexus forwards BinaryValue without evaluating it, "
                            + "so an expression would reach the target as its own text.");
                }
            }
        }
    }

    private static JsonNode transformer(JsonNode request, boolean universal, boolean classicBus) {
        JsonNode transformer = optionalStructure(request, "Transformer");
        if (transformer == null) {
            return null;
        }
        String type = optionalEnum(transformer, "Type", Set.of("RAW", "WITH_METADATA", "JSONATA"), null);
        JsonNode configuration = optionalStructure(transformer, "JsonataConfiguration");
        if (configuration != null) {
            requireExpressionShape(configuration);
        }
        if (universal) {
            throw invalidInput("Transformer can't be set for a Universal target. Specify input transformation in "
                    + "UniversalTargetParameters.Input instead. JSONata expressions are supported using {% ... %} "
                    + "syntax.");
        }
        if (type == null) {
            throw invalidInput("Transformer.Type is required when Transformer is provided");
        }
        if ("JSONATA".equals(type) && configuration == null) {
            throw invalidInput("JsonataConfiguration is required when Transformer.Type is JSONATA");
        }
        if (!"JSONATA".equals(type) && configuration != null) {
            throw invalidInput("JsonataConfiguration must not be provided when Transformer.Type is " + type);
        }
        if (configuration != null && JsonataEvaluator.syntaxError(text(configuration, "Expression")).isPresent()) {
            throw invalidInput("JsonataConfiguration.Expression is not a valid JSONata expression.");
        }
        if (classicBus && !"RAW".equals(type)) {
            throw invalidInput("Classic EventBridge targets only support Transformer.Type RAW");
        }
        return transformer;
    }

    /** The Smithy constraints of {@code Expression}, whose value is sensitive and so left out of the message. */
    private static void requireExpressionShape(JsonNode configuration) {
        String path = "transformer.jsonataConfiguration.expression";
        String expression = text(configuration, "Expression");
        SmithyValidationErrors.Violations sensitive = SmithyValidationErrors.Violations.WITHOUT_VALUES;
        if (expression == null) {
            throw SmithyValidationErrors.exception("InvalidInputException", sensitive.notNull(path));
        }
        List<String> violations = new ArrayList<>();
        if (!EXPRESSION_PATTERN.matcher(expression).matches()) {
            violations.add(sensitive.pattern(path, expression, EXPRESSION_PATTERN.pattern()));
        }
        String length = sensitive.lengthOutOfRange(path, expression, 1, 8192);
        if (length != null) {
            violations.add(length);
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception("InvalidInputException", violations);
        }
    }

    /**
     * Refuses an ARN whose partition, {@code arnPartition}, is not the partition of the caller's {@code region}, with
     * the message {@code message} words from the ARN's partition and the caller's.
     */
    private void requireCallerPartition(String arnPartition, String region, BinaryOperator<String> message) {
        String partition = regionResolver.partitionForRegion(region);
        if (!partition.equals(arnPartition)) {
            throw invalidInput(message.apply(arnPartition, partition));
        }
    }

    private JsonNode onFailureConfiguration(JsonNode request, String region) {
        JsonNode configuration = optionalStructure(request, "OnFailureConfiguration");
        if (configuration != null) {
            String arn = text(configuration, "Arn");
            if (arn != null && !ServiceEventsConfigurations.isQueueArn(arn)) {
                throw SmithyValidationErrors.exception("InvalidInputException", SmithyValidationErrors.pattern(
                        "onFailureConfiguration.arn", arn, ServiceEventsConfigurations.QUEUE_ARN_PATTERN));
            }
            if (arn != null) {
                requireCallerPartition(AwsArnUtils.parse(arn).partition(), region,
                        (given, partition) -> "OnFailureConfiguration.Arn partition '" + given
                                + "' must match the caller's partition '" + partition + "'");
                ServiceEventsConfigurations.checkQueueScope(arn, region, regionResolver.getAccountId());
            }
        }
        return configuration;
    }

    private static JsonNode pointInTimeConfiguration(JsonNode request) {
        return normalizedPointInTime(optionalStructure(request, "PointInTimeConfiguration"));
    }

    private static void requirePointType(JsonNode request) {
        JsonNode configuration = optionalStructure(request, "PointInTimeConfiguration");
        if (configuration == null) {
            return;
        }
        String path = "pointInTimeConfiguration.pointType";
        String pointType = text(configuration, "PointType");
        if (pointType == null) {
            throw SmithyValidationErrors.exception("InvalidInputException", SmithyValidationErrors.notNull(path));
        }
        // AWS lists TIMESTAMP first, unlike botocore's model.
        List<String> pointTypes = List.of("TIMESTAMP", "HORIZON");
        if (!pointTypes.contains(pointType)) {
            throw SmithyValidationErrors.exception("InvalidInputException",
                    SmithyValidationErrors.notInEnum(pointType, path, pointTypes));
        }
    }

    private void requirePointInTime(JsonNode request, SubscriberV2 subscriber, EventBusV2 bus) {
        JsonNode configuration = subscriber.getPointInTimeConfiguration();
        String startingPosition = subscriber.getStartingPosition();
        if ("POINT_IN_TIME".equals(startingPosition) && configuration == null) {
            throw invalidInput("PointInTimeConfiguration is required when StartingPosition is POINT_IN_TIME");
        }
        if (configuration == null) {
            return;
        }
        if ("LATEST".equals(startingPosition)) {
            throw invalidInput(request.hasNonNull("StartingPosition")
                    ? "PointInTimeConfiguration must not be provided when StartingPosition is LATEST"
                    : "PointInTimeConfiguration must not be provided when StartingPosition is absent");
        }
        String pointType = configuration.path("PointType").stringValue(null);
        Instant start = AwsJsonTimestamp.epochSeconds(configuration, "StartingPoint", "InvalidInputException");
        Instant end = AwsJsonTimestamp.epochSeconds(configuration, "EndPoint", "InvalidInputException");
        if ("TIMESTAMP".equals(pointType) && (start == null || start.toEpochMilli() <= 0)) {
            throw invalidInput("PointInTimeConfiguration.StartingPoint is required and must be > 0 when PointType "
                    + "is TIMESTAMP");
        }
        if ("HORIZON".equals(pointType) && start != null) {
            throw invalidInput("PointInTimeConfiguration.StartingPoint must not be provided when PointType is "
                    + "HORIZON");
        }
        Instant now = clock.instant();
        Instant windowStart = retentionWindowStart(bus);
        if (start != null && start.isAfter(now)) {
            throw invalidInput("PointInTimeConfiguration.StartingPoint must not be in the future");
        }
        if (start != null && end == null && start.isAfter(now.minus(5, ChronoUnit.MINUTES))) {
            throw invalidInput("PointInTimeConfiguration.StartingPoint must be at least 5 minutes in the past");
        }
        if (start != null && start.getEpochSecond() < windowStart.getEpochSecond()) {
            throw invalidInput("PointInTimeConfiguration.StartingPoint (" + start
                    + ") falls outside the bus's retention window");
        }
        if (end != null && end.isAfter(now)) {
            throw invalidInput("PointInTimeConfiguration.EndPoint must not be in the future");
        }
        if (end != null && end.getEpochSecond() < windowStart.getEpochSecond()) {
            throw invalidInput("PointInTimeConfiguration.EndPoint (" + end
                    + ") falls outside the bus's retention window");
        }
        if (start != null && end != null && !end.isAfter(start)) {
            throw invalidInput("PointInTimeConfiguration.EndPoint must be greater than StartingPoint");
        }
    }

    /**
     * A copy of the point-in-time configuration with its {@code StartingPoint} and {@code EndPoint} as epoch
     * seconds at millisecond precision, the form a response encodes as timestamps; null when there is none.
     */
    public static JsonNode normalizedPointInTime(JsonNode configuration) {
        if (configuration == null || configuration.isNull()) {
            return null;
        }
        if (!(configuration instanceof ObjectNode structure)) {
            throw invalidInput("PointInTimeConfiguration must be a structure.");
        }
        ObjectNode normalized = structure.deepCopy();
        for (String member : List.of("StartingPoint", "EndPoint")) {
            Instant point = AwsJsonTimestamp.epochSeconds(structure, member, "InvalidInputException");
            if (point != null) {
                normalized.put(member, BigDecimal.valueOf(point.toEpochMilli()).movePointLeft(3));
            }
        }
        return normalized;
    }

    private static void requireTargetMaxBatchSize(TargetType type, JsonNode maxBatchSize) {
        if (maxBatchSize == null || maxBatchSize.isNull()) {
            return;
        }
        int limit = type.maxBatchSizeLimit();
        if (JsonNodes.intValue(maxBatchSize) > limit) {
            throw invalidInput("BatchConfiguration.MaxBatchSize must be between 1 and " + limit + " for this target");
        }
    }

    /** The structure, each named integer member of it within its bounds. */
    private static JsonNode boundedIntegers(JsonNode request, String field, Map<String, int[]> bounds) {
        JsonNode structure = optionalStructure(request, field);
        if (structure == null) {
            return null;
        }
        bounds.forEach((member, range) -> {
            JsonNode value = structure.get(member);
            if (value != null && !value.isNull() && (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)
                    || JsonNodes.intValue(value) < range[0] || JsonNodes.intValue(value) > range[1])) {
                throw invalidInput(field + "." + member + " must be between " + range[0] + " and " + range[1] + ".");
            }
        });
        return structure;
    }

    // ──────────────────────────── Lookups ────────────────────────────

    private EventBusV2 requireEventBus(String eventBusArn, String region) {
        return findEventBus(eventBusArn, region).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "Event bus " + eventBusArn + " does not exist.", 404));
    }

    private SubscriberV2 requireSubscriber(String subscriberArn, String region) {
        return findSubscriber(subscriberArn, region).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "Subscriber " + subscriberArn + " does not exist.", 404));
    }

    private List<SubscriberV2> subscribersOf(EventBusV2 bus, String region) {
        String prefix = region + "::" + bus.getName() + "::";
        return subscribers.scan(key -> key.startsWith(prefix)).stream()
                .filter(subscriber -> bus.getArn().equals(subscriber.getEventBusArn()))
                .toList();
    }

    /** The bus name an {@code event-busv2/<name>/<id>} ARN gives; null for any other value. */
    public static String busName(String eventBusArn) {
        if (!AwsArnUtils.isArnFor(eventBusArn, "events")) {
            return null;
        }
        String[] resource = AwsArnUtils.parse(eventBusArn).resource().split("/");
        return resource.length == 3 && "event-busv2".equals(resource[0]) ? resource[1] : null;
    }

    private String newId() {
        return newId(random);
    }

    static String newId(SecureRandom random) {
        StringBuilder id = new StringBuilder(ID_LENGTH);
        for (int i = 0; i < ID_LENGTH; i++) {
            id.append(ID_ALPHABET.charAt(random.nextInt(ID_ALPHABET.length())));
        }
        return id.toString();
    }

    /**
     * The resource an earlier create made with the same {@code ClientToken}, empty when there is none. A request
     * that differs from the earlier one fails with {@code mismatch}.
     */
    static <T> Optional<T> retried(Supplier<List<T>> candidates, String clientToken, String createRequest,
                                   Function<T, String> tokenOf, Function<T, String> requestOf,
                                   Supplier<AwsException> mismatch) {
        if (clientToken == null) {
            return Optional.empty();
        }
        Optional<T> found = candidates.get().stream().filter(candidate -> clientToken.equals(tokenOf.apply(candidate)))
                .findFirst();
        if (found.isPresent() && !createRequest.equals(requestOf.apply(found.get()))) {
            throw mismatch.get();
        }
        return found;
    }

    static String storageKey(String region, String name) {
        return region + "::" + name;
    }

    private static String subscriberKey(String region, String busName, String name) {
        return region + "::" + busName + "::" + name;
    }

    /** Where a subscriber is stored: under its bus's name while the bus exists, and under its bus's id after. */
    private String keyOf(SubscriberV2 subscriber, String region) {
        return keyOf(subscriber, region, subscribers.accountId());
    }

    private String keyOf(SubscriberV2 subscriber, String region, String accountId) {
        return findEventBus(subscriber.getEventBusArn(), region, accountId).isPresent()
                ? subscriberKey(region, busName(subscriber.getEventBusArn()), subscriber.getName())
                : orphanKey(region, subscriber);
    }

    /** A revoked subscriber outlives its bus under a key a new bus of the same name cannot reach. */
    private static String orphanKey(String region, SubscriberV2 subscriber) {
        String arn = subscriber.getEventBusArn();
        return region + "::" + busName(arn) + "@" + arn.substring(arn.lastIndexOf('/') + 1) + "::"
                + subscriber.getName();
    }

    // ──────────────────────────── Validation ────────────────────────────

    private static String requireName(JsonNode request) {
        String name = text(request, "Name");
        if (name == null) {
            throw invalidInput("Name is required.");
        }
        if (name.isEmpty() || name.length() > 256 || !NAME.matcher(name).matches()) {
            throw invalidInput("Name must be 1-256 characters, start with a letter or digit, and contain only "
                    + "letters, digits, '.', '-' and '_'.");
        }
        return name;
    }

    private static String optionalNamePrefix(JsonNode request) {
        String namePrefix = text(request, "NamePrefix");
        if (namePrefix != null && (namePrefix.isEmpty() || namePrefix.length() > 256
                || !NAME.matcher(namePrefix).matches())) {
            throw invalidInput("NamePrefix must be 1-256 characters, start with a letter or digit, and contain only "
                    + "letters, digits, '.', '-' and '_'.");
        }
        return namePrefix;
    }

    /** One page of {@code items} in {@code cursorOf} order, as the request's {@code MaxResults} and {@code NextToken} ask. */
    private static <T> PaginatedResult<T> page(List<T> items, Function<T, String> cursorOf, JsonNode request,
                                               String namespace) {
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException");
        int limit = Pagination.validatePageSize(maxResults, MAX_LIST_RESULTS, MAX_LIST_RESULTS,
                "InvalidInputException", "MaxResults must be between 1 and " + MAX_LIST_RESULTS + ".");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidInputException");
        if (nextToken != null && (nextToken.isEmpty() || nextToken.length() > 4096)) {
            throw invalidInput("NextToken must be 1-4096 characters.");
        }
        return Pagination.paginate(items, cursorOf, limit, nextToken,
                namespace, token -> invalidInput("NextToken is not valid."));
    }

    private static String optionalDescription(JsonNode request) {
        String description = text(request, "Description");
        if (description != null && (description.length() > 512 || !DESCRIPTION.matcher(description).matches())) {
            throw invalidInput("Description must be at most 512 characters with no control characters or line "
                    + "separators.");
        }
        return description;
    }

    private static String optionalKmsKeyIdentifier(JsonNode request) {
        JsonNode configuration = optionalStructure(request, "EncryptionConfiguration");
        String key = configuration == null ? null : text(configuration, "KmsKeyIdentifier");
        if (key != null && (key.length() > 2048 || !KMS_KEY_IDENTIFIER.matcher(key).matches())) {
            throw invalidInput("EncryptionConfiguration.KmsKeyIdentifier is not a valid KMS key identifier.");
        }
        return key;
    }

    private static Integer optionalRetentionPeriodInDays(JsonNode request) {
        JsonNode configuration = optionalStructure(request, "StorageConfiguration");
        JsonNode days = configuration == null ? null : configuration.get("RetentionPeriodInDays");
        if (days == null || days.isNull()) {
            return null;
        }
        if (!JsonNodes.canConvertToInt(days) || !days.isIntegralNumber() || JsonNodes.intValue(days) < 1 || JsonNodes.intValue(days) > 365) {
            throw invalidInput("StorageConfiguration.RetentionPeriodInDays must be between 1 and 365.");
        }
        return JsonNodes.intValue(days);
    }

    private static String optionalClientToken(JsonNode request) {
        String token = text(request, "ClientToken");
        if (token != null && (token.isEmpty() || token.length() > 64 || !CLIENT_TOKEN.matcher(token).matches())) {
            throw invalidInput("ClientToken must be 1-64 printable ASCII characters.");
        }
        return token;
    }

    private static String optionalEnum(JsonNode request, String field, Set<String> values, String defaultValue) {
        String value = text(request, field);
        if (value == null) {
            return defaultValue;
        }
        if (!values.contains(value)) {
            throw invalidInput(field + " must be one of " + String.join(", ", values.stream().sorted().toList()) + ".");
        }
        return value;
    }

    private static Map<String, String> readTags(JsonNode node) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            return tags;
        }
        if (!node.isObject()) {
            throw invalidInput("Tags must be a map of tag keys to values.");
        }
        if (node.size() > MAX_TAGS) {
            throw invalidInput("Tags may hold at most " + MAX_TAGS + " tags.");
        }
        for (Map.Entry<String, JsonNode> tag : node.properties()) {
            String key = tag.getKey();
            JsonNode value = tag.getValue();
            if (key.length() > 128 || !TAG_KEY.matcher(key).matches()) {
                throw invalidInput("Tag key " + key + " must be 1-128 characters and not start or end with whitespace.");
            }
            if (!value.isString() || value.stringValue(null).length() > 256
                    || !TAG_VALUE.matcher(value.stringValue(null)).matches()) {
                throw invalidInput("Tag value for " + key + " must be at most 256 characters and not start or end "
                        + "with whitespace.");
            }
            tags.put(key, value.stringValue(null));
        }
        return tags;
    }

    /**
     * The request without its {@code ClientToken}, every object's fields in name order, so a retry that sends the same
     * values with its fields or tags in another order compares equal to the request it repeats.
     */
    static String withoutClientToken(JsonNode request) {
        JsonNode copy = request.deepCopy();
        if (copy instanceof ObjectNode object) {
            object.remove("ClientToken");
        }
        try {
            return CANONICAL.writeValueAsString(CANONICAL.convertValue(copy, Object.class));
        } catch (JacksonException e) {
            throw invalidInput("The request cannot be compared with the one its ClientToken was used for.");
        }
    }

    private static JsonNode optionalStructure(JsonNode request, String field) {
        JsonNode node = request.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw invalidInput(field + " must be a structure.");
        }
        return node;
    }

    private static String requireText(JsonNode request, String field) {
        String value = text(request, field);
        if (value == null || value.isEmpty()) {
            throw invalidInput(field + " is required.");
        }
        return value;
    }

    private static String text(JsonNode request, String field) {
        JsonNode node = request.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw invalidInput(field + " must be a string.");
        }
        return node.stringValue(null);
    }

    private static AwsException idempotentMismatch(String clientToken) {
        return new AwsException("IdempotentParameterMismatchException",
                "ClientToken " + clientToken + " was used with a different request.", 409);
    }

    static AwsException invalidInput(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }

    static AwsException resourceAlreadyExists() {
        return new AwsException("ResourceAlreadyExistsException", "Resource already exists", 409);
    }
}
