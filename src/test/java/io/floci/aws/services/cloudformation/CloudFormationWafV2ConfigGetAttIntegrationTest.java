package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.ConfigRule;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * End-to-end check that CloudFormation registers real {@code Fn::GetAtt} attributes for
 * AWS::WAFv2::WebACL and AWS::Config::ConfigRule rather than leaving them to resolve to
 * literal placeholders. Both resources are metadata (no container), so this is Docker-free.
 */
@QuarkusTest
class CloudFormationWafV2ConfigGetAttIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String WAF_JSON = "application/x-amz-json-1.1";
    private static final String WAF_TARGET_PREFIX = "AWSWAF_20190729.";
    private static final String CONFIG_JSON = "application/x-amz-json-1.1";
    private static final String CONFIG_TARGET_PREFIX = "StarlingDoveService.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createStackProvisionsWebAclAndResolvesGetAtt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String aclName = "cfn-acl-" + suffix;
        String stackName = "cfn-wafv2-getatt-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Acl": {
                      "Type": "AWS::WAFv2::WebACL",
                      "Properties": {
                        "Name": "%s",
                        "Scope": "REGIONAL",
                        "DefaultAction": {"Allow": {}},
                        "VisibilityConfig": {
                          "SampledRequestsEnabled": true,
                          "CloudWatchMetricsEnabled": true,
                          "MetricName": "%s"
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "AclArn": {"Value": {"Fn::GetAtt": ["Acl", "Arn"]}},
                    "AclId": {"Value": {"Fn::GetAtt": ["Acl", "Id"]}}
                  }
                }
                """.formatted(aclName, aclName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        String describeBody = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .extract().asString();

        // The GetAtt Id output must be the real WAFv2 WebACL id, not a synthetic placeholder —
        // recover it from the Outputs and confirm the ACL is really registered under it.
        String idMarker = "<OutputKey>AclId</OutputKey><OutputValue>";
        int idStart = describeBody.indexOf(idMarker) + idMarker.length();
        String aclId = describeBody.substring(idStart, describeBody.indexOf("</OutputValue>", idStart));

        given()
            .contentType(WAF_JSON)
            .header("X-Amz-Target", WAF_TARGET_PREFIX + "GetWebACL")
            .body("{\"Name\":\"" + aclName + "\",\"Scope\":\"REGIONAL\",\"Id\":\"" + aclId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("WebACL.Name", Matchers.equalTo(aclName));
    }

    @Test
    void createStackProvisionsConfigRuleAndResolvesGetAtt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String ruleName = "cfn-rule-" + suffix;
        String stackName = "cfn-config-getatt-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Rule": {
                      "Type": "AWS::Config::ConfigRule",
                      "Properties": {
                        "ConfigRuleName": "%s",
                        "Source": {
                          "Owner": "AWS",
                          "SourceIdentifier": "S3_BUCKET_PUBLIC_READ_PROHIBITED"
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "RuleArn": {"Value": {"Fn::GetAtt": ["Rule", "Arn"]}},
                    "RuleId": {"Value": {"Fn::GetAtt": ["Rule", "ConfigRuleId"]}}
                  }
                }
                """.formatted(ruleName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString("<OutputKey>RuleArn</OutputKey>"))
            .body(containsString("<OutputKey>RuleId</OutputKey>"));

        // The rule really exists in AWS Config, addressable by the name CloudFormation used.
        given()
            .contentType(CONFIG_JSON)
            .header("X-Amz-Target", CONFIG_TARGET_PREFIX + "DescribeConfigRules")
            .body("{\"ConfigRuleNames\":[\"" + ruleName + "\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigRules[0].ConfigRuleName", Matchers.equalTo(ruleName));
    }

    @Test
    void createStackWithoutWebAclVisibilityConfigFailsWithRequiredPropertyReason() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-wafv2-required-stack-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Acl": {
                      "Type": "AWS::WAFv2::WebACL",
                      "Properties": {
                        "Name": "cfn-acl-required-%s",
                        "Scope": "REGIONAL",
                        "DefaultAction": {"Allow": {}}
                      }
                    }
                  }
                }
                """.formatted(suffix);

        createStack(stackName, template);

        CfnStackWaits.awaitStatus(stackName, "ROLLBACK_COMPLETE", CFN_AUTH);
        describeStackEvents(stackName)
            .body(containsString("<ResourceStatus>CREATE_FAILED</ResourceStatus>"))
            .body(containsString(
                    "<ResourceStatusReason>AWS::WAFv2::WebACL requires VisibilityConfig</ResourceStatusReason>"));
    }

    @Test
    void createStackWithoutConfigRuleSourceFailsWithRequiredPropertyReason() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-config-required-stack-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Rule": {
                      "Type": "AWS::Config::ConfigRule",
                      "Properties": {
                        "ConfigRuleName": "cfn-rule-required-%s"
                      }
                    }
                  }
                }
                """.formatted(suffix);

        createStack(stackName, template);

        CfnStackWaits.awaitStatus(stackName, "ROLLBACK_COMPLETE", CFN_AUTH);
        describeStackEvents(stackName)
            .body(containsString("<ResourceStatus>CREATE_FAILED</ResourceStatus>"))
            .body(containsString(
                    "<ResourceStatusReason>AWS::Config::ConfigRule requires Source</ResourceStatusReason>"));
    }

    @Test
    void configRuleTagScopeOmitsComplianceResourceTypes() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String ruleName = "cfn-rule-tagscope-" + suffix;
        String stackName = "cfn-config-tagscope-stack-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Rule": {
                      "Type": "AWS::Config::ConfigRule",
                      "Properties": {
                        "ConfigRuleName": "%s",
                        "Scope": {"TagKey": "env", "TagValue": "prod"},
                        "Source": {"Owner": "AWS", "SourceIdentifier": "REQUIRED_TAGS"}
                      }
                    }
                  }
                }
                """.formatted(ruleName);

        createStack(stackName, template);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType(CONFIG_JSON)
            .header("X-Amz-Target", CONFIG_TARGET_PREFIX + "DescribeConfigRules")
            .body("{\"ConfigRuleNames\":[\"" + ruleName + "\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigRules[0].Scope.TagKey", Matchers.equalTo("env"))
            .body("ConfigRules[0].Scope", not(hasKey("ComplianceResourceTypes")));
    }

    @Test
    void failedUpdateRestoresConfigRuleFrequencyAndClearsAddedDescription() {
        String stackName = "cfn-config-rollback-" + Long.toString(System.nanoTime(), 36);
        String ruleName = stackName + "-rule";
        String template = """
                {"Resources": {
                  "Rule": {"Type": "AWS::Config::ConfigRule", "Properties": {
                    "ConfigRuleName": "%s",
                    "Source": {"Owner": "AWS", "SourceIdentifier": "S3_BUCKET_VERSIONING_ENABLED"},
                    "MaximumExecutionFrequency": "%s"%s
                  }}%s
                }}""";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ConfigClient config = AwsTestClients.create(ConfigClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, template.formatted(ruleName, "One_Hour", "", ""), "CREATE_COMPLETE");
            try {
                String update = template.formatted(ruleName, "Six_Hours", ", \"Description\": \"changed\"",
                        CfnStackWaits.failingResourceAfter("Rule"));
                assertAll(
                        () -> CfnStackWaits.updateStack(cfn, stackName, update, "UPDATE_ROLLBACK_COMPLETE"),
                        () -> {
                            StackResourceDetail resource = cfn.describeStackResource(request -> request
                                    .stackName(stackName).logicalResourceId("Rule")).stackResourceDetail();
                            assertEquals("UPDATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
                        });

                ConfigRule rule = config.describeConfigRules(request -> request.configRuleNames(ruleName))
                        .configRules().getFirst();
                assertEquals("One_Hour", rule.maximumExecutionFrequencyAsString());
                assertNull(rule.description());
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    private enum RulePropertySource {
        DIRECT_STACK_OUTPUT, MAPPED_STACK_OUTPUT, CONDITION_ON_MAPPED_IMPORT, LITERAL_MAPPING
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(RulePropertySource.class)
    void failedUpdateDoesNotReplayConfigRuleNameFromChangedStackOutput(RulePropertySource source) {
        String stackName = "cfn-config-output-rollback-" + Long.toString(System.nanoTime(), 36);
        String producer = stackName + "-producer";
        String ruleName = stackName + "-rule";
        String newName = ruleName + "-new";
        String producerTemplate = "{\"Outputs\": {\"RuleName\": {\"Value\": \"%s\", \"Export\": {\"Name\": \"" + producer + "\"}}}}";
        String consumerTemplate = """
                {%s"Resources": {"Rule": {"Type": "AWS::Config::ConfigRule", "Properties": {
                    "ConfigRuleName": %s,
                    "Source": {"Owner": "AWS", "SourceIdentifier": "S3_BUCKET_VERSIONING_ENABLED"},
                    "MaximumExecutionFrequency": %s}}%s}}""";
        String stackOutput = """
                {"Fn::GetStackOutput": {"StackName": "%s", "OutputName": "RuleName"}}""".formatted(producer);
        String mappedLookup = source == RulePropertySource.CONDITION_ON_MAPPED_IMPORT
                ? "{\"Fn::ImportValue\": \"" + producer + "\"}" : stackOutput;
        String mappings = source == RulePropertySource.DIRECT_STACK_OUTPUT ? "" : """
                "Mappings": {"Config": {"Rule": {"Name": %s, "Frequency": "One_Hour"}}},
                """.formatted(mappedLookup);
        String mappedName = "{\"Fn::FindInMap\": [\"Config\", \"Rule\", \"Name\"]}";
        String conditions = source == RulePropertySource.CONDITION_ON_MAPPED_IMPORT ? """
                "Conditions": {"OriginalOutput": {"Fn::Equals": [%s, "%s"]}},
                """.formatted(mappedName, ruleName) : "";
        String nameExpression = switch (source) {
            case DIRECT_STACK_OUTPUT -> stackOutput;
            case MAPPED_STACK_OUTPUT -> mappedName;
            case CONDITION_ON_MAPPED_IMPORT -> "{\"Fn::If\": [\"OriginalOutput\", \"%s\", \"%s\"]}".formatted(ruleName, newName);
            case LITERAL_MAPPING -> "\"" + ruleName + "\"";
        };
        boolean restoresFrequency = source == RulePropertySource.LITERAL_MAPPING;
        String frequencyExpression = restoresFrequency
                ? "{\"Fn::FindInMap\": [\"Config\", \"Rule\", \"Frequency\"]}" : "\"One_Hour\"";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ConfigClient config = AwsTestClients.create(ConfigClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, producer, producerTemplate.formatted(ruleName), "CREATE_COMPLETE");
            boolean consumerCreated = false;
            try {
                String consumer = consumerTemplate.formatted(mappings + conditions, nameExpression, frequencyExpression, "");
                cfn.createStack(request -> request.stackName(stackName).templateBody(consumer));
                consumerCreated = true;
                CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
                CfnStackWaits.updateStack(cfn, producer, producerTemplate.formatted(newName), "UPDATE_COMPLETE");
                assertAll(
                        () -> CfnStackWaits.updateStack(cfn, stackName, consumerTemplate.formatted("", "\"" + ruleName + "\"",
                                "\"Six_Hours\"", CfnStackWaits.failingResourceAfter("Rule")),
                                restoresFrequency ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_ROLLBACK_FAILED"),
                        () -> {
                            StackResourceDetail rule = cfn.describeStackResource(request -> request
                                    .stackName(stackName).logicalResourceId("Rule")).stackResourceDetail();
                            assertEquals(restoresFrequency ? "UPDATE_COMPLETE" : "UPDATE_FAILED", rule.resourceStatusAsString());
                            if (source == RulePropertySource.DIRECT_STACK_OUTPUT || source == RulePropertySource.MAPPED_STACK_OUTPUT) {
                                assertEquals("Rollback is not implemented for AWS::Config::ConfigRule", rule.resourceStatusReason());
                            }
                        },
                        () -> {
                            List<ConfigRule> rules = config.describeConfigRules().configRules().stream()
                                    .filter(rule -> List.of(ruleName, newName).contains(rule.configRuleName())).toList();
                            assertEquals(List.of(ruleName), rules.stream().map(ConfigRule::configRuleName).toList());
                            assertEquals(restoresFrequency ? "One_Hour" : "Six_Hours",
                                    rules.getFirst().maximumExecutionFrequencyAsString());
                        });
            } finally {
                if (consumerCreated) {
                    CfnStackWaits.deleteStack(cfn, stackName);
                }
                CfnStackWaits.deleteStack(cfn, producer);
                config.describeConfigRules().configRules().stream()
                        .filter(rule -> newName.equals(rule.configRuleName()))
                        .forEach(rule -> config.deleteConfigRule(request -> request.configRuleName(newName)));
            }
        }
    }

    @Test
    void failedUpdateDoesNotReplayConfigRuleWithDynamicReferenceFromParameter() {
        String stackName = "cfn-config-ssm-rollback-" + Long.toString(System.nanoTime(), 36);
        String parameterName = "/" + stackName + "/description";
        String template = """
                {"Parameters": {"Desc": {"Type": "String", "Default": "{{resolve:ssm:%s}}"}},
                 "Resources": {"Rule": {"Type": "AWS::Config::ConfigRule", "Properties": {
                    "ConfigRuleName": "%s",
                    "Source": {"Owner": "AWS", "SourceIdentifier": "S3_BUCKET_VERSIONING_ENABLED"},
                    "MaximumExecutionFrequency": "%s", "Description": {"Ref": "Desc"}}}%s}}""";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ConfigClient config = AwsTestClients.create(ConfigClient.builder(), "test", Region.US_EAST_1);
             SsmClient ssm = AwsTestClients.create(SsmClient.builder(), "test", Region.US_EAST_1)) {
            ssm.putParameter(request -> request.name(parameterName).type(ParameterType.STRING).value("one"));
            CfnStackWaits.createStack(cfn, stackName,
                    template.formatted(parameterName, stackName, "One_Hour", ""), "CREATE_COMPLETE");
            try {
                ssm.putParameter(request -> request.name(parameterName).type(ParameterType.STRING)
                        .value("two").overwrite(true));
                assertAll(
                        () -> CfnStackWaits.updateStack(cfn, stackName, template.formatted(parameterName, stackName,
                                "Six_Hours", CfnStackWaits.failingResourceAfter("Rule")), "UPDATE_ROLLBACK_FAILED"),
                        () -> {
                            StackResourceDetail rule = cfn.describeStackResource(request -> request
                                    .stackName(stackName).logicalResourceId("Rule")).stackResourceDetail();
                            assertEquals("UPDATE_FAILED", rule.resourceStatusAsString());
                            assertEquals("Rollback is not implemented for AWS::Config::ConfigRule",
                                    rule.resourceStatusReason());
                        },
                        () -> assertEquals("Six_Hours", config.describeConfigRules(request -> request
                                .configRuleNames(stackName)).configRules().getFirst().maximumExecutionFrequencyAsString()));
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
                ssm.deleteParameter(request -> request.name(parameterName));
            }
        }
    }

    private void createStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private ValidatableResponse describeStackEvents(String stackName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }
}
