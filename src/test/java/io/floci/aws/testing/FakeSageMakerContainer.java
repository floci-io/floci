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
import java.util.function.UnaryOperator;

/**
 * A fake SageMaker {@code /invocations} container on the loopback address for unit tests that call
 * {@link io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker}.
 */
public final class FakeSageMakerContainer implements AutoCloseable {

    private final HttpServer server;
    /** A container answers several invocations at once. */
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<Headers> requestHeaders = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String responseType;
    private volatile String customAttributes;
    private volatile UnaryOperator<String> responder = body -> "1";

    private FakeSageMakerContainer(HttpServer server) {
        this.server = server;
        server.setExecutor(workers);
        server.createContext("/invocations", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(request);
            requestHeaders.add(exchange.getRequestHeaders());
            byte[] body = responder.apply(request).getBytes(StandardCharsets.UTF_8);
            if (responseType != null) {
                exchange.getResponseHeaders().add("Content-Type", responseType);
            }
            if (customAttributes != null) {
                exchange.getResponseHeaders().add("X-Amzn-SageMaker-Custom-Attributes", customAttributes);
            }
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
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

    public void respond(String body) {
        this.responder = ignored -> body;
    }

    public void respond(UnaryOperator<String> responder) {
        this.responder = responder;
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
