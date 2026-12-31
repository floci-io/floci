package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AppSyncRequests;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.parsing.Parser;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Role;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.cloudcontrol.CloudControlRequests.JSON;
import static io.floci.aws.services.cloudcontrol.CloudControlRequests.cloudControl;
import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static io.restassured.config.HttpClientConfig.httpClientConfig;
import static io.restassured.config.RestAssuredConfig.config;
import static io.restassured.http.ContentType.TEXT;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudControlIntegrationTest {

    private static final Duration CREATE_TIMEOUT = Duration.ofSeconds(2);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";
    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request";
    private static final String ACCOUNT_A_AUTH =
            "AWS4-HMAC-SHA256 Credential=111111111111/20260227/us-east-1/cloudcontrol/aws4_request";
    private static final String ACCOUNT_B_AUTH =
            "AWS4-HMAC-SHA256 Credential=222222222222/20260227/us-east-1/cloudcontrol/aws4_request";
    private static final String TRUST_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                    + "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    @BeforeAll
    static void registerAwsJsonParser() {
        RestAssured.registerParser("application/x-amz-json-1.1", Parser.JSON);
        RestAssured.registerParser("application/x-amz-json-1.0", Parser.JSON);
    }

    @Test
    void listResourcesReturnsCreatedS3Ec2AndIamResources() {
        String bucket = "cloudcontrol-test-bucket";
        given().when().put("/" + bucket).then().statusCode(200);

        String vpcId = given()
                .formParam("Action", "CreateVpc")
                .formParam("CidrBlock", "10.42.0.0/16")
                .formParam("TagSpecification.1.ResourceType", "vpc")
                .formParam("TagSpecification.1.Tag.1.Key", "Name")
                .formParam("TagSpecification.1.Tag.1.Value", "cloudcontrol-vpc")
                .header("Authorization", EC2_AUTH)
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateVpcResponse.vpc.vpcId");

        String subnetId = given()
                .formParam("Action", "CreateSubnet")
                .formParam("VpcId", vpcId)
                .formParam("CidrBlock", "10.42.1.0/24")
                .formParam("TagSpecification.1.ResourceType", "subnet")
                .formParam("TagSpecification.1.Tag.1.Key", "Name")
                .formParam("TagSpecification.1.Tag.1.Value", "cloudcontrol-subnet")
                .header("Authorization", EC2_AUTH)
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateSubnetResponse.subnet.subnetId");

        String groupId = given()
                .formParam("Action", "CreateSecurityGroup")
                .formParam("GroupName", "cloudcontrol-sg")
                .formParam("GroupDescription", "cloudcontrol sg")
                .formParam("VpcId", vpcId)
                .formParam("TagSpecification.1.ResourceType", "security-group")
                .formParam("TagSpecification.1.Tag.1.Key", "Name")
                .formParam("TagSpecification.1.Tag.1.Value", "cloudcontrol-sg")
                .header("Authorization", EC2_AUTH)
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateSecurityGroupResponse.groupId");

        given()
                .formParam("Action", "CreateUser")
                .formParam("UserName", "cloudcontrol-user")
                .header("Authorization", IAM_AUTH)
                .when().post("/")
                .then().statusCode(200);

        given()
                .formParam("Action", "CreateRole")
                .formParam("RoleName", "CloudControlRole")
                .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
                .header("Authorization", IAM_AUTH)
                .when().post("/")
                .then().statusCode(200);

        assertListed("AWS::S3::Bucket", bucket, "BucketName");
        assertListedWithTag("AWS::EC2::VPC", vpcId, "Name", "cloudcontrol-vpc");
        assertListed("AWS::EC2::VPC", vpcId, "CidrBlock");
        assertListedWithTag("AWS::EC2::Subnet", subnetId, "Name", "cloudcontrol-subnet");
        assertListed("AWS::EC2::Subnet", subnetId, "VpcId");
        assertListedWithTag("AWS::EC2::SecurityGroup", groupId, "Name", "cloudcontrol-sg");
        assertListed("AWS::EC2::SecurityGroup", groupId, "GroupName", "application/x-amz-json-1.0");
        assertListed("AWS::IAM::User", "cloudcontrol-user", "UserName");
        assertListed("AWS::IAM::Role", "CloudControlRole", "RoleName");
    }

    @Test
    void createResourceProvisionsViaCloudControlAndTokenRoundTrips() {
        String ct = "application/x-amz-json-1.0";
        // CreateResource AWS::EC2::VPC — Cloud Control is how Formae drives AWS. It is async:
        // the call returns IN_PROGRESS + a request token immediately.
        String token = given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct)
                .header("X-Amz-Target", "CloudApiService.CreateResource")
                .body("{\"TypeName\":\"AWS::EC2::VPC\",\"DesiredState\":\"{\\\"CidrBlock\\\":\\\"10.77.0.0/16\\\"}\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("ProgressEvent.RequestToken");

        String identifier = awaitIdentifier(token, ct);
        assertThat(identifier, containsString("vpc-"));

        // The created VPC is now visible on the read side.
        assertListed("AWS::EC2::VPC", identifier, "VpcId", ct);
    }

    @Test
    void failedCreateReportsTheProvisioningErrorByRequestToken() {
        String contentType = "application/x-amz-json-1.0";
        String desiredState = MAPPER.createObjectNode().put("LogGroupName", "cloudcontrol-missing-group").toString();
        String token = startCreate("AWS::Logs::LogStream", desiredState, contentType, ACCOUNT_A_AUTH);

        JsonNode progress = CloudControlWaits.awaitCreateProgress(token, contentType, ACCOUNT_A_AUTH, CREATE_TIMEOUT);

        assertEquals("FAILED", progress.path("OperationStatus").asString(), progress::toString);
        assertThat(progress.path("StatusMessage").asString(), containsString("log group does not exist"));
    }

    @Test
    void failedInlinePolicyCreateCanDeleteItsSuccessfulAttachment() {
        String role = "cc-partial-" + UUID.randomUUID();
        String policy = role + "-policy";
        String type = "AWS::IAM::Policy";
        String ct = "application/x-amz-json-1.0";
        String desired = """
                {"PolicyName":"%s","Roles":["%s","%s-missing"],
                 "PolicyDocument":{"Version":"2012-10-17","Statement":[
                   {"Effect":"Allow","Action":"s3:ListAllMyBuckets","Resource":"*"}]}}
                """.formatted(policy, role, role);
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "111111111111", Region.US_EAST_1)) {
            iam.createRole(r -> r.roleName(role).assumeRolePolicyDocument(TRUST_POLICY));
            try {
                String token = startCreate(type, desired, ct, ACCOUNT_A_AUTH);
                JsonNode failed = CloudControlWaits.awaitCreateProgress(token, ct, ACCOUNT_A_AUTH, CREATE_TIMEOUT);
                assertEquals("FAILED", failed.path("OperationStatus").asString(), failed::toString);
                String identifier = failed.path("Identifier").asString();
                assertEquals(policy, identifier, failed::toString);
                assertEquals(List.of(policy), iam.listRolePolicies(r -> r.roleName(role)).policyNames());
                assertNotFoundWithAuth(type, identifier, ACCOUNT_A_AUTH, ct);

                deleteThroughCloudControl(ct, ACCOUNT_A_AUTH, type, identifier, "SUCCESS");
                assertTrue(iam.listRolePolicies(r -> r.roleName(role)).policyNames().isEmpty());
            } finally {
                for (String name : iam.listRolePolicies(r -> r.roleName(role)).policyNames()) {
                    iam.deleteRolePolicy(r -> r.roleName(role).policyName(name));
                }
                iam.deleteRole(r -> r.roleName(role));
            }
        }
    }

    private String startCreate(String type, String desiredState, String contentType, String auth) {
        String create = MAPPER.createObjectNode().put("TypeName", type).put("DesiredState", desiredState).toString();
        return given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(contentType, TEXT)))
                .contentType(contentType).header("Authorization", auth)
                .header("X-Amz-Target", "CloudApiService.CreateResource")
                .body(create).when().post("/").then().statusCode(200).extract().path("ProgressEvent.RequestToken");
    }

    @Test
    void cloudControlResourcesAndTokensAreIsolatedByAccount() {
        String ct = "application/x-amz-json-1.0";
        String tokenA = createVpcThroughCloudControl(ct, ACCOUNT_A_AUTH, "10.81.0.0/16");
        String tokenB = createVpcThroughCloudControl(ct, ACCOUNT_B_AUTH, "10.82.0.0/16");
        String vpcA = awaitIdentifier(tokenA, ct, ACCOUNT_A_AUTH);
        String vpcB = awaitIdentifier(tokenB, ct, ACCOUNT_B_AUTH);

        assertListedWithAuth("AWS::EC2::VPC", vpcA, ACCOUNT_A_AUTH, ct);
        assertListedWithAuth("AWS::EC2::VPC", vpcB, ACCOUNT_B_AUTH, ct);
        assertNotFoundWithAuth("AWS::EC2::VPC", vpcA, ACCOUNT_B_AUTH, ct);
        assertNotFoundWithAuth("AWS::EC2::VPC", vpcB, ACCOUNT_A_AUTH, ct);

        given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct).header("Authorization", ACCOUNT_B_AUTH)
                .header("X-Amz-Target", "CloudApiService.GetResourceRequestStatus")
                .body("{\"RequestToken\":\"" + tokenA + "\"}")
                .when().post("/").then().statusCode(400)
                .body("__type", containsString("RequestTokenNotFoundException"));

        deleteThroughCloudControl(ct, ACCOUNT_B_AUTH, vpcA, "FAILED");
        assertListedWithAuth("AWS::EC2::VPC", vpcA, ACCOUNT_A_AUTH, ct);
        deleteThroughCloudControl(ct, ACCOUNT_A_AUTH, vpcA, "SUCCESS");
        deleteThroughCloudControl(ct, ACCOUNT_B_AUTH, vpcB, "SUCCESS");
    }

    @Test
    void malformedRequestsReportInvalidRequestException() {
        // InvalidRequestException is the code Cloud Control declares, so an SDK can map it onto a
        // typed exception.
        String ct = "application/x-amz-json-1.0";

        assertErrorCode(ct, "CloudApiService.CreateResource",
                "{\"DesiredState\":\"{}\"}");
        assertErrorCode(ct, "CloudApiService.DeleteResource",
                "{\"TypeName\":\"AWS::EC2::VPC\"}");
        assertErrorCode(ct, "CloudApiService.GetResource",
                "{\"TypeName\":\"AWS::EC2::VPC\"}");
        assertErrorCode(ct, "CloudApiService.ListResources", "{}");

        // The operations that take a request token check it against the service model first.
        assertErrorCode(ct, "CloudApiService.GetResourceRequestStatus", "{}", 400, "ValidationException");
        assertErrorCode(ct, "CloudApiService.CancelResourceRequest", "{}", 400, "ValidationException");

        // DesiredState is a required member of CreateResourceInput. An absent one used to become
        // an empty object and provision anyway.
        assertErrorCode(ct, "CloudApiService.CreateResource",
                "{\"TypeName\":\"AWS::EC2::VPC\"}");
        assertErrorCode(ct, "CloudApiService.CreateResource",
                "{\"TypeName\":\"AWS::EC2::VPC\",\"DesiredState\":\"\"}");
        assertErrorCode(ct, "CloudApiService.CreateResource",
                "{\"TypeName\":\"AWS::EC2::VPC\",\"DesiredState\":\"not json\"}");
    }

    @Test
    void aFinishedCreateIsListedInItsAccountAndRegionAndCannotBeCancelled() {
        String ct = "application/x-amz-json-1.0";
        String token = createVpcThroughCloudControl(ct, ACCOUNT_A_AUTH, "10.83.0.0/16");
        String vpc = awaitIdentifier(token, ct, ACCOUNT_A_AUTH);
        try {
            JsonNode listed = listedRequest(token, ACCOUNT_A_AUTH, "SUCCESS");
            assertEquals("CREATE", listed.path("Operation").asString());
            assertEquals("AWS::EC2::VPC", listed.path("TypeName").asString());
            assertEquals(vpc, listed.path("Identifier").asString());
            assertTrue(listed.path("EventTime").isNumber(), listed::toString);
            assertTrue(listedRequest(token, ACCOUNT_A_AUTH, "FAILED").isMissingNode());
            assertTrue(listedRequest(token, ACCOUNT_B_AUTH, "SUCCESS").isMissingNode());
            assertTrue(listedRequest(token, ACCOUNT_A_AUTH.replace("us-east-1", "eu-west-1"), "SUCCESS")
                    .isMissingNode());

            trackRequest("CancelResourceRequest", "{\"RequestToken\":\"" + token + "\"}", ACCOUNT_A_AUTH)
                    .statusCode(400).body("__type", containsString("ValidationException"))
                    .body("message", equalTo("Request " + token + " is already in status SUCCESS"));
        } finally {
            deleteThroughCloudControl(ct, ACCOUNT_A_AUTH, vpc, "SUCCESS");
        }
    }

    @Test
    void requestTrackingAnswersWhatItCannotTakeAsAwsDoes() {
        trackRequest("CancelResourceRequest", "{\"RequestToken\":\"edge-token+with/slash=\"}", ACCOUNT_A_AUTH)
                .statusCode(400).body("__type", containsString("RequestTokenNotFoundException"))
                .body("message", equalTo("Request with token edge-token+with/slash= was not found"));
        trackRequest("CancelResourceRequest", "{\"RequestToken\":\"\"}", ACCOUNT_A_AUTH).statusCode(400)
                .body("message", equalTo("2 validation errors detected: Value '' at 'requestToken' failed to satisfy "
                        + "constraint: Member must satisfy regular expression pattern: [-A-Za-z0-9+/=]+; Value '' at "
                        + "'requestToken' failed to satisfy constraint: Member must have length greater than or equal "
                        + "to 1"));
        trackRequest("ListResourceRequests",
                "{\"ResourceRequestStatusFilter\":{\"OperationStatuses\":[\"SUCCEEDED\"]}}", ACCOUNT_A_AUTH)
                .statusCode(400).body("message", equalTo("1 validation error detected: Value '[SUCCEEDED]' at "
                        + "'resourceRequestStatusFilter.operationStatuses' failed to satisfy constraint: Member must "
                        + "satisfy constraint: [Member must satisfy enum value set: [CANCEL_IN_PROGRESS, SUCCESS, "
                        + "IN_PROGRESS, PENDING, FAILED, CANCEL_COMPLETE]]"));
        trackRequest("ListResourceRequests", "{\"NextToken\":\"c2ltMnJlYWwcHJvYmU\"}", ACCOUNT_A_AUTH)
                .statusCode(400).body("__type", containsString("ValidationException"))
                .body("message", equalTo("Invalid NextToken"));
    }

    private static ValidatableResponse trackRequest(String operation, String body, String auth) {
        String ct = "application/x-amz-json-1.0";
        return given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct).header("Authorization", auth).header("X-Amz-Target", "CloudApiService." + operation)
                .body(body).when().post("/").then();
    }

    /** The summary of the create {@code token} among those in {@code status}, read a page of one at a time. */
    private static JsonNode listedRequest(String token, String auth, String status) {
        String next = null;
        do {
            String page = trackRequest("ListResourceRequests",
                    "{\"MaxResults\":1,\"ResourceRequestStatusFilter\":{\"Operations\":[\"CREATE\"],"
                            + "\"OperationStatuses\":[\"" + status + "\"]}"
                            + (next == null ? "" : ",\"NextToken\":\"" + next + "\"") + "}", auth)
                    .statusCode(200).extract().asString();
            JsonNode answer = MAPPER.readTree(page);
            for (JsonNode summary : answer.path("ResourceRequestStatusSummaries")) {
                if (token.equals(summary.path("RequestToken").asString())) {
                    return summary;
                }
            }
            next = answer.path("NextToken").asString(null);
        } while (next != null);
        return MAPPER.missingNode();
    }

    @Test
    void listResourcesRejectsUnsupportedTypesInsteadOfReturningEmpty() {
        // AWS::SQS::Queue and AWS::Logs::LogGroup are real Cloud Control types that Floci backs
        // through their own service APIs but does not enumerate on this read side. Returning an
        // empty ResourceDescriptions for them was indistinguishable from "no queues exist".
        String ct = "application/x-amz-json-1.0";
        assertErrorCode(ct, "CloudApiService.ListResources",
                "{\"TypeName\":\"AWS::SQS::Queue\"}", 400, "UnsupportedActionException");
        assertErrorCode(ct, "CloudApiService.ListResources",
                "{\"TypeName\":\"AWS::Logs::LogGroup\"}", 400, "UnsupportedActionException");

        // A type name that does not exist in AWS at all reports the same error: Floci has no
        // CloudFormation type registry to tell a real-but-unbacked type from an invented one.
        assertErrorCode(ct, "CloudApiService.ListResources",
                "{\"TypeName\":\"AWS::NoSuch::Type\"}", 400, "UnsupportedActionException");

        // A supported type is unaffected.
        given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct)
                .header("X-Amz-Target", "CloudApiService.ListResources")
                .body("{\"TypeName\":\"AWS::S3::Bucket\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("TypeName", equalTo("AWS::S3::Bucket"));
    }

    private void assertErrorCode(String contentType, String target, String body) {
        assertErrorCode(contentType, target, body, 400, "InvalidRequestException");
    }

    private void assertErrorCode(String contentType, String target, String body,
                                 int statusCode, String errorCode) {
        given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(contentType, TEXT)))
                .contentType(contentType)
                .header("X-Amz-Target", target)
                .body(body)
                .when().post("/")
                .then().statusCode(statusCode)
                .body("__type", containsString(errorCode));
    }

    @Test
    void getResourceReadsBackATypeTheReadSideDoesNotList() {
        String ct = "application/x-amz-json-1.0";
        // AWS::EC2::InternetGateway is provisionable but not one of the listed types, so before
        // the create-time record existed this GetResource returned ResourceNotFoundException.
        String token = given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct)
                .header("X-Amz-Target", "CloudApiService.CreateResource")
                .body("{\"TypeName\":\"AWS::EC2::InternetGateway\",\"DesiredState\":\"{}\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("ProgressEvent.RequestToken");

        String identifier = awaitIdentifier(token, ct);
        assertThat(identifier, containsString("igw-"));

        String body = given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct)
                .header("X-Amz-Target", "CloudApiService.GetResource")
                .body("{\"TypeName\":\"AWS::EC2::InternetGateway\",\"Identifier\":\"" + identifier + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().asString();

        assertThat(body, containsString(identifier));
    }

    @Test
    void updateResourcePatchesTheResourceInItsService() {
        String queue = "cc-update-" + UUID.randomUUID();
        ObjectNode request = MAPPER.createObjectNode().put("TypeName", "AWS::SQS::Queue");
        String token = cloudControl("CreateResource", request.deepCopy().put("DesiredState",
                MAPPER.createObjectNode().put("QueueName", queue).put("DelaySeconds", 5).toString()), null)
                .statusCode(200).extract().path("ProgressEvent.RequestToken");
        String identifier = awaitIdentifier(token, JSON);
        request.put("Identifier", identifier);

        try {
            cloudControl("UpdateResource", request.deepCopy().put("PatchDocument", """
                    [{"op":"replace","path":"/QueueName","value":"other"}]"""), null)
                    .statusCode(400).body("__type", equalTo("NotUpdatableException"));
            cloudControl("UpdateResource", request.deepCopy(), null)
                    .statusCode(400).body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("1 validation error detected: Value at 'patchDocument' failed to satisfy "
                            + "constraint: Member must not be null"));
            String update = cloudControl("UpdateResource", request.deepCopy().put("PatchDocument", """
                    [{"op":"test","path":"/DelaySeconds","value":5},{"op":"replace","path":"/DelaySeconds","value":7},
                     {"op":"add","path":"/VisibilityTimeout","value":45}]"""), null)
                    .statusCode(200)
                    .body("ProgressEvent.Operation", equalTo("UPDATE"))
                    .body("ProgressEvent.OperationStatus", equalTo("IN_PROGRESS"))
                    .body("ProgressEvent.Identifier", equalTo(identifier))
                    .extract().path("ProgressEvent.RequestToken");
            JsonNode ended = CloudControlWaits.awaitCreateProgress(update, JSON, null, CREATE_TIMEOUT);
            assertEquals("SUCCESS", ended.path("OperationStatus").asString(), ended::toString);

            given()
                    .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(JSON, TEXT)))
                    .contentType(JSON)
                    .header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
                    .body(MAPPER.createObjectNode().put("QueueUrl", identifier)
                            .set("AttributeNames", MAPPER.createArrayNode().add("All")).toString())
                    .when().post("/")
                    .then().statusCode(200)
                    .body("Attributes.DelaySeconds", equalTo("7"))
                    .body("Attributes.VisibilityTimeout", equalTo("45"));
        } finally {
            cloudControl("DeleteResource", request, null).statusCode(200);
        }
    }

    /**
     * A resource is created and deleted in the Region the request is signed for, where its service then finds it: an
     * AppSync API outside the default Region gets the environment variables its create sets with a second call, and
     * the delete removes it.
     */
    @Test
    void aResourceIsCreatedAndDeletedInTheRequestsRegion() {
        String ct = "application/x-amz-json-1.0";
        String account = "333333333333";
        String region = "eu-west-1";
        String auth = EnforcementFixtures.auth(account, region, "cloudcontrol");
        String token = given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct).header("Authorization", auth)
                .header("X-Amz-Target", "CloudApiService.CreateResource")
                .body("{\"TypeName\":\"AWS::AppSync::GraphQLApi\",\"DesiredState\":\"{\\\"Name\\\":\\\"regional\\\","
                        + "\\\"AuthenticationType\\\":\\\"API_KEY\\\","
                        + "\\\"EnvironmentVariables\\\":{\\\"STAGE\\\":\\\"eu\\\"}}\"}")
                .when().post("/").then().statusCode(200)
                .extract().path("ProgressEvent.RequestToken");

        // The identifier is the API's ARN, the primary identifier its registry schema names.
        String apiArn = awaitIdentifier(token, ct, auth);
        assertTrue(apiArn.contains(":appsync:" + region + ":" + account + ":apis/"),
                "the identifier should be the api's ARN: " + apiArn);
        String apiId = apiArn.substring(apiArn.lastIndexOf('/') + 1);

        AppSyncRequests.signed(account, region).get("/v1/apis/" + apiId + "/environmentVariables")
                .then().statusCode(200).body("environmentVariables.STAGE", equalTo("eu"));

        deleteThroughCloudControl(ct, auth, "AWS::AppSync::GraphQLApi", apiArn, "SUCCESS");
        AppSyncRequests.signed(account, region).get("/v1/apis/" + apiId).then().statusCode(404);
    }

    @Test
    void deleteServiceLinkedRoleGoesByTheRoleName() {
        String type = "AWS::IAM::ServiceLinkedRole";
        String ct = "application/x-amz-json-1.0";
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String desired = """
                {"AWSServiceName":"autoscaling.amazonaws.com","CustomSuffix":"%s"}
                """.formatted(suffix);
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "111111111111", Region.US_EAST_1)) {
            String token = startCreate(type, desired, ct, ACCOUNT_A_AUTH);
            String name = awaitIdentifier(token, ct, ACCOUNT_A_AUTH);
            try {
                assertEquals(name, iam.getRole(r -> r.roleName(name)).role().roleName());
            } finally {
                deleteThroughCloudControl(ct, ACCOUNT_A_AUTH, type, name, "SUCCESS");
            }
            assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(name)));

            String second = startCreate(type, desired, ct, ACCOUNT_A_AUTH);
            assertEquals(name, awaitIdentifier(second, ct, ACCOUNT_A_AUTH));
            iam.deleteServiceLinkedRole(r -> r.roleName(name));
            Role external = iam.createServiceLinkedRole(r -> r.awsServiceName("autoscaling.amazonaws.com")
                    .customSuffix(suffix)).role();
            try {
                // The delete is given only the name, the schema's primaryIdentifier, so it deletes the role
                // recreated under it.
                deleteThroughCloudControl(ct, ACCOUNT_A_AUTH, type, name, "SUCCESS");
                assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(name)));
            } finally {
                try {
                    iam.deleteServiceLinkedRole(r -> r.roleName(external.roleName()));
                } catch (NoSuchEntityException ignored) {
                    // The successful delete already removed the role.
                }
            }
        }
    }

    @Test
    void deleteServiceLinkedRoleByNameWhenAStackCreatedIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String stack = "cloud-control-" + suffix;
        String name = "AWSServiceRoleForAutoScaling_" + suffix;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "111111111111", Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), "111111111111", Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).capabilitiesWithStrings("CAPABILITY_IAM").templateBody("""
                    {"Resources":{"Scaling":{"Type":"AWS::IAM::ServiceLinkedRole",
                     "Properties":{"AWSServiceName":"autoscaling.amazonaws.com","CustomSuffix":"%s"}}}}
                    """.formatted(suffix)));
            try {
                CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE");
                assertEquals(name, iam.getRole(r -> r.roleName(name)).role().roleName());
                deleteThroughCloudControl("application/x-amz-json-1.0", ACCOUNT_A_AUTH,
                        "AWS::IAM::ServiceLinkedRole", name, "SUCCESS");
                assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(name)));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void deleteResourceReportsFailureWhenItWouldSilentlyNoOp() {
        String ct = "application/x-amz-json-1.0";
        // An inline policy's delete needs the principals recorded at create time. Cloud Control
        // never created this one, so the delete would do nothing — it must not report SUCCESS.
        given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct)
                .header("X-Amz-Target", "CloudApiService.DeleteResource")
                .body("{\"TypeName\":\"AWS::IAM::Policy\",\"Identifier\":\"never-created\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("ProgressEvent.OperationStatus", equalTo("FAILED"));
    }

    private String createVpcThroughCloudControl(String ct, String auth, String cidr) {
        return given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct).header("Authorization", auth)
                .header("X-Amz-Target", "CloudApiService.CreateResource")
                .body("{\"TypeName\":\"AWS::EC2::VPC\",\"DesiredState\":\"{\\\"CidrBlock\\\":\\\"" + cidr + "\\\"}\"}")
                .when().post("/").then().statusCode(200)
                .extract().path("ProgressEvent.RequestToken");
    }

    private void deleteThroughCloudControl(String ct, String auth, String identifier, String status) {
        deleteThroughCloudControl(ct, auth, "AWS::EC2::VPC", identifier, status);
    }

    private void deleteThroughCloudControl(String ct, String auth, String typeName, String identifier, String status) {
        given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(ct, TEXT)))
                .contentType(ct).header("Authorization", auth)
                .header("X-Amz-Target", "CloudApiService.DeleteResource")
                .body("{\"TypeName\":\"" + typeName + "\",\"Identifier\":\"" + identifier + "\"}")
                .when().post("/").then().statusCode(200)
                .body("ProgressEvent.OperationStatus", equalTo(status));
    }

    private String awaitIdentifier(String token, String ct) {
        return awaitIdentifier(token, ct, null);
    }

    private String awaitIdentifier(String token, String ct, String auth) {
        JsonNode progress = CloudControlWaits.awaitCreateProgress(token, ct, auth, CREATE_TIMEOUT);
        assertEquals("SUCCESS", progress.path("OperationStatus").asString(), progress::toString);
        assertTrue(progress.path("Identifier").isString(), progress::toString);
        return progress.path("Identifier").asString();
    }

    @Test
    void listResourcesReportsAnInstancesRuntimeModel() {
        // Cloud Control reports a resource's current model, not an echo of the desired state, so
        // an instance has to carry what only the running resource knows — its addresses and the
        // subnet it landed in. A caller that provisions through Cloud Control and reads back has
        // no other route to them.
        try (TestInstance instance = TestInstance.launch()) {
            assertListed("AWS::EC2::Instance", instance.id(), "InstanceType");
        }
    }

    private record TestInstance(String id) implements AutoCloseable {
        private static TestInstance launch() {
            String id = given()
                    .formParam("Action", "RunInstances")
                    .formParam("ImageId", "ami-0abcdef1234567890")
                    .formParam("InstanceType", "t3.micro")
                    .formParam("MinCount", "1")
                    .formParam("MaxCount", "1")
                    .header("Authorization", EC2_AUTH)
                    .when().post("/").then().statusCode(200)
                    .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
            return new TestInstance(id);
        }

        @Override
        public void close() {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            assertTimeoutPreemptively(remaining(deadline), () -> cleanupRequest("TerminateInstances", deadline));

            // The instance's network interface affects pagination in other tests until termination finishes.
            await("EC2 instance " + id + " to terminate")
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(100)).atMost(remaining(deadline))
                    .until(() -> state(deadline), equalTo("terminated"));
        }

        private String state(long deadline) {
            return cleanupRequest("DescribeInstances", deadline).extract().xmlPath()
                    .getString("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name");
        }

        private ValidatableResponse cleanupRequest(String action, long deadline) {
            int timeoutMillis = Math.toIntExact(remaining(deadline).toMillis());
            return given().config(config().httpClient(httpClientConfig()
                            .setParam("http.connection.timeout", timeoutMillis)
                            .setParam("http.socket.timeout", timeoutMillis)))
                    .header("Authorization", EC2_AUTH)
                    .formParam("Action", action).formParam("InstanceId.1", id)
                    .when().post("/").then().statusCode(200);
        }

        private Duration remaining(long deadline) {
            Duration left = Duration.ofNanos(deadline - System.nanoTime());
            if (left.toMillis() < 1) {
                throw new AssertionError("Timed out waiting for EC2 instance " + id + " to terminate");
            }
            return left;
        }
    }

    private void assertListed(String typeName, String identifier, String propertyName) {
        assertListed(typeName, identifier, propertyName, "application/x-amz-json-1.1");
    }

    private void assertListed(String typeName, String identifier, String propertyName, String contentType) {
        String body = listResources(typeName, contentType);

        assertThat(body, containsString("\"TypeName\":\"" + typeName + "\""));
        assertThat(body, containsString("\"Identifier\":\"" + identifier + "\""));
        assertThat(body, containsString(propertyName));
    }

    private void assertListedWithTag(
            String typeName, String identifier, String key, String value) {
        JsonNode response = MAPPER.readTree(listResources(typeName, "application/x-amz-json-1.1"));
        JsonNode description = null;
        for (JsonNode candidate : response.path("ResourceDescriptions")) {
            if (identifier.equals(candidate.path("Identifier").asString())) {
                description = candidate;
                break;
            }
        }

        assertNotNull(description);
        assertEquals(identifier, description.path("Identifier").asString());
        JsonNode tags = MAPPER.readTree(description.path("Properties").asString()).path("Tags");
        assertTrue(tags.isArray());
        assertTrue(tags.valueStream().anyMatch(tag ->
                key.equals(tag.path("Key").asString())
                        && tag.path("Key").isString()
                        && value.equals(tag.path("Value").asString())
                        && tag.path("Value").isString()));
    }

    private void assertListedWithAuth(String typeName, String identifier, String auth, String contentType) {
        String body = given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(contentType, TEXT)))
                .contentType(contentType).header("Authorization", auth)
                .header("X-Amz-Target", "CloudApiService.ListResources")
                .body("{\"TypeName\":\"" + typeName + "\"}")
                .when().post("/").then().statusCode(200).extract().asString();
        assertThat(body, containsString("\"Identifier\":\"" + identifier + "\""));
    }

    private void assertNotFoundWithAuth(String typeName, String identifier, String auth, String contentType) {
        given().config(config().encoderConfig(encoderConfig().encodeContentTypeAs(contentType, TEXT)))
                .contentType(contentType).header("Authorization", auth)
                .header("X-Amz-Target", "CloudApiService.GetResource")
                .body("{\"TypeName\":\"" + typeName + "\",\"Identifier\":\"" + identifier + "\"}")
                .when().post("/").then().statusCode(404)
                .body("__type", containsString("ResourceNotFoundException"));
    }

    private String listResources(String typeName, String contentType) {
        return given()
                .config(config().encoderConfig(
                        encoderConfig().encodeContentTypeAs(contentType, TEXT)))
                .contentType(contentType)
                .header("X-Amz-Target", "CloudApiService.ListResources")
                .body("{\"TypeName\":\"" + typeName + "\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract().asString();
    }
}
