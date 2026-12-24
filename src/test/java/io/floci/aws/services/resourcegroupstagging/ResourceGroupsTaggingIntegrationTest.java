package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for the Resource Groups Tagging API.
 * Uses JSON 1.1 protocol (X-Amz-Target: ResourceGroupsTaggingAPI_20170126.*).
 * Unscoped queries also return tagged resources other test classes left in the shared
 * application, so they assert on this class's ARNs rather than on result counts.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ResourceGroupsTaggingIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "ResourceGroupsTaggingAPI_20170126.";

    private static final String ARN_INSTANCE = "arn:aws:ec2:us-east-1:000000000000:instance/i-abc123";
    private static final String ARN_BUCKET   = "arn:aws:s3:::my-test-bucket";
    private static final String ARN_FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function/my-func";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // ─── TagResources ──────────────────────────────────────────────────────────

    @Test
    @Order(1)
    void tagResources() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "ResourceARNList": ["%s", "%s"],
                  "Tags": {"Environment": "prod", "Team": "platform"}
                }
                """.formatted(ARN_INSTANCE, ARN_BUCKET))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FailedResourcesMap", anEmptyMap());
    }

    @Test
    @Order(2)
    void tagResourcesSecond() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "ResourceARNList": ["%s"],
                  "Tags": {"Environment": "staging", "Team": "data"}
                }
                """.formatted(ARN_FUNCTION))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FailedResourcesMap", anEmptyMap());
    }

    /**
     * With IAM enforcement off, an ARN whose owning service's tagging permission Floci does not know is still kept in
     * the tagging store, as it always was. It runs last and leaves the store as it found it, so the ordered tests that
     * read the store see none of its writes.
     */
    @Test
    @Order(32)
    void tagResourcesKeepsAnUnmappedArnWithEnforcementOff() {
        String unmapped = "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:"
                + "6d6b9f9b-0000-0000-0000-000000000000:autoScalingGroupName/unmapped";
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"], "Tags": {"Environment": "dev"}}
                """.formatted(unmapped))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FailedResourcesMap", anEmptyMap());
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"]}
                """.formatted(unmapped))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.ResourceARN", contains(unmapped))
            .body("ResourceTagMappingList[0].Tags.Key", contains("Environment"));
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "UntagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"], "TagKeys": ["Environment"]}
                """.formatted(unmapped))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FailedResourcesMap", anEmptyMap());
    }

    // ─── GetResources ──────────────────────────────────────────────────────────

    @Test
    @Order(3)
    void getResourcesAll() {
        List<String> arns = new ArrayList<>();
        Set<String> seenTokens = new HashSet<>();
        Map<String, String> request = Map.of();
        while (true) {
            JsonPath page = given()
                .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
                .contentType(CONTENT_TYPE)
                .body(request)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().jsonPath();
            arns.addAll(page.getList("ResourceTagMappingList.ResourceARN", String.class));

            String token = page.getString("PaginationToken");
            if (token == null || token.isEmpty()) {
                break;
            }
            boolean newToken = seenTokens.add(token);
            assertTrue(newToken, "GetResources returned a repeated pagination token");
            request = Map.of("PaginationToken", token);
        }
        assertThat(arns, hasItems(ARN_INSTANCE, ARN_BUCKET, ARN_FUNCTION));
    }

    @Test
    @Order(4)
    void getResourcesByArnList() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"]}
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.size()", equalTo(1))
            .body("ResourceTagMappingList[0].ResourceARN", equalTo(ARN_INSTANCE))
            .body("ResourceTagMappingList[0].Tags.size()", equalTo(2));
    }

    @Test
    @Order(5)
    void getResourcesByTagFilter() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "TagFilters": [
                    {"Key": "Environment", "Values": ["prod"]}
                  ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.ResourceARN", hasItems(ARN_INSTANCE, ARN_BUCKET))
            .body("ResourceTagMappingList.ResourceARN", not(hasItem(ARN_FUNCTION)));
    }

    @Test
    @Order(6)
    void getResourcesByTagFilterKeyOnly() {
        // Values empty → match any resource that has the key
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "TagFilters": [
                    {"Key": "Team", "Values": []}
                  ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.ResourceARN", hasItems(ARN_INSTANCE, ARN_BUCKET, ARN_FUNCTION));
    }

    @Test
    @Order(7)
    void getResourcesByResourceTypeFilter() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceTypeFilters": ["ec2:instance"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.ResourceARN", hasItem(ARN_INSTANCE))
            .body("ResourceTagMappingList.ResourceARN",
                    everyItem(startsWith("arn:aws:ec2:us-east-1:000000000000:instance/")));
    }

    @Test
    @Order(8)
    void getResourcesByServiceTypeFilter() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceTypeFilters": ["lambda"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.ResourceARN", hasItem(ARN_FUNCTION))
            .body("ResourceTagMappingList.ResourceARN", everyItem(startsWith("arn:aws:lambda:")));
    }

    @Test
    @Order(9)
    void getResourcesPagination() {
        // ResourcesPerPage=1 → first page has 1 item and a pagination token
        String paginationToken = given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourcesPerPage": 1}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.size()", equalTo(1))
            .body("PaginationToken", not(emptyString()))
        .extract().path("PaginationToken");

        // Second page using the token
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourcesPerPage": 1, "PaginationToken": "%s"}
                """.formatted(paginationToken))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.size()", equalTo(1));
    }

    // ─── GetTagKeys ────────────────────────────────────────────────────────────

    @Test
    @Order(10)
    void getTagKeys() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetTagKeys")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TagKeys", hasItems("Environment", "Team"))
            .body("PaginationToken", notNullValue());
    }

    // ─── GetTagValues ──────────────────────────────────────────────────────────

    @Test
    @Order(11)
    void getTagValues() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetTagValues")
            .contentType(CONTENT_TYPE)
            .body("""
                {"Key": "Environment"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TagValues", hasItems("prod", "staging"));
    }

    /** AWS declares Key as a required TagKey of 1 to 128 characters, and Smithy's validation layer refuses
     *  a request outside that with ValidationException rather than an empty page. An explicit JSON null is
     *  how the JSON protocols send a member the caller left unset, so it is refused as an omitted one is. */
    @ParameterizedTest
    @MethodSource("getTagValuesKeysOutsideTheModel")
    @Order(17)
    void getTagValuesRejectsAKeyOutsideTheModel(String body, String violation) {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetTagValues")
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: " + violation));
    }

    static Stream<Arguments> getTagValuesKeysOutsideTheModel() {
        String unset = "Value null at 'key' failed to satisfy constraint: Member must not be null";
        String tooLong = "k".repeat(129);
        return Stream.of(
                Arguments.of("{}", unset),
                Arguments.of("{\"Key\": null}", unset),
                Arguments.of("{\"Key\": \"\"}", "Value '' at 'key' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 1"),
                Arguments.of("{\"Key\": \"" + tooLong + "\"}", "Value '" + tooLong + "' at 'key' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 128"));
    }

    /** A tag really named "null" stays reachable, because only the JSON null stands for an unset member. */
    @Test
    @Order(18)
    void getTagValuesAcceptsAKeyLiterallyNamedNull() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetTagValues")
            .contentType(CONTENT_TYPE)
            .body("""
                {"Key": "null"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TagValues", notNullValue());
    }

    // ─── UntagResources ────────────────────────────────────────────────────────

    @Test
    @Order(12)
    void untagResources() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "UntagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                  "ResourceARNList": ["%s"],
                  "TagKeys": ["Team"]
                }
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FailedResourcesMap", anEmptyMap());
    }

    @Test
    @Order(13)
    void getResourcesAfterUntag() {
        // ARN_INSTANCE should now only have "Environment" tag
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"]}
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList[0].Tags.size()", equalTo(1))
            .body("ResourceTagMappingList[0].Tags[0].Key", equalTo("Environment"))
            .body("ResourceTagMappingList[0].Tags[0].Value", equalTo("prod"));
    }

    @Test
    @Order(14)
    void getResourcesRejectsAnEmptyArnList() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("{\"ResourceARNList\": []}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(15)
    void getResourcesAcceptsOneHundredArns() {
        String arns = String.join(",", Collections.nCopies(100, "\"" + ARN_INSTANCE + "\""));
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("{\"ResourceARNList\": [%s]}".formatted(arns))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList.size()", equalTo(1));
    }

    @Test
    @Order(16)
    void getResourcesRejectsMoreThanOneHundredArns() {
        String arns = String.join(",", Collections.nCopies(101, "\"" + ARN_INSTANCE + "\""));
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("{\"ResourceARNList\": [%s]}".formatted(arns))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    // ─── Write request validation ──────────────────────────────────────────────

    /** AWS declares ResourceARNList for TagResources and UntagResources as a required list of 1 to 20 ARNs,
     *  and Tags and TagKeys as required collections of 1 to 50 entries. A body outside those bounds is
     *  refused by Smithy's validation layer, which answers ValidationException rather than the
     *  InvalidParameterException the two operations declare. */
    @Test
    @Order(21)
    void tagResourcesRejectsAMissingArnList() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"Tags": {"Environment": "prod"}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value null at 'resourceARNList' "
                    + "failed to satisfy constraint: Member must not be null"));
    }

    @Test
    @Order(22)
    void tagResourcesRejectsAnEmptyArnList() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": [], "Tags": {"Environment": "prod"}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'resourceARNList' "
                    + "failed to satisfy constraint: Member must have length greater than or equal to 1"));
    }

    @Test
    @Order(23)
    void tagResourcesAcceptsTwentyArns() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": [%s], "Tags": {"Environment": "prod"}}
                """.formatted(arnList(20)))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FailedResourcesMap", anEmptyMap());
    }

    @Test
    @Order(24)
    void tagResourcesRejectsTwentyOneArns() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": [%s], "Tags": {"Environment": "prod"}}
                """.formatted(arnList(21)))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'resourceARNList' "
                    + "failed to satisfy constraint: Member must have length less than or equal to 20"));
    }

    @Test
    @Order(25)
    void tagResourcesRejectsAMissingTags() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"]}
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value null at 'tags' "
                    + "failed to satisfy constraint: Member must not be null"));
    }

    @Test
    @Order(26)
    void tagResourcesRejectsAnEmptyTagsMap() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"], "Tags": {}}
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '{}' at 'tags' "
                    + "failed to satisfy constraint: Member must have length greater than or equal to 1"));
    }

    /** The recorded refusal of 51 tags quotes the map the call handed AWS, in that map's own order. */
    @Test
    @Order(27)
    void tagResourcesRejectsFiftyOneTags() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"], "Tags": %s}
                """.formatted(ARN_INSTANCE, tags(51)))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '"
                    + IntStream.rangeClosed(1, 51).mapToObj(i -> "k" + i + "=v" + i)
                            .collect(Collectors.joining(", ", "{", "}"))
                    + "' at 'tags' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 50"));
    }

    @Test
    @Order(28)
    void untagResourcesRejectsAMissingTagKeys() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "UntagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"]}
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value null at 'tagKeys' "
                    + "failed to satisfy constraint: Member must not be null"));
    }

    @Test
    @Order(29)
    void untagResourcesRejectsAnEmptyTagKeysList() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "UntagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"], "TagKeys": []}
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'tagKeys' "
                    + "failed to satisfy constraint: Member must have length greater than or equal to 1"));
    }

    @Test
    @Order(30)
    void untagResourcesRejectsTwentyOneArns() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "UntagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": [%s], "TagKeys": ["Team"]}
                """.formatted(arnList(21)))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'resourceARNList' "
                    + "failed to satisfy constraint: Member must have length less than or equal to 20"));
    }

    /** A rejected request tags none of the ARNs it named, so one of them keeps the tags it already had. */
    @Test
    @Order(31)
    void rejectedWritesLeaveTheTagsUntouched() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s", %s], "Tags": {"Extra": "value"}}
                """.formatted(ARN_INSTANCE, arnList(20)))
        .when()
            .post("/")
        .then()
            .statusCode(400);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "GetResources")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceARNList": ["%s"]}
                """.formatted(ARN_INSTANCE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ResourceTagMappingList[0].Tags.size()", equalTo(1))
            .body("ResourceTagMappingList[0].Tags[0].Key", equalTo("Environment"));
    }

    private static String arnList(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "\"arn:aws:ec2:us-east-1:000000000000:instance/i-" + i + "\"")
                .collect(Collectors.joining(", "));
    }

    private static String tags(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "\"k" + i + "\": \"v" + i + "\"")
                .collect(Collectors.joining(", ", "{", "}"));
    }

    // ─── Unsupported action ────────────────────────────────────────────────────

    @Test
    @Order(20)
    void unsupportedAction() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "UnknownAction")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("UnsupportedOperation"));
    }
}
