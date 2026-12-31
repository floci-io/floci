package io.floci.aws.services.lambda.runtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.awaitility.Awaitility.await;

/** The HTTP listener an extension opens for the Telemetry API, on the loopback address. */
final class FakeTelemetryListener implements AutoCloseable {

    /** One POST as it arrived, whatever the listener answered it. */
    record Batch(String method, String path, String contentType, List<JsonObject> events) {
    }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Batch> batches = new CopyOnWriteArrayList<>();
    private volatile int refusals;
    private volatile int refusalStatus = 500;
    private volatile CountDownLatch answers = new CountDownLatch(0);

    FakeTelemetryListener() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", this::answer);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    void refuseNext(int count) {
        refusals = count;
    }

    void refuseNext(int count, int status) {
        refusalStatus = status;
        refusals = count;
    }

    /** Takes every batch but answers none until {@link #releaseAnswers()}. */
    void holdAnswers() {
        answers = new CountDownLatch(1);
    }

    void releaseAnswers() {
        answers.countDown();
    }

    List<Batch> batches() {
        return List.copyOf(batches);
    }

    List<JsonObject> events() {
        return batches.stream().flatMap(batch -> batch.events().stream()).toList();
    }

    List<String> types() {
        return events().stream().map(event -> event.getString("type")).toList();
    }

    /** Waits for the first event of the type and returns its record. */
    JsonObject awaitRecord(String type) {
        await().alias(type).until(() -> types().contains(type));
        return events().stream().filter(event -> type.equals(event.getString("type")))
                .findFirst().orElseThrow().getJsonObject("record");
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonArray body = new JsonArray(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            batches.add(new Batch(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    body.stream().map(JsonObject.class::cast).toList()));
            answers.await();
            boolean refuse = refusals > 0;
            if (refuse) {
                refusals--;
            }
            exchange.sendResponseHeaders(refuse ? refusalStatus : 200, -1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
