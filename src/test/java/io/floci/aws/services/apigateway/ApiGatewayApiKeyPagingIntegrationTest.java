package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ApiKey;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.GetApiKeysResponse;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * GetApiKeys honours {@code limit} and {@code position}. Runs in a region no other test uses so the
 * account-wide API key collection holds only this class's keys.
 */
@QuarkusTest
class ApiGatewayApiKeyPagingIntegrationTest {

    private static final Region REGION = Region.of("ap-southeast-7");

    private ApiGatewayClient client() {
        return AwsTestClients.create(ApiGatewayClient.builder(), "test", REGION, Apache5HttpClient.builder());
    }

    @BeforeEach
    void deleteRegionKeys() {
        try (ApiGatewayClient client = client()) {
            for (ApiKey key : client.getApiKeys(request -> request.limit(500)).items()) {
                client.deleteApiKey(request -> request.apiKey(key.id()));
            }
        }
    }

    private Set<String> createKeys(ApiGatewayClient client, int count) {
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < count; i++) {
            String name = "paging-key-" + i;
            ids.add(client.createApiKey(request -> request.name(name).enabled(true)).id());
        }
        return ids;
    }

    @Test
    void limitOneReturnsPositionAndFollowsToTerminalPage() {
        try (ApiGatewayClient client = client()) {
            Set<String> created = createKeys(client, 3);

            GetApiKeysResponse first = client.getApiKeys(request -> request.limit(1));
            assertEquals(1, first.items().size());
            assertNotNull(first.position());

            List<String> seen = ApiGatewayPagingWalk.oneItemPerPageIds(
                    position -> client.getApiKeys(request -> request.limit(1).position(position)),
                    GetApiKeysResponse::items, GetApiKeysResponse::position, ApiKey::id);
            assertEquals(created, new HashSet<>(seen));
        }
    }

    @Test
    void omittedLimitReturnsFirstTwentyFiveKeys() {
        try (ApiGatewayClient client = client()) {
            createKeys(client, 27);

            GetApiKeysResponse first = client.getApiKeys(request -> { });
            assertEquals(25, first.items().size());
            assertNotNull(first.position());

            GetApiKeysResponse second = client.getApiKeys(request -> request.position(first.position()));
            assertEquals(2, second.items().size());
            assertNull(second.position());
        }
    }

    @Test
    void limitLargerThanCollectionReturnsEverythingWithoutPosition() {
        try (ApiGatewayClient client = client()) {
            createKeys(client, 3);

            GetApiKeysResponse page = client.getApiKeys(request -> request.limit(5));
            assertEquals(3, page.items().size());
            assertNull(page.position());
        }
    }

    @Test
    void includeValuesAppliesToEveryPage() {
        try (ApiGatewayClient client = client()) {
            createKeys(client, 2);

            GetApiKeysResponse first = client.getApiKeys(request -> request.limit(1).includeValues(true));
            assertNotNull(first.items().get(0).value());
            GetApiKeysResponse second = client.getApiKeys(
                    request -> request.limit(1).includeValues(true).position(first.position()));
            assertNotNull(second.items().get(0).value());

            GetApiKeysResponse withoutValues = client.getApiKeys(request -> request.limit(1));
            assertNull(withoutValues.items().get(0).value());
        }
    }

    @Test
    void anotherRegionsKeysAreNotPagedIn() {
        try (ApiGatewayClient client = client();
             ApiGatewayClient other = AwsTestClients.create(ApiGatewayClient.builder(), "test",
                     Region.US_EAST_1, Apache5HttpClient.builder())) {
            Set<String> created = createKeys(client, 2);
            String otherKey = other.createApiKey(request -> request.name("paging-key-other-region")).id();
            try {
                List<String> seen = ApiGatewayPagingWalk.oneItemPerPageIds(
                        position -> client.getApiKeys(request -> request.limit(1).position(position)),
                        GetApiKeysResponse::items, GetApiKeysResponse::position, ApiKey::id);
                assertEquals(created, new HashSet<>(seen));
            } finally {
                other.deleteApiKey(request -> request.apiKey(otherKey));
            }
        }
    }

    @Test
    void nameKeepsTheKeysWhoseNameStartsWithIt() {
        try (ApiGatewayClient client = client()) {
            createKeys(client, 2);
            String orders = client.createApiKey(request -> request.name("orders-key")).id();
            String ordersBatch = client.createApiKey(request -> request.name("orders-key-batch")).id();

            GetApiKeysResponse page = client.getApiKeys(request -> request.nameQuery("orders-key"));
            assertEquals(Set.of(orders, ordersBatch),
                    new HashSet<>(page.items().stream().map(ApiKey::id).toList()));
            assertNull(page.position());

            assertEquals(0, client.getApiKeys(request -> request.nameQuery("no-such-key")).items().size());
        }
    }

    @Test
    void customerIdKeepsTheKeysOfThatCustomer() {
        try (ApiGatewayClient client = client()) {
            createKeys(client, 2);
            String first = client.createApiKey(request -> request.name("customer-key-1").customerId("customer-a")).id();
            String second = client.createApiKey(request -> request.name("customer-key-2").customerId("customer-a")).id();
            client.createApiKey(request -> request.name("customer-key-3").customerId("customer-b"));

            GetApiKeysResponse page = client.getApiKeys(request -> request.customerId("customer-a"));
            assertEquals(Set.of(first, second), new HashSet<>(page.items().stream().map(ApiKey::id).toList()));
            assertNull(page.position());
        }
    }

    @Test
    void filteredKeysArePagedToo() {
        try (ApiGatewayClient client = client()) {
            createKeys(client, 3);
            Set<String> matching = new HashSet<>();
            for (int i = 0; i < 3; i++) {
                String name = "filtered-key-" + i;
                matching.add(client.createApiKey(request -> request.name(name).customerId("customer-a")).id());
            }
            client.createApiKey(request -> request.name("filtered-key-other").customerId("customer-b"));

            List<String> seen = ApiGatewayPagingWalk.oneItemPerPageIds(
                    position -> client.getApiKeys(request -> request.nameQuery("filtered-key")
                            .customerId("customer-a").limit(1).position(position)),
                    GetApiKeysResponse::items, GetApiKeysResponse::position, ApiKey::id);
            assertEquals(matching, new HashSet<>(seen));
        }
    }

    @Test
    void unknownPositionIsRejected() {
        try (ApiGatewayClient client = client()) {
            createKeys(client, 2);

            assertThrows(BadRequestException.class,
                    () -> client.getApiKeys(request -> request.limit(1).position("not-a-key")));
        }
    }

    @Test
    void limitBelowOneIsRejected() {
        try (ApiGatewayClient client = client()) {
            assertThrows(BadRequestException.class, () -> client.getApiKeys(request -> request.limit(0)));
        }
    }
}
