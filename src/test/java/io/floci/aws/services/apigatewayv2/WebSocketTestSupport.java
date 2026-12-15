package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.restassured.http.ContentType;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;

/**
 * Shared test utilities for WebSocket integration tests.
 * Eliminates duplication of MessageCapture, MultiMessageCapture, createLambdaZip,
 * and WebSocket connection helpers across multiple test classes.
 */
public final class WebSocketTestSupport {

    private WebSocketTestSupport() {}

    // ──────────────────────────── Lambda ZIP creation ────────────────────────────

    /**
     * Creates a Base64-encoded ZIP file containing a single index.js with the given handler code.
     * Used to create Lambda function deployment packages in tests.
     */
    public static String createLambdaZip(String handlerCode) {
        return LambdaCodeFixtures.nodeJsZipBase64(handlerCode);
    }

    // ──────────────────────────── Lambda cleanup ────────────────────────────

    /**
     * Deletes the given Lambda functions concurrently. Deleting a function that has a warm
     * container stops that container, which takes about a second, so deleting several one after
     * another dominates a test class's cleanup.
     */
    public static void deleteFunctions(String... functionNames) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(functionNames.length);
        try {
            List<Future<?>> deletions = new ArrayList<>();
            for (String functionName : functionNames) {
                deletions.add(executor.submit(() -> given().when().delete("/2015-03-31/functions/" + functionName)));
            }
            for (Future<?> deletion : deletions) {
                deletion.get();
            }
        } finally {
            executor.shutdown();
        }
    }

    // ──────────────────────────── WebSocket URL construction ────────────────────────────

    /**
     * Builds a WebSocket URL for connecting to a Floci WebSocket API.
     *
     * @param baseUri the base HTTP URI of the test server (e.g. http://localhost:8081/)
     * @param apiId   the API Gateway API ID
     * @param stageName the stage name
     * @return the WebSocket URL (e.g. ws://localhost:8081/ws/{apiId}/{stageName})
     */
    public static String buildWsUrl(URI baseUri, String apiId, String stageName) {
        String wsUrl = baseUri.toString().replaceFirst("^http", "ws") + "ws/" + apiId + "/" + stageName;
        return wsUrl.replace("//ws/", "/ws/");
    }

    // ──────────────────────────── WebSocket connection helpers ────────────────────────────

    /**
     * Connect a WebSocket with a MessageCapture listener.
     */
    public static WebSocket connectWebSocket(URI baseUri, String apiId, String stageName,
                                             MessageCapture capture) throws Exception {
        String wsUrl = buildWsUrl(baseUri, apiId, stageName);
        HttpClient client = HttpClient.newHttpClient();
        return client.newWebSocketBuilder()
                .buildAsync(URI.create(wsUrl), capture)
                .get(60, TimeUnit.SECONDS);
    }

    /**
     * Connect a WebSocket with a MultiMessageCapture listener.
     */
    public static WebSocket connectWebSocket(URI baseUri, String apiId, String stageName,
                                             MultiMessageCapture capture) throws Exception {
        String wsUrl = buildWsUrl(baseUri, apiId, stageName);
        HttpClient client = HttpClient.newHttpClient();
        return client.newWebSocketBuilder()
                .buildAsync(URI.create(wsUrl), capture)
                .get(60, TimeUnit.SECONDS);
    }

    /**
     * Connect a WebSocket with a custom header (e.g. for authorizer identity source testing).
     */
    public static WebSocket connectWebSocketWithHeader(URI baseUri, String apiId, String stageName,
                                                       String headerName, String headerValue,
                                                       WebSocket.Listener listener) throws Exception {
        String wsUrl = buildWsUrl(baseUri, apiId, stageName);
        HttpClient client = HttpClient.newHttpClient();
        return client.newWebSocketBuilder()
                .header(headerName, headerValue)
                .buildAsync(URI.create(wsUrl), listener)
                .get(60, TimeUnit.SECONDS);
    }

    /**
     * Connect a WebSocket with a query string appended to the URL.
     */
    public static WebSocket connectWebSocketWithQuery(URI baseUri, String apiId, String stageName,
                                                      String queryString, WebSocket.Listener listener) throws Exception {
        String wsUrl = buildWsUrl(baseUri, apiId, stageName) + "?" + queryString;
        HttpClient client = HttpClient.newHttpClient();
        return client.newWebSocketBuilder()
                .buildAsync(URI.create(wsUrl), listener)
                .get(60, TimeUnit.SECONDS);
    }

    // ──────────────────────────── Signed management API calls ────────────────────────────

    /** A SigV4-styled request for {@code service} as {@code account} in {@code region}. */
    public static RequestSpecification signed(String account, String region, String service) {
        return given().header("Authorization", EnforcementFixtures.auth(account, region, service));
    }

    /** POSTs {@code body} to {@code path} as {@code account} and returns the created resource's {@code idMember}. */
    public static String create(String account, String region, String path, Map<String, Object> body,
                                String idMember) {
        return signed(account, region, "apigateway").contentType(ContentType.JSON).body(body)
                .when().post(path)
                .then().statusCode(201)
                .extract().path(idMember);
    }

    /**
     * Creates, as {@code account}, an {@code AWS} integration on {@code apiId} that calls {@code uri}, as
     * {@code credentialsArn} when it is not null, with {@code requestParameters} and the {@code $default} request and
     * response templates given when they are not null, and a route for {@code routeKey} to it, which answers with
     * the response template when there is one.
     */
    public static void createAwsRoute(String account, String region, String apiId, String routeKey, String uri,
                                      String credentialsArn, Map<String, String> requestParameters,
                                      String requestTemplate, String responseTemplate) {
        Map<String, Object> integration = new HashMap<>(Map.of("integrationType", "AWS", "integrationMethod", "POST",
                "integrationUri", uri, "templateSelectionExpression", "$default",
                "requestParameters", requestParameters));
        if (credentialsArn != null) {
            integration.put("credentialsArn", credentialsArn);
        }
        if (requestTemplate != null) {
            integration.put("requestTemplates", Map.of("$default", requestTemplate));
        }
        if (responseTemplate != null) {
            integration.put("responseTemplates", Map.of("$default", responseTemplate));
        }
        String integrationId = create(account, region, "/v2/apis/" + apiId + "/integrations", integration,
                "integrationId");
        Map<String, Object> route = new HashMap<>(Map.of("routeKey", routeKey,
                "target", "integrations/" + integrationId));
        if (responseTemplate != null) {
            route.put("routeResponseSelectionExpression", "$default");
        }
        create(account, region, "/v2/apis/" + apiId + "/routes", route, "routeId");
    }

    /**
     * Receives one message from the queue at {@code queueUrl} as {@code account} in {@code region}, waiting up to a
     * second, with its attributes, and deletes it. The reply has no {@code Body} when the queue had no message.
     */
    public static XmlPath receiveSqsMessage(String account, String region, String queueUrl) {
        XmlPath received = sqs(account, region, Map.of("Action", "ReceiveMessage", "MessageAttributeName.1", "All",
                "WaitTimeSeconds", "1", "QueueUrl", queueUrl));
        String receipt = received.getString("**.find { it.name() == 'ReceiptHandle' }");
        if (receipt != null && !receipt.isEmpty()) {
            sqs(account, region, Map.of("Action", "DeleteMessage", "QueueUrl", queueUrl, "ReceiptHandle", receipt));
        }
        return received;
    }

    /** The next message to reach the queue at {@code queueUrl} within ten seconds, received and deleted. */
    public static XmlPath awaitSqsMessage(String account, String region, String queueUrl) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            XmlPath received = receiveSqsMessage(account, region, queueUrl);
            if (received.getString("**.find { it.name() == 'Body' }") != null) {
                return received;
            }
        }
        throw new AssertionError("no message reached " + queueUrl);
    }

    private static XmlPath sqs(String account, String region, Map<String, String> params) {
        return signed(account, region, "sqs").contentType("application/x-www-form-urlencoded")
                .formParams(params)
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath();
    }

    /**
     * Creates, as {@code account} on the emulator at {@code port}, a role {@code service} may assume, with
     * {@code policy} inline, deleted after the test by {@code cleanup}.
     */
    public static String createRole(PartitionCleanup cleanup, int port, String account, String service,
                                    String policy) {
        return EnforcementFixtures.createRole(cleanup, port, account, "/",
                "integration-" + UUID.randomUUID().toString().substring(0, 8), """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                          "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(service), policy);
    }

    /** A role policy document with a single statement allowing {@code action} on {@code resource}. */
    public static String rolePolicy(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":["
                + EnforcementFixtures.statement("Allow", action, resource) + "]}";
    }

    /** The execute-api ARN a Lambda permission's {@code SourceArn} is matched against. */
    public static String executeApiArn(String region, String account, String apiId, String path) {
        return "arn:aws:execute-api:" + region + ":" + account + ":" + apiId + "/" + path;
    }

    /** Opens a connection and sends {@code text} as one final frame, which routes it to a message integration. */
    public static WebSocket connectAndSend(URI baseUri, String apiId, String stageName,
                                           MultiMessageCapture capture, String text) throws Exception {
        WebSocket socket = connectWebSocket(baseUri, apiId, stageName, capture);
        socket.sendText(text, true).join();
        return socket;
    }

    // ──────────────────────────── Message Capture Listeners ────────────────────────────

    /**
     * WebSocket listener that captures the first text message received.
     * Use when you only need one response from the server.
     */
    public static class MessageCapture implements WebSocket.Listener {
        private final CompletableFuture<String> future = new CompletableFuture<>();
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(10);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                future.complete(buffer.toString());
                buffer.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            future.completeExceptionally(error);
        }

        public String getResponse(long timeout, TimeUnit unit) throws Exception {
            return future.get(timeout, unit);
        }
    }

    /**
     * WebSocket listener that captures multiple text messages in a queue.
     * Use when you need to receive multiple responses or push messages.
     * Also supports close detection via setCloseFuture().
     */
    public static class MultiMessageCapture implements WebSocket.Listener {
        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder buffer = new StringBuilder();
        private volatile CompletableFuture<Integer> closeFuture;

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(10);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                messages.offer(buffer.toString());
                buffer.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (closeFuture != null) {
                closeFuture.complete(statusCode);
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (closeFuture != null) {
                closeFuture.completeExceptionally(error);
            }
        }

        /**
         * Set a future that will be completed when the WebSocket is closed.
         * Useful for testing server-initiated disconnections.
         */
        public void setCloseFuture(CompletableFuture<Integer> future) {
            this.closeFuture = future;
        }

        /**
         * Offer a message externally (e.g. from a custom close listener adapter).
         */
        public void complete(String message) {
            messages.offer(message);
        }

        public String getNextMessage(long timeout, TimeUnit unit) throws Exception {
            return messages.poll(timeout, unit);
        }
    }
}
