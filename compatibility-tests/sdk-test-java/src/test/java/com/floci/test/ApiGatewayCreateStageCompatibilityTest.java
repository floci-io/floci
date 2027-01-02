package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ConflictException;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("API Gateway REST API stage names")
class ApiGatewayCreateStageCompatibilityTest {

    @Test
    @DisplayName("CreateStage refuses a name the API has, and CreateDeployment repoints that stage")
    void sdkCreateStageRefusesATakenName() {
        try (ApiGatewayClient client = TestFixtures.apiGatewayClient()) {
            String apiId = client.createRestApi(request -> request
                    .name(TestFixtures.uniqueName("create-stage"))).id();
            try {
                String rootId = client.getResources(request -> request.restApiId(apiId)).items().get(0).id();
                client.putMethod(request -> request.restApiId(apiId).resourceId(rootId).httpMethod("GET")
                        .authorizationType("NONE"));
                client.putIntegration(request -> request.restApiId(apiId).resourceId(rootId).httpMethod("GET")
                        .type(IntegrationType.MOCK));
                String first = client.createDeployment(request -> request.restApiId(apiId)).id();
                String second = client.createDeployment(request -> request.restApiId(apiId)).id();
                client.createStage(request -> request.restApiId(apiId).stageName("prod").deploymentId(first));

                assertThatThrownBy(() -> client.createStage(request -> request.restApiId(apiId)
                        .stageName("prod").deploymentId(second)))
                        .isInstanceOf(ConflictException.class)
                        .hasMessageContaining("Stage already exists");
                assertThat(client.getStage(request -> request.restApiId(apiId).stageName("prod")).deploymentId())
                        .isEqualTo(first);

                String third = client.createDeployment(request -> request.restApiId(apiId).stageName("prod")).id();
                assertThat(client.getStage(request -> request.restApiId(apiId).stageName("prod")).deploymentId())
                        .isEqualTo(third);
            } finally {
                client.deleteRestApi(request -> request.restApiId(apiId));
            }
        }
    }
}
