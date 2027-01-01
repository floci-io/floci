package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stage name is taken once per REST API: CreateStage refuses a second one, CreateDeployment repoints the first. */
class ApiGatewayCreateStageServiceTest {

    private static final String REGION = "us-east-1";

    private final ApiGatewayService apis =
            ApiGatewayServiceFixture.service(new InMemoryStorageFactory("000000000000"));

    @Test
    void aNameTheApiHasIsRefusedAndItsStageKept() {
        String apiId = api(REGION);
        Stage first = apis.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", "dep-1",
                "description", "original", "variables", Map.of("color", "blue"), "tags", Map.of("team", "blue"),
                "tracingEnabled", true));
        long created = first.getCreatedDate();
        long updated = first.getLastUpdatedDate();

        assertStageExists(assertThrows(AwsException.class, () -> apis.createStage(REGION, apiId, Map.of(
                "stageName", "prod", "deploymentId", "dep-2", "description", "duplicate",
                "variables", Map.of("color", "red"), "tags", Map.of("team", "red")))));

        Stage kept = apis.getStage(REGION, apiId, "prod");
        assertEquals("dep-1", kept.getDeploymentId());
        assertEquals("original", kept.getDescription());
        assertEquals(Map.of("color", "blue"), kept.getVariables());
        assertEquals(Map.of("team", "blue"), kept.getTags());
        assertEquals(true, kept.isTracingEnabled());
        assertEquals(created, kept.getCreatedDate());
        assertEquals(updated, kept.getLastUpdatedDate());
    }

    @Test
    void aStageCreateDeploymentMadeIsRefusedTooAndCreateDeploymentStillRepointsIt() {
        String apiId = api(REGION);
        String first = apis.createDeployment(REGION, apiId, Map.of("stageName", "prod",
                "variables", Map.of("color", "blue"))).id();

        assertStageExists(assertThrows(AwsException.class, () -> create(REGION, apiId, "prod", "duplicate")));
        assertEquals(first, apis.getStage(REGION, apiId, "prod").getDeploymentId());

        String second = apis.createDeployment(REGION, apiId, Map.of("stageName", "prod")).id();

        Stage repointed = apis.getStage(REGION, apiId, "prod");
        assertEquals(second, repointed.getDeploymentId());
        assertEquals(Map.of("color", "blue"), repointed.getVariables());
    }

    @Test
    void theNameIsFreeOnAnotherApiInAnotherRegionAndAfterADelete() {
        String apiId = api(REGION);
        create(REGION, apiId, "prod", "original");

        create(REGION, api(REGION), "prod", "another API");
        create("eu-west-1", api("eu-west-1"), "prod", "another Region");
        apis.deleteStage(REGION, apiId, "prod");
        create(REGION, apiId, "prod", "again");

        assertEquals("again", apis.getStage(REGION, apiId, "prod").getDescription());
    }

    @Test
    void onlyOneOfTheCreatesAtTheSameTimeWins() throws InterruptedException {
        String apiId = api(REGION);

        StartGate.Results<Stage> results = StartGate.runConcurrently(16,
                i -> create(REGION, apiId, "prod", "create " + i));

        List<Stage> winners = results.values().stream().filter(Objects::nonNull).toList();
        assertEquals(1, winners.size());
        assertEquals(15, results.errors().size());
        results.errors().forEach(ApiGatewayCreateStageServiceTest::assertStageExists);
        assertEquals(winners.getFirst().getDescription(), apis.getStage(REGION, apiId, "prod").getDescription());
    }

    private static void assertStageExists(Throwable refusal) {
        AwsException conflict = (AwsException) refusal;
        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals("Stage already exists", conflict.getMessage());
        assertEquals(409, conflict.getHttpStatus());
    }

    private Stage create(String region, String apiId, String stageName, String description) {
        return apis.createStage(region, apiId,
                Map.of("stageName", stageName, "deploymentId", "dep-1", "description", description));
    }

    private String api(String region) {
        return apis.createRestApi(region, Map.of("name", "stages")).getId();
    }
}
