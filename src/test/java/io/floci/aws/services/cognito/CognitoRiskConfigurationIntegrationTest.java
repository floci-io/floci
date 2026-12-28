package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createClient;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createPool;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Threat protection settings, and the sign-ins their blocked address ranges refuse. */
@QuarkusTest
class CognitoRiskConfigurationIntegrationTest {

    private static final String PASSWORD = "Perm1234!";
    private static final String ENFORCED =
            ",\"UserPoolTier\":\"PLUS\",\"UserPoolAddOns\":{\"AdvancedSecurityMode\":\"ENFORCED\"}";
    private static final String AUDIT = ENFORCED.replace("ENFORCED", "AUDIT");
    private static final String PASSWORD_CLIENT =
            ",\"ExplicitAuthFlows\":[\"ALLOW_USER_PASSWORD_AUTH\",\"ALLOW_ADMIN_USER_PASSWORD_AUTH\","
            + "\"ALLOW_REFRESH_TOKEN_AUTH\"]";
    private static final String BLOCK_LOOPBACK =
            "\"RiskExceptionConfiguration\":{\"BlockedIPRangeList\":[\"127.0.0.0/8\",\"::1/128\"]}";
    private static final String BLOCK_TEST_NET =
            "\"RiskExceptionConfiguration\":{\"BlockedIPRangeList\":[\"203.0.113.0/24\"]}";
    private static final String PROPAGATES = ",\"EnablePropagateAdditionalUserContextData\":true";
    private static final String REFUSED = "Request not allowed due to security reasons.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theSettingsAreReplacedWholeAndRemovedByAnEmptySet() throws Exception {
        String poolId = createPool("");
        String clientId = createClient(poolId, "");
        assertFalse(describe(poolId, null).has("RiskConfiguration"));

        set(poolId, null, """
                "CompromisedCredentialsRiskConfiguration":{"EventFilter":["SIGN_IN"],"Actions":{"EventAction":"BLOCK"}},
                "RiskExceptionConfiguration":{"SkippedIPRangeList":["198.51.100.0/24"]}""");
        JsonNode stored = describe(poolId, null).path("RiskConfiguration");
        assertEquals("BLOCK", stored.path("CompromisedCredentialsRiskConfiguration").path("Actions")
                .path("EventAction").asString());
        assertEquals("198.51.100.0/24", stored.path("RiskExceptionConfiguration").path("SkippedIPRangeList")
                .path(0).asString());
        assertFalse(describe(poolId, clientId).has("RiskConfiguration"));

        set(poolId, clientId, BLOCK_TEST_NET);
        assertEquals(clientId, describe(poolId, clientId).path("RiskConfiguration").path("ClientId").asString());

