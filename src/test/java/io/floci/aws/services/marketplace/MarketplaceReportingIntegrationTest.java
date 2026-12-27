package io.floci.aws.services.marketplace;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class MarketplaceReportingIntegrationTest {
    @BeforeAll static void configure() { RestAssuredJsonUtils.configureAwsContentTypes(); }

    @Test
    void getBuyerDashboardReturnsEmbeddingUrl() {
        String dashboard = "arn:aws:aws-marketplace::000000000000:AWSMarketplace/ReportingData/Agreement_V1/Dashboard/AgreementSummary_V1";
        given().contentType("application/json").header("Authorization", auth())
                .body("{\"dashboardIdentifier\":\"" + dashboard + "\",\"embeddingDomains\":[\"https://example.com\"]}")
                .post("/getBuyerDashboard").then().statusCode(200)
                .body("dashboardIdentifier", equalTo(dashboard)).body("embedUrl", notNullValue())
                .body("embeddingDomains[0]", equalTo("https://example.com"));
    }

    @Test
    void rejectsTrailingJson() {
        given().contentType("application/json").header("Authorization", auth())
                .body("{} {}")
                .post("/getBuyerDashboard").then().statusCode(400)
                .body("__type", containsString("BadRequestException"));
    }

    @Test
    void rejectsUnsupportedDashboardArn() {
        given().contentType("application/json").header("Authorization", auth())
                .body("{\"dashboardIdentifier\":\"bad\",\"embeddingDomains\":[\"https://example.com\"]}")
                .post("/getBuyerDashboard").then().statusCode(400)
                .body("__type", containsString("BadRequestException"));
    }

    @Test
    void aDataSubscriptionDeliversToTheCallersBucket() {
        String bucket = "data-subscription-" + UUID.randomUUID();
        given().header("Authorization", auth("s3")).put("/" + bucket).then().statusCode(200);
        String key = given().contentType("application/x-amz-json-1.1").header("Authorization", auth("kms"))
                .header("X-Amz-Target", "TrentService.CreateKey").body("{}").post("/")
                .then().statusCode(200).extract().path("KeyMetadata.Arn");
        String request = "{\"datasetIdentifier\":\"arn:aws:aws-marketplace::000000000000:AWSMarketplace/ReportingData/"
                + "Usage_V1/Dataset/Usage_V1\",\"deliveryMethod\":\"S3\",\"s3Arn\":\"arn:aws:s3:::" + bucket
                + "\",\"kmsKeyArn\":\"" + key + "\",\"tags\":{\"team\":\"data\"}}";

        try {
            String arn = call("createDataSubscription", request).statusCode(200).extract().path("dataSubscriptionIdentifier");
            given().header("Authorization", auth("s3")).head("/" + bucket + "/AWSDataSubscriptions/access-check.json")
                    .then().statusCode(200).header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(key));
            call("createDataSubscription", request).statusCode(409).body("__type", containsString("ConflictException"));

            String identifier = "{\"dataSubscriptionIdentifier\":\"" + arn + "\"}";
            String resource = "{\"resourceArn\":\"" + arn + "\"";
            call("getDataSubscription", identifier).statusCode(200).body("deliveryStatus", equalTo("Created"))
                    .body("kmsKeyArn", equalTo(key));
            call("listDataSubscriptions", "{}").statusCode(200)
                    .body("dataSubscriptions.dataSubscriptionIdentifier", hasItem(arn));
            call("tagResource", resource + ",\"tags\":{\"stage\":\"test\"}}").statusCode(200);
            call("untagResource", resource + ",\"tagKeys\":[\"team\"]}").statusCode(200);
            call("listTagsForResource", resource + "}").statusCode(200)
                    .body("tags.stage", equalTo("test")).body("tags.size()", equalTo(1));
            call("deleteDataSubscription", identifier).statusCode(200);
            call("getDataSubscription", identifier).statusCode(200).body("deliveryStatus", equalTo("Deleted"))
                    .body("deleteTimestamp", notNullValue());
            call("listDataSubscriptions", "{}").statusCode(200)
                    .body("dataSubscriptions.dataSubscriptionIdentifier", not(hasItem(arn)));
        } finally {
            given().header("Authorization", auth("s3")).delete("/" + bucket + "/AWSDataSubscriptions/access-check.json");
            given().header("Authorization", auth("s3")).delete("/" + bucket);
            given().contentType("application/x-amz-json-1.1").header("Authorization", auth("kms"))
                    .header("X-Amz-Target", "TrentService.ScheduleKeyDeletion")
                    .body("{\"KeyId\":\"" + key + "\",\"PendingWindowInDays\":7}").post("/");
        }
    }

    private static ValidatableResponse call(String operation, String body) {
        return given().contentType("application/json").header("Authorization", auth()).body(body)
                .post("/" + operation).then();
    }

    private static String auth(String service) {
        return auth().replace("aws-marketplace", service);
    }

    private static String auth() { return "AWS4-HMAC-SHA256 Credential=000000000000/20260908/us-east-1/aws-marketplace/aws4_request"; }
}
