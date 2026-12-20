package io.floci.aws.services.configservice;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OrganizationConfigRuleIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "StarlingDoveService.";
    private static final String RULE = "org-rule-crud-test";

    private static final String METADATA_MESSAGE =
            "Exactly one of OrganizationManagedRuleMetadata, OrganizationCustomRuleMetadata or "
                    + "OrganizationCustomPolicyRuleMetadata must be specified.";

    private static String ruleArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
            .header("X-Amz-Target", TARGET_PREFIX + action)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static String putManagedRule(String excludedAccount) {
        return call("PutOrganizationConfigRule", """
                {
                    "OrganizationConfigRuleName": "%s",
                    "OrganizationManagedRuleMetadata": {
                        "RuleIdentifier": "S3_BUCKET_VERSIONING_ENABLED",
                        "Description": "versioning",
                        "ResourceTypesScope": ["AWS::S3::Bucket"]
                    },
                    "ExcludedAccounts": ["%s"]
                }
                """.formatted(RULE, excludedAccount))
            .statusCode(200)
            .body("OrganizationConfigRuleArn", startsWith("arn:aws:config:"))
            .body("OrganizationConfigRuleArn", containsString(":organization-config-rule/" + RULE + "-"))
            .extract().path("OrganizationConfigRuleArn");
    }

    @Test
    @Order(1)
    void putOrganizationConfigRule() {
        ruleArn = putManagedRule("111111111111");
    }

    @Test
    @Order(2)
    void describeOrganizationConfigRulesEchoesFields() {
        call("DescribeOrganizationConfigRules", """
                {"OrganizationConfigRuleNames": ["%s"]}
                """.formatted(RULE))
            .statusCode(200)
            .body("OrganizationConfigRules", hasSize(1))
            .body("OrganizationConfigRules[0].OrganizationConfigRuleName", equalTo(RULE))
            .body("OrganizationConfigRules[0].OrganizationConfigRuleArn", equalTo(ruleArn))
            .body("OrganizationConfigRules[0].OrganizationManagedRuleMetadata.RuleIdentifier",
                    equalTo("S3_BUCKET_VERSIONING_ENABLED"))
            .body("OrganizationConfigRules[0].OrganizationManagedRuleMetadata.ResourceTypesScope",
                    contains("AWS::S3::Bucket"))
            .body("OrganizationConfigRules[0].ExcludedAccounts", contains("111111111111"))
            .body("OrganizationConfigRules[0].LastUpdateTime", notNullValue())
            .body("OrganizationConfigRules[0]", not(hasKey("OrganizationCustomRuleMetadata")));
    }

    @Test
    @Order(3)
    void describeOrganizationConfigRuleStatuses() {
        call("DescribeOrganizationConfigRuleStatuses", """
                {"OrganizationConfigRuleNames": ["%s"]}
                """.formatted(RULE))
            .statusCode(200)
            .body("OrganizationConfigRuleStatuses", hasSize(1))
            .body("OrganizationConfigRuleStatuses[0].OrganizationConfigRuleName", equalTo(RULE))
            .body("OrganizationConfigRuleStatuses[0].OrganizationRuleStatus", equalTo("CREATE_SUCCESSFUL"))
            .body("OrganizationConfigRuleStatuses[0].LastUpdateTime", notNullValue());
    }

    @Test
    @Order(4)
    void putAgainUpdatesInPlaceAndKeepsArn() {
        assertEquals(ruleArn, putManagedRule("222222222222"));
        call("DescribeOrganizationConfigRules", "{}")
            .statusCode(200)
            .body("OrganizationConfigRules.findAll { it.OrganizationConfigRuleName == '" + RULE + "' }", hasSize(1))
            .body("OrganizationConfigRules.find { it.OrganizationConfigRuleName == '" + RULE + "' }.OrganizationConfigRuleArn",
                    equalTo(ruleArn))
            .body("OrganizationConfigRules.find { it.OrganizationConfigRuleName == '" + RULE + "' }.ExcludedAccounts",
                    contains("222222222222"));
        call("DescribeOrganizationConfigRuleStatuses", """
                {"OrganizationConfigRuleNames": ["%s"]}
                """.formatted(RULE))
            .statusCode(200)
            .body("OrganizationConfigRuleStatuses[0].OrganizationRuleStatus", equalTo("UPDATE_SUCCESSFUL"));
        call("DescribeOrganizationConfigRules", """
                {"OrganizationConfigRuleNames": ["%s"]}
                """.formatted(RULE))
            .statusCode(200)
            .body("OrganizationConfigRules[0]", not(hasKey("Updated")));
    }

    @Test
    @Order(5)
    void namedRulesIgnoreLimitAndNextToken() {
        call("DescribeOrganizationConfigRules", """
                {"OrganizationConfigRuleNames": ["%s", "%s"], "Limit": 1}
                """.formatted(RULE, RULE))
            .statusCode(200)
            .body("OrganizationConfigRules", hasSize(2))
            .body("$", not(hasKey("NextToken")));
        call("DescribeOrganizationConfigRuleStatuses", """
                {"OrganizationConfigRuleNames": ["%s", "%s"], "Limit": 1}
                """.formatted(RULE, RULE))
            .statusCode(200)
            .body("OrganizationConfigRuleStatuses", hasSize(2))
            .body("$", not(hasKey("NextToken")));
    }

    @Test
    @Order(6)
    void deleteDropsTheRuleAndItsTags() {
        call("TagResource", """
                {"ResourceArn": "%s", "Tags": [{"Key": "env", "Value": "dev"}]}
                """.formatted(ruleArn)).statusCode(200);
        call("ListTagsForResource", """
                {"ResourceArn": "%s"}
                """.formatted(ruleArn))
            .statusCode(200)
            .body("Tags", hasSize(1))
            .body("Tags[0].Key", equalTo("env"));

        call("DeleteOrganizationConfigRule", """
                {"OrganizationConfigRuleName": "%s"}
                """.formatted(RULE)).statusCode(200);

        call("ListTagsForResource", """
                {"ResourceArn": "%s"}
                """.formatted(ruleArn))
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
        call("TagResource", """
                {"ResourceArn": "%s", "Tags": [{"Key": "env", "Value": "dev"}]}
                """.formatted(ruleArn))
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
        call("DescribeOrganizationConfigRules", """
                {"OrganizationConfigRuleNames": ["%s"]}
                """.formatted(RULE))
            .statusCode(400)
            .body("__type", equalTo("NoSuchOrganizationConfigRuleException"));
    }

    @Test
    @Order(7)
    void recreatedRuleGetsFreshArn() {
        String newArn = putManagedRule("111111111111");
        assertNotEquals(ruleArn, newArn);
        call("DeleteOrganizationConfigRule", """
                {"OrganizationConfigRuleName": "%s"}
                """.formatted(RULE)).statusCode(200);
    }

    @Test
    @Order(8)
    void deleteNonexistentOrganizationConfigRule() {
        call("DeleteOrganizationConfigRule", """
                {"OrganizationConfigRuleName": "no-such-org-rule"}
                """)
            .statusCode(400)
            .body("__type", equalTo("NoSuchOrganizationConfigRuleException"));
    }

    @Test
    @Order(9)
    void describeStatusesOfNonexistentRule() {
        call("DescribeOrganizationConfigRuleStatuses", """
                {"OrganizationConfigRuleNames": ["no-such-org-rule"]}
                """)
            .statusCode(400)
            .body("__type", equalTo("NoSuchOrganizationConfigRuleException"));
    }

    @Test
    @Order(10)
    void putWithoutMetadataIsRejected() {
        call("PutOrganizationConfigRule", """
                {"OrganizationConfigRuleName": "org-rule-no-metadata"}
                """)
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterValueException"))
            .body("message", equalTo(METADATA_MESSAGE));
    }

    @Test
    @Order(11)
    void putWithTwoMetadataBlocksIsRejected() {
        call("PutOrganizationConfigRule", """
                {
                    "OrganizationConfigRuleName": "org-rule-two-metadata",
                    "OrganizationManagedRuleMetadata": {"RuleIdentifier": "S3_BUCKET_VERSIONING_ENABLED"},
                    "OrganizationCustomRuleMetadata": {
                        "LambdaFunctionArn": "arn:aws:lambda:us-east-1:000000000000:function:f",
                        "OrganizationConfigRuleTriggerTypes": ["ConfigurationItemChangeNotification"]
                    }
                }
                """)
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterValueException"))
            .body("message", equalTo(METADATA_MESSAGE));
    }

    @Test
    @Order(12)
    void describeOmitsCustomPolicyText() {
        try {
            call("PutOrganizationConfigRule", """
                    {
                        "OrganizationConfigRuleName": "org-rule-policy",
                        "OrganizationCustomPolicyRuleMetadata": {
                            "PolicyRuntime": "guard-2.x.x",
                            "PolicyText": "rule check { }",
                            "OrganizationConfigRuleTriggerTypes": ["ConfigurationItemChangeNotification"]
                        }
                    }
                    """).statusCode(200);
            call("DescribeOrganizationConfigRules", """
                    {"OrganizationConfigRuleNames": ["org-rule-policy"]}
                    """)
                .statusCode(200)
                .body("OrganizationConfigRules[0].OrganizationCustomPolicyRuleMetadata.PolicyRuntime",
                        equalTo("guard-2.x.x"))
                .body("OrganizationConfigRules[0].OrganizationCustomPolicyRuleMetadata", not(hasKey("PolicyText")));
        } finally {
            call("DeleteOrganizationConfigRule", """
                    {"OrganizationConfigRuleName": "org-rule-policy"}
                    """);
        }
    }

    @Test
    @Order(13)
    void creationTagsAreAppliedAtCreationOnly() {
        String name = "org-rule-tagged";
        String body = """
                {
                    "OrganizationConfigRuleName": "%s",
                    "OrganizationManagedRuleMetadata": {"RuleIdentifier": "S3_BUCKET_VERSIONING_ENABLED"},
                    "Tags": [{"Key": "%s", "Value": "v"}]
                }
                """;
        try {
            String arn = call("PutOrganizationConfigRule", body.formatted(name, "first"))
                .statusCode(200).extract().path("OrganizationConfigRuleArn");
            call("PutOrganizationConfigRule", body.formatted(name, "second")).statusCode(200);
            call("ListTagsForResource", """
                    {"ResourceArn": "%s"}
                    """.formatted(arn))
                .statusCode(200)
                .body("Tags", hasSize(1))
                .body("Tags[0].Key", equalTo("first"));
        } finally {
            call("DeleteOrganizationConfigRule", """
                    {"OrganizationConfigRuleName": "%s"}
                    """.formatted(name));
        }
    }
}
