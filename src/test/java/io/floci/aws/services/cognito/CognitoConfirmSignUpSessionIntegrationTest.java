package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.SesMailbox;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoCustomDomainFixtures.jwtPayload;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.latestSms;
import static io.floci.aws.services.cognito.CognitoSecretHashTestHelper.secretHash;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CognitoConfirmSignUpSessionIntegrationTest {

    @Inject
    MutableClock clock;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private record Signup(String pool, String client, String username, String sub, String code) {
        JsonNode confirm() throws Exception {
            return cognitoJson("ConfirmSignUp", """
                    {"ClientId":"%s","Username":"%s","ConfirmationCode":"%s"}
                    """.formatted(client, username, code));
        }

        String session() throws Exception {
            JsonNode result = confirm();
            assertTrue(result.hasNonNull("Session"));
            return result.path("Session").asString();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"EMAIL_OTP", "SMS_OTP"})
    void confirmationAuthenticatesOnlyTheConfirmedUserOnce(String factor) throws Exception {
        Signup signup = signup(factor, factor);
        String session = signup.session();
        String mismatch = authRequest(signup, session, Map.of("USERNAME", "someone-else"));
        cognitoAction("InitiateAuth", mismatch).then().statusCode(400)
                .body("__type", containsString("NotAuthorizedException"));
        String request = authRequest(signup, session,
                Map.of("USERNAME", signup.username(), "PREFERRED_CHALLENGE", "PASSWORD"));
        JsonNode tokens = cognitoJson("InitiateAuth", request).path("AuthenticationResult");
        assertEquals(signup.sub(), jwtPayload(tokens.path("IdToken").asString()).path("sub").asString());
        assertTrue(tokens.hasNonNull("AccessToken"));
        cognitoAction("InitiateAuth", request).then().statusCode(400);
    }

    @Test
    void secretClientCanRetryWithTheHashOfTheSuppliedAlias() throws Exception {
        String username = "signup-" + UUID.randomUUID();
        String pool = cognitoJson("CreateUserPool", """
                {"PoolName":"%s","AutoVerifiedAttributes":["email"],"AliasAttributes":["email"],
                 "UsernameConfiguration":{"CaseSensitive":false},
                 "Policies":{"SignInPolicy":{"AllowedFirstAuthFactors":["EMAIL_OTP"]}}}
                """.formatted(username)).path("UserPool").path("Id").asString();
        JsonNode client = client(pool, true);
        String id = client.path("ClientId").asString();
        String secret = client.path("ClientSecret").asString();
        Signup signup = signup(pool, id, username, "email", username + "@example.com");
        String login = username + "@Example.COM";
        String session = signup.session();
        String missing = authRequest(signup, session, Map.of("USERNAME", login));
        cognitoAction("InitiateAuth", missing).then().statusCode(400)
                .body("__type", containsString("InvalidParameterException"));
        String wrong = authRequest(signup, session,
                Map.of("USERNAME", login, "SECRET_HASH", secretHash(id, secret, username)));
        cognitoAction("InitiateAuth", wrong).then().statusCode(400)
                .body("__type", containsString("NotAuthorizedException"));
        String valid = authRequest(signup, session,
                Map.of("USERNAME", login, "SECRET_HASH", secretHash(id, secret, login)));
        JsonNode tokens = cognitoJson("InitiateAuth", valid).path("AuthenticationResult");
        assertEquals(signup.sub(), jwtPayload(tokens.path("IdToken").asString()).path("sub").asString());
        cognitoAction("InitiateAuth", valid).then().statusCode(400);
    }

    @Test
    void adminInitiateAuthAcceptsTheSessionWithoutAuthParameters() throws Exception {
        Signup signup = signup("EMAIL_OTP", "EMAIL_OTP");
        JsonNode result = cognitoJson("AdminInitiateAuth", """
                {"ClientId":"%s","UserPoolId":"%s","AuthFlow":"USER_AUTH","Session":"%s"}
                """.formatted(signup.client(), signup.pool(), signup.session()));
        assertTrue(result.path("AuthenticationResult").hasNonNull("AccessToken"));
    }

    @Test
    void confirmDoesNotOfferADifferentFactor() throws Exception {
        assertFalse(signup("EMAIL_OTP", "SMS_OTP").confirm().has("Session"));
        assertFalse(signup("SMS_OTP", "PASSWORD").confirm().has("Session"));
    }

    @Test
    void sessionIsBoundToClientAndExpiresWithAuthSessionValidity() throws Exception {
        Signup first = signup("EMAIL_OTP", "EMAIL_OTP");
        reject(client(first.pool(), false).path("ClientId").asString(), first.session());
        Signup other = signup("EMAIL_OTP", "EMAIL_OTP");
        reject(first.client(), other.session());
        Signup expiring = signup("EMAIL_OTP", "EMAIL_OTP");
        String session = expiring.session();
        clock.advance(Duration.ofMinutes(4));
        reject(expiring.client(), session);
    }

    @Test
    void removingTheOtpFactorInvalidatesAnOutstandingSession() throws Exception {
        Signup signup = signup("EMAIL_OTP", "EMAIL_OTP");
        String session = signup.session();
        cognitoAction("UpdateUserPool", """
                {"UserPoolId":"%s","Policies":{"SignInPolicy":{"AllowedFirstAuthFactors":["PASSWORD"]}}}
                """.formatted(signup.pool())).then().statusCode(200);
        reject(signup.client(), session);
    }

    @Test
    void anOrdinaryChallengeSessionIsNotProofOfConfirmation() throws Exception {
        Signup signup = signup("EMAIL_OTP", "EMAIL_OTP");
        signup.confirm();
        JsonNode challenge = cognitoJson("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_AUTH","AuthParameters":{"USERNAME":"%s"}}
                """.formatted(signup.client(), signup.username()));
        assertEquals("SELECT_CHALLENGE", challenge.path("ChallengeName").asString());
        reject(signup.client(), challenge.path("Session").asString());
    }

    @Test
    void disablingTheUserAfterConfirmationPreventsSignIn() throws Exception {
        Signup signup = signup("EMAIL_OTP", "EMAIL_OTP");
        String session = signup.session();
        cognitoAction("AdminDisableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(signup.pool(), signup.username())).then().statusCode(200);
        reject(signup.client(), session);
    }

    @Test
    void replacementEmailCannotUseTheOriginalCodeOrSessionForSignIn() throws Exception {
        Signup before = signup("EMAIL_OTP", "EMAIL_OTP");
        replaceEmail(before);
        assertFalse(before.confirm().has("Session"));

        Signup after = signup("EMAIL_OTP", "EMAIL_OTP");
        String session = after.session();
        replaceEmail(after);
        reject(after.client(), session);
    }

    private static void replaceEmail(Signup signup) {
        cognitoAction("AdminUpdateUserAttributes", """
                {"UserPoolId":"%s","Username":"%s","UserAttributes":[
                 {"Name":"email","Value":"replacement@example.com"},{"Name":"email_verified","Value":"true"}]}
                """.formatted(signup.pool(), signup.username())).then().statusCode(200);
    }

    private static String authRequest(Signup signup, String session, Map<String, String> parameters) {
        return JacksonConfig.jsonMapper().writeValueAsString(Map.of("ClientId", signup.client(),
                "AuthFlow", "USER_AUTH", "Session", session, "AuthParameters", parameters));
    }

    private static void reject(String client, String session) {
        cognitoAction("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_AUTH","Session":"%s"}
                """.formatted(client, session)).then().statusCode(400)
                .body("__type", containsString("NotAuthorizedException"));
    }

    private static JsonNode client(String pool, boolean secret) throws Exception {
        return cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"auto-sign-in","GenerateSecret":%s,
                 "ExplicitAuthFlows":["ALLOW_USER_AUTH"]}
                """.formatted(pool, secret)).path("UserPoolClient");
    }

    private static Signup signup(String delivery, String allowed) throws Exception {
        String username = "signup-" + UUID.randomUUID();
        boolean sms = "SMS_OTP".equals(delivery);
        String attribute = sms ? "phone_number" : "email";
        String destination = sms ? "+1202" + String.format("%07d", System.nanoTime() % 10000000)
                : username + "@example.com";
        String pool = cognitoJson("CreateUserPool", """
                {"PoolName":"%s","AutoVerifiedAttributes":["%s"],
                 "Policies":{"SignInPolicy":{"AllowedFirstAuthFactors":["%s"]}}}
                """.formatted(username, attribute, allowed)).path("UserPool").path("Id").asString();
        String client = client(pool, false).path("ClientId").asString();
        return signup(pool, client, username, attribute, destination);
    }

    private static Signup signup(String pool, String client, String username, String attribute,
                                 String destination) throws Exception {
        JsonNode user = cognitoJson("SignUp", """
                {"ClientId":"%s","Username":"%s","Password":"Perm1234!",
                 "UserAttributes":[{"Name":"%s","Value":"%s"}]}
                """.formatted(client, username, attribute, destination));
        String text = "phone_number".equals(attribute) ? latestSms(destination)
                : SesMailbox.messagesTo(destination).get(0).path("Body").path("text_part").asString();
        return new Signup(pool, client, username, user.path("UserSub").asString(), CognitoCodes.sixDigitCode(text));
    }
}
