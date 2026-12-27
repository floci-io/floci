package io.floci.aws.services.marketplace;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class MarketplaceDiscoveryIntegrationTest {
    @Inject
    StorageFactory storageFactory;

    @Inject
    ObjectMapper mapper;

    private AccountAwareStorageBackend<JsonNode> entities;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        entities = storageFactory.create("marketplace", "marketplace-entities.json",
                new TypeReference<Map<String, JsonNode>>() {});
        entities.clear();
    }

    @Test
    void storedCatalogProductIsDiscoverableThroughBuyerApis() {
        String productId = createProduct("Discovery product");

        given().contentType("application/json").header("Authorization", auth())
                .body("{\"productId\":\"" + productId + "\"}")
                .post("/2026-02-05/getProduct").then().statusCode(200)
                .body("productId", equalTo(productId)).body("productName", equalTo("Discovery product"));
        given().contentType("application/json").header("Authorization", auth())
                .body("{\"listingId\":\"" + productId + "\"}")
                .post("/2026-02-05/getListing").then().statusCode(200)
                .body("listingId", equalTo(productId)).body("publisher.displayName", notNullValue());
        given().contentType("application/json").header("Authorization", auth())
                .body("{\"searchText\":\"Discovery product\"}")
                .post("/2026-02-05/searchListings").then().statusCode(200)
                .body("totalResults", greaterThanOrEqualTo(1));
    }

    @Test
    void batchAttributeAndPrincipalOfferOperationsAreServed() {
        String productId = createProduct("Discovery product");

        given().contentType("application/json").header("Authorization", auth())
                .body("{\"requests\":[{\"productId\":\"" + productId + "\"},{\"productId\":\"gone\"}]}")
                .post("/2026-02-05/batchGetProduct").then().statusCode(200)
                .body("products[0].productId", equalTo(productId)).body("errors[0].identifier", equalTo("gone"));
        given().contentType("application/json").header("Authorization", auth())
                .body("{\"requests\":[{\"offerId\":\"gone\"}]}")
                .post("/2026-02-05/batchGetOffer").then().statusCode(200)
                .body("offers.size()", equalTo(0)).body("errors[0].code", equalTo("RESOURCE_NOT_FOUND"));
        given().contentType("application/json").header("Authorization", auth())
                .body("{\"listingId\":\"" + productId + "\",\"attributeTypes\":[\"TRUST_CENTER_SOURCE\"]}")
                .post("/2026-02-05/listListingAttributes").then().statusCode(200)
                .body("listingAttributes.size()", equalTo(0));
        for (String operation : List.of("getPrincipalOffer", "getPrincipalOfferTerms")) {
            given().contentType("application/json").header("Authorization", auth())
                    .body("{\"principalOfferId\":\"gone\"}")
                    .post("/2026-02-05/" + operation).then().statusCode(404);
        }
    }

    @Test
    void unsupportedDiscoveryRegionIsRejected() {
        given().contentType("application/json").header("Authorization", auth("ap-southeast-2"))
                .body("{\"searchText\":\"anything\"}")
                .post("/2026-02-05/searchListings").then().statusCode(400);
    }

    private String createProduct(String title) {
        String productId = "prod-discovery-local";
        ObjectNode entity = mapper.createObjectNode();
        entity.put("EntityType", "SaaSProduct@1.0");
        entity.put("EntityIdentifier", productId);
        entity.put("EntityId", productId);
        entity.put("EntityArn", "arn:aws:aws-marketplace:us-east-1:000000000000:AWSMarketplace/SaaSProduct/" + productId);
        entity.put("LastModifiedDate", Instant.now().toString());
        ObjectNode details = entity.putObject("DetailsDocument");
        details.put("ProductTitle", title);
        details.put("ShortDescription", "Local product");
        details.put("FulfillmentType", "SAAS");
        entities.put(productId, entity);
        return productId;
    }

    private static String auth() {
        return auth("us-east-1");
    }

    private static String auth(String region) {
        return "AWS4-HMAC-SHA256 Credential=000000000000/20260908/" + region
                + "/aws-marketplace/aws4_request";
    }
}
