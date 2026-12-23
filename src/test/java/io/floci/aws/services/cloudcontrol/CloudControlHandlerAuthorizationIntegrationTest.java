package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CloudControlWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.parsing.Parser;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static io.restassured.config.RestAssuredConfig.config;
import static io.restassured.http.ContentType.TEXT;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a resource handler's call to the service behind its resource is made with the request's
 * role, or with the caller's own credentials when it names none, and fails as that handler reports a refused call.
 * The answers are the ones AWS's evaluation suite records ({@code behavioral/cloudcontrol}).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudControlHandlerAuthorizationIntegrationTest {

    @TestHTTPResource
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String JSON = "application/x-amz-json-1.0";
    private static final String ACCOUNT = "000000000000";
    private static final String ROOT = auth(ACCOUNT, "cloudcontrol");
    private static final String CLOUD_CONTROL = statement("Allow", "cloudformation:*", "*");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String UUID_PATTERN = "[0-9a-f-]{36}";

    @BeforeAll
    static void registerParser() {
        RestAssured.registerParser(JSON, Parser.JSON);
    }

    @Test
    void aCreateNeedsTheHandlersCallAllowedToTheCaller() {
        String queue = uniqueName("cc-queue");
        String arn = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":" + queue;
        String user = uniqueName("cc-user");
        String key = EnforcementFixtures.createUser(cleanup, port(), auth(ACCOUNT, "iam"), user).accessKeyId();
        String caller = auth(key, "cloudcontrol");
        putPolicy(user, policyOf(CLOUD_CONTROL));

        JsonNode denied = create("AWS::SQS::Queue", properties("QueueName", queue), null, caller);

        assertEquals("FAILED", denied.path("OperationStatus").asString(), denied::toString);
        assertEquals("AccessDenied", denied.path("ErrorCode").asString());
        String message = denied.path("StatusMessage").asString();
        assertTrue(message.matches("User: arn:aws:iam::" + ACCOUNT + ":user/" + user
                + " is not authorized to perform: sqs:CreateQueue on resource: " + arn
                + " because no identity-based policy allows the sqs:CreateQueue action \\(Service: Sqs, "
                + "Status Code: 403, Request ID: " + UUID_PATTERN + "\\) \\(SDK Attempt Count: 1\\)"), message);

        // The same create is served once the policy allows the call on that queue alone, so nothing was made before.
        putPolicy(user, policyOf(CLOUD_CONTROL + "," + statement("Allow", "sqs:CreateQueue", arn)));
        JsonNode created = create("AWS::SQS::Queue", properties("QueueName", queue), null, caller);
        assertEquals("SUCCESS", created.path("OperationStatus").asString(), created::toString);
        assertEquals("SUCCESS", delete("AWS::SQS::Queue", created.path("Identifier").asString(), null, ROOT)
                .path("OperationStatus").asString());
    }

    @Test
    void aCreateWithNoNameIsCheckedUnderAGeneratedOne() {
        String user = uniqueName("cc-user");
        String key = EnforcementFixtures.createUser(cleanup, port(), auth(ACCOUNT, "iam"), user).accessKeyId();
        putPolicy(user, policyOf(CLOUD_CONTROL + ","
                + statement("Allow", "sqs:CreateQueue", "arn:aws:sqs:us-east-1:" + ACCOUNT + ":*")));

        JsonNode created = create("AWS::SQS::Queue", MAPPER.createObjectNode(), null, auth(key, "cloudcontrol"));

        assertEquals("SUCCESS", created.path("OperationStatus").asString(), created::toString);
        delete("AWS::SQS::Queue", created.path("Identifier").asString(), null, ROOT);
    }

    @Test
    void aRolesPolicyDecidesEachDownstreamCall() {
        String name = uniqueName("cc-param");
        String role = role(cloudFormationTrust(),
                statement("Allow", "ssm:PutParameter", "arn:aws:ssm:us-east-1:" + ACCOUNT + ":parameter/" + name));
        ObjectNode parameter = properties("Name", name).put("Type", "String").put("Value", "v");

        JsonNode created = create("AWS::SSM::Parameter", parameter, role, ROOT);
        assertEquals("SUCCESS", created.path("OperationStatus").asString(), created::toString);

        JsonNode denied = delete("AWS::SSM::Parameter", name, role, ROOT);
        assertEquals("FAILED", denied.path("OperationStatus").asString(), denied::toString);
        assertEquals("GeneralServiceException", denied.path("ErrorCode").asString());
        assertEquals("Error occurred during operation 'DeleteParameter'.", denied.path("StatusMessage").asString());

        // Without the role the caller's own credentials delete it, so the refused delete left it there.
        cloudControl("GetResource", request("AWS::SSM::Parameter", null).put("Identifier", name), ROOT)
                .statusCode(200);
        assertEquals("SUCCESS", delete("AWS::SSM::Parameter", name, null, ROOT).path("OperationStatus").asString());
    }

    @Test
    void aRoleCloudFormationCannotAssumeIsRefusedBeforeItsHandlerRuns() {
        String role = role("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}""",
                statement("Allow", "*", "*"));
        String message = "Unable to assume role " + role + ": the role is either invalid or does not grant "
                + "CloudFormation permission to assume it";
        ObjectNode named = request("AWS::Logs::LogGroup", role).put("Identifier", uniqueName("cc-group"));

        for (String operation : new String[]{"CreateResource", "GetResource", "DeleteResource", "ListResources"}) {
            cloudControl(operation, named.deepCopy().put("DesiredState", "{}"), ROOT)
                    .statusCode(400)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", equalTo(message));
        }
    }

    @Test
    void aReadNeedsTheHandlersCallAllowedToTheRole() {
        String group = uniqueName("cc-group");
        JsonNode created = create("AWS::Logs::LogGroup", properties("LogGroupName", group), null, ROOT);
        assertEquals("SUCCESS", created.path("OperationStatus").asString(), created::toString);
        String withoutDescribe = role(cloudFormationTrust(), statement("Allow", "logs:ListTagsForResource", "*"));
        String withDescribe = role(cloudFormationTrust(), statement("Allow", "logs:DescribeLogGroups", "*"));

        cloudControl("GetResource", request("AWS::Logs::LogGroup", withoutDescribe).put("Identifier", group), ROOT)
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", matchesPattern("AWS::Logs::LogGroup Handler returned status FAILED: Access denied for "
                        + "operation 'logs:DescribeLogGroups'\\. \\(HandlerErrorCode: AccessDenied, RequestToken: "
                        + UUID_PATTERN + "\\)"));
        cloudControl("GetResource", request("AWS::Logs::LogGroup", withDescribe).put("Identifier", group), ROOT)
                .statusCode(200);

        delete("AWS::Logs::LogGroup", group, null, ROOT);
    }

    @Test
    void aDeleteIsCheckedOnTheResourceItsCreateNamed() {
        JsonNode application = create("AWS::AppConfig::Application", properties("Name", uniqueName("cc-app")), null,
                ROOT);
        String applicationId = application.path("Identifier").asString();
        JsonNode environment = create("AWS::AppConfig::Environment",
                properties("Name", "env").put("ApplicationId", applicationId), null, ROOT);
        String environmentId = environment.path("Identifier").asString();
        String arn = "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + applicationId;
        String onApplication = statement("Allow", "appconfig:DeleteEnvironment", arn) + ",";
        String otherEnvironment = role(cloudFormationTrust(), onApplication
                + statement("Allow", "appconfig:DeleteEnvironment", arn + "/environment/other"));
        String thisEnvironment = role(cloudFormationTrust(), onApplication
                + statement("Allow", "appconfig:DeleteEnvironment", arn + "/environment/" + environmentId));

        assertEquals("FAILED", delete("AWS::AppConfig::Environment", environmentId, otherEnvironment, ROOT)
                .path("OperationStatus").asString());
        JsonNode deleted = delete("AWS::AppConfig::Environment", environmentId, thisEnvironment, ROOT);

        assertEquals("SUCCESS", deleted.path("OperationStatus").asString(), deleted::toString);
        delete("AWS::AppConfig::Application", applicationId, null, ROOT);
    }

    private static int port() {
        return baseUri.getPort();
    }

    private static void putPolicy(String user, String policy) {
        EnforcementFixtures.putUserPolicy(port(), auth(ACCOUNT, "iam"), user, "p", policy);
    }

    private String role(String trust, String statement) {
        return EnforcementFixtures.createRole(cleanup, port(), ACCOUNT, "/", uniqueName("cc-role"), trust,
                policyOf(statement));
    }

    private static String cloudFormationTrust() {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"cloudformation.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    }

    private static ObjectNode properties(String name, String value) {
        return MAPPER.createObjectNode().put(name, value);
    }

    private static ObjectNode request(String type, String role) {
        ObjectNode request = MAPPER.createObjectNode().put("TypeName", type);
        return role == null ? request : request.put("RoleArn", role);
    }

    /** The create's terminal event. */
    private static JsonNode create(String type, ObjectNode properties, String role, String authorization) {
        JsonNode accepted = event(cloudControl("CreateResource",
                request(type, role).put("DesiredState", properties.toString()), authorization));
        assertEquals("IN_PROGRESS", accepted.path("OperationStatus").asString(), accepted::toString);
        return CloudControlWaits.awaitCreateProgress(accepted.path("RequestToken").asString(), JSON, authorization,
                TIMEOUT);
    }

    private static JsonNode delete(String type, String identifier, String role, String authorization) {
        return event(cloudControl("DeleteResource", request(type, role).put("Identifier", identifier), authorization));
    }

    private static JsonNode event(ValidatableResponse response) {
        return MAPPER.readTree(response.statusCode(200).extract().asString()).path("ProgressEvent");
    }

    private static ValidatableResponse cloudControl(String operation, ObjectNode request, String authorization) {
        return given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(JSON, TEXT)))
                .contentType(JSON)
                .header("X-Amz-Target", "CloudApiService." + operation)
                .header("Authorization", authorization)
                .body(request.toString())
        .when()
                .post("/")
        .then();
    }
}
