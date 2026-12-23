package io.floci.aws.services.firehose;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ExtraCaConfigs;
import io.floci.aws.testing.LocalHttpsServer;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.firehose.model.Record;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class FirehoseHttpDeliveryIntegrationTest {
    private static final String SUFFIX = "/events%2Fbatch?tag=a%2Bb&tag=2";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @Inject
    FirehoseService service;

    @Inject
    Clock clock;

    private final List<Request> requests = new CopyOnWriteArrayList<>();

    private record Request(String method, String target, Headers headers, JsonNode body) {}

    @Test
    void flushPostsOneBatchToTheConfiguredEndpoint(@TempDir Path dir) throws Exception {
        long before = clock.millis();
        String arn = deliver(dir, false, 1);
        assertEquals(1, requests.size());
        Request request = requests.getFirst();
        assertEquals("POST", request.method());
        assertEquals("/hook" + SUFFIX, request.target());
        Headers headers = request.headers();
        assertEquals("application/json", headers.getFirst("Content-Type"));
        assertNull(headers.getFirst("Content-Encoding"));
        assertEquals("1.0", headers.getFirst("X-Amz-Firehose-Protocol-Version"));
        assertEquals(arn, headers.getFirst("X-Amz-Firehose-Source-Arn"));
        assertEquals("receiver-token", headers.getFirst("X-Amz-Firehose-Access-Key"));
        assertEquals(JSON.readTree("{\"commonAttributes\":{\"stage\":\"qa雪\"}}"),
                JSON.readTree(headers.getFirst("X-Amz-Firehose-Common-Attributes")));
        String id = headers.getFirst("X-Amz-Firehose-Request-Id");
        assertEquals(UUID.fromString(id).toString(), id);
        assertEquals(id, request.body().path("requestId").asString());
        assertTrue(request.body().path("timestamp").isIntegralNumber());
        assertTrue(request.body().path("timestamp").asLong() >= before);
        assertTrue(request.body().path("timestamp").asLong() <= clock.millis());
        assertEquals(JSON.readTree("[{\"data\":\"AP8=\"},{\"data\":\"ZW5k\"}]"), request.body().path("records"));
    }

    @Test
    void onlyAnAcknowledgedOrPermanentlyRejectedBatchLeavesTheBuffer(@TempDir Path dir) throws Exception {
        deliver(dir, true, 7);
        assertEquals(7, requests.size());
        for (Request attempt : requests) {
            assertEquals("/hook" + SUFFIX, attempt.target());
            assertEquals("gzip", attempt.headers().getFirst("Content-Encoding"));
            assertEquals(requests.getFirst().body().path("requestId"), attempt.body().path("requestId"));
            assertEquals(requests.getFirst().body().path("records"), attempt.body().path("records"));
        }
    }

    @Test
    @Timeout(60)
    void failedAutomaticFlushCannotRestoreRecordsIntoARecreatedStream(@TempDir Path dir) throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(dir.resolve("ca"));
        HttpsServer receiver = LocalHttpsServer.issuedBy(ca);
        CompletableFuture<Void> received = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        receiver.createContext("/", exchange -> {
            if (received.isDone()) {
                receive(exchange, false);
                return;
            }
            try (exchange) {
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        exchange.getRequestHeaders(), JSON.readTree(exchange.getRequestBody())));
                received.complete(null);
                release.join();
                exchange.sendResponseHeaders(500, -1);
            }
        });
        receiver.start();
        try (FirehoseHttpDelivery delivery = new FirehoseHttpDelivery(
                ExtraCaConfigs.config(false, Optional.of(ca.certificatePath().toString())));
             FirehoseClient client = AwsTestClients.create(FirehoseClient.builder(), "000000000000", Region.US_EAST_1)) {
            QuarkusMock.installMockForType(delivery, FirehoseHttpDelivery.class);
            String name = "recreate-" + UUID.randomUUID();
            String url = LocalHttpsServer.hookUrl(receiver);
            create(client, name, url, false);
            try {
                Record half = Record.builder().data(SdkBytes.fromByteArray(new byte[512 * 1024])).build();
                List<String> warnings = LogCapture.warnings(LogCapture.capture(FirehoseService.class, () ->
                        client.putRecordBatch(r -> r.deliveryStreamName(name).records(half, half))));
                assertTrue(warnings.isEmpty(), "PutRecordBatch must return before the receiver answers");
                received.get();
            } finally {
                client.deleteDeliveryStream(r -> r.deliveryStreamName(name));
            }
            create(client, name, url, false);
            try {
                Record fresh = Record.builder().data(SdkBytes.fromUtf8String("new")).build();
                client.putRecordBatch(r -> r.deliveryStreamName(name).records(fresh, fresh));
                release.complete(null);
                service.flush("000000000000", "us-east-1", name);
                assertEquals(2, requests.size());
                assertEquals(2, requests.getLast().body().path("records").size());
                assertNotEquals(requests.getFirst().body().path("requestId"), requests.getLast().body().path("requestId"));
                assertEquals(JSON.readTree("[{\"data\":\"bmV3\"},{\"data\":\"bmV3\"}]"),
                        requests.getLast().body().path("records"));
            } finally {
                client.deleteDeliveryStream(r -> r.deliveryStreamName(name));
            }
        } finally {
            release.complete(null);
            receiver.stop(0);
        }
    }

    private void receive(HttpExchange exchange, boolean reject) throws IOException {
        try (exchange) {
            InputStream input = exchange.getRequestBody();
            JsonNode body = JSON.readTree(reject ? new GZIPInputStream(input) : input);
            requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders(), body));
            int attempt = reject ? requests.size() : 0;
            int status = switch (attempt) {
                case 1 -> 307;
                case 2 -> 202;
                case 6 -> 503;
                case 7 -> 413;
                default -> 200;
            };
            if (status == 307) {
                exchange.getResponseHeaders().set("Location", "/redirect");
            }
            String id = attempt == 3 ? "wrong-id" : body.path("requestId").asString();
            byte[] reply = JSON.writeValueAsBytes(attempt == 4 ? Map.of("requestId", id)
                    : Map.of("requestId", id, "timestamp", clock.millis()));
            exchange.getResponseHeaders().set("Content-Type", attempt == 5 ? "text/plain" : "application/json");
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
        }
    }

    private String deliver(Path dir, boolean reject, int attempts) throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(dir.resolve("ca"));
        HttpsServer receiver = LocalHttpsServer.issuedBy(ca);
        receiver.createContext("/", exchange -> receive(exchange, reject));
        receiver.start();
        try (FirehoseHttpDelivery delivery = new FirehoseHttpDelivery(
                ExtraCaConfigs.config(false, Optional.of(ca.certificatePath().toString())));
             FirehoseClient client = AwsTestClients.create(FirehoseClient.builder(), "000000000000", Region.US_EAST_1)) {
            String name = "push-" + UUID.randomUUID();
            String url = LocalHttpsServer.hookUrl(receiver) + SUFFIX;
            String arn = create(client, name, url, reject);
            try {
                client.putRecordBatch(r -> r.deliveryStreamName(name).records(
                        Record.builder().data(SdkBytes.fromByteArray(new byte[]{0, -1})).build(),
                        Record.builder().data(SdkBytes.fromUtf8String("end")).build()));
                service.flush("000000000000", "us-east-1", name);
                assertTrue(requests.isEmpty(), "The default client must reject the private CA");
                QuarkusMock.installMockForType(delivery, FirehoseHttpDelivery.class);
                List<String> messages = LogCapture.formattedFromThisThread(FirehoseService.class, () -> {
                    for (int i = 1; i <= attempts; i++) {
                        service.flush("000000000000", "us-east-1", name);
                        assertEquals(i, requests.size(), "Each flush must send exactly one request");
                    }
                    service.flush("000000000000", "us-east-1", name);
                });
                if (reject) {
                    assertTrue(messages.stream().anyMatch(line -> line.contains("HTTP 307")));
                    assertTrue(messages.stream().anyMatch(line -> line.contains("HTTP 202")));
                    assertTrue(messages.stream().anyMatch(line -> line.contains("HTTP 503")));
                    assertTrue(messages.stream().anyMatch(line -> line.contains("HTTP 200 (mismatched request ID)")));
                    assertTrue(messages.stream().anyMatch(line -> line.contains("HTTP 200 (invalid timestamp)")));
                    assertTrue(messages.stream().anyMatch(line -> line.contains("HTTP 200 (invalid response headers)")));
                    assertFalse(messages.stream().anyMatch(line -> line.contains("receiver-token")
                            || line.contains(SUFFIX) || line.contains("wrong-id")));
                }
                return arn;
            } finally {
                client.deleteDeliveryStream(r -> r.deliveryStreamName(name));
            }
        } finally {
            receiver.stop(0);
        }
    }

    private static String create(FirehoseClient client, String name, String url, boolean reject) {
        return client.createDeliveryStream(r -> r.deliveryStreamName(name)
                .httpEndpointDestinationConfiguration(d -> d
                        .bufferingHints(h -> h.sizeInMBs(1).intervalInSeconds(60))
                        .endpointConfiguration(e -> e.url(url).accessKey("receiver-token"))
                        .requestConfiguration(c -> c.contentEncoding(reject ? "GZIP" : "NONE")
                                .commonAttributes(a -> a.attributeName("stage").attributeValue("qa雪")))
                        .s3Configuration(s -> s.bucketARN("arn:aws:s3:::delivery-backup")
                                .roleARN("arn:aws:iam::000000000000:role/delivery")))).deliveryStreamARN();
    }
}
