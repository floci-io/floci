package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;
import software.amazon.awssdk.services.apigateway.model.PutMode;
import software.amazon.awssdk.services.apigateway.model.Resource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class ApiGatewayDeleteResourceSubtreeIntegrationTest {

    @Test
    void deletingAResourceDeletesEveryResourceBelowItAndNothingElse() {
        try (ApiGatewayClient client = AwsTestClients.create(ApiGatewayClient.builder(), "730000000003",
                Region.US_EAST_1)) {
            String apiId = client.createRestApi(r -> r.name("delete-subtree")).id();
            try {
                String rootId = client.getResources(r -> r.restApiId(apiId)).items().get(0).id();
                String users = client.createResource(r -> r.restApiId(apiId).parentId(rootId).pathPart("users")).id();
                String user = client.createResource(r -> r.restApiId(apiId).parentId(users).pathPart("{id}")).id();
                String orders = client.createResource(r -> r.restApiId(apiId).parentId(user).pathPart("orders")).id();
                client.createResource(r -> r.restApiId(apiId).parentId(rootId).pathPart("health"));

                client.deleteResource(r -> r.restApiId(apiId).resourceId(users));

                List<String> remaining = client.getResources(r -> r.restApiId(apiId)).items().stream()
                        .map(Resource::path).sorted().toList();
                assertEquals(List.of("/", "/health"), remaining);
                assertThrows(NotFoundException.class,
                        () -> client.getResource(r -> r.restApiId(apiId).resourceId(user)));
                assertThrows(NotFoundException.class,
                        () -> client.getResource(r -> r.restApiId(apiId).resourceId(orders)));
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }

    @Test
    void overwritingAnApiThatHasNestedResourcesReplacesThemWithTheDefinitionsPaths() {
        try (ApiGatewayClient client = AwsTestClients.create(ApiGatewayClient.builder(), "730000000003",
                Region.US_EAST_1)) {
            String apiId = client.createRestApi(r -> r.name("overwrite-nested")).id();
            try {
                String rootId = client.getResources(r -> r.restApiId(apiId)).items().get(0).id();
                // The store does not list parents before children, so several chains make it certain that
                // some parent is visited before its child.
                for (int i = 0; i < 12; i++) {
                    String parentPart = "group" + i;
                    String parent = client.createResource(r -> r.restApiId(apiId).parentId(rootId)
                            .pathPart(parentPart)).id();
                    client.createResource(r -> r.restApiId(apiId).parentId(parent).pathPart("{id}"));
                }
                String definition = """
                        {"openapi":"3.0.1","info":{"title":"overwrite-nested","version":"1"},
                         "paths":{"/orders":{"get":{"responses":{"200":{"description":"ok"}}}}}}
                        """;

                client.putRestApi(r -> r.restApiId(apiId).mode(PutMode.OVERWRITE)
                        .body(SdkBytes.fromUtf8String(definition)));

                List<String> paths = client.getResources(r -> r.restApiId(apiId)).items().stream()
                        .map(Resource::path).sorted().toList();
                assertEquals(List.of("/", "/orders"), paths);
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }
}
