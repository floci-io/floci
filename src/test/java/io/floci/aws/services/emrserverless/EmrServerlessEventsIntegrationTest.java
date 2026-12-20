package io.floci.aws.services.emrserverless;

import io.floci.aws.testing.EmrServerlessRequests;
import io.floci.aws.testing.EventRuleQueue;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The "EMR Serverless Job Run State Change" events reach an EventBridge rule's target as StartJobRun moves a run
 * through its states. The rule matches the test's own application alone.
 */
@QuarkusTest
class EmrServerlessEventsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/emr-serverless-job";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aJobRunsStatesReachARuleOnTheDefaultBus() throws Exception {
        String applicationId = EmrServerlessRequests.createSparkApplication(REGION, "emr-7.5.0");
        String pattern = "{\"source\":[\"aws.emr-serverless\"],\"detail\":{\"applicationId\":[\"" + applicationId
                + "\"]}}";
        try (EventRuleQueue queue = EventRuleQueue.route(REGION, "emr-serverless-events-" + applicationId, pattern)) {
            String jobRunId = EmrServerlessRequests.startJobRun(REGION, applicationId, """
                    {"clientToken": "%s", "executionRoleArn": "%s",
                     "jobDriver": {"sparkSubmit": {"entryPoint": "s3://bucket/jobs/app.jar"}}}
                    """.formatted(UUID.randomUUID(), ROLE));
            JsonPath run = EmrServerlessRequests.awaitJobRun(REGION, applicationId, jobRunId).jsonPath();

            List<JsonNode> events = queue.drain();
            assertThat(events.stream().map(event -> event.path("detail").path("previousState").asString("") + ">"
                    + event.path("detail").path("state").asString()).toList(),
                    containsInAnyOrder(">RUNNING", "RUNNING>SUCCESS"));
            for (JsonNode event : events) {
                assertEquals("aws.emr-serverless", event.path("source").asString());
                assertEquals("EMR Serverless Job Run State Change", event.path("detail-type").asString());
                assertEquals(ACCOUNT, event.path("account").asString());
                assertEquals(REGION, event.path("region").asString());
                assertEquals(0, event.path("resources").size());
                JsonNode detail = event.path("detail");
                assertEquals(jobRunId, detail.path("jobRunId").asString());
                assertEquals(run.getString("jobRun.arn"), detail.path("arn").asString());
                assertEquals("emr-7.5.0", detail.path("releaseLabel").asString());
                assertEquals(run.getString("jobRun.createdBy"), detail.path("createdBy").asString());
                assertFalse(detail.path("createdAt").asString().isEmpty());
                assertFalse(detail.has("flexEnabled"));
            }
        } finally {
            EmrServerlessRequests.deleteApplication(REGION, applicationId);
        }
    }
}
