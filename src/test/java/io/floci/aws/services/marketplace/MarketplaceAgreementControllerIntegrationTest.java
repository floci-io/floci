package io.floci.aws.services.marketplace;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class MarketplaceAgreementControllerIntegrationTest {
    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createsAcceptsDescribesAndSearchesAgreement() {
        String requestId = rpc("CreateAgreementRequest",
                """
                {"intent":"NEW","agreementProposalIdentifier":"ap-Example123","acceptorContact":null,
                 "requestedTerms":[{"id":"term-1"},{"id":"term-2","configuration":{
                    "renewalTermConfiguration":{"enableAutoRenew":true}}}]}
                """)
                .statusCode(200)
                .body("status", equalTo("DRAFT"))
                .body("agreementRequestId", notNullValue())
                .extract().path("agreementRequestId");
        String request = "{\"agreementRequestId\":\"" + requestId + "\"}";
        rpc("GetAgreementRequest", request).statusCode(200)
                .body("status", equalTo("DRAFT"))
                .body("intent", equalTo("NEW"))
                .body("$", not(hasKey("chargeSummary")))
                .body("$", not(hasKey("requestedTerms")));
        rpc("ListAgreementRequests", "{\"status\":\"DRAFT\"}").statusCode(200)
                .body("items.agreementRequestId", hasItem(requestId));
        rpc("GetAgreementRequestTerms", request).statusCode(200)
                .body("terms[0].id", equalTo("term-1"))
                .body("terms[1].renewalTerm.id", equalTo("term-2"))
                .body("terms[1].renewalTerm.configuration.enableAutoRenew", equalTo(true));
        rpc("CancelAgreementRequest", request).statusCode(409);
        String agreementId = rpc("AcceptAgreementRequest", request)
                .statusCode(200)
                .body("agreementId", notNullValue())
                .extract().path("agreementId");

        rpc("GetAgreementRequest", request).statusCode(200)
                .body("status", equalTo("ACCEPTED")).body("agreementId", equalTo(agreementId));
        rpc("GetAgreementContacts", "{\"agreementId\":\"" + agreementId + "\"}")
                .statusCode(200).body("$", not(hasKey("acceptorContact")));
        rpc("DescribeAgreement", "{\"agreementId\":\"" + agreementId + "\"}")
                .statusCode(200)
                .body("agreementId", equalTo(agreementId))
                .body("status", equalTo("ACTIVE"));
        rpc("GetAgreementTerms", "{\"agreementId\":\"" + agreementId + "\"}")
                .statusCode(200)
                .body("acceptedTerms[0].id", equalTo("term-1"));
        rpc("SearchAgreements", "{\"filters\":[{\"name\":\"AgreementType\",\"values\":[\"PurchaseAgreement\"]},{\"name\":\"Status\",\"values\":[\"ACTIVE\"]}]}")
                .statusCode(200)
                .body("agreementViewSummaries[0].agreementId", equalTo(agreementId));
        rpc("SearchAgreements",
                "{\"filters\":[{\"name\":\"AgreementType\",\"values\":[\"PurchaseAgreement\"]},{\"name\":\"ResourceIdentifier\",\"values\":[\"does-not-exist\"]}]}")
                .statusCode(200)
                .body("agreementViewSummaries.size()", equalTo(0));
    }

    @Test
    void cancellationRequestTransitionsAgreement() {
        String requestId = rpc("CreateAgreementRequest",
                """
                {"intent":"NEW","agreementProposalIdentifier":"ap-Cancel123","requestedTerms":[{"id":"term-2"}],
                 "acceptorContact":{"firstName":"Ada","lastName":"Lee","emailAddress":"ada@example.com",
                                    "companyName":"Example","countryCode":"US","extra":"ignored"}}
                """)
                .statusCode(200)
                .extract().path("agreementRequestId");
        String agreementId = rpc("AcceptAgreementRequest",
                "{\"agreementRequestId\":\"" + requestId + "\"}")
                .statusCode(200)
                .extract().path("agreementId");
        String agreement = "{\"agreementId\":\"" + agreementId + "\"}";
        rpc("GetAgreementContacts", agreement).statusCode(200)
                .body("acceptorContact.emailAddress", equalTo("ada@example.com"))
                .body("acceptorContact", not(hasKey("extra")));
        rpc("DescribeAgreement", agreement).statusCode(200).body("$", not(hasKey("acceptorContact")));
        String cancellationId = rpc("SendAgreementCancellationRequest",
                "{\"agreementId\":\"" + agreementId + "\",\"reasonCode\":\"OTHER\"}")
                .statusCode(200)
                .body("status", equalTo("PENDING_APPROVAL"))
                .extract().path("agreementCancellationRequestId");

        rpc("AcceptAgreementCancellationRequest",
                "{\"agreementId\":\"" + agreementId + "\",\"agreementCancellationRequestId\":\""
                        + cancellationId + "\"}")
                .statusCode(200)
                .body("status", equalTo("APPROVED"));
        rpc("DescribeAgreement", "{\"agreementId\":\"" + agreementId + "\"}")
                .statusCode(200)
                .body("status", equalTo("CANCELLED"));
        rpc("GetAgreementContacts", agreement).statusCode(200).body("$", not(hasKey("acceptorContact")));
    }

    @Test
    void missingAgreementRequestsReturn404WhileMalformedIdsReturn400() {
        for (String action : new String[] {"GetAgreementRequest", "GetAgreementRequestTerms", "CancelAgreementRequest"}) {
            rpc(action, "{\"agreementRequestId\":\"ar-unknown\"}")
                    .statusCode(404).body("__type", containsString("ResourceNotFoundException"));
            rpc(action, "{\"agreementRequestId\":\"bad\"}")
                    .statusCode(400).body("__type", containsString("ValidationException"));
        }
        for (String action : new String[] {"DescribeAgreement", "GetAgreementContacts"}) {
            rpc(action, "{\"agreementId\":\"agr-unknown\"}")
                    .statusCode(404).body("__type", containsString("ResourceNotFoundException"));
        }
    }

    @Test
    void unsupportedRegionIsRejected() {
        given()
                .contentType("application/x-amz-json-1.0")
                .header("Authorization", auth("us-west-2"))
                .header("X-Amz-Target", "AWSMPCommerceService_v20200301.SearchAgreements")
                .body("{}")
                .post("/")
                .then()
                .statusCode(400);
    }

    private static ValidatableResponse rpc(String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.0")
                .header("Authorization", auth())
                .header("X-Amz-Target", "AWSMPCommerceService_v20200301." + action)
                .body(body)
                .post("/")
                .then();
    }

    private static String auth() {
        return auth("us-east-1");
    }

    private static String auth(String region) {
        return "AWS4-HMAC-SHA256 Credential=000000000000/20260908/" + region
                + "/aws-marketplace/aws4_request";
    }
}
