package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import io.restassured.specification.RequestSpecification;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static io.restassured.config.HttpClientConfig.httpClientConfig;
import static io.restassured.config.RestAssuredConfig.config;
import static io.restassured.http.ContentType.TEXT;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

public final class CloudControlWaits {

    private static final Set<String> TERMINAL_STATUSES = Set.of("SUCCESS", "FAILED", "CANCEL_COMPLETE");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CloudControlWaits() {
    }

    /** Returns the terminal create event after verifying that it belongs to the requested token. */
    public static JsonNode awaitCreateProgress(String token, String contentType, String auth, Duration timeout) {
        int timeoutMillis = Math.toIntExact(timeout.toMillis());
        JsonNode progress = await("Cloud Control create " + token)
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50)).atMost(timeout)
                .until(() -> requestProgress(token, contentType, auth, timeoutMillis),
                        event -> TERMINAL_STATUSES.contains(event.path("OperationStatus").asString("")));
        assertEquals(token, progress.path("RequestToken").asString(), progress::toString);
        return progress;
    }

    private static JsonNode requestProgress(String token, String contentType, String auth, int timeoutMillis) {
        RequestSpecification request = given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(contentType, TEXT))
                        .httpClient(httpClientConfig().setParam("http.connection.timeout", timeoutMillis)
                                .setParam("http.socket.timeout", timeoutMillis)))
                .contentType(contentType).header("X-Amz-Target", "CloudApiService.GetResourceRequestStatus");
        if (auth != null) {
            request.header("Authorization", auth);
        }
        String body = request.body(MAPPER.createObjectNode().put("RequestToken", token).toString())
                .when().post("/").then().statusCode(200).extract().asString();
        return MAPPER.readTree(body).path("ProgressEvent");
    }
}
