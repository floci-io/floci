package io.floci.aws.services.xray;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/** The groups, encryption setting and resource policies of an account, each test in an account of its own. */
@QuarkusTest
class XraySettingsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String INVALID = "InvalidRequestException";
    private static final String GRANT = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},\
            "Action":"xray:PutTraceSegments","Resource":"*"}]}""";

    private final String account = TestAccounts.randomId();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aGroupIsCreatedReadChangedAndDeleted() {
        String arn = call("CreateGroup", """
                {"GroupName":"slow","FilterExpression":"responsetime > 3"}""").statusCode(200)
                .body("Group.GroupName", equalTo("slow"))
                .body("Group.FilterExpression", equalTo("responsetime > 3"))
                .body("Group.InsightsConfiguration.InsightsEnabled", equalTo(false))
                .body("Group.InsightsConfiguration.NotificationsEnabled", equalTo(false))
                .body("Group.GroupARN", matchesPattern("arn:aws:xray:us-east-1:" + account + ":group/slow/[^/]+"))
                .extract().path("Group.GroupARN");

        refused(INVALID, "slow already exists", "CreateGroup", "{\"GroupName\":\"slow\"}");
        refused(INVALID, "Default already exists", "CreateGroup", "{\"GroupName\":\"Default\"}");
        call("Groups", "{}").statusCode(200).body("Groups.GroupName", equalTo(List.of("Default", "slow")));
        call("UpdateGroup", """
                {"GroupARN":"%s","InsightsConfiguration":{"InsightsEnabled":true,"NotificationsEnabled":true}}"""
                .formatted(arn)).statusCode(200)
                .body("Group.FilterExpression", equalTo("responsetime > 3"))
                .body("Group.InsightsConfiguration.NotificationsEnabled", equalTo(true));
        call("UpdateGroup", """
                {"GroupName":"slow","FilterExpression":"responsetime > 7",
                 "InsightsConfiguration":{"InsightsEnabled":false}}""").statusCode(200)
                .body("Group.GroupARN", equalTo(arn))
                .body("Group.InsightsConfiguration.NotificationsEnabled", equalTo(false));
        refused(INVALID, "Notifications can be enabled for Insights enabled group only", "UpdateGroup",
                "{\"GroupName\":\"slow\",\"InsightsConfiguration\":{\"NotificationsEnabled\":true}}");
        call("GetGroup", "{\"GroupName\":\"slow\"}").statusCode(200)
                .body("Group.FilterExpression", equalTo("responsetime > 7"));

        refused(INVALID, "Provide either GroupName or GroupARN", "GetGroup",
                "{\"GroupName\":\"slow\",\"GroupARN\":\"" + arn + "\"}");
        refused(INVALID, "Invalid GroupARN", "DeleteGroup", "{\"GroupARN\":\"g\"}");

        call("DeleteGroup", "{\"GroupName\":\"slow\"}").statusCode(200).body("$", anEmptyMap());
        for (String request : List.of("{\"GroupName\":\"slow\"}", "{\"GroupARN\":\"" + arn + "\"}")) {
            for (String operation : List.of("GetGroup", "UpdateGroup", "DeleteGroup")) {
                refused(INVALID, "Group not found", operation, request);
            }
        }
    }

    @Test
    void theDefaultGroupKeepsItsTracesAndTakesInsights() {
        call("UpdateGroup", "{\"GroupName\":\"Default\",\"InsightsConfiguration\":{\"InsightsEnabled\":true}}")
                .statusCode(200).body("Group.GroupARN", equalTo("arn:aws:xray:us-east-1:" + account + ":group/Default"));
        refused(INVALID, "The filter expression of the Default group cannot be changed", "UpdateGroup",
                "{\"GroupName\":\"Default\",\"FilterExpression\":\"error\"}");
        refused(INVALID, "The Default group cannot be deleted", "DeleteGroup", "{\"GroupName\":\"Default\"}");
        call("Groups", "{}").statusCode(200).body("Groups.GroupName", equalTo(List.of("Default")))
                .body("Groups[0].InsightsConfiguration.InsightsEnabled", equalTo(true));
    }

    @Test
    void requestsAreCheckedAgainstTheModel() {
        refused(INVALID, "GroupName or GroupARN is required", "GetGroup", "{}");
        for (String request : List.of("{}", "{\"GroupName\":\"" + "g".repeat(33) + "\"}")) {
            call("CreateGroup", request).statusCode(400).body("__type", equalTo(INVALID));
        }
        call("CreateGroup", "{\"GroupName\":7}").statusCode(400).body("__type", equalTo("SerializationException"));
        call("CreateGroup", "{").statusCode(400).body("__type", equalTo("SerializationException"));
        call("PutEncryptionConfig", "{\"Type\":\"AES\"}").statusCode(400).body("__type", equalTo(INVALID));
        call("Groups", "{}").statusCode(200).body("Groups.GroupName", equalTo(List.of("Default")));
    }

    @Test
    void aRegionHoldsTwentyFiveGroups() {
        IntStream.range(0, 25).forEach(i -> call("CreateGroup", "{\"GroupName\":\"g" + i + "\"}").statusCode(200));

        refused(INVALID, "An account can have at most 25 groups in a Region", "CreateGroup",
                "{\"GroupName\":\"one-more\"}");
    }

    @Test
    void aGroupNarrowsTheServiceGraphAndTheSummaries() {
        double now = Instant.now().getEpochSecond();
        trace("1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b", "orders", now, now + 5);
        trace("1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7c", "users", now, now + 1);
        String arn = call("CreateGroup", "{\"GroupName\":\"slow\",\"FilterExpression\":\"duration > 3\"}")
                .statusCode(200).extract().path("Group.GroupARN");
        call("CreateGroup", "{\"GroupName\":\"nested\",\"FilterExpression\":\"group.name = \\\"slow\\\"\"}")
                .statusCode(200);
        String window = "\"StartTime\":" + (long) (now - 10) + ",\"EndTime\":" + (long) (now + 10);

        for (String group : List.of("\"GroupName\":\"slow\"", "\"GroupARN\":\"" + arn + "\"")) {
            call("ServiceGraph", "{" + window + "," + group + "}").statusCode(200)
                    .body("Services.Name", equalTo(List.of("orders")));
        }
        call("ServiceGraph", "{" + window + ",\"GroupName\":\"Default\"}").statusCode(200)
                .body("Services.size()", equalTo(2));
        refused(INVALID, "Group not found.", "ServiceGraph", "{" + window + ",\"GroupName\":\"gone\"}");

        summaries(window, "group.name = \"slow\"").body("TraceSummaries.EntryPoint.Name", equalTo(List.of("orders")));
        summaries(window, "group.arn != \"" + arn + "\"")
                .body("TraceSummaries.EntryPoint.Name", equalTo(List.of("users")));
        summaries(window, "group.name = \"slow\" AND service(\"users\")").body("TraceSummaries", empty());
        for (String unusable : List.of("group.name = \"gone\"", "group.name > \"slow\"", "group.name = \"nested\"")) {
            call("TraceSummaries", "{" + window + ",\"FilterExpression\":" + quoted(unusable) + "}").statusCode(400)
                    .body("__type", equalTo(INVALID));
        }
    }

    @Test
    void aGroupIsTaggedByItsArn() {
        String arn = call("CreateGroup", """
                {"GroupName":"tagged","Tags":[{"Key":"team","Value":"orders"}]}""").statusCode(200)
                .extract().path("Group.GroupARN");
        String resource = "{\"ResourceARN\":\"" + arn + "\"";

        call("TagResource", resource + ",\"Tags\":[{\"Key\":\"env\",\"Value\":\"test\"}]}").statusCode(200);
        call("UntagResource", resource + ",\"TagKeys\":[\"team\"]}").statusCode(200);
        String many = String.join(",", IntStream.range(0, 50)
                .mapToObj(i -> "{\"Key\":\"key-" + i + "\",\"Value\":\"v\"}").toList());
        refused(INVALID, "The resultant tag set must not have more than 50 user tags.", "CreateGroup",
                "{\"GroupName\":\"over\",\"Tags\":[" + many + ",{\"Key\":\"one-more\",\"Value\":\"v\"}]}");
        refused("TooManyTagsException", "A group takes at most 50 tags.", "TagResource",
                resource + ",\"Tags\":[" + many + "]}");
        call("ListTagsForResource", resource + "}").statusCode(200)
                .body("Tags.Key", equalTo(List.of("env"))).body("Tags.Value", equalTo(List.of("test")));
        call("UpdateGroup", "{\"GroupName\":\"tagged\",\"FilterExpression\":\"error\"}").statusCode(200);
        call("ListTagsForResource", resource + "}").statusCode(200).body("Tags.Key", equalTo(List.of("env")));

        call("DeleteGroup", "{\"GroupName\":\"tagged\"}").statusCode(200);
        call("ListTagsForResource", resource + "}").statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void tracesAreEncryptedWithAKeyOfTheAccountOrNone() {
        call("EncryptionConfig", "").statusCode(200).body("EncryptionConfig.Type", equalTo("NONE"))
                .body("EncryptionConfig.Status", equalTo("ACTIVE")).body("EncryptionConfig", not(hasKey("KeyId")));
        String key = key("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String arn = "arn:aws:kms:us-east-1:" + account + ":key/" + key;

        call("PutEncryptionConfig", "{\"Type\":\"KMS\",\"KeyId\":\"" + key + "\"}").statusCode(200)
                .body("EncryptionConfig.Status", equalTo("UPDATING")).body("EncryptionConfig.KeyId", equalTo(arn));
        call("EncryptionConfig", "").statusCode(200).body("EncryptionConfig.Type", equalTo("KMS"))
                .body("EncryptionConfig.Status", equalTo("ACTIVE")).body("EncryptionConfig.KeyId", equalTo(arn));
        for (String request : List.of("{\"Type\":\"KMS\"}", "{\"Type\":\"NONE\",\"KeyId\":\"" + key + "\"}",
                "{\"Type\":\"KMS\",\"KeyId\":\"alias/gone\"}",
                "{\"Type\":\"KMS\",\"KeyId\":\"" + key("RSA_2048", "ENCRYPT_DECRYPT") + "\"}")) {
            call("PutEncryptionConfig", request).statusCode(400).body("__type", equalTo(INVALID));
        }
        call("EncryptionConfig", "").statusCode(200).body("EncryptionConfig.KeyId", equalTo(arn));

        call("PutEncryptionConfig", "{\"Type\":\"KMS\",\"KeyId\":\"alias/aws/xray\"}").statusCode(200)
                .body("EncryptionConfig.KeyId", matchesPattern("arn:aws:kms:us-east-1:" + account + ":key/.+"));
        call("PutEncryptionConfig", "{\"Type\":\"NONE\"}").statusCode(200);
        call("EncryptionConfig", "").statusCode(200).body("EncryptionConfig", not(hasKey("KeyId")));
    }

    @Test
    void aResourcePolicyIsReplacedByItsLatestRevision() {
        policy("grant", GRANT, "").statusCode(200).body("ResourcePolicy.PolicyName", equalTo("grant"))
                .body("ResourcePolicy.PolicyDocument", equalTo(GRANT))
                .body("ResourcePolicy.PolicyRevisionId", equalTo("1"))
                .body("ResourcePolicy", hasKey("LastUpdatedTime"));
        for (String revision : List.of("0", "2")) {
            policy("grant", GRANT, ",\"PolicyRevisionId\":\"" + revision + "\"").statusCode(400)
                    .body("__type", equalTo("InvalidPolicyRevisionIdException")).body("message",
                            equalTo("Another concurrent request has modified the resource policy grant"));
        }
        policy("grant", GRANT, ",\"PolicyRevisionId\":\"1\"").statusCode(200)
                .body("ResourcePolicy.PolicyRevisionId", equalTo("2"));
        policy("grant", GRANT, "").statusCode(200).body("ResourcePolicy.PolicyRevisionId", equalTo("3"));

        call("DeleteResourcePolicy", "{\"PolicyName\":\"grant\",\"PolicyRevisionId\":\"2\"}").statusCode(400)
                .body("__type", equalTo("InvalidPolicyRevisionIdException")).body("message",
                        equalTo("Another concurrent request has modified or deleted the resource policy grant"));
        call("ListResourcePolicies", "{}").statusCode(200)
                .body("ResourcePolicies.PolicyRevisionId", equalTo(List.of("3")));
        call("DeleteResourcePolicy", "{\"PolicyName\":\"grant\"}").statusCode(200).body("$", anEmptyMap());
        call("ListResourcePolicies", "{}").statusCode(200).body("ResourcePolicies", empty());
        refused(INVALID, "The resource policy grant does not exist.", "DeleteResourcePolicy",
                "{\"PolicyName\":\"grant\"}");
    }

    @Test
    void aResourcePolicyXrayCannotKeepIsRefused() {
        for (String malformed : List.of("{Statement: allow", " ", "[]", "{\"Version\":\"2012-10-17\"}",
                "{\"Statement\":{}}", GRANT.replace("\"Effect\":\"Allow\",", ""), GRANT.replace("Principal", "Whom"),
                GRANT.replace("Action", "Does"), GRANT.replace("Allow", "allow"))) {
            policy("bad", malformed, "").statusCode(400).body("__type", equalTo("MalformedPolicyDocumentException"))
                    .body("message", nullValue());
        }
        policy("bad", GRANT + " ".repeat(5 * 1024 - GRANT.length() + 1), "").statusCode(400)
                .body("__type", equalTo("PolicySizeLimitExceededException"));
        String lockout = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",\
                "Action":"xray:PutResourcePolicy","Resource":"*"}]}""";
        policy("bad", lockout, "").statusCode(400).body("__type", equalTo("LockoutPreventionException"))
                .body("message", equalTo("The new resource policy will not allow the caller of this request to call "
                        + "PutResourcePolicy in the future."));
        call("ListResourcePolicies", "{}").statusCode(200).body("ResourcePolicies", empty());

        policy("lockout", lockout, ",\"BypassPolicyLockoutCheck\":true").statusCode(200);
        IntStream.range(0, 4).forEach(i -> policy("p" + i, GRANT, "").statusCode(200));
        policy("sixth", GRANT, "").statusCode(400).body("__type", equalTo("PolicyCountLimitExceededException"));
        policy("p0", GRANT, "").statusCode(200);
        call("ListResourcePolicies", "{}").statusCode(200)
                .body("ResourcePolicies.PolicyName", equalTo(List.of("lockout", "p0", "p1", "p2", "p3")));
    }

    private void trace(String id, String service, double start, double end) {
        String document = JsonNodeFactory.instance.objectNode().put("trace_id", id).put("id", "0f1e2d3c4b5a6978")
                .put("name", service).put("start_time", start).put("end_time", end).toString();
        call("TraceSegments", "{\"TraceSegmentDocuments\":[" + quoted(document) + "]}").statusCode(200)
                .body("UnprocessedTraceSegments", empty());
    }

    private ValidatableResponse summaries(String window, String filter) {
        return call("TraceSummaries", "{" + window + ",\"FilterExpression\":" + quoted(filter) + "}").statusCode(200);
    }

    private ValidatableResponse policy(String name, String document, String members) {
        return call("PutResourcePolicy",
                "{\"PolicyName\":\"" + name + "\",\"PolicyDocument\":" + quoted(document) + members + "}");
    }

    private String key(String spec, String usage) {
        String authorization = EnforcementFixtures.auth(account, REGION, "kms");
        String id = given().header("Authorization", authorization).header("X-Amz-Target", "TrentService.CreateKey")
                .contentType("application/x-amz-json-1.1")
                .body("{\"KeySpec\":\"" + spec + "\",\"KeyUsage\":\"" + usage + "\"}").post("/")
                .then().statusCode(200).extract().path("KeyMetadata.KeyId");
        cleanup.register(() -> given().header("Authorization", authorization)
                .header("X-Amz-Target", "TrentService.ScheduleKeyDeletion").contentType("application/x-amz-json-1.1")
                .body("{\"KeyId\":\"" + id + "\",\"PendingWindowInDays\":7}").post("/").then().statusCode(200));
        return id;
    }

    private static String quoted(String text) {
        return JsonNodeFactory.instance.stringNode(text).toString();
    }

    private void refused(String code, String message, String operation, String body) {
        call(operation, body).statusCode(400).body("__type", equalTo(code)).body("message", equalTo(message));
    }

    private ValidatableResponse call(String path, String body) {
        return given().header("Authorization", EnforcementFixtures.auth(account, REGION, "xray"))
                .contentType("application/json").body(body).post("/" + path).then();
    }
}
