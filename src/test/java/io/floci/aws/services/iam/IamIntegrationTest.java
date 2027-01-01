package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsQueryController;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Integration tests for IAM and STS via the Query Protocol (form-encoded POST, XML response).
 * Covers the full HTTP stack through {@link AwsQueryController}
 * → {@link IamQueryHandler} and {@link StsQueryHandler}.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IamIntegrationTest {

    private static final String TRUST_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    private static void createRoleForAssume(String accessKeyId, String roleName) {
        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", roleName)
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static final String POLICY_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private static final String EXPLICIT_DENY_POLICY_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Action\":\"ec2:RunInstances\",\"Resource\":\"*\"}]}";

    private static String createdPolicyArn;

    // =========================================================================
    // STS
    // =========================================================================

    @Test
    @Order(1)
    void stsGetCallerIdentity() {
        given()
            .formParam("Action", "GetCallerIdentity")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/sts/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.Account", equalTo("000000000000"))
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.Arn",
                    containsString("arn:aws:iam::000000000000:root"));
    }

    @Test
    @Order(2)
    void stsGetCallerIdentityHonoursTwelveDigitAccessKey() {
        given()
            .formParam("Action", "GetCallerIdentity")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=123456789012/20260227/us-east-1/sts/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.UserId", equalTo("123456789012"))
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.Account", equalTo("123456789012"))
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.Arn",
                    equalTo("arn:aws:iam::123456789012:root"));
    }

    @Test
    @Order(3)
    void stsAssumeRole() {
        createRoleForAssume("test", "StsAssumeTestRole");
        given()
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws:iam::000000000000:role/StsAssumeTestRole")
            .formParam("RoleSessionName", "test-session")
            .formParam("DurationSeconds", "3600")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/sts/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId",
                    startsWith("ASIA"))
            .body("AssumeRoleResponse.AssumeRoleResult.Credentials.SecretAccessKey", notNullValue())
            .body("AssumeRoleResponse.AssumeRoleResult.Credentials.SessionToken", notNullValue())
            .body("AssumeRoleResponse.AssumeRoleResult.Credentials.Expiration", notNullValue())
            .body("AssumeRoleResponse.AssumeRoleResult.AssumedRoleUser.Arn",
                    containsString("assumed-role/StsAssumeTestRole/test-session"));
    }

    @Test
    @Order(4)
    void stsAssumeRoleHonoursTwelveDigitAccessKey() {
        createRoleForAssume("123456789012", "TestRole");
        given()
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws:iam::123456789012:role/TestRole")
            .formParam("RoleSessionName", "tenant-session")
            .formParam("DurationSeconds", "3600")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=123456789012/20260227/us-east-1/sts/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AssumeRoleResponse.AssumeRoleResult.AssumedRoleUser.Arn",
                    equalTo("arn:aws:sts::123456789012:assumed-role/TestRole/tenant-session"));
    }

    @Test
    @Order(6)
    void stsAssumeRoleUsesAccountFromRoleArnForCrossAccount() {
        createRoleForAssume("222222222222", "CrossAccountRole");
        given()
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws:iam::222222222222:role/CrossAccountRole")
            .formParam("RoleSessionName", "cross-session")
            .formParam("DurationSeconds", "3600")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=123456789012/20260227/us-east-1/sts/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AssumeRoleResponse.AssumeRoleResult.AssumedRoleUser.Arn",
                    equalTo("arn:aws:sts::222222222222:assumed-role/CrossAccountRole/cross-session"));
    }

    // =========================================================================
    // AWS Managed Policies (seeded at startup)
    // =========================================================================

    @Test
    @Order(5)
    void getManagedPolicy() {
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName",
                    equalTo("AWSLambdaBasicExecutionRole"))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Arn",
                    equalTo("arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"));
    }

    // The standard EKS managed policies the EKS console/SDK and the
    // terraform-aws-modules/eks module attach to cluster and node roles (#1092).
    @ParameterizedTest
    @Order(15)
    @ValueSource(strings = {
            "arn:aws:iam::aws:policy/AmazonEKSClusterPolicy",
            "arn:aws:iam::aws:policy/AmazonEKSServicePolicy",
            "arn:aws:iam::aws:policy/AmazonEKSVPCResourceController",
            "arn:aws:iam::aws:policy/AmazonEKSWorkerNodePolicy",
            "arn:aws:iam::aws:policy/AmazonEKS_CNI_Policy",
    })
    void getEksManagedPolicy(String arn) {
        String expectedName = arn.substring(arn.lastIndexOf('/') + 1);
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn", arn)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName", equalTo(expectedName))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Arn", equalTo(arn));
    }

    @Test
    @Order(16)
    void getSsmManagedInstanceCorePolicy() {
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName",
                    equalTo("AmazonSSMManagedInstanceCore"))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Arn",
                    equalTo("arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"));
    }

    @Test
    @Order(7)
    void getCloudWatchAgentServerPolicy() {
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/CloudWatchAgentServerPolicy")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName",
                    equalTo("CloudWatchAgentServerPolicy"))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Arn",
                    equalTo("arn:aws:iam::aws:policy/CloudWatchAgentServerPolicy"));
    }

    @Test
    @Order(8)
    void getEcrReadOnlyPolicy() {
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryReadOnly")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName",
                    equalTo("AmazonEC2ContainerRegistryReadOnly"))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Arn",
                    equalTo("arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryReadOnly"));
    }

    @Test
    @Order(17)
    void getRdsEnhancedMonitoringPolicy() {
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn",
                    "arn:aws:iam::aws:policy/service-role/AmazonRDSEnhancedMonitoringRole")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName",
                    equalTo("AmazonRDSEnhancedMonitoringRole"))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Arn",
                    equalTo("arn:aws:iam::aws:policy/service-role/AmazonRDSEnhancedMonitoringRole"));
    }

    @Test
    @Order(18)
    void getApiGatewayPushToCloudWatchLogsPolicy() {
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn",
                    "arn:aws:iam::aws:policy/service-role/AmazonAPIGatewayPushToCloudWatchLogs")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName",
                    equalTo("AmazonAPIGatewayPushToCloudWatchLogs"))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Arn",
                    equalTo("arn:aws:iam::aws:policy/service-role/AmazonAPIGatewayPushToCloudWatchLogs"));
    }

    @Test
    @Order(9)
    void stsGetCallerIdentityFallsBackForUnseededFlociAccessKey() {
        given()
            .formParam("Action", "GetCallerIdentity")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=floci/20260227/us-east-1/sts/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.Account", equalTo("000000000000"))
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.Arn",
                    equalTo("arn:aws:iam::000000000000:root"));
    }

    @Test
    @Order(34)
    void simulatePrincipalPolicyEvaluatesIdentityPolicies() {
        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", "simulate-user")
            .formParam("Path", "/")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        String policyArn = given()
            .formParam("Action", "CreatePolicy")
            .formParam("PolicyName", "SimulatePolicy")
            .formParam("Path", "/")
            .formParam("PolicyDocument", POLICY_DOCUMENT)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract()
            .path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");

        String denyPolicyArn = given()
            .formParam("Action", "CreatePolicy")
            .formParam("PolicyName", "SimulateExplicitDenyPolicy")
            .formParam("Path", "/")
            .formParam("PolicyDocument", EXPLICIT_DENY_POLICY_DOCUMENT)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract()
            .path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");

        given()
            .formParam("Action", "AttachUserPolicy")
            .formParam("UserName", "simulate-user")
            .formParam("PolicyArn", policyArn)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "AttachUserPolicy")
            .formParam("UserName", "simulate-user")
            .formParam("PolicyArn", denyPolicyArn)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "SimulatePrincipalPolicy")
            .formParam("PolicySourceArn", "arn:aws:iam::000000000000:user/simulate-user")
            .formParam("ActionNames.member.1", "s3:GetObject")
            .formParam("ActionNames.member.2", "ec2:RunInstances")
            .formParam("ActionNames.member.3", "ssm:GetParameter")
            .formParam("ResourceArns.member.1", "*")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("SimulatePrincipalPolicyResponse.SimulatePrincipalPolicyResult.EvaluationResults.member.find { it.EvalActionName == 's3:GetObject' }.EvalDecision",
                    equalTo("allowed"))
            .body("SimulatePrincipalPolicyResponse.SimulatePrincipalPolicyResult.EvaluationResults.member.find { it.EvalActionName == 'ec2:RunInstances' }.EvalDecision",
                    equalTo("explicitDeny"))
            .body("SimulatePrincipalPolicyResponse.SimulatePrincipalPolicyResult.EvaluationResults.member.find { it.EvalActionName == 'ssm:GetParameter' }.EvalDecision",
                    equalTo("implicitDeny"));
    }

    @Test
    @Order(36)
    void simulateCustomPolicyEvaluatesProvidedDocuments() {
        given()
            .formParam("Action", "SimulateCustomPolicy")
            .formParam("PolicyInputList.member.1", POLICY_DOCUMENT)
            .formParam("PolicyInputList.member.2", EXPLICIT_DENY_POLICY_DOCUMENT)
            .formParam("ActionNames.member.1", "s3:GetObject")
            .formParam("ActionNames.member.2", "ec2:RunInstances")
            .formParam("ActionNames.member.3", "ssm:GetParameter")
            .formParam("ResourceArns.member.1", "*")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("SimulateCustomPolicyResponse.SimulateCustomPolicyResult.EvaluationResults.member.find { it.EvalActionName == 's3:GetObject' }.EvalDecision",
                    equalTo("allowed"))
            .body("SimulateCustomPolicyResponse.SimulateCustomPolicyResult.EvaluationResults.member.find { it.EvalActionName == 'ec2:RunInstances' }.EvalDecision",
                    equalTo("explicitDeny"))
            .body("SimulateCustomPolicyResponse.SimulateCustomPolicyResult.EvaluationResults.member.find { it.EvalActionName == 'ssm:GetParameter' }.EvalDecision",
                    equalTo("implicitDeny"));
    }

    @ParameterizedTest
    @CsvSource({
            "ForAllValues:StringLike, allowed",
            "ForAllValues:StringNotLike, allowed",
            "ForAnyValue:StringLike, implicitDeny",
            "ForAnyValue:StringNotLike, implicitDeny"
    })
    void simulateCustomPolicyUsesSetOperatorSemanticsForMissingKeys(String operator, String decision) {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                   "Condition":{"%s":{"dynamodb:LeadingKeys":["USER_alice*"]}}}
                ]}""".formatted(operator);
        given()
            .formParam("Action", "SimulateCustomPolicy")
            .formParam("PolicyInputList.member.1", policy)
            .formParam("ActionNames.member.1", "dynamodb:GetItem")
            .formParam("ResourceArns.member.1", "*")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then().statusCode(200)
            .body("SimulateCustomPolicyResponse.SimulateCustomPolicyResult.EvaluationResults.member.EvalDecision",
                    equalTo(decision));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ForAllValues:StringTypoIfExists", "ForAnyValue:StringTypoIfExists",
            "StringTypoIfExists", "ForAllValues:Null", "ForAnyValue:Null", "NullIfExists",
            "ForAllValues:NullIfExists", "ForAnyValue:NullIfExists"})
    void simulateCustomPolicyRejectsUnsupportedMissingKeyShortcuts(String operator) {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                   "Condition":{"%s":{"dynamodb:LeadingKeys":["true"]}}}
                ]}""".formatted(operator);
        given()
            .formParam("Action", "SimulateCustomPolicy")
            .formParam("PolicyInputList.member.1", policy)
            .formParam("ActionNames.member.1", "dynamodb:GetItem")
            .formParam("ResourceArns.member.1", "*")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then().statusCode(200)
            .body("SimulateCustomPolicyResponse.SimulateCustomPolicyResult.EvaluationResults.member.EvalDecision",
                    equalTo("implicitDeny"));
    }

    @Test
    @Order(37)
    void simulateCustomPolicyAppliesPermissionsBoundary() {
        given()
            .formParam("Action", "SimulateCustomPolicy")
            .formParam("PolicyInputList.member.1", POLICY_DOCUMENT)
            .formParam("PermissionsBoundaryPolicyInputList.member.1", EXPLICIT_DENY_POLICY_DOCUMENT)
            .formParam("ActionNames.member.1", "s3:GetObject")
            .formParam("ResourceArns.member.1", "*")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            // The identity policy allows s3:GetObject, but the boundary policy (denying only
            // ec2:RunInstances) has no explicit allow for it, so the boundary intersection denies.
            .body("SimulateCustomPolicyResponse.SimulateCustomPolicyResult.EvaluationResults.member.find { it.EvalActionName == 's3:GetObject' }.EvalDecision",
                    equalTo("implicitDeny"));
    }

    @Test
    @Order(38)
    void simulateCustomPolicyWithoutPolicyInputListReturnsValidationError() {
        given()
            .formParam("Action", "SimulateCustomPolicy")
            .formParam("ActionNames.member.1", "s3:GetObject")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    @Test
    @Order(39)
    void getContextKeysForCustomPolicyReturnsKeysFromEveryDocumentIncludingRepeats() {
        String conditionPolicyA = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:PrincipalArn\":\"arn:aws:iam::111111111111:user/a\"}}}]}";
        String conditionPolicyB = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:PutObject\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:PrincipalArn\":\"arn:aws:iam::111111111111:user/a\","
                + "\"s3:VersionId\":\"abc\"}}}]}";

        given()
            .formParam("Action", "GetContextKeysForCustomPolicy")
            .formParam("PolicyInputList.member.1", conditionPolicyA)
            .formParam("PolicyInputList.member.2", conditionPolicyB)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            // Not sorted and not de-duplicated, matching AWS's own documented example response
            // for this method's sibling, which repeats a key referenced by more than one policy.
            .body("GetContextKeysForCustomPolicyResponse.GetContextKeysForCustomPolicyResult.ContextKeyNames.member",
                    contains("aws:PrincipalArn", "aws:PrincipalArn", "s3:VersionId"));
    }

    // AWS's own primary documented example for GetContextKeysForCustomPolicy: a ${...} policy
    // variable inside a Resource ARN is reported as a referenced context key, alongside the
    // key from a Condition operator in the same statement.
    @Test
    @Order(43)
    void getContextKeysForCustomPolicyIncludesPolicyVariablesFromResourcePatterns() {
        String policyWithResourceVariable = "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"Allow\","
                + "\"Action\":\"dynamodb:*\","
                + "\"Resource\":\"arn:aws:dynamodb:us-east-2:123456789012:table/${aws:username}\","
                + "\"Condition\":{\"DateGreaterThan\":{\"aws:CurrentTime\":\"2015-08-16T12:00:00Z\"}}}}";

        given()
            .formParam("Action", "GetContextKeysForCustomPolicy")
            .formParam("PolicyInputList.member.1", policyWithResourceVariable)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetContextKeysForCustomPolicyResponse.GetContextKeysForCustomPolicyResult.ContextKeyNames.member",
                    contains("aws:CurrentTime", "aws:username"));
    }

    /**
     * {@code PolicySourceArn} is {@code arnType}, min 20, and the simulator used to resolve the
     * entity out of whatever followed the last slash, so a value far too short to be an ARN
     * simulated against a user named after its tail. IAM answers that minimum with a
     * {@code ValidationError} naming the length, which is what both principal readers answer now.
     *
     * <p>What AWS answers for a value that clears 20 characters and parses as no ARN is
     * {@link #aPolicySourceArnThatParsesAsNoArnIsInvalidInput} below, captured since.
     */
    @Test
    @Order(88)
    void aPolicySourceArnUnderItsDeclaredLengthIsAValidationError() {
        // Both operations write the value beside the member, as AWS's evaluation suite records them doing.
        String expected = "1 validation error detected: Value '%s' at 'policySourceArn' failed to "
                + "satisfy constraint: Member must have length greater than or equal to 20";

        given()
            .formParam("Action", "SimulatePrincipalPolicy")
            .formParam("PolicySourceArn", ":user/bob")
            .formParam("ActionNames.member.1", "s3:GetObject")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo(expected.formatted(":user/bob")));

        given()
            .formParam("Action", "GetContextKeysForPrincipalPolicy")
            .formParam("PolicySourceArn", ":role/admin")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo(expected.formatted(":role/admin")));
    }

    /**
     * The other half of the member, captured from a real account: a value long enough to clear
     * {@code arnType}'s minimum and malformed enough to parse as no ARN answers
     * {@code InvalidInput} quoting it, where the simulator used to resolve the user its tail
     * named. The length violation above is read first, since the shape runs before the operation.
     */
    @Test
    @Order(89)
    void aPolicySourceArnThatParsesAsNoArnIsInvalidInput() {
        String malformed = "arn:aws:iam:user/simulate-user";

        given()
            .formParam("Action", "SimulatePrincipalPolicy")
            .formParam("PolicySourceArn", malformed)
            .formParam("ActionNames.member.1", "s3:GetObject")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidInput"))
            .body("ErrorResponse.Error.Type", equalTo("Sender"))
            .body("ErrorResponse.Error.Message",
                    equalTo("Invalid ARN provided in the request: " + malformed));

        given()
            .formParam("Action", "GetContextKeysForPrincipalPolicy")
            .formParam("PolicySourceArn", malformed)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidInput"))
            .body("ErrorResponse.Error.Message",
                    equalTo("Invalid ARN provided in the request: " + malformed));
    }

    @Test
    @Order(41)
    void getContextKeysForPrincipalPolicyMergesAttachedAndExtraPolicies() {
        String extraConditionPolicy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"dynamodb:GetItem\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"dynamodb:LeadingKeys\":\"USER_alice\"}}}]}";

        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", "context-keys-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "PutUserPolicy")
            .formParam("UserName", "context-keys-user")
            .formParam("PolicyName", "inline-with-condition")
            .formParam("PolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                    + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\","
                    + "\"Condition\":{\"StringEquals\":{\"aws:PrincipalArn\":\"arn:aws:iam::111111111111:user/a\"}}}]}")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // No extra PolicyInputList: only the attached policy's key comes back.
        given()
            .formParam("Action", "GetContextKeysForPrincipalPolicy")
            .formParam("PolicySourceArn", "arn:aws:iam::000000000000:user/context-keys-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            // A single-element XML list decodes as a bare string rather than a list.
            .body("GetContextKeysForPrincipalPolicyResponse.GetContextKeysForPrincipalPolicyResult.ContextKeyNames.member",
                    equalTo("aws:PrincipalArn"));

        // With an extra PolicyInputList document, both keys come back, merged.
        given()
            .formParam("Action", "GetContextKeysForPrincipalPolicy")
            .formParam("PolicySourceArn", "arn:aws:iam::000000000000:user/context-keys-user")
            .formParam("PolicyInputList.member.1", extraConditionPolicy)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetContextKeysForPrincipalPolicyResponse.GetContextKeysForPrincipalPolicyResult.ContextKeyNames.member",
                    contains("aws:PrincipalArn", "dynamodb:LeadingKeys"));
    }

    @Test
    @Order(42)
    void getContextKeysForPrincipalPolicyOfUnknownUserReturnsNoSuchEntity() {
        given()
            .formParam("Action", "GetContextKeysForPrincipalPolicy")
            .formParam("PolicySourceArn", "arn:aws:iam::000000000000:user/no-such-context-keys-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(35)
    void attachManagedPolicyToRole() {
        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "ManagedPolicyTestRole")
            .formParam("Path", "/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "AttachRolePolicy")
            .formParam("RoleName", "ManagedPolicyTestRole")
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    // =========================================================================
    // Users
    // =========================================================================

    @Test
    @Order(50)
    void listMfaDevicesRejectsAnUnknownUser() {
        given()
            .formParam("Action", "ListMFADevices")
            .formParam("UserName", "no-such-mfa-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .contentType("application/xml")
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(51)
    void getAccessKeyLastUsedReturnsNeverUsedShape() {
        given()
            .formParam("Action", "GetAccessKeyLastUsed")
            .formParam("AccessKeyId", "AKIAIOSFODNN7EXAMPLE")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("GetAccessKeyLastUsedResponse.GetAccessKeyLastUsedResult"
                    + ".AccessKeyLastUsed.ServiceName", equalTo("N/A"))
            .body(not(containsString("<UserName>")));
    }

    @Test
    @Order(49)
    void getAccessKeyLastUsedReturnsOwningUserName() {
        // Terraform's aws_iam_access_key import resolves the owner from this field.
        createUser("last-used-owner");
        String keyId = createAccessKeyFor("last-used-owner");
        given()
            .formParam("Action", "GetAccessKeyLastUsed")
            .formParam("AccessKeyId", keyId)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetAccessKeyLastUsedResponse.GetAccessKeyLastUsedResult.UserName",
                    equalTo("last-used-owner"))
            .body("GetAccessKeyLastUsedResponse.GetAccessKeyLastUsedResult"
                    + ".AccessKeyLastUsed.Region", equalTo("N/A"));
    }

    @Test
    @Order(52)
    void getLoginProfileReturnsNoSuchEntity() {
        given()
            .formParam("Action", "GetLoginProfile")
            .formParam("UserName", "any-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .contentType("application/xml")
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(53)
    void listSamlProvidersReturnsWireCompatibleResult() {
        given()
            .formParam("Action", "ListSAMLProviders")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("ListSAMLProvidersResponse.ListSAMLProvidersResult.SAMLProviderList", notNullValue());
    }

    @Test
    @Order(54)
    void getSamlProviderDoesNotCrossAccountBoundaries() {
        String providerName = "cross-account-saml-" + System.nanoTime();
        String metadata = SamlMetadata.forEntity("https://idp.example.test/" + providerName);
        String ownerAuth = "AWS4-HMAC-SHA256 Credential=111111111111/20260227/us-east-1/iam/aws4_request";
        String otherAccountAuth = "AWS4-HMAC-SHA256 Credential=222222222222/20260227/us-east-1/iam/aws4_request";
        given().formParam("Action", "CreateSAMLProvider").formParam("Name", providerName)
                .formParam("SAMLMetadataDocument", metadata).header("Authorization", ownerAuth)
                .when().post("/").then().statusCode(200);

        given().formParam("Action", "GetSAMLProvider")
                .formParam("SAMLProviderArn", "arn:aws:iam::111111111111:saml-provider/" + providerName)
                .header("Authorization", otherAccountAuth)
                .when().post("/").then().statusCode(404).body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(55)
    void listOpenIdConnectProvidersReturnsEmptyList() {
        given()
            .formParam("Action", "ListOpenIDConnectProviders")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("ListOpenIDConnectProvidersResponse.ListOpenIDConnectProvidersResult"
                    + ".OpenIDConnectProviderList", isEmptyOrNullString());
    }

    @Test
    @Order(55)
    void listServerCertificatesReturnsEmptyPaginatedList() {
        given()
            .formParam("Action", "ListServerCertificates")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("ListServerCertificatesResponse.ListServerCertificatesResult.IsTruncated", equalTo("false"));
    }

    @Test
    @Order(10)
    void createUser() {
        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", "test-user")
            .formParam("Path", "/")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("CreateUserResponse.CreateUserResult.User.UserName", equalTo("test-user"))
            .body("CreateUserResponse.CreateUserResult.User.Path", equalTo("/"))
            .body("CreateUserResponse.CreateUserResult.User.UserId", startsWith("AIDA"))
            .body("CreateUserResponse.CreateUserResult.User.Arn",
                    equalTo("arn:aws:iam::000000000000:user/test-user"));
    }

    @Test
    @Order(11)
    void createUserDuplicateReturns409() {
        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", "test-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(409);
    }

    @Test
    @Order(12)
    void getUser() {
        given()
            .formParam("Action", "GetUser")
            .formParam("UserName", "test-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetUserResponse.GetUserResult.User.UserName", equalTo("test-user"));
    }

    @Test
    @Order(13)
    void listUsers() {
        given()
            .formParam("Action", "ListUsers")
            .formParam("MaxItems", 1000)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ListUsersResponse.ListUsersResult.Users.member.find { it.UserName == 'test-user' }.UserName",
                    equalTo("test-user"));
    }

    @Test
    @Order(14)
    void tagAndListUserTags() {
        given()
            .formParam("Action", "TagUser")
            .formParam("UserName", "test-user")
            .formParam("Tags.member.1.Key", "env")
            .formParam("Tags.member.1.Value", "test")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "ListUserTags")
            .formParam("UserName", "test-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ListUserTagsResponse.ListUserTagsResult.Tags.member.Key", equalTo("env"));
    }

    // =========================================================================
    // Roles
    // =========================================================================

    @Test
    @Order(20)
    void createRole() {
        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "TestRole")
            .formParam("Path", "/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .formParam("Description", "Integration test role")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateRoleResponse.CreateRoleResult.Role.RoleName", equalTo("TestRole"))
            .body("CreateRoleResponse.CreateRoleResult.Role.RoleId", startsWith("AROA"))
            .body("CreateRoleResponse.CreateRoleResult.Role.Arn",
                    equalTo("arn:aws:iam::000000000000:role/TestRole"))
            .body("CreateRoleResponse.CreateRoleResult.Role.Description", equalTo("Integration test role"));
    }

    @Test
    @Order(21)
    void getRole() {
        given()
            .formParam("Action", "GetRole")
            .formParam("RoleName", "TestRole")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetRoleResponse.GetRoleResult.Role.RoleName", equalTo("TestRole"));
    }

    @Test
    @Order(22)
    void listRoles() {
        given()
            .formParam("Action", "ListRoles")
            .formParam("MaxItems", 1000)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ListRolesResponse.ListRolesResult.Roles.member.find { it.RoleName == 'TestRole' }.RoleName",
                    equalTo("TestRole"));
    }

    @Test
    @Order(23)
    void iamCreateRoleHonoursTwelveDigitAccessKey() {
        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "TenantRole")
            .formParam("Path", "/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=123456789012/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateRoleResponse.CreateRoleResult.Role.RoleName", equalTo("TenantRole"))
            .body("CreateRoleResponse.CreateRoleResult.Role.Arn",
                    equalTo("arn:aws:iam::123456789012:role/TenantRole"));
    }

    @Test
    @Order(24)
    void iamGetRoleHonoursTwelveDigitAccessKey() {
        given()
            .formParam("Action", "GetRole")
            .formParam("RoleName", "TenantRole")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=123456789012/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetRoleResponse.GetRoleResult.Role.RoleName", equalTo("TenantRole"))
            .body("GetRoleResponse.GetRoleResult.Role.Arn",
                    equalTo("arn:aws:iam::123456789012:role/TenantRole"));
    }

    // =========================================================================
    // Managed Policies
    // =========================================================================

    @Test
    @Order(30)
    void createPolicy() {
        createdPolicyArn = given()
            .formParam("Action", "CreatePolicy")
            .formParam("PolicyName", "TestPolicy")
            .formParam("Path", "/")
            .formParam("PolicyDocument", POLICY_DOCUMENT)
            .formParam("Description", "Test managed policy")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreatePolicyResponse.CreatePolicyResult.Policy.PolicyName", equalTo("TestPolicy"))
            .body("CreatePolicyResponse.CreatePolicyResult.Policy.PolicyId", startsWith("ANPA"))
            .body("CreatePolicyResponse.CreatePolicyResult.Policy.DefaultVersionId", equalTo("v1"))
            .body("CreatePolicyResponse.CreatePolicyResult.Policy.Description", equalTo("Test managed policy"))
        .extract()
            .path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
    }

    @Test
    @Order(31)
    void getPolicy() {
        given()
            .formParam("Action", "GetPolicy")
            .formParam("PolicyArn", createdPolicyArn)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetPolicyResponse.GetPolicyResult.Policy.PolicyName", equalTo("TestPolicy"))
            .body("GetPolicyResponse.GetPolicyResult.Policy.Description", equalTo("Test managed policy"));
    }

    @Test
    @Order(32)
    void attachRolePolicyAndList() {
        given()
            .formParam("Action", "AttachRolePolicy")
            .formParam("RoleName", "TestRole")
            .formParam("PolicyArn", createdPolicyArn)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "ListAttachedRolePolicies")
            .formParam("RoleName", "TestRole")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ListAttachedRolePoliciesResponse.ListAttachedRolePoliciesResult.AttachedPolicies.member.PolicyName",
                    equalTo("TestPolicy"));
    }

    @Test
    @Order(33)
    void putAndGetRoleInlinePolicy() {
        given()
            .formParam("Action", "PutRolePolicy")
            .formParam("RoleName", "TestRole")
            .formParam("PolicyName", "inline-logging")
            .formParam("PolicyDocument", EMPTY_POLICY_DOCUMENT)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "GetRolePolicy")
            .formParam("RoleName", "TestRole")
            .formParam("PolicyName", "inline-logging")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetRolePolicyResponse.GetRolePolicyResult.PolicyName", equalTo("inline-logging"));
    }

    // =========================================================================
    // Access Keys
    // =========================================================================

    private static void createUser(String userName) {
        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", userName)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static String createAccessKeyFor(String userName) {
        return given()
            .formParam("Action", "CreateAccessKey")
            .formParam("UserName", userName)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
        .extract()
            .path("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId");
    }

    @Test
    @Order(56)
    void listAccessKeysWithoutUserNameResolvesCaller() {
        // UserName is optional per the IAM model: it defaults to the owner of the access
        // key that signed the request (issue #1753: this path used to leak a JSON 500).
        createUser("caller-list-user");
        String keyId = createAccessKeyFor("caller-list-user");

        given()
            .formParam("Action", "ListAccessKeys")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=" + keyId + "/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .body("ListAccessKeysResponse.ListAccessKeysResult.AccessKeyMetadata.member.UserName",
                    equalTo("caller-list-user"));
    }

    @Test
    @Order(57)
    void listAccessKeysWithoutUserNameUnknownKeyReturnsNoSuchEntityXml() {
        // The conventional 'test' key owns no IAM user: moto parity is the documented
        // NoSuchEntity XML error, never a JSON body on the Query wire.
        given()
            .formParam("Action", "ListAccessKeys")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .contentType(containsString("xml"))
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"))
            .body("ErrorResponse.Error.Message", containsString("test"));
    }

    @Test
    @Order(58)
    void getUserWithoutUserNameResolvesCaller() {
        createUser("caller-get-user");
        String keyId = createAccessKeyFor("caller-get-user");

        given()
            .formParam("Action", "GetUser")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=" + keyId + "/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetUserResponse.GetUserResult.User.UserName", equalTo("caller-get-user"));
    }

    @Test
    @Order(59)
    void deleteAccessKeyWithoutUserNameResolvesOwner() {
        createUser("caller-del-user");
        String keyId = createAccessKeyFor("caller-del-user");

        given()
            .formParam("Action", "DeleteAccessKey")
            .formParam("AccessKeyId", keyId)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=" + keyId + "/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("DeleteAccessKeyResponse"));
    }

    @Test
    @Order(40)
    void createAndListAccessKeys() {
        given()
            .formParam("Action", "CreateAccessKey")
            .formParam("UserName", "test-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId",
                    startsWith("AKIA"))
            .body("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.SecretAccessKey",
                    notNullValue())
            .body("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.Status",
                    equalTo("Active"));

        given()
            .formParam("Action", "ListAccessKeys")
            .formParam("UserName", "test-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ListAccessKeysResponse.ListAccessKeysResult.AccessKeyMetadata.member.UserName",
                    equalTo("test-user"));
    }

    // =========================================================================
    // Groups
    // =========================================================================

    @Test
    @Order(50)
    void createGroupAndAddUser() {
        given()
            .formParam("Action", "CreateGroup")
            .formParam("GroupName", "test-group")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateGroupResponse.CreateGroupResult.Group.GroupName", equalTo("test-group"))
            .body("CreateGroupResponse.CreateGroupResult.Group.GroupId", startsWith("AGPA"));

        given()
            .formParam("Action", "AddUserToGroup")
            .formParam("GroupName", "test-group")
            .formParam("UserName", "test-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "GetGroup")
            .formParam("GroupName", "test-group")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetGroupResponse.GetGroupResult.Group.GroupName", equalTo("test-group"))
            .body("GetGroupResponse.GetGroupResult.Users.member.UserName",
                    equalTo("test-user"));
    }

    // =========================================================================
    // Instance Profiles
    // =========================================================================

    @Test
    @Order(60)
    void createInstanceProfileAndAddRole() {
        // Detach policy from role first so we can test cleanly
        given()
            .formParam("Action", "CreateInstanceProfile")
            .formParam("InstanceProfileName", "test-profile")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateInstanceProfileResponse.CreateInstanceProfileResult.InstanceProfile.InstanceProfileName",
                    equalTo("test-profile"))
            .body("CreateInstanceProfileResponse.CreateInstanceProfileResult.InstanceProfile.InstanceProfileId",
                    startsWith("AIPA"));

        given()
            .formParam("Action", "AddRoleToInstanceProfile")
            .formParam("InstanceProfileName", "test-profile")
            .formParam("RoleName", "TestRole")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "GetInstanceProfile")
            .formParam("InstanceProfileName", "test-profile")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetInstanceProfileResponse.GetInstanceProfileResult.InstanceProfile.InstanceProfileName",
                    equalTo("test-profile"))
            .body("GetInstanceProfileResponse.GetInstanceProfileResult.InstanceProfile.Roles.member.RoleName",
                    equalTo("TestRole"));
    }

    // =========================================================================
    // Error cases
    // =========================================================================

    @Test
    @Order(70)
    void getUserNotFoundReturns404() {
        given()
            .formParam("Action", "GetUser")
            .formParam("UserName", "nonexistent-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(71)
    void getRoleNotFoundReturns404() {
        given()
            .formParam("Action", "GetRole")
            .formParam("RoleName", "nonexistent-role")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(72)
    void unsupportedIamActionReturns400() {
        given()
            .formParam("Action", "UnknownIamAction")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("UnsupportedOperation"));
    }

    @Test
    @Order(73)
    void getUserWithoutUserNameOnAnUnsignedRequestDoesNotLeakNull() {
        // No Authorization header means no access key to resolve the caller from. The action
        // still routes to IAM by name, so the error must read as a sentence rather than
        // interpolating a null key id onto the wire.
        given()
            .formParam("Action", "GetUser")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .contentType(containsString("xml"))
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"))
            .body("ErrorResponse.Error.Message", not(containsString("null")));
    }

    @Test
    @Order(74)
    void listPoliciesOmitsDescription() {
        // AWS's own Policy model documents this explicitly: Description "is included in the
        // response to the GetPolicy operation. It is not included in the response to the
        // ListPolicies operation." Unlike GetPolicy/CreatePolicy (which do include it), no
        // member returned by ListPolicies should ever carry a Description element — checking
        // the raw response for the tag at all, rather than a specific policy's value, is what
        // actually pins the shared-helper regression this guards against: folding the element
        // back into policyXml() unconditionally would reintroduce it for every member, not just
        // the one this test happens to create.
        given()
            .formParam("Action", "CreatePolicy")
            .formParam("PolicyName", "ListPoliciesOmitCheckPolicy")
            .formParam("Path", "/")
            .formParam("PolicyDocument", POLICY_DOCUMENT)
            .formParam("Description", "Should not appear in ListPolicies")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Asserting only the negative would pass vacuously if ListPolicies ever returned no
        // members at all (a pagination bug, a scope-filter regression); the positive assertion
        // proves the created policy is actually present before the absence check means anything.
        // Matching the element itself, not the bare word "Description", also avoids colliding
        // with a future policy name/path containing that substring.
        given()
            .formParam("Action", "ListPolicies")
            .formParam("Scope", "Local")
            .formParam("MaxItems", 1000)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("ListPoliciesOmitCheckPolicy"))
            .body(not(containsString("<Description>")));
    }

    @Test
    void simulatePrincipalPolicyReadsEveryContextKeyValue() {
        // A ForAnyValue: condition is satisfied only by the SECOND supplied context value,
        // so a handler that reads only ContextKeyValues.member.1 returns implicitDeny.
        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", "multi-context-user")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260904/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "PutUserPolicy")
            .formParam("UserName", "multi-context-user")
            .formParam("PolicyName", "AllowAliceLeadingKeys")
            .formParam("PolicyDocument", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                   "Condition":{"ForAnyValue:StringEquals":{"dynamodb:LeadingKeys":["USER_alice"]}}}
                ]}""")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260904/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "SimulatePrincipalPolicy")
            .formParam("PolicySourceArn", "arn:aws:iam::000000000000:user/multi-context-user")
            .formParam("ActionNames.member.1", "dynamodb:GetItem")
            .formParam("ResourceArns.member.1", "*")
            .formParam("ContextEntries.member.1.ContextKeyName", "dynamodb:LeadingKeys")
            .formParam("ContextEntries.member.1.ContextKeyValues.member.1", "USER_bob")
            .formParam("ContextEntries.member.1.ContextKeyValues.member.2", "USER_alice")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260904/us-east-1/iam/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("SimulatePrincipalPolicyResponse.SimulatePrincipalPolicyResult.EvaluationResults"
                            + ".member.find { it.EvalActionName == 'dynamodb:GetItem' }.EvalDecision",
                    equalTo("allowed"));
    }

    // =========================================================================
    // PermissionsBoundary round-trip (CreateRole/CreateUser accept it; Get* return it; List* don't)
    // =========================================================================

    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261001/us-east-1/iam/aws4_request";

    private static String createBoundaryPolicy(String name) {
        return given()
            .formParam("Action", "CreatePolicy")
            .formParam("PolicyName", name)
            .formParam("PolicyDocument", POLICY_DOCUMENT)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
    }

    @Test
    @Order(80)
    void createRoleWithPermissionsBoundaryIsReturnedByGetRole() {
        String boundary = createBoundaryPolicy("pb-create-role-boundary");
        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "pb-create-role")
            .formParam("Path", "/pb-list/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .formParam("PermissionsBoundary", boundary)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("CreateRoleResponse.CreateRoleResult.Role.PermissionsBoundary.PermissionsBoundaryArn",
                    equalTo(boundary));

        given()
            .formParam("Action", "GetRole")
            .formParam("RoleName", "pb-create-role")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("GetRoleResponse.GetRoleResult.Role.PermissionsBoundary.PermissionsBoundaryArn",
                    equalTo(boundary))
            .body("GetRoleResponse.GetRoleResult.Role.PermissionsBoundary.PermissionsBoundaryType",
                    equalTo("Policy"));
    }

    @Test
    @Order(81)
    void putRolePermissionsBoundaryIsReturnedByGetRole() {
        String boundary = createBoundaryPolicy("pb-put-role-boundary");
        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "pb-put-role")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then().statusCode(200);

        given()
            .formParam("Action", "PutRolePermissionsBoundary")
            .formParam("RoleName", "pb-put-role")
            .formParam("PermissionsBoundary", boundary)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then().statusCode(200);

        given()
            .formParam("Action", "GetRole")
            .formParam("RoleName", "pb-put-role")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("GetRoleResponse.GetRoleResult.Role.PermissionsBoundary.PermissionsBoundaryArn",
                    equalTo(boundary));
    }

    @Test
    @Order(82)
    void createUserWithPermissionsBoundaryIsReturnedByGetUser() {
        String boundary = createBoundaryPolicy("pb-create-user-boundary");
        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", "pb-create-user")
            .formParam("Path", "/pb-list/")
            .formParam("PermissionsBoundary", boundary)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("CreateUserResponse.CreateUserResult.User.PermissionsBoundary.PermissionsBoundaryArn",
                    equalTo(boundary));

        given()
            .formParam("Action", "GetUser")
            .formParam("UserName", "pb-create-user")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("GetUserResponse.GetUserResult.User.PermissionsBoundary.PermissionsBoundaryArn",
                    equalTo(boundary));
    }

    @Test
    @Order(83)
    void putUserPermissionsBoundaryIsReturnedByGetUser() {
        String boundary = createBoundaryPolicy("pb-put-user-boundary");
        given()
            .formParam("Action", "CreateUser")
            .formParam("UserName", "pb-put-user")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then().statusCode(200);

        given()
            .formParam("Action", "PutUserPermissionsBoundary")
            .formParam("UserName", "pb-put-user")
            .formParam("PermissionsBoundary", boundary)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then().statusCode(200);

        given()
            .formParam("Action", "GetUser")
            .formParam("UserName", "pb-put-user")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("GetUserResponse.GetUserResult.User.PermissionsBoundary.PermissionsBoundaryArn",
                    equalTo(boundary));
    }

    @Test
    @Order(84)
    void listRolesAndListUsersOmitPermissionsBoundary() {
        // Orders 80 and 82 created a bounded role and user under /pb-list/. ListRoles and
        // ListUsers document that they do not return PermissionsBoundary.
        given()
            .formParam("Action", "ListRoles")
            .formParam("PathPrefix", "/pb-list/")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("ListRolesResponse.ListRolesResult.Roles.member.RoleName", equalTo("pb-create-role"))
            .body(not(containsString("PermissionsBoundary")));

        given()
            .formParam("Action", "ListUsers")
            .formParam("PathPrefix", "/pb-list/")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200)
            .body("ListUsersResponse.ListUsersResult.Users.member.UserName", equalTo("pb-create-user"))
            .body(not(containsString("PermissionsBoundary")));
    }

    @Test
    @Order(85)
    void createRoleWithUnknownPermissionsBoundaryCreatesNothing() {
        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "pb-bad-role")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .formParam("PermissionsBoundary", "arn:aws:iam::000000000000:policy/pb-does-not-exist")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(404)
            .body(containsString("NoSuchEntity"));

        given()
            .formParam("Action", "GetRole")
            .formParam("RoleName", "pb-bad-role")
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(404);
    }

    @Test
    @Order(86)
    void createRoleRejectsANameOutsideTheRoleNamePattern() {
        // AWS's evaluation suite records CreateRole answering a name outside the pattern in IAM's own sentence.
        String pattern = "The specified value for roleName is invalid. It must contain only alphanumeric characters"
                + " and/or the following: +=,.@_-";
        Map<String, String> constraints = Map.of(
                "aws:ec2-instance", pattern,
                "bad/name", pattern,
                "x".repeat(65), "1 validation error detected: Value at 'roleName' failed to satisfy constraint:"
                        + " Member must have length less than or equal to 64");
        for (Map.Entry<String, String> entry : constraints.entrySet()) {
            String name = entry.getKey();
            given()
                .formParam("Action", "CreateRole")
                .formParam("RoleName", name)
                .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
                .header("Authorization", IAM_AUTH)
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo(entry.getValue()));

            given()
                .formParam("Action", "GetRole")
                .formParam("RoleName", name)
                .header("Authorization", IAM_AUTH)
            .when().post("/").then()
                .statusCode(400);

            given()
                .formParam("Action", "ListRoles")
                .formParam("MaxItems", 1000)
                .header("Authorization", IAM_AUTH)
            .when().post("/").then()
                .statusCode(200)
                .body("ListRolesResponse.ListRolesResult.Roles.member.RoleName.flatten()",
                        not(hasItem(name)));
        }

        given()
            .formParam("Action", "CreateRole")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value at"
                    + " 'roleName' failed to satisfy constraint: Member must not be null"));

        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo(pattern));

        given()
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "Ok_+=,.@-" + "x".repeat(55))
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .header("Authorization", IAM_AUTH)
        .when().post("/").then()
            .statusCode(200);
    }

    @Test
    @Order(87)
    void roleActionsRejectANameOutsideTheRoleNamePattern() {
        String name = "aws:ec2-instance";
        String message = "1 validation error detected: Value at 'roleName' failed to satisfy"
                + " constraint: Member must satisfy regular expression pattern: [\\w+=,.@-]+";
        // AWS's evaluation suite records these operations answering the name in IAM's own sentence; the others
        // answer the pattern the model declares.
        String sentence = "The specified value for roleName is invalid. It must contain only alphanumeric characters"
                + " and/or the following: +=,.@_-";
        Set<String> answeredInTheSentence = Set.of("GetRole", "AttachRolePolicy", "GetRolePolicy", "ListRolePolicies",
                "ListAttachedRolePolicies", "DeleteRolePermissionsBoundary", "AddRoleToInstanceProfile");
        Map<String, Map<String, String>> actions = new LinkedHashMap<>();
        actions.put("GetRole", Map.of());
        actions.put("DeleteRole", Map.of());
        actions.put("UpdateRole", Map.of());
        actions.put("UpdateAssumeRolePolicy", Map.of("PolicyDocument", TRUST_POLICY));
        actions.put("TagRole", Map.of("Tags.member.1.Key", "k", "Tags.member.1.Value", "v"));
        actions.put("UntagRole", Map.of("TagKeys.member.1", "k"));
        actions.put("ListRoleTags", Map.of());
        actions.put("AttachRolePolicy", Map.of("PolicyArn", "arn:aws:iam::aws:policy/ReadOnlyAccess"));
        actions.put("DetachRolePolicy", Map.of("PolicyArn", "arn:aws:iam::aws:policy/ReadOnlyAccess"));
        actions.put("ListAttachedRolePolicies", Map.of());
        actions.put("PutRolePolicy", Map.of("PolicyName", "p", "PolicyDocument", TRUST_POLICY));
        actions.put("GetRolePolicy", Map.of("PolicyName", "p"));
        actions.put("DeleteRolePolicy", Map.of("PolicyName", "p"));
        actions.put("ListRolePolicies", Map.of());
        actions.put("ListInstanceProfilesForRole", Map.of());
        actions.put("PutRolePermissionsBoundary",
                Map.of("PermissionsBoundary", "arn:aws:iam::aws:policy/ReadOnlyAccess"));
        actions.put("DeleteRolePermissionsBoundary", Map.of());
        actions.put("AddRoleToInstanceProfile", Map.of("InstanceProfileName", "ip"));
        actions.put("RemoveRoleFromInstanceProfile", Map.of("InstanceProfileName", "ip"));
        actions.put("DeleteServiceLinkedRole", Map.of());

        for (Map.Entry<String, Map<String, String>> action : actions.entrySet()) {
            given()
                .formParam("Action", action.getKey())
                .formParam("RoleName", name)
                .formParams(action.getValue())
                .header("Authorization", IAM_AUTH)
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message",
                        equalTo(answeredInTheSentence.contains(action.getKey()) ? sentence : message));
        }
    }
}
