package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;
import software.amazon.awssdk.services.apigateway.model.Resource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("API Gateway UpdateMethod")
class ApiGatewayUpdateMethodCompatibilityTest {

    private static PatchOperation patch(String op, String path, String value) {
        return PatchOperation.builder().op(op).path(path).value(value).build();
    }

    @Test
    void refusesUnknownPathAndCustomWithoutAuthorizerAndPatchesScopesPerEntry() {
        try (ApiGatewayClient apiGateway = TestFixtures.apiGatewayClient()) {
            String apiId = apiGateway.createRestApi(request -> request
                    .name(TestFixtures.uniqueName("update-method"))).id();
            try {
                String rootId = apiGateway.getResources(request -> request.restApiId(apiId))
                        .items().stream().filter(resource -> "/".equals(resource.path()))
                        .findFirst().map(Resource::id).orElseThrow();
                String resourceId = apiGateway.createResource(request -> request
                        .restApiId(apiId).parentId(rootId).pathPart("items")).id();
                apiGateway.putMethod(request -> request.restApiId(apiId)
                        .resourceId(resourceId).httpMethod("GET").authorizationType("NONE"));

                assertThatThrownBy(() -> apiGateway.updateMethod(request -> request.restApiId(apiId)
                        .resourceId(resourceId).httpMethod("GET")
                        .patchOperations(patch("replace", "/httpMethod", "POST"))))
                        .isInstanceOf(BadRequestException.class);
                assertThatThrownBy(() -> apiGateway.updateMethod(request -> request.restApiId(apiId)
                        .resourceId(resourceId).httpMethod("GET")
                        .patchOperations(patch("replace", "/authorizationType", "CUSTOM"))))
                        .isInstanceOf(BadRequestException.class);
                assertThat(apiGateway.getMethod(request -> request.restApiId(apiId)
                        .resourceId(resourceId).httpMethod("GET")).authorizationType()).isEqualTo("NONE");

                apiGateway.updateMethod(request -> request.restApiId(apiId).resourceId(resourceId)
                        .httpMethod("GET").patchOperations(
                                patch("add", "/authorizationScopes/a", null),
                                patch("add", "/authorizationScopes/b", null)));
                apiGateway.updateMethod(request -> request.restApiId(apiId).resourceId(resourceId)
                        .httpMethod("GET").patchOperations(patch("remove", "/authorizationScopes/a", null)));
                assertThat(apiGateway.getMethod(request -> request.restApiId(apiId)
                        .resourceId(resourceId).httpMethod("GET")).authorizationScopes()).containsExactly("b");
            } finally {
                apiGateway.deleteRestApi(request -> request.restApiId(apiId));
            }
        }
    }
}
