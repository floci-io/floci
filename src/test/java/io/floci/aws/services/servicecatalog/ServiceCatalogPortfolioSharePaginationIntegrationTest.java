package io.floci.aws.services.servicecatalog;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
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
import software.amazon.awssdk.services.servicecatalog.ServiceCatalogClient;
import software.amazon.awssdk.services.servicecatalog.model.DescribePortfolioSharesResponse;
import software.amazon.awssdk.services.servicecatalog.model.PortfolioShareDetail;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pagination of {@code DescribePortfolioShares}, which the emulator documented as not paginating at
 * all: {@code PageSize} and {@code PageToken} were read by nobody, so every share of a portfolio came
 * back in one response with no {@code NextPageToken} and the SDK's paginator returned that single
 * oversized page.
 *
 * <p>The bounds come from the modeled shape rather than from the emulator: {@code PageSize} is
 * {@code PageSizeMax100} (0 to 100) and {@code PageToken} is a string of at most 2024 characters, with
 * {@code InvalidParametersException} as the operation's only page-related error. A size of zero means
 * "no size given", exactly as it does for {@code ListPortfolios} in this service.
 */
@QuarkusTest
class ServiceCatalogPortfolioSharePaginationIntegrationTest {

    private static final String ACCOUNT = "741660500011";
    private static final String OTHER_ACCOUNT = "741660500012";
    private static final Region REGION = Region.US_EAST_1;

    @Inject
    StorageFactory storageFactory;

    @TestHTTPResource
    URI endpoint;

