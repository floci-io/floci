package io.floci.aws.services.rum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rum.model.AppMonitor;
import io.floci.aws.services.rum.model.RumEvent;
import io.floci.aws.services.rum.model.RumResourcePolicy;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The events RUM app monitors collect, and the resource-based policies attached to the monitors. */
@ApplicationScoped
public class RumDataService {

    private static final Duration RETENTION = Duration.ofDays(30);
    private static final int MAX_EVENTS_PER_PAGE = 100;
    private static final int MAX_TOKEN_LENGTH = 1024;
    private static final int MAX_POLICY_BYTES = 4096;
    private static final String INVERT = "Invert";
    /** The event field each {@code QueryFilter} name reads. */
    private static final Map<String, String> FILTER_FIELDS = Map.of(
            "Browser", "/metadata/browserName",
            "Device", "/metadata/deviceType",
            "Country", "/metadata/countryCode",
            "Page", "/metadata/pageId",
            "OS", "/metadata/osName",
            "EventType", "/event_type");

    private final AccountAwareStorageBackend<RumEvent> events;
    private final StorageBackend<String, RumResourcePolicy> policies;
    private final RumService monitors;
    private final RumMetricsService metrics;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    // Keeps the principals an app monitor policy names by unique id; none outside a running emulator.
    private IamService iamService;

    @Inject
    public RumDataService(StorageFactory storageFactory, RumService monitors, RumMetricsService metrics,
                          ObjectMapper objectMapper, Clock clock, IamService iamService) {
        this(storageFactory, monitors, metrics, objectMapper, clock);
        this.iamService = iamService;
    }

