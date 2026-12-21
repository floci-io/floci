package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@QuarkusTest
class CognitoPasswordUserExistenceIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource({
            "USER_PASSWORD_AUTH, ENABLED", "ADMIN_USER_PASSWORD_AUTH, ENABLED", "ADMIN_NO_SRP_AUTH, ENABLED",
            "USER_PASSWORD_AUTH, LEGACY", "ADMIN_USER_PASSWORD_AUTH, LEGACY", "ADMIN_NO_SRP_AUTH, LEGACY",
            "USER_PASSWORD_AUTH,", "ADMIN_USER_PASSWORD_AUTH,", "ADMIN_NO_SRP_AUTH,"
    })
    void passwordAuthHonorsUserExistenceErrorSetting(String flow, String prevention) throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"password-user-existence"}
                """).path("UserPool").path("Id").asString();
        try {
            Map<String, Object> clientRequest = new LinkedHashMap<>(Map.of(
                    "UserPoolId", poolId, "ClientName", "password-client",
                    "ExplicitAuthFlows", List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH")));
            if (prevention != null) {
                clientRequest.put("PreventUserExistenceErrors", prevention);
            }
            String clientId = cognitoJson("CreateUserPoolClient", MAPPER.writeValueAsString(clientRequest))
                    .path("UserPoolClient").path("ClientId").asString();
            cognitoAction("AdminCreateUser", """
                    {"UserPoolId":"%s","Username":"alice","MessageAction":"SUPPRESS"}
                    """.formatted(poolId)).then().statusCode(200);
            cognitoAction("AdminSetUserPassword", """
                    {"UserPoolId":"%s","Username":"alice","Password":"Perm1234!","Permanent":true}
                    """.formatted(poolId)).then().statusCode(200);

            passwordAuth(poolId, clientId, flow, "alice", "wrong").then()
                    .statusCode(400)
                    .body("__type", equalTo("NotAuthorizedException"))
                    .body("message", equalTo("Incorrect username or password."))
                    .body("AuthenticationResult", nullValue());

            boolean hidden = "ENABLED".equals(prevention);
            passwordAuth(poolId, clientId, flow, "nobody", "wrong").then()
                    .statusCode(400)
                    .body("__type", equalTo(hidden ? "NotAuthorizedException" : "UserNotFoundException"))
                    .body("message", equalTo(hidden ? "Incorrect username or password." : "User does not exist."))
                    .body("AuthenticationResult", nullValue());

            passwordAuth(poolId, clientId, flow, "alice", "Perm1234!").then()
                    .statusCode(200)
                    .body("AuthenticationResult.AccessToken", notNullValue());
        } finally {
            cognitoAction("DeleteUserPool", """
                    {"UserPoolId":"%s"}
                    """.formatted(poolId)).then().statusCode(200);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "InitiateAuth, ENABLED", "AdminInitiateAuth, ENABLED",
            "InitiateAuth, LEGACY", "AdminInitiateAuth, LEGACY",
            "InitiateAuth,", "AdminInitiateAuth,"
    })
    void srpAuthHonorsUserExistenceErrorSetting(String action, String prevention) throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"srp-user-existence"}
                """).path("UserPool").path("Id").asString();
        try {
            String clientId = createClient(poolId, "srp-client", prevention, List.of("ALLOW_USER_SRP_AUTH"));
            createUser(poolId, "alice", "Perm1234!");

            Map<String, Object> known = srpAuth(action, poolId, clientId, "alice").then()
                    .statusCode(200)
                    .body("ChallengeName", equalTo("PASSWORD_VERIFIER"))
                    .extract().jsonPath().getMap("");
            srpProof(action, poolId, clientId, known, "wrong").then()
                    .statusCode(400)
                    .body("__type", equalTo("NotAuthorizedException"))
                    .body("message", equalTo("Incorrect username or password."));

            if ("ENABLED".equals(prevention)) {
                Map<String, Object> unknown = srpAuth(action, poolId, clientId, "nobody").then()
                        .statusCode(200)
                        .body("ChallengeName", equalTo("PASSWORD_VERIFIER"))
                        .body("Session", notNullValue())
                        .extract().jsonPath().getMap("");
                assertEquals(parameters(known).keySet(), parameters(unknown).keySet());
                String repeatedSalt = srpAuth(action, poolId, clientId, "nobody").then()
                        .statusCode(200)
                        .extract().path("ChallengeParameters.SALT");
                assertEquals(parameters(unknown).get("SALT"), repeatedSalt);
                byte[] publicHash = MessageDigest.getInstance("SHA-256")
                        .digest((poolId + "|nobody").getBytes(StandardCharsets.UTF_8));
                assertNotEquals(HexFormat.of().formatHex(Arrays.copyOf(publicHash, 16)), repeatedSalt);

                srpProof(action, poolId, clientId, unknown, "wrong").then()
                        .statusCode(400)
                        .body("__type", equalTo("NotAuthorizedException"))
                        .body("message", equalTo("Incorrect username or password."))
                        .body("AuthenticationResult", nullValue());
            } else {
                srpAuth(action, poolId, clientId, "nobody").then()
                        .statusCode(400)
                        .body("__type", equalTo("UserNotFoundException"))
                        .body("message", equalTo("User does not exist."));
            }

            Map<String, Object> retry = srpAuth(action, poolId, clientId, "alice").then()
                    .statusCode(200).extract().jsonPath().getMap("");
            srpProof(action, poolId, clientId, retry, "Perm1234!").then()
                    .statusCode(200)
                    .body("AuthenticationResult.AccessToken", notNullValue());
        } finally {
            deletePool(poolId);
        }
    }

    @ParameterizedTest
    @CsvSource({"InitiateAuth", "AdminInitiateAuth"})
    void srpAuthHidesUnknownUsersInUsernameAttributePools(String action) throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"srp-email-usernames","UsernameAttributes":["email"]}
                """).path("UserPool").path("Id").asString();
        try {
            String clientId = createClient(poolId, "srp-client", "ENABLED", List.of("ALLOW_USER_SRP_AUTH"));
            createUser(poolId, "alice@example.com", "Perm1234!");
            String uuid = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";

            Map<String, Object> known = srpAuth(action, poolId, clientId, "alice@example.com").then()
                    .statusCode(200)
                    .body("ChallengeParameters.USER_ID_FOR_SRP", matchesPattern(uuid))
                    .extract().jsonPath().getMap("");
            Map<String, Object> unknown = srpAuth(action, poolId, clientId, "nobody@example.com").then()
                    .statusCode(200)
                    .body("ChallengeName", equalTo("PASSWORD_VERIFIER"))
                    .body("ChallengeParameters.USER_ID_FOR_SRP", matchesPattern(uuid))
                    .extract().jsonPath().getMap("");
            assertEquals(parameters(known).keySet(), parameters(unknown).keySet());
            assertNotEquals(version4Uuid((String) parameters(unknown).get("SALT")),
                    parameters(unknown).get("USER_ID_FOR_SRP"));
            srpAuth(action, poolId, clientId, "nobody@example.com").then()
                    .statusCode(200)
                    .body("ChallengeParameters.SALT", equalTo(parameters(unknown).get("SALT")))
                    .body("ChallengeParameters.USER_ID_FOR_SRP", equalTo(parameters(unknown).get("USER_ID_FOR_SRP")));

            srpProof(action, poolId, clientId, unknown, "Perm1234!").then()
                    .statusCode(400)
                    .body("__type", equalTo("NotAuthorizedException"))
                    .body("message", equalTo("Incorrect username or password."));
            srpProof(action, poolId, clientId, known, "Perm1234!").then()
                    .statusCode(200)
                    .body("AuthenticationResult.AccessToken", notNullValue());
        } finally {
            deletePool(poolId);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "ENABLED, nobody, EMAIL", "ENABLED, nobody@, EMAIL", "ENABLED, nobody@example.com, EMAIL",
            "ENABLED, +15555550123, SMS",
            "LEGACY, nobody,", "LEGACY, nobody@example.com,", ", nobody,", "ENABLED, '',"
    })
    void forgotPasswordHonorsUserExistenceErrorSetting(String prevention, String username, String medium)
            throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"forgot-password-user-existence",
                 "AccountRecoverySetting":{"RecoveryMechanisms":[{"Name":"verified_email","Priority":1}]}}
                """).path("UserPool").path("Id").asString();
        try {
            String clientId = createClient(poolId, "forgot-client", prevention, List.of("ALLOW_USER_SRP_AUTH"));
            cognitoAction("AdminCreateUser", """
                    {"UserPoolId":"%s","Username":"alice","MessageAction":"SUPPRESS",
                     "UserAttributes":[{"Name":"email","Value":"alice@example.com"},
                                       {"Name":"email_verified","Value":"true"}]}
                    """.formatted(poolId)).then().statusCode(200);

            forgotPassword(clientId, "alice").then()
                    .statusCode(200)
                    .body("CodeDeliveryDetails.DeliveryMedium", equalTo("EMAIL"))
                    .body("CodeDeliveryDetails.AttributeName", equalTo("email"))
                    .body("CodeDeliveryDetails.Destination", equalTo("a***@e***"));

            if (medium != null) {
                String destination = forgotPassword(clientId, username).then()
                        .statusCode(200)
                        .body("CodeDeliveryDetails.DeliveryMedium", equalTo(medium))
                        .body("CodeDeliveryDetails.AttributeName",
                                equalTo("SMS".equals(medium) ? "phone_number" : "email"))
                        .body("CodeDeliveryDetails.Destination",
                                matchesPattern("SMS".equals(medium) ? "\\+\\*+0123" : ".\\*{3}@.\\*{3}"))
                        .extract().path("CodeDeliveryDetails.Destination");
                forgotPassword(clientId, username).then()
                        .statusCode(200)
                        .body("CodeDeliveryDetails.Destination", equalTo(destination));
            } else {
                forgotPassword(clientId, username).then()
                        .statusCode(400)
                        .body("__type", equalTo("UserNotFoundException"))
                        .body("message", equalTo("Username/client id combination not found."));
            }
        } finally {
            deletePool(poolId);
        }
    }

    @ParameterizedTest
    @CsvSource({"verified_email", "verified_phone_number"})
    void simulatedResetDestinationCannotBeDerivedFromTheSrpSalt(String mechanism) throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"reset-destination-independence",
                 "AccountRecoverySetting":{"RecoveryMechanisms":[{"Name":"%s","Priority":1}]}}
                """.formatted(mechanism)).path("UserPool").path("Id").asString();
        try {
            String clientId = createClient(poolId, "reset-client", "ENABLED", List.of("ALLOW_USER_SRP_AUTH"));
            List<String> derived = new ArrayList<>();
            List<String> reported = new ArrayList<>();
            // One masked destination can match by chance, all of them cannot.
            for (int i = 0; i < 5; i++) {
                String username = "nobody" + i;
                byte[] salt = HexFormat.of().parseHex(srpAuth("InitiateAuth", poolId, clientId, username).then()
                        .statusCode(200)
                        .extract().path("ChallengeParameters.SALT"));
                derived.add("verified_email".equals(mechanism)
                        ? "%c***@%c***".formatted('a' + Math.floorMod(salt[0], 26), 'a' + Math.floorMod(salt[1], 26))
                        : "%04d".formatted(Math.floorMod(ByteBuffer.wrap(salt).getInt(), 10_000)));
                String destination = forgotPassword(clientId, username).then()
                        .statusCode(200)
                        .body("CodeDeliveryDetails.DeliveryMedium",
                                equalTo("verified_email".equals(mechanism) ? "EMAIL" : "SMS"))
                        .extract().path("CodeDeliveryDetails.Destination");
                reported.add("verified_email".equals(mechanism)
                        ? destination : destination.substring(destination.length() - 4));
            }
            assertNotEquals(derived, reported);
        } finally {
            deletePool(poolId);
        }
    }

    @ParameterizedTest
    @CsvSource({"ENABLED", "LEGACY", "''"})
    void confirmForgotPasswordHonorsUserExistenceErrorSetting(String prevention) throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"confirm-forgot-password-user-existence"}
                """).path("UserPool").path("Id").asString();
        try {
            String setting = prevention.isEmpty() ? null : prevention;
            String clientId = createClient(poolId, "confirm-client", setting, List.of("ALLOW_USER_SRP_AUTH"));
            createUser(poolId, "alice", "Perm1234!");

            confirmForgotPassword(clientId, "alice").then()
                    .statusCode(400)
                    .body("__type", equalTo("CodeMismatchException"))
                    .body("message", equalTo("Invalid verification code provided, please try again."));

            boolean hidden = "ENABLED".equals(setting);
            confirmForgotPassword(clientId, "nobody").then()
                    .statusCode(400)
                    .body("__type", equalTo(hidden ? "CodeMismatchException" : "UserNotFoundException"))
                    .body("message", equalTo(hidden ? "Invalid verification code provided, please try again."
                            : "Username/client id combination not found."));
            confirmForgotPassword(clientId, "").then()
                    .statusCode(400)
                    .body("__type", equalTo("UserNotFoundException"))
                    .body("message", equalTo("Username/client id combination not found."));
        } finally {
            deletePool(poolId);
        }
    }

    private static String createClient(String poolId, String name, String prevention, List<String> flows)
            throws Exception {
        Map<String, Object> clientRequest = new LinkedHashMap<>(Map.of(
                "UserPoolId", poolId, "ClientName", name, "ExplicitAuthFlows", flows));
        if (prevention != null) {
            clientRequest.put("PreventUserExistenceErrors", prevention);
        }
        return cognitoJson("CreateUserPoolClient", MAPPER.writeValueAsString(clientRequest))
                .path("UserPoolClient").path("ClientId").asString();
    }

    private static void createUser(String poolId, String username, String password) {
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","MessageAction":"SUPPRESS"}
                """.formatted(poolId, username)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}
                """.formatted(poolId, username, password)).then().statusCode(200);
    }

    private static void deletePool(String poolId) {
        cognitoAction("DeleteUserPool", """
                {"UserPoolId":"%s"}
                """.formatted(poolId)).then().statusCode(200);
    }

    private static Response srpAuth(String action, String poolId, String clientId, String username)
            throws Exception {
        Map<String, Object> request = new LinkedHashMap<>(Map.of(
                "ClientId", clientId, "AuthFlow", "USER_SRP_AUTH",
                "AuthParameters", Map.of("USERNAME", username, "SRP_A", CognitoSrpTestClient.publicA())));
        if ("AdminInitiateAuth".equals(action)) {
            request.put("UserPoolId", poolId);
        }
        return cognitoAction(action, MAPPER.writeValueAsString(request));
    }

    private static Response srpProof(String action, String poolId, String clientId, Map<String, Object> challenge,
                                     String password) throws Exception {
        Map<String, Object> parameters = parameters(challenge);
        Map<String, Object> request = new LinkedHashMap<>(Map.of(
                "ClientId", clientId, "ChallengeName", "PASSWORD_VERIFIER",
                "Session", challenge.get("Session"),
                "ChallengeResponses", CognitoSrpTestClient.proof(poolId, (String) parameters.get("USER_ID_FOR_SRP"),
                        password, parameters)));
        String respond = "RespondToAuthChallenge";
        if ("AdminInitiateAuth".equals(action)) {
            request.put("UserPoolId", poolId);
            respond = "AdminRespondToAuthChallenge";
        }
        return cognitoAction(respond, MAPPER.writeValueAsString(request));
    }

    /** The version 4 UUID a caller gets by setting the version and variant bits on the 16 bytes of {@code hex}. */
    private static String version4Uuid(String hex) {
        ByteBuffer bytes = ByteBuffer.wrap(HexFormat.of().parseHex(hex));
        return new UUID(bytes.getLong() & ~0xF000L | 0x4000L,
                bytes.getLong() & 0x3FFFFFFFFFFFFFFFL | 0x8000000000000000L).toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parameters(Map<String, Object> challenge) {
        return (Map<String, Object>) challenge.get("ChallengeParameters");
    }

    private static Response confirmForgotPassword(String clientId, String username) {
        return cognitoAction("ConfirmForgotPassword", """
                {"ClientId":"%s","Username":"%s","ConfirmationCode":"123456","Password":"Next1234!"}
                """.formatted(clientId, username));
    }

    private static Response forgotPassword(String clientId, String username) {
        return cognitoAction("ForgotPassword", """
                {"ClientId":"%s","Username":"%s"}
                """.formatted(clientId, username));
    }

    private static Response passwordAuth(String poolId, String clientId, String flow,
                                         String username, String password) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>(Map.of(
                "ClientId", clientId, "AuthFlow", flow,
                "AuthParameters", Map.of("USERNAME", username, "PASSWORD", password)));
        String action = "InitiateAuth";
        if (!"USER_PASSWORD_AUTH".equals(flow)) {
            request.put("UserPoolId", poolId);
            action = "AdminInitiateAuth";
        }
        return cognitoAction(action, MAPPER.writeValueAsString(request));
    }
}
