package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RestAssuredHttpServer;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.restassured.RestAssured;
import io.restassured.builder.ResponseBuilder;
import io.restassured.filter.Filter;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.hamcrest.StringDescription;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.core.common.AwsJson11Controller.CONTENT_TYPE_AWS_JSON_1_1;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@ResourceLock(ParallelLocks.PORTS)
class CodeDeployTestWaitsTest {

    @Test
    void stoppedReturnsTheFirstResponseWithoutPollingAgain() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        List<Filter> previousFilters = List.copyOf(RestAssured.filters());
        try (RestAssuredHttpServer server = serveDeploymentStatuses(requests)) {
            RestAssuredJsonUtils.configureAwsContentTypes();
            CodeDeployTestWaits.awaitTerminal("d-stopped", Duration.ofSeconds(10))
                    .then().body("deploymentInfo.status", equalTo("Stopped"));
            assertEquals(1, requests.get());
        } finally {
            RestAssured.replaceFiltersWith(previousFilters);
        }
    }

    @Test
    void aNonterminalResponseDescribesItsLastStatus() {
        Response inProgress = new ResponseBuilder()
                .setContentType(ContentType.JSON)
                .setBody("""
                        {"deploymentInfo":{"status":"InProgress"}}
                        """)
                .build();
        StringDescription mismatch = new StringDescription();

        assertFalse(CodeDeployTestWaits.TERMINAL_DEPLOYMENT.matches(inProgress));
        CodeDeployTestWaits.TERMINAL_DEPLOYMENT.describeMismatch(inProgress, mismatch);
        assertThat(mismatch.toString(), containsString("InProgress"));
    }

    private static RestAssuredHttpServer serveDeploymentStatuses(AtomicInteger requests) throws IOException {
        return new RestAssuredHttpServer(exchange -> {
            try (exchange) {
                String status = requests.incrementAndGet() == 1 ? "Stopped" : "Succeeded";
                byte[] body = """
                        {"deploymentInfo":{"status":"%s"}}
                        """.formatted(status).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPE_AWS_JSON_1_1);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
    }
}
