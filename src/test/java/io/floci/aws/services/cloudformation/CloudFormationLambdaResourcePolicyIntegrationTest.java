package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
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
import java.util.List;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static io.restassured.config.RestAssuredConfig.config;
import static io.restassured.http.ContentType.TEXT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
            assertEquals(List.of("PermS3", "PermSns"), policySids(fnName, null));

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

            // Deleting the alias drops its grants, so an alias recreated under the same name starts clean.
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
            assertEquals(List.of("PermS3", "PermSns"), policySids(fnName, null));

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
                        "Broken": {
                          "Type": "AWS::Lambda::Permission",
                          "DependsOn": "FnPolicy",
                          "Properties": {"FunctionName": "rp-missing-fn-%s", "Action": "lambda:InvokeFunction",
                                         "Principal": "s3.amazonaws.com"}
                        }
                      }
                    }
                    """.formatted(roleAndFunction(fnName), suffix);
            deploy("UpdateStack", stackName, failingHandover, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(List.of("PermS3", "PermSns"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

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
                 "Action": "lambda:InvokeFunction"}""";
        String malformed = """
                {"Sid": "Grant2", "Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"},
                 "Action": "lambda:InvokeFunction", "Condition": "not-an-object"}""";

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

    @Test
    void rejectsOutOfScopeMalformedAndWrongTargetPoliciesWithoutCorruptingExistingGrants() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-validate-" + suffix;
        String fnName = "rp-val-fn-" + suffix;

        deploy("CreateStack", stackName, aliasAndExistingGrantTemplate(fnName), "CREATE_COMPLETE");
        try {
            String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
            String aliasArn = fnArn + ":live";

            // Alias policy with wildcard or mixed list spanning function + alias must be rejected.
            String wildcardOnAlias = """
                    {"Version":"2012-10-17","Statement":[{"Sid":"Bad","Effect":"Allow",
                     "Principal":{"Service":"s3.amazonaws.com"},"Action":"lambda:InvokeFunction","Resource":"*"}]}
                    """;
            assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", aliasArn, wildcardOnAlias)).getErrorCode());

            String mixedList = """
                    {"Version":"2012-10-17","Statement":[{"Sid":"Mixed","Effect":"Allow",
                     "Principal":{"Service":"s3.amazonaws.com"},"Action":"lambda:InvokeFunction",
                     "Resource":["%s","%s"]}]}
                    """.formatted(fnArn, aliasArn);
            assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", aliasArn, mixedList)).getErrorCode());

            // Nonexistent alias and cross-account ARN must be rejected as ResourceNotFoundException.
            String validDoc = """
                    {"Version":"2012-10-17","Statement":[{"Sid":"S1","Effect":"Allow",
                     "Principal":{"Service":"s3.amazonaws.com"},"Action":"lambda:InvokeFunction"}]}
                    """;
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", fnArn + ":missing", validDoc)).getErrorCode());
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.deleteResourcePolicy("us-east-1", fnArn + ":missing")).getErrorCode());

            // The caller's own account and name, but another partition's ARN, names no function of the caller's.
            String foreignPartitionArn = "arn:aws-cn:lambda:us-east-1:000000000000:function:" + fnName;
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", foreignPartitionArn, validDoc)).getErrorCode());
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.deleteResourcePolicy("us-east-1", foreignPartitionArn)).getErrorCode());

            String foreignAccountArn = "arn:aws:lambda:us-east-1:999999999999:function:" + fnName;
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", foreignAccountArn, validDoc)).getErrorCode());
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> lambdaService.deleteResourcePolicy("us-east-1", foreignAccountArn)).getErrorCode());

            // Empty statement and malformed non-object Condition must be rejected.
            assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", fnArn,
                            "{\"Version\":\"2012-10-17\",\"Statement\":[{}]}")).getErrorCode());

            String badCondition = """
                    {"Version":"2012-10-17","Statement":[{"Sid":"BadCond","Effect":"Allow",
                     "Principal":{"Service":"s3.amazonaws.com"},"Action":"lambda:InvokeFunction",
                     "Resource":"%s","Condition":"not-an-object"}]}
                    """.formatted(fnArn);
            assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                    () -> lambdaService.putResourcePolicy("us-east-1", fnArn, badCondition)).getErrorCode());

            // The preexisting grant on the function survived every rejected write.
            assertEquals(List.of("ExistingGrant"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    @Test
    void functionPolicyRejectsWildcardResourcesThatWouldAlsoGrantItsAliasesAndVersions() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lambda-rp-wild-" + suffix;
        String fnName = "rp-wild-fn-" + suffix;

        deploy("CreateStack", stackName, aliasAndExistingGrantTemplate(fnName), "CREATE_COMPLETE");
        try {
            String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;
            // IAM glob-matches a statement's Resource against the ARN a call names. On the function, each of
            // these would also authorize every alias and version, while AWS scopes a policy to its own target.
            for (String resource : List.of("\"*\"", "\"" + fnArn + ":*\"", "[\"" + fnArn + "\",\"*\"]")) {
                String document = """
                        {"Version":"2012-10-17","Statement":[{"Sid":"Wild","Effect":"Allow",
                         "Principal":{"Service":"s3.amazonaws.com"},"Action":"lambda:InvokeFunction","Resource":%s}]}
                        """.formatted(resource);
                assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                        () -> lambdaService.putResourcePolicy("us-east-1", fnArn, document)).getErrorCode(),
                        "Resource " + resource);
            }

            assertEquals(List.of("ExistingGrant"), policySids(fnName, null));
            given().queryParam("Qualifier", "live")
                    .when().get("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    @Test
    void parentRollbackRestoresTheGrantsANestedStacksPolicyCreateOverwrote() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String baseStack = "cfn-lambda-rp-base-" + suffix;
        String parentStack = "cfn-lambda-rp-parent-" + suffix;
        String bucket = "cfn-lambda-rp-nested-" + suffix;
        String fnName = "rp-nested-fn-" + suffix;
        String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;

        deploy("CreateStack", baseStack, "{\"Resources\": {" + roleAndFunction(fnName) + "}}", "CREATE_COMPLETE");
        try {
            given().contentType("application/json")
                    .body("{\"StatementId\":\"PreExisting\",\"Action\":\"lambda:InvokeFunction\","
                            + "\"Principal\":\"s3.amazonaws.com\"}")
                    .when().post("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(201);

            given().when().put("/" + bucket).then().statusCode(200);
            String childTemplate = """
                    {"Resources": {"TakeOver": {"Type": "AWS::Lambda::ResourcePolicy", "Properties": {
                      "ResourceArn": "%s",
                      "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                        {"Sid": "TakenOver", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                         "Action": "lambda:InvokeFunction", "Resource": "%s"}]}}}}}
                    """.formatted(fnArn, fnArn);
            given().contentType("application/json").body(childTemplate)
                    .when().put("/" + bucket + "/child.json").then().statusCode(200);

            // The child completes, and so commits on its own, before the parent's later resource fails.
            String parentTemplate = """
                    {"Resources": {
                      "ChildStack": {"Type": "AWS::CloudFormation::Stack",
                                     "Properties": {"TemplateURL": "http://localhost/%s/child.json"}}%s
                    }}
                    """.formatted(bucket, CfnStackWaits.failingResourceAfter("ChildStack"));
            deploy("CreateStack", parentStack, parentTemplate, "ROLLBACK_COMPLETE");

            assertEquals(List.of("PreExisting"), policySids(fnName, null));
        } finally {
            CfnStackWaits.deleteStack(parentStack, CFN_AUTH);
            CfnStackWaits.deleteStack(baseStack, CFN_AUTH);
        }
    }

    @Test
    void aNestedStackUpdatedDirectlyCommitsItsPolicyCreateSoRemovingThePolicyDeletesIt() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String baseStack = "cfn-lambda-rp-dbase-" + suffix;
        String parentStack = "cfn-lambda-rp-dparent-" + suffix;
        String bucket = "cfn-lambda-rp-direct-" + suffix;
        String fnName = "rp-direct-fn-" + suffix;
        String fnArn = "arn:aws:lambda:us-east-1:000000000000:function:" + fnName;

        deploy("CreateStack", baseStack, "{\"Resources\": {" + roleAndFunction(fnName) + "}}", "CREATE_COMPLETE");
        try {
            given().contentType("application/json")
                    .body("{\"StatementId\":\"PreExisting\",\"Action\":\"lambda:InvokeFunction\","
                            + "\"Principal\":\"s3.amazonaws.com\"}")
                    .when().post("/2015-03-31/functions/" + fnName + "/policy")
                    .then().statusCode(201);

            given().when().put("/" + bucket).then().statusCode(200);
            String handleOnly = "{\"Resources\": {\"Handle\": {\"Type\": \"AWS::CloudFormation::WaitConditionHandle\"}}}";
            given().contentType("application/json").body(handleOnly)
                    .when().put("/" + bucket + "/child.json").then().statusCode(200);
            deploy("CreateStack", parentStack, """
                    {"Resources": {"ChildStack": {"Type": "AWS::CloudFormation::Stack",
                                   "Properties": {"TemplateURL": "http://localhost/%s/child.json"}}}}
                    """.formatted(bucket), "CREATE_COMPLETE");
            String childStack = CfnRequests.physicalId(parentStack, "ChildStack", CFN_AUTH);

            // The child's own update, with no parent operation around it, creates the policy and commits.
            String withPolicy = """
                    {"Resources": {
                      "Handle": {"Type": "AWS::CloudFormation::WaitConditionHandle"},
                      "TakeOver": {"Type": "AWS::Lambda::ResourcePolicy", "Properties": {
                        "ResourceArn": "%s",
                        "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                          {"Sid": "TakenOver", "Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                           "Action": "lambda:InvokeFunction", "Resource": "%s"}]}}}}}
                    """.formatted(fnArn, fnArn);
            deploy("UpdateStack", childStack, withPolicy, "UPDATE_COMPLETE");
            assertEquals(List.of("TakenOver"), policySids(fnName, null));

            deploy("UpdateStack", childStack, handleOnly, "UPDATE_COMPLETE");
            given().when().get("/2015-03-31/functions/" + fnName + "/policy").then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(parentStack, CFN_AUTH);
            CfnStackWaits.deleteStack(baseStack, CFN_AUTH);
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
