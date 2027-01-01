package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.s3.S3AccessLogTarget.KeyFormat;
import io.floci.core.lifecycle.ShutdownOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S3AccessLogsTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:20:30Z");
    private static final String UNIQUE = "-[0-9A-F]{16}";

    private final S3Service s3Service = mock(S3Service.class);
    private final S3AccessLogs logs = new S3AccessLogs(s3Service, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
            Clock.fixed(NOW, ZoneOffset.UTC), 2, 3);

    @BeforeEach
    void targetIsTheOwnersBucket() {
        when(s3Service.ownsBucket("logs")).thenReturn(true);
    }

    @Test
    void aBucketsRecordsAreDeliveredAsOneObjectUnderTheSimplePrefix() {
        S3AccessLogs.Log log = log(KeyFormat.SIMPLE);
        logs.record(log, record("REST.PUT.OBJECT", NOW.minusSeconds(30)));
        logs.record(log, record("REST.GET.OBJECT", NOW.minusSeconds(10)));

        logs.deliver();

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service).putObject(eq("logs"), key.capture(), body.capture(), eq("text/plain"), eq(Map.of()));
        assertTrue(key.getValue().matches("s3-access/2026-12-06-10-20-30" + UNIQUE), key.getValue());
        List<String> lines = new String(body.getValue(), StandardCharsets.UTF_8).lines().toList();
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains(" REST.PUT.OBJECT "), lines.get(0));
        assertTrue(lines.get(1).contains(" REST.GET.OBJECT "), lines.get(1));

        logs.deliver();
        verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void aPartitionedPrefixNamesTheSourceAccountRegionBucketAndDate() {
        assertTrue(ServerAccessLogObjects.key(log(KeyFormat.DELIVERY_TIME), NOW).matches(
                "s3-access/123456789012/eu-west-1/source/2026/12/06/2026-12-06-10-20-30" + UNIQUE));
    }

    @Test
    void eventTimePartitionsDeliverOneObjectPerDayKeyedAtItsMidnight() {
        S3AccessLogs.Log log = log(KeyFormat.EVENT_TIME);
        S3AccessLogRecord beforeMidnight = record("REST.PUT.OBJECT", Instant.parse("2026-12-05T23:59:59Z"));
        S3AccessLogRecord afterMidnight = record("REST.GET.OBJECT", Instant.parse("2026-12-06T00:00:01Z"));
        logs.record(log, beforeMidnight);
        logs.record(log, afterMidnight);

        logs.deliver();

        verifyPartition("s3-access/123456789012/eu-west-1/source/2026/12/05/2026-12-05-00-00-00", beforeMidnight);
        verifyPartition("s3-access/123456789012/eu-west-1/source/2026/12/06/2026-12-06-00-00-00", afterMidnight);
        verify(s3Service, times(2)).putObject(eq("logs"), anyString(), any(byte[].class),
                eq("text/plain"), eq(Map.of()));
    }

    @Test
    void recordsWhoseTargetTakesNothingAreDroppedNotKept() {
        S3AccessLogs.Log log = log(KeyFormat.SIMPLE);
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(), any()))
                .thenThrow(new IllegalStateException("NoSuchBucket"));
        logs.record(log, record("REST.PUT.OBJECT", NOW));

        logs.deliver();
        logs.deliver();

        verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void aTargetTheSourceOwnerDoesNotOwnTakesNoRecords() {
        when(s3Service.ownsBucket("logs")).thenReturn(false);
        logs.record(log(KeyFormat.SIMPLE), record("REST.PUT.OBJECT", NOW));

        logs.deliver();

        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void aBucketsRecordsAreSplitIntoObjectsOfAtMostTheLimitAndThoseBeyondTheBacklogAreDropped() {
        S3AccessLogs.Log log = log(KeyFormat.SIMPLE);
        for (int i = 0; i < 5; i++) {
            logs.record(log, record("REST.PUT.OBJECT" + i, NOW));
        }

        logs.deliver();

        ArgumentCaptor<byte[]> bodies = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service, times(2)).putObject(eq("logs"), anyString(), bodies.capture(), eq("text/plain"),
                eq(Map.of()));
        assertEquals(List.of(2L, 1L), bodies.getAllValues().stream()
                .map(body -> new String(body, StandardCharsets.UTF_8).lines().count()).toList());
    }

    @Test
    void aResetDropsTheRecordsMadeBeforeIt() {
        logs.record(log(KeyFormat.SIMPLE), record("REST.PUT.OBJECT", NOW));

        logs.beforeReset();
        logs.clear();
        logs.afterReset();
        logs.deliver();

        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void aDeliveryDuringAResetWaitsForIt() {
        logs.record(log(KeyFormat.SIMPLE), record("REST.PUT.OBJECT", NOW));

        logs.beforeReset();
        logs.deliver();
        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
        logs.afterReset();
        logs.deliver();

        verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    @Test
    void shutdownDeliversWhatIsLeftBeforeStorageIsFlushed() {
        logs.record(log(KeyFormat.SIMPLE), record("REST.PUT.OBJECT", NOW));

        logs.onShutdown();

        verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
        assertTrue(logs.shutdownOrder() < ShutdownOrder.STORAGE_FLUSH);
    }

    @Test
    void nothingRecordedDeliversNothing() {
        logs.deliver();

        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), any());
    }

    private void verifyPartition(String keyPrefix, S3AccessLogRecord expected) {
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service).putObject(eq("logs"), matches("^" + keyPrefix + UNIQUE + "$"), body.capture(),
                eq("text/plain"), eq(Map.of()));
        assertEquals(List.of(expected.line()), new String(body.getValue(), StandardCharsets.UTF_8).lines().toList());
    }

    private static S3AccessLogs.Log log(KeyFormat format) {
        return new S3AccessLogs.Log("123456789012", "eu-west-1", "source",
                new S3AccessLogTarget("logs", "s3-access/", format));
    }

    private static S3AccessLogRecord record(String operation, Instant time) {
        return new S3AccessLogRecord("123456789012", "source", time, "127.0.0.1", null, "REQ", operation, "k",
                "GET /source/k HTTP/1.1", 200, null, null, null, 1L, null, null, null, null, null, null, null, null);
    }
}
