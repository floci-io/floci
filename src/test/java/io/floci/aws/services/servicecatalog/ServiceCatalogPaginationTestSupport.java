package io.floci.aws.services.servicecatalog;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.VersionedRegionKeys;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.servicecatalog.ServiceCatalogClient;
import software.amazon.awssdk.services.servicecatalog.model.DescribePortfolioSharesResponse;
import software.amazon.awssdk.services.servicecatalog.model.PortfolioShareDetail;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What the two paged Service Catalog listings need around their assertions: the store files each operation
 * writes through, wiped for both accounts after every test, the SDK client built the way the repository
 * builds them, and the two checks each rejection case repeats. The portfolio-share classes also share
 * how they create a portfolio and read the principals off a page of shares.
 */
abstract class ServiceCatalogPaginationTestSupport {

    protected static final String ACCOUNT = "741660500001";
    protected static final String OTHER_ACCOUNT = "741660500002";
    protected static final Region REGION = Region.US_EAST_1;

    @Inject
    protected StorageFactory storageFactory;

    @TestHTTPResource
    protected URI endpoint;

    protected final List<AccountAwareStorageBackend<ObjectNode>> stores = new ArrayList<>();
    protected ServiceCatalogClient client;

    /** The key a record of {@link #REGION} has in the live versioned dataset that {@link #stores} opens. */
    protected static String regional(String key) {
        return VersionedRegionKeys.INSTANCE.prefix(REGION.id()) + key;
    }

    /** The store files the listing under test writes, named as {@code servicecatalog-<name>.json}. */
    protected abstract List<String> storeNames();

    @BeforeEach
    void openStores() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        for (String name : storeNames()) {
            stores.add(storageFactory.createRegional("servicecatalog", "servicecatalog-" + name + ".json",
                    new TypeReference<Map<String, ObjectNode>>() {}, WriteProfile.DEFAULT, REGION.id()));
        }
        client = client(ACCOUNT, REGION);
    }

    @AfterEach
    void clearStores() {
        client.close();
        for (AccountAwareStorageBackend<ObjectNode> store : stores) {
            for (String account : List.of(ACCOUNT, OTHER_ACCOUNT)) {
                store.keysForAccount(account).forEach(key -> store.deleteForAccount(account, key));
            }
        }
        stores.clear();
    }

    protected ServiceCatalogClient client(String account, Region region) {
        return AwsTestClients.create(ServiceCatalogClient.builder(), account, region, endpoint);
    }

    protected String portfolio(String displayName) {
        return client.createPortfolio(request -> request.displayName(displayName).providerName("test"))
                .portfolioDetail().id();
    }

    protected List<String> principals(DescribePortfolioSharesResponse response) {
        return response.portfolioShareDetails().stream().map(PortfolioShareDetail::principalId).toList();
    }

    protected void invalid(Runnable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call::run);
        assertEquals(400, error.statusCode());
        assertEquals("InvalidParametersException", error.awsErrorDetails().errorCode());
    }

    /** One raw request, for the page fields the SDK builders refuse to send in the shapes at issue. */
    protected Map<String, Object> raw(String action, String body, int status) {
        Map<String, Object> response = given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWS242ServiceCatalogService." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/servicecatalog/aws4_request")
                .body(body).when().post("/").then().statusCode(status).extract().jsonPath().getMap("");
        if (status == 400) {
            assertEquals("InvalidParametersException", response.get("__type"));
        }
        return response;
    }
}
