package io.floci.aws.services.globalaccelerator;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.globalaccelerator.model.Accelerator;
import io.floci.aws.services.globalaccelerator.model.EndpointGroup;
import io.floci.aws.services.globalaccelerator.model.Listener;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.globalaccelerator.GlobalAcceleratorClient;
import software.amazon.awssdk.services.globalaccelerator.model.InvalidArgumentException;
import software.amazon.awssdk.services.globalaccelerator.model.InvalidNextTokenException;
import software.amazon.awssdk.services.globalaccelerator.model.ListAcceleratorsResponse;
import software.amazon.awssdk.services.globalaccelerator.model.ListEndpointGroupsResponse;
import software.amazon.awssdk.services.globalaccelerator.model.ListListenersResponse;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class GlobalAcceleratorPaginationIntegrationTest {

    private static final String ACCOUNT = "741649500001";
    private static final String OTHER_ACCOUNT = "741649500002";
    private static final Region REGION = Region.US_WEST_2;
    /** AWS allows one endpoint group per Region on a listener, so a paged listing needs several. */
    private static final List<String> ENDPOINT_GROUP_REGIONS = List.of("us-west-2", "eu-central-1",
            "ap-southeast-1");

    @Inject
    StorageFactory storageFactory;

    private AccountAwareStorageBackend<Accelerator> accelerators;
    private AccountAwareStorageBackend<Listener> listeners;
    private AccountAwareStorageBackend<EndpointGroup> endpointGroups;
    private final List<SeededResource> seeded = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        accelerators = storageFactory.create("globalaccelerator", "globalaccelerator-accelerators.json",
                new TypeReference<Map<String, Accelerator>>() {});
        listeners = storageFactory.create("globalaccelerator", "globalaccelerator-listeners.json",
                new TypeReference<Map<String, Listener>>() {});
        endpointGroups = storageFactory.create("globalaccelerator", "globalaccelerator-endpoint-groups.json",
                new TypeReference<Map<String, EndpointGroup>>() {});
    }

    @AfterEach
    void cleanUp() {
        seeded.forEach(item -> {
            listeners.deleteForAccount(item.account(), item.arn());
            endpointGroups.deleteForAccount(item.account(), item.arn());
            accelerators.deleteForAccount(item.account(), item.arn());
        });
    }

    @Test
    void sdkPagesTheCallingAccountsGlobalAcceleratorsAcrossSigningRegions() {
        List<String> arns = seed(ACCOUNT, 3).stream().sorted().toList();
        List<String> foreignArns = seed(OTHER_ACCOUNT, 1);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION);
                GlobalAcceleratorClient otherRegion = client(ACCOUNT, Region.US_EAST_1);
                GlobalAcceleratorClient otherAccount = client(OTHER_ACCOUNT, REGION)) {
            ListAcceleratorsResponse first = client.listAccelerators(request -> request.maxResults(1));
            assertEquals(List.of(arns.get(0)), first.accelerators().stream()
                    .map(accelerator -> accelerator.acceleratorArn()).toList());
            assertNotNull(first.nextToken());
            ListAcceleratorsResponse second = otherRegion.listAccelerators(request -> request
                    .maxResults(1).nextToken(first.nextToken()));
            assertEquals(List.of(arns.get(1)), second.accelerators().stream()
                    .map(accelerator -> accelerator.acceleratorArn()).toList());
            assertNotNull(second.nextToken());
            ListAcceleratorsResponse last = client.listAccelerators(request -> request
                    .maxResults(1).nextToken(second.nextToken()));
            assertEquals(List.of(arns.get(2)), last.accelerators().stream()
                    .map(accelerator -> accelerator.acceleratorArn()).toList());
            assertNull(last.nextToken());
            assertEquals(arns, client.listAcceleratorsPaginator(request -> request.maxResults(2))
                    .accelerators().stream().map(accelerator -> accelerator.acceleratorArn()).toList());
            assertEquals(foreignArns, otherAccount.listAccelerators(request -> {}).accelerators().stream()
                    .map(accelerator -> accelerator.acceleratorArn()).toList());
        }
    }

    @Test
    void sdkUsesTheDocumentedTenItemDefaultAndAcceptsTheHundredItemMaximum() {
        seed(ACCOUNT, 11);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            ListAcceleratorsResponse first = client.listAccelerators(request -> {});
            assertEquals(10, first.accelerators().size());
            assertNotNull(first.nextToken());
            ListAcceleratorsResponse last = client.listAccelerators(request -> request.nextToken(first.nextToken()));
            assertEquals(1, last.accelerators().size());
            assertNull(last.nextToken());
            assertEquals(11, client.listAccelerators(request -> request.maxResults(100)).accelerators().size());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void sdkRejectsPageSizesOutsideTheDocumentedRange(int maxResults) {
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            InvalidArgumentException failure = assertThrows(InvalidArgumentException.class,
                    () -> client.listAccelerators(request -> request.maxResults(maxResults)));
            assertEquals(400, failure.statusCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-token", "%%%%"})
    void sdkRejectsMalformedContinuationTokens(String token) {
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            InvalidNextTokenException failure = assertThrows(InvalidNextTokenException.class,
                    () -> client.listAccelerators(request -> request.nextToken(token)));
            assertEquals(400, failure.statusCode());
        }
    }

    @Test
    void sdkRejectsTokensLongerThanTheDocumentedMaximum() {
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            InvalidNextTokenException failure = assertThrows(InvalidNextTokenException.class,
                    () -> client.listAccelerators(request -> request.nextToken("x".repeat(256))));
            assertEquals(400, failure.statusCode());
        }
    }

    @Test
    void sdkDoesNotAcceptAnotherAccountsContinuationToken() {
        seed(ACCOUNT, 3);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION);
                GlobalAcceleratorClient otherAccount = client(OTHER_ACCOUNT, REGION)) {
            String token = client.listAccelerators(request -> request.maxResults(1)).nextToken();
            assertNotNull(token);
            assertEquals(400, assertThrows(InvalidNextTokenException.class,
                    () -> otherAccount.listAccelerators(request -> request.nextToken(token))).statusCode());
        }
    }

    @Test
    void sdkReturnsAnEmptyPageWithoutAToken() {
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            ListAcceleratorsResponse response = client.listAccelerators(request -> request.maxResults(100));
            assertTrue(response.accelerators().isEmpty());
            assertNull(response.nextToken());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"MaxResults\":4294967297}", "{\"MaxResults\":1.5}",
            "{\"MaxResults\":\"1\"}"})
    void httpRejectsMalformedPageSizes(String body) {
        given().header("X-Amz-Target", "GlobalAccelerator_V20180706.ListAccelerators")
                .contentType("application/x-amz-json-1.1").body(body)
                .post("/").then().statusCode(400)
                .body("__type", equalTo("InvalidArgumentException"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"NextToken\":{}}", "{\"NextToken\":[]}"})
    void httpRejectsMalformedTokenFields(String body) {
        given().header("X-Amz-Target", "GlobalAccelerator_V20180706.ListAccelerators")
                .contentType("application/x-amz-json-1.1").body(body)
                .post("/").then().statusCode(400)
                .body("__type", equalTo("InvalidNextTokenException"));
    }

    /**
     * The malformed page sizes travel with a parent ARN under the account that seeded it: without a
     * parent the missing ARN raises the same {@code InvalidArgumentException} on its own, and a caller
     * that cannot name the seeded parent fails on that instead, so only the type guard itself is left to
     * make these requests fail.
     */
    @ParameterizedTest
    @ValueSource(strings = {"ListListeners", "ListEndpointGroups"})
    void httpRejectsMalformedPageSizesOnTheChildListings(String action) {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 1).get(0);
        String parent = "ListListeners".equals(action)
                ? "{\"AcceleratorArn\":\"" + acceleratorArn + "\","
                : "{\"ListenerArn\":\"" + listenerArn + "\",";
        for (String body : List.of(parent + "\"MaxResults\":4294967297}", parent + "\"MaxResults\":1.5}",
                parent + "\"MaxResults\":\"1\"}")) {
            given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                            + "/20260215/" + REGION.id() + "/globalaccelerator/aws4_request")
                    .header("X-Amz-Target", "GlobalAccelerator_V20180706." + action)
                    .contentType("application/x-amz-json-1.1").body(body)
                    .post("/").then().statusCode(400)
                    .body("__type", equalTo("InvalidArgumentException"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListListeners", "ListEndpointGroups"})
    void httpRejectsMalformedTokenFieldsOnTheChildListings(String action) {
        for (String body : List.of("{\"NextToken\":{}}", "{\"NextToken\":[]}")) {
            given().header("X-Amz-Target", "GlobalAccelerator_V20180706." + action)
                    .contentType("application/x-amz-json-1.1").body(body)
                    .post("/").then().statusCode(400)
                    .body("__type", equalTo("InvalidNextTokenException"));
        }
    }

    @Test
    void sdkPagesTheListenersOfOneAccelerator() {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        List<String> arns = seedListeners(ACCOUNT, acceleratorArn, 3).stream().sorted().toList();
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            ListListenersResponse first = client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(1));
            assertEquals(List.of(arns.get(0)),
                    first.listeners().stream().map(listener -> listener.listenerArn()).toList());
            assertNotNull(first.nextToken());
            ListListenersResponse second = client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(1).nextToken(first.nextToken()));
            assertEquals(List.of(arns.get(1)),
                    second.listeners().stream().map(listener -> listener.listenerArn()).toList());
            assertNotNull(second.nextToken());
            ListListenersResponse last = client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(1).nextToken(second.nextToken()));
            assertEquals(List.of(arns.get(2)),
                    last.listeners().stream().map(listener -> listener.listenerArn()).toList());
            assertNull(last.nextToken());
            assertEquals(arns, client.listListenersPaginator(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(2)).listeners()
                    .stream().map(listener -> listener.listenerArn()).toList());
        }
    }

    @Test
    void sdkPagesTheEndpointGroupsOfOneListener() {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 1).get(0);
        List<String> arns = seedEndpointGroups(ACCOUNT, listenerArn, 3).stream().sorted().toList();
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            ListEndpointGroupsResponse first = client.listEndpointGroups(request -> request
                    .listenerArn(listenerArn).maxResults(2));
            assertEquals(arns.subList(0, 2), first.endpointGroups().stream()
                    .map(group -> group.endpointGroupArn()).toList());
            assertNotNull(first.nextToken());
            ListEndpointGroupsResponse last = client.listEndpointGroups(request -> request
                    .listenerArn(listenerArn).nextToken(first.nextToken()));
            assertEquals(List.of(arns.get(2)), last.endpointGroups().stream()
                    .map(group -> group.endpointGroupArn()).toList());
            assertNull(last.nextToken());
        }
    }

    @Test
    void sdkUsesTheDocumentedTenItemDefaultWhenListingListeners() {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        seedListeners(ACCOUNT, acceleratorArn, 11);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            ListListenersResponse first = client.listListeners(request -> request.acceleratorArn(acceleratorArn));
            assertEquals(10, first.listeners().size());
            assertNotNull(first.nextToken());
            ListListenersResponse last = client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).nextToken(first.nextToken()));
            assertEquals(1, last.listeners().size());
            assertNull(last.nextToken());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void sdkRejectsChildListingPageSizesOutsideTheDocumentedRange(int maxResults) {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 1).get(0);
        seedEndpointGroups(ACCOUNT, listenerArn, 1);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            assertEquals(400, assertThrows(InvalidArgumentException.class, () -> client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(maxResults))).statusCode());
            assertEquals(400, assertThrows(InvalidArgumentException.class, () -> client.listEndpointGroups(
                    request -> request.listenerArn(listenerArn).maxResults(maxResults))).statusCode());
        }
    }

    @Test
    void sdkRefusesContinuationTokensMintedForAnotherParent() {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        String otherAcceleratorArn = seed(ACCOUNT, 1).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 3).get(0);
        String otherListenerArn = seedListeners(ACCOUNT, otherAcceleratorArn, 3).get(0);
        seedEndpointGroups(ACCOUNT, listenerArn, 3);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            String listenerToken = client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(1)).nextToken();
            assertNotNull(listenerToken);
            assertEquals(400, assertThrows(InvalidNextTokenException.class, () -> client.listListeners(
                    request -> request.acceleratorArn(otherAcceleratorArn).maxResults(1)
                            .nextToken(listenerToken))).statusCode());

            String groupToken = client.listEndpointGroups(request -> request
                    .listenerArn(listenerArn).maxResults(1)).nextToken();
            assertNotNull(groupToken);
            assertEquals(400, assertThrows(InvalidNextTokenException.class, () -> client.listEndpointGroups(
                    request -> request.listenerArn(otherListenerArn).maxResults(1)
                            .nextToken(groupToken))).statusCode());
        }
    }

    @Test
    void sdkRejectsChildTokensLongerThanTheDocumentedMaximum() {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 1).get(0);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            assertEquals(400, assertThrows(InvalidNextTokenException.class, () -> client.listListeners(
                    request -> request.acceleratorArn(acceleratorArn).nextToken("x".repeat(256)))).statusCode());
            assertEquals(400, assertThrows(InvalidNextTokenException.class, () -> client.listEndpointGroups(
                    request -> request.listenerArn(listenerArn).nextToken("x".repeat(256)))).statusCode());
        }
    }

    /**
     * The model bounds a {@code NextToken} only by length, with no minimum, and {@code ListAccelerators}
     * has always read the empty string as the first page; the child listings inherit that contract, so an
     * empty saved cursor restarts a walk instead of failing it.
     */
    @Test
    void sdkReadsAnEmptyTokenAsTheFirstPage() {
        String acceleratorArn = seed(ACCOUNT, 3).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 3).get(0);
        seedEndpointGroups(ACCOUNT, listenerArn, 3);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            assertEquals(1, client.listAccelerators(request -> request
                    .maxResults(1).nextToken("")).accelerators().size());
            assertEquals(1, client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(1).nextToken("")).listeners().size());
            assertEquals(1, client.listEndpointGroups(request -> request
                    .listenerArn(listenerArn).maxResults(1).nextToken("")).endpointGroups().size());
        }
    }

    /** The listing must never mint a token so long that its own caller is refused for using it. */
    @Test
    void sdkMintsChildTokensInsideTheDocumentedMaximum() {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 11).get(0);
        seedEndpointGroups(ACCOUNT, listenerArn, 11);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            assertTrue(client.listListeners(request -> request
                    .acceleratorArn(acceleratorArn).maxResults(1)).nextToken().length() <= 255);
            assertTrue(client.listEndpointGroups(request -> request
                    .listenerArn(listenerArn).maxResults(1)).nextToken().length() <= 255);
        }
    }

    @Test
    void sdkReturnsAnEmptyChildPageWithoutAToken() {
        String acceleratorArn = seed(ACCOUNT, 1).get(0);
        String listenerArn = seedListeners(ACCOUNT, acceleratorArn, 1).get(0);
        try (GlobalAcceleratorClient client = client(ACCOUNT, REGION)) {
            ListListenersResponse page = client.listListeners(request -> request
                    .acceleratorArn(seed(ACCOUNT, 1).get(0)));
            assertTrue(page.listeners().isEmpty());
            assertNull(page.nextToken());
            ListEndpointGroupsResponse groups = client.listEndpointGroups(request -> request
                    .listenerArn(listenerArn));
            assertTrue(groups.endpointGroups().isEmpty());
            assertNull(groups.nextToken());
        }
    }

    private List<String> seed(String account, int count) {
        List<String> arns = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String id = UUID.randomUUID().toString();
            String arn = AwsArnUtils.Arn.global(AwsRegions.partitionFor(REGION.id()), "globalaccelerator",
                    account, "accelerator/" + id).toString();
            Accelerator accelerator = new Accelerator();
            accelerator.setAcceleratorArn(arn);
            accelerator.setName("page-" + id);
            accelerator.setIpAddressType("IPV4");
            accelerator.setEnabled(true);
            accelerator.setStatus("DEPLOYED");
            accelerator.setCreatedTime(Instant.now().getEpochSecond());
            accelerator.setLastModifiedTime(accelerator.getCreatedTime());
            accelerators.putForAccount(account, arn, accelerator);
            seeded.add(new SeededResource(account, arn));
            arns.add(arn);
        }
        return arns;
    }

    /**
     * Children are seeded rather than created, the way the accelerators above are: the listing is what
     * is under test, and a listener ARN is only ever its accelerator's ARN plus the segment the service
     * appends, which is what scopes a listing to one parent.
     */
    private List<String> seedListeners(String account, String acceleratorArn, int count) {
        List<String> arns = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String arn = acceleratorArn + "/listener/" + UUID.randomUUID();
            Listener listener = new Listener();
            listener.setListenerArn(arn);
            listener.setProtocol("TCP");
            listener.setClientAffinity("NONE");
            listeners.putForAccount(account, arn, listener);
            seeded.add(new SeededResource(account, arn));
            arns.add(arn);
        }
        return arns;
    }

    private List<String> seedEndpointGroups(String account, String listenerArn, int count) {
        List<String> arns = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String arn = listenerArn + "/endpoint-group/" + UUID.randomUUID();
            EndpointGroup group = new EndpointGroup();
            group.setEndpointGroupArn(arn);
            group.setEndpointGroupRegion(ENDPOINT_GROUP_REGIONS.get(index % ENDPOINT_GROUP_REGIONS.size()));
            group.setTrafficDialPercentage(100.0f);
            group.setHealthCheckPort(80);
            group.setHealthCheckProtocol("TCP");
            group.setHealthCheckPath("/");
            group.setHealthCheckIntervalSeconds(30);
            group.setThresholdCount(3);
            endpointGroups.putForAccount(account, arn, group);
            seeded.add(new SeededResource(account, arn));
            arns.add(arn);
        }
        return arns;
    }

    private static GlobalAcceleratorClient client(String account, Region region) {
        return GlobalAcceleratorClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .build();
    }

    private record SeededResource(String account, String arn) {}
}
