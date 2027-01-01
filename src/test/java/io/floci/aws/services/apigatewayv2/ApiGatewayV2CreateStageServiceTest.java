package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stage name is taken once per API: CreateStage refuses a second one and leaves the first as it was. */
class ApiGatewayV2CreateStageServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final ApiGatewayV2Service apis =
            ApiGatewayV2ServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT);

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "WEBSOCKET"})
    void aNameTheApiHasIsRefusedAndItsStageKept(String protocolType) {
        String apiId = api(protocolType);
        Stage first = apis.createStage(REGION, apiId, Map.of("stageName", "prod", "description", "original",
                "deploymentId", "dep-1", "autoDeploy", true, "stageVariables", Map.of("color", "blue"),
                "tags", Map.of("team", "blue")));
        long created = first.getCreatedDate();
        long updated = first.getLastUpdatedDate();

        assertStageExists(assertThrows(AwsException.class, () -> apis.createStage(REGION, apiId, Map.of(
                "stageName", "prod", "description", "duplicate", "deploymentId", "dep-2",
                "stageVariables", Map.of("color", "red"), "tags", Map.of("team", "red")))));

        Stage kept = apis.getStage(REGION, apiId, "prod");
        assertEquals("original", kept.getDescription());
        assertEquals("dep-1", kept.getDeploymentId());
        assertEquals(true, kept.isAutoDeploy());
        assertEquals(Map.of("color", "blue"), kept.getStageVariables());
        assertEquals(Map.of("team", "blue"), kept.getTags());
        assertEquals(created, kept.getCreatedDate());
        assertEquals(updated, kept.getLastUpdatedDate());
    }

    @Test
    void theStageQuickCreateMadeIsRefusedToo() {
        String apiId = apis.createApi(REGION, Map.of("name", "quick", "protocolType", "HTTP",
                "target", "https://example.com")).getApiId();

        assertStageExists(assertThrows(AwsException.class, () -> apis.createStage(REGION, apiId,
                Map.of("stageName", "$default", "description", "duplicate"))));

        assertEquals(true, apis.getStage(REGION, apiId, "$default").isAutoDeploy());
        assertNull(apis.getStage(REGION, apiId, "$default").getDescription());
    }

    @Test
    void theNameIsFreeOnAnotherApiInAnotherCaseAndAfterADelete() {
        String apiId = api("HTTP");
        apis.createStage(REGION, apiId, Map.of("stageName", "$default"));

        apis.createStage(REGION, api("HTTP"), Map.of("stageName", "$default"));
        apis.createStage(REGION, apiId, Map.of("stageName", "$Default"));
        apis.deleteStage(REGION, apiId, "$default");
        apis.createStage(REGION, apiId, Map.of("stageName", "$default", "description", "again"));

        assertEquals("again", apis.getStage(REGION, apiId, "$default").getDescription());
        assertEquals(2, apis.getStages(REGION, apiId).size());
    }

    @Test
    void onlyOneOfTheCreatesAtTheSameTimeWins() throws InterruptedException {
        String apiId = api("HTTP");

        StartGate.Results<Stage> results = StartGate.runConcurrently(16, i -> apis.createStage(REGION, apiId,
                Map.of("stageName", "prod", "description", "create " + i)));

        List<Stage> winners = results.values().stream().filter(Objects::nonNull).toList();
        assertEquals(1, winners.size());
        assertEquals(15, results.errors().size());
        results.errors().forEach(ApiGatewayV2CreateStageServiceTest::assertStageExists);
        assertEquals(winners.getFirst().getDescription(), apis.getStage(REGION, apiId, "prod").getDescription());
    }

    private static void assertStageExists(Throwable refusal) {
        AwsException conflict = (AwsException) refusal;
        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals("Stage already exists", conflict.getMessage());
        assertEquals(409, conflict.getHttpStatus());
    }

    private String api(String protocolType) {
        return apis.createApi(REGION, Map.of("name", "stages", "protocolType", protocolType,
                "routeSelectionExpression", "$request.body.action")).getApiId();
    }
}
