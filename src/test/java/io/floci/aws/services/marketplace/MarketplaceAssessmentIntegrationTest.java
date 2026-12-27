package io.floci.aws.services.marketplace;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@QuarkusTest
class MarketplaceAssessmentIntegrationTest {
    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void saasMeteringPassesOnceEveryDimensionIsMetered() {
        String account = "111100000001";
        String product = change(account, "CreateProduct", "@1",
                "\"DetailsDocument\":{\"Description\":{\"ProductCode\":\"assess-meter\"}}");
        change(account, "AddDimensions", product,
                "\"DetailsDocument\":[{\"Key\":\"requests\",\"Types\":[\"ExternallyMetered\"]}]");
        change(account, "AddDimensions", product,
                "\"Details\":\"[{\\\"Key\\\":\\\"storage\\\",\\\"Types\\\":[\\\"ExternallyMetered\\\"]}]\"");
        change(account, "UpdateInformation", product,
                "\"DetailsDocument\":{\"Description\":{\"ProductCode\":\"assess-meter\"},\"ProductTitle\":\"Metered\"}");

        meter(account, "requests");
        describe(account, start(account, product, "SaaSMeteringSellerTesting", ""))
                .body("AssessmentResult", equalTo("FAIL"))
                .body("ControlAssessments[0].Errors.Scope[0].Value", contains("storage"));

        meter(account, "storage");
        String passed = start(account, product, "SaaSMeteringSellerTesting", "");
        describe(account, passed)
                .body("AssessmentId", equalTo(passed))
                .body("AssessmentArn", equalTo("arn:aws:aws-marketplace:us-east-1::AWSMarketplace/Assessment/" + passed))
                .body("FrameworkId", equalTo("SaaSMeteringSellerTesting@1.0"))
                .body("AssessmentTargetSummary.EntityId", equalTo(product))
                .body("AssessmentResult", equalTo("PASS"))
                .body("CreatedAt", matchesPattern("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ"))
                .body("ControlAssessments[0].VerificationSource", equalTo("AWS_VERIFIED"))
                .body("_Sequence", nullValue());

        String filter = "\"FrameworkId\":\"SaaSMeteringSellerTesting\",\"AssessmentTargetFilter\":";
        post(account, "/ListAssessments", filter + "{\"EntityId\":\"" + product + "\"}").statusCode(200)
                .body("AssessmentSummaryList.AssessmentResult", contains("PASS", "FAIL"))
                .body("AssessmentSummaryList[0].AssessmentTargetSummary.EntityId", equalTo(product));
        post(account, "/ListAssessments", filter + "{\"EntityId\":\"" + product + "\",\"ChangeSetId\":\"none\"}")
                .statusCode(200).body("AssessmentSummaryList", hasSize(0));
        post(account, "/ListAssessments", filter + "{\"EntityIds\":[\"" + product + "\"]}").statusCode(200)
                .body("AssessmentSummaryList.AssessmentId", contains(passed));
    }

    @Test
    void theCallFrameworksPassAfterTheirCalls() {
        String account = "111100000002";
        String product = change(account, "CreateProduct", "@1", "\"DetailsDocument\":{\"ProductCode\":\"assess-calls\"}");
        for (String framework : new String[] {"SaaSResolveCustomerSellerTesting", "SaaSEntitlementSellerTesting",
                "ContainerHourlyMeteringSellerTesting"}) {
            describe(account, start(account, product, framework, "")).body("AssessmentResult", equalTo("FAIL"));
        }

        json(account, "AWSMPMeteringService.ResolveCustomer", "{\"RegistrationToken\":\"token-1\"}");
        json(account, "AWSMPMeteringService.RegisterUsage", "{\"ProductCode\":\"assess-calls\",\"PublicKeyVersion\":1}");
        json(account, "AWSMPEntitlementService.GetEntitlements", "{\"ProductCode\":\"assess-calls\"}");
        for (String framework : new String[] {"SaaSResolveCustomerSellerTesting", "SaaSEntitlementSellerTesting",
                "ContainerHourlyMeteringSellerTesting"}) {
            describe(account, start(account, product, framework, "")).body("AssessmentResult", equalTo("PASS"));
        }
    }

    @Test
    void selfAttestedResultsCarryOverAndTheClientTokenIsIdempotent() {
        String account = "111100000003";
        String product = change(account, "CreateProduct", "@1", "\"DetailsDocument\":{}");
        start(account, product, "SelfAttestedSellerTesting",
                ",\"Controls\":[{\"ControlId\":\"one\",\"Input\":\"PASS\"},{\"ControlId\":\"two\",\"Input\":\"FAIL\"}]");
        String extra = ",\"ClientToken\":\"t-1\",\"Controls\":[{\"ControlId\":\"two\",\"Input\":\"PASS\"}],"
                + "\"Tags\":{\"team\":\"web\"}";
        String second = start(account, product, "SelfAttestedSellerTesting", extra);
        assertEquals(second, start(account, product, "SelfAttestedSellerTesting", extra));
        String arn = describe(account, second)
                .body("AssessmentResult", equalTo("PASS"))
                .body("ControlAssessments", hasSize(2))
                .body("ControlAssessments.VerificationSource", contains("SELF_ATTESTED", "SELF_ATTESTED"))
                .extract().path("AssessmentArn");
        post(account, "/PutResourcePolicy", "\"ResourceArn\":\"" + arn + "\",\"Policy\":\"{}\"").statusCode(404);
        post(account, "/ListTagsForResource", "\"ResourceArn\":\"" + arn + "\"").statusCode(200)
                .body("Tags[0].Key", equalTo("team"))
                .body("Tags[0].Value", equalTo("web"));
        assertNotEquals(second, start(account, product, "SelfAttestedSellerTesting", ""));
        post(account, "/StartAssessment", "\"EntityId\":\"" + product
                + "\",\"FrameworkId\":\"SelfAttestedSellerTesting\",\"ClientToken\":\"t-1\"").statusCode(422);
    }

