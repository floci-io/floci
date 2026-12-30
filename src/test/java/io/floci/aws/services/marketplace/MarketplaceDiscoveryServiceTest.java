package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketplaceDiscoveryServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private AccountAwareStorageBackend<JsonNode> entities;
    private MarketplaceDiscoveryService service;

    @BeforeEach
    void setUp() {
        entities = AccountAwareStorageBackend.inMemory("000000000000");
        service = new MarketplaceDiscoveryService(mapper, entities);
    }

    @Test
    void getOfferTermsReturnsStoredCatalogTerms() throws Exception {
        entities.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                "OfferTerms":[{"type":"LegalTerm","id":"term-1"}]}}
                """));
        JsonNode response = service.getOfferTerms(
                mapper.readTree("{\"offerId\":\"offer-1\"}"), "us-east-1");
        assertEquals("term-1", response.path("offerTerms").get(0).path("id").asString());
    }

    @Test
    void searchListingsAndOfferTermsPreserveTheirPageSizeContracts() throws Exception {
        entities.put("prod-1", product("prod-1", "First", "4.0", "DEPLOYED", 1));
        entities.put("prod-2", product("prod-2", "Second", "4.0", "DEPLOYED", 1));
        JsonNode first = service.searchListings(mapper.readTree("{\"maxResults\":1}"), "us-east-1");
        assertEquals(1, first.path("listingSummaries").size());
        assertEquals("1", first.path("nextToken").asString());
        for (String body : new String[] {"{}", "{\"maxResults\":null}",
                "{\"maxResults\":\"1\"}", "{\"maxResults\":100}"}) {
            assertEquals(2, service.searchListings(mapper.readTree(body), "us-east-1")
                    .path("listingSummaries").size(), body);
        }
        for (int value : new int[] {0, 101}) {
            AwsException invalid = assertThrows(AwsException.class,
                    () -> service.searchListings(mapper.readTree("{\"maxResults\":" + value + "}"),
                            "us-east-1"));
            assertEquals("ValidationException", invalid.getErrorCode());
            assertEquals("maxResults must be between 1 and 100.", invalid.getMessage());
        }

        entities.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                 "OfferTerms":[{"type":"LegalTerm","id":"term-1"}]}}
                """));
        for (String body : new String[] {"{\"offerId\":\"offer-1\"}",
                "{\"offerId\":\"offer-1\",\"maxResults\":25}"}) {
            assertEquals(1, service.getOfferTerms(mapper.readTree(body), "us-east-1")
                    .path("offerTerms").size(), body);
        }
        for (int value : new int[] {0, 26}) {
            AwsException invalid = assertThrows(AwsException.class,
                    () -> service.getOfferTerms(mapper.readTree(
                            "{\"offerId\":\"offer-1\",\"maxResults\":" + value + "}"),
                            "us-east-1"));
            assertEquals("ValidationException", invalid.getErrorCode());
            assertEquals("maxResults must be between 1 and 25.", invalid.getMessage());
        }
    }

    @Test
    void omittedMaxResultsUsesMarketplaceDiscoveryDocumentedPageSizes() throws Exception {
        ObjectNode offer = mapper.createObjectNode().put("EntityType", "Offer@1.0").put("EntityId", "offer-1");
        ArrayNode terms = offer.putObject("DetailsDocument").putArray("OfferTerms");
        for (int i = 0; i < 11; i++) {
            terms.addObject().put("id", "term-" + i);
        }
        entities.put("offer-1", offer);
        JsonNode firstTerms = service.getOfferTerms(mapper.readTree("{\"offerId\":\"offer-1\"}"), "us-east-1");
        assertEquals(10, firstTerms.path("offerTerms").size());
        assertEquals("10", firstTerms.path("nextToken").asString());
        JsonNode remainingTerms = service.getOfferTerms(mapper.readTree(
                "{\"offerId\":\"offer-1\",\"nextToken\":\"10\"}"), "us-east-1");
        assertEquals(1, remainingTerms.path("offerTerms").size());
        assertFalse(remainingTerms.has("nextToken"));

        for (int i = 0; i < 26; i++) {
            entities.put("option-" + i, mapper.readTree("{\"EntityType\":\"Offer@1.0\",\"EntityId\":\"option-"
                    + i + "\",\"DetailsDocument\":{\"VisibilityScope\":\"PUBLIC\"}}"));
            entities.put("product-" + i, product("product-" + i, "Product " + i, "4.0", "DEPLOYED", 1));
        }
        JsonNode firstOptions = service.listPurchaseOptions(
                mapper.readTree("{\"filters\":[{\"filterType\":\"VISIBILITY_SCOPE\",\"filterValues\":[\"PUBLIC\"]}]}"),
                "us-east-1");
        assertEquals(25, firstOptions.path("purchaseOptions").size());
        assertEquals("25", firstOptions.path("nextToken").asString());
        JsonNode remainingOptions = service.listPurchaseOptions(mapper.readTree(
                "{\"nextToken\":\"25\",\"filters\":[{\"filterType\":\"VISIBILITY_SCOPE\",\"filterValues\":[\"PUBLIC\"]}]}"),
                "us-east-1");
        assertEquals(2, remainingOptions.path("purchaseOptions").size());
        assertFalse(remainingOptions.has("nextToken"));

        JsonNode firstListings = service.searchListings(mapper.createObjectNode(), "us-east-1");
        assertEquals(25, firstListings.path("listingSummaries").size());
        assertEquals("25", firstListings.path("nextToken").asString());
        JsonNode remainingListings = service.searchListings(
                mapper.readTree("{\"nextToken\":\"25\"}"), "us-east-1");
        assertEquals(1, remainingListings.path("listingSummaries").size());
        assertFalse(remainingListings.has("nextToken"));
    }

    @Test
    void ratingSortAndFacetsUseListingValues() throws Exception {
        entities.put("prod-low", product("prod-low", "Low", "1.0", "NOT_DEPLOYED", 2));
        entities.put("prod-high", product("prod-high", "High", "4.8", "DEPLOYED", 5));
        JsonNode sorted = service.searchListings(mapper.readTree(
                "{\"sortBy\":\"AVERAGE_CUSTOMER_RATING\",\"sortOrder\":\"DESCENDING\"}"), "us-east-1");
        assertEquals("prod-high", sorted.path("listingSummaries").get(0).path("listingId").asString());

        JsonNode facets = service.searchFacets(mapper.readTree(
                "{\"facetTypes\":[\"DEPLOYED_ON_AWS\",\"NUMBER_OF_PRODUCTS\"]}"), "us-east-1");
        assertEquals(2, facets.path("listingFacets").path("DEPLOYED_ON_AWS").size());
        assertEquals(2, facets.path("listingFacets").path("NUMBER_OF_PRODUCTS").size());
    }



    @Test
    void rejectsSearchFilterValueCountAboveAwsLimit() throws Exception {
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < 31; i++) {
            if (i > 0) {
                values.append(',');
            }
            values.append('\"').append("value").append(i).append('\"');
        }
        JsonNode request = mapper.readTree("{\"filters\":[{\"filterType\":\"CATEGORY\",\"filterValues\":["
                + values + "]}]}");

        assertThrows(RuntimeException.class, () -> service.searchListings(request, "us-east-1"));
    }

    @Test
    void rejectsPurchaseOptionFilterCountAboveAwsLimit() throws Exception {
        StringBuilder filters = new StringBuilder();
        for (int i = 0; i < 11; i++) {
            if (i > 0) {
                filters.append(',');
            }
            filters.append("{\"filterType\":\"PRODUCT_ID\",\"filterValues\":[\"prod-")
                    .append(i).append("\"]}");
        }
        JsonNode request = mapper.readTree("{\"filters\":[" + filters + "]}");

        assertThrows(RuntimeException.class, () -> service.listPurchaseOptions(request, "us-east-1"));
    }

    @Test
    void searchTextIgnoresFacetOnlyMetadata() throws Exception {
        entities.put("prod-1", product("prod-1", "Visible Product", "4.0", "DEPLOYED", 3));

        JsonNode deployed = service.searchListings(
                mapper.readTree("{\"searchText\":\"DEPLOYED\"}"), "us-east-1");
        JsonNode count = service.searchListings(
                mapper.readTree("{\"searchText\":\"3\"}"), "us-east-1");
        JsonNode visible = service.searchListings(
                mapper.readTree("{\"searchText\":\"Visible Product\"}"), "us-east-1");

        assertEquals(0, deployed.path("listingSummaries").size());
        assertEquals(0, count.path("listingSummaries").size());
        assertEquals(1, visible.path("listingSummaries").size());
    }

    @Test
    void searchListingsDoesNotLeakFacetOnlyFields() throws Exception {
        entities.put("prod-1", product("prod-1", "Product", "4.0", "DEPLOYED", 3));

        JsonNode listing = service.searchListings(mapper.createObjectNode(), "us-east-1")
                .path("listingSummaries").get(0);

        assertFalse(listing.has("deployedOnAws"));
        assertFalse(listing.has("numberOfProducts"));
        assertFalse(listing.has("_deployedOnAws"));
        assertFalse(listing.has("_numberOfProducts"));
    }


    @Test
    void listingAssociationsWrapProductsInAwsShape() throws Exception {
        entities.put("prod-1", product("prod-1", "Product", "4.0", "DEPLOYED", 1));

        JsonNode listing = service.getListing(
                mapper.readTree("{\"listingId\":\"prod-1\"}"), "us-east-1");
        JsonNode summary = service.searchListings(mapper.createObjectNode(), "us-east-1")
                .path("listingSummaries").get(0);

        assertEquals("prod-1", listing.path("associatedEntities").get(0)
                .path("product").path("productId").asString());
        assertEquals("prod-1", summary.path("associatedEntities").get(0)
                .path("product").path("productId").asString());
    }

    @Test
    void offerSetPurchaseOptionsIncludeAssociatedProductsAndOffers() throws Exception {
        entities.put("prod-1", product("prod-1", "Product", "4.0", "DEPLOYED", 1));
        entities.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                "OfferName":"Offer","ProductId":"prod-1"}}
                """));
        entities.put("set-1", mapper.readTree("""
                {"EntityType":"OfferSet@1.0","EntityId":"set-1","DetailsDocument":{
                "OfferSetName":"Set","VisibilityScope":"PUBLIC",
                "Offers":[{"ProductId":"prod-1","OfferId":"offer-1"}]}}
                """));

        JsonNode response = service.listPurchaseOptions(mapper.readTree("""
                {"filters":[
                  {"filterType":"VISIBILITY_SCOPE","filterValues":["PUBLIC"]},
                  {"filterType":"PURCHASE_OPTION_TYPE","filterValues":["OFFERSET"]}
                ]}
                """), "us-east-1");
        JsonNode purchaseOption = response.path("purchaseOptions").get(0);

        assertEquals(1, response.path("purchaseOptions").size());
        assertEquals("set-1", purchaseOption.path("purchaseOptionId").asString());
        assertEquals("prod-1", purchaseOption.path("associatedEntities").get(0)
                .path("product").path("productId").asString());
        assertEquals("offer-1", purchaseOption.path("associatedEntities").get(0)
                .path("offer").path("offerId").asString());
    }

    @Test
    void clearResetsSharedMarketplaceEntityState() throws Exception {
        entities.put("prod-1", product("prod-1", "Product", "4.0", "DEPLOYED", 1));

        service.clear();

        assertEquals(0, entities.scan(key -> true).size());
    }

    @Test
    void aBatchReturnsWhatItFindsAndAnErrorForTheRest() throws Exception {
        entities.put("prod-1", product("prod-1", "Product", "4.0", "DEPLOYED", 1));
        entities.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{"ProductId":"prod-1"}}
                """));

        JsonNode products = service.batchGetProduct(mapper.readTree("""
                {"requests":[{"productId":"gone"},{"productId":"prod-1","locale":"xx, en-US"}]}
                """), "us-east-1");
        assertEquals(1, products.path("products").size());
        assertEquals("prod-1", products.path("products").get(0).path("productId").asString());
        assertEquals("en-US", products.path("products").get(0).path("locale").asString());
        assertEquals(1, products.path("errors").size());
        assertEquals("gone", products.path("errors").get(0).path("identifier").asString());
        assertEquals("RESOURCE_NOT_FOUND", products.path("errors").get(0).path("code").asString());

        JsonNode offers = service.batchGetOffer(
                mapper.readTree("{\"requests\":[{\"offerId\":\"offer-1\"}]}"), "us-east-1");
        assertEquals("offer-1", offers.path("offers").get(0).path("offerId").asString());
        assertTrue(offers.path("errors").isEmpty());

        entities.delete("prod-1");
        offers = service.batchGetOffer(
                mapper.readTree("{\"requests\":[{\"offerId\":\"offer-1\"},{\"offerId\":\"gone\"}]}"), "us-east-1");
        assertTrue(offers.path("offers").isEmpty());
        assertEquals("INTERNAL_SERVICE_ERROR", offers.path("errors").get(0).path("code").asString());
        assertEquals("RESOURCE_NOT_FOUND", offers.path("errors").get(1).path("code").asString());
    }

    @Test
    void aBatchRefusesWhatTheModelOrTheServiceDoesNotAllow() {
        assertBatchRefused("{\"offerId\":\"a\"},{\"offerId\":\"a\"}");
        assertBatchRefused("{\"offerId\":\"a\",\"locale\":\"xx\"}");
        assertBatchRefused("{\"offerId\":\"a\",\"locale\":\"fr, es\"}");
        assertBatchRefused("{\"offerId\":5}");
        assertBatchRefused("5");
        assertBatchRefused("");
        assertBatchRefused(IntStream.range(0, 26).mapToObj(i -> "{\"offerId\":\"o" + i + "\"}")
                .collect(Collectors.joining(",")));
    }

    private void assertBatchRefused(String entries) {
        AwsException error = assertThrows(AwsException.class, () -> service.batchGetOffer(
                mapper.readTree("{\"requests\":[" + entries + "]}"), "us-east-1"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void aListingHasTheTrustCenterItsProductNames() throws Exception {
        entities.put("prod-1", mapper.readTree("""
                {"EntityType":"SaaSProduct@1.0","EntityId":"prod-1","DetailsDocument":{
                "TrustCenter":{"Provider":"Vanta","Url":"https://trust.example.com/my-product"}}}
                """));

        JsonNode source = attributes("prod-1", "CASE_STUDY\",\"TRUST_CENTER_SOURCE").get(0).path("trustCenterSource");
        assertEquals("VANTA", source.path("provider").asString());
        assertEquals("Vanta", source.path("displayName").asString());
        assertEquals("LINK", source.path("contentType").asString());
        assertEquals("https://trust.example.com/my-product", source.path("value").asString());

        assertTrue(attributes("prod-1", "CASE_STUDY").isEmpty());
        assertEquals("ValidationException",
                assertThrows(AwsException.class, () -> attributes("prod-1", "OTHER")).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> attributes("gone", "CASE_STUDY")).getErrorCode());
    }

    private JsonNode attributes(String listingId, String types) {
        return service.listListingAttributes(mapper.readTree("{\"listingId\":\"" + listingId
                + "\",\"attributeTypes\":[\"" + types + "\"]}"), "us-east-1").path("listingAttributes");
    }

    @Test
    void aPrincipalOfferIsNotAnOffer() throws Exception {
        entities.put("po-1", mapper.readTree("""
                {"EntityType":"PrincipalOffer@1.0","EntityId":"po-1","DetailsDocument":{"Name":"Discounts",
                "SellerName":"Seller","Terms":[
                {"legalTerm":{"id":"term-1","type":"LegalTerm","documents":[]}},
                {"validityTerm":{"id":"term-2","type":"ValidityTerm","agreementDuration":"P12M"}}]}}
                """));

        JsonNode offer = service.getPrincipalOffer(mapper.readTree("{\"principalOfferId\":\"po-1\"}"), "us-east-1");
        assertEquals("Discounts", offer.path("principalOfferName").asString());
        assertEquals("Seller", offer.path("sellerOfRecord").path("displayName").asString());
        JsonNode terms = service.getPrincipalOfferTerms(
                mapper.readTree("{\"principalOfferId\":\"po-1\",\"maxResults\":1}"), "us-east-1");
        assertEquals("term-1", terms.path("terms").get(0).path("legalTerm").path("id").asString());
        assertTrue(terms.hasNonNull("nextToken"));

        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> service.getOffer(
                mapper.readTree("{\"offerId\":\"po-1\"}"), "us-east-1")).getErrorCode());
        JsonNode option = service.listPurchaseOptions(mapper.readTree("""
                {"filters":[{"filterType":"VISIBILITY_SCOPE","filterValues":["PUBLIC"]},
                {"filterType":"PURCHASE_OPTION_TYPE","filterValues":["PRINCIPAL_OFFER"]}]}
                """), "us-east-1").path("purchaseOptions").get(0);
        assertEquals("PRINCIPAL_OFFER", option.path("purchaseOptionType").asString());
        assertTrue(option.path("associatedEntities").isEmpty());
    }

    private JsonNode product(String id, String title, String rating, String deployed, int count) throws Exception {
        return mapper.readTree("{\"EntityType\":\"SaaSProduct@1.0\",\"EntityId\":\"" + id
                + "\",\"DetailsDocument\":{\"ProductTitle\":\"" + title
                + "\",\"AverageCustomerRating\":\"" + rating + "\",\"DeployedOnAws\":\""
                + deployed + "\",\"NumberOfProducts\":" + count + "}}");
    }
}
