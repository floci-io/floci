package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.amplify.AmplifyTestServices;
import io.floci.aws.services.amplifygen3.Gen3AccessLogs.Visited;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3AccessLogsTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "/aws/amplifygen3/shop/production/access-logs";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Visited VISIT = new Visited(Instant.parse("2026-12-28T10:00:00Z"), "id", "127.0.0.1", "curl",
            "GET", "/a", null, "shop.amplify.app", "HTTP/1.1", null, 0, 200, 12, "text/html", 3);

    private final CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
    private final AmplifyGen3Service gen3 = AmplifyGen3TestService.create("000000000000", REGION, logs,
            new MutableClock());
    private final AtomicInteger drawn = new AtomicInteger();
    private final S3Service s3 = mock(S3Service.class);
    private final ServiceCallAuthorizer authorizer = AmplifyTestServices.allowing();
    private final Gen3AccessLogs accessLogs = new Gen3AccessLogs(gen3, logs, s3, authorizer, drawn::get,
            new MutableClock(), false);

    @BeforeEach
    void createTheApp() {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":"
                + "{\"ExecutionRoleArn\":\"arn:aws:iam::000000000000:role/site\"}}";
        gen3.createApp(MAPPER.readTree("{\"AppName\":\"shop\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}"), REGION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aVisitInTheSampleIsALineOfTheLog() {
        doThrow(new AwsException("ResourceAlreadyExistsException", "There is one.", 400)).when(logs)
                .createLogStream(anyString(), anyString(), anyString());
        drawn.set(4);

        accessLogs.add("shop", "production", REGION, VISIT);

        ArgumentCaptor<List<Map<String, Object>>> events = ArgumentCaptor.forClass(List.class);
        verify(logs).putLogEvents(eq(GROUP), eq("2026-12-28"), events.capture(), eq(REGION));
        assertEquals(VISIT.at().toEpochMilli(), events.getValue().getFirst().get("timestamp"));
        JsonNode line = MAPPER.readTree((String) events.getValue().getFirst().get("message"));
        assertEquals("arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/production/CWL",
                line.get("resource_arn").stringValue());
        assertEquals(VISIT.at().toEpochMilli(), line.get("event_timestamp").longValue());
        assertEquals("web", line.get("surface").stringValue());
        assertEquals("/a", line.get("path").stringValue());
        assertEquals(200, line.get("status_code").intValue());
        assertFalse(line.has("referer"));
    }

    @Test
    void theOthersAreNot() {
        drawn.set(5);
        accessLogs.add("shop", "production", REGION, VISIT);
        drawn.set(0);
        accessLogs.add("shop", "preview", REGION, VISIT);

        verify(logs, never()).putLogEvents(any(), any(), any(), any());
    }

    @Test
    void theBucketGetsItsOwnSampleInAFileForEachHour() throws IOException {
        deliverToBucket("site-logs", 50);
        drawn.set(50);
        accessLogs.add("shop", "preview", REGION, VISIT);
        drawn.set(49);
        accessLogs.add("shop", "preview", REGION, VISIT);
        accessLogs.add("shop", "preview", REGION, VISIT);
        accessLogs.add("shop", "preview", REGION, new Visited(VISIT.at().plusSeconds(3600), "late", null, null, "GET",
                "/b", null, "shop.amplify.app", "HTTP/1.1", null, 0, 200, 12, null, 3));

        accessLogs.deliver();
        accessLogs.deliver();

        ArgumentCaptor<String> keys = ArgumentCaptor.captor();
        ArgumentCaptor<byte[]> files = ArgumentCaptor.captor();
        verify(s3, times(2)).putObject(eq("site-logs"), keys.capture(), files.capture(), eq("application/x-gzip"),
                eq(Map.of()));
        int early = keys.getAllValues().getFirst().contains("/10/") ? 0 : 1;
        String key = keys.getAllValues().get(early);
        assertTrue(key.matches("AWSLogs/000000000000/amplifygen3/us-east-1/2026/12/28/10/shop_preview_20260101T000000Z_"
                + "[0-9a-f]{8}\\.log\\.gz"), key);
        assertTrue(keys.getAllValues().get(1 - early).contains("/2026/12/28/11/"));
        List<String> lines = lines(files.getAllValues().get(early));
        assertEquals(2, lines.size());
        JsonNode line = MAPPER.readTree(lines.getFirst());
        assertEquals("arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview/S3",
                line.get("resource_arn").stringValue());
        assertEquals("/a", line.get("path").stringValue());
        verify(logs, never()).putLogEvents(any(), any(), any(), any());
    }

    @Test
    void whatWaitsForAClosedAccountIsDropped() {
        deliverToBucket("site-logs", 100);
        accessLogs.add("shop", "preview", REGION, VISIT);
        accessLogs.purgeAccount("111111111111");
        accessLogs.deliver();
        verify(s3).putObject(any(), any(), any(), any(), any());

        accessLogs.add("shop", "preview", REGION, VISIT);
        accessLogs.purgeAccount("000000000000");
        accessLogs.deliver();
        verify(s3).putObject(any(), any(), any(), any(), any());
    }

    @Test
    void aBucketWhosePolicyDoesNotLetCloudWatchLogsWriteGetsNone() {
        deliverToBucket("site-logs", 100);
        when(s3.bucketPartition("site-logs")).thenReturn("aws");
        when(authorizer.authorize(eq("delivery.logs"), eq("s3:PutObject"),
                startsWith("arn:aws:s3:::site-logs/AWSLogs/000000000000/amplifygen3/us-east-1/2026/12/28/10/"),
                startsWith("arn:aws:logs:us-east-1:000000000000:delivery-source:"), eq("000000000000"),
                eq(Map.of("s3:x-amz-acl", List.of("bucket-owner-full-control"))))).thenReturn(Decision.DENY);
        accessLogs.add("shop", "preview", REGION, VISIT);

        accessLogs.deliver();

        verify(s3, never()).putObject(any(), any(), any(), any(), any());
    }

    @Test
    void onlyTheArnOfABucketIsStored() {
        for (String arn : List.of("site-logs", "arn:aws:s3:::", "arn:aws:sqs:us-east-1:000000000000:site-logs")) {
            assertEquals("ValidationException", assertThrows(AwsException.class, () -> gen3.updateEnvironment("shop",
                    "preview", MAPPER.readTree("{\"Web\":{\"AccessLogConfig\":{\"S3Config\":{\"BucketArn\":\"" + arn
                            + "\"}}}}"), REGION)).getErrorCode(), arn);
        }
    }

    @Test
    void whatABucketDoesNotTakeIsDropped() {
        deliverToBucket("gone", 100);
        when(s3.putObject(any(), any(), any(), any(), any())).thenThrow(new AwsException("NoSuchBucket", "None.", 404));
        accessLogs.add("shop", "preview", REGION, VISIT);

        accessLogs.deliver();
        accessLogs.deliver();

        verify(s3).putObject(any(), any(), any(), any(), any());
    }

    private void deliverToBucket(String bucket, int samplingRate) {
        gen3.updateEnvironment("shop", "preview", MAPPER.readTree("""
                {"Web":{"AccessLogConfig":{"S3Config":{"Status":"ENABLED","SamplingRate":%d,
                 "BucketArn":"arn:aws:s3:::%s"}}}}""".formatted(samplingRate, bucket)), REGION);
    }

    private static List<String> lines(byte[] gzip) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
    }

    @Test
    void aLogThatIsGoneDoesNotStopTheVisit() {
        doThrow(new AwsException("ResourceNotFoundException", "The log group does not exist.", 400)).when(logs)
                .createLogStream(anyString(), anyString(), anyString());

        accessLogs.add("shop", "production", REGION, VISIT);

        verify(logs, never()).putLogEvents(any(), any(), any(), any());
    }
}
