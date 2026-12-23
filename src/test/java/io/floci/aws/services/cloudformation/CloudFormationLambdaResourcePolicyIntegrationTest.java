package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
import io.floci.aws.testing.NestedTemplates;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.parsing.Parser;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static io.restassured.config.RestAssuredConfig.config;
import static io.restassured.http.ContentType.TEXT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for {@code AWS::Lambda::ResourcePolicy}: create, in-place policy updates,
 * {@code DeletionPolicy: Retain} migration from {@code AWS::Lambda::Permission}, replacement on
 * {@code ResourceArn} change, alias-scoped policies, and stack deletion.
 */
@QuarkusTest
class CloudFormationLambdaResourcePolicyIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    LambdaService lambdaService;

    @BeforeAll
    static void registerAwsJsonParser() {
        RestAssured.registerParser("application/x-amz-json-1.0", Parser.JSON);
    }

    /**
     * Create, in-place update and removal. AWS: {@code Ref} is the target function ARN and removing the policy
     * leaves the function with none, GetPolicy 404 (aws-emulator-evaluation-suite
     * {@code check_cfn_lambda_eventinvokeconfig_and_resourcepolicy_read_back_and_removed_on_delete};
     * measured on AWS: R2 for DeleteStack, B2 for an update that removes the resource).
     */
    @Test
    void createUpdateAndDeleteResourcePolicy() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-" + suffix;
        String fnName = "rp-fn-" + suffix;

        String createTemplate = """
                {
                  "Resources": {
                    %s,
                    "FnPolicy": {
                      "Type": "AWS::Lambda::ResourcePolicy",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                        "PolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [
                            {"Sid": "Grant1", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                             "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                            {"Sid": "Grant2", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                             "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                            {"Sid": "Grant3", "Effect": "Allow", "Principal": {"Service": "events.amazonaws.com"},
                             "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                            {"Sid": "Grant4", "Effect": "Allow", "Principal": {"Service": "apigateway.amazonaws.com"},
                             "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}
                          ]
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "PolicyRef": {"Value": {"Ref": "FnPolicy"}}
                  }
                }
                """.formatted(roleAndFunction(fnName));

        deploy("CreateStack", stackName, createTemplate, "CREATE_COMPLETE");
        try {
            assertEquals("arn:aws:lambda:us-east-1:000000000000:function:" + fnName,
                    CfnRequests.output(CfnRequests.describe(stackName, CFN_AUTH), "PolicyRef"));

            assertEquals(List.of("Grant1", "Grant2", "Grant3", "Grant4"), policySids(fnName, null));

            String updateTemplate = """
                    {
                      "Resources": {
                        %s,
                        "FnPolicy": {
                          "Type": "AWS::Lambda::ResourcePolicy",
                          "Properties": {
                            "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                            "PolicyDocument": {
                              "Version": "2012-10-17",
                              "Statement": [
                                {"Sid": "Grant1", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                                {"Sid": "Grant2", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                                {"Sid": "Grant3", "Effect": "Allow", "Principal": {"Service": "events.amazonaws.com"},
                                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}
                              ]
                            }
                          }
                        }
                      }
                    }
                    """.formatted(roleAndFunction(fnName));

            deploy("UpdateStack", stackName, updateTemplate, "UPDATE_COMPLETE");
            assertEquals(List.of("Grant1", "Grant2", "Grant3"), policySids(fnName, null));

            // Remove the policy resource while keeping the function, then verify GetPolicy returns 404.
            String removePolicyTemplate = """
                    {
                      "Resources": {
                        %s
                      }
                    }
                    """.formatted(roleAndFunction(fnName));

            deploy("UpdateStack", stackName, removePolicyTemplate, "UPDATE_COMPLETE");
            given()
                    .when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then()
                    .statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * Moving from {@code AWS::Lambda::Permission}: retain the permissions, then
     * take the live policy over with {@code Fn::GetAtt}; the takeover keeps every grant and later edits apply
     * (measured on AWS: B9).
     */
    @Test
    void migrationFromRetainedPermissionsToResourcePolicyAppliesUpdates() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-migrate-" + suffix;
        String fnName = "rp-mig-fn-" + suffix;

        // Step 1: initial stack with two AWS::Lambda::Permission resources with DeletionPolicy: Retain.
        String initialTemplate = """
                {
                  "Resources": {
                    %s,
                    "PermS3": {
                      "Type": "AWS::Lambda::Permission",
                      "DeletionPolicy": "Retain",
                      "Properties": {
                        "FunctionName": {"Ref": "Fn"},
                        "Action": "lambda:InvokeFunction",
                        "Principal": "s3.amazonaws.com"
                      }
                    },
                    "PermSns": {
                      "Type": "AWS::Lambda::Permission",
                      "DeletionPolicy": "Retain",
                      "Properties": {
                        "FunctionName": {"Ref": "Fn"},
                        "Action": "lambda:InvokeFunction",
                        "Principal": "sns.amazonaws.com"
                      }
                    }
                  }
                }
                """.formatted(roleAndFunction(fnName));

        deploy("CreateStack", stackName, initialTemplate, "CREATE_COMPLETE");
        try {
            // AWS names a Permission's statement <stack>-<logicalId>-<random> (measured on AWS: B3, B9), so the
            // grants are compared by principal, not by Sid.
            assertEquals(List.of("s3.amazonaws.com", "sns.amazonaws.com"), policyServices(fnName));

            // Step 2: remove the retained Permission resources and attach AWS::Lambda::ResourcePolicy.
            String handoverTemplate = """
                    {
                      "Resources": {
                        %s,
                        "FnPolicy": {
                          "Type": "AWS::Lambda::ResourcePolicy",
                          "Properties": {
                            "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                            "PolicyDocument": {
                              "Version": "2012-10-17",
                              "Statement": [
                                {"Sid": "PermS3", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                                {"Sid": "PermSns", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}
                              ]
                            }
                          }
                        }
                      }
                    }
                    """.formatted(roleAndFunction(fnName));

            deploy("UpdateStack", stackName, handoverTemplate, "UPDATE_COMPLETE");
            assertEquals(List.of("PermS3", "PermSns"), policySids(fnName, null));

            // Step 3: drop one grant from AWS::Lambda::ResourcePolicy and confirm Lambda reflects the removal.
            String reducedTemplate = """
                    {
                      "Resources": {
                        %s,
                        "FnPolicy": {
                          "Type": "AWS::Lambda::ResourcePolicy",
                          "Properties": {
                            "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                            "PolicyDocument": {
                              "Version": "2012-10-17",
                              "Statement": [
                                {"Sid": "PermS3", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}
                              ]
                            }
                          }
                        }
                      }
                    }
                    """.formatted(roleAndFunction(fnName));

            deploy("UpdateStack", stackName, reducedTemplate, "UPDATE_COMPLETE");
            assertEquals(List.of("PermS3"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * A changed {@code ResourceArn} replaces the resource: the new function gets the policy and the old one
     * ends with none, GetPolicy 404 rather than an empty document (aws-emulator-evaluation-suite
     * {@code check_deploy_resource_policy_resource_arn_change_moves_policy_to_new_function}).
     */
    @Test
    void replacingResourceArnMovesPolicyAndDeletesDisplacedOne() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-replace-" + suffix;
        String fnA = "rp-a-" + suffix;
        String fnB = "rp-b-" + suffix;

        String twoFunctions = """
                "Role": {
                  "Type": "AWS::IAM::Role",
                  "Properties": {
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                      {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
                  }
                },
                "FnA": {
                  "Type": "AWS::Lambda::Function",
                  "Properties": {
                    "FunctionName": "%s",
                    "Runtime": "python3.12",
                    "Handler": "index.handler",
                    "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                    "Code": {"ZipFile": "def handler(e, c): return 'a'"}
                  }
                },
                "FnB": {
                  "Type": "AWS::Lambda::Function",
                  "Properties": {
                    "FunctionName": "%s",
                    "Runtime": "python3.12",
                    "Handler": "index.handler",
                    "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                    "Code": {"ZipFile": "def handler(e, c): return 'b'"}
                  }
                }
                """.formatted(fnA, fnB);

        String onFnA = """
                {
                  "Resources": {
                    %s,
                    "FnPolicy": {
                      "Type": "AWS::Lambda::ResourcePolicy",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["FnA", "Arn"]},
                        "PolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [
                            {"Sid": "AllowS3", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                             "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["FnA", "Arn"]}}
                          ]
                        }
                      }
                    }
                  }
                }
                """.formatted(twoFunctions);

        deploy("CreateStack", stackName, onFnA, "CREATE_COMPLETE");
        try {
            assertEquals(List.of("AllowS3"), policySids(fnA, null));

            String onFnB = """
                    {
                      "Resources": {
                        %s,
                        "FnPolicy": {
                          "Type": "AWS::Lambda::ResourcePolicy",
                          "Properties": {
                            "ResourceArn": {"Fn::GetAtt": ["FnB", "Arn"]},
                            "PolicyDocument": {
                              "Version": "2012-10-17",
                              "Statement": [
                                {"Sid": "AllowSns", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["FnB", "Arn"]}}
                              ]
                            }
                          }
                        }
                      }
                    }
                    """.formatted(twoFunctions);

            deploy("UpdateStack", stackName, onFnB, "UPDATE_COMPLETE");
            assertEquals(List.of("AllowSns"), policySids(fnB, null));
            given()
                    .when().get("/2015-03-31/functions/" + fnA + "/policy")
                    .then()
                    .statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * The function and each alias hold separate policies; one does not show through the other
     * (aws-emulator-evaluation-suite {@code check_get_resource_policy_is_scoped_to_each_qualified_arn};
     * measured on AWS: C6).
     */
    @Test
    void aliasScopedResourcePolicyDoesNotLeakToUnqualifiedFunction() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-alias-" + suffix;
        String fnName = "rp-alias-fn-" + suffix;

        String template = """
                {
                  "Resources": {
                    %s,
                    "Ver": {
                      "Type": "AWS::Lambda::Version",
                      "Properties": {"FunctionName": {"Ref": "Fn"}}
                    },
                    "Live": {
                      "Type": "AWS::Lambda::Alias",
                      "Properties": {
                        "FunctionName": {"Ref": "Fn"},
                        "Name": "live",
                        "FunctionVersion": {"Fn::GetAtt": ["Ver", "Version"]}
                      }
                    },
                    "AliasPolicy": {
                      "Type": "AWS::Lambda::ResourcePolicy",
                      "Properties": {
                        "ResourceArn": {"Ref": "Live"},
                        "PolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [
                            {"Sid": "AliasGrant", "Effect": "Allow", "Principal": {"Service": "events.amazonaws.com"},
                             "Action": "lambda:InvokeFunction", "Resource": {"Ref": "Live"}}
                          ]
                        }
                      }
                    }
                  }
                }
                """.formatted(roleAndFunction(fnName));

        deploy("CreateStack", stackName, template, "CREATE_COMPLETE");
        try {
            assertEquals(List.of("AliasGrant"), policySids(fnName, "live"));
            given()
                    .when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then()
                    .statusCode(404);

            // Deleting the alias drops its grants, so an alias recreated under the same name starts clean (measured on AWS: D1).
            given().when().delete("/2015-03-31/functions/" + fnName + "/aliases/live")
                    .then().statusCode(204);
            given().contentType("application/json")
                    .body("{\"Name\":\"live\",\"FunctionVersion\":\"1\"}")
                    .when().post("/2015-03-31/functions/" + fnName + "/aliases")
                    .then().statusCode(201);
            given().queryParam("Qualifier", "live")
                    .when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * Deleting a published version drops its policy and leaves the function's in place (measured on AWS: round 12,
     * where the next published version is 2, never a reused 1). Floci never reuses a version number either, so the
     * version's dropped statements cannot be read back: what this pins is that the function's statements stay.
     */
    @Test
    void deletingAVersionKeepsTheFunctionsPolicy() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-version-" + suffix;
        String fnName = "rp-version-fn-" + suffix;

        String template = """
                {
                  "Resources": {
                    %s,
                    "Ver": {"Type": "AWS::Lambda::Version", "Properties": {"FunctionName": {"Ref": "Fn"}}},
                    "FnPolicy": {"Type": "AWS::Lambda::ResourcePolicy", "Properties": {
                      "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                      "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                        {"Sid": "FunctionGrant", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                         "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}]}}},
                    "VerPolicy": {"Type": "AWS::Lambda::ResourcePolicy", "Properties": {
                      "ResourceArn": {"Ref": "Ver"},
                      "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                        {"Sid": "VersionGrant", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                         "Action": "lambda:InvokeFunction", "Resource": {"Ref": "Ver"}}]}}}
                  }
                }
                """.formatted(roleAndFunction(fnName));

        deploy("CreateStack", stackName, template, "CREATE_COMPLETE");
        try {
            assertEquals(List.of("VersionGrant"), policySids(fnName, "1"));

            given().queryParam("Qualifier", "1")
                    .when().delete("/2015-03-31/functions/" + fnName)
                    .then().statusCode(204);
            given().queryParam("Qualifier", "1")
                    .when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(404);
            assertEquals(List.of("FunctionGrant"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * An account ID as {@code Principal.AWS} reads back as that account's root ARN (aws-emulator-evaluation-suite
     * {@code check_cfn_lambda_eventinvokeconfig_and_resourcepolicy_read_back_and_removed_on_delete}, which writes
     * {@code {"AWS": {"Ref": "AWS::AccountId"}}}). In a list, account IDs become root ARNs too, a duplicate goes, and
     * a list left with one ARN reads back as a string (measured on AWS: P1). A service principal is kept as written.
     */
    @Test
    void anAccountIdPrincipalReadsBackAsTheAccountRootArn() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-principal-" + suffix;
        String fnName = "rp-principal-fn-" + suffix;
        String template = """
                {
                  "Resources": {
                    %s,
                    "FnPolicy": {
                      "Type": "AWS::Lambda::ResourcePolicy",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                        "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                          {"Sid": "Scalar", "Effect": "Allow", "Principal": {"AWS": {"Ref": "AWS::AccountId"}},
                           "Action": "lambda:GetFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                          {"Sid": "List", "Effect": "Allow",
                           "Principal": {"AWS": [{"Ref": "AWS::AccountId"}, "arn:aws:iam::000000000000:root"]},
                           "Action": "lambda:GetFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}},
                          {"Sid": "Service", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                           "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}]}
                      }
                    }
                  }
                }
                """.formatted(roleAndFunction(fnName));

        deploy("CreateStack", stackName, template, "CREATE_COMPLETE");
        try {
            String body = given().when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(200).extract().asString();
            JsonNode statements = MAPPER.readTree(MAPPER.readTree(body).path("Policy").stringValue(null))
                    .path("Statement");
            assertEquals(MAPPER.readTree("{\"AWS\": \"arn:aws:iam::000000000000:root\"}"),
                    statements.get(0).path("Principal"));
            assertEquals(MAPPER.readTree("{\"AWS\": \"arn:aws:iam::000000000000:root\"}"),
                    statements.get(1).path("Principal"));
            assertEquals(MAPPER.readTree("{\"Service\": \"s3.amazonaws.com\"}"), statements.get(2).path("Principal"));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * A list of one reads back as its value: in {@code Action}, {@code Resource}, {@code Principal} and a
     * {@code Condition} value (measured on AWS: L1).
     */
    @Test
    void aOneElementListReadsBackAsItsValue() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-lists-" + suffix;
        String fnName = "rp-lists-fn-" + suffix;
        String template = """
                {
                  "Resources": {
                    %s,
                    "FnPolicy": {
                      "Type": "AWS::Lambda::ResourcePolicy",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                        "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                          {"Sid": "Lists", "Effect": "Allow", "Principal": {"Service": ["sns.amazonaws.com"]},
                           "Action": ["lambda:InvokeFunction"], "Resource": [{"Fn::GetAtt": ["Fn", "Arn"]}],
                           "Condition": {"StringEquals": {"AWS:SourceAccount": [{"Ref": "AWS::AccountId"}]}}}]}
                      }
                    }
                  }
                }
                """.formatted(roleAndFunction(fnName));

        deploy("CreateStack", stackName, template, "CREATE_COMPLETE");
        try {
            String body = given().when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(200).extract().asString();
            JsonNode statements = MAPPER.readTree(MAPPER.readTree(body).path("Policy").stringValue(null))
                    .path("Statement");
            assertEquals(MAPPER.readTree("""
                    {"Sid": "Lists", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                     "Action": "lambda:InvokeFunction", "Resource": "arn:aws:lambda:us-east-1:000000000000:function:%s",
                     "Condition": {"StringEquals": {"AWS:SourceAccount": "000000000000"}}}""".formatted(fnName)),
                    statements.get(0));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * Floci runs no CloudFormation pre-deployment validation, so it behaves as AWS with
     * {@code DisableValidation=True}: a literal {@code ResourceArn} whose target already has a policy overwrites it,
     * and deleting the stack leaves no policy (measured on AWS: V1, V4). With validation on, AWS refuses this
     * create as {@code NAME_CONFLICT_VALIDATION} before provisioning (measured on AWS: B4, B5, V3, V6).
     */
    @Test
    void aLiteralResourceArnOverwritesAnExistingPolicyAsAwsDoesWithValidationOff() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String baseStack = "cfn-lambda-rp-vbase-" + suffix;
        String policyStack = "cfn-lambda-rp-vlit-" + suffix;
        String fnName = "rp-voff-fn-" + suffix;
        String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;

        deploy("CreateStack", baseStack, "{\"Resources\": {" + roleAndFunction(fnName) + "}}", "CREATE_COMPLETE");
        try {
            addPreExistingGrant(fnName);
            deploy("CreateStack", policyStack, "{\"Resources\": {" + takeOver("\"" + fnArn + "\"") + "}}",
                    "CREATE_COMPLETE");
            assertEquals(List.of("TakenOver"), policySids(fnName, null));

            CfnStackWaits.deleteStack(policyStack, CFN_AUTH);
            given().when().get("/2015-03-31/functions/" + fnName + "/policy").then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(policyStack, CFN_AUTH);
            CfnStackWaits.deleteStack(baseStack, CFN_AUTH);
        }
    }

    /**
     * A create that overwrote a target's policy and then fails puts that policy back as it rolls back, unlike
     * a delete of a stack that completed (measured on AWS: V8, with validation off; V1).
     */
    @Test
    void aFailedCreatePutsBackThePolicyItsResourcePolicyOverwrote() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String baseStack = "cfn-lambda-rp-v8base-" + suffix;
        String policyStack = "cfn-lambda-rp-v8-" + suffix;
        String fnName = "rp-v8-fn-" + suffix;
        String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
        String broken = broken(suffix, "TakeOver");

        deploy("CreateStack", baseStack, "{\"Resources\": {" + roleAndFunction(fnName) + "}}", "CREATE_COMPLETE");
        try {
            addPreExistingGrant(fnName);
            deploy("CreateStack", policyStack, "{\"Resources\": {" + takeOver("\"" + fnArn + "\"") + ", " + broken + "}}",
                    "ROLLBACK_COMPLETE");
            assertEquals(List.of("PreExisting"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(policyStack, CFN_AUTH);
            CfnStackWaits.deleteStack(baseStack, CFN_AUTH);
        }
    }

    /**
     * A create kept by {@code DisableRollback} keeps the new policy, also one a failed nested stack wrote, so
     * deleting the stack deletes it (measured on AWS for a root stack: B13+DV).
     */
    @Test
    void deletingAKeptFailedCreateDoesNotRestoreWhatItsNestedStackOverwrote() throws Exception {
        assertFailedCreateLeavesNoPolicyOnceDeleted("DisableRollback", "true");
    }

    /** {@code OnFailure=DELETE} deletes the failed create rather than rolling it back (not measured on AWS). */
    @Test
    void aFailedCreateDeletedByOnFailureDoesNotRestoreWhatItsNestedStackOverwrote() throws Exception {
        assertFailedCreateLeavesNoPolicyOnceDeleted("OnFailure", "DELETE");
    }

    private static void assertFailedCreateLeavesNoPolicyOnceDeleted(String parameter, String value) throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String baseStack = "cfn-lambda-rp-keptbase-" + suffix;
        String parentStack = "cfn-lambda-rp-kept-" + suffix;
        String bucket = "cfn-lambda-rp-kept-" + suffix;
        String fnName = "rp-kept-fn-" + suffix;
        String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
        String child = "{\"Resources\": {" + takeOver("\"" + fnArn + "\"") + ", " + broken(suffix, "TakeOver") + "}}";
        String parent = "{\"Resources\": {\"Child\": {\"Type\": \"AWS::CloudFormation::Stack\", \"Properties\": "
                + "{\"TemplateURL\": \"" + NestedTemplates.host(bucket, child) + "\"}}}}";

        deploy("CreateStack", baseStack, "{\"Resources\": {" + roleAndFunction(fnName) + "}}", "CREATE_COMPLETE");
        try {
            addPreExistingGrant(fnName);
            CfnRequests.cfn("CreateStack", parentStack)
                    .header("Authorization", CFN_AUTH)
                    .formParam("TemplateBody", parent)
                    .formParam("Capabilities.member.1", "CAPABILITY_IAM")
                    .formParam(parameter, value)
                    .when().post("/").then().statusCode(200);
            if ("DELETE".equals(value)) {
                CfnStackWaits.awaitStackDeleted(parentStack, CFN_AUTH);
            } else {
                CfnStackWaits.awaitStatus(parentStack, "CREATE_FAILED", CFN_AUTH);
                CfnStackWaits.deleteStack(parentStack, CFN_AUTH);
            }
            given().when().get("/2015-03-31/functions/" + fnName + "/policy").then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(parentStack, CFN_AUTH);
            CfnStackWaits.deleteStack(baseStack, CFN_AUTH);
            NestedTemplates.delete(bucket);
        }
    }

    /**
     * The same holds in an update over the policy the stack's own {@code AWS::Lambda::Permission} made: with
     * validation off, AWS overwrites the grant (measured on AWS: V2), where by default it refuses (measured on AWS: R7).
     */
    @Test
    void aLiteralResourceArnOverwritesThePolicyMadeByTheStacksOwnPermission() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-vown-" + suffix;
        String fnName = "rp-vown-fn-" + suffix;
        String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;

        deploy("CreateStack", stackName, "{\"Resources\": {" + roleAndFunction(fnName) + ", " + GRANT + "}}",
                "CREATE_COMPLETE");
        try {
            deploy("UpdateStack", stackName, "{\"Resources\": {" + roleAndFunction(fnName) + ", " + GRANT + ", "
                    + takeOver("\"" + fnArn + "\"") + "}}", "UPDATE_COMPLETE");
            assertEquals(List.of("TakenOver"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * Cloud Control has no template to validate: CreateResource overwrites a policy the target already has, and
     * DeleteResource removes the policy without putting the overwritten grant back (measured on AWS: B14).
     */
    @Test
    void cloudControlDeleteRemovesThePolicyInsteadOfRestoringWhatItsCreateOverwrote() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-cc-" + suffix;
        String fnName = "rp-cc-fn-" + suffix;
        String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
        String ct = "application/x-amz-json-1.0";

        deploy("CreateStack", stackName, "{\"Resources\": {" + roleAndFunction(fnName) + "}}", "CREATE_COMPLETE");
        try {
            given().contentType("application/json")
                    .body("{\"StatementId\":\"Existing\",\"Action\":\"lambda:InvokeFunction\","
                            + "\"Principal\":\"s3.amazonaws.com\"}")
                    .when().post("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(201);

            String desiredState = """
                    {"ResourceArn":"%s","PolicyDocument":{"Version":"2012-10-17","Statement":[
                      {"Sid":"CcGrant","Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},
                       "Action":"lambda:InvokeFunction","Resource":"%s"}]}}
                    """.formatted(fnArn, fnArn);
            String create = MAPPER.createObjectNode().put("TypeName", "AWS::Lambda::ResourcePolicy")
                    .put("DesiredState", desiredState).toString();
            String token = given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                    .contentType(ct).header("X-Amz-Target", "CloudApiService.CreateResource")
                    .body(create).when().post("/")
                    .then().statusCode(200).extract().path("ProgressEvent.RequestToken");
            JsonNode progress = CloudControlWaits.awaitCreateProgress(token, ct, null, Duration.ofSeconds(5));
            assertEquals("SUCCESS", progress.path("OperationStatus").stringValue(null), progress::toString);
            assertEquals(List.of("CcGrant"), policySids(fnName, null));

            // The create committed, so DeleteResource deletes; it does not put back the grant it overwrote.
            given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                    .contentType(ct).header("X-Amz-Target", "CloudApiService.DeleteResource")
                    .body("{\"TypeName\":\"AWS::Lambda::ResourcePolicy\",\"Identifier\":\"" + fnArn + "\"}")
                    .when().post("/")
                    .then().statusCode(200);
            given().when().get("/2015-03-31/functions/" + fnName + "/policy").then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * An update that swaps permissions for a {@code Fn::GetAtt} policy and then fails rolls back to the
     * original grants, which the policy had overwritten (measured on AWS: B3).
     */
    @Test
    void failedMigrationUpdateRestoresTheRetainedPermissionGrants() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-migfail-" + suffix;
        String fnName = "rp-migfail-fn-" + suffix;

        String initialTemplate = """
                {
                  "Resources": {
                    %s,
                    "PermS3": {
                      "Type": "AWS::Lambda::Permission",
                      "DeletionPolicy": "Retain",
                      "Properties": {"FunctionName": {"Ref": "Fn"}, "Action": "lambda:InvokeFunction",
                                     "Principal": "s3.amazonaws.com"}
                    },
                    "PermSns": {
                      "Type": "AWS::Lambda::Permission",
                      "DeletionPolicy": "Retain",
                      "Properties": {"FunctionName": {"Ref": "Fn"}, "Action": "lambda:InvokeFunction",
                                     "Principal": "sns.amazonaws.com"}
                    }
                  }
                }
                """.formatted(roleAndFunction(fnName));
        deploy("CreateStack", stackName, initialTemplate, "CREATE_COMPLETE");
        try {
            // AWS names a Permission's statement <stack>-<logicalId>-<random> (measured on AWS: B3, B9), so the
            // grants are compared by principal, not by Sid.
            assertEquals(List.of("s3.amazonaws.com", "sns.amazonaws.com"), policyServices(fnName));

            // The handover drops a grant, and a resource provisioned after it fails, so the update rolls back.
            String failingHandover = """
                    {
                      "Resources": {
                        %s,
                        "FnPolicy": {
                          "Type": "AWS::Lambda::ResourcePolicy",
                          "Properties": {
                            "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                            "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                              {"Sid": "PermS3", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                               "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}]}
                          }
                        },
                        %s
                      }
                    }
                    """.formatted(roleAndFunction(fnName), broken(suffix, "FnPolicy"));
            deploy("UpdateStack", stackName, failingHandover, "UPDATE_ROLLBACK_COMPLETE");

            // AWS names a Permission's statement <stack>-<logicalId>-<random> (measured on AWS: B3, B9), so the
            // grants are compared by principal, not by Sid.
            assertEquals(List.of("s3.amazonaws.com", "sns.amazonaws.com"), policyServices(fnName));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * An update with a document Lambda refuses fails, and the stack rolls back with the grant in place.
     * Deviation from AWS (docs/services/cloudformation.md): Floci refuses the document before it writes, so the grant is never
     * touched. AWS clears a target's policy on a refused put (measured on AWS: C1, NA1); whether its rollback
     * writes the grant back after this refusal is unmeasured.
     */
    @Test
    void invalidPolicyUpdateRollsBackAndKeepsTheGrants() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-invalid-" + suffix;
        String fnName = "rp-invalid-fn-" + suffix;
        String policyTemplate = """
                {
                  "Resources": {
                    %s,
                    "FnPolicy": {
                      "Type": "AWS::Lambda::ResourcePolicy",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                        "PolicyDocument": {"Version": "2012-10-17", "Statement": [%s]}
                      }
                    }
                  }
                }
                """;
        String good = """
                {"Sid": "Grant1", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}""";
        // AWS refuses a string Condition (measured on AWS: C9).
        String malformed = """
                {"Sid": "Grant2", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                 "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]},
                 "Condition": "not-an-object"}""";

        deploy("CreateStack", stackName, policyTemplate.formatted(roleAndFunction(fnName), good),
                "CREATE_COMPLETE");
        try {
            deploy("UpdateStack", stackName, policyTemplate.formatted(roleAndFunction(fnName), malformed),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of("Grant1"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * An in-place update that succeeded is undone when a later resource fails: the rollback writes doc A back
     * (measured on AWS: B6). Deviation from AWS (docs/services/cloudformation.md): Floci puts back the live
     * policy, so a grant added outside the stack after the create survives; AWS writes the previous template's
     * document and drops it (B6O).
     */
    @Test
    void aLaterFailureRollsAnInPlacePolicyUpdateBack() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-inplace-" + suffix;
        String fnName = "rp-inplace-fn-" + suffix;
        String policy = """
                "FnPolicy": {"Type": "AWS::Lambda::ResourcePolicy", "Properties": {
                  "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Allow",
                    "Principal": {"Service": "%s"}, "Action": "lambda:InvokeFunction",
                    "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}]}}}""";
        String broken = broken(suffix, "FnPolicy");

        deploy("CreateStack", stackName, "{\"Resources\": {" + roleAndFunction(fnName) + ", "
                + policy.formatted("DocA", "sns.amazonaws.com") + "}}", "CREATE_COMPLETE");
        try {
            deploy("UpdateStack", stackName, "{\"Resources\": {" + roleAndFunction(fnName) + ", "
                    + policy.formatted("DocB", "sqs.amazonaws.com") + ", " + broken + "}}", "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of("DocA"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * PutResourcePolicy refuses what AWS refuses, with AWS's code and message (measured on AWS, cases C0 to C13):
     * a Resource that is not exactly the target (C1, C3, C4, C5), {@code NotResource} (C10), an empty Statement
     * list (C11b) and a statement without Resource (C11c) all answer {@code Policy has syntax errors.}; a string
     * Condition answers {@code Syntax error at position (-1,-1)} (C9). {@code NotPrincipal} in any form, and
     * {@code Action} next to {@code NotAction}, answer {@code Policy has syntax errors.} too (measured on AWS: NP1, NA1);
     * {@code NotAction} alone is accepted and read back as written (NA1). A document over 20480 characters answers
     * {@code ValidationException} (aws-emulator-evaluation-suite {@code check_put_resource_policy_length_exceeded}),
     * and so does a {@code ResourceArn} that is not a full ARN (measured on AWS: REP5).
     *
     * <p>Deviation from AWS (docs/services/cloudformation.md): the target's existing grant survives a refused put.
     * AWS leaves the target with no policy after a {@code Policy has syntax errors.} refusal (measured on AWS:
     * C1, NA1); Floci validates before it writes, and a failed call that destroys state is a rough edge no caller
     * depends on.
     */
    /**
     * A {@code Principal} key outside IAM's policy grammar ({@code "AWS" | "Federated" | "Service" | "CanonicalUser"},
     * IAM User Guide, "Grammar of the IAM JSON policy language") is refused with {@code Syntax error at position
     * (-1,-1)}, alone, beside a valid key or in another case. {@code CanonicalUser}, which the grammar's notes say most
     * resource-based policies do not support, is refused with Lambda's invalid-principal message. {@code {"*": "*"}},
     * which the grammar leaves out, is accepted and reads back as {@code "*"} (measured on AWS: PK1).
     */
    @Test
    void refusesAPrincipalKeyOutsideThePolicyGrammar() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-principal-" + suffix;
        String fnName = "rp-principal-fn-" + suffix;

        deploy("CreateStack", stackName, "{\"Resources\": {" + roleAndFunction(fnName) + "}}", "CREATE_COMPLETE");
        try {
            String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
            String grant = ",\"Effect\":\"Allow\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"" + fnArn + "\"";
            for (String principal : List.of("{\"Foo\":\"000000000000\"}", "{\"aws\":\"000000000000\"}",
                    "{\"AWS\":\"000000000000\",\"Foo\":\"x\"}")) {
                assertRefused(fnArn, statement("\"Principal\":" + principal + grant), "Syntax error at position (-1,-1)");
            }
            assertRefused(fnArn, statement("\"Principal\":{\"CanonicalUser\":"
                    + "\"79a59df900b949e55d96a1e698fbacedfd6e09d98eacf8f8d5218e7cd47ef2be\"}" + grant),
                    "The provided principal was invalid. Please check the principal and try again.");

            lambdaService.putResourcePolicy("us-east-1", fnArn,
                    statement("\"Principal\":{\"Federated\":\"cognito-identity.amazonaws.com\"}" + grant));
            lambdaService.putResourcePolicy("us-east-1", fnArn, statement("\"Principal\":{\"*\":\"*\"}" + grant));
            String body = given().when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(200).extract().asString();
            JsonNode policy = MAPPER.readTree(MAPPER.readTree(body).path("Policy").stringValue(null));
            assertEquals("*", policy.path("Statement").path(0).path("Principal").stringValue(null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    @Test
    void rejectsWhatAwsRejectsWithAwsMessagesAndKeepsTheExistingGrant() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-validate-" + suffix;
        String fnName = "rp-val-fn-" + suffix;

        deploy("CreateStack", stackName, aliasAndExistingGrantTemplate(fnName), "CREATE_COMPLETE");
        try {
            String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
            String aliasArn = fnArn + ":live";
            String otherFunction = "arn:aws:lambda:us-east-1:000000000000:function:rp-val-other-" + suffix;
            String allow = "\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"s3.amazonaws.com\"},"
                    + "\"Action\":\"lambda:InvokeFunction\"";
            String syntaxErrors = "Policy has syntax errors.";

            assertRefused(fnArn, statement(allow + ",\"Resource\":\"*\""), syntaxErrors);
            assertRefused(fnArn, statement(allow + ",\"Resource\":[\"" + fnArn + "\",\"" + aliasArn + "\"]"),
                    syntaxErrors);
            assertRefused(fnArn, statement(allow + ",\"Resource\":\"" + otherFunction + "\""), syntaxErrors);
            assertRefused(aliasArn, statement(allow + ",\"Resource\":\"*\""), syntaxErrors);
            assertRefused(fnArn, statement(allow + ",\"NotResource\":\"" + otherFunction + "\""), syntaxErrors);
            // Floci's own refusal of <function>:* does not mask AWS's refusal of the list (measured on AWS: C13e).
            assertRefused(fnArn, statement(allow + ",\"Resource\":[\"" + fnArn + ":*\",\"" + otherFunction + "\"]"),
                    syntaxErrors);
            assertRefused(fnArn, "{\"Version\":\"2012-10-17\",\"Statement\":[]}", syntaxErrors);
            assertRefused(fnArn, statement(allow), syntaxErrors);
            assertRefused(fnArn, statement(allow + ",\"Resource\":\"" + fnArn + "\",\"Condition\":\"aws:SourceArn\""),
                    "Syntax error at position (-1,-1)");
            // A null Condition is refused too (measured on AWS: C13b).
            assertRefused(fnArn, statement(allow + ",\"Resource\":\"" + fnArn + "\",\"Condition\":null"), syntaxErrors);

            // Lambda refuses NotPrincipal in every form (measured on AWS: NP1), and Action next to NotAction (NA1).
            String serviceAndAction = "\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"s3.amazonaws.com\"},"
                    + "\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"" + fnArn + "\"";
            String root = "arn:aws:iam::000000000000:root";
            assertRefused(fnArn, statement(serviceAndAction + ",\"NotPrincipal\":{\"AWS\":\"" + root + "\"}"),
                    syntaxErrors);
            assertRefused(fnArn, statement(serviceAndAction + ",\"NotPrincipal\":{\"AWS\":null}"), syntaxErrors);
            assertRefused(fnArn, statement("\"Effect\":\"Allow\",\"NotPrincipal\":{\"AWS\":\"" + root + "\"},"
                    + "\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"" + fnArn + "\""), syntaxErrors);
            assertRefused(fnArn, statement(serviceAndAction + ",\"NotAction\":\"lambda:GetFunction\""), syntaxErrors);
            // Deviation from AWS (docs/services/cloudformation.md): AWS answers a number under NotPrincipal with
            // "Syntax error at position (-1,-1)" (NP1); Floci refuses every NotPrincipal with one message.
            String numberPrincipal = statement(serviceAndAction + ",\"NotPrincipal\":{\"AWS\":123}");
            assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", fnArn, numberPrincipal)).getErrorCode());

            // A missing alias is refused (C12a). Another account's (C7) or partition's (C8) ARN is refused too.
            // Deviation from AWS (docs/services/cloudformation.md): AWS answers AccessDeniedException and
            // InvalidParameterValueException "Invalid ARN ..."; Floci answers ResourceNotFoundException, as its
            // other Lambda APIs do.
            String valid = statement(allow + ",\"Resource\":\"" + fnArn + "\"");
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", fnArn + ":missing", valid)).getErrorCode());
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1",
                            "arn:aws-cn:lambda:us-east-1:000000000000:function:" + fnName, valid)).getErrorCode());
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1",
                            "arn:aws:lambda:us-east-1:999999999999:function:" + fnName, valid)).getErrorCode());

            // A short name or a partial ARN is refused by put and by delete alike (measured on AWS: REP5).
            for (String notAnArn : List.of(fnName, "000000000000:function:" + fnName)) {
                AwsException refusedPut = assertThrows(AwsException.class,
                        () -> lambdaService.putResourcePolicy("us-east-1", notAnArn, valid));
                assertEquals("ValidationException", refusedPut.getErrorCode());
                assertEquals(notAFunctionArn(notAnArn), refusedPut.getMessage());
                AwsException refusedDelete = assertThrows(AwsException.class,
                        () -> lambdaService.deleteResourcePolicy("us-east-1", notAnArn));
                assertEquals(notAFunctionArn(notAnArn), refusedDelete.getMessage());
            }

            String oversized = "{\"Version\":\"2012-10-17\",\"Statement\":["
                    + String.join(",", Collections.nCopies(200, "{" + allow + ",\"Resource\":\"" + fnArn + "\"}")) + "]}";
            AwsException tooLong = assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", fnArn, oversized));
            assertEquals("ValidationException", tooLong.getErrorCode());
            assertEquals("1 validation error detected: Value '" + oversized + "' at 'policy' failed to satisfy"
                    + " constraint: Member must have length less than or equal to 20480", tooLong.getMessage());

            assertEquals(List.of("ExistingGrant"), policySids(fnName, null));

            String notActionAlone = statement("\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"s3.amazonaws.com\"},"
                    + "\"NotAction\":\"lambda:GetFunction\",\"Resource\":\"" + fnArn + "\"");
            lambdaService.putResourcePolicy("us-east-1", fnArn, notActionAlone);
            String body = given().when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(200).extract().asString();
            JsonNode policy = MAPPER.readTree(MAPPER.readTree(body).path("Policy").stringValue(null));
            assertEquals("lambda:GetFunction", policy.path("Statement").get(0).path("NotAction").stringValue(null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * AWS accepts {@code <function>:*} on a function policy and reads it back with the function's policy, not an
     * alias's (measured on AWS: C2; what it grants was not measured). Floci keeps every policy of a function in one list
     * told apart by Resource, where its IAM evaluation would let that wildcard grant every alias and version too,
     * so Floci refuses it. Deviation from AWS (docs/services/cloudformation.md): AWS accepts it. {@code *} is
     * refused on AWS as well (C1).
     */
    @Test
    void functionPolicyRefusesTheFunctionWildcardAwsAccepts() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-wild-" + suffix;
        String fnName = "rp-wild-fn-" + suffix;

        deploy("CreateStack", stackName, aliasAndExistingGrantTemplate(fnName), "CREATE_COMPLETE");
        try {
            String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
            String allow = "\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"s3.amazonaws.com\"},"
                    + "\"Action\":\"lambda:InvokeFunction\"";
            assertRefused(fnArn, statement(allow + ",\"Resource\":\"" + fnArn + ":*\""),
                    "Floci does not support the Resource " + fnArn + ":* on a function policy; name the function ARN.");

            assertEquals(List.of("ExistingGrant"), policySids(fnName, null));
            given().queryParam("Qualifier", "live")
                    .when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /** A function with a version, alias {@code live}, and a function policy holding {@code ExistingGrant}. */
    private static String aliasAndExistingGrantTemplate(String fnName) {
        return """
                {
                  "Resources": {
                    %s,
                    "Ver": {
                      "Type": "AWS::Lambda::Version",
                      "Properties": {"FunctionName": {"Ref": "Fn"}}
                    },
                    "Live": {
                      "Type": "AWS::Lambda::Alias",
                      "Properties": {
                        "FunctionName": {"Ref": "Fn"},
                        "Name": "live",
                        "FunctionVersion": {"Fn::GetAtt": ["Ver", "Version"]}
                      }
                    },
                    "FnPolicy": {
                      "Type": "AWS::Lambda::ResourcePolicy",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                        "PolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [
                            {"Sid": "ExistingGrant", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                             "Action": "lambda:InvokeFunction", "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}
                          ]
                        }
                      }
                    }
                  }
                }
                """.formatted(roleAndFunction(fnName));
    }

    /** An {@code AWS::Lambda::Permission} on the template's {@code Fn}. */
    private static final String GRANT = """
            "Grant": {"Type": "AWS::Lambda::Permission", "Properties": {
              "FunctionName": {"Ref": "Fn"}, "Principal": "s3.amazonaws.com", "Action": "lambda:InvokeFunction"}}""";

    /** A {@code ResourcePolicy} named {@code TakeOver} granting SNS, its {@code ResourceArn} and Resource the given JSON. */
    private static String takeOver(String resourceArnJson) {
        return """
                "TakeOver": {"Type": "AWS::Lambda::ResourcePolicy", "Properties": {
                  "ResourceArn": %s,
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                    {"Sid": "TakenOver", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                     "Action": "lambda:InvokeFunction", "Resource": %s}]}}}""".formatted(resourceArnJson, resourceArnJson);
    }

    /**
     * A {@code ResourceArn} that is not a function ARN fails with Lambda's own refusal of it (aws-emulator-evaluation-suite
     * {@code check_delete_resource_policy_off_pattern_arn_rejected}; measured on AWS: REP5), not with an error
     * from reading the target's current policy first. Deviation from AWS (docs/services/cloudformation.md): AWS refuses
     * both earlier, in property validation against the registry schema's pattern: before provisioning, creating
     * nothing ({@code check_deploy_lambda_resource_policy_dotted_resource_arn_rejected}; measured on AWS: REP6), and,
     * with {@code DisableValidation}, as the resource's failure (REP6+DV). Floci runs no such validation, so Lambda's
     * refusal is the resource's reason. All end {@code ROLLBACK_COMPLETE}.
     */
    @Test
    void aResourceArnThatIsNotAFunctionArnFailsWithLambdasRefusal() throws Exception {
        for (String notAFunction : List.of("rp-dotted-fn.live", "arn:aws:s3:::rp-not-a-function")) {
            String stackName = "cfn-lambda-rp-badarn-" + Long.toString(System.nanoTime(), 36);
            String template = """
                    {
                      "Resources": {
                        "FnPolicy": {
                          "Type": "AWS::Lambda::ResourcePolicy",
                          "Properties": {
                            "ResourceArn": "%s",
                            "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                              "Principal": {"Service": "s3.amazonaws.com"}, "Action": "lambda:InvokeFunction",
                              "Resource": "%s"}]}
                          }
                        }
                      }
                    }
                    """.formatted(notAFunction, notAFunction);
            try {
                deploy("CreateStack", stackName, template, "ROLLBACK_COMPLETE");
                List<String> reasons = CfnRequests.cfn("DescribeStackEvents", stackName)
                        .header("Authorization", CFN_AUTH).when().post("/").then().statusCode(200)
                        .extract().xmlPath().getList("**.findAll { it.name() == 'ResourceStatusReason' }", String.class);
                assertTrue(reasons.stream().anyMatch(reason -> reason.contains(notAFunctionArn(notAFunction))),
                        notAFunction + " failed with " + reasons);
            } finally {
                CfnStackWaits.deleteStack(stackName, CFN_AUTH);
            }
        }
    }

    /**
     * A stack an older Floci created before this type had a provisioner holds the dispatcher's stub. Its next update
     * creates the real policy, and the stack then deletes cleanly (upstream convention:
     * CloudFormationEventsArchiveIntegrationTest's updateAfterStubUpgradeProvisionsTheRealArchive, which stubs the
     * resource under an unsupported type first).
     */
    @Test
    void anUpdateOfAStubFromBeforeThisProvisionerCreatesThePolicy() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-stub-" + suffix;
        String fnName = "rp-stub-fn-" + suffix;
        try {
            deploy("CreateStack", stackName, stubbedPolicy(fnName), "CREATE_COMPLETE");
            assertTrue(CfnRequests.physicalId(stackName, "FnPolicy", CFN_AUTH).startsWith("FnPolicy-"));

            deploy("UpdateStack", stackName, "{\"Resources\": {" + roleAndFunction(fnName) + ", " + realPolicy() + "}}",
                    "UPDATE_COMPLETE");
            assertEquals(List.of("Real"), policySids(fnName, null));
            assertEquals("arn:aws:lambda:us-east-1:000000000000:function:" + fnName,
                    CfnRequests.physicalId(stackName, "FnPolicy", CFN_AUTH));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * When that update fails, the rollback restores the stub and removes the policy the update wrote, and the stack
     * still deletes cleanly (upstream convention: ReplacementCleanupTest's stub migration rollbacks).
     */
    @Test
    void rollingBackAStubMigrationRestoresTheStubAndTheStackStillDeletes() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-stubrb-" + suffix;
        String fnName = "rp-stubrb-fn-" + suffix;
        String broken = broken(suffix, "FnPolicy");
        deploy("CreateStack", stackName, stubbedPolicy(fnName), "CREATE_COMPLETE");
        try {
            String stubId = CfnRequests.physicalId(stackName, "FnPolicy", CFN_AUTH);

            deploy("UpdateStack", stackName,
                    "{\"Resources\": {" + roleAndFunction(fnName) + ", " + realPolicy() + ", " + broken + "}}",
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(stubId, CfnRequests.physicalId(stackName, "FnPolicy", CFN_AUTH));
            given().when().get("/2015-03-31/functions/" + fnName + "/policy").then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    private static String stubbedPolicy(String fnName) {
        return "{\"Resources\": {" + roleAndFunction(fnName)
                + ", \"FnPolicy\": {\"Type\": \"AWS::Foo::Bar\", \"Properties\": {}}}}";
    }

    private static String realPolicy() {
        return """
                "FnPolicy": {
                  "Type": "AWS::Lambda::ResourcePolicy",
                  "Properties": {
                    "ResourceArn": {"Fn::GetAtt": ["Fn", "Arn"]},
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "Real", "Effect": "Allow",
                      "Principal": {"Service": "s3.amazonaws.com"}, "Action": "lambda:InvokeFunction",
                      "Resource": {"Fn::GetAtt": ["Fn", "Arn"]}}]}
                  }
                }""";
    }

    private static void addPreExistingGrant(String fnName) {
        given().contentType("application/json")
                .body("{\"StatementId\":\"PreExisting\",\"Action\":\"lambda:InvokeFunction\","
                        + "\"Principal\":\"s3.amazonaws.com\"}")
                .when().post("/2015-03-31/functions/" + fnName + "/policy")
                .then().statusCode(201);
    }

    private static String statement(String body) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"S\"," + body + "}]}";
    }

    private void assertRefused(String targetArn, String document, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> lambdaService.putResourcePolicy("us-east-1", targetArn, document), document);
        assertEquals("InvalidParameterValueException", refused.getErrorCode(), document);
        assertEquals(message, refused.getMessage(), document);
    }

    /** AWS's answer to a {@code ResourceArn} that is not a full function ARN (measured on AWS: REP5). */
    private static String notAFunctionArn(String resourceArn) {
        return "1 validation error detected: Value '" + resourceArn + "' at 'resourceArn' failed to satisfy constraint:"
                + " Member must satisfy regular expression pattern: arn:(aws[a-zA-Z-]*)?:lambda:(eusc-)?[a-z]{2}"
                + "((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}:\\d{12}:(function:[a-zA-Z0-9-_]+(:(\\$LATEST(\\.PUBLISHED)?"
                + "|[a-zA-Z0-9-_])+)?|runtime/[a-zA-Z0-9-_./]+)";
    }

    /** A permission on a function that does not exist, provisioned after {@code dependsOn}, so the stack fails there. */
    private static String broken(String suffix, String dependsOn) {
        return """
                "Broken": {"Type": "AWS::Lambda::Permission", "DependsOn": "%s",
                  "Properties": {"FunctionName": "rp-missing-fn-%s", "Action": "lambda:InvokeFunction",
                                 "Principal": "s3.amazonaws.com"}}""".formatted(dependsOn, suffix);
    }

    private static String roleAndFunction(String fnName) {
        return """
                "Role": {
                  "Type": "AWS::IAM::Role",
                  "Properties": {
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                      {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
                  }
                },
                "Fn": {
                  "Type": "AWS::Lambda::Function",
                  "Properties": {
                    "FunctionName": "%s",
                    "Runtime": "python3.12",
                    "Handler": "index.handler",
                    "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                    "Code": {"ZipFile": "def handler(e, c): return 'ok'"}
                  }
                }
                """.formatted(fnName);
    }

    private static void deploy(String action, String stackName, String template, String expectedStatus) {
        CfnRequests.deploy(action, stackName, template, CFN_AUTH, expectedStatus, "CAPABILITY_IAM");
    }

    private static List<String> policyServices(String fnName) throws Exception {
        String body = given().when().get("/2015-03-31/functions/" + fnName + "/policy")
                .then().statusCode(200).extract().asString();
        JsonNode policy = MAPPER.readTree(MAPPER.readTree(body).path("Policy").stringValue(null));
        List<String> services = new ArrayList<>();
        for (JsonNode stmt : policy.path("Statement")) {
            services.add(stmt.path("Principal").path("Service").stringValue(null));
        }
        return services;
    }

    private static List<String> policySids(String fnName, String qualifier) throws Exception {
        String path = "/2015-03-31/functions/" + fnName + "/policy";
        String body = qualifier == null
                ? given().when().get(path).then().statusCode(200).extract().asString()
                : given().queryParam("Qualifier", qualifier).when().get(path)
                        .then().statusCode(200).extract().asString();
        JsonNode response = MAPPER.readTree(body);
        JsonNode policy = MAPPER.readTree(response.path("Policy").stringValue(null));
        List<String> sids = new ArrayList<>();
        for (JsonNode stmt : policy.path("Statement")) {
            sids.add(stmt.path("Sid").stringValue(null));
        }
        return sids;
    }
}
