package io.floci.aws.services.elbv2;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ElbV2LambdaResponseDataPlaneTest {

    @Test
    void lambdaMultiValueResponsePreservesAllHeaderValues() throws Exception {
        ElbV2DataPlane dataPlane = new ElbV2DataPlane(new ProxyPeerAddresses());
        dataPlane.objectMapper = JsonMapper.builder().build();
        Method writeResponse = ElbV2DataPlane.class.getDeclaredMethod("writeLambdaResponse",
                HttpServerRequest.class, InvokeResult.class, ElbV2AccessLogEntry.class);
        writeResponse.setAccessible(true);
        byte[] payload = """
                {"statusCode":200,"headers":{"X-Repeat":"single"},
                 "multiValueHeaders":{"Set-Cookie":["a=1","b=2"],"X-Repeat":["first","second"]}}
                """.getBytes(StandardCharsets.UTF_8);
        InvokeResult result = new InvokeResult(200, null, payload, null, null);
        Vertx vertx = Vertx.vertx();
        try {
            HttpServer server = vertx.createHttpServer().requestHandler(request -> {
                try {
                    ElbV2AccessLogEntry accessLog = new ElbV2AccessLogEntry(request, null, "test", "127.0.0.1",
                            0, null, null, null);
                    writeResponse.invoke(dataPlane, request, result, accessLog);
                } catch (ReflectiveOperationException e) {
                    request.response().setStatusCode(500).end(e.toString());
                }
            }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.actualPort())).build();
            HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertThat(response.headers().allValues("Set-Cookie"), containsInAnyOrder("a=1", "b=2"));
            assertThat(response.headers().allValues("X-Repeat"), containsInAnyOrder("first", "second"));
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }
}
