package io.floci.aws.services.iam;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * What STS answers the managed session policies a request names, as AWS's evaluation suite records it: each a
 * {@code ValidationError} answered before anything the request names is looked up but the policies themselves.
 */
@QuarkusTest
class StsPolicyArnRefusalsIntegrationTest {

    private static final String STS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261229/us-east-1/sts/aws4_request";
    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261229/us-east-1/iam/aws4_request";
    private static final String CODE = "ErrorResponse.Error.Code";
    private static final String MESSAGE = "ErrorResponse.Error.Message";
    private static final String ROLE = "arn:aws:iam::000000000000:role/policy-arn-refusals";
    /** What AssumeRole answers an ARN of something else than a managed policy, as AWS's evaluation suite records. */
    static final String NOT_A_POLICY = "At least one ARN in the request is not an IAM Managed Policy ARN.";
    /** And an ARN of no policy. */
    static final String NO_SUCH_POLICY = "At least one Policy ARN in the PolicyArns parameter does not match"
            + " an existing IAM Managed Policy ARN.";
    private static final String OVER_LIMIT = "The limit of ARNs for the PolicyArns parameter was exceeded. 10 ARNs"
            + " can be requested at most in an API request.";
    /** A policy ARN of 2048 characters, the most the member takes, whose name is far longer than a policy's. */
    private static final String UNPARSEABLE = "arn:aws:iam::000000000000:policy/sim2real/"
            + "x".repeat(2048 - "arn:aws:iam::000000000000:policy/sim2real/".length());

    private static RequestSpecification sts(String action) {
        return given().header("Authorization", STS_AUTH).formParam("Action", action);
    }

    private static RequestSpecification withPolicyArns(RequestSpecification request, String... arns) {
        for (int index = 0; index < arns.length; index++) {
            request = request.formParam("PolicyArns.member." + (index + 1) + ".arn", arns[index]);
        }
        return request;
    }

    private static RequestSpecification assumeRole(String... arns) {
        return withPolicyArns(sts("AssumeRole").formParam("RoleArn", ROLE)
                .formParam("RoleSessionName", "refusals"), arns);
    }

    /** A request of a provider that does not exist, refused for it unless refused before. */
    private static RequestSpecification assumeRoleWithSaml(String... arns) {
        return withPolicyArns(sts("AssumeRoleWithSAML").formParam("RoleArn", ROLE)
                .formParam("PrincipalArn", "arn:aws:iam::000000000000:saml-provider/absent")
                .formParam("SAMLAssertion", "PHNhbWxwOlJlc3BvbnNlIC8+"), arns);
    }

    private static String[] awsManaged(int count) {
        String[] arns = new String[count];
        for (int index = 0; index < count; index++) {
            arns[index] = "arn:aws:iam::aws:policy/managed-" + index;
        }
        return arns;
    }

    @Test
    void assumeRoleRefusesAnArnOfNoManagedPolicy() {
        assumeRole("arn:aws:iam::aws:pol")
        .when().post("/").then().statusCode(400)
            .body(CODE, equalTo("ValidationError"))
            .body(MESSAGE, equalTo(NOT_A_POLICY));
    }

    /** No policy's path and name are as long as this one's, so the ARN cannot be parsed, and the message names it. */
    @Test
    void assumeRoleRefusesAPolicyArnNoPolicyCouldHaveNamingIt() {
        assumeRole(UNPARSEABLE)
        .when().post("/").then().statusCode(400)
            .body(CODE, equalTo("ValidationError"))
            .body(MESSAGE, equalTo("PolicyDescriptorType(arn=" + UNPARSEABLE + ") is not a valid ARN"));
    }

    /**
     * One ending in U+0084 passes the character check, as the suite records, and names no policy either: refused
     * once the role, which trusts the caller as the suite's does, allows the session.
     */
    @Test
    void assumeRoleRefusesAnArnOfNoPolicy() {
        String role = "policy-arn-refusals-trusted";
        given().header("Authorization", IAM_AUTH).formParam("Action", "CreateRole").formParam("RoleName", role)
            .formParam("AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":"
                    + "\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
                    + "\"Action\":\"sts:AssumeRole\"}]}")
        .when().post("/").then().statusCode(200);
        try {
            for (String arn : new String[] {"arn:aws:iam::000000000000:policy/absent",
                    "arn:aws:iam::000000000000:policy/absent" + Character.toString(0x84)}) {
                withPolicyArns(sts("AssumeRole").formParam("RoleArn", "arn:aws:iam::000000000000:role/" + role)
                        .formParam("RoleSessionName", "refusals"), arn)
                .when().post("/").then().statusCode(400)
                    .body(CODE, equalTo("ValidationError"))
                    .body(MESSAGE, equalTo(NO_SUCH_POLICY));
            }
        } finally {
            given().header("Authorization", IAM_AUTH).formParam("Action", "DeleteRole").formParam("RoleName", role)
            .when().post("/").then().statusCode(200);
        }
    }

    @Test
    void assumeRoleRefusesMoreArnsThanBotocoreDocuments() {
        assumeRole(awsManaged(11))
        .when().post("/").then().statusCode(400)
            .body(CODE, equalTo("ValidationError"))
            .body(MESSAGE, equalTo(OVER_LIMIT));

        assumeRole("arn:aws:iam::aws:policy/ReadOnlyAccess")
        .when().post("/").then()
            .body(MESSAGE, not(equalTo(OVER_LIMIT)));
    }

    /** The suite records AssumeRoleWithSAML refusing these before it looks for the SAML provider, absent here. */
    @Test
    void assumeRoleWithSamlRefusesAWrongArnBeforeItLooksForTheProvider() {
        assumeRoleWithSaml("arn:aws:iam::000000000000:role/policy")
        .when().post("/").then().statusCode(400)
            .body(CODE, equalTo("ValidationError"))
            .body(MESSAGE, equalTo(NOT_A_POLICY));

        assumeRoleWithSaml(UNPARSEABLE)
        .when().post("/").then().statusCode(400)
            .body(CODE, equalTo("ValidationError"))
            .body(MESSAGE, equalTo("The specified ARN in the PolicyArns parameter is not valid: " + UNPARSEABLE + "."));
    }

    @Test
    void assumeRoleWithWebIdentityRefusesTheEleventhArnBeforeItReadsTheToken() {
        withPolicyArns(sts("AssumeRoleWithWebIdentity").formParam("RoleArn", ROLE)
                .formParam("RoleSessionName", "refusals").formParam("WebIdentityToken", "a.b.c"), awsManaged(11))
        .when().post("/").then().statusCode(400)
            .body(CODE, equalTo("ValidationError"))
            .body(MESSAGE, equalTo(OVER_LIMIT));
    }
}
