package io.floci.aws.services.bcmpricingcalculator;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BcmPricingCalculatorEnforcementIntegrationTest {

    private static final String SERVICE = "bcm-pricing-calculator";

    @TestHTTPResource("/")
    static URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** The condition reads the tags the estimate has at the time of the request. */
    @Test
    void aUserReachesAWorkloadEstimateWhileItHasTheTagItsPolicyAsksFor() {
        String account = TestAccounts.randomId();
        String root = auth(account, SERVICE);
        String id = call(root, "CreateWorkloadEstimate", Map.of("name", uniqueName("tags")))
                .statusCode(200).extract().path("id");
        cleanup.register(() -> call(root, "DeleteWorkloadEstimate", Map.of("identifier", id)).statusCode(200));
        String arn = "arn:aws:bcm-pricing-calculator::" + account + ":workload-estimate/" + id;
        String user = uniqueName("estimates");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(account, "iam"), user);
        putUserPolicy(endpoint.getPort(), auth(account, "iam"), user, "blue", policyOf("""
                {"Effect":"Allow","Action":"bcm-pricing-calculator:GetWorkloadEstimate","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}"""));
        String caller = auth(credentials.accessKeyId(), SERVICE);

        refused(caller, id);
        call(root, "TagResource", Map.of("arn", arn, "tags", Map.of("team", "blue"))).statusCode(200);
        call(caller, "GetWorkloadEstimate", Map.of("identifier", id)).statusCode(200).body("id", equalTo(id));
        call(root, "TagResource", Map.of("arn", arn, "tags", Map.of("team", "red"))).statusCode(200);
        refused(caller, id);
    }

    private static void refused(String caller, String id) {
        call(caller, "GetWorkloadEstimate", Map.of("identifier", id)).statusCode(400)
                .body("message", containsString("not authorized to perform: bcm-pricing-calculator:GetWorkloadEstimate"));
    }

    private static ValidatableResponse call(String auth, String operation, Map<String, ?> body) {
        return given().header("Authorization", auth).header("X-Amz-Target", "AWSBCMPricingCalculator." + operation)
                .contentType("application/x-amz-json-1.0").body(body).post("/").then();
    }
}
