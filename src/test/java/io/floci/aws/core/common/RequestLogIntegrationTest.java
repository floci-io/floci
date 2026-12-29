package io.floci.aws.core.common;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.QueryRequests.unknownNames;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** The request log holds the body of a request that a filter refuses before any operation has read it. */
@QuarkusTest
@TestProfile(RequestLogIntegrationTest.LoggedEnforcementProfile.class)
class RequestLogIntegrationTest {

    @ConfigProperty(name = "floci.request-log.file")
    Path log;

    @Test
    void aRequestWithTooManyQueryParametersIsLoggedWithItsBody() {
        String body = "Action=ListQueues&Version=2012-11-05";

        given().header("Authorization", auth("test", "sqs")).contentType(ContentType.URLENC).body(body)
                .urlEncodingEnabled(false).post("/?" + unknownNames(1025)).then().statusCode(414);

        List<JsonPath> refused = await("the refused request in " + log).atMost(Duration.ofSeconds(10))
                .until(() -> entriesWithStatus(414), hasSize(1));
        assertThat(refused.getFirst().getString("request.postData.text"), equalTo(body));
    }

    private List<JsonPath> entriesWithStatus(int status) throws IOException {
        if (!Files.exists(log)) {
            return List.of();
        }
        return Files.readAllLines(log).stream().map(JsonPath::from)
                .filter(entry -> entry.getInt("response.status") == status).toList();
    }

    public static class LoggedEnforcementProfile implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(IamEnforcementProfile.enforcementOverrides());
            overrides.put("floci.request-log.enabled", "true");
            overrides.put("floci.request-log.file", "target/request-log-" + UUID.randomUUID() + ".jsonl");
            return overrides;
        }
    }
}
