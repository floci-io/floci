package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class MarketplaceAgreementServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private AccountAwareStorageBackend<JsonNode> agreements;
    private AccountAwareStorageBackend<JsonNode> requests;
    private AccountAwareStorageBackend<JsonNode> cancellations;
    private AccountAwareStorageBackend<JsonNode> payments;
    private AccountAwareStorageBackend<JsonNode> billing;
    private AccountAwareStorageBackend<JsonNode> catalog;
    private MarketplaceAgreementService service;

    @BeforeEach
    void setUp() {
        agreements = AccountAwareStorageBackend.inMemory("000000000000");
        requests = AccountAwareStorageBackend.inMemory("000000000000");
        cancellations = AccountAwareStorageBackend.inMemory("000000000000");
        payments = AccountAwareStorageBackend.inMemory("000000000000");
        billing = AccountAwareStorageBackend.inMemory("000000000000");
        catalog = AccountAwareStorageBackend.inMemory("000000000000");
        service = new MarketplaceAgreementService(
                mapper,
                agreements,
                requests,
                cancellations,
                payments,
                billing,
                catalog,
                null);
    }

    private JsonNode call(String action, JsonNode request) {
        return service.handle(action, request, "us-east-1");
    }

    private ObjectNode requestId(String id) {
        return mapper.createObjectNode().put("agreementRequestId", id);
    }

    private ObjectNode amendment() {
        ObjectNode request = mapper.createObjectNode().put("intent", "AMEND").put("sourceAgreementIdentifier", "agr-1");
        request.putArray("requestedTerms").addObject().put("id", "term-1");
        return request;
    }

    @Test
    void listsLegacyRequestsAsDraftsBeforePaging() {
        requests.put("ar-old", requestId("ar-old").put("status", "PENDING").put("createdAt", 1));
        requests.put("ar-new", requestId("ar-new").put("status", "DRAFT").put("createdAt", 2));
        ObjectNode query = mapper.createObjectNode().put("catalog", "AWSMarketplace").put("status", "DRAFT");
        JsonNode first = call("ListAgreementRequests", query.put("maxResults", 1));
        assertEquals("ar-new", first.at("/items/0/agreementRequestId").asString());
        JsonNode second = call("ListAgreementRequests", query.set("nextToken", first.get("nextToken")));
        assertEquals("ar-old", second.at("/items/0/agreementRequestId").asString());
        assertEquals("DRAFT", call("GetAgreementRequest", requestId("ar-old")).get("status").asString());
    }

    @Test
    void pagesRequestTermsWithAMinimumPageSizeOfTen() {
        requests.put("ar-1", mapper.readTree("{\"requestedTerms\":[1,2,3,4,5,6,7,8,9,10,11]}"));
        JsonNode first = call("GetAgreementRequestTerms", requestId("ar-1").put("maxResults", 10));
        assertEquals(10, first.get("terms").size());
        JsonNode last = call("GetAgreementRequestTerms", requestId("ar-1").set("nextToken", first.get("nextToken")));
        assertEquals(11, last.at("/terms/0").intValue());
        for (JsonNode size : mapper.readTree("[9,51,\"15\",false]")) {
            ObjectNode invalid = requestId("ar-1").set("maxResults", size);
            AwsException error = assertThrows(AwsException.class, () -> call("GetAgreementRequestTerms", invalid));
            assertEquals("maxResults must be between 10 and 50.", error.getMessage());
        }
    }

    @Test
    void rejectsInvalidAgreementRequestFilters() {
        for (JsonNode filter : mapper.readTree("""
                [{"resourceId":""}, {"resourceId":123}, {"resourceId":"?","catalog":"Other"},
                 {"catalog":""}, {"status":"PENDING"}, {"status":""}]
                """)) {
            AwsException error = assertThrows(AwsException.class, () -> call("ListAgreementRequests", filter));
            assertEquals("ValidationException", error.getErrorCode());
        }
    }

    @Test
    void amendmentUsesSourceProposalForDetailsAndResourceFilter() {
        agreements.put("agr-1", mapper.readTree("""
                {"proposalSummary":{"offerId":"offer-1","resources":[{"id":"prod-1"}]}}
                """));
        JsonNode created = call("CreateAgreementRequest", amendment());
        JsonNode details = call("GetAgreementRequest", created);
        assertEquals("offer-1", details.at("/proposalSummary/offerId").asString());
        JsonNode listed = call("ListAgreementRequests", mapper.createObjectNode().put("resourceId", "prod-1"));
        assertEquals(created.get("agreementRequestId"), listed.at("/items/0/agreementRequestId"));
    }

    @Test
    void rejectsInvalidContactsAndContactsOnAmendments() {
        agreements.put("agr-1", mapper.createObjectNode());
        ObjectNode contact = (ObjectNode) mapper.readTree("""
                {"firstName":"Ada","lastName":"Lee","emailAddress":"ada@example.com","companyName":"Example","countryCode":"US"}
                """);
        assertThrows(AwsException.class, () -> call("CreateAgreementRequest", amendment().set("acceptorContact", contact)));
        ObjectNode request = (ObjectNode) mapper.readTree("""
                {"intent":"NEW","agreementProposalIdentifier":"ap-Example123","requestedTerms":[{"id":"term-1"}]}
                """);
        JsonNode[] invalidContacts = {mapper.readTree("1"), mapper.createObjectNode(), contact.put("countryCode", "usa")};
        for (JsonNode invalid : invalidContacts) {
            assertThrows(AwsException.class, () -> call("CreateAgreementRequest", request.set("acceptorContact", invalid)));
        }
    }

    @Test
    void cancelsOnlyPendingApprovalOrUnusedApprovedRequests() {
        ObjectNode id = requestId("ar-1");
        for (String status : new String[] {"PENDING_APPROVAL", "APPROVED"}) {
            requests.put("ar-1", requestId("ar-1").put("status", status));
            call("CancelAgreementRequest", id);
            assertEquals("CANCELLED", call("GetAgreementRequest", id).get("status").asString());
            assertThrows(AwsException.class, () -> call("CancelAgreementRequest", id));
            assertThrows(AwsException.class, () -> call("AcceptAgreementRequest", id));
        }
        requests.put("ar-1", requestId("ar-1").put("status", "APPROVED").put("agreementId", "agr-1"));
        AwsException error = assertThrows(AwsException.class, () -> call("CancelAgreementRequest", id));
        assertEquals("ConflictException", error.getErrorCode());
    }

    @Test
    void distinguishesMalformedRequestIdsFromUnknownOnes() {
        for (String action : new String[] {"GetAgreementRequest", "GetAgreementRequestTerms", "CancelAgreementRequest"}) {
            for (String id : new String[] {"bad", "ar-!", "ar-" + "a".repeat(62)}) {
                AwsException error = assertThrows(AwsException.class, () -> call(action, requestId(id)));
                assertEquals("ValidationException", error.getErrorCode());
            }
            AwsException missing = assertThrows(AwsException.class, () -> call(action, requestId("ar-unknown")));
            assertEquals("ResourceNotFoundException", missing.getErrorCode());
        }
    }

    @Test
    void cannotAcceptPendingOrRejectedRequests() {
        for (String status : new String[] {"PENDING_APPROVAL", "REJECTED"}) {
            requests.put("ar-1", requestId("ar-1").put("status", status));
            assertEquals("REQUIRED", call("GetAgreementRequest", requestId("ar-1")).get("approvalRequirement").asString());
            AwsException error = assertThrows(AwsException.class, () -> call("AcceptAgreementRequest", requestId("ar-1")));
            assertEquals("ConflictException", error.getErrorCode());
        }
        assertEquals(0, agreements.scan(key -> true).size());
    }

    @Test
    void acceptanceAndCancellationHaveOneWinner() throws Exception {
        requests.put("ar-1", requestId("ar-1").put("status", "APPROVED").put("intent", "NEW"));
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> accepted = pool.submit(() -> transition(start, "AcceptAgreementRequest"));
            Future<Boolean> cancelled = pool.submit(() -> transition(start, "CancelAgreementRequest"));
            start.countDown();
            assertEquals(!accepted.get(), cancelled.get());
            assertEquals(accepted.get() ? 1 : 0, agreements.scan(key -> true).size());
            assertEquals(accepted.get() ? "ACCEPTED" : "CANCELLED", call("GetAgreementRequest", requestId("ar-1")).get("status").asString());
        }
    }

    private boolean transition(CountDownLatch start, String action) throws InterruptedException {
        start.await();
        try {
            call(action, requestId("ar-1"));
            return true;
        } catch (AwsException error) {
            assertEquals("ConflictException", error.getErrorCode());
            return false;
        }
    }

    @Test
    void listResolvesOnlyNeededLegacyOffersAndScansOnce() {
        AccountAwareStorageBackend<JsonNode> offers = spy(catalog);
        service = new MarketplaceAgreementService(mapper, agreements, requests, cancellations, payments, billing, offers, null);
        agreements.put("agr-1", mapper.readTree("""
                {"proposalSummary":{"offerId":"original"}}
                """));
        requests.put("ar-1", requestId("ar-1").put("status", "ACCEPTED").put("createdAt", 3)
                .put("agreementId", "agr-1").put("agreementProposalIdentifier", "ap-1"));
        requests.put("ar-2", requestId("ar-2").put("status", "PENDING").put("agreementProposalIdentifier", "ap-2"));
        requests.put("ar-3", requestId("ar-3").put("status", "PENDING").put("agreementProposalIdentifier", "ap-3"));

        JsonNode first = call("ListAgreementRequests", mapper.createObjectNode().put("maxResults", 1));
        assertEquals("original", first.at("/items/0/proposalSummary/offerId").asString());
        call("ListAgreementRequests", mapper.createObjectNode().put("status", "APPROVED"));
        verify(offers, never()).scan(any());
        JsonNode drafts = call("ListAgreementRequests", mapper.createObjectNode().put("status", "DRAFT"));
        assertEquals(2, drafts.get("items").size());
        verify(offers).scan(any());
    }

    @Test
    void paymentScheduleReturnsChargeDatesAsEpochSeconds() {
        catalog.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                 "AgreementProposalId":"ap-1","Terms":[{"Type":"PaymentScheduleTerm","Id":"schedule",
                 "Schedule":[{"ChargeDate":"2020-12-01T00:00:00.000Z","ChargeAmount":"100.00"},
                             {"ChargeDate":1609459200,"ChargeAmount":"50.00"},
                             {"ChargeDate":"2021-12-01","ChargeAmount":"25.00"}]}]}}
                """));
        JsonNode created = call("CreateAgreementRequest", mapper.readTree("""
                {"intent":"NEW","agreementProposalIdentifier":"ap-1","requestedTerms":[{"id":"schedule"}]}
                """));
        JsonNode schedule = call("GetAgreementRequestTerms", created).at("/terms/0/paymentScheduleTerm/schedule");
        assertEquals(1606780800d, schedule.at("/0/chargeDate").doubleValue());
        assertEquals("100.00", schedule.at("/0/chargeAmount").asString());
        assertEquals(1609459200, schedule.at("/1/chargeDate").intValue());
        assertEquals(1638316800d, schedule.at("/2/chargeDate").doubleValue());
    }

    @Test
    void dateOnlyValidityTermCoversTheFullUtcDay() {
        catalog.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                 "AgreementProposalId":"ap-1","Terms":[{"Type":"ValidityTerm","Id":"validity",
                 "AgreementStartDate":"2021-08-01","AgreementEndDate":"2021-08-01"}]}}
                """));
        JsonNode created = call("CreateAgreementRequest", mapper.readTree("""
                {"intent":"NEW","agreementProposalIdentifier":"ap-1","requestedTerms":[{"id":"validity"}]}
                """));
        JsonNode validity = call("GetAgreementRequestTerms", created).at("/terms/0/validityTerm");
        assertEquals(1627776000d, validity.path("agreementStartDate").doubleValue());
        assertEquals(1627862399.999d, validity.path("agreementEndDate").doubleValue());
    }

    @Test
    void storedTermsPreservePreciseEndTimeAndUnrecognizedDates() {
        requests.put("ar-1", mapper.readTree("""
                {"terms":[{"validityTerm":{"agreementStartDate":1627776000,"agreementEndDate":"2021-08-01T12:00:00.123Z"}},
                          {"paymentScheduleTerm":{"schedule":[{"chargeDate":"invalid"}]}}]}
                """));
        JsonNode terms = call("GetAgreementRequestTerms", requestId("ar-1")).path("terms");
        assertEquals(1627776000, terms.at("/0/validityTerm/agreementStartDate").intValue());
        assertEquals(1627819200.123d, terms.at("/0/validityTerm/agreementEndDate").doubleValue());
        assertEquals("invalid", terms.at("/1/paymentScheduleTerm/schedule/0/chargeDate").asString());
    }

    @Test
    void catalogTermsUseAgreementFieldNamesAndPrices() {
        catalog.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                 "AgreementProposalId":"ap-1","Terms":[
                 {"Type":"FixedUpfrontPricingTerm","Id":"fixed","CurrencyCode":"USD","Price":"200.00"},
                 {"Type":"ConfigurableUpfrontPricingTerm","Id":"seats","CurrencyCode":"USD",
                  "RateCards":[{"Selector":{"Value":"P1Y"},"RateCard":[{"DimensionKey":"seat","Price":"2.50"}]}]}]}}
                """));
        JsonNode created = call("CreateAgreementRequest", mapper.readTree("""
                {"intent":"NEW","agreementProposalIdentifier":"ap-1","requestedTerms":[{"id":"fixed"},
                 {"id":"seats","configuration":{"configurableUpfrontPricingTermConfiguration":{
                 "selectorValue":"P1Y","dimensions":[{"dimensionKey":"seat","dimensionValue":3}]}}}]}
                """));
        JsonNode terms = call("GetAgreementRequestTerms", created).get("terms");
        assertEquals(mapper.readTree("""
                {"type":"FixedUpfrontPricingTerm","id":"fixed","currencyCode":"USD","price":"200.00"}
                """), terms.at("/0/fixedUpfrontPricingTerm"));
        assertEquals("2.50", terms.at("/1/configurableUpfrontPricingTerm/rateCards/0/rateCard/0/price").asString());
        assertEquals("207.50", created.at("/chargeSummary/newAgreementValue").asString());
        assertEquals(created.get("chargeSummary"), call("GetAgreementRequest", created).get("chargeSummary"));
    }

    @Test
    void requestKeepsOfferTermsAndPriceAcrossCatalogEditsAndRetries() {
        catalog.put("offer-1", mapper.readTree("""
                {"EntityType":"Offer@1.0","EntityId":"offer-1","DetailsDocument":{
                 "AgreementProposalId":"ap-1","ProductId":"prod-1","OfferTerms":[
                 {"type":"LegalTerm","id":"legal","documents":[]},
                 {"fixedUpfrontPricingTerm":{"id":"fixed","currencyCode":"EUR","price":"20.00"}},
                 {"type":"ConfigurableUpfrontPricingTerm","id":"seats","currencyCode":"EUR",
                  "rateCards":[{"selector":{"value":"P1Y"},"rateCard":[{"dimensionKey":"seat","price":"2.50"}]}]}]}}
                """));
        JsonNode request = mapper.readTree("""
                {"intent":"NEW","clientToken":"token-1","agreementProposalIdentifier":"ap-1",
                 "requestedTerms":[{"id":"legal"},{"id":"fixed"},{"id":"seats","configuration":{
                 "configurableUpfrontPricingTermConfiguration":{"selectorValue":"P1Y",
                 "dimensions":[{"dimensionKey":"seat","dimensionValue":3}]}}}]}
                """);
        JsonNode created = call("CreateAgreementRequest", request);
        assertEquals("27.50", created.at("/chargeSummary/newAgreementValue").asString());
        assertEquals("EUR", created.at("/chargeSummary/currencyCode").asString());
        catalog.clear();
        assertEquals(created, call("CreateAgreementRequest", request));
        JsonNode accepted = call("AcceptAgreementRequest", created);
        assertEquals(accepted, call("AcceptAgreementRequest", created));
        assertEquals(created.get("chargeSummary"), call("GetAgreementRequest", created).get("chargeSummary"));
        assertEquals("legal", call("GetAgreementRequestTerms", created).at("/terms/0/legalTerm/id").asString());
        assertEquals("prod-1", call("DescribeAgreement", accepted).at("/proposalSummary/resources/0/id").asString());
        JsonNode listed = call("ListAgreementRequests", mapper.createObjectNode().put("resourceId", "prod-1"));
        assertEquals(created.get("agreementRequestId"), listed.at("/items/0/agreementRequestId"));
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
        JsonNode listed = call("ListAgreementRequests", mapper.createObjectNode().put("resourceId", "prod-1"));
        assertEquals(requestId, listed.at("/items/0/agreementRequestId").asString());
        JsonNode other = call("ListAgreementRequests", mapper.createObjectNode().put("resourceId", "other"));
        assertEquals(0, other.get("items").size());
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
