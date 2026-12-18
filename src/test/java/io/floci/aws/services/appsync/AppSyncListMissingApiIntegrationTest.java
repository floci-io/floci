package io.floci.aws.services.appsync;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.appsync.model.AuthenticationType;
import software.amazon.awssdk.services.appsync.model.NotFoundException;
import software.amazon.awssdk.services.appsync.model.TypeDefinitionFormat;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The calls that list one GraphQL API's resources declare {@code NotFoundException} in the AppSync API reference:
 * an {@code apiId} that names no API in the request's Region is refused, not answered with an empty list.
 */
@QuarkusTest
class AppSyncListMissingApiIntegrationTest {

    private static final String ACCOUNT = "741648700016";

    private AppSyncClient client;
    private AppSyncClient otherRegion;

    @BeforeEach
    void clients() {
        client = AwsTestClients.create(AppSyncClient.builder(), ACCOUNT, Region.US_EAST_1);
        otherRegion = AwsTestClients.create(AppSyncClient.builder(), ACCOUNT, Region.EU_WEST_1);
    }

    @AfterEach
    void close() {
        client.close();
        otherRegion.close();
    }

    @Test
    void listDataSourcesRefusesAMissingApi() {
        assertApiNotFound(id -> client.listDataSources(request -> request.apiId(id)));
    }

    @Test
    void listResolversRefusesAMissingApi() {
        assertApiNotFound(id -> client.listResolvers(request -> request.apiId(id).typeName("Query")));
    }

    @Test
    void listFunctionsRefusesAMissingApi() {
        assertApiNotFound(id -> client.listFunctions(request -> request.apiId(id)));
    }

    @Test
    void listTypesRefusesAMissingApi() {
        assertApiNotFound(id -> client.listTypes(request -> request.apiId(id).format(TypeDefinitionFormat.SDL)));
    }

    @Test
    void listApiKeysRefusesAMissingApi() {
        assertApiNotFound(id -> client.listApiKeys(request -> request.apiId(id)));
    }

    @Test
    void listChannelNamespacesRefusesAMissingApi() {
        assertApiNotFound(id -> client.listChannelNamespaces(request -> request.apiId(id)));
    }

    @Test
    void listResolversByFunctionNamesTheMissingApiBeforeTheFunction() {
        assertApiNotFound(id -> client.listResolversByFunction(request -> request.apiId(id).functionId("missing")));
    }

    @Test
    void anotherRegionsApiIsRefusedAsMissing() {
        String apiId = client.createGraphqlApi(request -> request.name("list-region-" + UUID.randomUUID())
                .authenticationType(AuthenticationType.API_KEY)).graphqlApi().apiId();
        try {
            client.createApiKey(request -> request.apiId(apiId));
            assertEquals(1, client.listApiKeys(request -> request.apiId(apiId)).apiKeys().size());

            NotFoundException refused = assertThrows(NotFoundException.class,
                    () -> otherRegion.listApiKeys(request -> request.apiId(apiId)));
            assertEquals(404, refused.statusCode());
            assertEquals("GraphQL API not found: " + apiId, refused.awsErrorDetails().errorMessage());
        } finally {
            client.deleteGraphqlApi(request -> request.apiId(apiId));
        }
    }

    private void assertApiNotFound(ListCall call) {
        String apiId = "missing" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Executable list = () -> call.list(apiId);
        NotFoundException refused = assertThrows(NotFoundException.class, list);
        assertEquals(404, refused.statusCode());
        assertEquals("NotFoundException", refused.awsErrorDetails().errorCode());
        assertEquals("GraphQL API not found: " + apiId, refused.awsErrorDetails().errorMessage());
    }

    @FunctionalInterface
    private interface ListCall {
        void list(String apiId);
    }
}
