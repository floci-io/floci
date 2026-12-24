package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.StsRequests;
import io.floci.aws.testutil.StsRequests.Credentials;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies that STS refuses {@code GetFederationToken} to a caller with temporary credentials, only
 * once the request is authenticated, and that a long-term caller is still decided by its IAM
 * policies.
 *
 * <p>Signature validation and IAM enforcement come from {@link SignedIamEnforcementProfile}, which
 * this class shares with the other classes that test signed requests under IAM enforcement.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StsFederationCallerEnforcementIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String ALLOW_STS = "{\"Version\":\"2012-10-17\",\"Statement\":["
            + "{\"Effect\":\"Allow\",\"Action\":\"sts:*\",\"Resource\":\"*\"}]}";
    private static final String DENY_SESSION_TOKEN = "{\"Version\":\"2012-10-17\",\"Statement\":["
            + "{\"Effect\":\"Deny\",\"Action\":\"sts:GetSessionToken\",\"Resource\":\"*\"}]}";
    private static final String ALLOW_STS_DENY_FEDERATION_TOKEN = "{\"Version\":\"2012-10-17\",\"Statement\":["
            + "{\"Effect\":\"Allow\",\"Action\":\"sts:*\",\"Resource\":\"*\"},"
            + "{\"Effect\":\"Deny\",\"Action\":\"sts:GetFederationToken\",\"Resource\":\"*\"}]}";

    @Inject IamService iam;
    @RegisterExtension final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"GetFederationToken", "GetSessionToken", "AssumeRole"})
    void issuedTemporaryCallerKeepsExactRefusal(String issuer) throws Exception {
        Credentials issued = issue(issuer);
        String identity = request(issued, "GetCallerIdentity", Map.of()).then().statusCode(200)
                .extract().path("GetCallerIdentityResponse.GetCallerIdentityResult.Arn");
        // Even missing required fields must reach the temporary-caller refusal before parsing.
        request(issued, "GetFederationToken", Map.of()).then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                .body("ErrorResponse.Error.Message", equalTo("Cannot call GetFederationToken with session credentials"));
        request(issued, "GetCallerIdentity", Map.of()).then().statusCode(200)
                .body("GetCallerIdentityResponse.GetCallerIdentityResult.Arn", equalTo(identity));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrong", "forged", "unknown", "expired"})
    void authenticationStillPrecedesTheCallerRestriction(String mode) throws Exception {
        Credentials issued = issue("GetFederationToken");
        Credentials caller = switch (mode) {
            case "missing" -> new Credentials(issued.key(), issued.secret(), null);
            case "wrong" -> new Credentials(issued.key(), issued.secret(), "wrong");
            case "forged" -> new Credentials(issued.key(), "wrong", issued.token());
            case "unknown" -> new Credentials("ASIAUNKNOWN", "unknown", "unknown");
            case "expired" -> {
                String key = "ASIA" + UUID.randomUUID().toString().replace("-", "");
                iam.registerSession(key, "expired", "token", null, Instant.EPOCH, null);
                cleanup.register(() -> iam.unregisterSession(ACCOUNT, key));
                yield new Credentials(key, "expired", "token");
            }
            default -> throw new IllegalArgumentException(mode);
        };
        request(caller, "GetFederationToken", Map.of("Name", "refused")).then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("forged".equals(mode)
                        ? "SignatureDoesNotMatch" : "InvalidClientTokenId"));
        request(issued, "GetCallerIdentity", Map.of()).then().statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void longTermPoliciesStillDecideIssuance(boolean allowed) throws Exception {
        Credentials user = user(allowed);
        Response result = request(user, "GetFederationToken", Map.of("Name", "longterm"));
        if (allowed) {
            remember(result, "GetFederationToken");
        } else {
            result.then().statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                    .body("ErrorResponse.Error.Message", allOf(startsWith("User: arn:aws:iam::" + ACCOUNT + ":user/"),
                            endsWith(" is not authorized to perform: sts:GetFederationToken on resource: "
                                    + "arn:aws:sts::" + ACCOUNT + ":federated-user/longterm because no identity-based "
                                    + "policy allows the sts:GetFederationToken action")));
        }
    }

    @Test
    void getSessionTokenIsIssuedEvenWhenAPolicyExplicitlyDeniesIt() throws Exception {
        Credentials user = userWithPolicy(DENY_SESSION_TOKEN);
        remember(request(user, "GetSessionToken", Map.of()), "GetSessionToken");
    }

    @Test
    void getSessionTokenIsIssuedWithoutAPolicyThatAllowsIt() throws Exception {
        Credentials user = user(false);
        remember(request(user, "GetSessionToken", Map.of()), "GetSessionToken");
    }

    @Test
    void otherStsActionsStayDecidedByPolicies() throws Exception {
        Credentials user = userWithPolicy(ALLOW_STS_DENY_FEDERATION_TOKEN);
        request(user, "GetFederationToken", Map.of("Name", "still-denied")).then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                .body("ErrorResponse.Error.Message", allOf(startsWith("User: arn:aws:iam::" + ACCOUNT + ":user/"),
                        endsWith(" is not authorized to perform: sts:GetFederationToken on resource: arn:aws:sts::"
                                + ACCOUNT + ":federated-user/still-denied with an explicit deny in an identity-based "
                                + "policy")));
    }

    @Test
    void federationSessionKeepsOtherIamAndStsRestrictions() throws Exception {
        Credentials issued = issue("GetFederationToken");
        request(issued, "ListUsers", Map.of()).then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        request(issued, "GetSessionToken", Map.of()).then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        request(issued, "GetCallerIdentity", Map.of()).then().statusCode(200);
    }

    /** Under enforcement the filter refuses a session's GetFederationToken, and logs it naming the session. */
    @Test
    void aSessionCallersRefusalIsLoggedNamingTheSession() throws Exception {
        Credentials issued = issue("AssumeRole");
        String session = identityOf(issued);

        List<String> logged = refusalsLogged(issued.key(), () -> request(issued, "GetFederationToken",
                Map.of("Name", "refused")).then().statusCode(403));

        assertEquals(List.of("IAM enforcement DENY: akid=" + issued.key() + " caller=" + session
                + " action=sts:GetFederationToken, which a session credential cannot call"), logged);
    }

    /** What a GetSessionToken session cannot reach is refused by the filter, and logged naming the user. */
    @Test
    void aGetSessionTokenSessionsRefusalIsLoggedNamingTheUser() throws Exception {
        Credentials issued = issue("GetSessionToken");
        String user = identityOf(issued);

        List<String> logged = refusalsLogged(issued.key(), () -> request(issued, "ListUsers", Map.of())
                .then().statusCode(403));

        assertEquals(List.of("IAM enforcement DENY: akid=" + issued.key() + " caller=" + user
                + " action=iam:ListUsers, which its GetSessionToken session cannot call"), logged);
    }

    private String identityOf(Credentials caller) throws Exception {
        return request(caller, "GetCallerIdentity", Map.of()).then().statusCode(200)
                .extract().path("GetCallerIdentityResponse.GetCallerIdentityResult.Arn");
    }

    /** What the filter logs naming {@code akid} while {@code request} runs: the test asserts the whole line. */
    private static List<String> refusalsLogged(String akid, Callable<?> request) {
        return LogCapture.formattedCalling(IamEnforcementFilter.class, request).stream()
                .filter(line -> line.contains("akid=" + akid + " ")).toList();
    }

    private Credentials issue(String action) throws Exception {
        Credentials user = user(true);
        Map<String, String> parameters = new LinkedHashMap<>();
        if ("GetFederationToken".equals(action)) {
            parameters.put("Name", "federated");
            parameters.put("Policy", ALLOW_STS);
        } else if ("AssumeRole".equals(action)) {
            String name = "fed-caller-role-" + UUID.randomUUID();
            String arn = iam.createRole(name, "/", "{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"sts:AssumeRole\"}]}", null, 3600, null).getArn();
            cleanup.register(() -> iam.deleteRole(name));
            parameters.put("RoleArn", arn);
            parameters.put("RoleSessionName", "caller");
        }
        return remember(request(user, action, parameters), action);
    }

    private Credentials user(boolean allowed) {
        return userWithPolicy(allowed ? ALLOW_STS : null);
    }

    private Credentials userWithPolicy(String policyDocument) {
        String name = "fed-enforced-" + UUID.randomUUID();
        iam.createUser(name, "/");
        cleanup.register(() -> iam.deleteUser(name));
        AccessKey key = iam.createAccessKey(name);
        cleanup.register(() -> iam.deleteAccessKey(name, key.getAccessKeyId()));
        if (policyDocument != null) {
            iam.putUserPolicy(name, "sts", policyDocument);
            cleanup.register(() -> iam.deleteUserPolicy(name, "sts"));
        }
        return new Credentials(key.getAccessKeyId(), key.getSecretAccessKey(), null);
    }

    private Credentials remember(Response result, String action) {
        String prefix = action + "Response." + action + "Result.Credentials.";
        String key = result.xmlPath().getString(prefix + "AccessKeyId");
        if (key != null) {
            cleanup.register(() -> iam.unregisterSession(ACCOUNT, key));
        }
        result.then().statusCode(200);
        assertNotNull(key);
        return new Credentials(key, result.xmlPath().getString(prefix + "SecretAccessKey"),
                result.xmlPath().getString(prefix + "SessionToken"));
    }

    private Response request(Credentials caller, String action, Map<String, String> parameters) throws Exception {
        return StsRequests.request(caller, "ListUsers".equals(action) ? "iam" : "sts", action, parameters);
    }
}
