package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.iam.StsPolicyArnRefusalsIntegrationTest.NOT_A_POLICY;
import static io.floci.aws.services.iam.StsPolicyArnRefusalsIntegrationTest.NO_SUCH_POLICY;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The managed policies a request for a session names in {@code PolicyArns} restrict that session: "The resulting
 * session's permissions are the intersection of the role's identity-based policy and the session policies".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StsManagedSessionPolicyIntegrationTest {

    private static final String ACCOUNT = "727272727273";
    private static final String OTHER_ACCOUNT = "838383838384";
    private static final String DESCRIBE_PARAMETERS = "DescribeParameters";
    private static final String LIST_DOCUMENTS = "ListDocuments";
    private static final String DELETE_PARAMETERS = "DeleteParameters";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"AssumeRole", "GetFederationToken"})
    void aManagedPolicyRestrictsTheSession(String operation) {
        String policy = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        Session session = "AssumeRole".equals(operation)
                ? roleSession(ACCOUNT, null, policy) : federatedSession(policy);

        assertServed(session, DESCRIBE_PARAMETERS);
        assertRefused(session, LIST_DOCUMENTS);
    }

    @Test
    void anInlineAndAManagedPolicyEachAllowAndEachDeny() {
        String inline = policyOf(statement("Allow", "ssm:" + LIST_DOCUMENTS, "*"));
        String managed = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        String denying = policy(ACCOUNT, statement("Deny", "ssm:" + LIST_DOCUMENTS, "*"));

        Session both = roleSession(ACCOUNT, inline, managed);
        assertServed(both, LIST_DOCUMENTS);
        assertServed(both, DESCRIBE_PARAMETERS);
        assertRefused(both, DELETE_PARAMETERS);

        Session denied = roleSession(ACCOUNT, inline, managed, denying);
        assertServed(denied, DESCRIBE_PARAMETERS);
        assertRefused(denied, LIST_DOCUMENTS);
    }

    @Test
    void aPolicyManagedByAwsRestrictsTheSessionOfACallerFromAnotherAccount() {
        Session session = roleSession(OTHER_ACCOUNT, null, "arn:aws:iam::aws:policy/AmazonSSMReadOnlyAccess");

        assertServed(session, DESCRIBE_PARAMETERS);
        assertRefused(session, DELETE_PARAMETERS);
    }

    /**
     * "The policies must exist in the same account as the role", which the caller's account is not here, so AssumeRole
     * refuses its policy as one of no policy.
     */
    @Test
    void aPolicyOfAnotherAccountThanTheRolesIsRefusedAsNoPolicy() {
        String policy = policy(OTHER_ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));

        assertAssumeRoleRefused(OTHER_ACCOUNT, policy, NO_SUCH_POLICY);
    }

    @Test
    void assumeRoleRefusesAnArnOfNoPolicyAndOneOfSomethingElse() {
        assertAssumeRoleRefused(ACCOUNT, "arn:aws:iam::" + ACCOUNT + ":policy/missing", NO_SUCH_POLICY);
        assertAssumeRoleRefused(ACCOUNT, "arn:aws:iam::aws:policy/missing", NO_SUCH_POLICY);
        assertAssumeRoleRefused(ACCOUNT, "arn:aws:iam::" + ACCOUNT + ":user/managed", NOT_A_POLICY);
    }

    /**
     * Whether a policy exists is answered once the role allows the caller the session, so a caller it does not trust
     * is refused alike for a policy of the role's account that exists and one that does not.
     */
    @Test
    void aCallerTheRoleDoesNotTrustLearnsNothingOfTheRolesAccountsPolicies() {
        String role = role(ACCOUNT);
        List<String> messages = new ArrayList<>();
        for (String arn : List.of(policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*")),
                "arn:aws:iam::" + ACCOUNT + ":policy/missing")) {
            messages.add(EnforcementFixtures.query(baseUri.getPort(), auth(OTHER_ACCOUNT, "sts"), "AssumeRole",
                            "RoleArn", role, "RoleSessionName", "managed", "PolicyArns.member.1.arn", arn)
                    .statusCode(403)
                    .body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                    .extract().path("ErrorResponse.Error.Message"));
        }
        assertEquals(messages.get(0), messages.get(1));
    }

    /** AWS's evaluation suite records no refusal of these on GetFederationToken, which makes the session. */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:iam::" + ACCOUNT + ":policy/missing", "arn:aws:iam::aws:policy/missing",
            "arn:aws:iam::" + ACCOUNT + ":user/managed"})
    void anArnOfNoPolicyAllowsAFederatedSessionNothing(String arn) {
        assertRefused(federatedSession(arn), DESCRIBE_PARAMETERS);
    }

    @Test
    void aPolicyCreatedAfterTheSessionUnderAnArnItNamesAllowsItNothing() {
        String name = uniqueName("later");
        String later = "arn:aws:iam::" + ACCOUNT + ":policy/" + name;
        Session session = federatedSession(later,
                policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*")));
        assertServed(session, DESCRIBE_PARAMETERS);
        assertRefused(session, LIST_DOCUMENTS);

        assertEquals(later, policy(ACCOUNT, name, statement("Allow", "ssm:*", "*")));

        assertServed(session, DESCRIBE_PARAMETERS);
        assertRefused(session, LIST_DOCUMENTS);
        assertServed(federatedSession(later), LIST_DOCUMENTS);
    }

    @Test
    void aSessionFollowsItsManagedPolicy() {
        String policy = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        Session session = roleSession(ACCOUNT, null, policy);
        assertServed(session, DESCRIBE_PARAMETERS);

        EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "CreatePolicyVersion", "PolicyArn", policy,
                "SetAsDefault", "true", "PolicyDocument", policyOf(statement("Allow", "ssm:" + LIST_DOCUMENTS, "*")))
                .statusCode(200);
        assertServed(session, LIST_DOCUMENTS);
        assertRefused(session, DESCRIBE_PARAMETERS);

        EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "DeletePolicyVersion", "PolicyArn", policy,
                "VersionId", "v1").statusCode(200);
        EnforcementFixtures.removePolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), policy);
        assertRefused(session, LIST_DOCUMENTS);
    }

    @Test
    void aPolicyCreatedAgainUnderTheArnIsNotTheOneTheSessionWasMadeWith() {
        String policy = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        Session session = roleSession(ACCOUNT, null, policy);
        assertServed(session, DESCRIBE_PARAMETERS);

        EnforcementFixtures.removePolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), policy);
        assertEquals(policy, policy(ACCOUNT, policy.substring(policy.lastIndexOf('/') + 1),
                statement("Allow", "ssm:*", "*")));

        assertRefused(session, DESCRIBE_PARAMETERS);
        assertServed(roleSession(ACCOUNT, null, policy), DESCRIBE_PARAMETERS);
    }

    /** A role of {@link #ACCOUNT} that may do everything in Systems Manager and that {@code caller} may assume. */
    private String role(String caller) {
        String trust = policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + caller
                + "\"},\"Action\":\"sts:AssumeRole\"}");
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", uniqueName("managed"),
                trust, policyOf(statement("Allow", "ssm:*", "*")));
    }

    private Session roleSession(String caller, String inline, String... policyArns) {
        List<String> params = new ArrayList<>(List.of("RoleArn", role(caller), "RoleSessionName", "managed"));
        if (inline != null) {
            params.addAll(List.of("Policy", inline));
        }
        return session(caller, "AssumeRole", params, policyArns);
    }

    private Session federatedSession(String... policyArns) {
        String user = uniqueName("managed");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "all",
                policyOf(statement("Allow", "*", "*")));
        return session(accessKeyId, "GetFederationToken", new ArrayList<>(List.of("Name", "managed")), policyArns);
    }

    private Session session(String caller, String operation, List<String> params, String... policyArns) {
        for (int index = 0; index < policyArns.length; index++) {
            params.addAll(List.of("PolicyArns.member." + (index + 1) + ".arn", policyArns[index]));
        }
        XmlPath answer = EnforcementFixtures.query(baseUri.getPort(), auth(caller, "sts"), operation,
                params.toArray(String[]::new)).statusCode(200).extract().xmlPath();
        String credentials = operation + "Response." + operation + "Result.Credentials.";
        return new Session(answer.getString(credentials + "AccessKeyId"),
                answer.getString(credentials + "SessionToken"));
    }

    private void assertAssumeRoleRefused(String caller, String policyArn, String message) {
        EnforcementFixtures.query(baseUri.getPort(), auth(caller, "sts"), "AssumeRole", "RoleArn", role(caller),
                        "RoleSessionName", "managed", "PolicyArns.member.1.arn", policyArn)
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private String policy(String account, String statement) {
        return policy(account, uniqueName("managed"), statement);
    }

    private String policy(String account, String name, String statement) {
        String arn = EnforcementFixtures.query(baseUri.getPort(), auth(account, "iam"), "CreatePolicy",
                        "PolicyName", name, "PolicyDocument", policyOf(statement))
                .statusCode(200).extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), auth(account, "iam"), arn));
        return arn;
    }

    private void assertServed(Session session, String operation) {
        ssm(session, operation, 200);
    }

    private void assertRefused(Session session, String operation) {
        assertEquals("AccessDeniedException", ssm(session, operation, 400).getString("__type"));
    }

    private JsonPath ssm(Session session, String operation, int status) {
        return new JsonPath(given().port(baseUri.getPort())
                .header("Authorization", auth(session.accessKeyId(), "ssm"))
                .header("X-Amz-Security-Token", session.sessionToken())
                .header("X-Amz-Target", "AmazonSSM." + operation)
                .contentType("application/x-amz-json-1.1")
                .body("{}".getBytes(StandardCharsets.UTF_8))
                .when().post("/").then().statusCode(status).extract().asString());
    }
}
