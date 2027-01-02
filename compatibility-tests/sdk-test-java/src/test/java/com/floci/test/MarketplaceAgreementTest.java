package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.marketplaceagreement.MarketplaceAgreementClient;
import software.amazon.awssdk.services.marketplaceagreement.model.SearchAgreementsResponse;
import software.amazon.awssdk.services.marketplacecatalog.MarketplaceCatalogClient;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MarketplaceAgreementTest {

    private static final List<String> REGIONS = List.of(
            "us-east-1", "us-iso-east-1", "us-isob-east-1", "us-isof-south-1", "eusc-de-east-1");

    @Test
    void usesAwsSdkWireContract() {
        assumeTrue(REGIONS.contains(TestFixtures.region().id()),
                "AWS Marketplace Agreement has no endpoint in this region");
        try (MarketplaceAgreementClient client = TestFixtures.marketplaceAgreementClient()) {
            SearchAgreementsResponse response = client.searchAgreements(r -> r.filters(
                    f -> f.name("AgreementType").values("PurchaseAgreement")));
            assertNotNull(response.agreementViewSummaries());
        }
    }

    @Test
    void resolvesLegalTermFromOffer() {
        assumeTrue("us-east-1".equals(TestFixtures.region().id()));
        String proposal = "ap-" + UUID.randomUUID().toString().replace("-", "");
        try (MarketplaceCatalogClient catalog = TestFixtures.marketplaceCatalogClient();
             MarketplaceAgreementClient client = TestFixtures.marketplaceAgreementClient()) {
            String change = catalog.startChangeSet(r -> r.catalog("AWSMarketplace").changeSet(c -> c.changeType("CreateOffer")
                    .entity(e -> e.type("Offer@1.0").identifier("@1")).details("""
                            {"AgreementProposalId":"%s","OfferTerms":[{"type":"LegalTerm","id":"term-1"}]}
                            """.formatted(proposal)))).changeSetId();
            catalog.describeChangeSet(r -> r.catalog("AWSMarketplace").changeSetId(change));
            String id = client.createAgreementRequest(r -> r.intent("NEW").agreementProposalIdentifier(proposal)
                    .requestedTerms(t -> t.id("term-1"))).agreementRequestId();
            assertEquals("term-1", client.getAgreementRequestTerms(r -> r.agreementRequestId(id))
                    .terms().get(0).legalTerm().id());
        }
    }
}
