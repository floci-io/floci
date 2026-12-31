package io.floci.aws.services.accessanalyzer;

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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ArchiveRulesEnforcementIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static final String RULE = "{\"ruleName\":\"%s\","
            + "\"filter\":{\"resourceType\":{\"eq\":[\"AWS::S3::Bucket\"]}}}";

    @TestHTTPResource("/")
    static URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** A rule is checked on its own ARN, and an analyzer's tags on the analyzer. */
    @Test
    void aUserReachesOnlyTheRuleAndTheAnalyzerItsPolicyNames() {
        String account = TestAccounts.randomId();
        String root = auth(account, "access-analyzer");
        String arn = given().header("Authorization", root).contentType("application/json")
                .body("{\"analyzerName\":\"a\",\"type\":\"ACCOUNT\"}").put("/analyzer")
                .then().statusCode(200).extract().path("arn");
        cleanup.register(() -> given().header("Authorization", root).delete("/analyzer/a").then().statusCode(200));
        String user = uniqueName("archive-rules");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(account, "iam"), user);
        putUserPolicy(endpoint.getPort(), auth(account, "iam"), user, "rules", policyOf(
                statement("Allow", "access-analyzer:CreateArchiveRule", arn + "/archive-rule/mine") + ","
                        + statement("Allow", "access-analyzer:ListTagsForResource", arn)));
        String caller = auth(credentials.accessKeyId(), "access-analyzer");

        create(caller, "mine").statusCode(200);
        create(caller, "theirs").statusCode(403).body("__type", equalTo("AccessDeniedException"));
        String tags = "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
        given().urlEncodingEnabled(false).header("Authorization", caller).get(tags).then().statusCode(200);
        given().urlEncodingEnabled(false).header("Authorization", caller).contentType("application/json")
                .body("{\"tags\":{\"team\":\"data\"}}").post(tags)
                .then().statusCode(403).body("__type", equalTo("AccessDeniedException"));
        given().header("Authorization", root).get("/analyzer/a/archive-rule")
                .then().statusCode(200).body("archiveRules.ruleName", equalTo(List.of("mine")));
    }

    private static ValidatableResponse create(String auth, String rule) {
        return given().header("Authorization", auth).contentType("application/json").body(RULE.formatted(rule))
                .put("/analyzer/a/archive-rule").then();
    }
}
