package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.lifecycle.ShutdownOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Access log files and the enable-time bucket check, against the Application Load Balancers guide. */
class ElbV2AccessLogsTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:20:30Z");
    private static final String ARN =
            "arn:aws:elasticloadbalancing:us-east-1:123456789012:loadbalancer/app/my-loadbalancer/50dc6c495c0c9188";
    private static final ElbV2AccessLogs.Log LOG =
            new ElbV2AccessLogs.Log("123456789012", "us-east-1", ARN, "logs", "my-prefix");
    private static final String DENIED = "Access Denied for bucket: logs. Please check S3bucket permission";

    private final S3Service s3Service = mock(S3Service.class);
    private final ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
    private final ElbV2AccessLogs logs = new ElbV2AccessLogs(s3Service, authorizer,
            mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), Clock.fixed(NOW, ZoneOffset.UTC), 4);

    @BeforeEach
    void bucketTakesTheLogs() {
        when(s3Service.bucketPartition("logs")).thenReturn("aws");
        when(s3Service.defaultEncryptionAlgorithm("logs")).thenReturn(Optional.of("AES256"));
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.ALLOW);
    }

    @Test
    void onlyEnabledAttributesNamingABucketKeepALog() {
        assertEquals(Optional.empty(), ElbV2AccessLogs.logOf("123456789012", "us-east-1", ARN,
                Map.of("access_logs.s3.enabled", "false", "access_logs.s3.bucket", "logs")));
        assertEquals(Optional.empty(), ElbV2AccessLogs.logOf("123456789012", "us-east-1", ARN,
                Map.of("access_logs.s3.enabled", "true", "access_logs.s3.bucket", "")));
        assertEquals(Optional.of(new ElbV2AccessLogs.Log("123456789012", "us-east-1", ARN, "logs", "")),
                ElbV2AccessLogs.logOf("123456789012", "us-east-1", ARN,
                        Map.of("access_logs.s3.enabled", "true", "access_logs.s3.bucket", "logs")));
    }

    @Test
    void aFileIsNamedAsTheGuidesExample() {
        // The guide's example: my-bucket/prefix/AWSLogs/123456789012/elasticloadbalancing/us-east-2/2022/05/01/
        // 123456789012_elasticloadbalancing_us-east-2_app.my-loadbalancer.1234567890abcdef_20220215T2340Z_
        // 172.160.001.192_20sg8hgm.log.gz
        String key = ElbV2AccessLogs.key(LOG, Instant.parse("2026-12-05T23:40:00Z"), "10.0.1.15");

        assertTrue(key.matches("my-prefix/AWSLogs/123456789012/elasticloadbalancing/us-east-1/2026/12/05/"
                + "123456789012_elasticloadbalancing_us-east-1_app\\.my-loadbalancer\\.50dc6c495c0c9188_"
                + "20261205T2340Z_10\\.0\\.1\\.15_[0-9a-z]{8}\\.log\\.gz"), key);
        assertTrue(ElbV2AccessLogs.key(new ElbV2AccessLogs.Log("123456789012", "us-east-1", ARN, "logs", ""),
                Instant.parse("2026-12-05T23:40:00Z"), "10.0.1.15").startsWith("AWSLogs/123456789012/"));
    }

    @Test
    void anEntryFallsInTheFiveMinutesEndingAtItsFilesTime() {
        assertEquals(Instant.parse("2026-12-05T23:40:00Z"), ElbV2AccessLogs.intervalEnd(
                Instant.parse("2026-12-05T23:35:00Z")));
        assertEquals(Instant.parse("2026-12-05T23:40:00Z"), ElbV2AccessLogs.intervalEnd(
                Instant.parse("2026-12-05T23:39:59.999Z")));
        assertEquals(Instant.parse("2026-12-05T23:45:00Z"), ElbV2AccessLogs.intervalEnd(
                Instant.parse("2026-12-05T23:40:00Z")));
    }

    @Test
    void entriesAreDeliveredGzippedOneFilePerIntervalAndNode() throws IOException {
        logs.record(LOG, record(Instant.parse("2026-12-06T10:16:00Z"), "10.0.1.15", "/a"));
        logs.record(LOG, record(Instant.parse("2026-12-06T10:17:00Z"), "10.0.1.15", "/b"));
        logs.record(LOG, record(Instant.parse("2026-12-06T10:17:30Z"), "10.0.2.15", "/c"));
        // Just before midnight: its file ends, and is foldered, on the next day.
        logs.record(LOG, record(Instant.parse("2026-12-05T23:58:00Z"), "10.0.1.15", "/d"));

        logs.deliver();

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> bodies = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service, times(3)).putObject(eq("logs"), keys.capture(), bodies.capture(),
                eq("binary/octet-stream"), eq(Map.of()));
        String folder = "my-prefix/AWSLogs/123456789012/elasticloadbalancing/us-east-1/";
        assertTrue(keys.getAllValues().get(0).startsWith(folder + "2026/12/06/123456789012_elasticloadbalancing_"
                + "us-east-1_app.my-loadbalancer.50dc6c495c0c9188_20261206T1020Z_10.0.1.15_"),
                keys.getAllValues().get(0));
        assertEquals(List.of("/a", "/b"), paths(bodies.getAllValues().get(0)));
        assertTrue(keys.getAllValues().get(1).contains("_20261206T1020Z_10.0.2.15_"), keys.getAllValues().get(1));
        assertEquals(List.of("/c"), paths(bodies.getAllValues().get(1)));
        assertTrue(keys.getAllValues().get(2).startsWith(folder + "2026/12/06/")
                && keys.getAllValues().get(2).contains("_20261206T0000Z_"), keys.getAllValues().get(2));

        logs.deliver();
        verify(s3Service, times(3)).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void entriesBeyondTheCapAreDroppedNotKept() throws IOException {
        for (int i = 0; i < 6; i++) {
            logs.record(LOG, record(NOW, "10.0.1.15", "/" + i));
        }

        logs.deliver();

        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service).putObject(eq("logs"), anyString(), body.capture(), anyString(), any());
        assertEquals(List.of("/0", "/1", "/2", "/3"), paths(body.getValue()));
    }

    @Test
    void aBucketPolicyThatKeepsTheServiceOutGetsNoFiles() {
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.DENY);
        when(authorizer.authorizeAccount(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.DENY);
        logs.record(LOG, record(NOW, "10.0.1.15", "/a"));

        logs.deliver();

        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void enablingWritesTheTestFileUnderThePrefix() {
        logs.requireDeliverable(LOG);

        verify(s3Service).putObject(eq("logs"), eq("my-prefix/AWSLogs/123456789012/ELBAccessLogTestFile"),
                any(byte[].class), eq("text/plain"), eq(Map.of()));
    }

    @Test
    void aBucketTheTestFileCannotReachIsRefused() {
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(), any()))
                .thenThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist", 404));

        AwsException refused = assertThrows(AwsException.class, () -> logs.requireDeliverable(LOG));

        assertEquals("InvalidConfigurationRequest", refused.getErrorCode());
        assertEquals(DENIED, refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void aKmsEncryptedBucketIsRefusedWithoutATestFile() {
        when(s3Service.defaultEncryptionAlgorithm("logs")).thenReturn(Optional.of("aws:kms"));

        AwsException refused = assertThrows(AwsException.class, () -> logs.requireDeliverable(LOG));

        assertEquals(DENIED, refused.getMessage());
        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void theLegacyRegionalAccountIsLetInWhereTheServiceIsNot() {
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.DENY);
        when(authorizer.authorizeAccount(eq("arn:aws:iam::127311923021:root"), eq("s3:PutObject"),
                startsWith("arn:aws:s3:::logs/my-prefix/AWSLogs/"), eq(ARN), eq("123456789012")))
                .thenReturn(Decision.ALLOW);

        logs.requireDeliverable(LOG);

        verify(s3Service).putObject(eq("logs"), anyString(), any(byte[].class), eq("text/plain"), eq(Map.of()));
    }

    @Test
    void aRegionWithoutALegacyAccountNeedsTheService() {
        ElbV2AccessLogs.Log log = new ElbV2AccessLogs.Log("123456789012", "ap-south-2", ARN, "logs", "");
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.DENY);

        assertThrows(AwsException.class, () -> logs.requireDeliverable(log));

        verify(authorizer, never()).authorizeAccount(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theLastEntriesAreDeliveredBeforeStorageIsFlushed() {
        assertEquals("Application Load Balancer access logs", logs.shutdownHookName());
        assertEquals(ShutdownOrder.STREAM_CONSUMERS + 50, logs.shutdownOrder());
        logs.record(LOG, record(NOW, "10.0.1.15", "/a"));

        logs.onShutdown();

        verify(s3Service).putObject(eq("logs"), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void aResetDropsTheWaitingEntries() {
        logs.record(LOG, record(NOW, "10.0.1.15", "/a"));

        logs.beforeReset();
        logs.clear();
        logs.afterReset();
        logs.deliver();

        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    private static ElbV2AccessLogRecord record(Instant time, String nodeAddress, String path) {
        return new ElbV2AccessLogRecord("http", time, "app/my-loadbalancer/50dc6c495c0c9188", "192.0.2.1:2817",
                "10.0.0.1:80", 0.001, 0.002, 0.0, 200, 200, 34, 366, "GET http://example.com:80" + path + " HTTP/1.1",
                "curl/7.46.0", null, null, null, "Root=1-58337262-36d228ad5d99923122bbe354", null, null, "0", time,
                "forward", null, null, "TID_1234abcd5678ef90", nodeAddress);
    }

    // The request paths of a file's entries, in order.
    private static List<String> paths(byte[] gzipped) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(line -> line.substring(line.indexOf(":80/") + 3, line.indexOf(" HTTP/1.1\"")))
                    .toList();
        }
    }
}
