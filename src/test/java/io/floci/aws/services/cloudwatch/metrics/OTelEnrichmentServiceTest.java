package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.model.OTelEnrichment;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** OTel enrichment's lifecycle in one Region of an account, and the filters it stores. */
class OTelEnrichmentServiceTest {
    private static final String REGION = "us-east-1";

    private final ObservabilityAdminService observabilityAdmin = mock(ObservabilityAdminService.class);
    private Instant now = Instant.parse("2026-12-03T12:00:00Z");
    /** The time the service reads, which moves only when a test moves it. */
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    private OTelEnrichmentService service;

    @BeforeEach
    void setUp() {
        when(observabilityAdmin.telemetryEnrichmentRunning(REGION)).thenReturn(true);
        service = new OTelEnrichmentService(AccountAwareStorageBackend.inMemory("000000000000"), observabilityAdmin,
                clock);
    }

    @Test
    void enrichmentNeverStartedIsStopped() {
        assertTrue(service.get(REGION).isEmpty());
    }

    @Test
    void aStartStoresItsFiltersWithTagEnrichmentByDefault() {
        OTelEnrichment started = service.start(REGION, List.of(filter("AWS/EC2", "CPUUtilization")),
                List.of(filter("AWS/EBS")), null);

        assertEquals(List.of("AWS/EC2"), namespaces(started.includeFilters()));
        assertEquals(List.of("CPUUtilization"), started.includeFilters().getFirst().getMetricNames());
        assertEquals(List.of("AWS/EBS"), namespaces(started.excludeFilters()));
        assertTrue(started.enableTagEnrichment());
        assertEquals(now, started.createdAt());
        assertEquals(now, started.updatedAt());
        assertEquals(started, service.get(REGION).orElseThrow());
    }

    @Test
    void tagEnrichmentNeedsResourceTagsOnTelemetryAndEnrichmentWithoutTagsDoesNot() {
        when(observabilityAdmin.telemetryEnrichmentRunning(REGION)).thenReturn(false);

        AwsException refused = assertThrows(AwsException.class, () -> service.start(REGION, null, null, null));
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(OTelEnrichmentService.TAGS_ON_TELEMETRY_REQUIRED, refused.getMessage());
        assertThrows(AwsException.class, () -> service.start(REGION, null, null, true));
        assertTrue(service.get(REGION).isEmpty());

        assertFalse(service.start(REGION, null, null, false).enableTagEnrichment());
    }

    @Test
    void aStartWhileRunningChangesNothing() {
        OTelEnrichment first = service.start(REGION, List.of(filter("AWS/EC2")), null, true);
        now = now.plus(Duration.ofMinutes(1));
        when(observabilityAdmin.telemetryEnrichmentRunning(REGION)).thenReturn(false);

        OTelEnrichment second = service.start(REGION, List.of(filter("AWS/Lambda")), null, false);

        assertEquals(first, second);
        assertEquals(first, service.get(REGION).orElseThrow());
    }

    @Test
    void startIfStoppedStartsOnlyEnrichmentThatIsStopped() {
        OTelEnrichment started = service.startIfStopped(REGION, List.of(filter("AWS/EC2")), null, null).orElseThrow();
        now = now.plus(Duration.ofMinutes(1));

        assertTrue(service.startIfStopped(REGION, List.of(filter("AWS/Lambda")), null, null).isEmpty());
        assertEquals(started, service.get(REGION).orElseThrow());

        service.stop(REGION);
        assertEquals(List.of("AWS/Lambda"), namespaces(service.startIfStopped(REGION, List.of(filter("AWS/Lambda")),
                null, null).orElseThrow().includeFilters()));
    }

