package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.ConflictException;
import software.amazon.awssdk.services.apigateway.model.GetStageResponse;
import software.amazon.awssdk.services.apigateway.model.Op;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Stage names the REST API already has and deployments it does not have, through the SDK. */
@QuarkusTest
class ApiGatewayCreateStageIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void aNameTheApiHasIsAConflictForCreateStageAndRepointedByCreateDeployment() {
        try (ApiGatewayClient client = client(ACCOUNT, Region.US_EAST_1)) {
            String apiId = api(client);
            try {
                String first = client.createDeployment(r -> r.restApiId(apiId)).id();
                String second = client.createDeployment(r -> r.restApiId(apiId)).id();
                client.createStage(r -> r.restApiId(apiId).stageName("prod").deploymentId(first)
                        .description("original").variables(Map.of("color", "blue")));
                GetStageResponse before = client.getStage(r -> r.restApiId(apiId).stageName("prod"));

                ConflictException conflict = assertThrows(ConflictException.class, () -> client.createStage(r -> r
                        .restApiId(apiId).stageName("prod").deploymentId(second).description("duplicate")
                        .variables(Map.of("color", "red"))));

                assertEquals(409, conflict.statusCode());
                assertEquals("ConflictException", conflict.awsErrorDetails().errorCode());
                assertEquals("Stage already exists", conflict.awsErrorDetails().errorMessage());
                GetStageResponse after = client.getStage(r -> r.restApiId(apiId).stageName("prod"));
                assertTrue(before.equalsBySdkFields(after), () -> before + " became " + after);

                String third = client.createDeployment(r -> r.restApiId(apiId).stageName("prod")).id();

                GetStageResponse repointed = client.getStage(r -> r.restApiId(apiId).stageName("prod"));
                assertEquals(third, repointed.deploymentId());
                assertEquals("original", repointed.description());
                assertEquals(Map.of("color", "blue"), repointed.variables());
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }

    @Test
    void aDeploymentTheApiDoesNotHaveIsABadRequestForCreateStageAndUpdateStage() {
        try (ApiGatewayClient client = client(ACCOUNT, Region.US_EAST_1)) {
            String apiId = api(client);
            try {
                String deploymentId = client.createDeployment(r -> r.restApiId(apiId)).id();

                assertNoSuchDeployment(() -> client.createStage(r -> r.restApiId(apiId).stageName("prod")
                        .deploymentId("nonexistent12345")));
                assertEquals(List.of(), client.getStages(r -> r.restApiId(apiId)).item());

                client.createStage(r -> r.restApiId(apiId).stageName("prod").deploymentId(deploymentId));
                assertNoSuchDeployment(() -> client.updateStage(r -> r.restApiId(apiId).stageName("prod")
                        .patchOperations(p -> p.op(Op.REPLACE).path("/deploymentId").value("nonexistent12345"))));
                assertEquals(deploymentId, client.getStage(r -> r.restApiId(apiId).stageName("prod")).deploymentId());
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }

    private static void assertNoSuchDeployment(Executable call) {
        BadRequestException refused = assertThrows(BadRequestException.class, call);
        assertEquals(400, refused.statusCode());
        assertEquals("BadRequestException", refused.awsErrorDetails().errorCode());
        assertEquals("Deployment id does not exist", refused.awsErrorDetails().errorMessage());
    }

    @Test
    void theNameIsFreeOnTheApisOfAnotherAccountAndRegion() {
        try (ApiGatewayClient client = client(ACCOUNT, Region.US_EAST_1);
             ApiGatewayClient otherRegion = client(ACCOUNT, Region.EU_WEST_1);
             ApiGatewayClient otherAccount = client("222233334444", Region.US_EAST_1)) {
            createAndDeleteProd(client, () -> createAndDeleteProd(client, () ->
                    createAndDeleteProd(otherRegion, () -> createAndDeleteProd(otherAccount, () -> { }))));
        }
    }

    /** Makes an API with a {@code prod} stage, runs {@code whileItExists} and deletes the API. */
    private static void createAndDeleteProd(ApiGatewayClient client, Runnable whileItExists) {
        String apiId = api(client);
        try {
            String deploymentId = client.createDeployment(r -> r.restApiId(apiId)).id();
            assertEquals("prod", client.createStage(r -> r.restApiId(apiId).stageName("prod")
                    .deploymentId(deploymentId)).stageName());
            whileItExists.run();
        } finally {
            client.deleteRestApi(r -> r.restApiId(apiId));
        }
    }

    private static String api(ApiGatewayClient client) {
        return client.createRestApi(r -> r.name("create-stage")).id();
    }

    private static ApiGatewayClient client(String account, Region region) {
        return AwsTestClients.create(ApiGatewayClient.builder(), account, region, Apache5HttpClient.builder());
    }
}