    public RumDataService(StorageFactory storageFactory, RumService monitors, RumMetricsService metrics,
                          ObjectMapper objectMapper, Clock clock) {
        this.events = storageFactory.create("rum", "rum-events.json",
                new TypeReference<Map<String, RumEvent>>() {});
        this.policies = storageFactory.create("rum", "rum-resource-policies.json",
                new TypeReference<Map<String, RumResourcePolicy>>() {});
        this.monitors = monitors;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public synchronized void putRumEvents(String region, String monitorId, ObjectNode request) {
        request.put("Id", monitorId);
        RumRequestShapes.check("PutRumEvents", request);
        AppMonitor monitor = monitors.requireAppMonitorById(region, monitorId);
        ObjectNode shared = json(request, "SessionMetadata");
        List<RumEvent> collected = new ArrayList<>();
        for (JsonNode sent : request.path("RumEvents")) {
            long millis = AwsJsonTimestamp.epochSeconds(sent, "timestamp", "ValidationException").toEpochMilli();
            ObjectNode event = objectMapper.createObjectNode();
            event.put("event_timestamp", millis);
            event.put("event_type", JsonNodes.asText(sent.get("type")));
            event.put("event_id", JsonNodes.asText(sent.get("id")));
            event.put("batch_id", JsonNodes.asText(request.get("BatchId")));
            event.put("application_id", monitor.getId());
            event.put("application_name", monitor.getName());
            JsonNode version = request.path("AppMonitorDetails").get("version");
            if (version != null && !version.isNull()) {
                event.set("application_version", version);
            }
            ObjectNode metadata = shared.deepCopy();
            metadata.setAll(json(sent, "metadata"));
            event.set("metadata", metadata);
            event.set("user_details", request.get("UserDetails"));
            event.set("event_details", json(sent, "details"));
            if (millis >= oldestKept()) {
                collected.add(new RumEvent(monitorId, millis, event));
            }
        }
        Map<String, JsonNode> added = new LinkedHashMap<>();
        for (RumEvent event : collected) {
            String key = eventKey(region, event);
            if (events.get(key).isEmpty()) {
                added.put(key, event.event());
            }
        }
        // Before the events are kept, so that a batch sent again after a failure here is still counted in full.
        metrics.publish(region, monitor, added);
        collected.forEach(event -> events.put(eventKey(region, event), event));
    }

    public PaginatedResult<RumEvent> getAppMonitorData(String region, String name, ObjectNode request) {
        request.put("Name", name);
        RumRequestShapes.check("GetAppMonitorData", request);
        AppMonitor monitor = monitors.getAppMonitor(region, name);
        long after = request.path("TimeRange").get("After").longValue();
        JsonNode before = request.path("TimeRange").get("Before");
        long until = before == null || before.isNull() ? clock.millis() : before.longValue();
        JsonNode filters = request.path("Filters");
        for (JsonNode filter : filters) {
            String filterName = JsonNodes.asText(filter.path("Name"), null);
            if (filterName != null && !INVERT.equals(filterName) && !FILTER_FIELDS.containsKey(filterName)) {
                throw validation("Unknown filter name: " + filterName + ".");
            }
        }
        long oldest = oldestKept();
        String prefix = RumKeys.prefix(region, monitor.getId());
        List<RumEvent> matching = events.scan(key -> key.startsWith(prefix)).stream()
                .filter(event -> event.timestampMillis() >= Math.max(after, oldest)
                        && event.timestampMillis() <= until)
                .filter(event -> matches(event.event(), filters))
                .sorted((left, right) -> eventKey(region, left).compareTo(eventKey(region, right)))
                .toList();
        int maxResults = request.hasNonNull("MaxResults") ? request.get("MaxResults").intValue() : 0;
        return Pagination.paginate(matching, event -> eventKey(region, event),
                maxResults == 0 ? null : maxResults, JsonNodes.asText(request.path("NextToken"), null),
                MAX_EVENTS_PER_PAGE, MAX_EVENTS_PER_PAGE, MAX_TOKEN_LENGTH, "ValidationException",
                "rum:GetAppMonitorData:" + monitor.getId());
    }

    /** An event matches when one of the named filters does, or none is given, and no inverted value is in it. */
    private static boolean matches(JsonNode event, JsonNode filters) {
        boolean named = false;
        boolean matched = false;
        for (JsonNode filter : filters) {
            String name = JsonNodes.asText(filter.path("Name"), null);
            for (JsonNode value : filter.path("Values")) {
                if (INVERT.equals(name)) {
                    if (FILTER_FIELDS.values().stream().anyMatch(field -> value.equals(event.at(field)))) {
                        return false;
                    }
                } else if (name != null && value.equals(event.at(FILTER_FIELDS.get(name)))) {
                    matched = true;
                }
            }
            named |= name != null && !INVERT.equals(name);
        }
        return matched || !named;
    }

    public synchronized RumResourcePolicy putResourcePolicy(String region, String name, ObjectNode request) {
        request.put("Name", name);
        RumRequestShapes.check("PutResourcePolicy", request);
        String key = key(region, monitors.getAppMonitor(region, name));
        String document = JsonNodes.asText(request.get("PolicyDocument"));
        if (document.getBytes(StandardCharsets.UTF_8).length > MAX_POLICY_BYTES) {
            throw new AwsException("PolicySizeLimitExceededException",
                    "The policy document is too large. The limit is 4 KB.", 400);
        }
        if (!isPolicy(document)) {
            throw new AwsException("MalformedPolicyDocumentException",
                    "The policy document that you specified is not formatted correctly.", 400);
        }
        String revisionId = JsonNodes.asText(request.path("PolicyRevisionId"), null);
        policies.get(key).ifPresent(current -> checkRevision(current, revisionId));
        RumResourcePolicy policy = new RumResourcePolicy(document, revisionId,
                iamService == null ? null : iamService.keptPolicyPrincipals(document));
        policies.put(key, policy);
        return asKept(policy);
    }

    public RumResourcePolicy getResourcePolicy(String region, String name) {
        return asKept(requirePolicy(region, monitors.getAppMonitor(region, name)));
    }

    /** Package-private for tests: the IAM that keeps the principals an app monitor policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * {@code policy} as it is shown, by the ids it keeps: a role or user deleted since by its unique id, as the IAM
     * User Guide says "the principal ID appears in resource-based policies".
     */
    private RumResourcePolicy asKept(RumResourcePolicy policy) {
        return iamService == null ? policy : new RumResourcePolicy(
                iamService.resourcePolicyAsKept(policy.document(), policy.principalIds()), policy.revisionId());
    }

    public synchronized RumResourcePolicy deleteResourcePolicy(String region, String name, String revisionId) {
        AppMonitor monitor = monitors.getAppMonitor(region, name);
        RumResourcePolicy policy = requirePolicy(region, monitor);
        checkRevision(policy, revisionId);
        policies.delete(key(region, monitor));
        return asKept(policy);
    }

    /** Deletes the app monitor with its events, its policy and its metrics destinations. */
    public synchronized void deleteAppMonitor(String region, String name) {
        AppMonitor monitor = monitors.getAppMonitor(region, name);
        monitors.deleteAppMonitor(region, name);
        policies.delete(key(region, monitor));
        metrics.deleteAll(region, monitor);
        RumKeys.deleteAll(events, region, monitor.getId());
    }

    private RumResourcePolicy requirePolicy(String region, AppMonitor monitor) {
        return policies.get(key(region, monitor)).orElseThrow(() -> new AwsException("PolicyNotFoundException",
                "App monitor " + monitor.getName() + " has no resource policy.", 404));
    }

    /** Once a request has assigned a revision id, a later change has to give that id. */
    private static void checkRevision(RumResourcePolicy current, String revisionId) {
        if (current.revisionId() != null && !current.revisionId().equals(revisionId)) {
            throw new AwsException("InvalidPolicyRevisionIdException",
                    "The policy revision ID that you provided doesn't match the latest policy revision ID.", 400);
        }
    }

    private boolean isPolicy(String document) {
        try {
            JsonNode policy = objectMapper.readTree(document);
            JsonNode statement = policy.path("Statement");
            return statement.isObject()
                    || statement.isArray() && statement.valueStream().allMatch(JsonNode::isObject);
        } catch (JacksonException e) {
            return false;
        }
    }

    private ObjectNode json(JsonNode parent, String member) {
        JsonNode text = parent.get(member);
        if (text == null || text.isNull() || text.stringValue().isEmpty()) {
            return objectMapper.createObjectNode();
        }
        try {
            if (objectMapper.readTree(text.stringValue()) instanceof ObjectNode object) {
                return object;
            }
        } catch (JacksonException e) {
            throw validation(member + " must be a JSON object.");
        }
        throw validation(member + " must be a JSON object.");
    }

    /** Removes every account's events older than the 30 days RUM keeps them. */
    int deleteExpiredEvents() {
        long oldest = oldestKept();
        return events.deleteAllAccountsMatching(event -> event.timestampMillis() < oldest);
    }

    private long oldestKept() {
        return clock.instant().minus(RETENTION).toEpochMilli();
    }

    private static String key(String region, AppMonitor monitor) {
        return RumKeys.monitor(region, monitor.getId());
    }

    /** Ordered by the event's time, so a listing follows the key; a batch sent again replaces its own events. */
    private static String eventKey(String region, RumEvent event) {
        return RumKeys.prefix(region, event.monitorId()) + "%019d".formatted(event.timestampMillis()) + "::"
                + JsonNodes.asText(event.event().get("event_id")) + "::"
                + JsonNodes.asText(event.event().get("batch_id"));
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
