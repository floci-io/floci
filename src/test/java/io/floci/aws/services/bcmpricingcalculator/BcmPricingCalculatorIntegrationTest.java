package io.floci.aws.services.bcmpricingcalculator;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class BcmPricingCalculatorIntegrationTest {
    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String TARGET = "AWSBCMPricingCalculator.";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void setup() { RestAssuredJsonUtils.configureAwsContentTypes(); }

    @Test
    void workloadEstimateLifecyclePricesUsage() {
        String id = given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body("""
                        {"name":"estimate-one","clientToken":"estimate-token-1","rateType":"BEFORE_DISCOUNTS"}
                        """)
            .when().post("/")
            .then().statusCode(200)
                .body("status", equalTo("VALID"))
                .body("createdAt", instanceOf(Number.class))
                .body("expiresAt", instanceOf(Number.class))
                .body("rateTimestamp", instanceOf(Number.class))
                .body("costCurrency", equalTo("USD"))
                .extract().path("id");

        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "BatchCreateWorkloadEstimateUsage")
                .body("""
                        {"workloadEstimateId":"%s","clientToken":"usage-token-1","usage":[{
                          "serviceCode":"AmazonEC2","usageType":"BoxUsage:t3.micro","operation":"",
                          "key":"ec2a","usageAccountId":"000000000000","group":"compute","amount":730
                        }]}
                        """.formatted(id))
            .when().post("/")
            .then().statusCode(200)
                .body("errors", empty())
                .body("items.size()", equalTo(1))
                .body("items[0].status", equalTo("VALID"))
                .body("items[0].cost", equalTo(7.592f));

        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "GetWorkloadEstimate")
                .body("{\"identifier\":\"" + id + "\"}")
            .when().post("/")
            .then().statusCode(200)
                .body("status", equalTo("VALID"))
                .body("totalCost", equalTo(7.592f));

        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "DeleteWorkloadEstimate")
                .body("{\"identifier\":\"" + id + "\"}")
            .when().post("/")
            .then().statusCode(200);
    }

    @Test
    void createIsIdempotentByClientToken() {
        String body = "{\"name\":\"idem-estimate\",\"clientToken\":\"same-token\"}";
        String first = given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body(body).when().post("/").then().statusCode(200).extract().path("id");
        String second = given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body(body).when().post("/").then().statusCode(200).extract().path("id");
        Assertions.assertEquals(first, second);
    }
    @Test
    void tokenConflictAndIdempotentDeleteMatchAwsContract() {
        String firstBody = "{\"name\":\"token-one\",\"clientToken\":\"conflict-token\"}";
        String id = given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body(firstBody).when().post("/").then().statusCode(200).extract().path("id");

        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body("{\"name\":\"token-two\",\"clientToken\":\"conflict-token\"}")
            .when().post("/").then().statusCode(400).body("__type", containsString("ConflictException"));

        String deleteBody = "{\"identifier\":\"" + id + "\"}";
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "DeleteWorkloadEstimate")
                .body(deleteBody).when().post("/").then().statusCode(200);
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "DeleteWorkloadEstimate")
                .body(deleteBody).when().post("/").then().statusCode(200);
    }

    @Test
    void estimatesAreAccountIsolated() {
        String accountA = "AWS4-HMAC-SHA256 Credential=111111111111/20260911/us-east-1/bcm-pricing-calculator/aws4_request";
        String accountB = "AWS4-HMAC-SHA256 Credential=222222222222/20260911/us-east-1/bcm-pricing-calculator/aws4_request";
        String id = given().contentType(CONTENT_TYPE).header("Authorization", accountA)
                .header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body("{\"name\":\"account-a\"}")
            .when().post("/").then().statusCode(200).extract().path("id");

        given().contentType(CONTENT_TYPE).header("Authorization", accountB)
                .header("X-Amz-Target", TARGET + "GetWorkloadEstimate")
                .body("{\"identifier\":\"" + id + "\"}")
            .when().post("/").then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void createAcceptsUpToTwoHundredTagsAndRejectsMore() {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = 0; i < 200; i++) {
            tags.put("tag" + i, "value");
        }
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body(Map.of("name", "two-hundred-tags", "tags", tags))
            .when().post("/").then().statusCode(200);

        tags.put("tag200", "value");
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + "CreateWorkloadEstimate")
                .body(Map.of("name", "too-many-tags", "tags", tags))
            .when().post("/").then().statusCode(400)
                .body("__type", containsString("ValidationException"));
    }

    @Test
    void anEstimateIsListedRenamedTaggedAndItsUsageChanged() {
        String name = "listed-" + UUID.randomUUID();
        String id = call("CreateWorkloadEstimate", Map.of("name", name, "tags", Map.of("env", "test")))
                .statusCode(200).extract().path("id");
        cleanup.register(() -> call("DeleteWorkloadEstimate", Map.of("identifier", id)).statusCode(200));
        Map<String, Object> ofEstimate = Map.of("workloadEstimateId", id);
        String usage = call("BatchCreateWorkloadEstimateUsage", Map.of("workloadEstimateId", id, "usage",
                List.of(Map.of("serviceCode", "AmazonEC2", "usageType", "BoxUsage:t3.micro", "operation", "",
                        "key", "k1", "usageAccountId", "000000000000", "amount", 24))))
                .statusCode(200).body("items[0].key", equalTo("k1")).body("items[0].location", equalTo("us-east-1"))
                .extract().path("items[0].id");

        call("ListWorkloadEstimateUsage", ofEstimate).statusCode(200).body("items.id", equalTo(List.of(usage)))
                .body("items[0].cost", equalTo(0.2496f)).body("items[0]", not(hasKey("key")));
        call("BatchUpdateWorkloadEstimateUsage", Map.of("workloadEstimateId", id, "usage",
                List.of(Map.of("id", usage, "amount", 48)))).statusCode(200).body("errors", empty())
                .body("items[0].cost", equalTo(0.4992f)).body("items[0]", not(hasKey("key")));
        String renamed = "renamed-" + UUID.randomUUID();
        call("UpdateWorkloadEstimate", Map.of("identifier", id, "name", renamed, "expiresAt", 1830000000))
                .statusCode(200).body("name", equalTo(renamed)).body("totalCost", equalTo(0.4992f));
        call("ListWorkloadEstimates", Map.of("filters", List.of(Map.of("name", "NAME", "values", List.of(renamed))),
                "expiresAtFilter", Map.of("afterTimestamp", 1829999999, "beforeTimestamp", 1830000001)))
                .statusCode(200).body("items.id", equalTo(List.of(id))).body("$", not(hasKey("nextToken")));

        String arn = "arn:aws:bcm-pricing-calculator::000000000000:workload-estimate/" + id;
        call("TagResource", Map.of("arn", arn, "tags", Map.of("owner", "probe"))).statusCode(200);
        call("UntagResource", Map.of("arn", arn, "tagKeys", List.of("env"))).statusCode(200);
        call("ListTagsForResource", Map.of("arn", arn)).statusCode(200)
                .body("tags", equalTo(Map.of("owner", "probe")));

        call("BatchDeleteWorkloadEstimateUsage", Map.of("workloadEstimateId", id, "ids", List.of(usage)))
                .statusCode(200).body("errors", empty());
        call("ListWorkloadEstimateUsage", ofEstimate).statusCode(200).body("items", empty());
    }

    @Test
    void preferencesAreUpdatedPerAccount() {
        String account = TestAccounts.randomId();
        given().header("Authorization", EnforcementFixtures.auth(account, "bcm-pricing-calculator")).contentType(CONTENT_TYPE)
                .header("X-Amz-Target", TARGET + "UpdatePreferences")
                .body(Map.of("managementAccountRateTypeSelections", List.of("AFTER_DISCOUNTS")))
            .when().post("/").then().statusCode(200)
                .body("managementAccountRateTypeSelections", equalTo(List.of("AFTER_DISCOUNTS")))
                .body("memberAccountRateTypeSelections", equalTo(List.of("BEFORE_DISCOUNTS")));
        call("GetPreferences", Map.of()).statusCode(200)
                .body("$", equalTo(Map.of("memberAccountRateTypeSelections", List.of("BEFORE_DISCOUNTS"))));
    }

    /** The refusals AWS was recorded answering with. */
    @Test
    void refusalsAreWordedAsAwsWordsThem() {
        String unknown = UUID.randomUUID().toString();
        String notFound = "The requested WorkloadEstimate was not found. Check the WorkloadEstimate ID and try again.";
        call("ListWorkloadEstimateUsage", Map.of("workloadEstimateId", unknown)).statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException")).body("message", equalTo(notFound))
                .body("resourceId", equalTo(unknown)).body("resourceType", equalTo("WorkloadEstimate"));
        call("ListTagsForResource", Map.of("arn",
                "arn:aws:bcm-pricing-calculator::000000000000:workload-estimate/" + unknown)).statusCode(400)
                .body("message", equalTo("Resource not found"));
        call("CreateWorkloadEstimate", Map.of("name", "invalid name with spaces!")).statusCode(400)
                .body("message", equalTo("1 validation error detected: Value at 'name' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [a-zA-Z0-9-]+"))
                .body("reason", equalTo("fieldValidationFailed"))
                .body("fieldList", equalTo(List.of(Map.of("name", "name", "message",
                        "Value [redacted] failed to satisfy constraint: "
                                + "Member must satisfy regular expression pattern: [a-zA-Z0-9-]+"))));
        call("BatchCreateWorkloadEstimateUsage", Map.of("workloadEstimateId", unknown, "usage",
                Collections.nCopies(26, Map.of("serviceCode", "AmazonEC2", "usageType", "BoxUsage:t3.micro",
                        "operation", "", "key", "k", "usageAccountId", "000000000000", "amount", 1))))
                .statusCode(400).body("message", equalTo("1 validation error detected: Value at 'usage' failed to "
                        + "satisfy constraint: Member must have length less than or equal to 25"));
        call("ListWorkloadEstimates", Map.of("maxResults", "one")).statusCode(400)
                .body("__type", equalTo("SerializationException"));
    }

    private static ValidatableResponse call(String operation, Map<String, ?> body) {
        return given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET + operation).body(body)
                .when().post("/").then();
    }

}