    @Test
    void anUpdateReplacesBothListsAndKeepsTheTagSettingItOmits() {
        OTelEnrichment started = service.start(REGION, List.of(filter("AWS/EC2")), List.of(filter("AWS/EBS")), false);
        now = now.plus(Duration.ofMinutes(1));

        OTelEnrichment updated = service.update(REGION, List.of(filter("AWS/Lambda")), null, null);

        assertEquals(List.of("AWS/Lambda"), namespaces(updated.includeFilters()));
        assertEquals(List.of(), updated.excludeFilters());
        assertFalse(updated.enableTagEnrichment());
        assertEquals(started.createdAt(), updated.createdAt());
        assertEquals(now, updated.updatedAt());
        assertEquals(updated, service.get(REGION).orElseThrow());

        assertTrue(service.update(REGION, null, null, true).enableTagEnrichment());
        assertEquals(List.of(), service.get(REGION).orElseThrow().includeFilters());
    }

    @Test
    void anUpdateWhileStoppedOrNeverStartedIsNotFound() {
        AwsException neverStarted = assertThrows(AwsException.class,
                () -> service.update(REGION, List.of(filter("AWS/EC2")), null, null));
        assertEquals("ResourceNotFoundException", neverStarted.getErrorCode());
        assertEquals(404, neverStarted.getHttpStatus());
        assertEquals("OTel enrichment is not enabled for this account", neverStarted.getMessage());

        service.start(REGION, null, null, null);
        service.stop(REGION);
        AwsException stopped = assertThrows(AwsException.class,
                () -> service.update(REGION, List.of(filter("AWS/EC2")), null, null));
        assertEquals(neverStarted.getMessage(), stopped.getMessage());
    }

    @Test
    void aStopDropsTheConfigurationAndAStopWhileStoppedChangesNothing() {
        service.stop(REGION);
        service.start(REGION, List.of(filter("AWS/EC2")), null, false);

        service.stop(REGION);
        service.stop(REGION);

        assertTrue(service.get(REGION).isEmpty());
        assertTrue(service.start(REGION, null, null, null).includeFilters().isEmpty());
    }

