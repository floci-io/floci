package io.floci.aws.services.s3vectors;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3AccessLogTarget;
import io.floci.aws.services.s3.S3AccessLogs;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3vectors.model.VectorBucketLogging;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S3VectorsAccessLogsTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:20:30.045Z");
    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "123456789012";
    private static final String BUCKET_ARN = "arn:aws:s3vectors:eu-west-1:123456789012:bucket/source";
    private static final VectorBucketLogging LOGGING = new VectorBucketLogging("logs", "v/", "EventTime");

    private final S3VectorsService service = mock(S3VectorsService.class);
    private final S3Service s3Service = mock(S3Service.class);
    private final ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
    private final S3VectorsAccessLogs logs = new S3VectorsAccessLogs(service, s3Service,
            mock(IamEnforcementFilter.class), authorizer, mock(RegionResolver.class),
            mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void theTargetMeetsEveryRequirement() {
        when(s3Service.ownsBucket("logs")).thenReturn(true);
        when(s3Service.findBucketRegion("logs")).thenReturn(Optional.of(REGION));
        when(s3Service.defaultEncryptionAlgorithm("logs")).thenReturn(Optional.of("AES256"));
        when(s3Service.bucketPartition("logs")).thenReturn("aws");
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.ALLOW);
    }

    @Test
    void aTargetThatMeetsTheRequirementsIsSetAndNoneTurnsLoggingOff() {
        logs.putLogging("source", LOGGING, REGION);
        verify(service).putLogging("source", LOGGING, REGION);

        logs.putLogging("source", null, REGION);
        verify(service).putLogging("source", null, REGION);
    }

    @Test
    void aTargetMissingARequirementIsRefusedNamingIt() {
        when(s3Service.ownsBucket("logs")).thenReturn(false);
        assertRefused("same AWS account");
        when(s3Service.ownsBucket("logs")).thenReturn(true);
        when(s3Service.findBucketRegion("logs")).thenReturn(Optional.of("us-east-1"));
        assertRefused("same AWS Region");
        when(s3Service.findBucketRegion("logs")).thenReturn(Optional.of(REGION));
        when(s3Service.isObjectLockEnabled("logs")).thenReturn(true);
        assertRefused("Object Lock");
        verify(service, never()).putLogging(anyString(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:kms", "aws:kms:dsse"})
    void aTargetWithKmsDefaultEncryptionIsRefused(String algorithm) {
        when(s3Service.defaultEncryptionAlgorithm("logs")).thenReturn(Optional.of(algorithm));
        assertRefused("default encryption");
    }

    @Test
    void aPrefixIsLimitedByItsBytesNotItsCharacters() {
        VectorBucketLogging longest = new VectorBucketLogging("logs", "é".repeat(400), "EventTime");
        logs.putLogging("source", longest, REGION);
        verify(service).putLogging("source", longest, REGION);
        AwsException refused = assertThrows(AwsException.class, () -> logs.putLogging("source",
                new VectorBucketLogging("logs", "é".repeat(401), "EventTime"), REGION));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aLoggingStatusIsReadCheckedAgainstTheModel() {
        Map<String, Object> keyFormat = Map.of("partitionedPrefix", Map.of("partitionDateSource", "DeliveryTime"));
        assertEquals(new VectorBucketLogging("logs", "v/", "DeliveryTime"),
                S3VectorsAccessLogs.loggingOf(Map.of("loggingEnabled", Map.of("targetBucket", "logs", "targetPrefix",
                        "v/", "targetObjectKeyFormat", keyFormat))));
        assertNull(S3VectorsAccessLogs.loggingOf(Map.of()));
        assertThrows(AwsException.class, () -> S3VectorsAccessLogs.loggingOf(null));
        assertThrows(AwsException.class, () -> S3VectorsAccessLogs.loggingOf(
                Map.of("loggingEnabled", Map.of("targetBucket", "logs"))));
    }

    @Test
    void recordsAreDeliveredUnderTheAccountRegionBucketAndDayAsTheLogDeliveryService() {
        logs.record(source(), record("PutVectors", null));
        logs.deliver();

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service).putObject(eq("logs"), key.capture(), body.capture(), eq("text/plain"), eq(Map.of()));
        assertTrue(key.getValue().matches("v/123456789012/eu-west-1/source/2026/12/06/2026-12-06-00-00-00-[0-9A-F]{16}"),
                key.getValue());
        assertEquals(record("PutVectors", null).line() + "\n", new String(body.getValue(), StandardCharsets.UTF_8));
        verify(authorizer).authorize("logging.s3.amazonaws.com", "s3:PutObject", "arn:aws:s3:::logs/" + key.getValue(),
                BUCKET_ARN, ACCOUNT);
    }

    @Test
    void recordsATargetNoLongerTakesAreDropped() {
        when(authorizer.authorize(anyString(), anyString(), startsWith("arn:aws:s3:::logs/"), anyString(),
                anyString())).thenReturn(Decision.DENY);
        deliverOne();
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.ALLOW);
        when(s3Service.isRequesterPays("logs")).thenReturn(true);
        deliverOne();
        when(s3Service.isRequesterPays("logs")).thenReturn(false);
        when(s3Service.ownsBucket("logs")).thenReturn(false);
        deliverOne();
        when(s3Service.ownsBucket("logs")).thenReturn(true);
        logs.deliver();

        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void aResetDropsTheRecordsMadeBeforeIt() {
        logs.record(source(), record("PutVectors", null));
        logs.beforeReset();
        logs.clear();
        logs.afterReset();
        logs.deliver();

        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void aRecordHasTheGuidesFieldsInOrder() {
        assertEquals(BUCKET_ARN + " source " + BUCKET_ARN + "/index/i i [06/Dec/2026:10:20:30 +0000] 192.0.2.3 "
                        + "arn:aws:iam::123456789012:root REQ S3Vectors.QueryVectors 200 - 42 7 5 \"-\" \"my agent\" "
                        + "SigV4 - AuthHeader localhost TLSv1.3 2026-12-06T10:20:30.045Z Yes - - Yes - -",
                record("QueryVectors", new S3VectorsAccessLogRecord.Query(true, 0, true, false)).line());
        assertTrue(record("QueryVectors", new S3VectorsAccessLogRecord.Query(false, 2, false, true)).line()
                .endsWith(" 2026-12-06T10:20:30.045Z - Yes 2 - Yes -"));
        assertTrue(record("PutVectors", null).line().endsWith(" 2026-12-06T10:20:30.045Z - - - - - -"));
    }

    private void deliverOne() {
        logs.record(source(), record("PutVectors", null));
        logs.deliver();
    }

    private void assertRefused(String requirement) {
        AwsException refused = assertThrows(AwsException.class, () -> logs.putLogging("source", LOGGING, REGION));
        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(requirement), refused.getMessage());
    }

    private static S3VectorsAccessLogs.Source source() {
        return new S3VectorsAccessLogs.Source(new S3AccessLogs.Log(ACCOUNT, REGION, "source",
                new S3AccessLogTarget("logs", "v/", S3AccessLogTarget.KeyFormat.EVENT_TIME)), BUCKET_ARN);
    }

    private static S3VectorsAccessLogRecord record(String operation, S3VectorsAccessLogRecord.Query query) {
        return new S3VectorsAccessLogRecord(BUCKET_ARN, "source", BUCKET_ARN + "/index/i", "i", NOW, "192.0.2.3",
                "arn:aws:iam::123456789012:root", "REQ", operation, 200, null, 42, 7, 5, null, "my agent", "SigV4",
                "AuthHeader", "localhost", "TLSv1.3", query);
    }
}
