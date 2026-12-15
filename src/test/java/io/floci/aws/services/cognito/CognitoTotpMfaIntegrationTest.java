package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Clock;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CognitoTotpMfaIntegrationTest {
    @Inject
    Clock clock;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void jsonProtocolRequiresTotpBeforeIssuingTokens() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"TotpProtocolPool"}
                """).path("UserPool").path("Id").asString();
        cognitoJson("SetUserPoolMfaConfig", """
                {"UserPoolId":"%s","MfaConfiguration":"ON",
                 "SoftwareTokenMfaConfiguration":{"Enabled":true}}
                """.formatted(poolId));
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"totp-protocol-client",
                 "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH","ALLOW_USER_SRP_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoJson("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"totp-user","MessageAction":"SUPPRESS"}
                """.formatted(poolId));
        cognitoJson("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"totp-user",
                 "Password":"Perm1234!","Permanent":true}
                """.formatted(poolId));

        String loginRequest = """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"totp-user","PASSWORD":"Perm1234!"}}
                """.formatted(clientId);
        JsonNode login = cognitoJson("InitiateAuth", loginRequest);
        assertEquals("MFA_SETUP", login.path("ChallengeName").asString());
        assertTrue(login.path("AuthenticationResult").isMissingNode());
        String firstSession = login.path("Session").asString();

        JsonNode associated = cognitoJson("AssociateSoftwareToken", """
                {"Session":"%s"}
                """.formatted(firstSession));
        assertTrue(associated.path("SecretCode").asString().matches("[A-Z2-7]{32}"));
        String code = CognitoTotp.code(associated.path("SecretCode").asString(), clock.instant());
        String wrongCode = code.equals("000000") ? "000001" : "000000";
        cognitoAction("VerifySoftwareToken", """
                {"Session":"%s","UserCode":"%s"}
                """.formatted(associated.path("Session").asString(), wrongCode))
                .then().statusCode(400).body("__type", equalTo("CodeMismatchException"));
        JsonNode verified = cognitoJson("VerifySoftwareToken", """
                {"Session":"%s","UserCode":"%s"}
                """.formatted(associated.path("Session").asString(), code));
        assertEquals("SUCCESS", verified.path("Status").asString());

        JsonNode completed = cognitoJson("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"MFA_SETUP","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"totp-user"}}
                """.formatted(clientId, verified.path("Session").asString()));
        assertFalse(completed.path("AuthenticationResult").path("AccessToken").asString().isEmpty());

        JsonNode later = cognitoJson("InitiateAuth", loginRequest);
        assertEquals("SOFTWARE_TOKEN_MFA", later.path("ChallengeName").asString());
        assertTrue(later.path("AuthenticationResult").isMissingNode());
        JsonNode signedIn = cognitoJson("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"SOFTWARE_TOKEN_MFA","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"totp-user","SOFTWARE_TOKEN_MFA_CODE":"%s"}}
                """.formatted(clientId, later.path("Session").asString(), code));
        assertFalse(signedIn.path("AuthenticationResult").path("AccessToken").asString().isEmpty());

        String replay = """
                {"ClientId":"%s","ChallengeName":"SOFTWARE_TOKEN_MFA","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"totp-user","SOFTWARE_TOKEN_MFA_CODE":"%s"}}
                """.formatted(clientId, later.path("Session").asString(), code);
        cognitoAction("RespondToAuthChallenge", replay).then().statusCode(400);

        String reuseSession = cognitoJson("InitiateAuth", loginRequest).path("Session").asString();
        String challengeResponse = """
                {"ClientId":"%s","ChallengeName":"SOFTWARE_TOKEN_MFA","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"totp-user","SOFTWARE_TOKEN_MFA_CODE":"%s"}}
                """;
        cognitoAction("RespondToAuthChallenge", challengeResponse.formatted(clientId, reuseSession, code))
                .then().statusCode(400)
                .body("__type", equalTo("ExpiredCodeException"))
                .body("message", equalTo("Your software token has already been used once."))
                .body("AuthenticationResult", nullValue());

        String nextStepCode = CognitoTotp.code(associated.path("SecretCode").asString(),
                clock.instant().plusSeconds(30));
        JsonNode nextStep = cognitoJson("RespondToAuthChallenge",
                challengeResponse.formatted(clientId, reuseSession, nextStepCode));
        assertFalse(nextStep.path("AuthenticationResult").path("AccessToken").asString().isEmpty());

        String deleteToken = """
                {"UserPoolId":"%s","Username":"totp-user"}
                """.formatted(poolId);
        cognitoAction("AdminDeleteSoftwareToken", deleteToken).then().statusCode(200);
        assertEquals("MFA_SETUP", cognitoJson("InitiateAuth", loginRequest).path("ChallengeName").asString());
        cognitoAction("AdminDeleteSoftwareToken", deleteToken)
                .then().statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("Software token MFA has not been configured for this user."));
    }
}