    @Test
    void aNamespaceStartingWithAColonIsRefusedAsAwsWordsItAndChangesNothing() {
        service.start(REGION, List.of(filter("Good")), null, null);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.update(REGION, List.of(filter(":Bad")), null, null));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("1 validation error detected: Value ':Bad' at 'includeFilters.1.member.namespace' failed to "
                + "satisfy constraint: Member must satisfy regular expression pattern: [^:].*", refused.getMessage());
        assertEquals(List.of("Good"), namespaces(service.get(REGION).orElseThrow().includeFilters()));
    }

    @Test
    void everyBrokenConstraintIsListedAndValidationComesBeforeNotFound() {
        List<MetricStreamFilter> exclude = List.of(filter("AWS/EC2"), new MetricStreamFilter(null, List.of()),
                filter("", "x".repeat(256)));

        AwsException refused = assertThrows(AwsException.class, () -> service.update(REGION, null, exclude, null));

        assertEquals("4 validation errors detected: "
                + "Value null at 'excludeFilters.2.member.namespace' failed to satisfy constraint: "
                + "Member must not be null; "
                + "Value '' at 'excludeFilters.3.member.namespace' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1; "
                + "Value '' at 'excludeFilters.3.member.namespace' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [^:].*; "
                + "Value '" + "x".repeat(256) + "' at 'excludeFilters.3.member.metricNames.1.member' failed to "
                + "satisfy constraint: Member must have length less than or equal to 255", refused.getMessage());
    }

    @Test
    void aListOverItsBoundIsRefusedAndSoAreMoreThanAHundredSelectorsCombined() {
        AwsException tooManyNames = assertThrows(AwsException.class, () -> service.start(REGION,
                List.of(filter("AWS/EC2", Collections.nCopies(101, "M").toArray(String[]::new))), null, null));
        assertEquals("1 validation error detected: Value at 'includeFilters.1.member.metricNames' failed to "
                + "satisfy constraint: Member must have length less than or equal to 100", tooManyNames.getMessage());

        AwsException combined = assertThrows(AwsException.class,
                () -> service.start(REGION, filters(60), filters(41), null));
        assertEquals("ValidationError", combined.getErrorCode());
        assertEquals("A maximum of 100 filters is allowed across IncludeFilters and ExcludeFilters combined.",
                combined.getMessage());

        assertEquals(100, service.start(REGION, filters(60), filters(40), null).includeFilters().size()
                + service.get(REGION).orElseThrow().excludeFilters().size());
    }

    @Test
    void aListNamingOneNamespaceTwiceIsRefusedButANamespaceInBothListsIsNot() {
        AwsException included = assertThrows(AwsException.class, () -> service.start(REGION,
                List.of(filter("AWS/SQS", "NumberOfMessagesSent"), filter("AWS/SQS", "NumberOfMessagesReceived")),
                null, null));
        assertEquals("ValidationError", included.getErrorCode());
        assertEquals(400, included.getHttpStatus());
        assertEquals("The service enforces a combined cap of 100 selectors across IncludeFilters and ExcludeFilters, "
                + "and rejects more than one selector for the same namespace within a direction.",
                included.getMessage());
        assertTrue(service.get(REGION).isEmpty(), "a refused start starts nothing");

        service.start(REGION, List.of(filter("AWS/SQS")), List.of(filter("AWS/SQS", "ApproximateAgeOfOldestMessage")),
                null);
        AwsException excluded = assertThrows(AwsException.class, () -> service.update(REGION, null,
                List.of(filter("AWS/EC2"), filter("AWS/EC2", "CPUUtilization")), null));
        assertEquals(OTelEnrichmentService.ONE_SELECTOR_PER_NAMESPACE, excluded.getMessage());
        assertEquals(List.of("AWS/SQS"), namespaces(service.get(REGION).orElseThrow().excludeFilters()),
                "a refused update changes nothing");

        assertEquals(List.of("AWS/SQS", "aws/sqs"), namespaces(service.update(REGION,
                List.of(filter("AWS/SQS"), filter("aws/sqs")), null, null).includeFilters()),
                "namespaces are matched exactly and are case-sensitive");
    }

    /**
     * Filters accepted before a rule was added are put back as they were, tag setting and all: a restore checks
     * nothing an update would, so a CloudFormation rollback can restore what an older Floci stored.
     */
    @Test
    void aRestorePutsBackFiltersAnUpdateWouldRefuse() {
        service.start(REGION, List.of(filter("AWS/EC2")), null, false);
        List<MetricStreamFilter> stored = List.of(filter("AWS/SQS", "NumberOfMessagesSent"),
                filter("AWS/SQS", "NumberOfMessagesReceived"));
        assertThrows(AwsException.class, () -> service.update(REGION, stored, null, null));

        OTelEnrichment restored = service.restore(REGION, stored, List.of(filter("AWS/SQS")));

        assertEquals(List.of("AWS/SQS", "AWS/SQS"), namespaces(restored.includeFilters()));
        assertEquals(List.of("AWS/SQS"), namespaces(restored.excludeFilters()));
        assertFalse(restored.enableTagEnrichment(), "the tag setting is kept");
        assertEquals(restored, service.get(REGION).orElseThrow());
        service.stop(REGION);
        assertThrows(AwsException.class, () -> service.restore(REGION, stored, null),
                "there is no enrichment to put filters back on once it is stopped");
    }

    @Test
    void eachRegionHasItsOwnEnrichment() {
        service.start(REGION, null, null, null);

        assertTrue(service.get("eu-west-1").isEmpty());
        assertThrows(AwsException.class, () -> service.update("eu-west-1", null, null, null));
    }

    @Test
    void aStoredFilterIsACopyOfTheRequestsFilter() {
        List<String> names = new ArrayList<>(List.of("CPUUtilization"));
        service.start(REGION, List.of(new MetricStreamFilter("AWS/EC2", names)), null, null);

        names.add("NetworkIn");

        assertEquals(List.of("CPUUtilization"),
                service.get(REGION).orElseThrow().includeFilters().getFirst().getMetricNames());
    }

    private static MetricStreamFilter filter(String namespace, String... metricNames) {
        return new MetricStreamFilter(namespace, new ArrayList<>(List.of(metricNames)));
    }

    private static List<MetricStreamFilter> filters(int count) {
        return IntStream.range(0, count).mapToObj(i -> filter("Namespace" + i)).toList();
    }

    private static List<String> namespaces(List<MetricStreamFilter> filters) {
        return filters.stream().map(MetricStreamFilter::getNamespace).toList();
    }
}
