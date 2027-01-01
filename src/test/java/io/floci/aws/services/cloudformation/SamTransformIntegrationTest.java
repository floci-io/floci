package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.CfnRequests.physicalIdUnauthenticated;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SamTransformIntegrationTest {

    private static final String HANDLER_SOURCE = "exports.handler=async(e)=>({statusCode:200})";

    private final List<String> stacksToDelete = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteStacks() {
        for (String stackName : stacksToDelete) {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteStack")
                .formParam("StackName", stackName)
            .when()
                .post("/");
        }
        stacksToDelete.clear();
    }

    @Test
    void samFunction_withInlineCode_createsLambdaAndRole() {
        String stackName = "sam-hello-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              HelloFunction:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-hello-func
                  Handler: index.handler
                  Runtime: nodejs22.x
                  InlineCode: |
                    exports.handler = async () => ({ statusCode: 200, body: 'ok' });
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String roleArn = given()
        .when()
            .get("/2015-03-31/functions/sam-hello-func")
        .then()
            .statusCode(200)
            .body("Configuration.FunctionName", equalTo("sam-hello-func"))
            .body("Configuration.Handler", equalTo("index.handler"))
            .body("Configuration.Runtime", equalTo("nodejs22.x"))
            .extract().path("Configuration.Role");

        String trustPolicy = given()
            .header("Authorization", EnforcementFixtures.auth("test", "iam"))
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetRole")
            .formParam("Version", "2010-05-08")
            .formParam("RoleName", roleArn.substring(roleArn.lastIndexOf('/') + 1))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("GetRoleResponse.GetRoleResult.Role.AssumeRolePolicyDocument");
        assertEquals(SamPolicies.functionTrustPolicy(),
                JacksonConfig.jsonMapper().readTree(URLDecoder.decode(trustPolicy, StandardCharsets.UTF_8)));

        String resourcesXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(resourcesXml, containsString("<ResourceType>AWS::Lambda::Function</ResourceType>"));
        assertThat(resourcesXml, containsString("<ResourceType>AWS::IAM::Role</ResourceType>"));
        assertThat(resourcesXml, not(containsString("AWS::Serverless::Function")));
    }

    @Test
    void samAutoPublishAliasReferenceCreatesLambdaPermission() throws Exception {
        String stackName = "sam-ref-alias-" + Long.toString(System.nanoTime(), 36);
        String functionName = stackName + "-fn";
        stacksToDelete.add(stackName);

        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Fn:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: %s
                  Runtime: nodejs22.x
                  Handler: index.handler
                  InlineCode: "exports.handler = async () => ({ ok: true });"
                  AutoPublishAlias: live
              FnPermission:
                Type: AWS::Lambda::Permission
                Properties:
                  Action: lambda:InvokeFunction
                  FunctionName: !Ref Fn.Alias
                  Principal: events.amazonaws.com
            Outputs:
              AliasArn:
                Value: !Ref Fn.Alias
            """.formatted(functionName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "CREATE_COMPLETE");
        String stackXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
        assertThat(stackXml, containsString(":function:" + functionName + ":live"));

        String functionArn = given().when().get("/2015-03-31/functions/" + functionName)
                .then().statusCode(200).extract().path("Configuration.FunctionArn");
        String policyJson = given()
        .when()
            .get("/2015-03-31/functions/" + functionName + "/policy?Qualifier=live")
        .then()
            .statusCode(200)
            .extract().path("Policy");
        JsonNode statements = JacksonConfig.jsonMapper().readTree(policyJson).path("Statement");
        assertEquals(1, statements.size());
        JsonNode statement = statements.get(0);
        assertEquals("lambda:InvokeFunction", statement.path("Action").asString());
        assertEquals("events.amazonaws.com", statement.path("Principal").path("Service").asString());
        assertEquals(functionArn + ":live", statement.path("Resource").asString());
    }

    /** The function's policy lets API Gateway in for the event's route of the API the stack creates, and no other. */
    @Test
    void samApiEventGrantsTheFunctionToItsRouteAlone() {
        String stackName = "sam-api-grant-" + Long.toString(System.nanoTime(), 36);
        String functionName = stackName + "-fn";
        stacksToDelete.add(stackName);

        createStack(stackName, """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      FunctionName: %s
                      Runtime: nodejs22.x
                      Handler: index.handler
                      InlineCode: "exports.handler = async () => ({ statusCode: 200 });"
                      Events:
                        Item:
                          Type: Api
                          Properties:
                            Path: /items/{id}
                            Method: get
                """.formatted(functionName));
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String apiId = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResource")
            .formParam("StackName", stackName)
            .formParam("LogicalResourceId", "ServerlessRestApi")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("**.find { it.name() == 'PhysicalResourceId' }.text()");
        JsonNode statements = functionPolicyStatements(functionName);
        assertEquals(1, statements.size());
        assertEquals("apigateway.amazonaws.com", statements.at("/0/Principal/Service").asString());
        assertEquals("arn:aws:execute-api:us-east-1:000000000000:" + apiId + "/*/GET/items/*",
                statements.at("/0/Condition/ArnLike/AWS:SourceArn").asString());
    }

    @Test
    void samSqsEventOfAFunctionWithAnAliasMapsTheQueueToTheAlias() {
        String stackName = "sam-sqs-alias-" + Long.toString(System.nanoTime(), 36);
        String functionName = stackName + "-fn";
        stacksToDelete.add(stackName);

        createStack(stackName, """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      FunctionName: %s
                      Runtime: nodejs22.x
                      Handler: index.handler
                      AutoPublishAlias: live
                      InlineCode: "exports.handler = async () => ({ statusCode: 200 });"
                      Events:
                        Work:
                          Type: SQS
                          Properties:
                            Queue: !GetAtt Queue.Arn
                """.formatted(functionName));
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given()
        .when()
            .get("/2015-03-31/event-source-mappings?FunctionName=" + functionName + ":live")
        .then()
            .statusCode(200)
            .body("EventSourceMappings.FunctionArn",
                    hasItem("arn:aws:lambda:us-east-1:000000000000:function:" + functionName + ":live"));
    }

    @Test
    void samScheduleEventCreatesTheRuleAndLetsItInvokeTheFunction() {
        String stackName = "sam-schedule-" + Long.toString(System.nanoTime(), 36);
        String functionName = stackName + "-fn";
        String ruleName = stackName + "-rule";
        stacksToDelete.add(stackName);

        createStack(stackName, """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      FunctionName: %s
                      Runtime: nodejs22.x
                      Handler: index.handler
                      InlineCode: "exports.handler = async () => ({ statusCode: 200 });"
                      Events:
                        Daily:
                          Type: Schedule
                          Properties:
                            Name: %s
                            Schedule: rate(1 day)
                """.formatted(functionName, ruleName));
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String ruleArn = given()
            .header("X-Amz-Target", "AWSEvents.DescribeRule")
            .contentType("application/x-amz-json-1.1")
            .body("{\"Name\":\"" + ruleName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ScheduleExpression", equalTo("rate(1 day)"))
            .body("State", equalTo("ENABLED"))
            .extract().path("Arn");
        given()
            .header("X-Amz-Target", "AWSEvents.ListTargetsByRule")
            .contentType("application/x-amz-json-1.1")
            .body("{\"Rule\":\"" + ruleName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Targets.Arn", hasItem("arn:aws:lambda:us-east-1:000000000000:function:" + functionName));
        JsonNode statements = functionPolicyStatements(functionName);
        assertEquals(1, statements.size());
        assertEquals("events.amazonaws.com", statements.at("/0/Principal/Service").asString());
        assertEquals(ruleArn, statements.at("/0/Condition/ArnLike/AWS:SourceArn").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void samS3EventNotifiesTheFunctionOfTheBucketsObjects(boolean conditional) {
        String stackName = "sam-s3-event-" + Long.toString(System.nanoTime(), 36);
        String functionName = stackName + "-fn";
        stacksToDelete.add(stackName);

        createStack(stackName, """
                Transform: AWS::Serverless-2016-10-31
                Conditions:
                  Always: !Equals [a, a]
                Resources:
                  Uploads:
                    Type: AWS::S3::Bucket
                    Properties:
                      BucketName: %s
                  Fn:
                    Type: AWS::Serverless::Function%s
                    Properties:
                      FunctionName: %s
                      Runtime: nodejs22.x
                      Handler: index.handler
                      InlineCode: "exports.handler = async () => ({ statusCode: 200 });"
                      Events:
                        Upload:
                          Type: S3
                          Properties:
                            Bucket: !Ref Uploads
                            Events: s3:ObjectCreated:*
                """.formatted(stackName, conditional ? "\n    Condition: Always" : "", functionName));
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given()
        .when()
            .get("/" + stackName + "?notification")
        .then()
            .statusCode(200)
            .body("NotificationConfiguration.CloudFunctionConfiguration.CloudFunction",
                    equalTo("arn:aws:lambda:us-east-1:000000000000:function:" + functionName))
            .body("NotificationConfiguration.CloudFunctionConfiguration.Event", equalTo("s3:ObjectCreated:*"));
        JsonNode statements = functionPolicyStatements(functionName);
        assertEquals(1, statements.size());
        assertEquals("s3.amazonaws.com", statements.at("/0/Principal/Service").asString());
    }

    @Test
    void samAlexaIotAndCognitoEventsCreateTheirSourcesAndLetThemInvokeTheFunction() {
        String stackName = "sam-push-" + Long.toString(System.nanoTime(), 36);
        String functionName = stackName + "-fn";
        String functionArn = "arn:aws:lambda:us-east-1:000000000000:function:" + functionName;
        stacksToDelete.add(stackName);

        createStack(stackName, """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Members:
                    Type: AWS::Cognito::UserPool
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      FunctionName: %s
                      Runtime: nodejs22.x
                      Handler: index.handler
                      InlineCode: "exports.handler = async (event) => event;"
                      Events:
                        Ask:
                          Type: AlexaSkill
                          Properties:
                            SkillId: amzn1.ask.skill.12345678-1234-1234-1234-123456789012
                        SignUp:
                          Type: Cognito
                          Properties:
                            UserPool: !Ref Members
                            Trigger: [PreSignUp, PostConfirmation]
                        Telemetry:
                          Type: IoTRule
                          Properties:
                            Sql: SELECT * FROM 'devices/+/telemetry'
                            AwsIotSqlVersion: '2016-03-23'
                """.formatted(functionName));
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String poolArn = given()
            .header("X-Amz-Target", "AWSCognitoIdentityProviderService.DescribeUserPool")
            .contentType("application/x-amz-json-1.1")
            .body("{\"UserPoolId\":\"" + physicalIdUnauthenticated(stackName, "Members") + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("UserPool.LambdaConfig.PreSignUp", equalTo(functionArn))
            .body("UserPool.LambdaConfig.PostConfirmation", equalTo(functionArn))
            .extract().path("UserPool.Arn");
        String ruleArn = given()
        .when()
            .get("/rules/" + physicalIdUnauthenticated(stackName, "FnTelemetry"))
        .then()
            .statusCode(200)
            .body("rule.sql", equalTo("SELECT * FROM 'devices/+/telemetry'"))
            .body("rule.awsIotSqlVersion", equalTo("2016-03-23"))
            .body("rule.ruleDisabled", equalTo(false))
            .body("rule.actions[0].lambda.functionArn", equalTo(functionArn))
            .extract().path("ruleArn");

        Map<String, JsonNode> conditions = new HashMap<>();
        functionPolicyStatements(functionName).forEach(statement -> conditions.put(
                statement.at("/Principal/Service").asString(), statement.path("Condition")));
        assertEquals(Set.of("alexa-appkit.amazon.com", "cognito-idp.amazonaws.com", "iot.amazonaws.com"),
                conditions.keySet());
        assertEquals("amzn1.ask.skill.12345678-1234-1234-1234-123456789012",
                conditions.get("alexa-appkit.amazon.com").at("/StringEquals/lambda:EventSourceToken").asString());
        assertEquals(poolArn,
                conditions.get("cognito-idp.amazonaws.com").at("/ArnLike/AWS:SourceArn").asString());
        assertEquals(ruleArn, conditions.get("iot.amazonaws.com").at("/ArnLike/AWS:SourceArn").asString());
        assertEquals("000000000000",
                conditions.get("iot.amazonaws.com").at("/StringEquals/AWS:SourceAccount").asString());
    }

    @Test
    void samScheduleV2EventCreatesTheScheduleAndTheRoleItInvokesTheFunctionAs() {
        String stackName = "sam-schedule-v2-" + Long.toString(System.nanoTime(), 36);
        String functionName = stackName + "-fn";
        String scheduleName = stackName + "-schedule";
        stacksToDelete.add(stackName);

        createStack(stackName, """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      FunctionName: %s
                      Runtime: nodejs22.x
                      Handler: index.handler
                      InlineCode: "exports.handler = async () => ({ statusCode: 200 });"
                      Events:
                        Nightly:
                          Type: ScheduleV2
                          Properties:
                            Name: %s
                            ScheduleExpression: rate(1 day)
                """.formatted(functionName, scheduleName));
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String roleArn = given()
        .when()
            .get("/schedules/" + scheduleName)
        .then()
            .statusCode(200)
            .body("ScheduleExpression", equalTo("rate(1 day)"))
            .body("FlexibleTimeWindow.Mode", equalTo("OFF"))
            .body("Target.Arn", equalTo("arn:aws:lambda:us-east-1:000000000000:function:" + functionName))
            .extract().path("Target.RoleArn");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetRolePolicy")
            .formParam("RoleName", roleArn.substring(roleArn.lastIndexOf('/') + 1))
            .formParam("PolicyName", "FnNightlyLambdaPolicy")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("lambda:InvokeFunction"));
    }

    @Test
    @Tag("docker")
    void samFunction_withAutoPublishAlias_createsVersionAndAlias() throws Exception {
        String stackName = "sam-alias-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              AliasFunction:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-alias-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  AutoPublishAlias: production
                  InlineCode: |
                    exports.handler = async () => ({ ok: true });
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        // The point of the fix: an alias-qualified reference resolves. Before it, this 404'd with
        // "Alias not found: production" even though the template declared the alias.
        given()
        .when()
            .get("/2015-03-31/functions/sam-alias-func/aliases/production")
        .then()
            .statusCode(200)
            .body("Name", equalTo("production"))
            .body("FunctionVersion", equalTo("1"))
            .body("AliasArn", containsString(":function:sam-alias-func:production"));

        // Exercise the published code through the generated alias, not only its metadata.
        given()
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/2015-03-31/functions/sam-alias-func:production/invocations")
        .then()
            .statusCode(200)
            .header("X-Amz-Function-Error", nullValue())
            .header("X-Amz-Executed-Version", equalTo("1"))
            .body("ok", equalTo(true));

        String changedCode = LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => ({ ok: false });");
        given()
            .contentType("application/json")
            .body("{\"ZipFile\":\"" + changedCode + "\"}")
        .when()
            .put("/2015-03-31/functions/sam-alias-func/code")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/2015-03-31/functions/sam-alias-func/invocations")
        .then()
            .statusCode(200)
            .header("X-Amz-Function-Error", nullValue())
            .header("X-Amz-Executed-Version", equalTo("$LATEST"))
            .body("ok", equalTo(false));

        // Updating $LATEST must neither repoint the SAM alias nor replace its published code.
        given()
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/2015-03-31/functions/sam-alias-func:production/invocations")
        .then()
            .statusCode(200)
            .header("X-Amz-Function-Error", nullValue())
            .header("X-Amz-Executed-Version", equalTo("1"))
            .body("ok", equalTo(true));

        given()
        .when()
            .get("/2015-03-31/functions/sam-alias-func/aliases")
        .then()
            .statusCode(200)
            .body("Aliases.size()", equalTo(1))
            .body("Aliases[0].Name", equalTo("production"));

        String resourcesXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(resourcesXml, containsString("<ResourceType>AWS::Lambda::Version</ResourceType>"));
        assertThat(resourcesXml, containsString("<ResourceType>AWS::Lambda::Alias</ResourceType>"));
        assertThat(resourcesXml, containsString("<LogicalResourceId>AliasFunctionAliasProduction</LogicalResourceId>"));
    }

    @Test
    @Tag("docker")
    void samAutoPublishAliasFollowsATemplateCodeChangeToANewVersion() {
        String stackName = "sam-alias-update-stack";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-alias-update-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  AutoPublishAlias: production
                  InlineCode: "exports.handler = async () => ({ release: '%s' });"
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("first")).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("second")).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");

        // The changed code names a new version resource, which publishes version 2, and the alias follows it.
        given().when().get("/2015-03-31/functions/sam-alias-update-func/aliases/production")
            .then().statusCode(200).body("FunctionVersion", equalTo("2"));
        given().contentType("application/json").body("{}")
        .when().post("/2015-03-31/functions/sam-alias-update-func:production/invocations")
        .then()
            .statusCode(200)
            .header("X-Amz-Function-Error", nullValue())
            .header("X-Amz-Executed-Version", equalTo("2"))
            .body("release", equalTo("second"));
    }

    @Test
    void samAutoPublishCodeSha256DecidesWhenANewVersionPublishes() {
        String stackName = "sam-code-sha-stack";
        String function = "sam-code-sha-func";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-code-sha-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  Description: Release
                  AutoPublishAlias: live
                  AutoPublishCodeSha256: "%s"
                  InlineCode: "exports.handler = async () => ({ release: '%s' });"
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("aaaaaaaaaa", "first"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        // As in SAM, the given hash names the version, so new code under the same value is not published.
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("aaaaaaaaaa", "second"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");
        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("1"));

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("bbbbbbbbbb", "second"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");
        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("2"));
        given().when().get("/2015-03-31/functions/" + function + "/versions")
            .then().statusCode(200).body("Versions.Version", equalTo(List.of("$LATEST", "1", "2")));

        // A new hash alone publishes too: SAM appends it to the function's Description, so the
        // function changes even though its code does not.
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("cccccccccc", "second"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");
        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("3"));
        given().queryParam("Qualifier", "live")
        .when().get("/2015-03-31/functions/" + function + "/configuration")
            .then().statusCode(200).body("Version", equalTo("3")).body("Description", equalTo("Release cccccccccc"));
    }

    /** Under AutoPublishAliasAllProperties a property outside the default hash, here Timeout, publishes. */
    @Test
    void samAutoPublishAliasAllPropertiesPublishesATimeoutChange() {
        String stackName = "sam-all-properties-stack";
        String function = "sam-all-properties-func";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-all-properties-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  Timeout: %d
                  AutoPublishAlias: live
                  AutoPublishAliasAllProperties: true
                  InlineCode: "exports.handler = async () => ({});"
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted(3)).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted(9)).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");

        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("2"));
        given().queryParam("Qualifier", "live")
        .when().get("/2015-03-31/functions/" + function + "/configuration")
            .then().statusCode(200).body("Version", equalTo("2")).body("Timeout", equalTo(9));
    }

    /** With VersionDeletionPolicy: Delete, the version a code change replaces is reported deleted. */
    @Test
    void samVersionDeletionPolicyDeleteAppliesToTheReplacedVersion() {
        String stackName = "sam-version-delete-stack";
        String function = "sam-version-delete-func";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-version-delete-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  AutoPublishAlias: live
                  VersionDeletionPolicy: Delete
                  InlineCode: "exports.handler = async () => ({ release: '%s' });"
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("first")).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("second")).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");

        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("2"));
        String events = given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackEvents").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).extract().asString();
        // FunctionVersion6a52d0f87f is the id SAM gives the first InlineCode.
        List<String> oldVersionStatuses = XmlParser.extractGroups(events, "member").stream()
            .filter(event -> "FunctionVersion6a52d0f87f".equals(event.get("LogicalResourceId")))
            .map(event -> event.get("ResourceStatus"))
            .toList();
        assertThat(oldVersionStatuses, hasItem("DELETE_COMPLETE"));
        assertThat(oldVersionStatuses, not(hasItem("DELETE_SKIPPED")));
        // VersionDeletionPolicy: Delete removes the replaced version from the native inventory.
        given().when().get("/2015-03-31/functions/" + function + "/versions")
            .then().statusCode(200).body("Versions.Version", equalTo(List.of("$LATEST", "2")));
    }

    /**
     * A code change names a new version resource: the change set adds it, modifies the alias and
     * removes the old version, which, retained as SAM retains it, stays published.
     */
    @Test
    void samAutoPublishAliasCodeChangeSetSwapsTheVersionResource() {
        String stackName = "sam-alias-changeset-stack";
        String function = "sam-alias-changeset-func";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-alias-changeset-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  AutoPublishAlias: live
                  InlineCode: "exports.handler = async () => ({ release: '%s' });"
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("first")).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", "second").formParam("ChangeSetType", "UPDATE")
            .formParam("TemplateBody", template.formatted("second")).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        String changeSet = given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", "second")
        .when().post("/").then().statusCode(200).extract().asString();
        // The ids SAM gives the two InlineCode values.
        List<String> changes = XmlParser.extractGroups(changeSet, "ResourceChange").stream()
            .map(change -> change.get("Action") + " " + change.get("LogicalResourceId"))
            .toList();
        assertThat(changes, hasItems("Add FunctionVersion7ce4e6a12f", "Remove FunctionVersion6a52d0f87f",
            "Modify FunctionAliasLive", "Modify Function"));

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ExecuteChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", "second")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");

        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("2"));
        given().when().get("/2015-03-31/functions/" + function + "/versions")
            .then().statusCode(200).body("Versions.Version", equalTo(List.of("$LATEST", "1", "2")));
        String events = given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackEvents").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).extract().asString();
        List<String> oldVersionStatuses = XmlParser.extractGroups(events, "member").stream()
            .filter(event -> "FunctionVersion6a52d0f87f".equals(event.get("LogicalResourceId")))
            .map(event -> event.get("ResourceStatus"))
            .toList();
        assertThat(oldVersionStatuses, hasItem("DELETE_SKIPPED"));
        assertThat(oldVersionStatuses, not(hasItem("DELETE_COMPLETE")));
    }

    @Test
    void samAutoPublishAliasKeepsPublishedConfigurationAndQualifiesForProvisionedConcurrency() {
        String stackName = "sam-published-config-stack";
        String function = "sam-published-config-func";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-published-config-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  MemorySize: 128
                  AutoPublishAlias: production
                  Environment:
                    Variables:
                      MARKER: original
                  InlineCode: exports.handler = async () => ({ ok:true });
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template).formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given().when().get("/2015-03-31/functions/" + function + "/aliases/production")
            .then().statusCode(200).body("FunctionVersion", equalTo("1"));
        given().contentType("application/json")
            .body("{\"MemorySize\":256,\"Environment\":{\"Variables\":{\"MARKER\":\"changed\"}}}")
        .when().put("/2015-03-31/functions/" + function + "/configuration")
            .then().statusCode(200);
        given().when().get("/2015-03-31/functions/" + function + "/configuration")
            .then().statusCode(200).body("MemorySize", equalTo(256))
            .body("Environment.Variables.MARKER", equalTo("changed"));
        given().queryParam("Qualifier", "production")
        .when().get("/2015-03-31/functions/" + function + "/configuration")
            .then().statusCode(200).body("Version", equalTo("1"))
            .body("MemorySize", equalTo(128)).body("Environment.Variables.MARKER", equalTo("original"));

        // No allocation exists, but the generated alias is an eligible immutable target.
        given().queryParam("Qualifier", "production")
        .when().get("/2019-09-30/functions/" + function + "/provisioned-concurrency")
            .then().statusCode(404)
            .body("__type", equalTo("ProvisionedConcurrencyConfigNotFoundException"));
    }

    /**
     * VersionDescription describes the version the alias publishes, resolved as CloudFormation
     * resolves it, and not the function; each version keeps the description it was published with.
     */
    @Test
    void samVersionDescriptionDescribesEachPublishedVersion() {
        String stackName = "sam-version-description-stack";
        String function = "sam-version-description-func";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Parameters:
              Release:
                Type: String
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-version-description-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  AutoPublishAlias: live
                  VersionDescription:
                    Fn::Sub: release ${Release}
                  InlineCode: "exports.handler = async () => ({ release: '%s' });"
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("first"))
            .formParam("Parameters.member.1.ParameterKey", "Release")
            .formParam("Parameters.member.1.ParameterValue", "1")
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");
        given().queryParam("Qualifier", "live")
        .when().get("/2015-03-31/functions/" + function + "/configuration")
            .then().statusCode(200).body("Version", equalTo("1")).body("Description", equalTo("release 1"));

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("second"))
            .formParam("Parameters.member.1.ParameterKey", "Release")
            .formParam("Parameters.member.1.ParameterValue", "2")
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");

        given().queryParam("Qualifier", "live")
        .when().get("/2015-03-31/functions/" + function + "/configuration")
            .then().statusCode(200).body("Version", equalTo("2")).body("Description", equalTo("release 2"));
        given().when().get("/2015-03-31/functions/" + function + "/versions")
            .then().statusCode(200)
            .body("Versions.Version", equalTo(List.of("$LATEST", "1", "2")))
            .body("Versions.find { it.Version == '1' }.Description", equalTo("release 1"))
            .body("Versions.find { it.Version == '$LATEST' }.Description", emptyOrNullString());
    }

    /**
     * Under AutoPublishAliasAllProperties a Tags change names a new id but publishes nothing, since
     * the function has not changed. A new VersionDescription alone keeps the id: the change set
     * reports the version replaced, but floci keeps it with its first description, where AWS fails
     * the update. The next new id, from another Tags change, publishes with the new description,
     * which no longer matches the last version's.
     */
    @Test
    void samVersionDescriptionAloneKeepsThePublishedVersion() {
        String stackName = "sam-version-description-only-stack";
        String function = "sam-version-description-only-func";
        stacksToDelete.add(stackName);
        String template = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Function:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-version-description-only-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  AutoPublishAlias: live
                  AutoPublishAliasAllProperties: true
                  VersionDescription: %s
                  Tags:
                    build: %s
                  InlineCode: "exports.handler = async () => ({});"
            """;
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("release 1", "a"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("release 1", "b"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");
        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("1"));

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", "described").formParam("ChangeSetType", "UPDATE")
            .formParam("TemplateBody", template.formatted("release 2", "b"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        String changeSet = given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", "described")
        .when().post("/").then().statusCode(200).extract().asString();
        List<String> versionChanges = XmlParser.extractGroups(changeSet, "ResourceChange").stream()
            .filter(change -> change.get("LogicalResourceId").startsWith("FunctionVersion"))
            .map(change -> change.get("Action") + " " + change.get("Replacement"))
            .toList();
        assertThat(versionChanges, equalTo(List.of("Modify True")));
        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ExecuteChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", "described")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");
        given().when().get("/2015-03-31/functions/" + function + "/versions")
            .then().statusCode(200)
            .body("Versions.Version", equalTo(List.of("$LATEST", "1")))
            .body("Versions.find { it.Version == '1' }.Description", equalTo("release 1"));

        given().contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", template.formatted("release 2", "c"))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when().post("/").then().statusCode(200);
        waitForStackStatus(stackName, "UPDATE_COMPLETE");
        given().when().get("/2015-03-31/functions/" + function + "/aliases/live")
            .then().statusCode(200).body("FunctionVersion", equalTo("2"));
        given().when().get("/2015-03-31/functions/" + function + "/versions")
            .then().statusCode(200)
            .body("Versions.find { it.Version == '1' }.Description", equalTo("release 1"))
            .body("Versions.find { it.Version == '2' }.Description", equalTo("release 2"));
    }

    @Test
    void samFunction_withoutAutoPublishAlias_createsNoAlias() {
        String stackName = "sam-no-alias-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              PlainFunction:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-no-alias-func
                  Handler: index.handler
                  Runtime: nodejs22.x
                  InlineCode: |
                    exports.handler = async () => ({ statusCode: 200, body: 'ok' });
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given()
        .when()
            .get("/2015-03-31/functions/sam-no-alias-func/aliases")
        .then()
            .statusCode(200)
            .body("Aliases.size()", equalTo(0));

        String resourcesXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(resourcesXml, not(containsString("AWS::Lambda::Version")));
        assertThat(resourcesXml, not(containsString("AWS::Lambda::Alias")));
    }

    @Test
    void samFunction_withExplicitRole_skipsRoleGeneration() {
        String stackName = "sam-explicit-role-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              MyFunc:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-explicit-role-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  InlineCode: "exports.handler = async () => ({});"
                  Role: arn:aws:iam::000000000000:role/my-existing-role
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given()
        .when()
            .get("/2015-03-31/functions/sam-explicit-role-func")
        .then()
            .statusCode(200)
            .body("Configuration.FunctionName", equalTo("sam-explicit-role-func"))
            .body("Configuration.Role", equalTo("arn:aws:iam::000000000000:role/my-existing-role"));

        // Verify no IAM role was created (only Lambda, no Role resource)
        String resourcesXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(resourcesXml, containsString("<ResourceType>AWS::Lambda::Function</ResourceType>"));
        assertThat(resourcesXml, not(containsString("<ResourceType>AWS::IAM::Role</ResourceType>")));
    }

    @Test
    void samFunction_withEnvironmentAndTimeout() {
        String stackName = "sam-configured-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              ConfiguredFunc:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-configured-func
                  Handler: app.handler
                  Runtime: python3.12
                  InlineCode: "def handler(event, context): return {'statusCode': 200}"
                  Description: Configured by SAM
                  Timeout: 30
                  MemorySize: 256
                  Environment:
                    Variables:
                      TABLE_NAME: my-table
                      STAGE: local
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given()
        .when()
            .get("/2015-03-31/functions/sam-configured-func")
        .then()
            .statusCode(200)
            .body("Configuration.FunctionName", equalTo("sam-configured-func"))
            .body("Configuration.Handler", equalTo("app.handler"))
            .body("Configuration.Runtime", equalTo("python3.12"))
            .body("Configuration.Description", equalTo("Configured by SAM"))
            .body("Configuration.Timeout", equalTo(30))
            .body("Configuration.MemorySize", equalTo(256))
            .body("Configuration.Environment.Variables.TABLE_NAME", equalTo("my-table"))
            .body("Configuration.Environment.Variables.STAGE", equalTo("local"));
    }

    @Test
    void samDurableFunctionKeepsDurableAndLoggingConfig() {
        String stackName = "sam-durable-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Globals:
              Function:
                LoggingConfig:
                  LogFormat: JSON
                  ApplicationLogLevel: DEBUG
            Resources:
              DurableFunc:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-durable-func
                  Handler: app.handler
                  Runtime: python3.13
                  InlineCode: "def handler(event, context): return event"
                  DurableConfig:
                    ExecutionTimeout: 60
                    RetentionPeriodInDays: 3
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        given()
        .when()
            .get("/2015-03-31/functions/sam-durable-func")
        .then()
            .statusCode(200)
            .body("Configuration.DurableConfig.ExecutionTimeout", equalTo(60))
            .body("Configuration.DurableConfig.RetentionPeriodInDays", equalTo(3))
            .body("Configuration.LoggingConfig.LogFormat", equalTo("JSON"))
            .body("Configuration.LoggingConfig.ApplicationLogLevel", equalTo("DEBUG"));
    }

    @Test
    void samSimpleTable_createsDynamoDbTable() {
        String stackName = "sam-table-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              MyTable:
                Type: AWS::Serverless::SimpleTable
                Properties:
                  TableName: sam-simple-table
                  PrimaryKey:
                    Name: userId
                    Type: String
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType("application/x-amz-json-1.0")
            .body("""
                {"TableName": "sam-simple-table"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.TableName", equalTo("sam-simple-table"))
            .body("Table.KeySchema[0].AttributeName", equalTo("userId"))
            .body("Table.KeySchema[0].KeyType", equalTo("HASH"));

        String resourcesXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(resourcesXml, containsString("<ResourceType>AWS::DynamoDB::Table</ResourceType>"));
        assertThat(resourcesXml, not(containsString("AWS::Serverless::SimpleTable")));
    }

    @Test
    void samApi_createsApiGatewayResources() {
        String stackName = "sam-api-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              MyApi:
                Type: AWS::Serverless::Api
                Properties:
                  Name: sam-test-api
                  StageName: dev
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        String resourcesXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        assertThat(resourcesXml, containsString("<ResourceType>AWS::ApiGateway::RestApi</ResourceType>"));
        assertThat(resourcesXml, not(containsString("AWS::Serverless::Api")));
    }

    @Test
    void samImplicitApi_globalRequestAuthorizerCreatesAndWiresApiGatewayAuthorizer() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-api-auth-" + suffix;
        String apiName = "sam-api-auth-" + suffix;
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Globals:
              Api:
                Name: %s
                Auth:
                  DefaultAuthorizer: MyAuth
                  Authorizers:
                    MyAuth:
                      FunctionPayloadType: REQUEST
                      FunctionArn: !GetAtt AuthFn.Arn
                      Identity:
                        Headers: [Authorization]
                        ReauthorizeEvery: 0
            Resources:
              ApiFn:
                Type: AWS::Serverless::Function
                Properties:
                  Handler: index.handler
                  Runtime: nodejs22.x
                  InlineCode: "exports.handler = async () => ({statusCode:200, body:'ok'});"
                  Events:
                    Get:
                      Type: Api
                      Properties:
                        Path: /secret
                        Method: get
              AuthFn:
                Type: AWS::Serverless::Function
                Properties:
                  Handler: index.handler
                  Runtime: nodejs22.x
                  InlineCode: >-
                    exports.handler = async () => ({principalId:'p',
                    policyDocument:{Version:'2012-10-17', Statement:[]}});
            """.formatted(apiName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String apiId = given()
        .when()
            .get("/restapis?limit=500")
        .then()
            .statusCode(200)
            .body("item.find { it.name == '" + apiName + "' }.name", equalTo(apiName))
            .extract()
            .path("item.find { it.name == '" + apiName + "' }.id");

        String authorizerId = given()
        .when()
            .get("/restapis/" + apiId + "/authorizers")
        .then()
            .statusCode(200)
            .body("item.size()", equalTo(1))
            .body("item[0].name", equalTo("MyAuth"))
            .body("item[0].type", equalTo("REQUEST"))
            .body("item[0].identitySource", equalTo("method.request.header.Authorization"))
            .body("item[0].authorizerResultTtlInSeconds", equalTo(0))
            .extract()
            .path("item[0].id");

        String resourceId = given()
        .when()
            .get("/restapis/" + apiId + "/resources")
        .then()
            .statusCode(200)
            .body("item.path", hasItem("/secret"))
            .extract()
            .path("item.find { it.path == '/secret' }.id");

        given()
        .when()
            .get("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET")
        .then()
            .statusCode(200)
            .body("authorizationType", equalTo("CUSTOM"))
            .body("authorizerId", equalTo(authorizerId));
    }

    @Test
    void samApi_definitionBodyCreatesApiGatewayMethods() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-api-body-" + suffix;
        String apiName = "sam-api-body-" + suffix;
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              MyApi:
                Type: AWS::Serverless::Api
                Properties:
                  Name: %s
                  StageName: prod
                  DefinitionBody:
                    openapi: 3.0.1
                    paths:
                      /hello:
                        get:
                          x-amazon-apigateway-integration:
                            type: MOCK
                      /widgets:
                        post:
                          x-amazon-apigateway-integration:
                            type: MOCK
            """.formatted(apiName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String apiId = given()
        .when()
            .get("/restapis?limit=500")
        .then()
            .statusCode(200)
            .body("item.find { it.name == '" + apiName + "' }.name", equalTo(apiName))
            .extract()
            .path("item.find { it.name == '" + apiName + "' }.id");

        String helloResourceId = given()
        .when()
            .get("/restapis/" + apiId + "/resources")
        .then()
            .statusCode(200)
            .body("item.path", hasItems("/hello", "/widgets"))
            .extract()
            .path("item.find { it.path == '/hello' }.id");

        given()
        .when()
            .get("/restapis/" + apiId + "/resources/" + helloResourceId + "/methods/GET/integration")
        .then()
            .statusCode(200)
            .body("type", equalTo("MOCK"));
    }

    @Test
    void samApi_declaredNameAndDescriptionSurviveMaterializedDefinitionBody() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-api-name-" + suffix;
        String apiName = "sam-api-name-" + suffix;
        String apiDescription = "declared-description-" + suffix;
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              MyApi:
                Type: AWS::Serverless::Api
                Properties:
                  Name: %s
                  Description: %s
                  DefinitionBody:
                    openapi: 3.0.1
                    info: {title: title-from-document, description: description-from-document, version: '1.0'}
                    paths:
                      /hello:
                        get:
                          x-amazon-apigateway-integration:
                            type: MOCK
            """.formatted(apiName, apiDescription);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        // putRestApi overwrites Name and Description from the DefinitionBody's info, so the
        // provisioner re-applies the declared Name and Description immediately after: this
        // proves what floci's provisioner does with the processed template, not what real
        // AWS's runtime prefers. The /hello method assertion below proves the reapply runs on
        // the same path that also turns the DefinitionBody into resources and methods, so a
        // provisioner that never reads DefinitionBody at all cannot pass this test.
        String apiId = given()
        .when()
            .get("/restapis?limit=500")
        .then()
            .statusCode(200)
            .body("item.name", hasItem(apiName))
            .body("item.name", not(hasItem("title-from-document")))
            .body("item.find { it.name == '" + apiName + "' }.description", equalTo(apiDescription))
            .body("item.description", not(hasItem("description-from-document")))
            .extract()
            .path("item.find { it.name == '" + apiName + "' }.id");

        String helloResourceId = given()
        .when()
            .get("/restapis/" + apiId + "/resources")
        .then()
            .statusCode(200)
            .body("item.path", hasItem("/hello"))
            .extract()
            .path("item.find { it.path == '/hello' }.id");

        given()
        .when()
            .get("/restapis/" + apiId + "/resources/" + helloResourceId + "/methods/GET/integration")
        .then()
            .statusCode(200)
            .body("type", equalTo("MOCK"));
    }

    @Test
    void samHttpApi_definitionBodyCreatesApiGatewayV2Routes() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-http-api-" + suffix;
        String apiName = "sam-http-api-" + suffix;
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              HttpApi:
                Type: AWS::Serverless::HttpApi
                Properties:
                  Name: %s
                  DefinitionBody:
                    openapi: 3.0.1
                    paths:
                      /hello:
                        get: {}
                      /widgets:
                        post: {}
            """.formatted(apiName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String apiId = given()
        .when()
            .get("/v2/apis")
        .then()
            .statusCode(200)
            .body("items.find { it.name == '" + apiName + "' }.protocolType", equalTo("HTTP"))
            .extract()
            .path("items.find { it.name == '" + apiName + "' }.apiId");

        given()
        .when()
            .get("/v2/apis/" + apiId + "/routes")
        .then()
            .statusCode(200)
            .body("items.routeKey", hasItems("GET /hello", "POST /widgets"));
    }

    @Test
    void samHttpApi_matchingDefinitionBodyAndFunctionEventCreateOneIntegratedRoute() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-http-api-overlap-" + suffix;
        String apiName = "sam-http-api-overlap-" + suffix;
        String functionName = "sam-http-overlap-fn-" + suffix;
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              HttpApi:
                Type: AWS::Serverless::HttpApi
                Properties:
                  Name: %s
                  Auth:
                    DefaultAuthorizer: JwtAuth
                    Authorizers:
                      JwtAuth:
                        IdentitySource: '$request.header.Authorization'
                        AuthorizationScopes: [read:items]
                        JwtConfiguration:
                          issuer: https://issuer.example.com
                          audience: [items-client]
                  DefinitionBody:
                    openapi: 3.0.1
                    info: {title: overlap, version: '1.0'}
                    components: {}
                    paths:
                      /items:
                        get:
                          responses: {'200': {description: ok}}
              Handler:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: %s
                  Runtime: python3.12
                  Handler: index.handler
                  InlineCode: 'def handler(e,c): return {}'
                  Events:
                    Api:
                      Type: HttpApi
                      Properties:
                        ApiId: {Ref: HttpApi}
                        Path: /items
                        Method: GET
            """.formatted(apiName, functionName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "CREATE_COMPLETE");
        String apiId = apiIdForName(apiName);

        given()
        .when()
            .get("/v2/apis/" + apiId + "/routes")
        .then()
            .statusCode(200)
            .body("items.size()", equalTo(1))
            .body("items[0].routeKey", equalTo("GET /items"))
            .body("items[0].authorizationType", equalTo("JWT"))
            .body("items[0].authorizationScopes", hasItem("read:items"))
            .body("items[0].authorizerId", notNullValue())
            .body("items[0].target", containsString("integrations/"));

        given()
        .when()
            .get("/v2/apis/" + apiId + "/integrations")
        .then()
            .statusCode(200)
            .body("items.size()", equalTo(1))
            .body("items[0].integrationUri", containsString(functionName));
    }

    @Test
    void samHttpApi_intrinsicDefinitionUriIsRejected() {
        // Real AWS (measured against us-east-1 via create-change-set) rejects an HttpApi
        // DefinitionUri that never resolves to a literal Bucket/Key the same way it rejects that
        // shape on a StateMachine: expandServerlessHttpApi shares the DefinitionUri guard with
        // expandServerlessStateMachine, so the transform fails before a single resource is
        // provisioned, rather than importing the intrinsic as an unusable BodyS3Location.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-http-api-uri-" + suffix;
        String apiName = "sam-http-api-uri-" + suffix;
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              HttpApi:
                Type: AWS::Serverless::HttpApi
                Properties:
                  Name: %s
                  DefinitionUri:
                    Fn::Sub: s3://${SpecBucket}/openapi.json
            """.formatted(apiName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_FAILED");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>")))
            // XmlBuilder.elem escapes the single quotes AWS's own wording uses around
            // 'DefinitionUri' to &apos;.
            .body(containsString("Resource with id [HttpApi] is invalid. "
                    + "&apos;DefinitionUri&apos; requires Bucket and Key properties to be "
                    + "specified."));
    }

    @Test
    void samHttpApi_definitionUriCreatesApiGatewayV2Routes() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-http-api-uri-" + suffix;
        String apiName = "sam-http-api-uri-" + suffix;
        String bucketName = "sam-http-api-spec-" + suffix;
        stacksToDelete.add(stackName);

        given()
        .when()
            .put("/" + bucketName)
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("""
                {"openapi":"3.0.1","paths":{"/from-uri":{"get":{}}}}
                """)
        .when()
            .put("/" + bucketName + "/openapi.json")
        .then()
            .statusCode(200);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              HttpApi:
                Type: AWS::Serverless::HttpApi
                Properties:
                  Name: %s
                  DefinitionUri: s3://%s/openapi.json
            """.formatted(apiName, bucketName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String apiId = apiIdForName(apiName);
        given()
        .when()
            .get("/v2/apis/" + apiId + "/routes")
        .then()
            .statusCode(200)
            .body("items.routeKey", hasItem("GET /from-uri"));
    }

    @Test
    void samHttpApi_definitionBodyReconcilesRoutesOnStackUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "sam-http-api-update-" + suffix;
        String apiName = "sam-http-api-update-" + suffix;
        stacksToDelete.add(stackName);

        String initialTemplate = httpApiTemplate(apiName, "/before");
        String updatedTemplate = httpApiTemplate(apiName, "/after");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", initialTemplate)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "CREATE_COMPLETE");
        String apiId = apiIdForName(apiName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", updatedTemplate)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "UPDATE_COMPLETE");

        given()
        .when()
            .get("/v2/apis/" + apiId + "/routes")
        .then()
            .statusCode(200)
            .body("items.routeKey", hasItem("GET /after"))
            .body("items.routeKey", not(hasItem("GET /before")));
    }

    private static String httpApiTemplate(String apiName, String path) {
        return """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              HttpApi:
                Type: AWS::Serverless::HttpApi
                Properties:
                  Name: %s
                  DefinitionBody:
                    openapi: 3.0.1
                    paths:
                      %s:
                        get: {}
            """.formatted(apiName, path);
    }

    private static String apiIdForName(String apiName) {
        return given()
        .when()
            .get("/v2/apis")
        .then()
            .statusCode(200)
            .body("items.find { it.name == '" + apiName + "' }.protocolType", equalTo("HTTP"))
            .extract()
            .path("items.find { it.name == '" + apiName + "' }.apiId");
    }

    @Test
    void samFunction_withCodeUri_s3Reference() {
        String stackName = "sam-s3code-stack";
        stacksToDelete.add(stackName);

        given()
        .when()
            .put("/sam-code-bucket")
        .then()
            .statusCode(200);

        byte[] zipBytes = LambdaCodeFixtures.nodeJsZip(HANDLER_SOURCE);
        given()
            .contentType("application/zip")
            .body(zipBytes)
        .when()
            .put("/sam-code-bucket/app.zip")
        .then()
            .statusCode(200);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              S3Func:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-s3code-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  CodeUri: s3://sam-code-bucket/app.zip
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given()
        .when()
            .get("/2015-03-31/functions/sam-s3code-func")
        .then()
            .statusCode(200)
            .body("Configuration.FunctionName", equalTo("sam-s3code-func"));
    }

    @Test
    void samMixedTemplate_withStandardAndSamResources() {
        String stackName = "sam-mixed-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              MyQueue:
                Type: AWS::SQS::Queue
                Properties:
                  QueueName: sam-mixed-queue
              ProcessorFunc:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-mixed-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  InlineCode: "exports.handler = async (e) => ({});"
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", "sam-mixed-queue")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("sam-mixed-queue"));

        given()
        .when()
            .get("/2015-03-31/functions/sam-mixed-func")
        .then()
            .statusCode(200)
            .body("Configuration.FunctionName", equalTo("sam-mixed-func"));
    }

    @Test
    void templateWithoutTransform_isNotAffected() {
        String stackName = "no-transform-stack";
        stacksToDelete.add(stackName);

        String template = """
            {
              "Resources": {
                "MyQueue": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {
                    "QueueName": "no-transform-queue"
                  }
                }
              }
            }
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", "no-transform-queue")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("no-transform-queue"));
    }

    @Test
    void samFunction_viaChangeSet_createsLambda() throws Exception {
        String stackName = "sam-changeset-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              CsFunc:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: sam-changeset-func
                  Handler: index.handler
                  Runtime: nodejs20.x
                  InlineCode: "exports.handler = async () => ({});"
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "sam-cs-1")
            .formParam("ChangeSetType", "CREATE")
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Id>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ExecuteChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "sam-cs-1")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        given()
        .when()
            .get("/2015-03-31/functions/sam-changeset-func")
        .then()
            .statusCode(200)
            .body("Configuration.FunctionName", equalTo("sam-changeset-func"));
    }

    @Test
    void samStateMachine_createsStepFunctionsStateMachine() {
        String stackName = "sam-sfn-stack";
        stacksToDelete.add(stackName);

        given()
        .when()
            .put("/sam-asl-bucket")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"End\":true}}}")
        .when()
            .put("/sam-asl-bucket/orders.asl.json")
        .then()
            .statusCode(200);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              OrdersStateMachine:
                Type: AWS::Serverless::StateMachine
                Properties:
                  Name: sam-orders-sm
                  Type: STANDARD
                  Role: arn:aws:iam::000000000000:role/orders-sfn-role
                  DefinitionUri: s3://sam-asl-bucket/orders.asl.json
            Outputs:
              MachineArn:
                Value: !GetAtt OrdersStateMachine.Arn
              MachineName:
                Value: !GetAtt OrdersStateMachine.Name
              MachineRevisionId:
                Value: !GetAtt OrdersStateMachine.StateMachineRevisionId
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String describeStacks = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        // AGENTS.md:289-291 asks for the exact Fn::GetAtt key set the provisioner publishes
        // (StepFunctionsCfnProvisioner): Arn, Name, StateMachineRevisionId.
        // Asserting only "not a stub ARN" (as red loop 2 did) would also pass on an empty Output.
        String machineArn = stackOutputValue(describeStacks, "MachineArn");
        assertThat(machineArn, startsWith("arn:aws:states:"));
        assertThat(machineArn, not(containsString("arn:aws:stub:::")));
        assertThat(stackOutputValue(describeStacks, "MachineName"), equalTo("sam-orders-sm"));
        assertThat(stackOutputValue(describeStacks, "MachineRevisionId"), not(equalTo("")));

        given()
            .header("X-Amz-Target", "AWSStepFunctions.ListStateMachines")
            .contentType("application/x-amz-json-1.0")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("stateMachines.name", hasItem("sam-orders-sm"));
    }

    @Test
    void samStateMachine_withLocalDefinitionUri_createFails() {
        // This is the shape all 172 source templates measured across 19 repositories carry:
        // `sam package` never ran, so DefinitionUri is still a local path. Real SAM rejects this
        // the same way, and here the ValidationError is thrown by expandServerlessStateMachine
        // inside expandSamTemplate, called before the per-resource provisioning loop starts. With
        // no resource attempted, there is nothing to roll back: the stack lands directly on
        // CREATE_FAILED, not ROLLBACK_COMPLETE.
        String stackName = "sam-sfn-local-uri-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              OrdersStateMachine:
                Type: AWS::Serverless::StateMachine
                Properties:
                  Name: sam-orders-local-sm
                  Role: arn:aws:iam::000000000000:role/orders-sfn-role
                  DefinitionUri: ./src/stepFunctions/orders.asl.json
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_FAILED");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>")))
            // XmlBuilder.elem escapes the single quotes AWS's own wording uses around
            // 'DefinitionUri' and 's3://bucket/key' to &apos;.
            .body(containsString("Resource with id [OrdersStateMachine] is invalid. "
                    + "&apos;DefinitionUri&apos; is not a valid S3 Uri of the form "
                    + "&apos;s3://bucket/key&apos; with optional versionId query parameter."));

        // Nothing was provisioned: the transform rejects the whole template before the
        // per-resource loop attempts a single resource, so no state machine (stub or real)
        // ever appears in the resource list.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<member>")))
            .body(not(containsString("AWS::StepFunctions::StateMachine")));
    }

    @Test
    void samStateMachine_withLocalDefinitionUri_createChangeSetReportsFailedStatus() {
        // Measured against real AWS, us-east-1, aws cloudformation create-change-set
        // does not reject this API call with an HTTP error: it creates the change set and marks
        // it FAILED, reporting the transform's own message in StatusReason with 0 Changes.
        String stackName = "sam-sfn-changeset-local-uri-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              OrdersStateMachine:
                Type: AWS::Serverless::StateMachine
                Properties:
                  Name: sam-orders-changeset-local-sm
                  Role: arn:aws:iam::000000000000:role/orders-sfn-role
                  DefinitionUri: ./src/stepFunctions/orders.asl.json
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "initial")
            .formParam("ChangeSetType", "CREATE")
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Id>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "initial")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Status>FAILED</Status>"))
            .body(containsString("<ExecutionStatus>UNAVAILABLE</ExecutionStatus>"))
            .body(containsString("<StatusReason>Transform AWS::Serverless-2016-10-31 failed "
                    + "with: Invalid Serverless Application Specification document. Number of "
                    + "errors found: 1. Resource with id [OrdersStateMachine] is invalid. "
                    + "&apos;DefinitionUri&apos; is not a valid S3 Uri of the form "
                    + "&apos;s3://bucket/key&apos; with optional versionId query "
                    + "parameter.</StatusReason>"))
            .body(not(containsString("<member>")));
    }

    @Test
    void samStateMachine_withIntrinsicDefinitionUri_createChangeSetReportsFailedStatus() {
        // Measured against real AWS, us-east-1: DefinitionUri as an intrinsic (no literal
        // Bucket/Key) fails the SAM transform itself with the object-form wording, the same
        // Status: FAILED / ExecutionStatus: UNAVAILABLE / 0 Changes shape as the local-path and
        // bucket-only cases. Left unrejected, this shape reaches CREATE_COMPLETE against floci
        // while real AWS already reports FAILED at create-change-set time.
        String stackName = "sam-sfn-changeset-intrinsic-uri-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              OrdersStateMachine:
                Type: AWS::Serverless::StateMachine
                Properties:
                  Name: sam-orders-changeset-intrinsic-sm
                  Role: arn:aws:iam::000000000000:role/orders-sfn-role
                  DefinitionUri:
                    Fn::Sub: s3://${SpecBucket}/orders.asl.json
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "initial")
            .formParam("ChangeSetType", "CREATE")
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Id>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "initial")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Status>FAILED</Status>"))
            .body(containsString("<ExecutionStatus>UNAVAILABLE</ExecutionStatus>"))
            .body(containsString("<StatusReason>Transform AWS::Serverless-2016-10-31 failed "
                    + "with: Invalid Serverless Application Specification document. Number of "
                    + "errors found: 1. Resource with id [OrdersStateMachine] is invalid. "
                    + "&apos;DefinitionUri&apos; requires Bucket and Key properties to be "
                    + "specified.</StatusReason>"))
            .body(not(containsString("<member>")));
    }

    @Test
    void samStateMachine_withLocalDefinitionUri_executeChangeSetIsRejected() {
        // A change set a failed SAM transform already marked FAILED/UNAVAILABLE cannot be
        // executed. Real CloudFormation refuses ExecuteChangeSet with InvalidChangeSetStatus,
        // naming the change set's ARN and its current status, instead of running it and landing
        // CREATE_FAILED, which would burn the stack name (see #2207).
        String stackName = "sam-sfn-changeset-execute-rejected-stack";
        stacksToDelete.add(stackName);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              OrdersStateMachine:
                Type: AWS::Serverless::StateMachine
                Properties:
                  Name: sam-orders-execute-rejected-sm
                  Role: arn:aws:iam::000000000000:role/orders-sfn-role
                  DefinitionUri: ./src/stepFunctions/orders.asl.json
            """;

        String createChangeSetXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "initial")
            .formParam("ChangeSetType", "CREATE")
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Id>"))
            .extract().asString();
        String changeSetId = createChangeSetXml.split("<Id>")[1].split("</Id>")[0];

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ExecuteChangeSet")
            .formParam("StackName", stackName)
            .formParam("ChangeSetName", "initial")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("<Code>InvalidChangeSetStatus</Code>"))
            .body(containsString("<Message>ChangeSet [" + changeSetId + "] cannot be executed in "
                    + "its current status of [FAILED]</Message>"));

        // The AWS CLI's has_stack treats a REVIEW_IN_PROGRESS stack as nonexistent (see
        // createChangeSetForRequest's javadoc); the rejected execute must leave the stack there,
        // never CREATE_FAILED, so the name stays reusable rather than requiring an explicit
        // DeleteStack.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>REVIEW_IN_PROGRESS</StackStatus>"))
            .body(not(containsString("CREATE_FAILED")));
    }

    @Test
    void samStateMachine_withDefinitionSubstitutions_resolvesPlaceholders() {
        String stackName = "sam-sfn-subs-stack";
        stacksToDelete.add(stackName);

        given()
        .when()
            .put("/sam-asl-subs-bucket")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"Result\":\"${TableName}\",\"End\":true}}}")
        .when()
            .put("/sam-asl-subs-bucket/orders.asl.json")
        .then()
            .statusCode(200);

        String template = """
            AWSTemplateFormatVersion: '2010-09-09'
            Transform: AWS::Serverless-2016-10-31
            Resources:
              OrdersStateMachine:
                Type: AWS::Serverless::StateMachine
                Properties:
                  Name: sam-orders-subs-sm
                  Role: arn:aws:iam::000000000000:role/orders-sfn-role
                  DefinitionUri: s3://sam-asl-subs-bucket/orders.asl.json
                  DefinitionSubstitutions:
                    TableName: my-orders-table
            Outputs:
              MachineArn:
                Value: !GetAtt OrdersStateMachine.Arn
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));

        waitForStackStatus(stackName, "CREATE_COMPLETE");

        String describeStacks = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
        String machineArn = stackOutputValue(describeStacks, "MachineArn");

        given()
            .header("X-Amz-Target", "AWSStepFunctions.DescribeStateMachine")
            .contentType("application/x-amz-json-1.0")
            .body("{\"stateMachineArn\":\"" + machineArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("definition", containsString("my-orders-table"))
            .body("definition", not(containsString("${TableName}")));
    }

    @Test
    void samLayerVersionPublishesPackagedCodeAndReturnsItsArn() {
        String stack = "sam-layer-stack";
        String bucket = "sam-layer-code";
        stacksToDelete.add(stack);
        given().when().put("/" + bucket).then().statusCode(200);
        given().contentType("application/zip").body(LambdaCodeFixtures.nodeJsZip(HANDLER_SOURCE))
                .when().put("/" + bucket + "/layer.zip").then().statusCode(200);
        String template = """
                Transform: AWS::Serverless-2016-10-31
                Parameters:
                  Bucket: {Type: String}
                  Runtimes: {Type: CommaDelimitedList, Default: 'nodejs22.x,python3.14'}
                  Architectures: {Type: CommaDelimitedList, Default: arm64}
                Globals:
                  Function:
                    Runtime: nodejs22.x
                    Architectures: [arm64]
                    Handler: index.handler
                    Layers: [!Ref Layer]
                Resources:
                  Layer:
                    Type: AWS::Serverless::LayerVersion
                    Properties:
                      LayerName: sam-shared-layer
                      ContentUri:
                        Bucket: !Ref Bucket
                        Key: layer.zip
                      CompatibleRuntimes: !Ref Runtimes
                      CompatibleArchitectures: !Ref Architectures
                      LicenseInfo: MIT
                      RetentionPolicy: Delete
                  Function:
                    Type: AWS::Serverless::Function
                    Properties:
                      FunctionName: sam-layer-consumer
                      InlineCode: 'exports.handler=async()=>({})'
                      Environment:
                        Variables:
                          DependsOn: Layer
                Outputs:
                  LayerArn:
                    Value: !Ref Layer
                  LayerSub:
                    Value: !Sub '${Layer}'
                """;
        try {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "CreateStack").formParam("StackName", stack)
                    .formParam("Capabilities.member.1", "CAPABILITY_IAM")
                    .formParam("TemplateBody", template)
                    .formParam("Parameters.member.1.ParameterKey", "Bucket")
                    .formParam("Parameters.member.1.ParameterValue", bucket)
                    .when().post("/").then().statusCode(200);
            waitForStackStatus(stack, "CREATE_COMPLETE");
            String description = given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DescribeStacks").formParam("StackName", stack)
                    .when().post("/").then().statusCode(200).extract().asString();
            String arn = stackOutputValue(description, "LayerArn");
            assertThat(arn, containsString(":layer:sam-shared-layer:1"));
            assertThat(stackOutputValue(description, "LayerSub"), equalTo(arn));
            given().when().get("/2018-10-31/layers/sam-shared-layer/versions/1")
                    .then().statusCode(200).body("LayerVersionArn", equalTo(arn))
                    .body("CompatibleRuntimes", hasItems("nodejs22.x", "python3.14"))
                    .body("CompatibleArchitectures", hasItem("arm64"))
                    .body("LicenseInfo", equalTo("MIT"))
                    .body("Content.CodeSize", equalTo(LambdaCodeFixtures.nodeJsZip(HANDLER_SOURCE).length));
            given().when().get("/2015-03-31/functions/sam-layer-consumer")
                    .then().statusCode(200).body("Configuration.Layers[0].Arn", equalTo(arn))
                    .body("Configuration.Environment.Variables.DependsOn", equalTo("Layer"));
            given().contentType("application/zip").body(LambdaCodeFixtures.nodeJsZip(HANDLER_SOURCE))
                    .when().put("/" + bucket + "/updated.zip").then().statusCode(200);
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "UpdateStack").formParam("StackName", stack)
                    .formParam("Capabilities.member.1", "CAPABILITY_IAM")
                    .formParam("TemplateBody", template.replace("Key: layer.zip", "Key: updated.zip"))
                    .formParam("Parameters.member.1.ParameterKey", "Bucket")
                    .formParam("Parameters.member.1.ParameterValue", bucket)
                    .when().post("/").then().statusCode(200);
            waitForStackStatus(stack, "UPDATE_COMPLETE");
            String updated = given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DescribeStacks").formParam("StackName", stack)
                    .when().post("/").then().statusCode(200).extract().asString();
            assertThat(stackOutputValue(updated, "LayerArn"), containsString(":layer:sam-shared-layer:2"));
            given().when().get("/2015-03-31/functions/sam-layer-consumer")
                    .then().statusCode(200)
                    .body("Configuration.Layers[0].Arn", equalTo(stackOutputValue(updated, "LayerArn")))
                    .body("Configuration.Environment.Variables.DependsOn", equalTo("Layer"));
            given().when().get("/2018-10-31/layers/sam-shared-layer/versions/1")
                    .then().statusCode(404);
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteStack").formParam("StackName", stack)
                    .when().post("/").then().statusCode(200);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    given().when().get("/2018-10-31/layers/sam-shared-layer/versions/2")
                            .then().statusCode(404));
        } finally {
            given().when().delete("/" + bucket + "/updated.zip");
            given().when().delete("/" + bucket + "/layer.zip");
            given().when().delete("/" + bucket);
        }
    }

    private static String stackOutputValue(String describeStacksXml, String outputKey) {
        return describeStacksXml
                .split("<OutputKey>" + outputKey + "</OutputKey>")[1]
                .split("<OutputValue>")[1]
                .split("</OutputValue>")[0];
    }

    private static void createStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static JsonNode functionPolicyStatements(String functionName) {
        return JacksonConfig.jsonMapper().readTree(given()
        .when()
            .get("/2015-03-31/functions/" + functionName + "/policy")
        .then()
            .statusCode(200)
            .extract().<String>path("Policy")).path("Statement");
    }

    private static void waitForStackStatus(String stackName, String status) {
        CfnStackWaits.awaitStatusWithin(stackName, status, Duration.ofSeconds(5));
    }
}
