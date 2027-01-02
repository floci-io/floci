package io.floci.aws.testing;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.IntSupplier;
import java.util.function.UnaryOperator;

/**
 * A fake SageMaker serving container on the loopback address for endpoint and batch transform tests.
 */
public final class FakeSageMakerContainer implements AutoCloseable {

    public record Reply(int status, String body, String contentType) {
        public Reply(int status, String body) {
            this(status, body, null);
        }
    }

    private final HttpServer server;
    /** A container answers several invocations at once. */
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<Headers> requestHeaders = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String responseType;
    private volatile String customAttributes;
    private volatile BiFunction<String, Headers, Reply> handler = (body, headers) ->
            new Reply(status, "1", responseType);
    private volatile IntSupplier pingStatus = () -> 200;
    private volatile Reply executionParameters = new Reply(404, "", null);

    private FakeSageMakerContainer(HttpServer server) {
        this.server = server;
        server.setExecutor(workers);
        server.createContext("/ping", exchange -> {
            int code = pingStatus.getAsInt();
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
        });
        server.createContext("/execution-parameters", exchange -> {
            Reply reply = executionParameters;
            byte[] body = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
            if (reply.contentType() != null) {
                exchange.getResponseHeaders().add("Content-Type", reply.contentType());
            }
            exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.createContext("/invocations", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Headers headers = exchange.getRequestHeaders();
            requests.add(request);
            requestHeaders.add(headers);
            Reply reply = handler.apply(request, headers);
            byte[] body = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
            String type = reply.contentType() != null ? reply.contentType() : responseType;
            if (type != null) {
                exchange.getResponseHeaders().add("Content-Type", type);
            }
            if (customAttributes != null) {
                exchange.getResponseHeaders().add("X-Amzn-SageMaker-Custom-Attributes", customAttributes);
            }
            exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
    }

    public static FakeSageMakerContainer start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        FakeSageMakerContainer container = new FakeSageMakerContainer(server);
        server.start();
        return container;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public EndpointResource endpoint(String name) {
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = name;
        endpoint.endpointStatus = "InService";
        endpoint.invokeHost = "127.0.0.1";
        endpoint.invokePort = port();
        return endpoint;
    }

    public List<String> requests() {
        return requests;
    }

    public List<Headers> requestHeaders() {
        return requestHeaders;
    }

    public String lastRequest() {
        return requests.isEmpty() ? null : requests.getLast();
    }

    public Headers lastHeaders() {
        return requestHeaders.isEmpty() ? null : requestHeaders.getLast();
    }

    public String firstHeader(String name) {
        return requestHeaders.getFirst().getFirst(name);
    }

    public void status(int status) {
        this.status = status;
    }

    public void responseType(String responseType) {
        this.responseType = responseType;
    }

    public void customAttributes(String customAttributes) {
        this.customAttributes = customAttributes;
    }

    public void pingStatus(int status) {
        this.pingStatus = () -> status;
    }

    public void pingStatus(IntSupplier supplier) {
        this.pingStatus = supplier;
    }

    public void executionParameters(String json) {
        this.executionParameters = new Reply(200, json, "application/json");
    }

    public void executionParameters(int status, String body) {
        this.executionParameters = new Reply(status, body, "application/json");
    }

    public void respond(String body) {
        this.handler = (ignored, headers) -> new Reply(status, body, responseType);
    }

    public void respond(UnaryOperator<String> responder) {
        this.handler = (body, headers) -> new Reply(status, responder.apply(body), responseType);
    }

    public void respondWithReply(BiFunction<String, Headers, Reply> responder) {
        this.handler = responder;
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
