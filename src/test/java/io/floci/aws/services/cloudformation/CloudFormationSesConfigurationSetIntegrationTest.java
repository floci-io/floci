package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationSesConfigurationSetIntegrationTest {
    private static final String SES_AUTH = "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/ses/aws4_request";
    private static final String ARCHIVE_ARN = "arn:aws:ses:us-east-1:000000000000:mailmanager-archive/a-cfn";

    private CloudFormationClient cfn;
    private String stackName;
    private boolean deleted;

    @Inject
    SesConfigurationSetService configurationSets;

    @Inject
    SesIdentityService identities;

    @BeforeEach
    void setUp() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        stackName = "cfn-ses-set-" + Long.toString(System.nanoTime(), 36);
        deleted = false;
    }

    @AfterEach
    void cleanUp() {
        try {
            if (!deleted) {
                cfn.deleteStack(request -> request.stackName(stackName));
                await().atMost(Duration.ofSeconds(15)).until(this::stackIsGone);
            }
        } finally {
            cfn.close();
        }
    }

    @Test
    void configurationSetRefCreatesTheSetBeforeItsEmailIdentityAndDeletesBoth() {
        String setName = stackName + "-delivery";
        String email = stackName + "@example.com";
        String template = """
                {
                  "AWSTemplateFormatVersion": "2010-09-09",
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s"}
                    },
                    "Identity": {
                      "Type": "AWS::SES::EmailIdentity",
                      "Properties": {
                        "EmailIdentity": "%s",
                        "ConfigurationSetAttributes": {
                          "ConfigurationSetName": {"Ref": "ConfigurationSet"}
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "ConfigurationSetRef": {"Value": {"Ref": "ConfigurationSet"}}
                  }
                }
                """.formatted(setName, email);

        cfn.createStack(request -> request.stackName(stackName).templateBody(template));
        Stack stack = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        assertEquals(setName, stack.outputs().getFirst().outputValue());
        assertEquals(setName, configurationSets.get(setName, "us-east-1").getName());
        assertEquals(setName, identities.getIdentityVerificationAttributes(email, "us-east-1")
                .getConfigurationSetName());

        cfn.deleteStack(request -> request.stackName(stackName));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertNull(configurationSets.find(setName, "us-east-1").orElse(null));
            assertNull(identities.getIdentityVerificationAttributes(email, "us-east-1"));
        });
        await().atMost(Duration.ofSeconds(15)).until(this::stackIsGone);
        deleted = true;
    }

    @Test
    void addingTheExistingGeneratedNameIsRefusedAndRollsBack() {
        String generated = createUnnamedConfigurationSet();
        String updatedTemplate = """
                {
                  "Resources": {
                    "ConfigurationSet": {"Type": "AWS::SES::ConfigurationSet", "Properties": {"Name": "%s"}}
                  },
                  "Outputs": {"ConfigurationSetRef": {"Value": {"Ref": "ConfigurationSet"}}}
                }
                """.formatted(generated);
        cfn.updateStack(request -> request.stackName(stackName).templateBody(updatedTemplate));

        Stack rolledBack = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(CfnStackWaits.failedResourceReason(stackName).contains("custom-named resource requires"));
        assertEquals(generated, rolledBack.outputs().getFirst().outputValue());
        assertEquals(generated, configurationSets.get(generated, "us-east-1").getName());
    }

    @Test
    void replacingTheGeneratedNameRollsBackAfterADependentResourceFails() {
        String generated = createUnnamedConfigurationSet();
        String replacement = stackName + "-named";
        updateWithDependentFailure(replacement);

        Stack rolledBack = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(generated, rolledBack.outputs().getFirst().outputValue());
        assertEquals(generated, configurationSets.get(generated, "us-east-1").getName());
        assertNull(configurationSets.find(replacement, "us-east-1").orElse(null));
    }

    @Test
    void tagsAndOptionsAreAppliedOnCreate() {
        String setName = stackName + "-options";
        cfn.createStack(request -> request.stackName(stackName).templateBody(optionsTemplate(setName)));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        getConfigurationSet(setName)
                .body("SendingOptions.SendingEnabled", equalTo(false))
                .body("ReputationOptions.ReputationMetricsEnabled", equalTo(false))
                .body("SuppressionOptions.SuppressedReasons", containsInAnyOrder("BOUNCE"))
                .body("DeliveryOptions.TlsPolicy", equalTo("REQUIRE"))
                .body("DeliveryOptions.MaxDeliverySeconds", equalTo(600))
                .body("VdmOptions.DashboardOptions.EngagementMetrics", equalTo("ENABLED"))
                .body("VdmOptions.GuardianOptions.OptimizedSharedDelivery", equalTo("DISABLED"))
                .body("ArchivingOptions.ArchiveArn", equalTo(ARCHIVE_ARN));
        listTags(setName).body("Tags", containsInAnyOrder(
                Map.of("Key", "team", "Value", "mail"), Map.of("Key", "env", "Value", "dev")));
    }

    @Test
    void anUpdateChangesAndRemovesTagsAndOptionsInPlace() {
        String setName = stackName + "-update";
        cfn.createStack(request -> request.stackName(stackName).templateBody(optionsTemplate(setName)));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
        given().contentType("application/json").header("Authorization", SES_AUTH)
                .body("""
                        {"ResourceArn": "%s", "Tags": [{"Key": "outside", "Value": "kept"}]}
                        """.formatted(configurationSetArn(setName)))
                .post("/v2/email/tags").then().statusCode(200);

        String updated = """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {
                        "Name": "%s",
                        "Tags": [{"Key": "team", "Value": "email"}],
                        "SuppressionOptions": {"SuppressedReasons": ["COMPLAINT"]},
                        "DeliveryOptions": {"TlsPolicy": "OPTIONAL"}
                      }
                    }
                  }
                }
                """.formatted(setName);
        cfn.updateStack(request -> request.stackName(stackName).templateBody(updated));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");

        getConfigurationSet(setName)
                .body("SendingOptions.SendingEnabled", equalTo(true))
                .body("ReputationOptions.ReputationMetricsEnabled", equalTo(true))
                .body("SuppressionOptions.SuppressedReasons", containsInAnyOrder("COMPLAINT"))
                .body("DeliveryOptions.TlsPolicy", equalTo("OPTIONAL"))
                .body("DeliveryOptions.MaxDeliverySeconds", nullValue())
                .body("VdmOptions", nullValue())
                .body("ArchivingOptions", nullValue());
        listTags(setName).body("Tags", containsInAnyOrder(
                Map.of("Key", "team", "Value", "email"), Map.of("Key", "outside", "Value", "kept")));
    }

    @Test
    void droppingSuppressionOptionsFallsBackToTheAccountList() {
        String setName = stackName + "-suppression";
        cfn.createStack(request -> request.stackName(stackName).templateBody(optionsTemplate(setName)));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        cfn.updateStack(request -> request.stackName(stackName).templateBody(namedTemplate(setName)));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");

        getConfigurationSet(setName)
                .body("SuppressionOptions", nullValue())
                .body("DeliveryOptions", nullValue());
        listTags(setName).body("Tags", equalTo(List.of()));
    }

    @Test
    void anInPlaceOptionChangeRollsBackAfterADependentResourceFails() {
        String setName = stackName + "-rollback";
        cfn.createStack(request -> request.stackName(stackName).templateBody(optionsTemplate(setName)));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        String updated = """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s", "Tags": [{"Key": "team", "Value": "changed"}]}
                    },
                    "BadSecret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "DependsOn": "ConfigurationSet",
                      "Properties": {"SecretString": "x", "GenerateSecretString": {"PasswordLength": 8}}
                    }
                  }
                }
                """.formatted(setName);
        cfn.updateStack(request -> request.stackName(stackName).templateBody(updated));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");

        getConfigurationSet(setName)
                .body("SendingOptions.SendingEnabled", equalTo(false))
                .body("SuppressionOptions.SuppressedReasons", containsInAnyOrder("BOUNCE"))
                .body("DeliveryOptions.TlsPolicy", equalTo("REQUIRE"));
        listTags(setName).body("Tags", containsInAnyOrder(
                Map.of("Key", "team", "Value", "mail"), Map.of("Key", "env", "Value", "dev")));
    }

    @Test
    void anUpdateWithATagSesRefusesFailsAsCreateDoesAndChangesNothing() {
        String setName = stackName + "-badtag";
        cfn.createStack(request -> request.stackName(stackName).templateBody(optionsTemplate(setName)));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        for (String badTag : List.of("{\"Key\": \"aws:reserved\", \"Value\": \"x\"}",
                "{\"Key\": \"team\", \"Value\": \"bad!value\"}")) {
            String updated = """
                    {
                      "Resources": {
                        "ConfigurationSet": {
                          "Type": "AWS::SES::ConfigurationSet",
                          "Properties": {
                            "Name": "%s",
                            "Tags": [%s],
                            "SendingOptions": {"SendingEnabled": true}
                          }
                        }
                      }
                    }
                    """.formatted(setName, badTag);
            cfn.updateStack(request -> request.stackName(stackName).templateBody(updated));
            CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");

            getConfigurationSet(setName).body("SendingOptions.SendingEnabled", equalTo(false));
            listTags(setName).body("Tags", containsInAnyOrder(
                    Map.of("Key", "team", "Value", "mail"), Map.of("Key", "env", "Value", "dev")));
        }

        String otherStack = stackName + "-create";
        String badCreate = """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s", "Tags": [{"Key": "aws:reserved", "Value": "x"}]}
                    }
                  }
                }
                """.formatted(otherStack);
        cfn.createStack(request -> request.stackName(otherStack).templateBody(badCreate));
        try {
            CfnStackWaits.awaitStatus(cfn, otherStack, "ROLLBACK_COMPLETE");
            assertNull(configurationSets.find(otherStack, "us-east-1").orElse(null));
        } finally {
            cfn.deleteStack(request -> request.stackName(otherStack));
        }
    }

    @Test
    void anUpdateSwapsATagKeyOnASetAtTheFiftyTagCeiling() {
        String setName = stackName + "-ceiling";
        cfn.createStack(request -> request.stackName(stackName)
                .templateBody(fiftyTagTemplate(setName, "k0", false)));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        cfn.updateStack(request -> request.stackName(stackName)
                .templateBody(fiftyTagTemplate(setName, "replacement", false)));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");

        listTags(setName).body("Tags.size()", equalTo(50))
                .body("Tags.Key", hasItem("replacement"))
                .body("Tags.Key", not(hasItem("k0")));
    }

    @Test
    void aTagKeySwapAtTheFiftyTagCeilingRollsBackToTheOriginalTags() {
        String setName = stackName + "-ceilingrb";
        cfn.createStack(request -> request.stackName(stackName)
                .templateBody(fiftyTagTemplate(setName, "k0", false)));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        cfn.updateStack(request -> request.stackName(stackName)
                .templateBody(fiftyTagTemplate(setName, "replacement", true)));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");

        listTags(setName).body("Tags.size()", equalTo(50))
                .body("Tags.Key", hasItem("k0"))
                .body("Tags.Key", not(hasItem("replacement")));
    }

    private String fiftyTagTemplate(String setName, String firstKey, boolean failingDependent) {
        StringBuilder tags = new StringBuilder("{\"Key\": \"" + firstKey + "\", \"Value\": \"v\"}");
        for (int index = 1; index < 50; index++) {
            tags.append(", {\"Key\": \"k").append(index).append("\", \"Value\": \"v\"}");
        }
        String dependent = failingDependent ? """
                ,
                    "BadSecret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "DependsOn": "ConfigurationSet",
                      "Properties": {"SecretString": "x", "GenerateSecretString": {"PasswordLength": 8}}
                    }
                """ : "";
        return """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s", "Tags": [%s]}
                    }%s
                  }
                }
                """.formatted(setName, tags, dependent);
    }

    @Test
    void booleanOptionsTakeTheCapitalisedStringsAParameterResolvesTo() {
        String setName = stackName + "-params";
        String template = """
                {
                  "Parameters": {
                    "Sending": {"Type": "String", "Default": "False"},
                    "Reputation": {"Type": "String", "Default": "True"}
                  },
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {
                        "Name": "%s",
                        "SendingOptions": {"SendingEnabled": {"Ref": "Sending"}},
                        "ReputationOptions": {"ReputationMetricsEnabled": {"Ref": "Reputation"}}
                      }
                    }
                  }
                }
                """.formatted(setName);
        cfn.createStack(request -> request.stackName(stackName).templateBody(template));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        getConfigurationSet(setName)
                .body("SendingOptions.SendingEnabled", equalTo(false))
                .body("ReputationOptions.ReputationMetricsEnabled", equalTo(true));
    }

    /** A CDK app tagging its stack with {@code Tags.of(...)}, plus a suppression setting Floci does not emulate. */
    @Test
    void unmodelledSuppressionValidationOptionsAreAcceptedAndNotStored() {
        String setName = stackName + "-validation";
        String template = """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {
                        "Name": "%s",
                        "Tags": [{"Key": "app", "Value": "cdk"}],
                        "SuppressionOptions": {
                          "SuppressedReasons": ["BOUNCE", "COMPLAINT"],
                          "ValidationOptions": {
                            "ConditionThreshold": {
                              "ConditionThresholdEnabled": "ENABLED",
                              "OverallConfidenceThreshold": {"ConfidenceVerdictThreshold": "HIGH"}
                            }
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted(setName);
        cfn.createStack(request -> request.stackName(stackName).templateBody(template));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        getConfigurationSet(setName)
                .body("SuppressionOptions.SuppressedReasons", containsInAnyOrder("BOUNCE", "COMPLAINT"))
                .body("SuppressionOptions.ValidationOptions", nullValue());
        listTags(setName).body("Tags", containsInAnyOrder(Map.of("Key", "app", "Value", "cdk")));
    }

    private String optionsTemplate(String setName) {
        return """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {
                        "Name": "%s",
                        "Tags": [{"Key": "team", "Value": "mail"}, {"Key": "env", "Value": "dev"}],
                        "SendingOptions": {"SendingEnabled": false},
                        "ReputationOptions": {"ReputationMetricsEnabled": "false"},
                        "SuppressionOptions": {"SuppressedReasons": ["BOUNCE"]},
                        "DeliveryOptions": {"TlsPolicy": "REQUIRE", "MaxDeliverySeconds": 600},
                        "VdmOptions": {
                          "DashboardOptions": {"EngagementMetrics": "ENABLED"},
                          "GuardianOptions": {"OptimizedSharedDelivery": "DISABLED"}
                        },
                        "ArchivingOptions": {"ArchiveArn": "%s"}
                      }
                    }
                  }
                }
                """.formatted(setName, ARCHIVE_ARN);
    }

    private String namedTemplate(String setName) {
        return """
                {
                  "Resources": {
                    "ConfigurationSet": {"Type": "AWS::SES::ConfigurationSet", "Properties": {"Name": "%s"}}
                  }
                }
                """.formatted(setName);
    }

    private ValidatableResponse getConfigurationSet(String setName) {
        return given().header("Authorization", SES_AUTH)
                .get("/v2/email/configuration-sets/" + setName)
                .then().statusCode(200);
    }

    private ValidatableResponse listTags(String setName) {
        return given().header("Authorization", SES_AUTH)
                .queryParam("ResourceArn", configurationSetArn(setName))
                .get("/v2/email/tags")
                .then().statusCode(200);
    }

    private static String configurationSetArn(String setName) {
        return "arn:aws:ses:us-east-1:000000000000:configuration-set/" + setName;
    }

    private String createUnnamedConfigurationSet() {
        String initialTemplate = """
                {
                  "Resources": {
                    "ConfigurationSet": {"Type": "AWS::SES::ConfigurationSet", "Properties": {}}
                  },
                  "Outputs": {"ConfigurationSetRef": {"Value": {"Ref": "ConfigurationSet"}}}
                }
                """;
        cfn.createStack(request -> request.stackName(stackName).templateBody(initialTemplate));
        return CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE")
                .outputs().getFirst().outputValue();
    }

    private void updateWithDependentFailure(String name) {
        String updatedTemplate = """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s"}
                    },
                    "BadSecret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "Properties": {
                        "SecretString": {"Ref": "ConfigurationSet"},
                        "GenerateSecretString": {"PasswordLength": 8}
                      }
                    }
                  },
                  "Outputs": {"ConfigurationSetRef": {"Value": {"Ref": "ConfigurationSet"}}}
                }
                """.formatted(name);
        cfn.updateStack(request -> request.stackName(stackName).templateBody(updatedTemplate));
    }

    private boolean stackIsGone() {
        try {
            return cfn.describeStacks(request -> request.stackName(stackName)).stacks().isEmpty();
        } catch (CloudFormationException expected) {
            return expected.statusCode() == 400;
        }
    }
}
