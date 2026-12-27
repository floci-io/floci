package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class CloudFormationCircularDependencyIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createStack_rejectsResourcesThatDependOnEachOther() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cycle-" + suffix;
        String firstQueueName = "cycle-first-" + suffix;
        String secondQueueName = "cycle-second-" + suffix;

        String template = """
                {
                  "Resources": {
                    "FirstQueue": {
                      "Type": "AWS::SQS::Queue",
                      "DependsOn": "SecondQueue",
                      "Properties": { "QueueName": "%s" }
                    },
                    "SecondQueue": {
                      "Type": "AWS::SQS::Queue",
                      "DependsOn": "FirstQueue",
                      "Properties": { "QueueName": "%s" }
                    }
                  }
                }
                """.formatted(firstQueueName, secondQueueName);

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateStack")
                .formParam("StackName", stackName)
                .formParam("TemplateBody", template)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", containsString("Circular dependency between resources"))
                .body("ErrorResponse.Error.Message", containsString("FirstQueue"))
                .body("ErrorResponse.Error.Message", containsString("SecondQueue"));

            assertQueueAbsent(firstQueueName);
            assertQueueAbsent(secondQueueName);
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteStack")
                .formParam("StackName", stackName)
                .post("/");
        }
    }

    @Test
    void createStack_namesOnlyTheResourcesInTheCycle() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cycle-names-" + suffix;

        // Downstream depends on the cycle but is not part of it.
        String template = """
                {
                  "Resources": {
                    "Downstream": { "Type": "AWS::SQS::Queue", "DependsOn": "FirstQueue" },
                    "FirstQueue": { "Type": "AWS::SQS::Queue", "DependsOn": "SecondQueue" },
                    "SecondQueue": { "Type": "AWS::SQS::Queue", "DependsOn": "FirstQueue" }
                  }
                }
                """;

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateStack")
                .formParam("StackName", stackName)
                .formParam("TemplateBody", template)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", containsString("FirstQueue"))
                .body("ErrorResponse.Error.Message", containsString("SecondQueue"))
                .body("ErrorResponse.Error.Message", not(containsString("Downstream")));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteStack")
                .formParam("StackName", stackName)
                .post("/");
        }
    }

    /**
     * ValidateTemplate refuses the cycle too, naming the pair in either order, as AWS's emulator
     * evaluation suite records it (cfnerr-validate-circular-dependson).
     */
    @Test
    void validateTemplate_rejectsResourcesThatDependOnEachOther() {
        String template = """
                {
                  "AWSTemplateFormatVersion": "2010-09-09",
                  "Resources": {
                    "First": { "Type": "AWS::CloudFormation::WaitConditionHandle", "DependsOn": "Second" },
                    "Second": { "Type": "AWS::CloudFormation::WaitConditionHandle", "DependsOn": "First" }
                  }
                }
                """;

        validateTemplate(template)
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", anyOf(
                    equalTo("Circular dependency between resources: [First, Second]"),
                    equalTo("Circular dependency between resources: [Second, First]")));
        validateTemplate(template.replace(", \"DependsOn\": \"First\"", "")).statusCode(200);
    }

    @Test
    void validateTemplate_rejectsACycleClosedByWhatTheResourcesRead() {
        String template = """
                {
                  "Resources": {
                    "Downstream": { "Type": "AWS::SQS::Queue", "DependsOn": "FirstQueue" },
                    "FirstQueue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": { "Tags": [{ "Key": "peer", "Value": { "Fn::Sub": "of-${SecondQueue}" } }] }
                    },
                    "SecondQueue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": { "Tags": [{ "Key": "peer", "Value": { "Fn::GetAtt": ["FirstQueue", "Arn"] } }] }
                    }
                  }
                }
                """;

        validateTemplate(template)
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", containsString("Circular dependency between resources"))
            .body("ErrorResponse.Error.Message", containsString("FirstQueue"))
            .body("ErrorResponse.Error.Message", containsString("SecondQueue"))
            .body("ErrorResponse.Error.Message", not(containsString("Downstream")));
    }

    /**
     * ValidateTemplate is given no parameter values, so a cycle that a resource's Condition or an
     * Fn::If may open passes it; CreateStack refuses it once the values given close it.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "\"Condition\": \"IsEnabled\", \"DependsOn\": \"SecondQueue\"",
        "\"Properties\": { \"Tags\": [{ \"Key\": \"peer\", \"Value\":"
                + " { \"Fn::If\": [\"IsEnabled\", { \"Ref\": \"SecondQueue\" }, \"none\"] } }] }"
    })
    void validateTemplate_leavesACycleAConditionMayOpenToTheStackOperations(String firstQueue) {
        String stackName = "cfn-cycle-conditional-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {
                  "Parameters": { "Enabled": { "Type": "String" } },
                  "Conditions": { "IsEnabled": { "Fn::Equals": [{ "Ref": "Enabled" }, "true"] } },
                  "Resources": {
                    "FirstQueue": { "Type": "AWS::SQS::Queue", %s },
                    "SecondQueue": { "Type": "AWS::SQS::Queue", "DependsOn": "FirstQueue" }
                  }
                }
                """.formatted(firstQueue);

        validateTemplate(template).statusCode(200);

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateStack")
                .formParam("StackName", stackName)
                .formParam("TemplateBody", template)
                .formParam("Parameters.member.1.ParameterKey", "Enabled")
                .formParam("Parameters.member.1.ParameterValue", "true")
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", containsString("Circular dependency between resources"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteStack")
                .formParam("StackName", stackName)
                .post("/");
        }
    }

    private static ValidatableResponse validateTemplate(String template) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ValidateTemplate")
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then();
    }
}
