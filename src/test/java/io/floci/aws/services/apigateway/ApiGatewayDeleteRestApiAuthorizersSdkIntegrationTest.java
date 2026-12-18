package io.floci.aws.services.apigateway;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.AuthorizerType;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deleting a REST API deletes what belongs to it, authorizers included, so an API created later under
 * the same id, which the reserved {@code _custom_id_} tag allows, starts with none.
 */
@QuarkusTest
class ApiGatewayDeleteRestApiAuthorizersSdkIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    private ApiGatewayClient client() {
        return ApiGatewayClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(Apache5HttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    @Test
    void anApiCreatedUnderTheSameIdAfterADeleteHasNoAuthorizers() {
        String customId = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (ApiGatewayClient client = client()) {
            try {
                String apiId = client.createRestApi(request -> request.name("delete-api-authorizers")
                        .tags(Map.of("_custom_id_", customId))).id();
                assertEquals(customId, apiId);
                client.createAuthorizer(request -> request.restApiId(apiId).name("to-be-deleted")
                        .type(AuthorizerType.TOKEN).identitySource("method.request.header.Authorization")
                        .authorizerUri("arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                                + "arn:aws:lambda:us-east-1:000000000000:function:any/invocations"));
                assertEquals(1, client.getAuthorizers(request -> request.restApiId(apiId)).items().size());

                client.deleteRestApi(request -> request.restApiId(apiId));
                String recreated = client.createRestApi(request -> request.name("delete-api-authorizers-again")
                        .tags(Map.of("_custom_id_", customId))).id();

                assertEquals(customId, recreated);
                assertTrue(client.getAuthorizers(request -> request.restApiId(recreated)).items().isEmpty());
            } finally {
                deleteIfPresent(client, customId);
            }
        }
    }

    /** Both APIs of the test carry the same id, so one delete removes whichever of them still exists. */
    private static void deleteIfPresent(ApiGatewayClient client, String apiId) {
        try {
            client.deleteRestApi(request -> request.restApiId(apiId));
        } catch (NotFoundException expected) {
            // The test failed before it created the API, so there is nothing to remove.
        }
    }
}
