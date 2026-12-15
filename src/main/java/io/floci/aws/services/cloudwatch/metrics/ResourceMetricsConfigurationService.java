package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration.ResourceMetricSelection;
import io.floci.aws.services.elasticache.ReplicationGroupDeleted;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * CloudWatch detailed monitoring for OpenTelemetry metrics: "Each AWS resource identified by its ARN can have at most
 * one ResourceMetricsConfiguration", kept per Region of an account and keyed by the resource's ARN.
 *
 * <p>A request is checked against the model first, every violation listed in AWS's form, so a metric selection list
 * that is too long is refused even for an ARN no configuration can take. Then the ARN must name a resource type,
 * "ARN is missing resource type", and one that supports detailed monitoring, "Unsupported resource type". Each of these
 * refusals is a {@code ValidationError} whose body names {@code com.amazon.coral.validate#ValidationException}, as
 * AWS answers them. The one resource the guides document is a node-based Valkey
 * replication group of ElastiCache, "identified by its ARN", so {@code elasticache} {@code replicationgroup} is the
 * one type taken. AWS documents no refusal for an ARN naming no existing resource, so none is made.
 *
 * <p>"When you delete a replication group, its resource metrics configuration is deleted automatically."
 */
@ApplicationScoped
public class ResourceMetricsConfigurationService implements Resettable {
    /**
     * The refusal of a create for an ARN that has a configuration. AWS quotes no message for it, so this one is the
     * documentation of the modeled {@code ConflictException}.
     */
    static final String ALREADY_EXISTS = "This operation attempted to create a resource that already exists.";
    /** The refusal for an ARN without a configuration, from the modeled exception's documentation, as above. */
    static final String NOT_FOUND = "The named resource does not exist.";
    static final String MISSING_RESOURCE_TYPE = "ARN is missing resource type";
    static final String UNSUPPORTED_RESOURCE_TYPE = "Unsupported resource type";
    /** The model's pattern for {@code ResourceArn}, which AWS's message quotes as written here. */
    static final String ARN_PATTERN = "arn:[a-zA-Z0-9-]+:[a-zA-Z0-9-]+:[a-zA-Z0-9-]*:\\d{12}:.+";
    private static final Pattern ARN = Pattern.compile(ARN_PATTERN);
    /** The resource types that support detailed monitoring, as {@code <service>:<resource type>}. */
    private static final Set<String> SUPPORTED_TYPES = Set.of("elasticache:replicationgroup");
    private static final int MIN_ARN_LENGTH = 20;
    private static final int MAX_ARN_LENGTH = 2048;
    private static final int MAX_SELECTIONS = 1;
    private static final int MAX_METRICS = 500;
    private static final int MAX_METRIC_NAME_LENGTH = 255;

    private final AccountAwareStorageBackend<ResourceMetricsConfiguration> configurations;
    private final Clock clock;

    @Inject
    public ResourceMetricsConfigurationService(StorageFactory storageFactory) {
        this(storageFactory.create("cloudwatchmetrics", "cw-resource-metrics-configurations.json",
                new TypeReference<Map<String, ResourceMetricsConfiguration>>() {}), Clock.systemUTC());
    }

    ResourceMetricsConfigurationService(AccountAwareStorageBackend<ResourceMetricsConfiguration> configurations,
                                        Clock clock) {
        this.configurations = configurations;
        this.clock = clock;
    }

    /**
     * Creates the configuration of {@code resourceArn} in {@code region}; {@code null} selections collect "all
     * available detailed metrics". An ARN that has one already answers {@code ConflictException} (409).
     */
    public synchronized ResourceMetricsConfiguration create(String region, String resourceArn,
                                                            List<ResourceMetricSelection> metricSelections) {
        validate(resourceArn, metricSelections);
        String key = key(region, resourceArn);
        if (configurations.get(key).isPresent()) {
            throw new AwsException("ConflictException", ALREADY_EXISTS, 409);
        }
        Instant now = clock.instant();
        ResourceMetricsConfiguration created = new ResourceMetricsConfiguration(resourceArn,
                copy(metricSelections), now, now);
        configurations.put(key, created);
        return created;
    }

    /** The configuration of {@code resourceArn} in {@code region}. */
    public ResourceMetricsConfiguration get(String region, String resourceArn) {
        validate(resourceArn, null);
        return existing(key(region, resourceArn));
    }

    /**
     * The configuration of {@code resourceArn} in {@code accountId}'s {@code region}, read outside any request, as a
     * service reads it to learn which detailed metrics to emit; empty when the resource has none.
     */
    public Optional<ResourceMetricsConfiguration> find(String accountId, String region, String resourceArn) {
        return AccountAwareStorageBackend.getInAccount(configurations, accountId, key(region, resourceArn));
    }

    /**
     * Replaces the selections of {@code resourceArn}'s configuration: "The MetricSelections value that you provide
     * replaces any existing metric selections for the resource; it is not merged with them. If you omit
     * MetricSelections, Amazon CloudWatch removes any existing metric selection filter".
     */
    public synchronized ResourceMetricsConfiguration update(String region, String resourceArn,
                                                            List<ResourceMetricSelection> metricSelections) {
        validate(resourceArn, metricSelections);
        String key = key(region, resourceArn);
        ResourceMetricsConfiguration updated = new ResourceMetricsConfiguration(resourceArn, copy(metricSelections),
                existing(key).createdAt(), clock.instant());
        configurations.put(key, updated);
        return updated;
    }

    /** Deletes the configuration of {@code resourceArn} in {@code region}. */
    public synchronized void delete(String region, String resourceArn) {
        validate(resourceArn, null);
        String key = key(region, resourceArn);
        existing(key);
        configurations.delete(key);
    }

    /** Deletes the configuration of a replication group that is gone, in the Region its ARN names. */
    synchronized void onReplicationGroupDeleted(@Observes ReplicationGroupDeleted deleted) {
        configurations.delete(key(AwsArnUtils.parse(deleted.arn()).region(), deleted.arn()));
    }

    private ResourceMetricsConfiguration existing(String key) {
        return configurations.get(key).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", NOT_FOUND, 404));
    }

    private static void validate(String resourceArn, List<ResourceMetricSelection> metricSelections) {
        List<String> violations = new ArrayList<>();
        if (resourceArn == null) {
            violations.add(SmithyValidationErrors.notNull("resourceArn"));
        } else {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange("resourceArn", resourceArn,
                    MIN_ARN_LENGTH, MAX_ARN_LENGTH));
            if (!ARN.matcher(resourceArn).matches()) {
                violations.add(SmithyValidationErrors.pattern("resourceArn", resourceArn, ARN_PATTERN));
            }
        }
        if (metricSelections != null) {
            addIfPresent(violations, SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange("metricSelections",
                    render(metricSelections), metricSelections.size(), 1, MAX_SELECTIONS));
            for (int i = 0; i < metricSelections.size(); i++) {
                String path = "metricSelections." + (i + 1) + ".member.includeMetrics";
                List<String> names = metricSelections.get(i).includeMetrics();
                if (names == null) {
                    violations.add(SmithyValidationErrors.notNull(path));
                    continue;
                }
                addIfPresent(violations, SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange(path,
                        String.valueOf(names), names.size(), 1, MAX_METRICS));
                for (int j = 0; j < names.size(); j++) {
                    String namePath = path + "." + (j + 1) + ".member";
                    if (names.get(j) == null) {
                        violations.add(SmithyValidationErrors.notNull(namePath));
                    } else {
                        addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(namePath, names.get(j), 1,
                                MAX_METRIC_NAME_LENGTH));
                    }
                }
            }
        }
        if (!violations.isEmpty()) {
            throw CloudWatchMetricsException.validationError(SmithyValidationErrors.message(violations));
        }
        // The pattern holds, so the ARN parses, its last part being the resource.
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        String resource = arn.resource();
        int slash = resource.indexOf('/');
        int colon = resource.indexOf(':');
        int separator = slash < 0 ? colon : colon < 0 ? slash : Math.min(slash, colon);
        if (separator < 0) {
            throw CloudWatchMetricsException.validationError(MISSING_RESOURCE_TYPE);
        }
        if (!SUPPORTED_TYPES.contains(arn.service() + ":" + resource.substring(0, separator))) {
            throw CloudWatchMetricsException.validationError(UNSUPPORTED_RESOURCE_TYPE);
        }
    }

    /**
     * The selections as AWS's message writes them: "Value '[ResourceMetricSelection(includeMetrics=[CPUUtilization]),
     * ResourceMetricSelection(includeMetrics=[DiskReadOps])]' at 'metricSelections' failed to satisfy constraint:
     * Member must have length less than or equal to 1".
     */
    private static String render(List<ResourceMetricSelection> metricSelections) {
        return metricSelections.stream()
                .map(selection -> "ResourceMetricSelection(includeMetrics=" + selection.includeMetrics() + ")")
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    /** The selections as stored, copies a caller's later change cannot reach. */
    private static List<ResourceMetricSelection> copy(List<ResourceMetricSelection> metricSelections) {
        return metricSelections == null ? null : metricSelections.stream()
                .map(selection -> new ResourceMetricSelection(List.copyOf(selection.includeMetrics())))
                .toList();
    }

    private static String key(String region, String resourceArn) {
        return region + "::" + resourceArn;
    }

    @Override
    public void clear() {
        configurations.clear();
    }
}
