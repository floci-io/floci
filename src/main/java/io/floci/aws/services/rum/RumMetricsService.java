package io.floci.aws.services.rum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.rum.model.AppMonitor;
import io.floci.aws.services.rum.model.RumMetricDefinition;
import io.floci.aws.services.rum.model.RumMetricsDestination;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/** The extended and custom metrics app monitors derive from their events, and the destinations they send them to. */
@ApplicationScoped
public class RumMetricsService {

    private static final Logger LOG = Logger.getLogger(RumMetricsService.class);
    private static final String CLOUDWATCH = "CloudWatch";
    private static final String CUSTOM_NAMESPACE = "RUM/CustomMetrics/";
    private static final int MAX_DEFINITIONS_PER_REQUEST = 200;
    private static final int MAX_DEFINITIONS = 2000;
    private static final int DEFAULT_RESULTS = 50;
    private static final int MAX_RESULTS = 100;
    private static final int MAX_TOKEN_LENGTH = 2048;

    /** A definition of a batch that failed: the definition, or the ID a request gave, and why. */
    public record Failure(JsonNode item, String code, String message) {
    }

    /** What a batch did: the definitions it created or deleted, and those that failed. */
    public record BatchResult(List<RumMetricDefinition> definitions, List<Failure> failures) {
    }

    private final StorageBackend<String, RumMetricsDestination> destinations;
    private final RumService monitors;
    private final CloudWatchMetricsService metrics;

    @Inject
    public RumMetricsService(StorageFactory storageFactory, RumService monitors, CloudWatchMetricsService metrics) {
        this.destinations = storageFactory.create("rum", "rum-metrics-destinations.json",
                new TypeReference<Map<String, RumMetricsDestination>>() {});
        this.monitors = monitors;
        this.metrics = metrics;
    }

    public synchronized void putDestination(String region, String name, ObjectNode request) {
        String key = check("PutRumMetricsDestination", region, name, request);
        String role = RumMetricDefinitions.text(request, "IamRoleArn");
        boolean cloudWatch = CLOUDWATCH.equals(RumMetricDefinitions.text(request, "Destination"));
        if (cloudWatch != (role == null)) {
            throw validation(cloudWatch ? "IamRoleArn can't be used with the destination CloudWatch."
                    : "IamRoleArn is required for the destination Evidently.");
        }
        destinations.put(key, new RumMetricsDestination(RumMetricDefinitions.text(request, "Destination"),
                RumMetricDefinitions.text(request, "DestinationArn"), role,
                destinations.get(key).map(RumMetricsDestination::definitions).orElse(List.of())));
    }

    public synchronized void deleteDestination(String region, String name, ObjectNode request) {
        String key = check("DeleteRumMetricsDestination", region, name, request);
        require(key);
        destinations.delete(key);
    }

