package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketplaceAgreementServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private AccountAwareStorageBackend<JsonNode> agreements;
    private AccountAwareStorageBackend<JsonNode> agreementRequests;
    private AccountAwareStorageBackend<JsonNode> cancellations;
    private AccountAwareStorageBackend<JsonNode> payments;
    private AccountAwareStorageBackend<JsonNode> billing;
    private AccountAwareStorageBackend<JsonNode> catalog;
    private MarketplaceAgreementService service;

    @BeforeEach
    void setUp() {
        agreements = AccountAwareStorageBackend.inMemory("000000000000");
        agreementRequests = AccountAwareStorageBackend.inMemory("000000000000");
        cancellations = AccountAwareStorageBackend.inMemory("000000000000");
        payments = AccountAwareStorageBackend.inMemory("000000000000");
        billing = AccountAwareStorageBackend.inMemory("000000000000");
        catalog = AccountAwareStorageBackend.inMemory("000000000000");
        service = new MarketplaceAgreementService(
                mapper,
                agreements,
                agreementRequests,
                cancellations,
                payments,
                billing,
                catalog,
                null);
    }

    @Test
    void resourceIdentifierSearchUsesCatalogProposalMetadata() throws Exception {
        catalog.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                "AgreementProposalId":"ap-Example123","ProductId":"prod-1","ProductType":"SaaSProduct"}}
                """));
        String requestId = service.handle("CreateAgreementRequest", mapper.readTree("""
                {"intent":"NEW","agreementProposalIdentifier":"ap-Example123","requestedTerms":[{"id":"term-1"}]}
                """), "us-east-1").path("agreementRequestId").asString();
        String agreementId = service.handle("AcceptAgreementRequest",
                mapper.readTree("{\"agreementRequestId\":\"" + requestId + "\"}"), "us-east-1")
                .path("agreementId").asString();

        JsonNode response = service.handle("SearchAgreements", mapper.readTree("""
                {"filters":[{"name":"AgreementType","values":["PurchaseAgreement"]},{"name":"ResourceIdentifier","values":["prod-1"]}]}
                """), "us-east-1");
        assertEquals(1, response.path("agreementViewSummaries").size());
        assertEquals(agreementId, response.path("agreementViewSummaries").get(0).path("agreementId").asString());
        assertEquals("offer-1", response.path("agreementViewSummaries").get(0)
                .path("proposalSummary").path("offerId").asString());
    }

    @Test
    void acceptAgreementRequestRefusesStatusesThatCannotBeAccepted() throws Exception {
        for (String status : List.of("PENDING_APPROVAL", "REJECTED", "CANCELLED")) {
            agreementRequests.put("ar-1", mapper.readTree("""
                    {"agreementRequestId":"ar-1","status":"%s","intent":"NEW","requestedTerms":[{"id":"term-1"}]}
                    """.formatted(status)));

            AwsException error = assertThrows(AwsException.class, () -> service.handle("AcceptAgreementRequest",
                    mapper.createObjectNode().put("agreementRequestId", "ar-1"), "us-east-1"));

            assertEquals("ConflictException", error.getErrorCode(), status);
            assertEquals(409, error.getHttpStatus(), status);
            assertEquals(status, agreementRequests.get("ar-1").orElseThrow().path("status").asString());
            assertTrue(agreements.scan(key -> true).isEmpty(), status);
        }
    }

    @Test
    void listPaymentRequestsAppliesAgreementAndStatusFilters() throws Exception {
        payments.put("pr-1", mapper.readTree("""
                {"paymentRequestId":"pr-1","agreementId":"agr-1","agreementType":"PurchaseAgreement",
                "catalog":"AWSMarketplace","status":"APPROVED","createdAt":2}
                """));
        payments.put("pr-2", mapper.readTree("""
                {"paymentRequestId":"pr-2","agreementId":"agr-2","agreementType":"PurchaseAgreement",
                "catalog":"AWSMarketplace","status":"REJECTED","createdAt":1}
                """));
        JsonNode response = service.handle("ListAgreementPaymentRequests", mapper.readTree("""
                {"partyType":"Acceptor","agreementId":"agr-1","status":"APPROVED"}
                """), "us-east-1");
        assertEquals(1, response.path("items").size());
        assertEquals("pr-1", response.path("items").get(0).path("paymentRequestId").asString());
    }

    @Test
    void listAgreementChargesUsesAwsFieldNames() throws Exception {
        payments.put("pr-1", mapper.readTree("""
                {"paymentRequestId":"pr-1","chargeId":"ch-1","agreementId":"agr-1",
                "agreementType":"PurchaseAgreement","catalog":"AWSMarketplace","status":"APPROVED",
                "chargeAmount":"12.50","currencyCode":"USD","createdAt":1,"updatedAt":2}
                """));
        JsonNode response = service.handle("ListAgreementCharges",
                mapper.readTree("{\"agreementId\":\"agr-1\"}"), "us-east-1");
        JsonNode charge = response.path("items").get(0);
        assertEquals("ch-1", charge.path("id").asString());
        assertEquals("12.50", charge.path("amount").asString());
        assertEquals(true, charge.path("chargeId").isMissingNode());
        assertEquals(true, charge.path("chargeAmount").isMissingNode());
    }

    @Test
    void listAgreementChargesPreservesPageSizeBoundsAndDefaultParsing() throws Exception {
        for (int index = 1; index <= 2; index++) {
            payments.put("pr-" + index, mapper.readTree("""
                    {"paymentRequestId":"pr-%d","chargeId":"ch-%d","agreementId":"agr-1",
                     "status":"APPROVED","createdAt":%d}
                    """.formatted(index, index, index)));
        }
        JsonNode first = service.handle("ListAgreementCharges",
                mapper.readTree("{\"maxResults\":1}"), "us-east-1");
        assertEquals(1, first.path("items").size());
        assertEquals("1", first.path("nextToken").asString());
        for (String body : new String[] {"{}", "{\"maxResults\":null}",
                "{\"maxResults\":\"1\"}", "{\"maxResults\":50}"}) {
            JsonNode page = service.handle("ListAgreementCharges", mapper.readTree(body), "us-east-1");
            assertEquals(2, page.path("items").size(), body);
        }
        for (int value : new int[] {0, 51}) {
            AwsException invalid = assertThrows(AwsException.class,
                    () -> service.handle("ListAgreementCharges",
                            mapper.readTree("{\"maxResults\":" + value + "}"), "us-east-1"));
            assertEquals("ValidationException", invalid.getErrorCode());
            assertEquals(400, invalid.getHttpStatus());
            assertEquals("maxResults must be between 1 and 50.", invalid.getMessage());
        }
    }

    @Test
    void searchAgreementsDefaultsToEndTimeDescending() throws Exception {
        agreements.put("agr-early", mapper.readTree("""
                {"agreementId":"agr-early","agreementType":"PurchaseAgreement","status":"ACTIVE",
                "startTime":1,"endTime":10,"lastUpdateTime":2}
                """));
        agreements.put("agr-late", mapper.readTree("""
                {"agreementId":"agr-late","agreementType":"PurchaseAgreement","status":"ACTIVE",
                "startTime":2,"endTime":20,"lastUpdateTime":3}
                """));
        JsonNode response = service.handle("SearchAgreements", mapper.readTree("{\"filters\":[{\"name\":\"AgreementType\",\"values\":[\"PurchaseAgreement\"]}]}"), "us-east-1");
        assertEquals("agr-late", response.path("agreementViewSummaries").get(0).path("agreementId").asString());
    }

    @Test
    void searchAgreementsRequiresAgreementTypeAndEnforcesProposerOnlySorts() throws Exception {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.handle("SearchAgreements", mapper.createObjectNode(), "us-east-1"));
        assertEquals("ValidationException", missing.getErrorCode());

        AwsException invalidSort = assertThrows(AwsException.class, () -> service.handle("SearchAgreements",
                mapper.readTree("""
                {"filters":[{"name":"AgreementType","values":["PurchaseAgreement"]},
                {"name":"PartyType","values":["Acceptor"]}],
                "sort":{"sortBy":"StartTime","sortOrder":"ASCENDING"}}
                """), "us-east-1"));
        assertEquals("ValidationException", invalidSort.getErrorCode());
    }

    @Test
    void searchAgreementsSupportsDocumentedTimeChainBehaviorAndLicenseFilters() throws Exception {
        agreements.put("agr-1", mapper.readTree("""
                {"agreementId":"agr-1","agreementType":"PurchaseAgreement","status":"ACTIVE",
                "startTime":100,"endTime":300,"lastUpdateTime":200,"initialAgreementId":"agr-root",
                "endTimeBehaviorType":"EXPIRE","endTimeBehaviorReasonCode":"NO_RENEWAL_TERM",
                "entitlements":[{"licenseArn":"arn:aws:license-manager::000000000000:license/lic-1"}]}
                """));
        JsonNode response = service.handle("SearchAgreements", mapper.readTree("""
                {"filters":[
                {"name":"AgreementType","values":["PurchaseAgreement"]},
                {"name":"InitialAgreementId","values":["agr-root"]},
                {"name":"EndTimeBehaviorType","values":["EXPIRE"]},
                {"name":"EndTimeBehaviorReasonCode","values":["NO_RENEWAL_TERM"]},
                {"name":"LicenseArn","values":["arn:aws:license-manager::000000000000:license/lic-1"]}]}
                """), "us-east-1");
        assertEquals(1, response.path("agreementViewSummaries").size());
    }

    @Test
    void regionOutsideUsEastOneIsRejected() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.handle("SearchAgreements", mapper.readTree("{\"filters\":[{\"name\":\"AgreementType\",\"values\":[\"PurchaseAgreement\"]}]}"), "us-west-2"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void searchAgreementsIsServedInEveryRegionAwsPublishesOutsideCommercial() throws Exception {
        JsonNode request = mapper.readTree(
                "{\"filters\":[{\"name\":\"AgreementType\",\"values\":[\"PurchaseAgreement\"]}]}");
        for (String region : new String[] {"eusc-de-east-1", "us-iso-east-1", "us-isob-east-1", "us-isof-south-1"}) {
            JsonNode response = service.handle("SearchAgreements", request, region);
            assertEquals(0, response.path("agreementViewSummaries").size(), region);
        }
        AwsException error = assertThrows(AwsException.class,
                () -> service.handle("SearchAgreements", request, "cn-north-1"));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("AWS Marketplace Agreement API is available only in us-east-1, us-iso-east-1, us-isob-east-1, "
                + "us-isof-south-1, and eusc-de-east-1.", error.getMessage());
    }
}
