package io.floci.aws.services.cloudmap;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.cloudmap.model.Operation;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.servicediscovery.ServiceDiscoveryClient;
import software.amazon.awssdk.services.servicediscovery.model.ListInstancesResponse;
import software.amazon.awssdk.services.servicediscovery.model.ListNamespacesResponse;
import software.amazon.awssdk.services.servicediscovery.model.ListOperationsResponse;
import software.amazon.awssdk.services.servicediscovery.model.ListServicesResponse;
import software.amazon.awssdk.services.servicediscovery.model.NamespaceFilter;
import software.amazon.awssdk.services.servicediscovery.model.OperationFilter;
import software.amazon.awssdk.services.servicediscovery.model.ServiceFilter;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudMapPaginationIntegrationTest {

    private static final String ACCOUNT = "741660100001";
    private static final String OTHER_ACCOUNT = "741660100002";
    private static final Region REGION = Region.US_EAST_1;
    private static final Region REGION_OTHER = Region.EU_WEST_1;
    private static final List<String> ACTIONS = List.of("ListNamespaces", "ListServices", "ListOperations", "ListInstances");

    @Inject
    StorageFactory storageFactory;

    @TestHTTPResource
    URI endpoint;

    private AccountAwareStorageBackend<Namespace> namespaces;
    private AccountAwareStorageBackend<Service> services;
    private AccountAwareStorageBackend<Operation> operations;
    private AccountAwareStorageBackend<Instance> instances;
    private final Map<String, String> instanceServices = new HashMap<>();
    private final List<StoredResources> created = new ArrayList<>();
    private ServiceDiscoveryClient client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        namespaces = storageFactory.create("cloudmap", "cloudmap-namespaces.json",
                new TypeReference<Map<String, Namespace>>() {});
        services = storageFactory.create("cloudmap", "cloudmap-services.json",
                new TypeReference<Map<String, Service>>() {});
        operations = storageFactory.create("cloudmap", "cloudmap-operations.json",
                new TypeReference<Map<String, Operation>>() {});
        instances = storageFactory.create("cloudmap", "cloudmap-instances.json",
                new TypeReference<Map<String, Instance>>() {});
        client = client(ACCOUNT, REGION);
    }

    @AfterEach
    void cleanUp() {
        client.close();
        for (StoredResources item : created) {
            namespaces.deleteForAccount(item.account(), item.namespace());
            services.deleteForAccount(item.account(), item.service());
            operations.deleteForAccount(item.account(), item.operation());
            instances.deleteForAccount(item.account(), item.instance());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListNamespaces", "ListServices", "ListOperations", "ListInstances"})
    void sdkPaginatorsRoundTripEveryItemExactlyOnce(String action) {
        seedThree();
        Page first = page(client, action, 1, null);
        assertEquals(List.of(prefix(action) + "a"), first.ids());
        assertNotNull(first.token());
        List<String> expected = List.of(prefix(action) + "a", prefix(action) + "b", prefix(action) + "c");
        List<String> actual = switch (action) {
            case "ListNamespaces" -> client.listNamespacesPaginator(request -> request.maxResults(1)).stream()
                    .flatMap(response -> response.namespaces().stream()).map(item -> item.id()).toList();
            case "ListServices" -> client.listServicesPaginator(request -> request.maxResults(1)).stream()
                    .flatMap(response -> response.services().stream()).map(item -> item.id()).toList();
            case "ListOperations" -> client.listOperationsPaginator(request -> request.maxResults(1)).stream()
                    .flatMap(response -> response.operations().stream()).map(item -> item.id()).toList();
            case "ListInstances" -> client.listInstancesPaginator(request -> request.serviceId(instanceService(ACCOUNT, REGION))
                    .maxResults(1)).stream().flatMap(response -> response.instances().stream()).map(item -> item.id()).toList();
            default -> throw new IllegalArgumentException(action);
        };
        assertEquals(expected, actual);
        Page last = page(client, action, 100, first.token());
        assertEquals(expected.subList(1, 3), last.ids());
        assertNull(last.token());
    }

    @Test
    void allThreeActionsDefaultTo100AndAcceptTheMaximumPageSize() {
        for (int i = 0; i < 101; i++) {
            seed(ACCOUNT, REGION, "item" + i, "ns-item" + i, "SUCCESS");
        }
        for (String action : ACTIONS) {
            Page first = page(client, action, null, null);
            assertEquals(100, first.ids().size());
            assertNotNull(first.token());
            Page last = page(client, action, 100, first.token());
            assertEquals(1, last.ids().size());
            assertNull(last.token());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void sdkRejectsOutOfRangeLimits(int limit) {
        seedThree();
        for (String action : ACTIONS) {
            invalid(() -> page(client, action, limit, null));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"4294967297", "1.5", "\"1\"", "{}", "[]"})
    void malformedLimitsAreRejectedBeforeCoercion(String value) {
        seedThree();
        for (String action : ACTIONS) {
            raw(action, withService(action, "\"MaxResults\":" + value), 400);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"%%%%\"", "17", "{}", "[]"})
    void invalidTokenShapesAreRejected(String value) {
        seedThree();
        for (String action : ACTIONS) {
            raw(action, withService(action, "\"NextToken\":" + value), 400);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListNamespaces", "ListServices", "ListOperations", "ListInstances"})
    void oversizedTokensAreRejectedEvenWithAValidDecodedScope(String action) {
        seedThree();
        String token = page(client, action, 1, null).token();
        assertNotNull(token);
        String cursor = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        String oversized = Base64.getUrlEncoder().withoutPadding()
                .encodeToString((cursor + "x".repeat(4096)).getBytes(StandardCharsets.UTF_8));
        assertTrue(oversized.length() > 4096);
        invalid(() -> page(client, action, 1, oversized));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListNamespaces", "ListServices", "ListOperations", "ListInstances"})
    void tokensCannotCrossAccountRegionOrAction(String action) {
        seedThree();
        String token = page(client, action, 1, null).token();
        assertNotNull(token);
        seed(OTHER_ACCOUNT, REGION, "a", "ns-a", "SUCCESS");
        seed(ACCOUNT, REGION_OTHER, "z", "ns-z", "SUCCESS");
        try (ServiceDiscoveryClient otherAccount = client(OTHER_ACCOUNT, REGION);
             ServiceDiscoveryClient otherRegion = client(ACCOUNT, REGION_OTHER)) {
            invalid(() -> page(otherAccount, action, 1, token));
            invalid(() -> page(otherRegion, REGION_OTHER, ACCOUNT, action, 1, token));
        }
        String otherAction = action.equals("ListNamespaces") ? "ListServices" : "ListNamespaces";
        invalid(() -> page(client, otherAction, 1, token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListNamespaces", "ListServices", "ListOperations", "ListInstances"})
    void deletedCursorItemsDoNotPreventResuming(String action) {
        seedThree();
        Page first = page(client, action, 1, null);
        assertNotNull(first.token());
        switch (action) {
            case "ListNamespaces" -> namespaces.deleteForAccount(ACCOUNT, "ns-a");
            case "ListServices" -> services.deleteForAccount(ACCOUNT, "srv-a");
            case "ListOperations" -> operations.deleteForAccount(ACCOUNT, "op-a");
            case "ListInstances" -> instances.deleteForAccount(ACCOUNT, instanceService(ACCOUNT, REGION) + "/i-a");
            default -> throw new IllegalArgumentException(action);
        }
        assertEquals(List.of(prefix(action) + "b", prefix(action) + "c"), page(client, action, 100, first.token()).ids());
    }

    @Test
    void serviceFilteringCanReturnAnEmptyPageWithAContinuationToken() {
        seedThree();
        ServiceFilter filter = ServiceFilter.builder().name("NAMESPACE_ID").values("ns-b").condition("EQ").build();
        ListServicesResponse first = client.listServices(request -> request.maxResults(1).filters(filter));
        assertTrue(first.services().isEmpty());
        assertNotNull(first.nextToken());
        assertEquals(List.of("srv-b", "srv-c"), client.listServicesPaginator(request -> request.maxResults(1).filters(filter))
                .stream().flatMap(response -> response.services().stream()).map(item -> item.id()).toList());
        ServiceFilter changed = ServiceFilter.builder().name("NAMESPACE_ID").values("ns-a").condition("EQ").build();
        invalid(() -> client.listServices(request -> request.maxResults(1).filters(changed).nextToken(first.nextToken())));
    }

    @Test
    void operationFilteringCanReturnAnEmptyPageWithAContinuationToken() {
        seedThree();
        OperationFilter filter = OperationFilter.builder().name("STATUS").values("SUCCESS").condition("IN").build();
        ListOperationsResponse first = client.listOperations(request -> request.maxResults(1).filters(filter));
        assertTrue(first.operations().isEmpty());
        assertNotNull(first.nextToken());
        assertEquals(List.of("op-b", "op-c"), client.listOperationsPaginator(request -> request.maxResults(1).filters(filter))
                .stream().flatMap(response -> response.operations().stream()).map(item -> item.id()).toList());
        invalid(() -> client.listOperations(request -> request.nextToken(first.nextToken())));
    }

    @Test
    void namespaceFiltersNarrowByTypeNameHttpNameAndOwner() {
        seedThree();
        assertEquals(List.of(), namespaceIds(filter("TYPE", "EQ", "DNS_PRIVATE")));
        assertEquals(List.of("ns-a", "ns-b", "ns-c"), namespaceIds(filter("TYPE", "EQ", "HTTP")));
        assertEquals(List.of("ns-b"), namespaceIds(filter("NAME", null, "namespace-b")));
        assertEquals(List.of("ns-a", "ns-b", "ns-c"), namespaceIds(filter("NAME", "BEGINS_WITH", "namespace-")));
        assertEquals(List.of(), namespaceIds(filter("NAME", "BEGINS_WITH", "zzz")));
        assertEquals(List.of("ns-c"), namespaceIds(filter("HTTP_NAME", "EQ", "namespace-c")));
        assertEquals(List.of(), namespaceIds(filter("HTTP_NAME", "BEGINS_WITH", "zzz")));
        assertEquals(List.of("ns-a", "ns-b", "ns-c"), namespaceIds(filter("RESOURCE_OWNER", "EQ", "SELF")));
        assertEquals(List.of(), namespaceIds(filter("RESOURCE_OWNER", "EQ", "OTHER_ACCOUNTS")));
    }

    @Test
    void namespaceFilteringCanReturnAnEmptyPageWithAContinuationToken() {
        seedThree();
        NamespaceFilter filter = filter("NAME", "EQ", "namespace-b");
        ListNamespacesResponse first = client.listNamespaces(request -> request.maxResults(1).filters(filter));
        assertTrue(first.namespaces().isEmpty());
        assertNotNull(first.nextToken());
        assertEquals(List.of("ns-b"), namespaceIds(filter));
        NamespaceFilter changed = filter("NAME", "EQ", "namespace-a");
        invalid(() -> client.listNamespaces(request -> request.maxResults(1).filters(changed).nextToken(first.nextToken())));
    }

    @Test
    void namespaceFiltersAreBoundToTheTokenIncludingRepeatedOnesAndRejectUnknownNames() {
        seedThree();
        NamespaceFilter prefix = filter("NAME", "BEGINS_WITH", "namespace");
        NamespaceFilter other = filter("NAME", "BEGINS_WITH", "namespace-a");
        String token = client.listNamespaces(request -> request.maxResults(1).filters(prefix, other)).nextToken();
        assertNotNull(token);
        invalid(() -> client.listNamespaces(request -> request.filters(other).nextToken(token)));
        invalid(() -> client.listNamespaces(request -> request.filters(filter("OWNER", "EQ", "SELF"))));
        NamespaceFilter joined = NamespaceFilter.builder().name("NAME").values("namespace-a,namespace-b").build();
        NamespaceFilter split = NamespaceFilter.builder().name("NAME").values("namespace-a", "namespace-b").build();
        String joinedToken = client.listNamespaces(request -> request.maxResults(1).filters(joined)).nextToken();
        invalid(() -> client.listNamespaces(request -> request.filters(split).nextToken(joinedToken)));
        String unfiltered = client.listNamespaces(request -> request.maxResults(1)).nextToken();
        assertEquals(List.of("ns-b", "ns-c"), client.listNamespaces(request -> request.nextToken(unfiltered))
                .namespaces().stream().map(item -> item.id()).toList());
    }

    @Test
    void equivalentOperationFilterOrderCanResumeButAnEmptyValuedFilterIsDifferent() {
        seedThree();
        OperationFilter status = OperationFilter.builder().name("STATUS").values("SUCCESS", "PENDING").condition("IN").build();
        OperationFilter type = OperationFilter.builder().name("TYPE").values("CREATE_NAMESPACE").condition("EQ").build();
        String token = client.listOperations(request -> request.maxResults(1).filters(status, type)).nextToken();
        assertNotNull(token);
        OperationFilter reordered = OperationFilter.builder().name("STATUS").values("PENDING", "SUCCESS").condition("IN").build();
        assertEquals(List.of("op-b", "op-c"), client.listOperations(request -> request.filters(type, reordered).nextToken(token))
                .operations().stream().map(item -> item.id()).toList());
        String unfiltered = client.listOperations(request -> request.maxResults(1)).nextToken();
        OperationFilter empty = OperationFilter.builder().name("STATUS").values(List.of()).build();
        invalid(() -> client.listOperations(request -> request.filters(empty).nextToken(unfiltered)));
    }

    @Test
    void emptyAndFinalPagesOmitNextToken() {
        for (String action : List.of("ListNamespaces", "ListServices", "ListOperations")) {
            assertFalse(raw(action, "{\"NextToken\":\"\"}", 200).containsKey("NextToken"));
        }
        seed(ACCOUNT, REGION, "a", "ns-a", "SUCCESS");
        for (String action : ACTIONS) {
            assertFalse(raw(action, withService(action, ""), 200).containsKey("NextToken"));
        }
    }

    private Page page(ServiceDiscoveryClient sdk, String action, Integer limit, String token) {
        return page(sdk, REGION, ACCOUNT, action, limit, token);
    }

    private Page page(ServiceDiscoveryClient sdk, Region region, String account, String action, Integer limit,
                      String token) {
        return switch (action) {
            case "ListNamespaces" -> {
                ListNamespacesResponse response = sdk.listNamespaces(request -> request.maxResults(limit).nextToken(token));
                yield new Page(response.namespaces().stream().map(item -> item.id()).toList(), response.nextToken());
            }
            case "ListServices" -> {
                ListServicesResponse response = sdk.listServices(request -> request.maxResults(limit).nextToken(token));
                yield new Page(response.services().stream().map(item -> item.id()).toList(), response.nextToken());
            }
            case "ListOperations" -> {
                ListOperationsResponse response = sdk.listOperations(request -> request.maxResults(limit).nextToken(token));
                yield new Page(response.operations().stream().map(item -> item.id()).toList(), response.nextToken());
            }
            case "ListInstances" -> {
                ListInstancesResponse response = sdk.listInstances(request -> request.serviceId(instanceService(account, region))
                        .maxResults(limit).nextToken(token));
                yield new Page(response.instances().stream().map(item -> item.id()).toList(), response.nextToken());
            }
            default -> throw new IllegalArgumentException(action);
        };
    }

    /** The service holding the instances seeded for the account in the Region: the first service seeded there. */
    private String instanceService(String account, Region region) {
        return instanceServices.get(account + "/" + region.id());
    }

    private void invalid(Runnable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call::run);
        assertEquals(400, error.statusCode());
        assertEquals("InvalidInput", error.awsErrorDetails().errorCode());
    }

    /** A request body with the members, naming the service whose instances ListInstances lists. */
    private String withService(String action, String members) {
        String service = action.equals("ListInstances") ? "\"ServiceId\":\"" + instanceService(ACCOUNT, REGION) + "\"" : "";
        return "{" + service + (service.isEmpty() || members.isEmpty() ? "" : ",") + members + "}";
    }

    private Map<String, Object> raw(String action, String body, int status) {
        Map<String, Object> response = given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Route53AutoNaming_v20170314." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/us-east-1/servicediscovery/aws4_request")
                .body(body).when().post("/").then().statusCode(status).extract().jsonPath().getMap("");
        if (status == 400) {
            assertEquals("InvalidInput", response.get("__type"));
        }
        return response;
    }

    private void seedThree() {
        seed(ACCOUNT, REGION, "a", "ns-a", "PENDING");
        seed(ACCOUNT, REGION, "b", "ns-b", "SUCCESS");
        seed(ACCOUNT, REGION, "c", "ns-b", "SUCCESS");
    }

    private void seed(String account, Region region, String suffix, String serviceNamespace, String status) {
        Namespace namespace = new Namespace();
        namespace.setId("ns-" + suffix);
        namespace.setName("namespace-" + suffix);
        namespace.setArn("arn:aws:servicediscovery:" + region.id() + ":" + account + ":namespace/" + namespace.getId());
        namespace.setType("HTTP");
        namespace.setRegion(region.id());
        namespace.setCreateDate(Instant.EPOCH);
        namespaces.putForAccount(account, namespace.getId(), namespace);
        Service service = new Service();
        service.setId("srv-" + suffix);
        service.setName("service-" + suffix);
        service.setArn("arn:aws:servicediscovery:" + region.id() + ":" + account + ":service/" + service.getId());
        service.setNamespaceId(serviceNamespace);
        service.setType("HTTP");
        service.setRegion(region.id());
        service.setCreateDate(Instant.EPOCH);
        services.putForAccount(account, service.getId(), service);
        Operation operation = new Operation();
        operation.setId("op-" + suffix);
        operation.setType("CREATE_NAMESPACE");
        operation.setStatus(status);
        operation.setRegion(region.id());
        operation.setCreateDate(Instant.EPOCH);
        operation.setUpdateDate(Instant.EPOCH);
        operation.getTargets().put("NAMESPACE", namespace.getId());
        operations.putForAccount(account, operation.getId(), operation);
        String owner = instanceServices.computeIfAbsent(account + "/" + region.id(), key -> service.getId());
        Instance instance = new Instance();
        instance.setInstanceId("i-" + suffix);
        instance.setServiceId(owner);
        instance.getAttributes().put("AWS_INSTANCE_IPV4", "10.0.0.1");
        instances.putForAccount(account, owner + "/" + instance.getInstanceId(), instance);
        created.add(new StoredResources(account, namespace.getId(), service.getId(), operation.getId(),
                owner + "/" + instance.getInstanceId()));
    }

    private NamespaceFilter filter(String name, String condition, String value) {
        return NamespaceFilter.builder().name(name).condition(condition).values(value).build();
    }

    private List<String> namespaceIds(NamespaceFilter filter) {
        return client.listNamespacesPaginator(request -> request.maxResults(1).filters(filter)).stream()
                .flatMap(response -> response.namespaces().stream()).map(item -> item.id()).toList();
    }

    private ServiceDiscoveryClient client(String account, Region region) {
        return ServiceDiscoveryClient.builder().endpointOverride(endpoint).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test"))).build();
    }

    private String prefix(String action) {
        return switch (action) {
            case "ListNamespaces" -> "ns-";
            case "ListServices" -> "srv-";
            case "ListOperations" -> "op-";
            case "ListInstances" -> "i-";
            default -> throw new IllegalArgumentException(action);
        };
    }

    private record Page(List<String> ids, String token) {}
    private record StoredResources(String account, String namespace, String service, String operation,
                                   String instance) {}
}
