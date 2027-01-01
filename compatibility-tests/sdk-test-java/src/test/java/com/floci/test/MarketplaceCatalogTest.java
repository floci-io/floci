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

    @Test
    void createOfferAssignsAnIdentifierForTheNewProductOffer() throws InterruptedException {
        assumeTrue(REGIONS.contains(TestFixtures.region().id()));
        assumeFalse(TestFixtures.isRealAws(), "Creates a product and draft offer in the local catalog");
        try (MarketplaceCatalogClient catalog = TestFixtures.marketplaceCatalogClient()) {
            String productId = createEntity(catalog, Change.builder().changeType("CreateProduct")
                    .entity(e -> e.type("SaaSProduct@1.0"))
                    .detailsDocument(Document.mapBuilder().putString("ProductTitle", "Catalog test product").build())
                    .build());
            String offerId = createEntity(catalog, Change.builder().changeType("CreateOffer")
                    .entity(e -> e.type("Offer@1.0"))
                    .detailsDocument(Document.mapBuilder().putString("ProductId", productId).build())
                    .build());

            DescribeEntityResponse offer = catalog.describeEntity(r -> r.catalog("AWSMarketplace").entityId(offerId));
            assertEquals("Offer@1.0", offer.entityType());
            assertEquals(productId, offer.detailsDocument().asMap().get("ProductId").asString());
        }
    }

    private static String createEntity(MarketplaceCatalogClient catalog, Change change) throws InterruptedException {
        String changeSetId = catalog.startChangeSet(r -> r.catalog("AWSMarketplace").changeSet(change)).changeSetId();
        DescribeChangeSetRequest request = DescribeChangeSetRequest.builder()
                .catalog("AWSMarketplace").changeSetId(changeSetId).build();
        TestFixtures.await(() -> {
            ChangeStatus status = catalog.describeChangeSet(request).status();
            return status == ChangeStatus.SUCCEEDED || status == ChangeStatus.FAILED || status == ChangeStatus.CANCELLED;
        }, changeSetId, "a terminal status", Duration.ofSeconds(30).toNanos(), 250);
        DescribeChangeSetResponse result = catalog.describeChangeSet(request);
        assertEquals(ChangeStatus.SUCCEEDED, result.status(), () -> result.changeSet().toString());
        return result.changeSet().get(0).entity().identifier();
    }
}
