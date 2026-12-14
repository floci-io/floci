package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RestAssuredHttpServer;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.core.common.AwsJson11Controller.CONTENT_TYPE_AWS_JSON_1_1;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ResourceLock(ParallelLocks.PORTS)
class CodeDeployTestWaitsTest {

    private final AtomicInteger requests = new AtomicInteger();
    private RestAssuredHttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void stoppedReturnsTheFirstResponseWithoutPollingAgain() throws IOException {
        serveStatuses("Stopped", "Succeeded");

        CodeDeployTestWaits.awaitTerminal("d-stopped", Duration.ofSeconds(10))
                .then().body("deploymentInfo.status", equalTo("Stopped"));
        assertEquals(1, requests.get());
    }

    @Test
    void timeoutNamesTheDeploymentAndItsLastStatus() throws IOException {
        serveStatuses("Succeeded", "InProgress");
        CodeDeployTestWaits.awaitTerminal("d-complete", Duration.ofSeconds(10))
                .then().body("deploymentInfo.status", equalTo("Succeeded"));

        ConditionTimeoutException failure = assertThrows(ConditionTimeoutException.class,
                () -> CodeDeployTestWaits.awaitTerminal("d-stalled", Duration.ofSeconds(1)));
        assertThat(failure.getMessage(), containsString("d-stalled"));
        assertThat(failure.getMessage(), containsString("InProgress"));
    }

    private void serveStatuses(String first, String subsequent) throws IOException {
        server = new RestAssuredHttpServer(exchange -> {
            try (exchange) {
                String status = requests.incrementAndGet() == 1 ? first : subsequent;
                byte[] body = """
                        {"deploymentInfo":{"status":"%s"}}
                        """.formatted(status).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        RestAssured.config = RestAssured.config().encoderConfig(RestAssured.config().getEncoderConfig()
                .encodeContentTypeAs(CONTENT_TYPE_AWS_JSON_1_1, ContentType.JSON));
    }
}
