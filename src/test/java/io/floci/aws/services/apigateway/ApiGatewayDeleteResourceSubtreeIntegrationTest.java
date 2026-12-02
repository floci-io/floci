package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;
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
}
