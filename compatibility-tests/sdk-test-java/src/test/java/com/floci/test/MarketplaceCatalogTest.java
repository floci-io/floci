package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.services.marketplacecatalog.MarketplaceCatalogClient;
import software.amazon.awssdk.services.marketplacecatalog.model.Change;
import software.amazon.awssdk.services.marketplacecatalog.model.ChangeStatus;
import software.amazon.awssdk.services.marketplacecatalog.model.DescribeChangeSetRequest;
import software.amazon.awssdk.services.marketplacecatalog.model.DescribeChangeSetResponse;
import software.amazon.awssdk.services.marketplacecatalog.model.DescribeEntityResponse;
import software.amazon.awssdk.services.marketplacecatalog.model.ListEntitiesResponse;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MarketplaceCatalogTest {

    private static final List<String> REGIONS = List.of("us-east-1");

    @Test
    void usesAwsSdkWireContract() {
        assumeTrue(REGIONS.contains(TestFixtures.region().id()),
                "AWS Marketplace Catalog has no endpoint in this region");
        try (MarketplaceCatalogClient client = TestFixtures.marketplaceCatalogClient()) {
            ListEntitiesResponse response = client.listEntities(r -> r.catalog("AWSMarketplace").entityType("SaaSProduct"));
            assertNotNull(response.entitySummaryList());
        }
    }

    // Catalog has no delete change for these entities. Stable request tokens keep repeat runs
    // to one product and one offer in this fixture's own local account.
    @Test
    void createOfferAssignsAnIdentifierForTheNewProductOffer() throws InterruptedException {
        assumeTrue(REGIONS.contains(TestFixtures.region().id()));
        assumeFalse(TestFixtures.isRealAws(), "Creates a product and draft offer in the local catalog");
        try (MarketplaceCatalogClient catalog = TestFixtures.marketplaceCatalogClient("133230000001")) {
            String productId = createEntity(catalog, "catalog-sdk-create-product", Change.builder().changeType("CreateProduct")
                    .entity(e -> e.type("SaaSProduct@1.0"))
                    .detailsDocument(Document.mapBuilder().putString("ProductTitle", "Catalog test product").build())
                    .build());
            String offerId = createEntity(catalog, "catalog-sdk-create-offer", Change.builder().changeType("CreateOffer")
                    .entity(e -> e.type("Offer@1.0"))
                    .detailsDocument(Document.mapBuilder().putString("ProductId", productId).build())
                    .build());

            DescribeEntityResponse offer = catalog.describeEntity(r -> r.catalog("AWSMarketplace").entityId(offerId));
            assertEquals("Offer@1.0", offer.entityType());
            assertNotNull(offer.detailsDocument(), "DescribeEntity should return offer details");
            assertEquals(Document.fromString(productId), offer.detailsDocument().asMap().get("ProductId"),
                    "The stored offer should identify its product");
        }
    }

    private static String createEntity(MarketplaceCatalogClient catalog, String requestToken, Change change)
            throws InterruptedException {
        String changeSetId = catalog.startChangeSet(r -> r.catalog("AWSMarketplace")
                .clientRequestToken(requestToken).changeSet(change)).changeSetId();
        DescribeChangeSetRequest request = DescribeChangeSetRequest.builder()
                .catalog("AWSMarketplace").changeSetId(changeSetId).build();
        TestFixtures.await(() -> {
            ChangeStatus status = catalog.describeChangeSet(request).status();
            return status == ChangeStatus.SUCCEEDED || status == ChangeStatus.FAILED || status == ChangeStatus.CANCELLED;
        }, changeSetId, "a terminal status", Duration.ofSeconds(30).toNanos(), 250);
        DescribeChangeSetResponse result = catalog.describeChangeSet(request);
        assertEquals(ChangeStatus.SUCCEEDED, result.status(), () -> result.changeSet().toString());
        assertEquals(1, result.changeSet().size(), "DescribeChangeSet should return the submitted change");
        assertNotNull(result.changeSet().get(0).entity(), "The completed change should identify its entity");
        String id = result.changeSet().get(0).entity().identifier();
        assertNotNull(id, "The completed change should have an entity identifier");
        assertFalse(id.isBlank(), "The assigned entity identifier should contain a value");
        return id;
    }
}
