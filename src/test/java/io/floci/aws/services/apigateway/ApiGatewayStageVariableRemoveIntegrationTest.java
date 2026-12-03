package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class ApiGatewayStageVariableRemoveIntegrationTest {

    @Test
    void removeOperationDeletesOnlyTheNamedVariableFromThatStage() {
        try (ApiGatewayClient client = AwsTestClients.create(ApiGatewayClient.builder(), "730000000002",
                Region.US_EAST_1, Apache5HttpClient.builder())) {
            String apiId = client.createRestApi(r -> r.name("stage-variable-remove")).id();
            try {
                String deploymentId = client.createDeployment(r -> r.restApiId(apiId)).id();
                Map<String, String> variables = Map.of("keep", "1", "drop", "2");
                for (String stage : new String[] {"dev", "prod"}) {
                    client.createStage(r -> r.restApiId(apiId).stageName(stage)
                            .deploymentId(deploymentId).variables(variables));
                }

                Map<String, String> updated = client.updateStage(r -> r.restApiId(apiId).stageName("dev")
                        .patchOperations(PatchOperation.builder().op("remove").path("/variables/drop").build()))
                        .variables();

                assertEquals(Map.of("keep", "1"), updated);
                assertEquals(Map.of("keep", "1"),
                        client.getStage(r -> r.restApiId(apiId).stageName("dev")).variables());
                assertEquals(variables, client.getStage(r -> r.restApiId(apiId).stageName("prod")).variables());
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }
}