    public PaginatedResult<RumMetricsDestination> listDestinations(String region, String name, ObjectNode request) {
        request.put("AppMonitorName", name);
        RumRequestShapes.check("ListRumMetricsDestinations", request);
        String prefix = prefix(region, monitors.getAppMonitor(region, name));
        List<RumMetricsDestination> found = destinations.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(RumMetricsService::suffix)).toList();
        return page(found, RumMetricsService::suffix, request, "rum:ListRumMetricsDestinations:" + prefix);
    }

    public synchronized BatchResult createDefinitions(String region, String name, ObjectNode request) {
        JsonNode given = request.path("MetricDefinitions");
        // The definitions are checked one by one below: "all valid metric definitions in the same operation still
        // succeed", the API reference says of a batch with others.
        ObjectNode batch = request.objectNode().setAll(request);
        if (given.isArray()) {
            batch.putArray("MetricDefinitions");
        }
        String key = check("BatchCreateRumMetricDefinitions", region, name, batch);
        checkBatch(given, "MetricDefinitions");
        RumMetricsDestination destination = require(key);
        List<RumMetricDefinition> created = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (JsonNode definition : given) {
            Optional<String> problem = shapeProblem(batch, definition)
                    .or(() -> RumMetricDefinitions.problem(definition));
            if (problem.isPresent()) {
                failures.add(new Failure(definition, "ValidationException", problem.get()));
            } else {
                created.add(new RumMetricDefinition(UUID.randomUUID().toString(), definition));
            }
        }
        List<RumMetricDefinition> all = new ArrayList<>(destination.definitions());
        all.addAll(created);
        if (all.size() > MAX_DEFINITIONS) {
            throw new AwsException("ServiceQuotaExceededException",
                    "A destination can have at most " + MAX_DEFINITIONS + " metric definitions.", 402);
        }
        store(key, destination, all);
        return new BatchResult(created, failures);
    }

    /** What the model's constraints refuse {@code definition} for, as the only one of {@code batch}. */
    private static Optional<String> shapeProblem(ObjectNode batch, JsonNode definition) {
        batch.putArray("MetricDefinitions").add(definition);
        try {
            RumRequestShapes.check("BatchCreateRumMetricDefinitions", batch);
            return Optional.empty();
        } catch (AwsException refused) {
            return Optional.of(refused.getMessage());
        }
    }

    public PaginatedResult<RumMetricDefinition> getDefinitions(String region, String name, ObjectNode request) {
        String key = check("BatchGetRumMetricDefinitions", region, name, request);
        List<RumMetricDefinition> definitions = require(key).definitions().stream()
                .sorted(Comparator.comparing(RumMetricDefinition::id)).toList();
        return page(definitions, RumMetricDefinition::id, request, "rum:BatchGetRumMetricDefinitions:" + key);
    }

    public synchronized void updateDefinition(String region, String name, ObjectNode request) {
        String key = check("UpdateRumMetricDefinition", region, name, request);
        RumMetricsDestination destination = require(key);
        String id = RumMetricDefinitions.text(request, "MetricDefinitionId");
        JsonNode definition = request.path("MetricDefinition");
        if (destination.definitions().stream().noneMatch(current -> current.id().equals(id))) {
            throw notFound("Metric definition " + id);
        }
        RumMetricDefinitions.problem(definition).ifPresent(problem -> {
            throw validation(problem);
        });
        store(key, destination, destination.definitions().stream()
                .map(current -> current.id().equals(id) ? new RumMetricDefinition(id, definition) : current).toList());
    }

    public synchronized BatchResult deleteDefinitions(String region, String name, ObjectNode request) {
        String key = check("BatchDeleteRumMetricDefinitions", region, name, request);
        checkBatch(request.path("MetricDefinitionIds"), "MetricDefinitionIds");
        RumMetricsDestination destination = require(key);
        List<RumMetricDefinition> remaining = new ArrayList<>(destination.definitions());
        List<RumMetricDefinition> deleted = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (JsonNode id : request.path("MetricDefinitionIds")) {
            Optional<RumMetricDefinition> found = remaining.stream()
                    .filter(definition -> definition.id().equals(id.stringValue())).findFirst();
            if (found.isPresent()) {
                remaining.remove(found.get());
                deleted.add(found.get());
            } else {
                failures.add(new Failure(id, "ResourceNotFoundException",
                        "Metric definition " + id.stringValue() + " was not found."));
            }
        }
        store(key, destination, remaining);
        return new BatchResult(deleted, failures);
    }

    /** Deletes the destinations of an app monitor that is gone. */
    synchronized void deleteAll(String region, AppMonitor monitor) {
        RumKeys.deleteAll(destinations, region, monitor.getId());
    }

    /**
     * Sends CloudWatch the metrics {@code monitor} derives from {@code events}, by the key each is kept under, in the
     * form {@code GetAppMonitorData} returns them. A metric sent again for the same event and definition replaces the
     * first, so a batch that failed halfway can be sent again. Floci has no Evidently, so an experiment is sent
     * nothing.
     */
    void publish(String region, AppMonitor monitor, Map<String, JsonNode> events) {
        destinations.get(prefix(region, monitor) + CLOUDWATCH).ifPresent(destination -> {
            for (RumMetricDefinition held : destination.definitions()) {
                JsonNode definition = held.definition();
                String namespace = RumMetricDefinitions.isExtended(definition) ? RumMetricDefinitions.EXTENDED_NAMESPACE
                        : CUSTOM_NAMESPACE + RumMetricDefinitions.text(definition, "Namespace");
                Predicate<JsonNode> matches = RumMetricDefinitions.matcher(definition);
                events.forEach((key, event) -> {
                    if (matches.test(event)) {
                        datum(monitor, definition, event).ifPresent(datum -> metrics.publishMetricForAccount(
                                monitors.accountOf(monitor), namespace, datum, region, publicationId(key, held)));
                    }
                });
            }
        });
    }

    private static String publicationId(String eventKey, RumMetricDefinition definition) {
        return UUID.nameUUIDFromBytes((eventKey + "::" + definition.id()).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static Optional<MetricDatum> datum(AppMonitor monitor, JsonNode definition, JsonNode event) {
        String valueKey = RumMetricDefinitions.text(definition, "ValueKey");
        double value = 1;
        if (valueKey != null) {
            JsonNode found = RumMetricDefinitions.at(event, valueKey);
            if (!found.isNumber()) {
                LOG.debugv("No {0} metric from an event without a number at {1}",
                        RumMetricDefinitions.text(definition, "Name"), valueKey);
                return Optional.empty();
            }
            value = found.doubleValue();
        }
        List<Dimension> dimensions = new ArrayList<>();
        if (RumMetricDefinitions.isExtended(definition)) {
            // An extended metric is one of the default metrics, which have this dimension, with more dimensions.
            dimensions.add(new Dimension("application_name", monitor.getName()));
        }
        for (Map.Entry<String, JsonNode> dimension : definition.path("DimensionKeys").properties()) {
            JsonNode found = RumMetricDefinitions.at(event, dimension.getKey());
            if (found.isValueNode() && !found.isNull()) {
                dimensions.add(new Dimension(dimension.getValue().stringValue(), found.asString()));
            }
        }
        String unit = RumMetricDefinitions.text(definition, "UnitLabel");
        return Optional.of(MetricDatum.of(RumMetricDefinitions.text(definition, "Name"), unit == null ? "None" : unit,
                value, dimensions, event.path("event_timestamp").longValue() / 1000));
    }

    /** Checks a request that names a destination of the monitor {@code name}, and returns the destination's key. */
    private String check(String operation, String region, String name, ObjectNode request) {
        request.put("AppMonitorName", name);
        RumRequestShapes.check(operation, request);
        String prefix = prefix(region, monitors.getAppMonitor(region, name));
        String arn = RumMetricDefinitions.text(request, "DestinationArn");
        if (CLOUDWATCH.equals(RumMetricDefinitions.text(request, "Destination"))) {
            if (arn != null) {
                throw validation("DestinationArn can't be used with the destination CloudWatch.");
            }
            return prefix + CLOUDWATCH;
        }
        if (arn == null || arn.isEmpty()) {
            throw validation("DestinationArn is required for the destination Evidently.");
        }
        return prefix + evidently(arn);
    }

    private static void checkBatch(JsonNode items, String member) {
        if (items.size() > MAX_DEFINITIONS_PER_REQUEST) {
            throw validation(member + " can have at most " + MAX_DEFINITIONS_PER_REQUEST + " entries.");
        }
    }

    private RumMetricsDestination require(String key) {
        return destinations.get(key).orElseThrow(() -> notFound("The metrics destination"));
    }

    private void store(String key, RumMetricsDestination destination, List<RumMetricDefinition> definitions) {
        destinations.put(key, new RumMetricsDestination(destination.destination(), destination.arn(),
                destination.iamRoleArn(), List.copyOf(definitions)));
    }

    private static <T> PaginatedResult<T> page(List<T> items, Function<T, String> keyOf,
                                               ObjectNode request, String scope) {
        return Pagination.paginate(items, keyOf,
                request.hasNonNull("MaxResults") ? request.get("MaxResults").intValue() : null,
                RumMetricDefinitions.text(request, "NextToken"), DEFAULT_RESULTS, MAX_RESULTS, MAX_TOKEN_LENGTH,
                "ValidationException", scope);
    }

    private static String prefix(String region, AppMonitor monitor) {
        return RumKeys.prefix(region, monitor.getId());
    }

    private static String suffix(RumMetricsDestination destination) {
        return destination.arn() == null ? CLOUDWATCH : evidently(destination.arn());
    }

    private static String evidently(String arn) {
        return "Evidently::" + arn;
    }

    private static AwsException notFound(String what) {
        return new AwsException("ResourceNotFoundException", what + " was not found.", 404);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
