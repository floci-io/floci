package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.floci.aws.services.apigateway.ApiGatewayServiceFixture.assertNoSuchDeployment;
import static io.floci.aws.services.apigateway.ApiGatewayServiceFixture.assertStageExists;
import static io.floci.aws.services.apigateway.ApiGatewayServiceFixture.deploy;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stage name is taken once per REST API: CreateStage refuses a second one, CreateDeployment repoints the first.
 * CreateStage and UpdateStage take only a deployment the API has.
 */
class ApiGatewayCreateStageServiceTest {

    private static final String REGION = "us-east-1";

    private final ApiGatewayService apis =
            ApiGatewayServiceFixture.service(new InMemoryStorageFactory("000000000000"));

    @Test
    void aNameTheApiHasIsRefusedAndItsStageKept() {
        String apiId = api(REGION);
        String deploymentId = deploy(apis, REGION, apiId);
        Stage first = apis.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", deploymentId,
                "description", "original", "variables", Map.of("color", "blue"), "tags", Map.of("team", "blue"),
                "tracingEnabled", true));
        long created = first.getCreatedDate();
        long updated = first.getLastUpdatedDate();

        assertStageExists(() -> apis.createStage(REGION, apiId, Map.of(
                "stageName", "prod", "deploymentId", deploy(apis, REGION, apiId), "description", "duplicate",
                "variables", Map.of("color", "red"), "tags", Map.of("team", "red"))));

        Stage kept = apis.getStage(REGION, apiId, "prod");
        assertEquals(deploymentId, kept.getDeploymentId());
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

        assertStageExists(() -> create(REGION, apiId, "prod", "duplicate"));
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
        results.errors().forEach(error -> assertStageExists(() -> {
            throw error;
        }));
        assertEquals(winners.getFirst().getDescription(), apis.getStage(REGION, apiId, "prod").getDescription());
    }

    @Test
    void aDeploymentTheApiDoesNotHaveIsRefusedAndNoStageIsMade() {
        String apiId = api(REGION);
        String deploymentId = deploy(apis, REGION, apiId);
        String deleted = deploy(apis, REGION, apiId);
        apis.deleteDeployment(REGION, apiId, deleted);

        for (String missing : List.of("nonexistent12345", deleted, deploy(apis, REGION, api(REGION)),
                deploy(apis, "eu-west-1", api("eu-west-1")))) {
            assertNoSuchDeployment(() -> create(REGION, apiId, "prod", "refused", missing));
        }

        assertEquals(List.of(), apis.getStages(REGION, apiId));
        assertEquals(deploymentId, create(REGION, apiId, "prod", "made", deploymentId).getDeploymentId());
    }

    @Test
    void anUpdateToADeploymentTheApiDoesNotHaveIsRefusedAndChangesNothing() {
        String apiId = api(REGION);
        String first = deploy(apis, REGION, apiId);
        String second = deploy(apis, REGION, apiId);
        create(REGION, apiId, "prod", "original", first);
        apis.updateStage(REGION, apiId, "prod", List.of(replace("/deploymentId", second)));
        apis.deleteDeployment(REGION, apiId, first);

        for (String missing : List.of("nonexistent12345", first, deploy(apis, REGION, api(REGION)))) {
            assertNoSuchDeployment(() -> apis.updateStage(REGION, apiId, "prod",
                    List.of(replace("/description", "changed"), replace("/deploymentId", missing))));
        }

        Stage kept = apis.getStage(REGION, apiId, "prod");
        assertEquals(second, kept.getDeploymentId());
        assertEquals("original", kept.getDescription());
    }

    private static Map<String, String> replace(String path, String value) {
        return Map.of("op", "replace", "path", path, "value", value);
    }

    private Stage create(String region, String apiId, String stageName, String description) {
        return create(region, apiId, stageName, description, deploy(apis, region, apiId));
    }

    private Stage create(String region, String apiId, String stageName, String description, String deploymentId) {
        return apis.createStage(region, apiId, Map.of("stageName", stageName, "deploymentId", deploymentId,
                "description", description));
    }

    private String api(String region) {
        return apis.createRestApi(region, Map.of("name", "stages")).getId();
    }
}
