package io.floci.aws.services.xray;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * X-Ray routes are rewritten onto an internal prefix before the IAM filter runs, so this proves the
 * rewrite does not take a request out of IAM's reach: a key with no policy is refused on the same
 * paths a key with {@code xray:*} is allowed through.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class XrayIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "741686000030";
    private static final String TRACE_ID = "1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b";

    @TestHTTPResource("/")
    URI baseUri;

    private final PartitionCleanup cleanup = new PartitionCleanup();

    @RegisterExtension
    final AfterAllCallback classCleanup = cleanup::afterEach;

    private String deniedKey;
    private String allowedKey;

    @BeforeAll
    void createKeys() {
        deniedKey = userWithPolicy(null);
        allowedKey = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"xray:*","Resource":"*"}]}
                """);
    }

    @Test
    void aKeyWithoutAPolicyCannotWriteSegments() {
        given().header("Authorization", auth(deniedKey, "xray"))
                .contentType("application/json").body(segmentBody())
                .when().post("/TraceSegments")
                .then().statusCode(403);
    }

    @Test
    void aKeyWithoutAPolicyCannotReadSamplingRules() {
        given().header("Authorization", auth(deniedKey, "xray"))
                .contentType("application/json").body("{}")
                .when().post("/GetSamplingRules")
                .then().statusCode(403);
    }

    @Test
    void aKeyWithoutAPolicyCannotListGroups() {
        given().header("Authorization", auth(deniedKey, "xray"))
                .contentType("application/json").body("{}")
                .when().post("/Groups")
                .then().statusCode(403);
    }

    @Test
    void aKeyWithXrayAllowCanListGroups() {
        given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json").body("{}")
                .when().post("/Groups")
                .then().statusCode(200).body("Groups[0].GroupName", equalTo("Default"));
    }

    @Test
    void aKeyWithXrayAllowWritesAndReads() {
        given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json").body(segmentBody())
                .when().post("/TraceSegments")
                .then().statusCode(200).body("UnprocessedTraceSegments.size()", equalTo(0));

        given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json").body("{}")
                .when().post("/GetSamplingRules")
                .then().statusCode(200);
    }

    @Test
    void aKeyAllowedToListTagsIsRefusedTheCallsThatChangeThem() {
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":["xray:CreateSamplingRule","xray:ListTagsForResource"],"Resource":"*"}]}
                """);
        String name = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = "arn:aws:xray:us-east-1:" + ACCOUNT + ":sampling-rule/" + name;

        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json")
                .body(ruleBody(name, ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"orders\"}]"))
                .when().post("/CreateSamplingRule")
                .then().statusCode(403);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body(ruleBody(name, ""))
                .when().post("/CreateSamplingRule")
                .then().statusCode(200);

        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body("{\"ResourceARN\":\"" + arn + "\"}")
                .when().post("/ListTagsForResource")
                .then().statusCode(200).body("Tags.size()", equalTo(0));
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json")
                .body("{\"ResourceARN\":\"" + arn + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"orders\"}]}")
                .when().post("/TagResource")
                .then().statusCode(403);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body("{\"ResourceARN\":\"" + arn + "\",\"TagKeys\":[\"team\"]}")
                .when().post("/UntagResource")
                .then().statusCode(403);
    }

    @Test
    void aKeyAllowedTheTagCallsOnOneRuleTagsItAndNoOther() {
        String name = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String other = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = "arn:aws:xray:us-east-1:" + ACCOUNT + ":sampling-rule/" + name;
        String otherArn = "arn:aws:xray:us-east-1:" + ACCOUNT + ":sampling-rule/" + other;
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":["xray:CreateSamplingRule","xray:TagResource","xray:UntagResource"],"Resource":"%s"}]}
                """.formatted(arn));
        given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json").body(ruleBody(other, ""))
                .when().post("/CreateSamplingRule")
                .then().statusCode(200);

        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body(ruleBody(name, ""))
                .when().post("/CreateSamplingRule")
                .then().statusCode(200);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json")
                .body("{\"ResourceARN\":\"" + arn + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"orders\"}]}")
                .when().post("/TagResource")
                .then().statusCode(200);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body("{\"ResourceARN\":\"" + arn + "\",\"TagKeys\":[\"team\"]}")
                .when().post("/UntagResource")
                .then().statusCode(200);

        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json")
                .body("{\"ResourceARN\":\"" + otherArn + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"orders\"}]}")
                .when().post("/TagResource")
                .then().statusCode(403);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body("{\"ResourceARN\":\"" + otherArn + "\",\"TagKeys\":[\"team\"]}")
                .when().post("/UntagResource")
                .then().statusCode(403);
    }

    @Test
    void aDenyOnAResourceTagHoldsWhileTheRuleCarriesTheTag() {
        String name = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = "arn:aws:xray:us-east-1:" + ACCOUNT + ":sampling-rule/" + name;
        given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json")
                .body(ruleBody(name, ",\"Tags\":[{\"Key\":\"protected\",\"Value\":\"true\"}]"))
                .when().post("/CreateSamplingRule")
                .then().statusCode(200);
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"xray:*","Resource":"*"},
                 {"Effect":"Deny","Action":"xray:DeleteSamplingRule","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/protected":"true"}}}]}
                """);

        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body("{\"RuleName\":\"" + name + "\"}")
                .when().post("/DeleteSamplingRule")
                .then().statusCode(403);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body("{\"ResourceARN\":\"" + arn + "\",\"TagKeys\":[\"protected\"]}")
                .when().post("/UntagResource")
                .then().statusCode(200);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json").body("{\"RuleName\":\"" + name + "\"}")
                .when().post("/DeleteSamplingRule")
                .then().statusCode(200);
    }

    @Test
    void anAllowOnAResourceTagAdmitsOnlyTheTaggedRule() {
        String tagged = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String untagged = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json")
                .body(ruleBody(tagged, ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"orders\"}]"))
                .when().post("/CreateSamplingRule")
                .then().statusCode(200);
        given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json").body(ruleBody(untagged, ""))
                .when().post("/CreateSamplingRule")
                .then().statusCode(200);
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"xray:UpdateSamplingRule",
                 "Resource":"*","Condition":{"StringEquals":{"aws:ResourceTag/team":"orders"}}}]}
                """);

        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json")
                .body("{\"SamplingRuleUpdate\":{\"RuleName\":\"" + tagged + "\",\"Priority\":7}}")
                .when().post("/UpdateSamplingRule")
                .then().statusCode(200);
        given().header("Authorization", auth(key, "xray"))
                .contentType("application/json")
                .body("{\"SamplingRuleUpdate\":{\"RuleName\":\"" + untagged + "\",\"Priority\":7}}")
                .when().post("/UpdateSamplingRule")
                .then().statusCode(403);
    }

    /** A request names a group by its name, a policy by the ARN with the ID the group was given. */
    @Test
    void aUserReachesTheGroupsItsPolicyNamesByArnOrTag() {
        String named = createGroup("");
        String tagged = createGroup(",\"Tags\":[{\"Key\":\"team\",\"Value\":\"orders\"}]");
        String other = createGroup("");
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":"xray:GetGroup","Resource":"%s"},
                 {"Effect":"Allow","Action":"xray:GetGroup","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"orders"}}}]}
                """.formatted(named));

        for (String arn : List.of(named, tagged)) {
            getGroup(key, "GroupName", arn.split("/")[1]).statusCode(200).body("Group.GroupARN", equalTo(arn));
            getGroup(key, "GroupARN", arn).statusCode(200);
        }
        getGroup(key, "GroupName", other.split("/")[1]).statusCode(403);
        getGroup(key, "GroupARN", other).statusCode(403);
    }

    private ValidatableResponse getGroup(String key, String member, String value) {
        return given().header("Authorization", auth(key, "xray")).contentType("application/json")
                .body("{\"" + member + "\":\"" + value + "\"}").post("/GetGroup").then();
    }

    private String createGroup(String tags) {
        String name = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = given().header("Authorization", auth(allowedKey, "xray")).contentType("application/json")
                .body("{\"GroupName\":\"" + name + "\"" + tags + "}").post("/CreateGroup")
                .then().statusCode(200).extract().path("Group.GroupARN");
        cleanup.register(() -> given().header("Authorization", auth(allowedKey, "xray"))
                .contentType("application/json").body("{\"GroupARN\":\"" + arn + "\"}").post("/DeleteGroup")
                .then().statusCode(200));
        return arn;
    }

    private static String ruleBody(String name, String tags) {
        return "{\"SamplingRule\":{\"RuleName\":\"" + name + "\",\"Priority\":5,\"FixedRate\":0.5,"
                + "\"ReservoirSize\":1,\"ServiceName\":\"*\",\"ServiceType\":\"*\",\"Host\":\"*\","
                + "\"HTTPMethod\":\"*\",\"URLPath\":\"*\",\"Version\":1}" + tags + "}";
    }

    private static String segmentBody() {
        double now = Instant.now().getEpochSecond();
        String document = "{\"trace_id\":\"" + TRACE_ID + "\",\"id\":\"0f1e2d3c4b5a6978\","
                + "\"name\":\"iam-probe\",\"start_time\":" + now + ",\"end_time\":" + (now + 1) + "}";
        return "{\"TraceSegmentDocuments\":[\"" + document.replace("\"", "\\\"") + "\"]}";
    }

    private String userWithPolicy(String policy) {
        String user = "xray-iam-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        if (policy != null) {
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "xray", policy);
        }
        return key;
    }
}