    @Test
    void dimensionChangesUpdateTheProductsDetails() {
        String account = "111100000005";
        String product = change(account, "CreateProduct", "@1", "\"Details\":\"{\\\"ProductTitle\\\":\\\"Kept\\\"}\"");
        change(account, "AddDimensions", product, "\"DetailsDocument\":["
                + "{\"Key\":\"seats\",\"Name\":\"Old\",\"Types\":[\"Entitled\"]},"
                + "{\"Key\":\"spare\",\"Types\":[\"Entitled\"]}]");
        change(account, "UpdateDimensions", product,
                "\"DetailsDocument\":[{\"Key\":\"seats\",\"Name\":\"New\",\"Types\":[\"Entitled\"]}]");
        change(account, "RestrictDimensions", product,
                "\"DetailsDocument\":[{\"Key\":\"spare\",\"Types\":[\"Entitled\"]}]");

        given().header("Authorization", auth(account, "aws-marketplace"))
                .get("/DescribeEntity?catalog=AWSMarketplace&entityId=" + product)
                .then().statusCode(200)
                .body("DetailsDocument.ProductTitle", equalTo("Kept"))
                .body("DetailsDocument.Dimensions.Name", contains("New"))
                .body("Details", containsString("Kept"))
                .body("Details", containsString("\"Name\":\"New\""));

        for (String details : new String[] {"\"Details\":\"not json\"", "\"DetailsDocument\":{}",
                "\"DetailsDocument\":[{\"Key\":\"seats\"}]"}) {
            post(account, "/StartChangeSet", "\"ChangeSet\":[{\"ChangeType\":\"AddDimensions\",\"Entity\":{"
                    + "\"Type\":\"SaaSProduct@1.0\",\"Identifier\":\"" + product + "\"}," + details + "}]")
                    .statusCode(422).body("__type", containsString("ValidationException"));
        }
    }

    @Test
    void anUnknownEntityOrFrameworkIsRefused() {
        String account = "111100000004";
        post(account, "/StartAssessment", "\"EntityId\":\"prod-none\",\"FrameworkId\":\"SelfAttestedSellerTesting\"")
                .statusCode(404).body("__type", containsString("ResourceNotFoundException"));
        post(account, "/StartAssessment", "\"EntityId\":\"prod-none\",\"FrameworkId\":\"AMISecurity\"")
                .statusCode(422).body("__type", containsString("ValidationException"));
    }

    private static String change(String account, String type, String entity, String details) {
        String id = post(account, "/StartChangeSet", "\"ChangeSet\":[{\"ChangeType\":\"" + type
                + "\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\",\"Identifier\":\"" + entity + "\"}," + details + "}]")
                .statusCode(200).extract().path("ChangeSetId");
        return given().header("Authorization", auth(account, "aws-marketplace"))
                .get("/DescribeChangeSet?catalog=AWSMarketplace&changeSetId=" + id)
                .then().statusCode(200).extract().path("ChangeSet[0].Entity.Identifier");
    }

    private static void meter(String account, String dimension) {
        json(account, "AWSMPMeteringService.BatchMeterUsage", "{\"ProductCode\":\"assess-meter\",\"UsageRecords\":[{"
                + "\"Timestamp\":" + System.currentTimeMillis() / 1000L + ",\"Dimension\":\"" + dimension
                + "\",\"Quantity\":0,\"CustomerAWSAccountId\":\"222200000001\"}]}");
    }

    private static String start(String account, String product, String framework, String extra) {
        return post(account, "/StartAssessment", "\"EntityId\":\"" + product + "\",\"FrameworkId\":\"" + framework + "\""
                + extra).statusCode(200).body("AssessmentId", matchesPattern("assessment-[a-zA-Z0-9]+"))
                .extract().path("AssessmentId");
    }

    private static ValidatableResponse describe(String account, String id) {
        return post(account, "/DescribeAssessment", "\"AssessmentIdentifier\":\"" + id + "\"").statusCode(200);
    }

    private static ValidatableResponse post(String account, String path, String members) {
        return given().contentType("application/json").header("Authorization", auth(account, "aws-marketplace"))
                .body("{\"Catalog\":\"AWSMarketplace\"," + members + "}").post(path).then();
    }

    private static void json(String account, String target, String body) {
        given().contentType("application/x-amz-json-1.1").header("X-Amz-Target", target)
                .header("Authorization", auth(account, "aws-marketplace")).body(body).post("/").then().statusCode(200);
    }

    private static String auth(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261226/us-east-1/" + service
                + "/aws4_request, SignedHeaders=host, Signature=test";
    }
}
