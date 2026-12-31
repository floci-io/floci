package io.floci.aws.services.cloudwatch.metricstreams;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamStatisticsConfiguration;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * CloudWatch metric streams. A stream is pure metadata here: Floci stores the definition and
 * its running or stopped state and never delivers metrics to the Firehose delivery stream it
 * names, so there is no backing behaviour behind the record.
 */
@ApplicationScoped
public class CloudWatchMetricStreamsService {

    private static final Logger LOG = Logger.getLogger(CloudWatchMetricStreamsService.class);

    /** The OutputFormat values PutMetricStream documents. */
    private static final Set<String> OUTPUT_FORMATS = Set.of("json", "opentelemetry0.7", "opentelemetry1.0");

    /** ListMetricStreams documents MaxResults as 1 to 500. */
    private static final int MAX_PAGE = 500;

    private final StorageBackend<String, MetricStream> streamStore;
    private final RegionResolver regionResolver;

    @Inject
    public CloudWatchMetricStreamsService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this.streamStore = storageFactory.create("cloudwatchmetrics", "cwmetricstreams.json",
                new TypeReference<Map<String, MetricStream>>() {});
        this.regionResolver = regionResolver;
    }

    // Public rather than package-private so handler tests in the metrics package can build
    // the service over an InMemoryStorage without standing up Quarkus.
    public CloudWatchMetricStreamsService(StorageBackend<String, MetricStream> streamStore,
                                          RegionResolver regionResolver) {
        this.streamStore = streamStore;
        this.regionResolver = regionResolver;
    }

    /**
     * Creates the stream, or updates the definition when the name is already taken.
     *
     * <p>An update keeps the creation date, the state and the tags of the existing stream. AWS
     * documents Tags on PutMetricStream as applying to a new stream only, so a Put that updates
     * an existing one ignores the tags on the request.
     */
    public MetricStream putMetricStream(MetricStream stream, String region) {
        requireParameter(stream.getName(), "Name");
        requireValidName(stream.getName());
        requireParameter(stream.getFirehoseArn(), "FirehoseArn");
        requireParameter(stream.getRoleArn(), "RoleArn");
        requireParameter(stream.getOutputFormat(), "OutputFormat");
        if (!OUTPUT_FORMATS.contains(stream.getOutputFormat())) {
            throw new AwsException("InvalidParameterValue",
                    "OutputFormat must be one of json, opentelemetry0.7 or opentelemetry1.0.", 400);
        }
        if (!stream.getIncludeFilters().isEmpty() && !stream.getExcludeFilters().isEmpty()) {
            throw new AwsException("InvalidParameterCombination",
                    "IncludeFilters and ExcludeFilters cannot both be specified.", 400);
        }
        validateFilters(stream.getIncludeFilters(), "IncludeFilters");
        validateFilters(stream.getExcludeFilters(), "ExcludeFilters");
        validateStatisticsConfigurations(stream.getStatisticsConfigurations());

        long now = Instant.now().getEpochSecond();
        MetricStream existing = streamStore.get(key(region, stream.getName())).orElse(null);
        if (existing != null) {
            stream.setCreationDate(existing.getCreationDate());
            stream.setState(existing.getState());
            stream.setTags(new LinkedHashMap<>(existing.getTags()));
        } else {
            stream.setCreationDate(now);
            stream.setState(MetricStream.STATE_RUNNING);
        }
        stream.setLastUpdateDate(now);
        stream.setArn(regionResolver.buildArn("cloudwatch", region, "metric-stream/" + stream.getName()));
        streamStore.put(key(region, stream.getName()), stream);
        LOG.debugv("PutMetricStream: {0} in {1}", stream.getName(), region);
        return stream;
    }

    public MetricStream getMetricStream(String name, String region) {
        requireParameter(name, "Name");
        requireValidName(name);
        return streamStore.get(key(region, name)).orElseThrow(CloudWatchMetricStreamsService::notFound);
    }

    /** PutMetricStream's Name documentation gives the characters: A-Z, a-z, 0-9, "-" and "_". Get answers the same way. */
    private static void requireValidName(String name) {
        if (!CloudWatchDashboardsService.VALID_NAME.matcher(name).matches()) {
            throw new AwsException("InvalidParameterValue", "Invalid Name", 400);
        }
    }

    /** Deleting a stream that is not there is a no-op, which is how AWS answers it. */
    public void deleteMetricStream(String name, String region) {
        requireParameter(name, "Name");
        streamStore.delete(key(region, name));
        LOG.debugv("DeleteMetricStream: {0} in {1}", name, region);
    }

    public List<MetricStream> listMetricStreams(String region) {
        return streamStore.scan(k -> k.startsWith(region + "::")).stream()
                .sorted(Comparator.comparing(MetricStream::getName))
                .toList();
    }

    /**
     * One page of the region's streams in name order. The token is the shared opaque cursor,
     * so a page stays resumable when streams are added or removed between requests.
     */
    public PaginatedResult<MetricStream> listMetricStreams(Integer maxResults, String nextToken, String region) {
        return Pagination.paginate(listMetricStreams(region), MetricStream::getName,
                maxResults, nextToken, MAX_PAGE, "InvalidNextToken");
    }

    public void startMetricStreams(List<String> names, String region) {
        setState(names, MetricStream.STATE_RUNNING, region);
    }

    public void stopMetricStreams(List<String> names, String region) {
        setState(names, MetricStream.STATE_STOPPED, region);
    }

    /**
     * Names that match no stream are skipped and an empty list is a no-op, as on AWS; the
     * existing names in the same batch still change state. An absent list (null) or a name outside
     * 1 to 255 characters is refused with the Query protocol's ValidationError; the JSON handler
     * answers the same message as ValidationException.
     */
    private void setState(List<String> names, String state, String region) {
        if (names == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("names"));
        }
        String violation = SmithyValidationErrors.memberLengthOutOfRange("names", names, 1, 255);
        if (violation != null) {
            throw SmithyValidationErrors.validationError(violation);
        }
        long now = Instant.now().getEpochSecond();
        for (String name : names) {
            streamStore.get(key(region, name)).ifPresent(stream -> {
                stream.setState(state);
                stream.setLastUpdateDate(now);
                streamStore.put(key(region, name), stream);
            });
        }
        LOG.debugv("Metric streams {0} in {1} are now {2}", names, region, state);
    }

    private static void validateFilters(List<MetricStreamFilter> filters, String element) {
        for (MetricStreamFilter filter : filters) {
            if (filter.getNamespace() == null || filter.getNamespace().isBlank()) {
                throw new AwsException("MissingParameter",
                        "Each member of " + element + " requires a Namespace.", 400);
            }
        }
    }

    private static void validateStatisticsConfigurations(List<MetricStreamStatisticsConfiguration> configurations) {
        for (MetricStreamStatisticsConfiguration configuration : configurations) {
            if (configuration.getIncludeMetrics().isEmpty()) {
                throw new AwsException("InvalidParameterValue",
                        "Each member of StatisticsConfigurations requires at least one IncludeMetrics entry.", 400);
            }
            if (configuration.getAdditionalStatistics().isEmpty()) {
                throw new AwsException("InvalidParameterValue",
                        "Each member of StatisticsConfigurations requires at least one AdditionalStatistics entry.", 400);
            }
            for (MetricStreamStatisticsConfiguration.IncludeMetric metric : configuration.getIncludeMetrics()) {
                if (metric.namespace() == null || metric.namespace().isBlank()
                        || metric.metricName() == null || metric.metricName().isBlank()) {
                    throw new AwsException("MissingParameter",
                            "Each IncludeMetrics entry requires a Namespace and a MetricName.", 400);
                }
            }
        }
    }

    /**
     * Whether an ARN names a metric stream. CloudWatch's tag operations take one ARN for every
     * taggable resource it owns, so the handler needs to know which service should answer.
     */
    public static boolean isMetricStreamArn(String resourceArn) {
        // The resource part the ARN starts with, not a match anywhere in it: another kind's name may hold this word
        // (an alarm named x:metric-stream/y).
        return AwsArnUtils.resourceIfArnFor(resourceArn, "cloudwatch")
                .filter(resource -> resource.startsWith("metric-stream/")).isPresent();
    }

    /**
     * The resource's tags, as a copy taken under the monitor its tag changes hold, so a concurrent change, IAM's read
     * of them for an {@code aws:ResourceTag} condition included, sees them whole or not at all.
     */
    public synchronized Map<String, String> listTagsForResource(String resourceArn, String region) {
        return new LinkedHashMap<>(requireStream(resourceArn, region).getTags());
    }

    public synchronized void tagResource(String resourceArn, Map<String, String> tags, String region) {
        MetricStream stream = requireStream(resourceArn, region);
        stream.getTags().putAll(tags);
        streamStore.put(key(region, stream.getName()), stream);
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys, String region) {
        MetricStream stream = requireStream(resourceArn, region);
        tagKeys.forEach(stream.getTags()::remove);
        streamStore.put(key(region, stream.getName()), stream);
    }

    /**
     * Resolves the stream an ARN names, or reports that nothing does. The tag operations declare
     * {@code ResourceNotFoundException}, the same code {@code GetMetricStream} already answers
     * with, so an unknown ARN here reads the same way an unknown name does: no message.
     */
    private MetricStream requireStream(String resourceArn, String region) {
        return findByArn(resourceArn, region).orElseThrow(CloudWatchMetricStreamsService::notFound);
    }

    private Optional<MetricStream> findByArn(String resourceArn, String region) {
        return streamStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(s -> resourceArn.equals(s.getArn()))
                .findFirst();
    }

    private static void requireParameter(String value, String name) {
        if (value == null) {
            String member = Character.toLowerCase(name.charAt(0)) + name.substring(1);
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull(member));
        }
        if (value.isBlank()) {
            throw new AwsException("MissingParameter", "The parameter " + name + " is required.", 400);
        }
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }

    /** AWS answers GetMetricStream's ResourceNotFoundException by its code alone, with no message. */
    private static AwsException notFound() {
        return new AwsException("ResourceNotFoundException", null, 404);
    }
}