        set(poolId, null, BLOCK_TEST_NET);
        assertFalse(describe(poolId, null).path("RiskConfiguration").has("CompromisedCredentialsRiskConfiguration"));
        cognitoJson("SetRiskConfiguration", "{\"UserPoolId\":\"" + poolId + "\"}");
        assertFalse(describe(poolId, null).has("RiskConfiguration"));
    }

    @Test
    void badRangesAndForeignOrUnverifiedSendersAreRefusedAndChangeNothing() throws Exception {
        String poolId = createPool("");
        set(poolId, null, BLOCK_TEST_NET);
        JsonNode before = describe(poolId, null);
        refusedSet(poolId, BLOCK_TEST_NET.replace("203.0.113.0/24", "203.0.113.0/99"), "InvalidParameterException");
        refusedSet(poolId, notifying("arn:aws:ses:us-east-1:999999999999:identity/a@example.com"),
                "NotAuthorizedException");
        refusedSet(poolId, notifying("arn:aws:ses:us-east-1:000000000000:identity/" + UUID.randomUUID()
                + "@example.com"), "CodeDeliveryFailureException");
        assertEquals(before, describe(poolId, null));
    }

    @Test
    void aBlockedAddressCannotSignInOrSignUpAndTheRefusalIsRecorded() throws Exception {
        String poolId = createPool(ENFORCED);
        String clientId = createClient(poolId, PASSWORD_CLIENT);
        String username = createUser(poolId);
        JsonNode tokens = cognitoJson("InitiateAuth", signIn(clientId, username, "")).path("AuthenticationResult");
        set(poolId, null, BLOCK_LOOPBACK);

        assertRefused("InitiateAuth", signIn(clientId, username, ""));
        assertRefused("SignUp", "{\"ClientId\":\"" + clientId + "\",\"Username\":\"new-" + UUID.randomUUID()
                + "\",\"Password\":\"" + PASSWORD + "\"}");
        cognitoAction("InitiateAuth", "{\"ClientId\":\"" + clientId + "\",\"AuthFlow\":\"REFRESH_TOKEN_AUTH\","
                + "\"AuthParameters\":{\"REFRESH_TOKEN\":\"" + tokens.path("RefreshToken").asString() + "\"}}")
                .then().statusCode(200);

        JsonNode event = cognitoJson("AdminListUserAuthEvents",
                "{\"UserPoolId\":\"" + poolId + "\",\"Username\":\"" + username + "\"}").path("AuthEvents").path(0);
        assertEquals("Fail", event.path("EventResponse").asString());
        assertEquals("Block", event.path("EventRisk").path("RiskDecision").asString());
        assertFalse(event.path("EventContextData").path("IpAddress").asString().isEmpty());

        set(poolId, clientId, BLOCK_TEST_NET);
        cognitoJson("InitiateAuth", signIn(clientId, username, ""));
    }

    @Test
    void auditModeBlocksNothing() throws Exception {
        String poolId = createPool(AUDIT);
        String clientId = createClient(poolId, PASSWORD_CLIENT);
        String username = createUser(poolId);
        set(poolId, null, BLOCK_LOOPBACK);
        cognitoJson("InitiateAuth", signIn(clientId, username, ""));
    }

    @Test
    void aServerNamesTheAddressAndAnAppOnlyThroughAClientThatAllowsIt() throws Exception {
        String poolId = createPool(ENFORCED);
        String plain = createClient(poolId, PASSWORD_CLIENT);
        JsonNode propagating = cognitoJson("CreateUserPoolClient", "{\"UserPoolId\":\"" + poolId
                + "\",\"ClientName\":\"server\",\"GenerateSecret\":true" + PASSWORD_CLIENT + PROPAGATES + "}")
                .path("UserPoolClient");
        String propagatingId = propagating.path("ClientId").asString();
        String username = createUser(poolId);
        set(poolId, null, BLOCK_TEST_NET);
        String context = ",\"UserContextData\":{\"IpAddress\":\"203.0.113.9\"}";

        assertRefused("AdminInitiateAuth", adminSignIn(poolId, plain, username, "203.0.113.9"));
        cognitoJson("AdminInitiateAuth", adminSignIn(poolId, plain, username, "198.51.100.9"));
        String hash = secretHash(propagating.path("ClientSecret").asString(), username + propagatingId);
        assertRefused("InitiateAuth", signIn(propagatingId, username, context, hash));
        cognitoJson("InitiateAuth",
                signIn(propagatingId, username, context.replace("203.0.113.9", "198.51.100.9"), hash));
        cognitoAction("InitiateAuth", signIn(plain, username, context))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Cannot use IP Address passed into UserContextData"));
        assertTrue(propagates(poolId, propagatingId));
        assertFalse(propagates(poolId, plain));
    }

    @Test
    void aClientWithoutASecretCannotPropagateUserContext() throws Exception {
        String poolId = createPool(ENFORCED);
        String clientId = createClient(poolId, "");
        for (String action : List.of("CreateUserPoolClient", "UpdateUserPoolClient")) {
            cognitoAction(action, "{\"UserPoolId\":\"" + poolId + "\",\"ClientName\":\"app\""
                    + ("UpdateUserPoolClient".equals(action) ? ",\"ClientId\":\"" + clientId + "\"" : "")
                    + PROPAGATES + "}")
                    .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                    .body("message", equalTo(
                            "Client Secret is required to set EnablePropagateAdditionalUserContextData as true"));
        }
        assertFalse(propagates(poolId, clientId));
    }

    private static boolean propagates(String poolId, String clientId) throws Exception {
        JsonNode value = cognitoJson("DescribeUserPoolClient",
                "{\"UserPoolId\":\"" + poolId + "\",\"ClientId\":\"" + clientId + "\"}")
                .path("UserPoolClient").path("EnablePropagateAdditionalUserContextData");
        assertTrue(value.isBoolean());
        return value.asBoolean();
    }

    private static String secretHash(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertRefused(String action, String body) {
        cognitoAction(action, body).then().statusCode(400)
                .body("__type", equalTo("NotAuthorizedException")).body("message", equalTo(REFUSED));
    }

    private static void refusedSet(String poolId, String members, String error) {
        cognitoAction("SetRiskConfiguration", "{\"UserPoolId\":\"" + poolId + "\"," + members + "}")
                .then().statusCode(400).body("__type", equalTo(error));
    }

    private static String notifying(String sourceArn) {
        return "\"AccountTakeoverRiskConfiguration\":{\"NotifyConfiguration\":{\"SourceArn\":\"" + sourceArn
                + "\"},\"Actions\":{\"LowAction\":{\"Notify\":true,\"EventAction\":\"NO_ACTION\"}}}";
    }

    private static void set(String poolId, String clientId, String members) throws Exception {
        cognitoJson("SetRiskConfiguration", "{\"UserPoolId\":\"" + poolId + "\"," + client(clientId) + members + "}");
    }

    private static JsonNode describe(String poolId, String clientId) throws Exception {
        return cognitoJson("DescribeRiskConfiguration",
                "{" + client(clientId) + "\"UserPoolId\":\"" + poolId + "\"}");
    }

    private static String client(String clientId) {
        return clientId == null ? "" : "\"ClientId\":\"" + clientId + "\",";
    }

    private static String signIn(String clientId, String username, String members, String secretHash) {
        return signIn(clientId, username, members)
                .replace("\"PASSWORD\"", "\"SECRET_HASH\":\"" + secretHash + "\",\"PASSWORD\"");
    }

    private static String signIn(String clientId, String username, String members) {
        return "{\"ClientId\":\"" + clientId + "\",\"AuthFlow\":\"USER_PASSWORD_AUTH\","
                + "\"AuthParameters\":{\"USERNAME\":\"" + username + "\",\"PASSWORD\":\"" + PASSWORD + "\"}"
                + members + "}";
    }

    private static String adminSignIn(String poolId, String clientId, String username, String address) {
        return """
                {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"ADMIN_USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"},
                 "ContextData":{"IpAddress":"%s","ServerName":"app","ServerPath":"/","HttpHeaders":[]}}
                """.formatted(poolId, clientId, username, PASSWORD, address);
    }

    private static String createUser(String poolId) throws Exception {
        String username = "user-" + UUID.randomUUID();
        cognitoJson("AdminCreateUser", "{\"UserPoolId\":\"" + poolId + "\",\"Username\":\"" + username + "\"}");
        cognitoAction("AdminSetUserPassword", "{\"UserPoolId\":\"" + poolId + "\",\"Username\":\"" + username
                + "\",\"Password\":\"" + PASSWORD + "\",\"Permanent\":true}").then().statusCode(200);
        return username;
    }
}
