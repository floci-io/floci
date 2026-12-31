package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration.ResourceMetricSelection;
import io.floci.aws.services.elasticache.ReplicationGroupDeleted;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Resource metrics configurations in one Region of an account, and the refusals AWS was recorded answering. */
class ResourceMetricsConfigurationServiceTest {
    private static final String REGION = "us-west-2";
    private static final String GROUP = "arn:aws:elasticache:us-west-2:000000000000:replicationgroup:my-cluster";

    private Instant now = Instant.parse("2026-12-04T12:00:00Z");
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
    private ResourceMetricsConfigurationService service;

    @BeforeEach
    void setUp() {
        service = new ResourceMetricsConfigurationService(AccountAwareStorageBackend.inMemory("000000000000"), clock);
    }

    @Test
    void aConfigurationIsCreatedReadReplacedAndDeleted() {
        ResourceMetricsConfiguration created = service.create(REGION, GROUP, selections("valkey.memory.used"));
        assertEquals(GROUP, created.resourceArn());
        assertEquals(selections("valkey.memory.used"), created.metricSelections());
        assertEquals(now, created.createdAt());
        assertEquals(now, created.updatedAt());
        assertEquals(created, service.get(REGION, GROUP));

        Instant createdAt = now;
        now = now.plus(Duration.ofMinutes(1));
        ResourceMetricsConfiguration replaced = service.update(REGION, GROUP, selections("valkey.keyspace.hits"));
        assertEquals(selections("valkey.keyspace.hits"), replaced.metricSelections());
        assertEquals(createdAt, replaced.createdAt());
        assertEquals(now, replaced.updatedAt());

        assertNull(service.update(REGION, GROUP, null).metricSelections(),
                "an update without selections removes the filter, so every detailed metric is collected");

        service.delete(REGION, GROUP);
        assertNotFound(() -> service.get(REGION, GROUP));
    }

    @Test
    void aSecondCreateForTheSameArnConflictsAndChangesNothing() {
        ResourceMetricsConfiguration first = service.create(REGION, GROUP, null);

        AwsException conflict = assertThrows(AwsException.class,
                () -> service.create(REGION, GROUP, selections("valkey.memory.used")));
        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals(409, conflict.getHttpStatus());
        assertEquals(ResourceMetricsConfigurationService.ALREADY_EXISTS, conflict.getMessage());
        assertEquals(first, service.get(REGION, GROUP));
    }

    @Test
    void anArnWithoutAConfigurationIsNotFoundForEveryOperationButCreate() {
        assertNotFound(() -> service.get(REGION, GROUP));
        assertNotFound(() -> service.update(REGION, GROUP, null));
        assertNotFound(() -> service.delete(REGION, GROUP));
    }

    @Test
    void eachRegionKeepsItsOwnConfigurations() {
        service.create(REGION, GROUP, null);

        assertNotFound(() -> service.get("us-east-1", GROUP));
    }

    @Test
    void deletingTheReplicationGroupDeletesItsConfiguration() {
        service.create(REGION, GROUP, null);
        String other = "arn:aws:elasticache:us-west-2:000000000000:replicationgroup:other";
        service.create(REGION, other, null);

        service.onReplicationGroupDeleted(new ReplicationGroupDeleted(GROUP));

        assertNotFound(() -> service.get(REGION, GROUP));
        assertEquals(other, service.get(REGION, other).resourceArn());
        service.onReplicationGroupDeleted(new ReplicationGroupDeleted(GROUP));
    }

    @Test
    void theStoredSelectionsAreCopies() {
        List<String> names = new ArrayList<>(List.of("valkey.memory.used"));
        service.create(REGION, GROUP, List.of(new ResourceMetricSelection(names)));

        names.add("valkey.keyspace.hits");

        assertEquals(selections("valkey.memory.used"), service.get(REGION, GROUP).metricSelections());
    }

    /** The refusals of the recorded fixture and check, which every operation answers alike. */
    @ParameterizedTest
    @MethodSource("recordedRefusals")
    void aRecordedRefusalIsAValidationErrorWithAwsMessage(String arn, List<ResourceMetricSelection> selections,
                                                         String message) {
        for (Runnable call : List.<Runnable>of(() -> service.create(REGION, arn, selections),
                () -> service.get(REGION, arn), () -> service.update(REGION, arn, selections),
                () -> service.delete(REGION, arn))) {
            AwsException refused = assertThrows(AwsException.class, call::run);
            assertEquals("ValidationError", refused.getErrorCode());
            assertEquals("com.amazon.coral.validate#ValidationException", refused.jsonType());
            assertEquals(400, refused.getHttpStatus());
            assertEquals(message, refused.getMessage());
        }
    }

