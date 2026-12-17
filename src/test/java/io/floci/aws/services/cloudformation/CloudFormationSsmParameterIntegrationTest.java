package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class CloudFormationSsmParameterIntegrationTest {

    private static final String SSM_CONTENT_TYPE = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createStack_resolvesSsmTypedParameterValue() {
        putParameter("/cfn/test/queue-suffix", "orders-primary", "String");

        String template = """
            {
              "Parameters": {
                "QueueSuffix": {
                  "Type": "AWS::SSM::Parameter::Value<String>",
                  "Default": "/cfn/test/queue-suffix"
                }
              },
              "Resources": {
                "Q": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {
                    "QueueName": { "Fn::Sub": "cfn-ssm-${QueueSuffix}" }
                  }
                }
              },
              "Outputs": {
                "ResolvedSuffix": { "Value": { "Ref": "QueueSuffix" } }
              }
            }
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", "ssm-param-stack")
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        CfnStackWaits.awaitStatus("ssm-param-stack", "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", "ssm-param-stack")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString("<OutputValue>orders-primary</OutputValue>"))
            .body(not(containsString("<OutputValue>/cfn/test/queue-suffix</OutputValue>")));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", "cfn-ssm-orders-primary")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("cfn-ssm-orders-primary"));
    }

    @Test
    void createStack_missingSsmParameterFailsWithValidationError() {
        String template = """
            {
              "Parameters": {
                "MissingParam": {
                  "Type": "AWS::SSM::Parameter::Value<String>",
                  "Default": "/cfn/test/does-not-exist"
                }
              },
              "Resources": {
                "Q": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {
                    "QueueName": { "Fn::Sub": "cfn-ssm-missing-${MissingParam}" }
                  }
                }
              }
            }
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", "ssm-missing-param-stack")
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus("ssm-missing-param-stack", "CREATE_FAILED");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", "ssm-missing-param-stack")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_FAILED</StackStatus>"))
            .body(containsString(
                    "Unable to fetch parameters [/cfn/test/does-not-exist] from parameter store for this account"));
    }

    @Test
    void createStack_resolvesSsmListTypedParametersToTheStoredList() {
        String suffix = Long.toString(System.nanoTime());
        String stackName = "ssm-list-param-" + suffix;
        String name = "/cfn/test/origins-" + suffix;
        // Measured, us-east-2, 2026-12-17: a StringList "a.example, b.example" read through either
        // list form is ["a.example", "b.example"].
        putParameter(name, "a.example, b.example", "StringList");
        String template = """
            {
              "Parameters": {
                "Origins": { "Type": "AWS::SSM::Parameter::Value<List<String>>", "Default": "%1$s" },
                "OriginsCsv": { "Type": "AWS::SSM::Parameter::Value<CommaDelimitedList>", "Default": "%1$s" }
              },
              "Resources": {
                "H": { "Type": "AWS::CloudFormation::WaitConditionHandle" }
              },
              "Outputs": {
                "Joined": { "Value": { "Fn::Join": ["|", { "Ref": "Origins" }] } },
                "Second": { "Value": { "Fn::Select": [1, { "Ref": "Origins" }] } },
                "JoinedCsv": { "Value": { "Fn::Join": ["|", { "Ref": "OriginsCsv" }] } }
              }
            }
            """.formatted(name);

        cfn("CreateStack", stackName).formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        assertThat(CfnStackWaits.awaitTerminal(stackName).status(), equalTo("CREATE_COMPLETE"));

        XmlPath outputs = cfn("DescribeStacks", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath();
        assertThat(output(outputs, "Joined"), equalTo("a.example|b.example"));
        assertThat(output(outputs, "Second"), equalTo("b.example"));
        assertThat(output(outputs, "JoinedCsv"), equalTo("a.example|b.example"));

        deleteStack(stackName);
        given()
            .header("X-Amz-Target", "AmazonSSM.DeleteParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{\"Name\": \"" + name + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createStack_missingSsmListParameterFailsWithValidationError() {
        String suffix = Long.toString(System.nanoTime());
        String stackName = "ssm-missing-list-param-" + suffix;
        String name = "/cfn/test/missing-list-" + suffix;
        String template = """
            {
              "Parameters": {
                "Missing": { "Type": "AWS::SSM::Parameter::Value<CommaDelimitedList>", "Default": "%s" }
              },
              "Resources": {
                "H": { "Type": "AWS::CloudFormation::WaitConditionHandle" }
              }
            }
            """.formatted(name);

        cfn("CreateStack", stackName).formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        assertThat(CfnStackWaits.awaitTerminal(stackName).status(), equalTo("CREATE_FAILED"));
        cfn("DescribeStacks", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(
                    "Unable to fetch parameters [" + name + "] from parameter store for this account"));

        deleteStack(stackName);
    }

    @Test
    void createStack_secretsManagerReferenceIsNotAPlaintextParameter() {
        given()
            .header("X-Amz-Target", "secretsmanager.CreateSecret")
            .contentType(SSM_CONTENT_TYPE)
            .body("{\"Name\": \"cfn-ssm-ref-secret\", \"SecretString\": \"s3cr3t\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
        String template = """
            {
              "Parameters": {
                "Secret": {
                  "Type": "AWS::SSM::Parameter::Value<String>",
                  "Default": "/aws/reference/secretsmanager/cfn-ssm-ref-secret"
                }
              },
              "Resources": {
                "Q": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {
                    "QueueName": { "Fn::Sub": "cfn-ssm-ref-${Secret}" }
                  }
                }
              }
            }
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", "ssm-secret-ref-param-stack")
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus("ssm-secret-ref-param-stack", "CREATE_FAILED");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", "ssm-secret-ref-param-stack")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_FAILED</StackStatus>"))
            .body(containsString("Unable to fetch parameters [/aws/reference/secretsmanager/cfn-ssm-ref-secret]"));
    }

    @Test
    void createStack_parameterArnAttributeMatchesTheGetParameterArn() {
        String suffix = Long.toString(System.nanoTime());
        String stackName = "ssm-param-arn-" + suffix;
        String plain = "cfn-arn-plain-" + suffix;
        String nested = "/cfn-arn/nested-" + suffix;
        String template = """
            {
              "Resources": {
                "Plain": {
                  "Type": "AWS::SSM::Parameter",
                  "Properties": { "Name": "%s", "Type": "String", "Value": "v" }
                },
                "Nested": {
                  "Type": "AWS::SSM::Parameter",
                  "Properties": { "Name": "%s", "Type": "String", "Value": "v" }
                }
              },
              "Outputs": {
                "PlainArn": { "Value": { "Fn::GetAtt": ["Plain", "Arn"] } },
                "NestedArn": { "Value": { "Fn::GetAtt": ["Nested", "Arn"] } }
              }
            }
            """.formatted(plain, nested);

        cfn("CreateStack", stackName).formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        assertThat(CfnStackWaits.awaitTerminal(stackName).status(), equalTo("CREATE_COMPLETE"));

        XmlPath outputs = cfn("DescribeStacks", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath();
        assertArnMatchesGetParameter(output(outputs, "PlainArn"), plain);
        assertArnMatchesGetParameter(output(outputs, "NestedArn"), nested);

        deleteStack(stackName);
    }

    private static void deleteStack(String stackName) {
        cfn("DeleteStack", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    private static void putParameter(String name, String value, String type) {
        given()
            .header("X-Amz-Target", "AmazonSSM.PutParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{\"Name\": \"" + name + "\", \"Value\": \"" + value + "\", \"Type\": \"" + type
                    + "\", \"Overwrite\": true}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static String output(XmlPath describe, String key) {
        return describe.getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member"
                + ".Outputs.member.find { it.OutputKey == '" + key + "' }.OutputValue");
    }

    private static void assertArnMatchesGetParameter(String arn, String name) {
        assertThat(arn, allOf(containsString(":parameter/"), not(containsString("//"))));
        given()
            .header("X-Amz-Target", "AmazonSSM.GetParameter")
            .contentType(SSM_CONTENT_TYPE)
            .body("{ \"Name\": \"" + name + "\" }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Parameter.ARN", equalTo(arn));
    }
}