    private final List<AccountAwareStorageBackend<ObjectNode>> stores = new ArrayList<>();
    private ServiceCatalogClient client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        for (String name : List.of("portfolios", "shares")) {
            stores.add(storageFactory.create("servicecatalog", "servicecatalog-" + name + ".json",
                    new TypeReference<Map<String, ObjectNode>>() {}));
        }
        client = client(ACCOUNT, REGION);
    }

    @AfterEach
    void cleanUp() {
        client.close();
        for (AccountAwareStorageBackend<ObjectNode> store : stores) {
            for (String account : List.of(ACCOUNT, OTHER_ACCOUNT)) {
                store.keysForAccount(account).forEach(key -> store.deleteForAccount(account, key));
            }
        }
    }

    @Test
    void pageSizeCutsTheSharesAndItsTokenResumesTheRest() {
        String portfolioId = portfolio("shares-page");
        List<String> all = share(portfolioId, 3);
        DescribePortfolioSharesResponse first = client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).type("ACCOUNT").pageSize(2));
        assertEquals(all.subList(0, 2), principals(first));
        assertNotNull(first.nextPageToken());
        DescribePortfolioSharesResponse last = client.describePortfolioShares(request -> request
                .portfolioId(portfolioId).type("ACCOUNT").pageSize(2).pageToken(first.nextPageToken()));
        assertEquals(all.subList(2, 3), principals(last));
        assertNull(last.nextPageToken());
    }

    /** A caller's normal route through a listing: the SDK paginator has to terminate once every share appeared. */
    @Test
    void sdkPaginatorWalksEveryShareExactlyOnce() {
        String portfolioId = portfolio("shares-paginator");
        List<String> all = share(portfolioId, 3);
        List<String> walked = client.describePortfolioSharesPaginator(
                        request -> request.portfolioId(portfolioId).pageSize(1)).stream()
                .flatMap(response -> response.portfolioShareDetails().stream())
                .map(PortfolioShareDetail::principalId).toList();
        assertEquals(all, walked);
    }

    @Test
    void omittedAndZeroPageSizesReturnEveryShareWithoutAToken() {
        String portfolioId = portfolio("shares-default");
        List<String> all = share(portfolioId, 3);
        for (Integer size : new Integer[] {null, 0}) {
            DescribePortfolioSharesResponse page = client.describePortfolioShares(
                    request -> request.portfolioId(portfolioId).pageSize(size));
            assertEquals(all, principals(page));
            assertNull(page.nextPageToken());
        }
    }

    /** The {@code Type} filter narrows the list before it is cut, so a page never counts filtered-out shares. */
    @Test
    void pageSizePagesOnlyTheSharesTheTypeFilterKeeps() {
        String portfolioId = portfolio("shares-type-filter");
        client.createPortfolioShare(request -> request.portfolioId(portfolioId).accountId("222222222201"));
        client.createPortfolioShare(request -> request.portfolioId(portfolioId).accountId("222222222202"));
        client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-root")));

        DescribePortfolioSharesResponse units = client.describePortfolioShares(request -> request
                .portfolioId(portfolioId).type("ORGANIZATIONAL_UNIT").pageSize(1));
        assertEquals(List.of("ou-root"), principals(units));
        assertNull(units.nextPageToken());

        DescribePortfolioSharesResponse accounts = client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).type("ACCOUNT").pageSize(1));
        assertEquals(List.of("222222222201"), principals(accounts));
        assertNotNull(accounts.nextPageToken());
    }

    /** One id can sit under two share types here, so a cursor made of the principal alone drops the second. */
    @Test
    void onePrincipalSharedUnderTwoTypesStillWalksBoth() {
        String portfolioId = portfolio("shares-one-principal");
        client.createPortfolioShare(request -> request.portfolioId(portfolioId).accountId("222222222201"));
        client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("222222222201")));

        List<String> walked = client.describePortfolioSharesPaginator(
                        request -> request.portfolioId(portfolioId).pageSize(1)).stream()
                .flatMap(response -> response.portfolioShareDetails().stream())
                .map(detail -> detail.type().toString() + ":" + detail.principalId()).toList();
        assertEquals(List.of("ACCOUNT:222222222201", "ORGANIZATIONAL_UNIT:222222222201"), walked);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 101})
    void pageSizesOutsideTheModeledRangeAreRejected(int size) {
        String portfolioId = portfolio("shares-size");
        share(portfolioId, 2);
        invalid(() -> client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).pageSize(size)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"4294967297", "1.5", "\"1\"", "{}", "[]"})
    void malformedPageSizesAreRejectedBeforeCoercion(String value) {
        raw("{\"PortfolioId\":\"" + portfolio("shares-bad-size") + "\",\"PageSize\":" + value + "}", 400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"%%%%\"", "17", "{}", "[]"})
    void malformedPageTokensAreRejected(String value) {
        raw("{\"PortfolioId\":\"" + portfolio("shares-bad-token") + "\",\"PageToken\":" + value + "}", 400);
    }

    /** Each token names the portfolio whose shares it walks, so a sibling listing cannot consume it. */
    @Test
    void tokensAreScopedToThePortfolioThatMintedThem() {
        String first = portfolio("shares-token-a");
        String second = portfolio("shares-token-b");
        share(first, 2);
        share(second, 2);
        String token = client.describePortfolioShares(
                request -> request.portfolioId(first).pageSize(1)).nextPageToken();
        assertNotNull(token);
        invalid(() -> client.describePortfolioShares(
                request -> request.portfolioId(second).pageSize(1).pageToken(token)));
    }

    /** A token is a position in one filtered listing, so it cannot be read back under another filter. */
    @Test
    void tokensCarryTheTypeFilterThatMintedThem() {
        String portfolioId = portfolio("shares-token-type");
        client.createPortfolioShare(request -> request.portfolioId(portfolioId).accountId("222222222201"));
        client.createPortfolioShare(request -> request.portfolioId(portfolioId).accountId("222222222202"));
        client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-root")));

        String token = client.describePortfolioShares(request -> request
                .portfolioId(portfolioId).type("ACCOUNT").pageSize(1)).nextPageToken();
        assertNotNull(token);
        invalid(() -> client.describePortfolioShares(request -> request
                .portfolioId(portfolioId).pageSize(1).pageToken(token)));
        invalid(() -> client.describePortfolioShares(request -> request
                .portfolioId(portfolioId).type("ORGANIZATIONAL_UNIT").pageSize(1).pageToken(token)));

        DescribePortfolioSharesResponse resumed = client.describePortfolioShares(request -> request
                .portfolioId(portfolioId).type("ACCOUNT").pageSize(2).pageToken(token));
        assertEquals(List.of("222222222202"), principals(resumed));
    }

    @Test
    void tokensLongerThanTheModeledMaximumAreRejected() {
        String portfolioId = portfolio("shares-long-token");
        share(portfolioId, 2);
        String token = client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).pageSize(1)).nextPageToken();
        assertNotNull(token);
        String cursor = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        String oversized = Base64.getUrlEncoder().withoutPadding()
                .encodeToString((cursor + "x".repeat(2024)).getBytes(StandardCharsets.UTF_8));
        assertTrue(oversized.length() > 2024);
        invalid(() -> client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).pageToken(oversized)));
    }

    /** A token is a position in the listing, not a promise about one row: a deleted share is simply gone. */
    @Test
    void aTokenResumesCorrectlyAfterTheShareItPointedAtWasDeleted() {
        String portfolioId = portfolio("shares-resume");
        List<String> all = share(portfolioId, 3);
        DescribePortfolioSharesResponse first = client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).pageSize(1));
        assertEquals(List.of(all.getFirst()), principals(first));
        client.deletePortfolioShare(request -> request.portfolioId(portfolioId).accountId(all.getFirst()));
        DescribePortfolioSharesResponse rest = client.describePortfolioShares(request -> request
                .portfolioId(portfolioId).pageSize(2).pageToken(first.nextPageToken()));
        assertEquals(all.subList(1, 3), principals(rest));
        assertNull(rest.nextPageToken());
    }

    @Test
    void aSinglePageCarriesNoTokenAndAnEmptyTokenReadsAsTheFirstPage() {
        String portfolioId = portfolio("shares-single");
        share(portfolioId, 1);
        String empty = portfolio("shares-none");
        for (String body : List.of("{\"PortfolioId\":\"" + portfolioId + "\"}",
                "{\"PortfolioId\":\"" + portfolioId + "\",\"PageToken\":null}",
                "{\"PortfolioId\":\"" + portfolioId + "\",\"PageToken\":\"\"}",
                "{\"PortfolioId\":\"" + empty + "\"}")) {
            Map<String, Object> response = raw(body, 200);
            assertFalse(response.containsKey("NextPageToken"));
        }
        assertEquals(1, ((List<?>) raw("{\"PortfolioId\":\"" + portfolioId + "\"}", 200)
                .get("PortfolioShareDetails")).size());
        assertTrue(((List<?>) raw("{\"PortfolioId\":\"" + empty + "\"}", 200)
                .get("PortfolioShareDetails")).isEmpty());
    }

    private String portfolio(String displayName) {
        return client.createPortfolio(request -> request.displayName(displayName).providerName("test"))
                .portfolioDetail().id();
    }

    /**
     * Shares a portfolio with {@code count} twelve-digit accounts and returns them in the order the
     * listing must produce, which is the order of the {@code ACCOUNT:<principal>} cursor each one carries.
     */
    private List<String> share(String portfolioId, int count) {
        List<String> principals = new ArrayList<>();
        for (int index = 1; index <= count; index++) {
            String principal = "2222222222%02d".formatted(index);
            client.createPortfolioShare(request -> request.portfolioId(portfolioId).accountId(principal));
            principals.add(principal);
        }
        return principals.stream().sorted().toList();
    }

    private List<String> principals(DescribePortfolioSharesResponse response) {
        return response.portfolioShareDetails().stream().map(PortfolioShareDetail::principalId).toList();
    }

    private void invalid(Runnable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call::run);
        assertEquals(400, error.statusCode());
        assertEquals("InvalidParametersException", error.awsErrorDetails().errorCode());
    }

    private Map<String, Object> raw(String body, int status) {
        Map<String, Object> response = given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWS242ServiceCatalogService.DescribePortfolioShares")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/servicecatalog/aws4_request")
                .body(body).when().post("/").then().statusCode(status).extract().jsonPath().getMap("");
        if (status == 400) {
            assertEquals("InvalidParametersException", response.get("__type"));
        }
        return response;
    }

    private ServiceCatalogClient client(String account, Region region) {
        return ServiceCatalogClient.builder().endpointOverride(endpoint).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(account, "test"))).build();
    }
}
