package io.floci.aws.services.cloudwatch.metricstreams;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamStatisticsConfiguration;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudWatchMetricStreamsServiceTest {

    private static final String REGION = "us-east-1";

    private CloudWatchMetricStreamsService service;

    @BeforeEach
    void setUp() {
        service = new CloudWatchMetricStreamsService(
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"));
    }

    private static MetricStream stream(String name) {
        MetricStream stream = new MetricStream();
        stream.setName(name);
        stream.setFirehoseArn("arn:aws:firehose:us-east-1:000000000000:deliverystream/metrics");
        stream.setRoleArn("arn:aws:iam::000000000000:role/metric-stream-role");
        stream.setOutputFormat("json");
        return stream;
    }

    @Test
    void putStoresTheDefinitionRunningWithAnArn() {
        MetricStream stored = service.putMetricStream(stream("ops"), REGION);

        assertEquals("arn:aws:cloudwatch:us-east-1:000000000000:metric-stream/ops", stored.getArn());
        assertEquals(MetricStream.STATE_RUNNING, stored.getState());
        assertTrue(stored.getCreationDate() > 0);
        assertEquals(stored.getCreationDate(), stored.getLastUpdateDate());
        assertEquals("json", service.getMetricStream("ops", REGION).getOutputFormat());
    }

    @Test
    void putOnExistingNameUpdatesTheDefinitionAndKeepsCreationStateAndTags() {
        MetricStream first = stream("ops");
        first.setTags(new LinkedHashMap<>(Map.of("env", "dev")));
        long createdAt = service.putMetricStream(first, REGION).getCreationDate();
        service.stopMetricStreams(List.of("ops"), REGION);

        MetricStream update = stream("ops");
        update.setOutputFormat("opentelemetry1.0");
        update.setTags(new LinkedHashMap<>(Map.of("env", "prod")));
        service.putMetricStream(update, REGION);

        MetricStream stored = service.getMetricStream("ops", REGION);
        assertEquals(createdAt, stored.getCreationDate());
        assertEquals("opentelemetry1.0", stored.getOutputFormat());
        assertEquals(MetricStream.STATE_STOPPED, stored.getState());
        assertEquals("dev", stored.getTags().get("env"));
        assertEquals(1, service.listMetricStreams(REGION).size());
    }

    @Test
    void putRequiresTheDocumentedParameters() {
        MetricStream missingRole = stream("ops");
        missingRole.setRoleArn(null);
        AwsException e = assertThrows(AwsException.class, () -> service.putMetricStream(missingRole, REGION));
        assertEquals("ValidationError", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());

        MetricStream blankRole = stream("ops");
        blankRole.setRoleArn(" ");
        assertEquals("MissingParameter",
                assertThrows(AwsException.class, () -> service.putMetricStream(blankRole, REGION)).getErrorCode());

        MetricStream badFormat = stream("ops");
        badFormat.setOutputFormat("csv");
        AwsException badFormatError = assertThrows(AwsException.class, () -> service.putMetricStream(badFormat, REGION));
        assertEquals("ValidationError", badFormatError.getErrorCode());
        assertEquals("1 validation error detected: Value 'csv' at 'outputFormat' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [opentelemetry1.0, json, opentelemetry0.7]", badFormatError.getMessage());
    }

    @Test
    void putRejectsIncludeAndExcludeFiltersTogether() {
        MetricStream both = stream("ops");
        both.setIncludeFilters(List.of(new MetricStreamFilter("AWS/EC2", List.of())));
        both.setExcludeFilters(List.of(new MetricStreamFilter("AWS/S3", List.of())));

        AwsException e = assertThrows(AwsException.class, () -> service.putMetricStream(both, REGION));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
    }

    @Test
    void getMissingStreamThrowsResourceNotFoundException() {
        AwsException e = assertThrows(AwsException.class, () -> service.getMetricStream("nope", REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void listIsScopedToTheRegionAndSortedByName() {
        service.putMetricStream(stream("zeta"), REGION);
        service.putMetricStream(stream("alpha"), REGION);
        service.putMetricStream(stream("other-region"), "eu-west-1");

        List<MetricStream> streams = service.listMetricStreams(REGION);
        assertEquals(List.of("alpha", "zeta"), streams.stream().map(MetricStream::getName).toList());
    }

    @Test
    void stopAndStartToggleTheState() {
        service.putMetricStream(stream("ops"), REGION);

        service.stopMetricStreams(List.of("ops"), REGION);
        assertEquals(MetricStream.STATE_STOPPED, service.getMetricStream("ops", REGION).getState());

        service.startMetricStreams(List.of("ops"), REGION);
        assertEquals(MetricStream.STATE_RUNNING, service.getMetricStream("ops", REGION).getState());
    }

    @Test
    void stopAndStartSkipAMissingNameAndAcceptAnEmptyList() {
        service.putMetricStream(stream("ops"), REGION);

        service.stopMetricStreams(List.of(), REGION);
        service.startMetricStreams(List.of(), REGION);
        service.stopMetricStreams(List.of("ops", "nope"), REGION);

        assertEquals(MetricStream.STATE_STOPPED, service.getMetricStream("ops", REGION).getState());
        assertThrows(AwsException.class, () -> service.getMetricStream("nope", REGION));
    }

    @Test
    void putRejectsAFilterWithoutANamespace() {
        MetricStream bad = stream("ops");
        bad.setExcludeFilters(List.of(new MetricStreamFilter(null, List.of("Errors"))));

        AwsException e = assertThrows(AwsException.class, () -> service.putMetricStream(bad, REGION));
        assertEquals("MissingParameter", e.getErrorCode());
        assertThrows(AwsException.class, () -> service.getMetricStream("ops", REGION));
    }

    @Test
    void putRejectsAnIncompleteStatisticsConfiguration() {
        MetricStreamStatisticsConfiguration noMetrics = new MetricStreamStatisticsConfiguration();
        noMetrics.setAdditionalStatistics(List.of("p99"));
        MetricStream first = stream("ops");
        first.setStatisticsConfigurations(List.of(noMetrics));
        assertEquals("InvalidParameterValue",
                assertThrows(AwsException.class, () -> service.putMetricStream(first, REGION)).getErrorCode());

        MetricStreamStatisticsConfiguration noStatistics = new MetricStreamStatisticsConfiguration();
        noStatistics.setIncludeMetrics(List.of(
                new MetricStreamStatisticsConfiguration.IncludeMetric("AWS/EC2", "CPUUtilization")));
        MetricStream second = stream("ops");
        second.setStatisticsConfigurations(List.of(noStatistics));
        assertEquals("InvalidParameterValue",
                assertThrows(AwsException.class, () -> service.putMetricStream(second, REGION)).getErrorCode());

        MetricStreamStatisticsConfiguration blankMetric = new MetricStreamStatisticsConfiguration();
        blankMetric.setIncludeMetrics(List.of(
                new MetricStreamStatisticsConfiguration.IncludeMetric("AWS/EC2", null)));
        blankMetric.setAdditionalStatistics(List.of("p99"));
        MetricStream third = stream("ops");
        third.setStatisticsConfigurations(List.of(blankMetric));
        assertEquals("MissingParameter",
                assertThrows(AwsException.class, () -> service.putMetricStream(third, REGION)).getErrorCode());
        assertTrue(service.listMetricStreams(REGION).isEmpty());
    }

    @Test
    void listPagesInNameOrderWithAnOpaqueToken() {
        for (String name : List.of("c", "a", "b")) {
            service.putMetricStream(stream(name), REGION);
        }

        PaginatedResult<MetricStream> first = service.listMetricStreams(2, null, REGION);
        assertEquals(List.of("a", "b"), first.items().stream().map(MetricStream::getName).toList());
        assertNotNull(first.nextToken());

        PaginatedResult<MetricStream> second = service.listMetricStreams(2, first.nextToken(), REGION);
        assertEquals(List.of("c"), second.items().stream().map(MetricStream::getName).toList());
        assertNull(second.nextToken());

        assertEquals("InvalidNextToken",
                assertThrows(AwsException.class,
                        () -> service.listMetricStreams(2, "not base64!", REGION)).getErrorCode());
        assertEquals("InvalidNextToken",
                assertThrows(AwsException.class,
                        () -> service.listMetricStreams(0, null, REGION)).getErrorCode());
    }

    @Test
    void deleteRemovesTheStreamAndToleratesAMissingOne() {
        service.putMetricStream(stream("ops"), REGION);

        service.deleteMetricStream("ops", REGION);
        service.deleteMetricStream("ops", REGION);

        assertTrue(service.listMetricStreams(REGION).isEmpty());
    }

    /**
     * The tags read are a copy: changing it leaves the stream's tags as they are, and a later tag change leaves an
     * earlier read as it was, so IAM's read of them can neither change them nor see them change under it.
     */
    @Test
    void theTagsReadAreACopy() {
        MetricStream tagged = stream("copy");
        tagged.setTags(new LinkedHashMap<>(Map.of("team", "platform")));
        String arn = service.putMetricStream(tagged, REGION).getArn();

        Map<String, String> read = service.listTagsForResource(arn, REGION);
        read.put("forged", "yes");
        service.tagResource(arn, Map.of("later", "change"), REGION);

        assertEquals(Map.of("team", "platform", "later", "change"), service.listTagsForResource(arn, REGION));
        assertEquals(Map.of("team", "platform", "forged", "yes"), read);
    }

    @Test
    void tagsRoundTripByArn() {
        MetricStream tagged = stream("ops");
        tagged.setTags(new LinkedHashMap<>(Map.of("team", "platform")));
        String arn = service.putMetricStream(tagged, REGION).getArn();

        assertTrue(CloudWatchMetricStreamsService.isMetricStreamArn(arn));
        assertFalse(CloudWatchMetricStreamsService.isMetricStreamArn(
                "arn:aws:cloudwatch:us-east-1:000000000000:alarm:ops"));
        // An alarm whose name holds the word is still an alarm.
        assertFalse(CloudWatchMetricStreamsService.isMetricStreamArn(
                "arn:aws:cloudwatch:us-east-1:000000000000:alarm:x:metric-stream/ops"));
        assertEquals("platform", service.listTagsForResource(arn, REGION).get("team"));

        service.tagResource(arn, Map.of("owner", "ops"), REGION);
        assertEquals("ops", service.listTagsForResource(arn, REGION).get("owner"));

        service.untagResource(arn, List.of("team"), REGION);
        assertFalse(service.listTagsForResource(arn, REGION).containsKey("team"));
    }

    /**
     * An ARN naming no stream is an error on all three operations, not a silent no-op. The ARN
     * used here differs from a working one only in the stream name, so the outcome cannot be
     * explained by the ARN failing to parse as a metric stream ARN.
     */
    @Test
    void tagOperationsRejectAnArnThatNamesNoStream() {
        String arn = service.putMetricStream(stream("ops"), REGION).getArn();
        String ghost = arn.replace("metric-stream/ops", "metric-stream/nosuch");
        assertTrue(CloudWatchMetricStreamsService.isMetricStreamArn(ghost));

        for (Runnable call : List.<Runnable>of(
                () -> service.tagResource(ghost, Map.of("env", "prod"), REGION),
                () -> service.untagResource(ghost, List.of("env"), REGION),
                () -> service.listTagsForResource(ghost, REGION))) {
            AwsException e = assertThrows(AwsException.class, call::run);
            assertEquals("ResourceNotFoundException", e.getErrorCode());
            assertEquals(404, e.getHttpStatus());
        }

        // The failures wrote nothing: the real stream still carries only what it was given.
        service.tagResource(arn, Map.of("team", "platform"), REGION);
        assertEquals(Map.of("team", "platform"), service.listTagsForResource(arn, REGION));
    }
}
