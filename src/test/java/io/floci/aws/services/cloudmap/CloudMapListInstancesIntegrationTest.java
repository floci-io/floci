package io.floci.aws.services.cloudmap;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.servicediscovery.ServiceDiscoveryClient;
import software.amazon.awssdk.services.servicediscovery.model.ListInstancesResponse;
import software.amazon.awssdk.services.servicediscovery.model.OperationTargetType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class CloudMapListInstancesIntegrationTest {

    private ServiceDiscoveryClient client;
    private final List<String> serviceIds = new ArrayList<>();
    private String namespaceId;

    @BeforeEach
    void setUp() {
        client = AwsTestClients.create(ServiceDiscoveryClient.builder(), "741660200001", Region.US_EAST_1);
        String name = "li-" + UUID.randomUUID().toString().substring(0, 8);
        String operationId = client.createHttpNamespace(request -> request.name(name)).operationId();
        namespaceId = client.getOperation(request -> request.operationId(operationId))
                .operation().targets().get(OperationTargetType.NAMESPACE);
    }

    @AfterEach
    void cleanUp() {
        try {
            try {
                for (String serviceId : serviceIds) {
                    deleteService(serviceId);
                }
            } finally {
                client.deleteNamespace(request -> request.id(namespaceId));
            }
        } finally {
            client.close();
        }
    }

    private void deleteService(String serviceId) {
        client.listInstancesPaginator(request -> request.serviceId(serviceId)).stream()
                .flatMap(response -> response.instances().stream())
                .toList()
                .forEach(instance -> client.deregisterInstance(
                        request -> request.serviceId(serviceId).instanceId(instance.id())));
        client.deleteService(request -> request.id(serviceId));
    }

    @Test
    void paginatorReturnsEveryInstanceOnce() {
        String serviceId = serviceWithInstances("a", "b", "c");
        ListInstancesResponse first = client.listInstances(request -> request.serviceId(serviceId).maxResults(1));
        assertEquals(List.of("i-a"), ids(first));
        assertNotNull(first.nextToken());
        List<String> all = client.listInstancesPaginator(request -> request.serviceId(serviceId).maxResults(1)).stream()
                .flatMap(response -> response.instances().stream()).map(item -> item.id()).toList();
        assertEquals(List.of("i-a", "i-b", "i-c"), all);
        ListInstancesResponse last = client.listInstances(
                request -> request.serviceId(serviceId).maxResults(100).nextToken(first.nextToken()));
        assertEquals(List.of("i-b", "i-c"), ids(last));
        assertNull(last.nextToken());
    }

    @Test
    void defaultPageHolds100Instances() {
        String[] suffixes = new String[101];
        for (int i = 0; i < suffixes.length; i++) {
            suffixes[i] = String.format("%03d", i);
        }
        String serviceId = serviceWithInstances(suffixes);
        ListInstancesResponse first = client.listInstances(request -> request.serviceId(serviceId));
        assertEquals(100, first.instances().size());
        assertNotNull(first.nextToken());
        ListInstancesResponse last = client.listInstances(request -> request.serviceId(serviceId).nextToken(first.nextToken()));
        assertEquals(List.of("i-100"), ids(last));
        assertNull(last.nextToken());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void maxResultsOutsideOneTo100IsInvalidInput(int limit) {
        String serviceId = serviceWithInstances("a");
        invalid(() -> client.listInstances(request -> request.serviceId(serviceId).maxResults(limit)));
    }

    @Test
    void aTokenFromAnotherServiceOrOfNoIssueIsInvalidInput() {
        String serviceId = serviceWithInstances("a", "b");
        String otherServiceId = serviceWithInstances("a", "b");
        String token = client.listInstances(request -> request.serviceId(serviceId).maxResults(1)).nextToken();
        assertNotNull(token);
        invalid(() -> client.listInstances(request -> request.serviceId(otherServiceId).nextToken(token)));
        invalid(() -> client.listInstances(request -> request.serviceId(serviceId).nextToken("not-a-token")));
    }

    @Test
    void aDeregisteredCursorInstanceDoesNotPreventResuming() {
        String serviceId = serviceWithInstances("a", "b", "c");
        String token = client.listInstances(request -> request.serviceId(serviceId).maxResults(1)).nextToken();
        client.deregisterInstance(request -> request.serviceId(serviceId).instanceId("i-a"));
        assertEquals(List.of("i-b", "i-c"),
                ids(client.listInstances(request -> request.serviceId(serviceId).nextToken(token))));
    }

    private String serviceWithInstances(String... suffixes) {
        String serviceId = client.createService(request -> request.name("svc-" + UUID.randomUUID().toString().substring(0, 8))
                .namespaceId(namespaceId)).service().id();
        serviceIds.add(serviceId);
        for (String suffix : suffixes) {
            client.registerInstance(request -> request.serviceId(serviceId).instanceId("i-" + suffix)
                    .attributes(Map.of("AWS_INSTANCE_IPV4", "10.0.0.1")));
        }
        return serviceId;
    }

    private static List<String> ids(ListInstancesResponse response) {
        return response.instances().stream().map(item -> item.id()).toList();
    }

    private static void invalid(Runnable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call::run);
        assertEquals(400, error.statusCode());
        assertEquals("InvalidInput", error.awsErrorDetails().errorCode());
    }
}