    static Stream<Arguments> recordedRefusals() {
        String instance = "arn:aws:ec2:us-west-2:000000000000:instance/i-0123456789abcdef0";
        String notArn = "sim2real-cw-rmc-0001-not-shaped-like-an-arn";
        return Stream.of(
                Arguments.of(instance, selections("CPUUtilization"), "Unsupported resource type"),
                Arguments.of("arn:aws:dynamodb:us-west-2:000000000000:table/sim2real-cw-rmc-0001", null,
                        "Unsupported resource type"),
                Arguments.of("arn:aws:sqs:us-west-2:000000000000:sim2real-probe-cloudwatch-rmc-no-type",
                        selections("CPUUtilization"), "ARN is missing resource type"),
                Arguments.of(notArn, null, "1 validation error detected: Value '" + notArn + "' at 'resourceArn'"
                        + " failed to satisfy constraint: Member must satisfy regular expression pattern:"
                        + " arn:[a-zA-Z0-9-]+:[a-zA-Z0-9-]+:[a-zA-Z0-9-]*:\\d{12}:.+"));
    }

    @Test
    void theModelIsCheckedBeforeTheResourceType() {
        String instance = "arn:aws:ec2:us-west-2:000000000000:instance/i-0123456789abcdef0";
        List<ResourceMetricSelection> two = List.of(new ResourceMetricSelection(List.of("CPUUtilization")),
                new ResourceMetricSelection(List.of("DiskReadOps")));

        assertValidationError("1 validation error detected: Value '[ResourceMetricSelection(includeMetrics="
                + "[CPUUtilization]), ResourceMetricSelection(includeMetrics=[DiskReadOps])]' at 'metricSelections'"
                + " failed to satisfy constraint: Member must have length less than or equal to 1",
                () -> service.create(REGION, instance, two));
    }

    @Test
    void everySelectionConstraintIsChecked() {
        assertValidationError("1 validation error detected: Value '[]' at 'metricSelections' failed to satisfy"
                + " constraint: Member must have length greater than or equal to 1",
                () -> service.create(REGION, GROUP, List.of()));
        assertValidationError("1 validation error detected: Value null at 'metricSelections.1.member.includeMetrics'"
                + " failed to satisfy constraint: Member must not be null",
                () -> service.create(REGION, GROUP, List.of(new ResourceMetricSelection(null))));
        assertValidationError("1 validation error detected: Value '[]' at 'metricSelections.1.member.includeMetrics'"
                + " failed to satisfy constraint: Member must have length greater than or equal to 1",
                () -> service.update(REGION, GROUP, List.of(new ResourceMetricSelection(List.of()))));
        List<String> tooMany = Collections.nCopies(501, "m");
        assertValidationError("1 validation error detected: Value '" + tooMany + "' at"
                + " 'metricSelections.1.member.includeMetrics' failed to satisfy constraint: Member must have length"
                + " less than or equal to 500",
                () -> service.create(REGION, GROUP, List.of(new ResourceMetricSelection(tooMany))));
        assertValidationError("1 validation error detected: Value '' at"
                + " 'metricSelections.1.member.includeMetrics.2.member' failed to satisfy constraint: Member must"
                + " have length greater than or equal to 1",
                () -> service.create(REGION, GROUP, List.of(new ResourceMetricSelection(List.of("m", "")))));
        assertValidationError("1 validation error detected: Value null at"
                + " 'metricSelections.1.member.includeMetrics.1.member' failed to satisfy constraint: Member must"
                + " not be null",
                () -> service.create(REGION, GROUP, List.of(new ResourceMetricSelection(Arrays.asList(
                        (String) null)))));
    }

    @Test
    void theArnIsRequiredWithinItsLengthBounds() {
        assertValidationError("1 validation error detected: Value null at 'resourceArn' failed to satisfy"
                + " constraint: Member must not be null", () -> service.get(REGION, null));
        assertValidationError("2 validation errors detected: Value 'arn:aws' at 'resourceArn' failed to satisfy"
                + " constraint: Member must have length greater than or equal to 20; Value 'arn:aws' at"
                + " 'resourceArn' failed to satisfy constraint: Member must satisfy regular expression pattern: "
                + ResourceMetricsConfigurationService.ARN_PATTERN, () -> service.get(REGION, "arn:aws"));
    }

    private static List<ResourceMetricSelection> selections(String... names) {
        return List.of(new ResourceMetricSelection(List.of(names)));
    }

    private static void assertNotFound(Runnable call) {
        AwsException missing = assertThrows(AwsException.class, call::run);
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
        assertEquals(ResourceMetricsConfigurationService.NOT_FOUND, missing.getMessage());
    }

    private static void assertValidationError(String message, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }
}
