package io.floci.aws.services.lambda.runtime;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The calls an extension makes to the Extensions API of a {@link RuntimeApiServer}. */
record ExtensionApiClient(HttpClient client, RuntimeApiServer server) {

    /** Registers an extension and returns the identifier it was given. */
    String register(String name, String... events) throws Exception {
        HttpResponse<String> response = client.send(request("register")
                        .header("Lambda-Extension-Name", name)
                        .POST(HttpRequest.BodyPublishers.ofString(
                                new JsonObject().put("events", new JsonArray(List.of(events))).encode()))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.headers().firstValue("Lambda-Extension-Identifier").orElseThrow();
    }

    /** Asks for the extension's next event without waiting for the server to see it. */
    CompletableFuture<HttpResponse<String>> next(String extensionId) {
        return client.sendAsync(request("event/next")
                        .header("Lambda-Extension-Identifier", extensionId).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Issues one /extension/event/next for the given extension, which is what marks it init-ready.
     *
     * <p>Waits until this poll has parked or returned an already-queued event, rather than awaiting
     * a response that might require a later INVOKE or SHUTDOWN. The previous poll must have
     * completed so its parked context cannot satisfy this poll's readiness check.
     */
    CompletableFuture<HttpResponse<String>> pollNext(String extensionId) {
        assertFalse(server.isExtensionParked(extensionId),
                "the previous extension poll must complete before polling again");
        CompletableFuture<HttpResponse<String>> pending = next(extensionId);
        await().alias("extension poll reached the server").atMost(Duration.ofSeconds(5))
                .until(() -> server.isExtensionParked(extensionId) || pending.isDone());
        return pending;
    }

    private HttpRequest.Builder request(String operation) {
        return HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.getPort() + "/2020-01-01/extension/" + operation));
    }
}
