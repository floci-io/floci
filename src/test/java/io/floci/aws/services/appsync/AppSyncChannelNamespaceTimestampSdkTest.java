package io.floci.aws.services.appsync;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.appsync.model.ChannelNamespace;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.appsync.model.CreateChannelNamespaceResponse;
import software.amazon.awssdk.services.appsync.model.UpdateChannelNamespaceResponse;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AppSyncChannelNamespaceTimestampSdkTest {

    @Test
    void theSdkDecodesSerializedNamespaceCreationAndUpdateTimes() throws Exception {
        Instant createdAt = Instant.parse("2026-01-02T03:04:05Z");
        AppSyncServiceFixture.MutableClock clock = new AppSyncServiceFixture.MutableClock(createdAt);
        AppSyncService service = AppSyncServiceFixture.create(clock);
        GraphqlApi api = service.createGraphqlApi(
                Map.of("name", "namespace-clock", "authenticationType", "API_KEY"), "us-east-1");
        ChannelNamespace created = service.createChannelNamespace(api.getApiId(), Map.of("name", "messages"));
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AtomicReference<byte[]> response = new AtomicReference<>(
                mapper.writeValueAsBytes(Map.of("channelNamespace", created)));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = response.get();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (AppSyncClient client = AppSyncClient.builder()
                .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build()) {
            CreateChannelNamespaceResponse decodedCreated =
                    client.createChannelNamespace(request -> request.apiId(api.getApiId()).name("messages"));
            assertEquals(createdAt, decodedCreated.channelNamespace().created());
            assertEquals(createdAt, decodedCreated.channelNamespace().lastModified());

            Instant updatedAt = createdAt.plus(Duration.ofMinutes(5));
            clock.set(updatedAt);
            ChannelNamespace updated = service.updateChannelNamespace(
                    api.getApiId(), "messages", Map.of("codeHandlers", "updated"));
            response.set(mapper.writeValueAsBytes(Map.of("channelNamespace", updated)));
            UpdateChannelNamespaceResponse decodedUpdated =
                    client.updateChannelNamespace(request -> request.apiId(api.getApiId()).name("messages"));
            assertEquals(createdAt, decodedUpdated.channelNamespace().created());
            assertEquals(updatedAt, decodedUpdated.channelNamespace().lastModified());
        } finally {
            server.stop(0);
        }
    }
}
