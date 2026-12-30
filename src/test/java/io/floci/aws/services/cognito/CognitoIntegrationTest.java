package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.SesMailbox;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Spliterators;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CognitoIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();

    private static String poolId;
    private static String clientId;
    private static final String USERNAME = "alice+" + UUID.randomUUID() + "@example.com";
    private static final String PASSWORD = "Perm1234!";
    private static final String INVALID_LIST_GROUPS_TOKEN =
            "Provided pagination token is invalid. Check the token and try your request again.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createPoolClientAndUser() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "JwtPool",
                  "Schema": [
                    {
                      "Name": "department",
                      "AttributeDataType": "String",
                      "Mutable": true,
                      "Required": false
                    }
                  ]
                }
                """);
        poolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "jwt-client",
                  "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH",
                                        "ALLOW_REFRESH_TOKEN_AUTH"]
                }
                """.formatted(poolId));
        clientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" },
                    { "Name": "email_verified", "Value": "true" },
                    { "Name": "phone_number_verified", "Value": "true" },
                    { "Name": "given_name", "Value": "Test" },
                    { "Name": "family_name", "Value": "User" },
                    { "Name": "custom:department", "Value": "engineering" }
                  ]
                }
                """.formatted(poolId, USERNAME, USERNAME))
                .then()
                .statusCode(200);

        cognitoAction("AdminSetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "Password": "%s",
                  "Permanent": true
                }
                """.formatted(poolId, USERNAME, PASSWORD))
                .then()
                .statusCode(200);
    }

    @Test
    @Order(2)
    void initiateAuthReturnsAuthenticationResult() {
        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(clientId, USERNAME, PASSWORD))
                .then()
                .statusCode(200)
                .body("AuthenticationResult.AccessToken", Matchers.notNullValue())
                .body("AuthenticationResult.IdToken", Matchers.notNullValue())
                .body("AuthenticationResult.RefreshToken", Matchers.notNullValue());
    }

    @Test
    @Order(2)
    void initiateAuthRejectsUnrecognizedAuthFlow() {
        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "UNKNOWN_FLOW",
                  "AuthParameters": {
                    "USERNAME": "%s"
                  }
                }
                """.formatted(clientId, USERNAME))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("AuthenticationResult", Matchers.nullValue());
    }

    @Test
    @Order(2)
    void adminInitiateAuthRejectsUnrecognizedAuthFlow() {
        cognitoAction("AdminInitiateAuth", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s",
                  "AuthFlow": "UNKNOWN_FLOW",
                  "AuthParameters": {
                    "USERNAME": "%s"
                  }
                }
                """.formatted(poolId, clientId, USERNAME))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("AuthenticationResult", Matchers.nullValue());
    }

    @Test
    @Order(2)
    void adminInitiateAuthNoSrpFlowRequiresThePassword() {
        cognitoAction("AdminInitiateAuth", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s",
                  "AuthFlow": "ADMIN_NO_SRP_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "wrong-password"
                  }
                }
                """.formatted(poolId, clientId, USERNAME))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"));

        cognitoAction("AdminInitiateAuth", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s",
                  "AuthFlow": "ADMIN_NO_SRP_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(poolId, clientId, USERNAME, PASSWORD))
                .then()
                .statusCode(200)
                .body("AuthenticationResult.AccessToken", Matchers.notNullValue());
    }

    @Test
    @Order(3)
    void authTokensAreSignedWithPublishedRsaJwksKey() throws Exception {
        Response authResponse = cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(clientId, USERNAME, PASSWORD));

        authResponse.then().statusCode(200);

        String accessToken = authResponse.jsonPath().getString("AuthenticationResult.AccessToken");
        JsonNode header = decodeJwtHeader(accessToken);
        JsonNode payload = decodeJwtPayload(accessToken);
        assertEquals("RS256", header.path("alg").asString());
        assertEquals(poolId, header.path("kid").asString());
        assertEquals("http://localhost:4566/" + poolId, payload.path("iss").asString());
        assertEquals(USERNAME, payload.path("username").asString());
        assertEquals("access", payload.path("token_use").asString());

        String jwksResponse = given()
        .when()
                .get("/" + poolId + "/.well-known/jwks.json")
        .then()
                .statusCode(200)
                .extract()
                .asString();

        JsonNode jwks = OBJECT_MAPPER.readTree(jwksResponse);
        JsonNode key = jwks.path("keys").get(0);
        assertNotNull(key);
        assertEquals("RSA", key.path("kty").asString());
        assertEquals("RS256", key.path("alg").asString());
        assertEquals("sig", key.path("use").asString());
        assertEquals(poolId, key.path("kid").asString());
        assertTrue(key.hasNonNull("n"));
        assertTrue(key.hasNonNull("e"));
        assertTrue(verifyJwtSignature(accessToken, key));
    }

    @Test
    @Order(4)
    void openIdConfigurationPublishesIssuerAndJwksUri() throws Exception {
        String openIdResponse = given()
        .when()
                .get("/" + poolId + "/.well-known/openid-configuration")
        .then()
                .statusCode(200)
                .extract()
                .asString();

        JsonNode document = OBJECT_MAPPER.readTree(openIdResponse);
        assertEquals("http://localhost:4566/" + poolId, document.path("issuer").asString());
        assertEquals(
                "http://localhost:4566/" + poolId + "/.well-known/jwks.json",
                document.path("jwks_uri").asString());
        assertEquals("public", document.path("subject_types_supported").get(0).asString());
        assertEquals("RS256", document.path("id_token_signing_alg_values_supported").get(0).asString());
    }

    @Test
    @Order(5)
    void describeUserPoolReturnsAllTwentyStandardAttributes() throws Exception {
        JsonNode body = cognitoJson("DescribeUserPool", """
                { "UserPoolId": "%s" }
                """.formatted(poolId));

        JsonNode schema = body.path("UserPool").path("SchemaAttributes");
        assertTrue(schema.size() >= 20,
                "DescribeUserPool must include all 20 Cognito standard attributes");

        Set<String> names = new HashSet<>();
        schema.forEach(attr -> names.add(attr.path("Name").asString()));

        for (String expected : List.of("sub", "name", "given_name", "family_name", "middle_name",
                "nickname", "preferred_username", "profile", "picture", "website",
                "email", "email_verified", "gender", "birthdate", "zoneinfo",
                "locale", "phone_number", "phone_number_verified", "address", "updated_at")) {
            assertTrue(names.contains(expected), "Missing standard attribute in DescribeUserPool response: " + expected);
        }

        // spot-check: sub must be required and immutable
        JsonNode sub = StreamSupport.stream(
                        Spliterators.spliteratorUnknownSize(schema.values().iterator(), 0), false)
                .filter(n -> "sub".equals(n.path("Name").asString()))
                .findFirst()
                .orElseThrow();
        assertTrue(sub.path("Required").asBoolean(), "sub must be Required");
        assertFalse(sub.path("Mutable").asBoolean(), "sub must not be Mutable");
    }

    @Test
    @Order(5)
    void describeUnknownUserPoolNamesPoolInResourceNotFoundMessage() {
        String missingPoolId = "us-east-1_000000000";

        cognitoAction("DescribeUserPool", """
                { "UserPoolId": "%s" }
                """.formatted(missingPoolId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("User pool " + missingPoolId + " does not exist."));
    }

    @Test
    @Order(6)
    void confirmForgotPasswordRejectsWrongConfirmationCode() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ForgotPasswordPool"
                }
                """);
        String forgotPasswordPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "forgot-password-client"
                }
                """.formatted(forgotPasswordPoolId));
        String forgotPasswordClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String forgotPasswordUsername = "forgot+" + UUID.randomUUID() + "@example.com";

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" },
                    { "Name": "email_verified", "Value": "true" }
                  ]
                }
                """.formatted(forgotPasswordPoolId, forgotPasswordUsername, forgotPasswordUsername))
                .then()
                .statusCode(200);

        cognitoAction("AdminSetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "Password": "OrigPass123!",
                  "Permanent": true
                }
                """.formatted(forgotPasswordPoolId, forgotPasswordUsername))
                .then()
                .statusCode(200);

        cognitoAction("ForgotPassword", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(forgotPasswordClientId, forgotPasswordUsername))
                .then()
                .statusCode(200);

        cognitoAction("ConfirmForgotPassword", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "ConfirmationCode": "000000",
                  "Password": "ResetPass123!"
                }
                """.formatted(forgotPasswordClientId, forgotPasswordUsername))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("CodeMismatchException"))
                .body("message", Matchers.equalTo("Invalid verification code provided, please try again."));
    }

    @Test
    void signUpPrefersPhoneDeliveryWhenEmailAndPhoneAreAutoVerified() throws Exception {
        Response poolResponse = cognitoAction("CreateUserPool", """
                {
                  "PoolName": "SignUpPhonePreferredPool",
                  "AutoVerifiedAttributes": ["email", "phone_number"]
                }
                """);

        poolResponse.then().statusCode(200);
        String userPoolId = poolResponse.jsonPath().getString("UserPool.Id");

        Response clientResponse = cognitoAction("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "signup-phone-preferred-client"
                }
                """.formatted(userPoolId));

        clientResponse.then().statusCode(200);
        String clientId = clientResponse.jsonPath().getString("UserPoolClient.ClientId");

        Response signUpResponse = cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "phone-preferred-user",
                  "Password": "Password123!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "user@example.com" },
                    { "Name": "phone_number", "Value": "+15551234567" }
                  ]
                }
                """.formatted(clientId));

        signUpResponse.then().statusCode(200);

        assertEquals("phone_number",
                signUpResponse.jsonPath().getString("CodeDeliveryDetails.AttributeName"));
        assertEquals("SMS",
                signUpResponse.jsonPath().getString("CodeDeliveryDetails.DeliveryMedium"));
        String destination = signUpResponse.jsonPath().getString("CodeDeliveryDetails.Destination");
        assertThat(destination, notNullValue());
        assertThat(destination, containsString("4567"));
    }

    @Test
    void signUpEnforcesTheConfiguredPasswordPolicy() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "StrictPasswordPolicyPool",
                  "Policies": {
                    "PasswordPolicy": {
                      "MinimumLength": 12,
                      "RequireUppercase": true,
                      "RequireLowercase": true,
                      "RequireNumbers": true,
                      "RequireSymbols": true,
                      "PasswordHistorySize": 10
                    }
                  }
                }
                """);
        String strictPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "strict-password-policy-client"
                }
                """.formatted(strictPoolId));
        String strictClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "invalid-password-user",
                  "Password": "Short1!"
                }
                """.formatted(strictClientId))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("InvalidPasswordException"));

        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "valid-password-user",
                  "Password": "ValidPassword1!"
                }
                """.formatted(strictClientId))
                .then()
                .statusCode(200);
    }

    @Test
    void createUserPoolDoesNotEnablePasswordRequirementsTheRequestOmitted() throws Exception {
        // RequireUppercase and its three siblings are unboxed booleans in the Cognito model, so a
        // client that wants them off omits them: this body is what aws-sdk-go-v2 puts on the wire
        // for a policy with every require_* set to false. Answering it with the members enabled
        // made Terraform report drift on all four in the first plan after a create.
        JsonNode created = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "NoPasswordRequirementsPool",
                  "Policies": {
                    "PasswordPolicy": {
                      "MinimumLength": 7
                    }
                  }
                }
                """);
        String pool = created.path("UserPool").path("Id").asString();

        JsonNode described = cognitoJson("DescribeUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pool));

        JsonNode policy = described.path("UserPool").path("Policies").path("PasswordPolicy");
        assertEquals(7, policy.path("MinimumLength").asInt());
        assertEquals(7, policy.path("TemporaryPasswordValidityDays").asInt());
        assertFalse(policy.has("RequireUppercase"), "RequireUppercase must not be defaulted on");
        assertFalse(policy.has("RequireLowercase"), "RequireLowercase must not be defaulted on");
        assertFalse(policy.has("RequireNumbers"), "RequireNumbers must not be defaulted on");
        assertFalse(policy.has("RequireSymbols"), "RequireSymbols must not be defaulted on");
    }

    @Test
    void createUserPoolKeepsPasswordRequirementsTheRequestDisabledExplicitly() throws Exception {
        // The Java SDK boxes these members, so it can say false where the Go SDK cannot. That
        // false must be stored and echoed rather than replaced.
        JsonNode created = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ExplicitlyDisabledRequirementsPool",
                  "Policies": {
                    "PasswordPolicy": {
                      "MinimumLength": 10,
                      "RequireUppercase": false,
                      "RequireLowercase": true,
                      "RequireNumbers": false,
                      "RequireSymbols": false
                    }
                  }
                }
                """);

        JsonNode policy = created.path("UserPool").path("Policies").path("PasswordPolicy");
        assertEquals(10, policy.path("MinimumLength").asInt());
        assertFalse(policy.path("RequireUppercase").asBoolean());
        assertTrue(policy.path("RequireLowercase").asBoolean());
        assertFalse(policy.path("RequireNumbers").asBoolean());
        assertFalse(policy.path("RequireSymbols").asBoolean());
    }

    @Test
    void createUserPoolRejectsPasswordPolicyWithOmittedMinimumLength() {
        given()
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService.CreateUserPool")
                .contentType("application/x-amz-json-1.1")
                .body("""
                        {
                          "PoolName": "InvalidMinLengthPool",
                          "Policies": {
                            "PasswordPolicy": {
                              "RequireUppercase": true
                            }
                          }
                        }
                        """)
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", containsString("policies.passwordPolicy.minimumLength"))
                .body("message", containsString("Member must have value greater than or equal to 6"));
    }

    @Test
    void updateUserPoolRejectsPasswordPolicyWithOmittedMinimumLength() throws Exception {
        JsonNode created = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ValidPoolToUpdate",
                  "Policies": {
                    "PasswordPolicy": {
                      "MinimumLength": 8
                    }
                  }
                }
                """);
        String poolId = created.path("UserPool").path("Id").asString();

        given()
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService.UpdateUserPool")
                .contentType("application/x-amz-json-1.1")
                .body("""
                        {
                          "UserPoolId": "%s",
                          "Policies": {
                            "PasswordPolicy": {
                              "RequireUppercase": true
                            }
                          }
                        }
                        """.formatted(poolId))
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", containsString("policies.passwordPolicy.minimumLength"))
                .body("message", containsString("Member must have value greater than or equal to 6"));
    }

    @Test
    @Order(7)
    void confirmSignUpRequiresValidConfirmationCode() throws Exception {
        given().delete("/_aws/ses").then().statusCode(200);

        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ConfirmSignUpCodePool",
                  "AutoVerifiedAttributes": ["email"]
                }
                """);
        String signUpPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "confirm-sign-up-client"
                }
                """.formatted(signUpPoolId));
        String signUpClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String signUpUsername = "signup+" + UUID.randomUUID() + "@example.com";
        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "Passw0rd!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(signUpClientId, signUpUsername, signUpUsername))
                .then()
                .statusCode(200);

        JsonNode unconfirmedUser = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(signUpPoolId, signUpUsername));
        assertEquals("UNCONFIRMED", unconfirmedUser.path("UserStatus").asString());

        cognitoAction("ConfirmSignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "ConfirmationCode": "000000"
                }
                """.formatted(signUpClientId, signUpUsername))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("CodeMismatchException"))
                .body("message", Matchers.equalTo("Invalid verification code provided, please try again."));

        JsonNode stillUnconfirmedUser = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(signUpPoolId, signUpUsername));
        assertEquals("UNCONFIRMED", stillUnconfirmedUser.path("UserStatus").asString());
    }

    @Test
    @Order(8)
    void confirmSignUpAcceptsIssuedConfirmationCode() throws Exception {
        given().delete("/_aws/ses").then().statusCode(200);

        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ConfirmSignUpSuccessPool",
                  "AutoVerifiedAttributes": ["email"]
                }
                """);
        String signUpPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "confirm-sign-up-success-client"
                }
                """.formatted(signUpPoolId));
        String signUpClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String signUpUsername = "signup+" + UUID.randomUUID() + "@example.com";
        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "Passw0rd!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(signUpClientId, signUpUsername, signUpUsername))
                .then()
                .statusCode(200);

        String confirmationCode = fetchLatestSesVerificationCode(signUpUsername);

        cognitoAction("ConfirmSignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "ConfirmationCode": "%s"
                }
                """.formatted(signUpClientId, signUpUsername, confirmationCode))
                .then()
                .statusCode(200);

        JsonNode confirmedUser = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(signUpPoolId, signUpUsername));
        assertEquals("CONFIRMED", confirmedUser.path("UserStatus").asString());
    }

    @Test
    void signUpCodeIsSentFromTheEmailConfigurationFrom() throws Exception {
        verifySesEmailIdentity("noreply@repro.example");
        String fromUsername = signUpWithEmailConfiguration("EmailConfigurationFromPool", """
                {
                  "EmailSendingAccount": "DEVELOPER",
                  "SourceArn": "arn:aws:ses:us-east-1:000000000000:identity/noreply@repro.example",
                  "From": "Repro App <noreply@repro.example>"
                }
                """);

        // The sender name stays in Source, the From header, while the return path, which the SMTP
        // relay uses as the envelope sender, is the bare address.
        given()
                .when()
                .get("/_aws/ses")
                .then()
                .statusCode(200)
                .body("messages.findAll { it.Destination?.ToAddresses?.contains('" + fromUsername + "') }",
                        hasSize(1))
                .body("messages.find { it.Destination?.ToAddresses?.contains('" + fromUsername + "') }.Source",
                        equalTo("Repro App <noreply@repro.example>"))
                .body("messages.find { it.Destination?.ToAddresses?.contains('" + fromUsername + "') }.ReturnPath",
                        equalTo("noreply@repro.example"));
    }

    @Test
    void signUpCodeIsSentFromTheDefaultAddressWhenSesHasNotVerifiedTheSourceArn() throws Exception {
        String unverified = "noreply-" + UUID.randomUUID() + "@unverified.example";
        String fromUsername = signUpWithEmailConfiguration("UnverifiedSourceArnPool", """
                {
                  "EmailSendingAccount": "DEVELOPER",
                  "SourceArn": "arn:aws:ses:us-east-1:000000000000:identity/%s",
                  "From": "Repro App <%s>"
                }
                """.formatted(unverified, unverified));

        given()
                .when()
                .get("/_aws/ses")
                .then()
                .statusCode(200)
                .body("messages.findAll { it.Destination?.ToAddresses?.contains('" + fromUsername + "') }",
                        hasSize(1))
                .body("messages.find { it.Destination?.ToAddresses?.contains('" + fromUsername + "') }.Source",
                        equalTo("no-reply@verificationemail.com"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "Inv\"ite\\123Aa!")
    void adminCreateUserEmailsAnInvitationWithAWorkingTemporaryPassword(String temporaryPassword) throws Exception {
        String invitePoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "InvitationPool" }
                """).path("UserPool").path("Id").asString();
        String inviteClientId = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "invitation-client",
                  "ExplicitAuthFlows": ["ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"]
                }
                """.formatted(invitePoolId)).path("UserPoolClient").path("ClientId").asString();
        String invitee = "invited+" + UUID.randomUUID() + "@example.com";

        Map<String, Object> createUser = new LinkedHashMap<>();
        createUser.put("UserPoolId", invitePoolId);
        createUser.put("Username", invitee);
        createUser.put("UserAttributes", List.of(Map.of("Name", "email", "Value", invitee)));
        createUser.put("DesiredDeliveryMediums", List.of("EMAIL"));
        if (temporaryPassword != null) {
            createUser.put("TemporaryPassword", temporaryPassword);
        }
        cognitoAction("AdminCreateUser", OBJECT_MAPPER.writeValueAsString(createUser))
                .then()
                .statusCode(200)
                .body("User.UserStatus", equalTo("FORCE_CHANGE_PASSWORD"));

        String toInvitee = "messages.findAll { it.Destination?.ToAddresses?.contains('" + invitee + "') }";
        String body = given()
                .when()
                .get("/_aws/ses")
                .then()
                .statusCode(200)
                .body(toInvitee, hasSize(1))
                .body(toInvitee + "[0].Subject", equalTo("Your temporary password"))
                .extract()
                .path(toInvitee + "[0].Body.text_part");
        Matcher invitation = Pattern.compile("^Your username is (\\S+) and temporary password is (\\S+)\\.$")
                .matcher(body);
        assertTrue(invitation.find(), body);
        assertEquals(invitee, invitation.group(1));
        if (temporaryPassword != null) {
            assertEquals(temporaryPassword, invitation.group(2));
        }

        cognitoAction("AdminInitiateAuth", OBJECT_MAPPER.writeValueAsString(Map.of(
                "UserPoolId", invitePoolId,
                "ClientId", inviteClientId,
                "AuthFlow", "ADMIN_USER_PASSWORD_AUTH",
                "AuthParameters", Map.of("USERNAME", invitee, "PASSWORD", invitation.group(2)))))
                .then()
                .statusCode(200)
                .body("ChallengeName", equalTo("NEW_PASSWORD_REQUIRED"));
    }

    @Test
    void adminCreateUserWithSuppressSendsNoInvitation() throws Exception {
        String suppressPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "SuppressedInvitationPool" }
                """).path("UserPool").path("Id").asString();
        String invitee = "suppressed+" + UUID.randomUUID() + "@example.com";

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [{ "Name": "email", "Value": "%s" }],
                  "DesiredDeliveryMediums": ["EMAIL"],
                  "MessageAction": "SUPPRESS"
                }
                """.formatted(suppressPoolId, invitee, invitee))
                .then()
                .statusCode(200)
                .body("User.UserStatus", equalTo("FORCE_CHANGE_PASSWORD"));

        given()
                .when()
                .get("/_aws/ses")
                .then()
                .statusCode(200)
                .body("messages.findAll { it.Destination?.ToAddresses?.contains('" + invitee + "') }", hasSize(0));
    }

    @Test
    void adminListDevicesListsNoDevicesAndRefusesWhatAwsRefuses() throws Exception {
        String trackingPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "DeviceTrackingPool", "DeviceConfiguration": { "ChallengeRequiredOnNewDevice": false } }
                """).path("UserPool").path("Id").asString();
        String untrackedPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "UntrackedDevicesPool" }
                """).path("UserPool").path("Id").asString();
        for (String poolId : List.of(trackingPoolId, untrackedPoolId)) {
            cognitoAction("AdminCreateUser", """
                    { "UserPoolId": "%s", "Username": "alice", "MessageAction": "SUPPRESS" }
                    """.formatted(poolId)).then().statusCode(200);
        }
        String listDevices = """
                { "UserPoolId": "%s", "Username": "alice", "Limit": %d%s }
                """;

        cognitoAction("AdminListDevices", listDevices.formatted(trackingPoolId, 60, ""))
                .then()
                .statusCode(200)
                .body("Devices", hasSize(0))
                .body("PaginationToken", nullValue());
        cognitoAction("AdminListDevices", listDevices.formatted(trackingPoolId, 61, ""))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("1 validation error detected: Value '61' at 'limit' failed to satisfy "
                        + "constraint: Member must have value less than or equal to 60"));
        cognitoAction("AdminListDevices", listDevices.formatted(trackingPoolId, 1, ", \"PaginationToken\": \"abc\""))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Pagination token exception in operation 'ListDevices': decoding error; "
                        + "possible tampering detected"));
        cognitoAction("AdminListDevices", listDevices.formatted(untrackedPoolId, 60, ""))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidUserPoolConfigurationException"))
                .body("message", equalTo("Device tracking not currently enabled for this pool."));
    }

    @Test
    void adminCreateUserRefusesAnUnknownDeliveryMedium() throws Exception {
        String mediumPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "UnknownMediumPool" }
                """).path("UserPool").path("Id").asString();

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "medium-user",
                  "UserAttributes": [{ "Name": "email", "Value": "medium@example.com" }],
                  "DesiredDeliveryMediums": ["VOICE"]
                }
                """.formatted(mediumPoolId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", containsString("'desiredDeliveryMediums'"));
    }

    /** Creates a pool with {@code emailConfiguration}, signs a new user up to it and returns the username. */
    private static String signUpWithEmailConfiguration(String poolName, String emailConfiguration) throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "%s",
                  "AutoVerifiedAttributes": ["email"],
                  "EmailConfiguration": %s
                }
                """.formatted(poolName, emailConfiguration));
        String fromPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "email-configuration-from-client"
                }
                """.formatted(fromPoolId));
        String fromClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String fromUsername = "from+" + UUID.randomUUID() + "@example.com";
        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "Passw0rd!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(fromClientId, fromUsername, fromUsername))
                .then()
                .statusCode(200);
        return fromUsername;
    }

    private static void verifySesEmailIdentity(String emailAddress) {
        given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/email/aws4_request")
                .formParam("Action", "VerifyEmailIdentity")
                .formParam("EmailAddress", emailAddress)
                .when()
                .post("/")
                .then()
                .statusCode(200);
    }

    @Test
    void resendConfirmationCodeReplacesTheSignUpCode() throws Exception {
        given().delete("/_aws/ses").then().statusCode(200);

        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ResendConfirmationCodePool",
                  "AutoVerifiedAttributes": ["email"]
                }
                """);
        String resendPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "resend-confirmation-code-client"
                }
                """.formatted(resendPoolId));
        String resendClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String resendUsername = "resend+" + UUID.randomUUID() + "@example.com";
        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "Passw0rd!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(resendClientId, resendUsername, resendUsername))
                .then()
                .statusCode(200);

        String originalCode = fetchLatestSesVerificationCode(resendUsername);
        given().delete("/_aws/ses").then().statusCode(200);

        Response resendResponse = cognitoAction("ResendConfirmationCode", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(resendClientId, resendUsername));
        resendResponse.then().statusCode(200);
        assertEquals("email",
                resendResponse.jsonPath().getString("CodeDeliveryDetails.AttributeName"));
        assertEquals("EMAIL",
                resendResponse.jsonPath().getString("CodeDeliveryDetails.DeliveryMedium"));
        assertThat(resendResponse.jsonPath().getString("CodeDeliveryDetails.Destination"),
                containsString("@"));

        String replacementCode = fetchLatestSesVerificationCode(resendUsername);
        assertNotEquals(originalCode, replacementCode);

        cognitoAction("ConfirmSignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "ConfirmationCode": "%s"
                }
                """.formatted(resendClientId, resendUsername, originalCode))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("CodeMismatchException"));

        cognitoAction("ConfirmSignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "ConfirmationCode": "%s"
                }
                """.formatted(resendClientId, resendUsername, replacementCode))
                .then()
                .statusCode(200);

        cognitoAction("ResendConfirmationCode", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(resendClientId, resendUsername))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("NotAuthorizedException"));
    }

    @Test
    void confirmWithLinkSignUpAndResendSendALinkThatConfirmsTheUser() throws Exception {
        given().delete("/_aws/ses").then().statusCode(200);

        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ConfirmWithLinkPool",
                  "AutoVerifiedAttributes": ["email"],
                  "VerificationMessageTemplate": {
                    "DefaultEmailOption": "CONFIRM_WITH_LINK",
                    "EmailSubject": "Code subject",
                    "EmailMessage": "CODE {####}",
                    "EmailSubjectByLink": "Confirm your account",
                    "EmailMessageByLink": "Welcome. {##Click here##} to finish."
                  }
                }
                """);
        String linkPoolId = poolResponse.path("UserPool").path("Id").asString();
        String linkClientId = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "confirm-with-link-client"
                }
                """.formatted(linkPoolId)).path("UserPoolClient").path("ClientId").asString();

        String username = "link+" + UUID.randomUUID() + "@example.com";
        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "Passw0rd!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(linkClientId, username, username))
                .then()
                .statusCode(200);

        JsonNode signupEmail = latestEmailTo(username);
        assertEquals("Confirm your account", signupEmail.path("Subject").asString());
        String signupText = signupEmail.path("Body").path("text_part").asString();
        assertThat(signupText, containsString("Welcome."));
        assertThat(signupText, containsString("to finish."));
        assertFalse(signupText.contains("CODE "));
        String signupLink = confirmUserPath(signupText);
        String originalCode = confirmationCode(signupLink);

        given().delete("/_aws/ses").then().statusCode(200);
        cognitoAction("ResendConfirmationCode", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(linkClientId, username))
                .then()
                .statusCode(200);

        JsonNode resendEmail = latestEmailTo(username);
        assertEquals("Confirm your account", resendEmail.path("Subject").asString());
        String resendText = resendEmail.path("Body").path("text_part").asString();
        String resendHtml = resendEmail.path("Body").path("html_part").asString();
        String resendLink = confirmUserPath(resendText);
        String replacementCode = confirmationCode(resendLink);
        assertNotEquals(originalCode, replacementCode);
        assertThat(resendHtml, containsString("<a href=\""));
        assertThat(resendHtml, containsString(">Click here</a>"));
        assertThat(resendHtml, containsString("&amp;"));

        cognitoAction("ConfirmSignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "ConfirmationCode": "%s"
                }
                """.formatted(linkClientId, username, originalCode))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("CodeMismatchException"));

        given().urlEncodingEnabled(false)
                .get(resendLink)
                .then()
                .statusCode(200)
                .body(containsString("Your account has been confirmed."));

        JsonNode confirmed = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(linkPoolId, username));
        assertEquals("CONFIRMED", confirmed.path("UserStatus").asString());
        assertEquals("true", attributeValue(confirmed, "email_verified"));

        given().delete("/_aws/ses").then().statusCode(200);
        cognitoAction("ForgotPassword", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(linkClientId, username))
                .then()
                .statusCode(200);

        JsonNode resetEmail = latestEmailTo(username);
        assertEquals("Code subject", resetEmail.path("Subject").asString());
        String resetText = resetEmail.path("Body").path("text_part").asString();
        assertThat(resetText, containsString("CODE "));
        assertFalse(resetText.contains("confirmUser"));
        assertTrue(resetEmail.path("Body").path("html_part").isNull());
    }

    @Test
    void confirmWithCodeKeepsTheCodeTemplateWhenALinkTemplateIsAlsoSet() throws Exception {
        given().delete("/_aws/ses").then().statusCode(200);

        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ConfirmWithCodePool",
                  "AutoVerifiedAttributes": ["email"],
                  "VerificationMessageTemplate": {
                    "DefaultEmailOption": "CONFIRM_WITH_CODE",
                    "EmailSubject": "Code subject",
                    "EmailMessage": "CODE {####}",
                    "EmailSubjectByLink": "Confirm your account",
                    "EmailMessageByLink": "Welcome. {##Click here##}"
                  }
                }
                """);
        String codePoolId = poolResponse.path("UserPool").path("Id").asString();
        String codeClientId = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "confirm-with-code-client"
                }
                """.formatted(codePoolId)).path("UserPoolClient").path("ClientId").asString();

        String username = "code+" + UUID.randomUUID() + "@example.com";
        cognitoAction("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "Passw0rd!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(codeClientId, username, username))
                .then()
                .statusCode(200);

        JsonNode email = latestEmailTo(username);
        assertEquals("Code subject", email.path("Subject").asString());
        String text = email.path("Body").path("text_part").asString();
        assertThat(text, containsString("CODE "));
        assertFalse(text.contains("confirmUser"));
        assertTrue(email.path("Body").path("html_part").isNull());
        String signupCode = fetchLatestSesVerificationCode(username);

        given().delete("/_aws/ses").then().statusCode(200);
        cognitoAction("ResendConfirmationCode", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(codeClientId, username))
                .then()
                .statusCode(200);

        JsonNode resend = latestEmailTo(username);
        assertEquals("Code subject", resend.path("Subject").asString());
        String resendText = resend.path("Body").path("text_part").asString();
        assertThat(resendText, containsString("CODE "));
        assertFalse(resendText.contains("confirmUser"));
        assertTrue(resend.path("Body").path("html_part").isNull());
        String resendCode = fetchLatestSesVerificationCode(username);
        assertNotEquals(signupCode, resendCode);

        cognitoAction("ConfirmSignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "ConfirmationCode": "%s"
                }
                """.formatted(codeClientId, username, resendCode))
                .then()
                .statusCode(200);
    }

    @Test
    void confirmWithLinkOnASharedHostConfirmsAUserOutsideTheDefaultAccount() throws Exception {
        String accountId = "111122223333";
        clearSes(accountId);

        JsonNode poolResponse = CognitoCustomDomainFixtures.awsJsonAs(accountId,
                CognitoCustomDomainFixtures.COGNITO, "CreateUserPool", """
                {
                  "PoolName": "OtherAccountLinkPool",
                  "AutoVerifiedAttributes": ["email"],
                  "VerificationMessageTemplate": {
                    "DefaultEmailOption": "CONFIRM_WITH_LINK",
                    "EmailSubjectByLink": "Confirm your account",
                    "EmailMessageByLink": "Welcome. {##Click here##}"
                  }
                }
                """);
        String poolId = poolResponse.path("UserPool").path("Id").asString();
        String clientId = CognitoCustomDomainFixtures.awsJsonAs(accountId, CognitoCustomDomainFixtures.COGNITO,
                "CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "other-account-link-client"
                }
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();

        String username = "other+" + UUID.randomUUID() + "@example.com";
        CognitoCustomDomainFixtures.awsActionAs(accountId, CognitoCustomDomainFixtures.COGNITO, "SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "Passw0rd!",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(clientId, username, username))
                .then()
                .statusCode(200);

        JsonNode email = latestEmailTo(accountId, username);
        String link = confirmUserPath(email.path("Body").path("text_part").asString());

        given()
                .urlEncodingEnabled(false)
                .get(link)
                .then()
                .statusCode(200)
                .body(containsString("Your account has been confirmed."));

        cognitoAction("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(poolId, username))
                .then()
                .statusCode(400);

        JsonNode confirmed = CognitoCustomDomainFixtures.awsJsonAs(accountId, CognitoCustomDomainFixtures.COGNITO,
                "AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(poolId, username));
        assertEquals("CONFIRMED", confirmed.path("UserStatus").asString());
        assertEquals("true", attributeValue(confirmed, "email_verified"));
    }

    @Test
    @Order(8)
    void forgotPasswordRequiresVerifiedRecoveryDestination() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ForgotPasswordUnverifiedPool"
                }
                """);
        String pool = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "forgot-password-client"
                }
                """.formatted(pool));
        String client = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String user = "unverified+" + UUID.randomUUID() + "@example.com";
        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" },
                    { "Name": "email_verified", "Value": "false" }
                  ]
                }
                """.formatted(pool, user, user))
                .then()
                .statusCode(200);

        cognitoAction("ForgotPassword", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(client, user))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("InvalidParameterException"));
    }

    @Test
    @Order(8)
    void forgotPasswordUsesAccountRecoveryPriorityAndMasksDestination() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ForgotPasswordPriorityPool",
                  "AccountRecoverySetting": {
                    "RecoveryMechanisms": [
                      { "Priority": 1, "Name": "verified_phone_number" },
                      { "Priority": 2, "Name": "verified_email" }
                    ]
                  }
                }
                """);
        String pool = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "forgot-password-client"
                }
                """.formatted(pool));
        String client = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String email = "priority+" + UUID.randomUUID() + "@example.com";
        String phone = "+819012345678";
        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" },
                    { "Name": "email_verified", "Value": "true" },
                    { "Name": "phone_number", "Value": "%s" },
                    { "Name": "phone_number_verified", "Value": "true" }
                  ]
                }
                """.formatted(pool, email, email, phone))
                .then()
                .statusCode(200);

        String response = cognitoAction("ForgotPassword", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(client, email))
                .then()
                .statusCode(200)
                .extract()
                .asString();

        JsonNode body = OBJECT_MAPPER.readTree(response);
        JsonNode delivery = body.path("CodeDeliveryDetails");
        assertEquals("phone_number", delivery.path("AttributeName").asString());
        assertEquals("SMS", delivery.path("DeliveryMedium").asString());
        assertNotEquals(phone, delivery.path("Destination").asString());
        assertTrue(delivery.path("Destination").asString().contains("*"));
    }

    @Test
    @Order(8)
    void forgotPasswordUnderAdminOnlyRecoveryIsRefusedWithoutSendingCode() throws Exception {
        String pool = createAdminOnlyRecoveryPool();
        String client = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "admin-only-recovery-client"
                }
                """.formatted(pool)).path("UserPoolClient").path("ClientId").asString();

        String email = "admin-only+" + UUID.randomUUID() + "@example.com";
        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" },
                    { "Name": "email_verified", "Value": "true" }
                  ]
                }
                """.formatted(pool, email, email))
                .then()
                .statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "Password": "OrigPass123!",
                  "Permanent": true
                }
                """.formatted(pool, email))
                .then()
                .statusCode(200);

        cognitoAction("ForgotPassword", """
                {
                  "ClientId": "%s",
                  "Username": "%s"
                }
                """.formatted(client, email))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Contact administrator to reset password."));

        assertEquals(0, SesMailbox.messagesTo(email).size());
    }

    @Test
    @Order(8)
    void forgotPasswordUnderAdminOnlyRecoveryRefusesUnknownUserTheSameWay() throws Exception {
        String pool = createAdminOnlyRecoveryPool();
        String client = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "admin-only-recovery-client"
                }
                """.formatted(pool)).path("UserPoolClient").path("ClientId").asString();

        cognitoAction("ForgotPassword", """
                {
                  "ClientId": "%s",
                  "Username": "nobody+%s@example.com"
                }
                """.formatted(client, UUID.randomUUID()))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Contact administrator to reset password."));
    }

    @Test
    @Order(8)
    void adminResetUserPasswordUnderAdminOnlyRecoveryIsRefusedAndLeavesUserConfirmed() throws Exception {
        String pool = createAdminOnlyRecoveryPool();
        String email = "admin-reset+" + UUID.randomUUID() + "@example.com";
        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" },
                    { "Name": "email_verified", "Value": "true" }
                  ]
                }
                """.formatted(pool, email, email))
                .then()
                .statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "Password": "OrigPass123!",
                  "Permanent": true
                }
                """.formatted(pool, email))
                .then()
                .statusCode(200);

        cognitoAction("AdminResetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(pool, email))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo(
                        "This userpool does not have password recovery mechanism, the administrator must set a new password."));

        JsonNode user = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(pool, email));
        assertEquals("CONFIRMED", user.path("UserStatus").asString());
    }

    @Test
    @Order(8)
    void adminResetUserPasswordRefusesATemporaryPasswordAndAnUnverifiedEmail() throws Exception {
        String pool = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ResetRefusalsPool",
                  "UsernameAttributes": ["email"],
                  "AccountRecoverySetting": {
                    "RecoveryMechanisms": [ { "Priority": 1, "Name": "verified_email" } ]
                  }
                }
                """).path("UserPool").path("Id").asString();
        String temporary = "reset-temporary+" + UUID.randomUUID() + "@example.com";
        String unverified = "reset-unverified+" + UUID.randomUUID() + "@example.com";
        cognitoAction("AdminCreateUser", """
                {"UserPoolId": "%s", "Username": "%s", "MessageAction": "SUPPRESS",
                 "UserAttributes": [{"Name": "email", "Value": "%s"}, {"Name": "email_verified", "Value": "true"}]}
                """.formatted(pool, temporary, temporary)).then().statusCode(200);
        cognitoAction("AdminCreateUser", """
                {"UserPoolId": "%s", "Username": "%s", "MessageAction": "SUPPRESS",
                 "UserAttributes": [{"Name": "email", "Value": "%s"}, {"Name": "email_verified", "Value": "false"}]}
                """.formatted(pool, unverified, unverified)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId": "%s", "Username": "%s", "Password": "Example-Passw0rd-123!", "Permanent": true}
                """.formatted(pool, unverified)).then().statusCode(200);

        cognitoAction("AdminResetUserPassword", """
                {"UserPoolId": "%s", "Username": "%s"}
                """.formatted(pool, temporary))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("User password cannot be reset in the current state."));
        cognitoAction("AdminResetUserPassword", """
                {"UserPoolId": "%s", "Username": "%s"}
                """.formatted(pool, unverified))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo(
                        "Cannot reset password for the user as there is no registered/verified email or phone_number"));

        assertEquals("FORCE_CHANGE_PASSWORD", cognitoJson("AdminGetUser", """
                {"UserPoolId": "%s", "Username": "%s"}
                """.formatted(pool, temporary)).path("UserStatus").asString());
        assertEquals("CONFIRMED", cognitoJson("AdminGetUser", """
                {"UserPoolId": "%s", "Username": "%s"}
                """.formatted(pool, unverified)).path("UserStatus").asString());
    }

    @Test
    void adminResetUserPasswordSendsAResetCodeThatConfirmForgotPasswordAccepts() throws Exception {
        String pool = cognitoJson("CreateUserPool", """
                {"PoolName": "AdminResetCodePool", "AutoVerifiedAttributes": ["email"]}
                """).path("UserPool").path("Id").asString();
        String client = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId": "%s", "ClientName": "admin-reset-code-client"}
                """.formatted(pool)).path("UserPoolClient").path("ClientId").asString();
        String email = "admin-reset+" + UUID.randomUUID() + "@example.com";
        cognitoAction("AdminCreateUser", """
                {"UserPoolId": "%s", "Username": "%s", "MessageAction": "SUPPRESS",
                 "UserAttributes": [{"Name": "email", "Value": "%s"}, {"Name": "email_verified", "Value": "true"}]}
                """.formatted(pool, email, email)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId": "%s", "Username": "%s", "Password": "Example-Passw0rd-123!", "Permanent": true}
                """.formatted(pool, email)).then().statusCode(200);
        given().delete("/_aws/ses").then().statusCode(200);

        cognitoAction("AdminResetUserPassword", """
                {"UserPoolId": "%s", "Username": "%s"}
                """.formatted(pool, email)).then().statusCode(200);

        String code = fetchLatestSesVerificationCode(email);
        cognitoAction("ConfirmForgotPassword", """
                {"ClientId": "%s", "Username": "%s", "ConfirmationCode": "%s", "Password": "Replaced-Passw0rd-456!"}
                """.formatted(client, email, code)).then().statusCode(200);
        assertEquals("CONFIRMED", cognitoJson("AdminGetUser", """
                {"UserPoolId": "%s", "Username": "%s"}
                """.formatted(pool, email)).path("UserStatus").asString());
    }

    @Test
    void createUserPoolRejectsAdminOnlyCombinedWithAnotherRecoveryMechanism() {
        cognitoAction("CreateUserPool", """
                {
                  "PoolName": "AdminOnlyCombinedPool",
                  "AccountRecoverySetting": {
                    "RecoveryMechanisms": [
                      { "Priority": 1, "Name": "admin_only" },
                      { "Priority": 2, "Name": "verified_email" }
                    ]
                  }
                }
                """)
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Invalid account recovery setting parameter. "
                        + "Account Recovery Setting cannot use admin_only setting with any other recovery mechanisms."));
    }

    @Test
    void updateUserPoolRejectsAdminOnlyCombinedWithAnotherRecoveryMechanism() throws Exception {
        String pool = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "EmailRecoveryPoolToUpdate",
                  "AccountRecoverySetting": {
                    "RecoveryMechanisms": [
                      { "Priority": 1, "Name": "verified_email" }
                    ]
                  }
                }
                """).path("UserPool").path("Id").asString();

        cognitoAction("UpdateUserPool", """
                {
                  "UserPoolId": "%s",
                  "AccountRecoverySetting": {
                    "RecoveryMechanisms": [
                      { "Priority": 1, "Name": "verified_phone_number" },
                      { "Priority": 2, "Name": "admin_only" }
                    ]
                  }
                }
                """.formatted(pool))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Invalid account recovery setting parameter. "
                        + "Account Recovery Setting cannot use admin_only setting with any other recovery mechanisms."));

        JsonNode mechanisms = cognitoJson("DescribeUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pool)).path("UserPool").path("AccountRecoverySetting").path("RecoveryMechanisms");
        assertEquals(1, mechanisms.size());
        assertEquals("verified_email", mechanisms.get(0).path("Name").asString());
    }

    // ── Groups ────────────────────────────────────────────────────────

    @Test
    @Order(10)
    void createGroup() throws Exception {
        JsonNode resp = cognitoJson("CreateGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "admin",
                  "Description": "Admin group",
                  "RoleArn": "arn:aws:iam::000000000000:role/admin",
                  "Precedence": 1
                }
                """.formatted(poolId));
        assertEquals("admin", resp.path("Group").path("GroupName").asString());
        assertEquals(poolId, resp.path("Group").path("UserPoolId").asString());
        assertEquals("Admin group", resp.path("Group").path("Description").asString());
        assertEquals(1, resp.path("Group").path("Precedence").asInt());
    }

    @Test
    @Order(11)
    void createGroupDuplicate() {
        cognitoAction("CreateGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "admin",
                  "Description": "Admin group",
                  "Precedence": 1
                }
                """.formatted(poolId))
                .then()
                .statusCode(400);
    }

    @Test
    @Order(12)
    void getGroup() throws Exception {
        JsonNode resp = cognitoJson("GetGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "admin"
                }
                """.formatted(poolId));
        assertEquals("admin", resp.path("Group").path("GroupName").asString());
    }

    @Test
    @Order(13)
    void listGroups() throws Exception {
        JsonNode resp = cognitoJson("ListGroups", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(poolId));
        assertEquals(1, resp.path("Groups").size());
        assertEquals("admin", resp.path("Groups").get(0).path("GroupName").asString());
    }

    @Test
    @Order(14)
    void adminAddUserToGroup() {
        cognitoAction("AdminAddUserToGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "admin",
                  "Username": "%s"
                }
                """.formatted(poolId, USERNAME))
                .then()
                .statusCode(200);
    }

    @Test
    @Order(15)
    void adminListGroupsForUser() throws Exception {
        JsonNode resp = cognitoJson("AdminListGroupsForUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(poolId, USERNAME));
        assertEquals(1, resp.path("Groups").size());
        assertEquals("admin", resp.path("Groups").get(0).path("GroupName").asString());
    }

    @Test
    @Order(16)
    void authenticateAndVerifyGroupsInToken() throws Exception {
        Response authResponse = cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(clientId, USERNAME, PASSWORD));

        authResponse.then().statusCode(200);

        String accessToken = authResponse.jsonPath().getString("AuthenticationResult.AccessToken");
        JsonNode payload = decodeJwtPayload(accessToken);

        assertTrue(payload.has("cognito:groups"),
                "JWT payload should contain cognito:groups claim");
        assertTrue(payload.path("cognito:groups").toString().contains("\"admin\""),
                "JWT payload should contain admin group");

        JsonNode idToken = decodeJwtPayload(authResponse.jsonPath().getString("AuthenticationResult.IdToken"));
        assertEquals("[\"arn:aws:iam::000000000000:role/admin\"]", idToken.path("cognito:roles").toString());
        assertEquals("arn:aws:iam::000000000000:role/admin", idToken.path("cognito:preferred_role").asString());
        assertFalse(payload.has("cognito:roles"), "the role claims are the ID token's");
    }

    @Test
    @Order(17)
    void adminRemoveUserFromGroup() {
        cognitoAction("AdminRemoveUserFromGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "admin",
                  "Username": "%s"
                }
                """.formatted(poolId, USERNAME))
                .then()
                .statusCode(200);
    }

    @Test
    @Order(18)
    void adminListGroupsForUserEmpty() throws Exception {
        JsonNode resp = cognitoJson("AdminListGroupsForUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(poolId, USERNAME));
        assertEquals(0, resp.path("Groups").size());
    }

    @Test
    @Order(19)
    void deleteGroup() {
        cognitoAction("DeleteGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "admin"
                }
                """.formatted(poolId))
                .then()
                .statusCode(200);
    }

    @Test
    @Order(20)
    void getGroupNotFound() {
        cognitoAction("GetGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "admin"
                }
                """.formatted(poolId))
                .then()
                .statusCode(400);
    }

    // ── UpdateGroup & ListUsersInGroup ────────────────────────────────

    @Test
    @Order(21)
    void updateGroup() throws Exception {
        // Create a group to update
        cognitoJson("CreateGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors",
                  "Description": "Original description",
                  "Precedence": 10
                }
                """.formatted(poolId));

        // Update the group
        JsonNode resp = cognitoJson("UpdateGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors",
                  "Description": "Updated description",
                  "Precedence": 5,
                  "RoleArn": "arn:aws:iam::000000000000:role/editors-role"
                }
                """.formatted(poolId));

        JsonNode group = resp.path("Group");
        assertEquals("editors", group.path("GroupName").asString());
        assertEquals("Updated description", group.path("Description").asString());
        assertEquals(5, group.path("Precedence").asInt());
        assertEquals("arn:aws:iam::000000000000:role/editors-role", group.path("RoleArn").asString());

        // Verify via GetGroup
        JsonNode getResp = cognitoJson("GetGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors"
                }
                """.formatted(poolId));
        assertEquals("Updated description", getResp.path("Group").path("Description").asString());
        assertEquals(5, getResp.path("Group").path("Precedence").asInt());
    }

    @Test
    @Order(22)
    void listUsersInGroup() throws Exception {
        // Add user to editors group
        cognitoAction("AdminAddUserToGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors",
                  "Username": "%s"
                }
                """.formatted(poolId, USERNAME))
                .then().statusCode(200);

        // List users in group
        JsonNode resp = cognitoJson("ListUsersInGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors"
                }
                """.formatted(poolId));

        assertEquals(1, resp.path("Users").size());
        assertEquals(USERNAME, resp.path("Users").get(0).path("Username").asString());
    }

    @Test
    @Order(23)
    void listUsersInGroupEmpty() throws Exception {
        // Remove user and verify empty list
        cognitoAction("AdminRemoveUserFromGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors",
                  "Username": "%s"
                }
                """.formatted(poolId, USERNAME))
                .then().statusCode(200);

        JsonNode resp = cognitoJson("ListUsersInGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors"
                }
                """.formatted(poolId));
        assertEquals(0, resp.path("Users").size());

        // Cleanup
        cognitoAction("DeleteGroup", """
                {
                  "UserPoolId": "%s",
                  "GroupName": "editors"
                }
                """.formatted(poolId))
                .then().statusCode(200);
    }

    // ── Issue #228: AccessToken contains client_id ─────────────────────

    @Test
    @Order(30)
    void accessTokenContainsClientId() throws Exception {
        String token = initiateAuthAndGetAccessToken();
        JsonNode payload = decodeJwtPayload(token);
        assertEquals(clientId, payload.path("client_id").asString(),
                "AccessToken must contain client_id matching the requesting client");
    }

    @Test
    @Order(31)
    void idTokenDoesNotContainClientId() throws Exception {
        JsonNode auth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        String idToken = auth.path("AuthenticationResult").path("IdToken").asString();
        JsonNode payload = decodeJwtPayload(idToken);
        assertTrue(payload.path("client_id").isMissingNode(),
                "IdToken should not contain client_id");
    }

    // ── Issue #452: IdToken contains aud claim ─────────────────────────

    @Test
    @Order(32)
    void idTokenContainsAudClaimMatchingClientId() throws Exception {
        JsonNode auth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        String idToken = auth.path("AuthenticationResult").path("IdToken").asString();
        JsonNode payload = decodeJwtPayload(idToken);
        assertEquals(clientId, payload.path("aud").asString(),
                "IdToken must contain aud claim set to the requesting client ID");
    }

    @Test
    @Order(33)
    void accessTokenDoesNotContainAudClaim() throws Exception {
        String accessToken = initiateAuthAndGetAccessToken();
        JsonNode payload = decodeJwtPayload(accessToken);
        assertTrue(payload.path("aud").isMissingNode(),
                "AccessToken should not contain aud claim");
    }

    @Test
    @Order(34)
    void idTokenFromRefreshTokenContainsAudClaim() throws Exception {
        JsonNode authResp = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        String refreshToken = authResp.path("AuthenticationResult").path("RefreshToken").asString();

        JsonNode refreshed = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "REFRESH_TOKEN_AUTH",
                  "AuthParameters": { "REFRESH_TOKEN": "%s" }
                }
                """.formatted(clientId, refreshToken));
        String idToken = refreshed.path("AuthenticationResult").path("IdToken").asString();
        JsonNode payload = decodeJwtPayload(idToken);
        assertEquals(clientId, payload.path("aud").asString(),
                "IdToken from refresh flow must contain aud claim set to the requesting client ID");
    }

    // ── Issue #416: ListUserPoolClients response matches spec ──────────

    @Test
    @Order(35)
    void listUserPoolClientsReturnsOnlyDescriptionFields() throws Exception {
        // Create a client with a secret to ensure extra fields exist
        JsonNode secretClient = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "secret-client",
                  "GenerateSecret": true,
                  "AllowedOAuthFlowsUserPoolClient": true,
                  "AllowedOAuthFlows": ["code"],
                  "AllowedOAuthScopes": ["openid"],
                  "CallbackURLs": ["https://example.com/callback"],
                  "DefaultRedirectURI": "https://example.com/callback"
                }
                """.formatted(poolId));
        String secretClientId = secretClient.path("UserPoolClient").path("ClientId").asString();
        assertNotNull(secretClient.path("UserPoolClient").path("ClientSecret").asString(null),
                "Created client should have a ClientSecret");

        // List clients and verify only description fields are returned
        JsonNode listResp = cognitoJson("ListUserPoolClients", """
                { "UserPoolId": "%s" }
                """.formatted(poolId));

        assertTrue(listResp.path("UserPoolClients").size() >= 2,
                "Should list at least 2 clients");

        for (JsonNode client : listResp.path("UserPoolClients")) {
            // Required fields
            assertTrue(client.has("ClientId"), "Must have ClientId");
            assertTrue(client.has("ClientName"), "Must have ClientName");
            assertTrue(client.has("UserPoolId"), "Must have UserPoolId");

            // Fields that must NOT appear per AWS spec (UserPoolClientDescription)
            assertTrue(client.path("ClientSecret").isMissingNode(),
                    "ListUserPoolClients must not include ClientSecret");
            assertTrue(client.path("GenerateSecret").isMissingNode(),
                    "ListUserPoolClients must not include GenerateSecret");
            assertTrue(client.path("AllowedOAuthFlows").isMissingNode(),
                    "ListUserPoolClients must not include AllowedOAuthFlows");
            assertTrue(client.path("AllowedOAuthScopes").isMissingNode(),
                    "ListUserPoolClients must not include AllowedOAuthScopes");
            assertTrue(client.path("AllowedOAuthFlowsUserPoolClient").isMissingNode(),
                    "ListUserPoolClients must not include AllowedOAuthFlowsUserPoolClient");
            assertTrue(client.path("CreationDate").isMissingNode(),
                    "ListUserPoolClients must not include CreationDate");
            assertTrue(client.path("LastModifiedDate").isMissingNode(),
                    "ListUserPoolClients must not include LastModifiedDate");
        }

        // Verify DescribeUserPoolClient still returns full details
        JsonNode describeResp = cognitoJson("DescribeUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s"
                }
                """.formatted(poolId, secretClientId));
        JsonNode fullClient = describeResp.path("UserPoolClient");
        assertNotNull(fullClient.path("ClientSecret").asString(null),
                "DescribeUserPoolClient must include ClientSecret");
        assertTrue(fullClient.has("GenerateSecret"),
                "DescribeUserPoolClient must include GenerateSecret");
    }

    @Test
    @Order(36)
    void updateUserPoolClient() throws Exception {
        // 1. Create a client
        JsonNode createResp = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "initial-name"
                }
                """.formatted(poolId));
        String cid = createResp.path("UserPoolClient").path("ClientId").asString();

        // 2. Update the client
        cognitoJson("UpdateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s",
                  "ClientName": "updated-name",
                  "AllowedOAuthFlowsUserPoolClient": true,
                  "AllowedOAuthFlows": ["code", "implicit"],
                  "AllowedOAuthScopes": ["email", "openid"],
                  "CallbackURLs": ["https://example.com/callback"],
                  "DefaultRedirectURI": "https://example.com/callback"
                }
                """.formatted(poolId, cid));

        // 3. Verify the updates
        JsonNode describeResp = cognitoJson("DescribeUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s"
                }
                """.formatted(poolId, cid));
        JsonNode client = describeResp.path("UserPoolClient");

        assertEquals("updated-name", client.path("ClientName").asString());
        assertEquals(true, client.path("AllowedOAuthFlowsUserPoolClient").asBoolean());
        
        JsonNode flows = client.path("AllowedOAuthFlows");
        assertEquals(2, flows.size());
        assertTrue(flows.toString().contains("code"));
        assertTrue(flows.toString().contains("implicit"));

        JsonNode scopes = client.path("AllowedOAuthScopes");
        assertEquals(2, scopes.size());
        assertTrue(scopes.toString().contains("email"));
        assertTrue(scopes.toString().contains("openid"));
    }

    // ── Issue #984: ID token includes standard + custom user attributes ─

    @Test
    @Order(37)
    void idTokenIncludesStandardAndCustomAttributes() throws Exception {
        JsonNode auth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));

        JsonNode payload = decodeJwtPayload(
                auth.path("AuthenticationResult").path("IdToken").asString());

        System.out.println(payload);

        assertEquals("Test", payload.path("given_name").asString(),
                "IdToken should include given_name");
        assertEquals("User", payload.path("family_name").asString(),
                "IdToken should include family_name");
        assertEquals("engineering", payload.path("custom:department").asString(),
                "IdToken should include custom:department");
        assertEquals(true, payload.path("email_verified").isBoolean(),
                "IdToken should include email_verified serialized as a JSON boolean");
        assertEquals(true, payload.path("phone_number_verified").isBoolean(),
                "IdToken should include phone_number_verified serialized as a JSON boolean");
    }

    @Test
    @Order(38)
    void accessTokenOmitsProfileAttributes() throws Exception {
        JsonNode auth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));

        JsonNode payload = decodeJwtPayload(
                auth.path("AuthenticationResult").path("AccessToken").asString());

        assertTrue(payload.path("given_name").isMissingNode(),
                "AccessToken should not include given_name");
        assertTrue(payload.path("family_name").isMissingNode(),
                "AccessToken should not include family_name");
        assertTrue(payload.path("custom:department").isMissingNode(),
                "AccessToken should not include custom:* attributes");
    }

    @Test
    @Order(39)
    void refreshedIdTokenIncludesUserAttributes() throws Exception {
        JsonNode authResp = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        String refreshToken = authResp.path("AuthenticationResult").path("RefreshToken").asString();

        JsonNode refreshed = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "REFRESH_TOKEN_AUTH",
                  "AuthParameters": { "REFRESH_TOKEN": "%s" }
                }
                """.formatted(clientId, refreshToken));

        JsonNode payload = decodeJwtPayload(
                refreshed.path("AuthenticationResult").path("IdToken").asString());

        assertEquals("Test", payload.path("given_name").asString(),
                "Refreshed IdToken should still include given_name");
        assertEquals("engineering", payload.path("custom:department").asString(),
                "Refreshed IdToken should still include custom:* attributes");
    }

    // ── Issue #229: Password verification ──────────────────────────────

    @Test
    @Order(40)
    void initiateAuthRejectsWrongPassword() {
        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "WrongPassword!" }
                }
                """.formatted(clientId, USERNAME))
                .then()
                .statusCode(400);
    }

    // ── Issue #220: Lookup by sub and email ─────────────────────────────

    @Test
    @Order(50)
    void adminGetUserBySubUuid() throws Exception {
        JsonNode user = cognitoJson("AdminGetUser", """
                { "UserPoolId": "%s", "Username": "%s" }
                """.formatted(poolId, USERNAME));
        String sub = null;
        for (JsonNode attr : user.path("UserAttributes")) {
            if ("sub".equals(attr.path("Name").asString())) {
                sub = attr.path("Value").asString();
                break;
            }
        }
        assertNotNull(sub, "User should have a sub attribute");

        JsonNode bySubUser = cognitoJson("AdminGetUser", """
                { "UserPoolId": "%s", "Username": "%s" }
                """.formatted(poolId, sub));
        assertEquals(USERNAME, bySubUser.path("Username").asString(),
                "AdminGetUser with sub UUID should return the same user");
    }

    @Test
    @Order(51)
    void adminGetUserByEmailAlias() throws Exception {
        JsonNode byEmail = cognitoJson("AdminGetUser", """
                { "UserPoolId": "%s", "Username": "%s" }
                """.formatted(poolId, USERNAME));
        assertEquals(USERNAME, byEmail.path("Username").asString());
    }

    // ── Issue #233: ListUsers Filter ─────────────────────────────────────

    @Test
    @Order(60)
    void listUsersFilterByEmailExactMatch() throws Exception {
        JsonNode resp = cognitoJson("ListUsers", """
                {
                  "UserPoolId": "%s",
                  "Filter": "email = \\"%s\\""
                }
                """.formatted(poolId, USERNAME));
        assertEquals(1, resp.path("Users").size(),
                "Filter by email should return exactly one matching user");
        assertEquals(USERNAME, resp.path("Users").get(0).path("Username").asString());
    }

    @Test
    @Order(61)
    void listUsersFilterByEmailPrefixStartsWith() throws Exception {
        String prefix = USERNAME.substring(0, 5);
        JsonNode resp = cognitoJson("ListUsers", """
                {
                  "UserPoolId": "%s",
                  "Filter": "email ^= \\"%s\\""
                }
                """.formatted(poolId, prefix));
        assertTrue(resp.path("Users").size() >= 1,
                "Prefix filter should return at least the test user");
    }

    @Test
    @Order(62)
    void listUsersNoFilterReturnsAll() throws Exception {
        JsonNode resp = cognitoJson("ListUsers", """
                { "UserPoolId": "%s" }
                """.formatted(poolId));
        assertTrue(resp.path("Users").size() >= 1);
    }

    @Test
    @Order(63)
    void listUsersPagesByLimitAndPaginationToken() throws Exception {
        String pagedPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "PagedUsersPool" }
                """).path("UserPool").path("Id").asString();
        for (String name : List.of("carol", "alice", "bob")) {
            cognitoJson("AdminCreateUser", """
                    { "UserPoolId": "%s", "Username": "%s" }
                    """.formatted(pagedPoolId, name));
        }

        JsonNode first = cognitoJson("ListUsers", """
                { "UserPoolId": "%s", "Limit": 2 }
                """.formatted(pagedPoolId));
        assertEquals(2, first.path("Users").size());
        assertEquals("alice", first.path("Users").get(0).path("Username").asString());
        assertEquals("bob", first.path("Users").get(1).path("Username").asString());

        JsonNode second = cognitoJson("ListUsers", """
                { "UserPoolId": "%s", "Limit": 2, "PaginationToken": "%s" }
                """.formatted(pagedPoolId, first.path("PaginationToken").asString()));
        assertEquals(1, second.path("Users").size());
        assertEquals("carol", second.path("Users").get(0).path("Username").asString());
        assertFalse(second.has("PaginationToken"));

        cognitoAction("ListUsers", """
                { "UserPoolId": "%s", "Limit": 61 }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("1 validation error detected: Value '61' at 'limit' failed to satisfy "
                        + "constraint: Member must have value less than or equal to 60"));
        cognitoAction("ListUsers", """
                { "UserPoolId": "%s", "PaginationToken": "not-a-token" }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        cognitoAction("ListUsers", """
                { "UserPoolId": "%s", "PaginationToken": "" }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        cognitoAction("ListUsers", """
                { "UserPoolId": "%s", "PaginationToken": {} }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    @Order(65)
    void listUsersReturnsOnlyAttributesToGet() throws Exception {
        String attributesPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "AttributesToGetPool-%s" }
                """.formatted(UUID.randomUUID())).path("UserPool").path("Id").asString();
        try {
            cognitoJson("AdminCreateUser", """
                    { "UserPoolId": "%s", "Username": "dana",
                      "UserAttributes": [ { "Name": "email", "Value": "dana@example.com" },
                                          { "Name": "name", "Value": "Dana" } ] }
                    """.formatted(attributesPoolId));
            cognitoJson("AdminCreateUser", """
                    { "UserPoolId": "%s", "Username": "eve",
                      "UserAttributes": [ { "Name": "email", "Value": "eve@example.org" } ] }
                    """.formatted(attributesPoolId));

            JsonNode projected = cognitoJson("ListUsers", """
                    { "UserPoolId": "%s", "AttributesToGet": ["email"] }
                    """.formatted(attributesPoolId));
            assertEquals(2, projected.path("Users").size());
            assertEquals("[{\"Name\":\"email\",\"Value\":\"dana@example.com\"}]",
                    projected.path("Users").get(0).path("Attributes").toString());
            assertEquals("[{\"Name\":\"email\",\"Value\":\"eve@example.org\"}]",
                    projected.path("Users").get(1).path("Attributes").toString());

            JsonNode filtered = cognitoJson("ListUsers", """
                    { "UserPoolId": "%s", "Filter": "email = \\"dana@example.com\\"", "AttributesToGet": ["name"] }
                    """.formatted(attributesPoolId));
            assertEquals(1, filtered.path("Users").size());
            assertEquals("dana", filtered.path("Users").get(0).path("Username").asString());
            assertEquals("[{\"Name\":\"name\",\"Value\":\"Dana\"}]",
                    filtered.path("Users").get(0).path("Attributes").toString());

            JsonNode all = cognitoJson("ListUsers", """
                    { "UserPoolId": "%s" }
                    """.formatted(attributesPoolId));
            List<String> names = new ArrayList<>();
            all.path("Users").get(0).path("Attributes").forEach(a -> names.add(a.path("Name").asString()));
            assertEquals(List.of("email", "name", "sub"), names.stream().sorted().toList());

            cognitoAction("ListUsers", """
                    { "UserPoolId": "%s", "AttributesToGet": [1] }
                    """.formatted(attributesPoolId))
                    .then().statusCode(400).body("__type", equalTo("SerializationException"));
            cognitoAction("ListUsers", """
                    { "UserPoolId": "%s", "AttributesToGet": "email" }
                    """.formatted(attributesPoolId))
                    .then().statusCode(400).body("__type", equalTo("SerializationException"));
            JsonNode nullElement = cognitoJson("ListUsers", """
                    { "UserPoolId": "%s", "AttributesToGet": [null, "email"] }
                    """.formatted(attributesPoolId));
            assertEquals("[{\"Name\":\"email\",\"Value\":\"dana@example.com\"}]",
                    nullElement.path("Users").get(0).path("Attributes").toString());
        } finally {
            cognitoJson("DeleteUserPool", """
                    { "UserPoolId": "%s" }
                    """.formatted(attributesPoolId));
        }
    }

    @Test
    @Order(63)
    void listGroupsPagesByLimitAndNextToken() throws Exception {
        String pagedPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "PagedGroupsPool" }
                """).path("UserPool").path("Id").asString();
        for (String name : List.of("gamma", "alpha", "beta")) {
            cognitoJson("CreateGroup", """
                    { "UserPoolId": "%s", "GroupName": "%s" }
                    """.formatted(pagedPoolId, name));
        }

        JsonNode first = cognitoJson("ListGroups", """
                { "UserPoolId": "%s", "Limit": 2 }
                """.formatted(pagedPoolId));
        assertEquals(2, first.path("Groups").size());
        assertEquals("alpha", first.path("Groups").get(0).path("GroupName").asString());
        assertEquals("beta", first.path("Groups").get(1).path("GroupName").asString());

        JsonNode second = cognitoJson("ListGroups", """
                { "UserPoolId": "%s", "Limit": 2, "NextToken": "%s" }
                """.formatted(pagedPoolId, first.path("NextToken").asString()));
        assertEquals(1, second.path("Groups").size());
        assertEquals("gamma", second.path("Groups").get(0).path("GroupName").asString());
        assertFalse(second.has("NextToken"));

        assertEquals(3, cognitoJson("ListGroups", """
                { "UserPoolId": "%s", "Limit": 0 }
                """.formatted(pagedPoolId)).path("Groups").size());
        cognitoAction("ListGroups", """
                { "UserPoolId": "%s", "Limit": 61 }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("1 validation error detected: Value '61' at 'limit' failed to satisfy "
                        + "constraint: Member must have value less than or equal to 60"));
        cognitoAction("ListGroups", """
                { "UserPoolId": "%s", "NextToken": "" }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        cognitoAction("ListGroups", """
                { "UserPoolId": "%s", "NextToken": "%s" }
                """.formatted(poolId, first.path("NextToken").asString()))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo(INVALID_LIST_GROUPS_TOKEN));
        cognitoAction("ListGroups", """
                { "UserPoolId": "%s", "NextToken": "not-a-token" }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo(INVALID_LIST_GROUPS_TOKEN));
    }

    @Test
    @Order(63)
    void listUsersInGroupPagesByLimitAndNextToken() throws Exception {
        String pagedPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "PagedGroupMembersPool" }
                """).path("UserPool").path("Id").asString();
        cognitoJson("CreateGroup", """
                { "UserPoolId": "%s", "GroupName": "members" }
                """.formatted(pagedPoolId));
        for (String name : List.of("carol", "alice", "bob")) {
            cognitoJson("AdminCreateUser", """
                    { "UserPoolId": "%s", "Username": "%s" }
                    """.formatted(pagedPoolId, name));
            cognitoJson("AdminAddUserToGroup", """
                    { "UserPoolId": "%s", "GroupName": "members", "Username": "%s" }
                    """.formatted(pagedPoolId, name));
        }

        JsonNode first = cognitoJson("ListUsersInGroup", """
                { "UserPoolId": "%s", "GroupName": "members", "Limit": 2 }
                """.formatted(pagedPoolId));
        assertEquals(2, first.path("Users").size());
        assertEquals("alice", first.path("Users").get(0).path("Username").asString());
        assertEquals("bob", first.path("Users").get(1).path("Username").asString());

        JsonNode second = cognitoJson("ListUsersInGroup", """
                { "UserPoolId": "%s", "GroupName": "members", "Limit": 2, "NextToken": "%s" }
                """.formatted(pagedPoolId, first.path("NextToken").asString()));
        assertEquals(1, second.path("Users").size());
        assertEquals("carol", second.path("Users").get(0).path("Username").asString());
        assertFalse(second.has("NextToken"));

        cognitoAction("ListUsersInGroup", """
                { "UserPoolId": "%s", "GroupName": "members", "Limit": -1 }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        cognitoAction("ListUsersInGroup", """
                { "UserPoolId": "%s", "GroupName": "members", "NextToken": "not-a-token" }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Invalid NextToken"));

        cognitoJson("CreateGroup", """
                { "UserPoolId": "%s", "GroupName": "members:extra" }
                """.formatted(pagedPoolId));
        for (String name : List.of("alice", "bob")) {
            cognitoJson("AdminAddUserToGroup", """
                    { "UserPoolId": "%s", "GroupName": "members:extra", "Username": "%s" }
                    """.formatted(pagedPoolId, name));
        }
        JsonNode otherGroupPage = cognitoJson("ListUsersInGroup", """
                { "UserPoolId": "%s", "GroupName": "members:extra", "Limit": 1 }
                """.formatted(pagedPoolId));
        cognitoAction("ListUsersInGroup", """
                { "UserPoolId": "%s", "GroupName": "members", "NextToken": "%s" }
                """.formatted(pagedPoolId, otherGroupPage.path("NextToken").asString()))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Invalid NextToken"));
    }

    @Test
    @Order(63)
    void listUserPoolsPagesByMaxResultsAndNextToken() throws Exception {
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            created.add(cognitoJson("CreateUserPool", """
                    { "PoolName": "PagedPool%d" }
                    """.formatted(i)).path("UserPool").path("Id").asString());
        }

        List<String> listed = new ArrayList<>();
        String token = null;
        do {
            String tokenMember = token == null ? "" : ", \"NextToken\": \"" + token + "\"";
            JsonNode page = cognitoJson("ListUserPools", "{ \"MaxResults\": 2" + tokenMember + " }");
            assertTrue(page.path("UserPools").size() <= 2, "a page holds at most MaxResults pools");
            page.path("UserPools").forEach(pool -> listed.add(pool.path("Id").asString()));
            token = page.path("NextToken").isMissingNode() ? null : page.path("NextToken").asString();
        } while (token != null);

        assertEquals(new HashSet<>(listed).size(), listed.size(), "no pool is listed twice");
        assertTrue(listed.containsAll(created), "every pool is reached by paging");

        cognitoAction("ListUserPools", "{ \"MaxResults\": 0 }")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        cognitoAction("ListUserPools", "{ \"MaxResults\": 61 }")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("1 validation error detected: Value '61' at 'maxResults' failed to "
                        + "satisfy constraint: Member must have value less than or equal to 60"));
        cognitoAction("ListUserPools", "{ \"MaxResults\": 2, \"NextToken\": \"not-a-token\" }")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Invalid pagination token given."));
        cognitoAction("ListUserPools", "{}")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("1 validation error detected: Value null at 'maxResults' failed to "
                        + "satisfy constraint: Member must not be null"));
    }

    @Test
    @Order(63)
    void listUserPoolClientsPagesByMaxResultsAndNextToken() throws Exception {
        String pagedPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "PagedClientsPool" }
                """).path("UserPool").path("Id").asString();
        Set<String> created = new HashSet<>();
        for (String name : List.of("one", "two", "three")) {
            created.add(cognitoJson("CreateUserPoolClient", """
                    { "UserPoolId": "%s", "ClientName": "%s" }
                    """.formatted(pagedPoolId, name)).path("UserPoolClient").path("ClientId").asString());
        }

        JsonNode first = cognitoJson("ListUserPoolClients", """
                { "UserPoolId": "%s", "MaxResults": 2 }
                """.formatted(pagedPoolId));
        assertEquals(2, first.path("UserPoolClients").size());
        JsonNode second = cognitoJson("ListUserPoolClients", """
                { "UserPoolId": "%s", "MaxResults": 2, "NextToken": "%s" }
                """.formatted(pagedPoolId, first.path("NextToken").asString()));
        assertEquals(1, second.path("UserPoolClients").size());
        assertFalse(second.has("NextToken"));
        Set<String> listed = new HashSet<>();
        first.path("UserPoolClients").forEach(c -> listed.add(c.path("ClientId").asString()));
        second.path("UserPoolClients").forEach(c -> listed.add(c.path("ClientId").asString()));
        assertEquals(created, listed);

        cognitoAction("ListUserPoolClients", """
                { "UserPoolId": "%s", "MaxResults": 0 }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        cognitoAction("ListUserPoolClients", """
                { "UserPoolId": "%s", "NextToken": "" }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("2 validation errors detected: Value '' at 'nextToken' failed to "
                        + "satisfy constraint: Member must satisfy regular expression pattern: [\\S]+; Value '' at "
                        + "'nextToken' failed to satisfy constraint: Member must have length greater than or "
                        + "equal to 1"));
        cognitoAction("ListUserPoolClients", """
                { "UserPoolId": "%s", "NextToken": "a b" }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("1 validation error detected: Value 'a b' at 'nextToken' failed to "
                        + "satisfy constraint: Member must satisfy regular expression pattern: [\\S]+"));
        String otherPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "OtherPagedClientsPool" }
                """).path("UserPool").path("Id").asString();
        cognitoAction("ListUserPoolClients", """
                { "UserPoolId": "%s", "NextToken": "%s" }
                """.formatted(otherPoolId, first.path("NextToken").asString()))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(63)
    void listResourceServersPagesByMaxResultsAndNextToken() throws Exception {
        String pagedPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "PagedResourceServersPool" }
                """).path("UserPool").path("Id").asString();
        for (String identifier : List.of("gamma", "alpha", "beta")) {
            cognitoJson("CreateResourceServer", """
                    { "UserPoolId": "%s", "Identifier": "%s", "Name": "%s" }
                    """.formatted(pagedPoolId, identifier, identifier));
        }

        JsonNode first = cognitoJson("ListResourceServers", """
                { "UserPoolId": "%s", "MaxResults": 2 }
                """.formatted(pagedPoolId));
        assertEquals(2, first.path("ResourceServers").size());
        assertEquals("alpha", first.path("ResourceServers").get(0).path("Identifier").asString());
        assertEquals("beta", first.path("ResourceServers").get(1).path("Identifier").asString());
        JsonNode second = cognitoJson("ListResourceServers", """
                { "UserPoolId": "%s", "MaxResults": 2, "NextToken": "%s" }
                """.formatted(pagedPoolId, first.path("NextToken").asString()));
        assertEquals(1, second.path("ResourceServers").size());
        assertEquals("gamma", second.path("ResourceServers").get(0).path("Identifier").asString());
        assertFalse(second.has("NextToken"));

        cognitoAction("ListResourceServers", """
                { "UserPoolId": "%s", "MaxResults": 51 }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("1 validation error detected: Value '51' at 'maxResults' failed to "
                        + "satisfy constraint: Member must have value less than or equal to 50"));
    }

    @Test
    @Order(63)
    void listResourceServersKeepsPoolsWhoseIdsShareAPrefixApart() throws Exception {
        String pinnedId = "us-east-1_pagedprefix";
        String prefixedId = pinnedId + "::other";
        for (String id : List.of(pinnedId, prefixedId)) {
            cognitoJson("CreateUserPool", """
                    { "PoolName": "PrefixPool", "UserPoolTags": {"floci:override-id": "%s"} }
                    """.formatted(id));
            for (String identifier : List.of("alpha", "beta")) {
                cognitoJson("CreateResourceServer", """
                        { "UserPoolId": "%s", "Identifier": "%s", "Name": "%s" }
                        """.formatted(id, identifier, identifier));
            }
        }

        JsonNode servers = cognitoJson("ListResourceServers", """
                { "UserPoolId": "%s" }
                """.formatted(pinnedId)).path("ResourceServers");
        assertEquals(2, servers.size());
        servers.forEach(server -> assertEquals(pinnedId, server.path("UserPoolId").asString()));

        JsonNode prefixedPage = cognitoJson("ListResourceServers", """
                { "UserPoolId": "%s", "MaxResults": 1 }
                """.formatted(prefixedId));
        cognitoAction("ListResourceServers", """
                { "UserPoolId": "%s", "NextToken": "%s" }
                """.formatted(pinnedId, prefixedPage.path("NextToken").asString()))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(63)
    void listIdentityProvidersPagesByMaxResultsAndNextToken() throws Exception {
        String pagedPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "PagedProvidersPool" }
                """).path("UserPool").path("Id").asString();
        for (String name : List.of("Gamma", "Alpha", "Beta")) {
            cognitoJson("CreateIdentityProvider", """
                    {
                      "UserPoolId": "%s",
                      "ProviderName": "%s",
                      "ProviderType": "OIDC",
                      "ProviderDetails": {
                        "client_id": "paged-client",
                        "attributes_request_method": "GET",
                        "oidc_issuer": "https://issuer.example.com",
                        "authorize_scopes": "openid"
                      }
                    }
                    """.formatted(pagedPoolId, name));
        }

        JsonNode first = cognitoJson("ListIdentityProviders", """
                { "UserPoolId": "%s", "MaxResults": 2 }
                """.formatted(pagedPoolId));
        assertEquals(2, first.path("Providers").size());
        assertEquals("Alpha", first.path("Providers").get(0).path("ProviderName").asString());
        assertEquals("Beta", first.path("Providers").get(1).path("ProviderName").asString());
        JsonNode second = cognitoJson("ListIdentityProviders", """
                { "UserPoolId": "%s", "MaxResults": 2, "NextToken": "%s" }
                """.formatted(pagedPoolId, first.path("NextToken").asString()));
        assertEquals(1, second.path("Providers").size());
        assertEquals("Gamma", second.path("Providers").get(0).path("ProviderName").asString());
        assertFalse(second.has("NextToken"));

        assertEquals(3, cognitoJson("ListIdentityProviders", """
                { "UserPoolId": "%s", "MaxResults": 0 }
                """.formatted(pagedPoolId)).path("Providers").size());
        cognitoAction("ListIdentityProviders", """
                { "UserPoolId": "%s", "MaxResults": 61 }
                """.formatted(pagedPoolId))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(64)
    void listUsersStatusFiltersFollowTheEnabledFlagAndTheUserStatus() throws Exception {
        String statusPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "StatusFilterPool" }
                """).path("UserPool").path("Id").asString();
        for (String name : List.of("active", "pending", "blocked")) {
            cognitoJson("AdminCreateUser", """
                    { "UserPoolId": "%s", "Username": "%s", "MessageAction": "SUPPRESS" }
                    """.formatted(statusPoolId, name));
        }
        for (String name : List.of("active", "blocked")) {
            setPermanentPassword(statusPoolId, name);
        }
        cognitoJson("AdminDisableUser", """
                { "UserPoolId": "%s", "Username": "blocked" }
                """.formatted(statusPoolId));

        // status is the enabled flag, Enabled or Disabled, matched case-sensitively.
        assertEquals(Set.of("blocked"), listUserNames(statusPoolId, "status = \\\"Disabled\\\""));
        assertEquals(Set.of("active", "pending"), listUserNames(statusPoolId, "status = \\\"Enabled\\\""));
        assertEquals(Set.of(), listUserNames(statusPoolId, "status = \\\"disabled\\\""));
        // cognito:user_status is the user's status, matched case-insensitively.
        assertEquals(Set.of("pending"),
                listUserNames(statusPoolId, "cognito:user_status = \\\"FORCE_CHANGE_PASSWORD\\\""));
        assertEquals(Set.of("pending"),
                listUserNames(statusPoolId, "cognito:user_status = \\\"force_change_password\\\""));
        assertEquals(Set.of("active", "blocked"),
                listUserNames(statusPoolId, "cognito:user_status = \\\"CONFIRMED\\\""));
        // The same rules hold for a prefix match.
        assertEquals(Set.of("blocked"), listUserNames(statusPoolId, "status ^= \\\"Dis\\\""));
        assertEquals(Set.of(), listUserNames(statusPoolId, "status ^= \\\"dis\\\""));
        assertEquals(Set.of("pending"), listUserNames(statusPoolId, "cognito:user_status ^= \\\"force_\\\""));

        setPermanentPassword(statusPoolId, "pending");
        cognitoJson("AdminEnableUser", """
                { "UserPoolId": "%s", "Username": "blocked" }
                """.formatted(statusPoolId));

        assertEquals(Set.of(), listUserNames(statusPoolId, "status = \\\"Disabled\\\""));
        assertEquals(Set.of("active", "pending", "blocked"),
                listUserNames(statusPoolId, "status = \\\"Enabled\\\""));
        assertEquals(Set.of("active", "pending", "blocked"),
                listUserNames(statusPoolId, "cognito:user_status = \\\"CONFIRMED\\\""));
    }

    private static void setPermanentPassword(String poolId, String username) throws Exception {
        cognitoJson("AdminSetUserPassword", """
                { "UserPoolId": "%s", "Username": "%s", "Password": "Perm4nent!Pass", "Permanent": true }
                """.formatted(poolId, username));
    }

    private static Set<String> listUserNames(String poolId, String filter) throws Exception {
        JsonNode users = cognitoJson("ListUsers", """
                { "UserPoolId": "%s", "Filter": "%s" }
                """.formatted(poolId, filter)).path("Users");
        Set<String> names = new HashSet<>();
        for (JsonNode user : users) {
            names.add(user.path("Username").asString());
        }
        return names;
    }

    // ── Issue #234: GetTokensFromRefreshToken ────────────────────────────

    @Test
    @Order(70)
    void getTokensFromRefreshTokenReturnsAccessAndIdToken() throws Exception {
        JsonNode authResp = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        String refreshToken = authResp.path("AuthenticationResult").path("RefreshToken").asString();
        assertNotNull(refreshToken);

        JsonNode refreshResp = cognitoJson("GetTokensFromRefreshToken", """
                {
                  "ClientId": "%s",
                  "RefreshToken": "%s"
                }
                """.formatted(clientId, refreshToken));

        assertNotNull(refreshResp.path("AuthenticationResult").path("AccessToken").asString(null));
        assertNotNull(refreshResp.path("AuthenticationResult").path("IdToken").asString(null));
        assertTrue(refreshResp.path("AuthenticationResult").path("RefreshToken").isMissingNode(),
                "GetTokensFromRefreshToken should not return a new RefreshToken");
    }

    @Test
    @Order(71)
    void refreshTokenAuthFlowReturnsNewTokens() throws Exception {
        JsonNode authResp = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        String refreshToken = authResp.path("AuthenticationResult").path("RefreshToken").asString();

        JsonNode refreshed = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "REFRESH_TOKEN_AUTH",
                  "AuthParameters": { "REFRESH_TOKEN": "%s" }
                }
                """.formatted(clientId, refreshToken));

        assertNotNull(refreshed.path("AuthenticationResult").path("AccessToken").asString(null));
        assertNotNull(refreshed.path("AuthenticationResult").path("IdToken").asString(null));
    }

    // ── Client Secrets ────────────────────────────────────────────────

    /** Not the client of the sign-ins above: a client that was given a secret has to prove it. */
    private static String secretsClientId;
    private static String clientSecretId1;
    private static String clientSecretId2;

    @Test
    @Order(80)
    void listUserPoolClientSecretsInitiallyEmpty() throws Exception {
        secretsClientId = cognitoJson("CreateUserPoolClient", """
                { "UserPoolId": "%s", "ClientName": "client-secrets" }
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        JsonNode resp = cognitoJson("ListUserPoolClientSecrets", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, poolId));
        assertEquals(0, resp.path("ClientSecrets").size());
    }

    @ParameterizedTest
    @Order(81)
    @MethodSource("generateInvalidUserPoolSecret")
    void addUserPoolClientSecretInvalid(String clientSecret) {
        cognitoAction("AddUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s",
                  "ClientSecret": "%s"
                }
                """.formatted(secretsClientId, poolId, clientSecret))
                .then()
                .statusCode(400);
    }

    public static Stream<Arguments> generateInvalidUserPoolSecret() {
        return Stream.of(
            Arguments.of("a".repeat(23)), // too short
            Arguments.of("a".repeat(65)), // too large
            Arguments.of("$".repeat(32)) // contains invalid characters
        );
    }

    @Test
    @Order(82)
    void addUserPoolClientSecretAutoGeneratesValue() throws Exception {
        JsonNode resp = cognitoJson("AddUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, poolId));
        JsonNode clientSecretDescriptor = resp.path("ClientSecretDescriptor");
        clientSecretId1 = clientSecretDescriptor.path("ClientSecretId").asString();
        assertNotNull(clientSecretId1);
        assertTrue(clientSecretId1.startsWith(secretsClientId + "--"),
                "ClientSecretId should be prefixed with the ClientId");
        assertNotNull(clientSecretDescriptor.path("ClientSecretValue").asString(null),
                "Auto-generated secret should include ClientSecretValue in response");
        assertTrue(clientSecretDescriptor.path("ClientSecretCreateDate").asLong() > 0);
    }

    @Test
    @Order(83)
    void addUserPoolClientSecretWithExplicitValue() throws Exception {
        String clientSecretValue = UUID.randomUUID().toString().replaceAll("-", "");
        JsonNode resp = cognitoJson("AddUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s",
                  "ClientSecret": "%s"
                }
                """.formatted(secretsClientId, poolId, clientSecretValue));
        clientSecretId2 = resp.path("ClientSecretDescriptor").path("ClientSecretId").asString();
        assertNotNull(clientSecretId2);
        assertTrue(resp.path("ClientSecretDescriptor").path("ClientSecretValue").isMissingNode(),
                "Explicit secret should not include ClientSecretValue in response");
    }

    @Test
    @Order(84)
    void listUserPoolClientSecretsReturnsTwo() throws Exception {
        JsonNode resp = cognitoJson("ListUserPoolClientSecrets", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, poolId));
        assertEquals(2, resp.path("ClientSecrets").size());
    }

    @Test
    @Order(85)
    void addUserPoolClientSecretExceedsLimit() {
        cognitoAction("AddUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, poolId))
                .then()
                .statusCode(400);
    }

    @Test
    @Order(86)
    void deleteUserPoolClientSecretNotFound() {
        cognitoAction("DeleteUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "ClientSecretId": "nonexistent",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, poolId))
                .then()
                .statusCode(400);
    }

    @Test
    @Order(87)
    void deleteUserPoolClientSecretCannotDeleteOnlyOne() {
        cognitoAction("DeleteUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "ClientSecretId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, clientSecretId1, poolId))
                .then()
                .statusCode(200);

        cognitoAction("DeleteUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "ClientSecretId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, clientSecretId2, poolId))
                .then()
                .statusCode(400);
    }

    @Test
    @Order(88)
    void listUserPoolClientSecretsAfterDelete() throws Exception {
        JsonNode resp = cognitoJson("ListUserPoolClientSecrets", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(secretsClientId, poolId));
        assertEquals(1, resp.path("ClientSecrets").size());
        assertEquals(clientSecretId2, resp.path("ClientSecrets").get(0).path("ClientSecretId").asString());
    }

    @Test
    @Order(89)
    void fullRotateScenario() throws Exception {
        // Set up a resource server so the OAuth client_credentials flow has valid scopes
        cognitoJson("CreateResourceServer", """
                {
                  "UserPoolId": "%s",
                  "Identifier": "api",
                  "Name": "API",
                  "Scopes": [
                    { "ScopeName": "read", "ScopeDescription": "Read access" }
                  ]
                }
                """.formatted(poolId));

        // Create a confidential client with client_credentials flow enabled
        JsonNode clientResp = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "rotation-client",
                  "GenerateSecret": true,
                  "AllowedOAuthFlowsUserPoolClient": true,
                  "AllowedOAuthFlows": ["client_credentials"],
                  "AllowedOAuthScopes": ["api/read"]
                }
                """.formatted(poolId));
        String rotClientId = clientResp.path("UserPoolClient").path("ClientId").asString();
        String secret1Value = clientResp.path("UserPoolClient").path("ClientSecret").asString();

        // client-secret-1 is still valid — authenticate with client-credentials successfully
        oauthToken(rotClientId, secret1Value).then().statusCode(200);

        // grab secret-1's ID so we can delete it later
        JsonNode secrets = cognitoJson("ListUserPoolClientSecrets", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(rotClientId, poolId));
        assertEquals(1, secrets.path("ClientSecrets").size());
        String secret1Id = secrets.path("ClientSecrets").get(0).path("ClientSecretId").asString();

        // add new client-secret (auto-generated)
        JsonNode addResp = cognitoJson("AddUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(rotClientId, poolId));
        String secret2Value = addResp.path("ClientSecretDescriptor")
                .path("ClientSecretValue").asString();
        assertNotNull(secret2Value);

        // authenticate with new client-credentials successfully
        oauthToken(rotClientId, secret2Value).then().statusCode(200);

        // delete client-credentials 1
        cognitoAction("DeleteUserPoolClientSecret", """
                {
                  "ClientId": "%s",
                  "ClientSecretId": "%s",
                  "UserPoolId": "%s"
                }
                """.formatted(rotClientId, secret1Id, poolId))
                .then()
                .statusCode(200);

        // authentication with client credentials 1 fails
        oauthToken(rotClientId, secret1Value).then().statusCode(400);

        // secret 2 still works after rotation
        oauthToken(rotClientId, secret2Value).then().statusCode(200);
    }

    @Test
    @Order(90)
    void adminResetUserPasswordBlocksAuth() {
        // 1. Reset the user's password
        cognitoAction("AdminResetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(poolId, USERNAME))
                .then()
                .statusCode(200);

        // 2. Authentication should now fail with PasswordResetRequiredException
        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(clientId, USERNAME, PASSWORD))
                .then()
                .statusCode(400)
                .body("__type", Matchers.containsString("PasswordResetRequiredException"));

        // 3. Admin sets a new password
        String newPassword = "NewPassword123!";
        cognitoAction("AdminSetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "Password": "%s",
                  "Permanent": true
                }
                """.formatted(poolId, USERNAME, newPassword))
                .then()
                .statusCode(200);

        // 4. Authentication works again with new password
        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(clientId, USERNAME, newPassword))
                .then()
                .statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ConfirmSignUp", "AdminConfirmSignUp"})
    @Order(91)
    void confirmSignUpRejectsAnAdminCreatedUserWithoutChangingStatus(String action) throws Exception {
        String localPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "ConfirmSignUpInviteStatusPool" }
                """).path("UserPool").path("Id").asString();
        String localClientId = null;
        if ("ConfirmSignUp".equals(action)) {
            localClientId = cognitoJson("CreateUserPoolClient", """
                    { "UserPoolId": "%s", "ClientName": "invite-status-client" }
                    """.formatted(localPoolId)).path("UserPoolClient").path("ClientId").asString();
        }
        String testUser = "invitee+" + UUID.randomUUID() + "@example.com";
        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "TemporaryPassword": "TempPass123!",
                  "MessageAction": "SUPPRESS"
                }
                """.formatted(localPoolId, testUser))
                .then()
                .statusCode(200)
                .body("User.UserStatus", equalTo("FORCE_CHANGE_PASSWORD"));

        String userRequest = """
                { "UserPoolId": "%s", "Username": "%s" }
                """.formatted(localPoolId, testUser);
        String confirmationRequest = "ConfirmSignUp".equals(action) ? """
                { "ClientId": "%s", "Username": "%s", "ConfirmationCode": "123456" }
                """.formatted(localClientId, testUser) : userRequest;
        cognitoAction(action, confirmationRequest)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo(
                        "User cannot be confirmed. Current status is FORCE_CHANGE_PASSWORD"));

        JsonNode user = cognitoJson("AdminGetUser", userRequest);
        assertEquals("FORCE_CHANGE_PASSWORD", user.path("UserStatus").asString());
    }

    @Test
    @Order(91)
    void adminConfirmSignUp() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "AdminConfirmSignUpPool"
                }
                """);
        String localPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "admin-confirm-sign-up-client"
                }
                """.formatted(localPoolId));
        String localClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String testUser = "unconfirmed+" + UUID.randomUUID() + "@example.com";
        // SignUp user - initially UNCONFIRMED
        cognitoJson("SignUp", """
                {
                  "ClientId": "%s",
                  "Username": "%s",
                  "Password": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" }
                  ]
                }
                """.formatted(localClientId, testUser, PASSWORD, testUser));

        // Get user details to verify user status is UNCONFIRMED
        JsonNode userResp = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(localPoolId, testUser));
        assertEquals("UNCONFIRMED", userResp.path("UserStatus").asString());

        // Admin confirms user
        cognitoAction("AdminConfirmSignUp", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(localPoolId, testUser))
                .then()
                .statusCode(200);

        // Get user details to verify user status is CONFIRMED
        JsonNode userRespConfirmed = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(localPoolId, testUser));
        assertEquals("CONFIRMED", userRespConfirmed.path("UserStatus").asString());
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private static Response oauthToken(String oauthClientId, String oauthClientSecret) {
        return given()
                .formParam("grant_type", "client_credentials")
                .formParam("client_id", oauthClientId)
                .formParam("client_secret", oauthClientSecret)
        .when()
                .post("/cognito-idp/oauth2/token");
    }

    @Test
    @Order(91)
    void adminCreateUserWithMessageActionResendRefreshesExistingUser() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                { "PoolName": "ResendPool" }
                """);
        String resendPoolId = poolResponse.path("UserPool").path("Id").asString();
        String resendUser = "resend-" + UUID.randomUUID();

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "TemporaryPassword": "TempPass1!",
                  "UserAttributes": [ { "Name": "email", "Value": "resend@example.com" } ]
                }
                """.formatted(resendPoolId, resendUser))
                .then()
                .statusCode(200);

        JsonNode resent = cognitoJson("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "MessageAction": "RESEND",
                  "UserAttributes": [ { "Name": "email", "Value": "resend@example.com" } ]
                }
                """.formatted(resendPoolId, resendUser));

        assertEquals("FORCE_CHANGE_PASSWORD",
                resent.path("User").path("UserStatus").asString());
    }

    @Test
    @Order(92)
    void addCustomAttributesAndSchemaIsUpdated() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "SchemaTestPool"
                }
                """);
        String customPoolId = poolResponse.path("UserPool").path("Id").asString();

        cognitoAction("AddCustomAttributes", """
                {
                  "UserPoolId": "%s",
                  "CustomAttributes": [
                    {
                      "Name": "location",
                      "AttributeDataType": "String",
                      "Mutable": true
                    },
                    {
                      "Name": "custom:hobby",
                      "AttributeDataType": "String",
                      "Mutable": true
                    }
                  ]
                }
                """.formatted(customPoolId))
                .then()
                .statusCode(200);

        JsonNode describeResponse = cognitoJson("DescribeUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(customPoolId));

        JsonNode schema = describeResponse.path("UserPool").path("SchemaAttributes");
        assertTrue(schema.isArray());

        boolean hasLocation = false;
        boolean hasHobby = false;
        for (JsonNode attr : schema) {
            String name = attr.path("Name").asString();
            if ("custom:location".equals(name)) {
                hasLocation = true;
            } else if ("custom:hobby".equals(name)) {
                hasHobby = true;
            }
        }
        assertTrue(hasLocation, "custom:location should be in the user pool schema");
        assertTrue(hasHobby, "custom:hobby should be in the user pool schema");
    }

    @Test
    @Order(93)
    void addCustomAttributesValidationAndDeveloperPrefix() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "SchemaValidationPool"
                }
                """);
        String poolId = poolResponse.path("UserPool").path("Id").asString();

        // 1. Happy path developer attribute
        cognitoAction("AddCustomAttributes", """
                {
                  "UserPoolId": "%s",
                  "CustomAttributes": [
                    {
                      "Name": "devattr",
                      "AttributeDataType": "String",
                      "DeveloperOnlyAttribute": true
                    }
                  ]
                }
                """.formatted(poolId))
                .then()
                .statusCode(200);

        JsonNode describeResponse = cognitoJson("DescribeUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(poolId));

        JsonNode schema = describeResponse.path("UserPool").path("SchemaAttributes");
        boolean hasDevAttr = false;
        for (JsonNode attr : schema) {
            if ("dev:devattr".equals(attr.path("Name").asString())) {
                hasDevAttr = true;
                break;
            }
        }
        assertTrue(hasDevAttr, "dev:devattr should be in the user pool schema with dev: prefix");

        // 2. Reject duplicate attribute
        cognitoAction("AddCustomAttributes", """
                {
                  "UserPoolId": "%s",
                  "CustomAttributes": [
                    {
                      "Name": "devattr",
                      "AttributeDataType": "String",
                      "DeveloperOnlyAttribute": true
                    }
                  ]
                }
                """.formatted(poolId))
                .then()
                .statusCode(400);

        // 3. Reject name longer than 20 characters (after stripping prefix)
        cognitoAction("AddCustomAttributes", """
                {
                  "UserPoolId": "%s",
                  "CustomAttributes": [
                    {
                      "Name": "custom:thisNameIsWayTooLongForCognitoAttributeLimits",
                      "AttributeDataType": "String"
                    }
                  ]
                }
                """.formatted(poolId))
                .then()
                .statusCode(400);

        // 4. Reject empty attributes list
        cognitoAction("AddCustomAttributes", """
                {
                  "UserPoolId": "%s",
                  "CustomAttributes": []
                }
                """.formatted(poolId))
                .then()
                .statusCode(400);
    }

    @Test
    @Order(94)
    void deleteUserAttributesAndVerifyDeleted() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "DeleteAttrPool"
                }
                """);
        String delPoolId = poolResponse.path("UserPool").path("Id").asString();

        cognitoAction("AddCustomAttributes", """
                {
                  "UserPoolId": "%s",
                  "CustomAttributes": [
                    { "Name": "age", "AttributeDataType": "String", "Mutable": true },
                    { "Name": "gender", "AttributeDataType": "String", "Mutable": true }
                  ]
                }
                """.formatted(delPoolId)).then().statusCode(200);

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "del-client",
                  "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH"]
                }
                """.formatted(delPoolId));
        String delClientId = clientResponse.path("UserPoolClient").path("ClientId").asString();

        String delUser = "user-" + UUID.randomUUID();
        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "user@example.com" },
                    { "Name": "custom:age", "Value": "30" },
                    { "Name": "custom:gender", "Value": "female" }
                  ]
                }
                """.formatted(delPoolId, delUser))
                .then()
                .statusCode(200);

        cognitoAction("AdminSetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "Password": "Password123!",
                  "Permanent": true
                }
                """.formatted(delPoolId, delUser))
                .then()
                .statusCode(200);

        // Delete custom:age via AdminDeleteUserAttributes
        cognitoAction("AdminDeleteUserAttributes", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributeNames": [ "custom:age" ]
                }
                """.formatted(delPoolId, delUser))
                .then()
                .statusCode(200);

        JsonNode userResp = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(delPoolId, delUser));

        boolean hasAge = false;
        boolean hasGender = false;
        for (JsonNode attr : userResp.path("UserAttributes")) {
            String name = attr.path("Name").asString();
            if ("custom:age".equals(name)) {
                hasAge = true;
            } else if ("custom:gender".equals(name)) {
                hasGender = true;
            }
        }
        assertFalse(hasAge, "custom:age should be deleted");
        assertTrue(hasGender, "custom:gender should still be present");

        // Authenticate to get access token
        JsonNode auth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "Password123!"
                  }
                }
                """.formatted(delClientId, delUser));
        String accessToken = auth.path("AuthenticationResult").path("AccessToken").asString();
        assertNotNull(accessToken);

        // Delete custom:gender via DeleteUserAttributes
        cognitoAction("DeleteUserAttributes", """
                {
                  "AccessToken": "%s",
                  "UserAttributeNames": [ "custom:gender" ]
                }
                """.formatted(accessToken))
                .then()
                .statusCode(200);

        // Get user using AccessToken
        JsonNode getResponse = cognitoJson("GetUser", """
                {
                  "AccessToken": "%s"
                }
                """.formatted(accessToken));

        boolean hasGenderAfterDelete = false;
        for (JsonNode attr : getResponse.path("UserAttributes")) {
            if ("custom:gender".equals(attr.path("Name").asString())) {
                hasGenderAfterDelete = true;
            }
        }
        assertFalse(hasGenderAfterDelete, "custom:gender should be deleted");
    }

    // =========================================================================
    // Issue #1306 — User pool client extended configuration and token validity
    // =========================================================================

    @Test
    @Order(95)
    void userPoolClientPersistsExtendedConfigurationFields() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "ExtendedClientPool"
                }
                """);
        String extendedPoolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode createResp = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "extended-client",
                  "GenerateSecret": true,
                  "AllowedOAuthFlowsUserPoolClient": true,
                  "AllowedOAuthFlows": ["code"],
                  "AllowedOAuthScopes": ["aws.cognito.signin.user.admin", "openid"],
                  "AnalyticsConfiguration": {
                    "ApplicationId": "d70b2ba36a8c4dc5a04a0451a31a1e12",
                    "ExternalId": "my-external-id",
                    "RoleArn": "arn:aws:iam::123456789012:role/test-cognitouserpool-role",
                    "UserDataShared": true
                  },
                  "CallbackURLs": ["https://example.com", "http://localhost", "myapp://example"],
                  "DefaultRedirectURI": "https://example.com",
                  "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"],
                  "AccessTokenValidity": 15,
                  "IdTokenValidity": 20,
                  "LogoutURLs": ["https://example.com/logout"],
                  "ReadAttributes": ["email", "address", "preferred_username"],
                  "RefreshTokenValidity": 7,
                  "TokenValidityUnits": {
                    "AccessToken": "minutes",
                    "IdToken": "minutes",
                    "RefreshToken": "days"
                  },
                  "RefreshTokenRotation": {
                    "Feature": "ENABLED",
                    "RetryGracePeriodSeconds": 30
                  },
                  "EnableTokenRevocation": true,
                  "PreventUserExistenceErrors": "ENABLED",
                  "SupportedIdentityProviders": ["COGNITO", "Google"],
                  "WriteAttributes": ["family_name", "email"]
                }
                """.formatted(extendedPoolId));

        JsonNode created = createResp.path("UserPoolClient");
        String extendedClientId = created.path("ClientId").asString();
        assertTrue(created.path("AllowedOAuthFlowsUserPoolClient").asBoolean());
        assertEquals(1, created.path("AllowedOAuthFlows").size());
        assertEquals("code", created.path("AllowedOAuthFlows").get(0).asString());
        assertEquals(2, created.path("AllowedOAuthScopes").size());
        assertEquals("d70b2ba36a8c4dc5a04a0451a31a1e12",
                created.path("AnalyticsConfiguration").path("ApplicationId").asString());
        assertEquals("my-external-id", created.path("AnalyticsConfiguration").path("ExternalId").asString());
        assertEquals("arn:aws:iam::123456789012:role/test-cognitouserpool-role",
                created.path("AnalyticsConfiguration").path("RoleArn").asString());
        assertTrue(created.path("AnalyticsConfiguration").path("UserDataShared").asBoolean());
        assertEquals(3, created.path("CallbackURLs").size());
        assertEquals("https://example.com", created.path("DefaultRedirectURI").asString());
        assertEquals(2, created.path("ExplicitAuthFlows").size());
        assertEquals(15, created.path("AccessTokenValidity").asInt());
        assertEquals(20, created.path("IdTokenValidity").asInt());
        assertEquals(1, created.path("LogoutURLs").size());
        assertEquals(3, created.path("ReadAttributes").size());
        assertEquals(7, created.path("RefreshTokenValidity").asInt());
        assertEquals("minutes", created.path("TokenValidityUnits").path("AccessToken").asString());
        assertEquals("minutes", created.path("TokenValidityUnits").path("IdToken").asString());
        assertEquals("days", created.path("TokenValidityUnits").path("RefreshToken").asString());
        assertEquals("ENABLED", created.path("RefreshTokenRotation").path("Feature").asString());
        assertEquals(30, created.path("RefreshTokenRotation").path("RetryGracePeriodSeconds").asInt());
        assertTrue(created.path("EnableTokenRevocation").asBoolean());
        assertEquals("ENABLED", created.path("PreventUserExistenceErrors").asString());
        assertEquals(2, created.path("SupportedIdentityProviders").size());
        assertEquals(2, created.path("WriteAttributes").size());

        cognitoJson("UpdateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s",
                  "AllowedOAuthFlowsUserPoolClient": true,
                  "AllowedOAuthFlows": ["implicit"],
                  "AllowedOAuthScopes": ["email"],
                  "AnalyticsConfiguration": {
                    "ApplicationId": "updated-app-id",
                    "ExternalId": "updated-external-id",
                    "RoleArn": "arn:aws:iam::123456789012:role/updated-role",
                    "UserDataShared": false
                  },
                  "CallbackURLs": ["https://updated.example.com/callback"],
                  "DefaultRedirectURI": "https://updated.example.com/callback",
                  "ExplicitAuthFlows": ["ALLOW_USER_SRP_AUTH"],
                  "AccessTokenValidity": 25,
                  "IdTokenValidity": 30,
                  "LogoutURLs": ["https://updated.example.com/logout"],
                  "ReadAttributes": ["email"],
                  "RefreshTokenValidity": 14,
                  "TokenValidityUnits": {
                    "AccessToken": "minutes",
                    "IdToken": "minutes",
                    "RefreshToken": "days"
                  },
                  "RefreshTokenRotation": {
                    "Feature": "DISABLED",
                    "RetryGracePeriodSeconds": 0
                  },
                  "EnableTokenRevocation": false,
                  "PreventUserExistenceErrors": "LEGACY",
                  "SupportedIdentityProviders": ["COGNITO"],
                  "WriteAttributes": ["email"]
                }
                """.formatted(extendedPoolId, extendedClientId));

        JsonNode describeResp = cognitoJson("DescribeUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientId": "%s"
                }
                """.formatted(extendedPoolId, extendedClientId));
        JsonNode described = describeResp.path("UserPoolClient");

        assertTrue(described.path("AllowedOAuthFlowsUserPoolClient").asBoolean());
        assertEquals(1, described.path("AllowedOAuthFlows").size());
        assertEquals("implicit", described.path("AllowedOAuthFlows").get(0).asString());
        assertEquals(1, described.path("AllowedOAuthScopes").size());
        assertEquals("email", described.path("AllowedOAuthScopes").get(0).asString());
        assertEquals("updated-app-id", described.path("AnalyticsConfiguration").path("ApplicationId").asString());
        assertEquals("updated-external-id", described.path("AnalyticsConfiguration").path("ExternalId").asString());
        assertEquals("arn:aws:iam::123456789012:role/updated-role",
                described.path("AnalyticsConfiguration").path("RoleArn").asString());
        assertFalse(described.path("AnalyticsConfiguration").path("UserDataShared").asBoolean());
        assertEquals(1, described.path("CallbackURLs").size());
        assertEquals("https://updated.example.com/callback", described.path("DefaultRedirectURI").asString());
        assertEquals(1, described.path("ExplicitAuthFlows").size());
        assertEquals("ALLOW_USER_SRP_AUTH", described.path("ExplicitAuthFlows").get(0).asString());
        assertEquals(25, described.path("AccessTokenValidity").asInt());
        assertEquals(30, described.path("IdTokenValidity").asInt());
        assertEquals(1, described.path("LogoutURLs").size());
        assertEquals(1, described.path("ReadAttributes").size());
        assertEquals(14, described.path("RefreshTokenValidity").asInt());
        assertEquals("minutes", described.path("TokenValidityUnits").path("AccessToken").asString());
        assertEquals("minutes", described.path("TokenValidityUnits").path("IdToken").asString());
        assertEquals("days", described.path("TokenValidityUnits").path("RefreshToken").asString());
        assertEquals("DISABLED", described.path("RefreshTokenRotation").path("Feature").asString());
        assertEquals(0, described.path("RefreshTokenRotation").path("RetryGracePeriodSeconds").asInt());
        assertFalse(described.path("EnableTokenRevocation").asBoolean());
        assertEquals("LEGACY", described.path("PreventUserExistenceErrors").asString());
        assertEquals(1, described.path("SupportedIdentityProviders").size());
        assertEquals("COGNITO", described.path("SupportedIdentityProviders").get(0).asString());
        assertEquals(1, described.path("WriteAttributes").size());
        assertEquals("email", described.path("WriteAttributes").get(0).asString());
    }

    @Test
    @Order(96)
    void createUserPoolClientRejectsInvalidTokenValidityConfiguration() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "InvalidTokenValidityPool"
                }
                """);
        String invalidPoolId = poolResponse.path("UserPool").path("Id").asString();

        cognitoAction("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "invalid-token-validity-client",
                  "AccessTokenValidity": -1,
                  "IdTokenValidity": 0,
                  "RefreshTokenValidity": -7,
                  "TokenValidityUnits": {
                    "AccessToken": "weeks",
                    "IdToken": "minutes",
                    "RefreshToken": "days"
                  }
                }
                """.formatted(invalidPoolId))
                .then()
                .statusCode(400);
    }

    /**
     * AWS: access and ID tokens "Must be set to a value between 5 minutes and 1 day", refresh tokens
     * "between 60 minutes and 3,650 days". The first two requests are the reproduction in #5147.
     */
    @Test
    @Order(96)
    void createAndUpdateUserPoolClientRejectTokenValidityOutsideAwsLimits() throws Exception {
        String limitsPoolId = cognitoJson("CreateUserPool", """
                {"PoolName": "TokenValidityLimitsPool"}
                """).path("UserPool").path("Id").asString();

        for (String validity : List.of(
                """
                "AccessTokenValidity": 1, "IdTokenValidity": 1,
                "TokenValidityUnits": {"AccessToken": "minutes", "IdToken": "minutes"}""",
                """
                "RefreshTokenValidity": 20, "TokenValidityUnits": {"RefreshToken": "minutes"}""",
                """
                "AccessTokenValidity": 25""")) {
            cognitoAction("CreateUserPoolClient", """
                    {"UserPoolId": "%s", "ClientName": "short-tokens", %s}
                    """.formatted(limitsPoolId, validity))
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"))
                    .body("message", equalTo("Invalid range for token validity."));
        }

        String limitsClientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId": "%s", "ClientName": "limit-tokens",
                 "AccessTokenValidity": 5, "IdTokenValidity": 1440, "RefreshTokenValidity": 60,
                 "TokenValidityUnits": {"AccessToken": "minutes", "IdToken": "minutes", "RefreshToken": "minutes"}}
                """.formatted(limitsPoolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoAction("UpdateUserPoolClient", """
                {"UserPoolId": "%s", "ClientId": "%s", "AccessTokenValidity": 4,
                 "TokenValidityUnits": {"AccessToken": "minutes"}}
                """.formatted(limitsPoolId, limitsClientId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Invalid range for token validity."));
    }

    @Test
    @Order(97)
    void createUserPoolClientRejectsInconsistentOAuthFlowConfiguration() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "InvalidOauthClientPool"
                }
                """);
        String invalidPoolId = poolResponse.path("UserPool").path("Id").asString();

        cognitoAction("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "invalid-oauth-client",
                  "AllowedOAuthFlowsUserPoolClient": false,
                  "AllowedOAuthFlows": ["code"],
                  "AllowedOAuthScopes": ["openid"],
                  "CallbackURLs": ["https://example.com/callback"],
                  "DefaultRedirectURI": "https://example.com/callback"
                }
                """.formatted(invalidPoolId))
                .then()
                .statusCode(400);
    }

    @Test
    @Order(98)
    void createUserPoolClientRejectsDefaultRedirectUriNotInCallbackUrls() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "InvalidRedirectClientPool"
                }
                """);
        String invalidPoolId = poolResponse.path("UserPool").path("Id").asString();

        cognitoAction("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "invalid-redirect-client",
                  "AllowedOAuthFlowsUserPoolClient": true,
                  "AllowedOAuthFlows": ["code"],
                  "AllowedOAuthScopes": ["openid"],
                  "CallbackURLs": ["https://example.com/callback"],
                  "DefaultRedirectURI": "https://different.example.com/callback"
                }
                """.formatted(invalidPoolId))
                .then()
                .statusCode(400);
    }

    @Test
    @Order(99)
    void configuredTokenValidityControlsAuthResultAndJwtExpiry() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "TokenValidityPool"
                }
                """);
        String validityPoolId = poolResponse.path("UserPool").path("Id").asString();
        String validityUsername = "validity+" + UUID.randomUUID() + "@example.com";
        String validityPassword = "Perm1234!";

        JsonNode clientResp = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "token-validity-client",
                  "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"],
                  "AccessTokenValidity": 15,
                  "IdTokenValidity": 20,
                  "RefreshTokenValidity": 7,
                  "TokenValidityUnits": {
                    "AccessToken": "minutes",
                    "IdToken": "minutes",
                    "RefreshToken": "days"
                  }
                }
                """.formatted(validityPoolId));
        String validityClientId = clientResp.path("UserPoolClient").path("ClientId").asString();

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "UserAttributes": [
                    { "Name": "email", "Value": "%s" },
                    { "Name": "email_verified", "Value": "true" }
                  ],
                  "MessageAction": "SUPPRESS"
                }
                """.formatted(validityPoolId, validityUsername, validityUsername))
                .then()
                .statusCode(200);

        cognitoAction("AdminSetUserPassword", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "Password": "%s",
                  "Permanent": true
                }
                """.formatted(validityPoolId, validityUsername, validityPassword))
                .then()
                .statusCode(200);

        JsonNode auth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(validityClientId, validityUsername, validityPassword));

        JsonNode result = auth.path("AuthenticationResult");
        JsonNode accessPayload = decodeJwtPayload(result.path("AccessToken").asString());
        JsonNode idPayload = decodeJwtPayload(result.path("IdToken").asString());

        assertEquals(900, result.path("ExpiresIn").asInt());
        assertEquals(900L, accessPayload.path("exp").asLong() - accessPayload.path("iat").asLong());
        assertEquals(1200L, idPayload.path("exp").asLong() - idPayload.path("iat").asLong());

        JsonNode refreshAuth = cognitoJson("GetTokensFromRefreshToken", """
                {
                  "ClientId": "%s",
                  "RefreshToken": "%s"
                }
                """.formatted(validityClientId, result.path("RefreshToken").asString()));
        JsonNode refreshResult = refreshAuth.path("AuthenticationResult");
        JsonNode refreshedAccessPayload = decodeJwtPayload(refreshResult.path("AccessToken").asString());
        JsonNode refreshedIdPayload = decodeJwtPayload(refreshResult.path("IdToken").asString());

        assertEquals(900, refreshResult.path("ExpiresIn").asInt());
        assertEquals(900L, refreshedAccessPayload.path("exp").asLong() - refreshedAccessPayload.path("iat").asLong());
        assertEquals(1200L, refreshedIdPayload.path("exp").asLong() - refreshedIdPayload.path("iat").asLong());
    }

    @Test
    @Order(100)
    void adminLinkProviderForUserSurfacesIdentityOnAdminGetUser() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "LinkProviderPool"
                }
                """);
        String linkPoolId = poolResponse.path("UserPool").path("Id").asString();
        String linkUsername = "linked+" + UUID.randomUUID() + "@example.com";

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s",
                  "MessageAction": "SUPPRESS"
                }
                """.formatted(linkPoolId, linkUsername))
                .then()
                .statusCode(200);

        cognitoAction("AdminLinkProviderForUser", """
                {
                  "UserPoolId": "%s",
                  "DestinationUser": {
                    "ProviderName": "Cognito",
                    "ProviderAttributeValue": "%s"
                  },
                  "SourceUser": {
                    "ProviderName": "Google",
                    "ProviderAttributeName": "Cognito_Subject",
                    "ProviderAttributeValue": "google-sub-1563"
                  }
                }
                """.formatted(linkPoolId, linkUsername))
                .then()
                .statusCode(200)
                .body(equalTo("{}"));

        JsonNode user = cognitoJson("AdminGetUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "%s"
                }
                """.formatted(linkPoolId, linkUsername));

        String identities = StreamSupport.stream(Spliterators.spliteratorUnknownSize(
                        user.path("UserAttributes").values().iterator(), 0), false)
                .filter(n -> "identities".equals(n.path("Name").asString()))
                .map(n -> n.path("Value").asString())
                .findFirst()
                .orElseThrow(() -> new AssertionError("identities attribute missing: " + user));
        JsonNode identity = OBJECT_MAPPER.readTree(identities).get(0);
        assertEquals("google-sub-1563", identity.path("userId").asString());
        assertEquals("Google", identity.path("providerName").asString());
        assertEquals("Google", identity.path("providerType").asString());
        assertTrue(identity.path("issuer").isNull());
        assertFalse(identity.path("primary").asBoolean());

        // The identity is this user's, so a new user of the pool cannot have it too.
        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "another@example.com",
                  "MessageAction": "SUPPRESS",
                  "UserAttributes": [{ "Name": "identities", "Value": %s }]
                }
                """.formatted(linkPoolId, OBJECT_MAPPER.writeValueAsString(identities)))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Cannot modify the non-mutable attribute identities"));
    }

    // ── Issue #2113: InitiateAuth REFRESH_TOKEN_AUTH rejects garbage tokens ─

    @Test
    @Order(101)
    void initiateAuthRefreshTokenAuthRejectsInvalidRefreshToken() {
        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "REFRESH_TOKEN_AUTH",
                  "AuthParameters": { "REFRESH_TOKEN": "invalid-refresh-token" }
                }
                """.formatted(clientId))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("NotAuthorizedException"));
    }

    @Test
    @Order(102)
    void initiateAuthRefreshTokenAuthRejectsUnknownWellFormedRefreshToken() {
        // Well-formed shape (poolId|username|clientId|iat|nonce) but for a user that
        // does not exist in this pool — must still be rejected, not silently accepted.
        String bogusToken = Base64.getEncoder().withoutPadding().encodeToString(
                (poolId + "|nonexistent-user|" + clientId + "|" + System.currentTimeMillis() + "|"
                        + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));

        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "REFRESH_TOKEN_AUTH",
                  "AuthParameters": { "REFRESH_TOKEN": "%s" }
                }
                """.formatted(clientId, bogusToken))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("NotAuthorizedException"));
    }

    @Test
    @Order(102)
    void initiateAuthRefreshTokenAuthRejectsTokenWithNonNumericIssuedAt() {
        // Well-formed shape (5 base64 parts), but the issued-at field is not a number.
        // Must fail with NotAuthorizedException, not a 500 from an unguarded parseLong.
        String bogusToken = Base64.getEncoder().withoutPadding().encodeToString(
                (poolId + "|" + USERNAME + "|" + clientId + "|not-a-number|"
                        + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));

        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "REFRESH_TOKEN_AUTH",
                  "AuthParameters": { "REFRESH_TOKEN": "%s" }
                }
                """.formatted(clientId, bogusToken))
                .then()
                .statusCode(400)
                .body("__type", Matchers.equalTo("NotAuthorizedException"));
    }

    /**
     * github.com/floci-io/floci/issues/2864: found while addressing review feedback on the
     * identity-provider version of this bug (#2858) - deleteUserPool cascaded to groups and
     * identity providers but not users or resource servers, so a pool id pinned with the
     * floci:override-id tag and recreated after delete inherited the deleted pool's users,
     * password hashes included. This is the more serious of the two orphan cases.
     */
    @Test
    @Order(103)
    void deletedUserPoolDoesNotLeaveOrphanedUsersForAReusedPoolId() throws Exception {
        String pinnedId = "us-east-1_userorph1";

        cognitoAction("CreateUserPool", """
                {
                  "PoolName": "UserOrphanPool",
                  "UserPoolTags": {"floci:override-id": "%s"}
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        cognitoAction("AdminCreateUser", """
                {
                  "UserPoolId": "%s",
                  "Username": "orphanuser",
                  "MessageAction": "SUPPRESS"
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        cognitoAction("DeleteUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        cognitoAction("CreateUserPool", """
                {
                  "PoolName": "UserOrphanPoolAgain",
                  "UserPoolTags": {"floci:override-id": "%s"}
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        assertEquals(0, cognitoJson("ListUsers", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pinnedId)).path("Users").size(),
                "a recreated pool must not inherit the deleted pool's users");

        cognitoAction("DeleteUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);
    }

    /** Same as above, for resource servers (issue #2864's second orphan case). */
    @Test
    @Order(104)
    void deletedUserPoolDoesNotLeaveOrphanedResourceServersForAReusedPoolId() throws Exception {
        String pinnedId = "us-east-1_rsorph1";

        cognitoAction("CreateUserPool", """
                {
                  "PoolName": "ResourceServerOrphanPool",
                  "UserPoolTags": {"floci:override-id": "%s"}
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        cognitoAction("CreateResourceServer", """
                {
                  "UserPoolId": "%s",
                  "Identifier": "https://api.example.com",
                  "Name": "API",
                  "Scopes": [{"ScopeName": "read", "ScopeDescription": "r"}]
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        cognitoAction("DeleteUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        cognitoAction("CreateUserPool", """
                {
                  "PoolName": "ResourceServerOrphanPoolAgain",
                  "UserPoolTags": {"floci:override-id": "%s"}
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);

        assertEquals(0, cognitoJson("ListResourceServers", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pinnedId)).path("ResourceServers").size(),
                "a recreated pool must not inherit the deleted pool's resource servers");

        cognitoAction("DeleteUserPool", """
                {
                  "UserPoolId": "%s"
                }
                """.formatted(pinnedId))
                .then()
                .statusCode(200);
    }

    // ── Issue #3926: USER_AUTH choice-based flow ────────────────────────
    // Self-contained pool/user rather than the suite's shared USERNAME: by this point in the
    // ordered sequence several earlier tests have changed alice's password, so PASSWORD no
    // longer matches what AdminSetUserPassword set up in @BeforeAll.

    @Test
    @Order(105)
    void initiateAuthWithUserAuthNoPreferredChallengeReturnsSelectChallengeOverTheWire() throws Exception {
        String userAuthPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "UserAuthWirePool" }
                """).path("UserPool").path("Id").asString();
        String userAuthClientId = cognitoJson("CreateUserPoolClient", """
                { "UserPoolId": "%s", "ClientName": "user-auth-client", "ExplicitAuthFlows": ["ALLOW_USER_AUTH"] }
                """.formatted(userAuthPoolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoAction("AdminCreateUser", """
                { "UserPoolId": "%s", "Username": "dana",
                  "UserAttributes": [{ "Name": "email", "Value": "dana@example.com" }] }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                { "UserPoolId": "%s", "Username": "dana", "Password": "Dana1234!", "Permanent": true }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);

        JsonNode result = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_AUTH",
                  "AuthParameters": { "USERNAME": "dana" }
                }
                """.formatted(userAuthClientId));

        assertEquals("SELECT_CHALLENGE", result.path("ChallengeName").asString());
        assertFalse(result.path("Session").asString().isBlank());
        List<String> available = new ArrayList<>();
        result.path("AvailableChallenges").forEach(n -> available.add(n.asString()));
        assertTrue(available.contains("PASSWORD"), "expected PASSWORD in " + available);
    }

    @Test
    @Order(106)
    void initiateAuthWithUserAuthPreferredChallengePasswordCompletesOverTheWire() throws Exception {
        String userAuthPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "UserAuthWirePasswordPool" }
                """).path("UserPool").path("Id").asString();
        String userAuthClientId = cognitoJson("CreateUserPoolClient", """
                { "UserPoolId": "%s", "ClientName": "user-auth-client", "ExplicitAuthFlows": ["ALLOW_USER_AUTH"] }
                """.formatted(userAuthPoolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoAction("AdminCreateUser", """
                { "UserPoolId": "%s", "Username": "erin",
                  "UserAttributes": [{ "Name": "email", "Value": "erin@example.com" }] }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                { "UserPoolId": "%s", "Username": "erin", "Password": "Erin1234!", "Permanent": true }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);

        JsonNode challenge = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_AUTH",
                  "AuthParameters": { "USERNAME": "erin", "PREFERRED_CHALLENGE": "PASSWORD" }
                }
                """.formatted(userAuthClientId));
        assertEquals("PASSWORD", challenge.path("ChallengeName").asString());
        String session = challenge.path("Session").asString();

        JsonNode result = cognitoJson("RespondToAuthChallenge", """
                {
                  "ClientId": "%s",
                  "ChallengeName": "PASSWORD",
                  "Session": "%s",
                  "ChallengeResponses": { "USERNAME": "erin", "PASSWORD": "Erin1234!" }
                }
                """.formatted(userAuthClientId, session));

        assertFalse(result.path("AuthenticationResult").path("AccessToken").asString().isBlank(),
                "responding to the PASSWORD challenge with the right password should issue tokens");
    }

    @Test
    @Order(107)
    void respondToSelectChallengeOmitsAvailableChallengesOverTheWire() throws Exception {
        // Reproduces #4003: AvailableChallenges is declared on InitiateAuthResponse only, yet the
        // SELECT_CHALLENGE path used to copy it onto the RespondToAuthChallenge response too.
        String userAuthPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "UserAuthWireSelectChallengePool" }
                """).path("UserPool").path("Id").asString();
        String userAuthClientId = cognitoJson("CreateUserPoolClient", """
                { "UserPoolId": "%s", "ClientName": "user-auth-client", "ExplicitAuthFlows": ["ALLOW_USER_AUTH"] }
                """.formatted(userAuthPoolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoAction("AdminCreateUser", """
                { "UserPoolId": "%s", "Username": "gale",
                  "UserAttributes": [{ "Name": "email", "Value": "gale@example.com" }] }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                { "UserPoolId": "%s", "Username": "gale", "Password": "Gale1234!", "Permanent": true }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);

        JsonNode init = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_AUTH",
                  "AuthParameters": { "USERNAME": "gale" }
                }
                """.formatted(userAuthClientId));
        assertEquals("SELECT_CHALLENGE", init.path("ChallengeName").asString());
        assertTrue(init.has("AvailableChallenges"), "InitiateAuth should keep advertising AvailableChallenges");
        String session = init.path("Session").asString();

        JsonNode challenge = cognitoJson("RespondToAuthChallenge", """
                {
                  "ClientId": "%s",
                  "ChallengeName": "SELECT_CHALLENGE",
                  "Session": "%s",
                  "ChallengeResponses": { "USERNAME": "gale", "ANSWER": "PASSWORD" }
                }
                """.formatted(userAuthClientId, session));

        assertEquals("PASSWORD", challenge.path("ChallengeName").asString());
        assertFalse(challenge.has("AvailableChallenges"),
                "RespondToAuthChallengeResponse does not declare AvailableChallenges: " + challenge);
    }

    @Test
    @Order(108)
    void initiateAuthWithUserAuthRejectsALiteTierPoolOverTheWire() throws Exception {
        String liteTierPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "UserAuthLiteTierPool", "UserPoolTier": "LITE" }
                """).path("UserPool").path("Id").asString();
        String liteTierClientId = cognitoJson("CreateUserPoolClient", """
                { "UserPoolId": "%s", "ClientName": "user-auth-client", "ExplicitAuthFlows": ["ALLOW_USER_AUTH"] }
                """.formatted(liteTierPoolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoAction("AdminCreateUser", """
                { "UserPoolId": "%s", "Username": "finn",
                  "UserAttributes": [{ "Name": "email", "Value": "finn@example.com" }] }
                """.formatted(liteTierPoolId))
                .then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                { "UserPoolId": "%s", "Username": "finn", "Password": "Finn1234!", "Permanent": true }
                """.formatted(liteTierPoolId))
                .then().statusCode(200);

        cognitoAction("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_AUTH",
                  "AuthParameters": { "USERNAME": "finn" }
                }
                """.formatted(liteTierClientId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(109)
    void respondToAuthChallengeRejectsPasswordWithNoSessionOverTheWire() throws Exception {
        // Reproduces the bypass reported on #3930: without session tracking, RespondToAuthChallenge
        // would accept a bare USERNAME/PASSWORD pair with ChallengeName=PASSWORD and sign the user
        // in without InitiateAuth ever running, skipping the tier gate entirely.
        String userAuthPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "UserAuthWireNoSessionPool" }
                """).path("UserPool").path("Id").asString();
        String userAuthClientId = cognitoJson("CreateUserPoolClient", """
                { "UserPoolId": "%s", "ClientName": "user-auth-client", "ExplicitAuthFlows": ["ALLOW_USER_AUTH"] }
                """.formatted(userAuthPoolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoAction("AdminCreateUser", """
                { "UserPoolId": "%s", "Username": "gale",
                  "UserAttributes": [{ "Name": "email", "Value": "gale@example.com" }] }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                { "UserPoolId": "%s", "Username": "gale", "Password": "Gale1234!", "Permanent": true }
                """.formatted(userAuthPoolId))
                .then().statusCode(200);

        cognitoAction("RespondToAuthChallenge", """
                {
                  "ClientId": "%s",
                  "ChallengeName": "PASSWORD",
                  "Session": "no-such-session",
                  "ChallengeResponses": { "USERNAME": "gale", "PASSWORD": "Gale1234!" }
                }
                """.formatted(userAuthClientId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"));
    }

    @Test
    @Order(110)
    void clientWithoutExplicitAuthFlowsGetsTheAwsDefaultOverTheWire() throws Exception {
        String defaultPoolId = cognitoJson("CreateUserPool", """
                { "PoolName": "DefaultFlowsPool" }
                """).path("UserPool").path("Id").asString();
        JsonNode created = cognitoJson("CreateUserPoolClient", """
                { "UserPoolId": "%s", "ClientName": "default-flows-client" }
                """.formatted(defaultPoolId)).path("UserPoolClient");
        String defaultClientId = created.path("ClientId").asString();

        // As on AWS, the stored and described value is empty; only the auth-time gate applies the default.
        assertEquals(List.of(), textValues(created.path("ExplicitAuthFlows")));
        JsonNode described = cognitoJson("DescribeUserPoolClient", """
                { "UserPoolId": "%s", "ClientId": "%s" }
                """.formatted(defaultPoolId, defaultClientId)).path("UserPoolClient");
        assertEquals(List.of(), textValues(described.path("ExplicitAuthFlows")));

        cognitoAction("AdminCreateUser", """
                { "UserPoolId": "%s", "Username": "flora",
                  "UserAttributes": [{ "Name": "email", "Value": "flora@example.com" }] }
                """.formatted(defaultPoolId)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                { "UserPoolId": "%s", "Username": "flora", "Password": "Perm1234!", "Permanent": true }
                """.formatted(defaultPoolId)).then().statusCode(200);

        cognitoAction("InitiateAuth", """
                { "ClientId": "%s", "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "flora", "PASSWORD": "Perm1234!" } }
                """.formatted(defaultClientId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("USER_PASSWORD_AUTH flow not enabled for this client"));
        cognitoAction("AdminInitiateAuth", """
                { "UserPoolId": "%s", "ClientId": "%s", "AuthFlow": "ADMIN_USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "flora", "PASSWORD": "Perm1234!" } }
                """.formatted(defaultPoolId, defaultClientId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(111)
    void preventUserExistenceErrorsHidesUnknownUserAuthUsersOverTheWire() throws Exception {
        String userAuthPoolId = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "HiddenUserAuthWirePool",
                  "UsernameAttributes": ["phone_number"],
                  "Policies": {
                    "SignInPolicy": { "AllowedFirstAuthFactors": ["PASSWORD", "SMS_OTP"] }
                  }
                }
                """).path("UserPool").path("Id").asString();
        String userAuthClientId = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "hidden-user-auth-client",
                  "ExplicitAuthFlows": ["ALLOW_USER_AUTH"],
                  "PreventUserExistenceErrors": "ENABLED"
                }
                """.formatted(userAuthPoolId)).path("UserPoolClient").path("ClientId").asString();

        JsonNode challengeResult = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_AUTH",
                  "AuthParameters": {
                    "USERNAME": "+5511900000000",
                    "PREFERRED_CHALLENGE": "SMS_OTP"
                  }
                }
                """.formatted(userAuthClientId));

        String challenge = challengeResult.path("ChallengeName").asString();
        assertTrue(List.of("PASSWORD", "SMS_OTP").contains(challenge),
                "the simulated challenge must come from the configured first factors: " + challengeResult);
        assertFalse(challengeResult.path("Session").asString().isBlank());
        assertEquals(List.of("PASSWORD", "SMS_OTP"), textValues(challengeResult.path("AvailableChallenges")));

        String answerName = "SMS_OTP".equals(challenge) ? "SMS_OTP_CODE" : "PASSWORD";
        cognitoAction("RespondToAuthChallenge", """
                {
                  "ClientId": "%s",
                  "ChallengeName": "%s",
                  "Session": "%s",
                  "ChallengeResponses": {
                    "USERNAME": "+5511900000000",
                    "%s": "invalid"
                  }
                }
                """.formatted(userAuthClientId, challenge, challengeResult.path("Session").asString(), answerName))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Incorrect username or password."));
    }

    /**
     * Observed on AWS with a sign-in policy of PASSWORD: a PREFERRED_CHALLENGE outside the policy, or one the
     * user has not set up, gets SELECT_CHALLENGE and the available list, and a name Cognito does not support
     * gets InvalidParameterException.
     */
    @Test
    @Order(112)
    void userAuthOffersTheChoiceForAPreferredChallengeTheUserCannotTakeOverTheWire() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "PreferredChallengeWirePool",
                  "Policies": { "SignInPolicy": { "AllowedFirstAuthFactors": ["PASSWORD"] } }
                }
                """).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId": "%s", "ClientName": "preferred-challenge-client", "ExplicitAuthFlows": ["ALLOW_USER_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        cognitoAction("AdminCreateUser", """
                {"UserPoolId": "%s", "Username": "wire-user", "MessageAction": "SUPPRESS",
                 "UserAttributes": [{"Name": "email", "Value": "wire-user@example.com"},
                                    {"Name": "email_verified", "Value": "true"}]}
                """.formatted(poolId)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId": "%s", "Username": "wire-user", "Password": "Perm1234!", "Permanent": true}
                """.formatted(poolId)).then().statusCode(200);

        for (String preferred : List.of("EMAIL_OTP", "WEB_AUTHN")) {
            JsonNode result = cognitoJson("InitiateAuth", """
                    {"ClientId": "%s", "AuthFlow": "USER_AUTH",
                     "AuthParameters": {"USERNAME": "wire-user", "PREFERRED_CHALLENGE": "%s"}}
                    """.formatted(clientId, preferred));
            assertEquals("SELECT_CHALLENGE", result.path("ChallengeName").asString(), preferred);
            assertEquals(List.of("PASSWORD", "PASSWORD_SRP"), textValues(result.path("AvailableChallenges")),
                    preferred);
            assertFalse(result.path("Session").asString().isBlank(), preferred);
        }
        cognitoAction("InitiateAuth", """
                {"ClientId": "%s", "AuthFlow": "USER_AUTH",
                 "AuthParameters": {"USERNAME": "wire-user", "PREFERRED_CHALLENGE": "BOGUS"}}
                """.formatted(clientId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("The preferred challenge must be one of the supported challenges. "
                        + "[PASSWORD, PASSWORD_SRP, SMS_OTP, EMAIL_OTP, WEB_AUTHN]"));
    }

    /** Observed on AWS: DescribeUserPool reports a SignInPolicy of PASSWORD for a pool created without one. */
    @Test
    @Order(113)
    void describeUserPoolReportsAPasswordSignInPolicyForAPoolCreatedWithoutOne() throws Exception {
        for (String tier : List.of("LITE", "ESSENTIALS")) {
            String poolId = cognitoJson("CreateUserPool", """
                    {"PoolName": "DefaultSignInPolicyPool", "UserPoolTier": "%s"}
                    """.formatted(tier)).path("UserPool").path("Id").asString();

            JsonNode policies = cognitoJson("DescribeUserPool", """
                    {"UserPoolId": "%s"}
                    """.formatted(poolId)).path("UserPool").path("Policies");

            assertEquals(List.of("PASSWORD"),
                    textValues(policies.path("SignInPolicy").path("AllowedFirstAuthFactors")), tier);
        }
    }

    private static List<String> textValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        for (JsonNode value : array) {
            values.add(value.asString());
        }
        return values;
    }

    private static JsonNode decodeJwtPayload(String token) throws Exception {
        return decodeJwtPart(token, 1);
    }

    private static JsonNode decodeJwtHeader(String token) throws Exception {
        return decodeJwtPart(token, 0);
    }

    private static JsonNode decodeJwtPart(String token, int partIndex) throws Exception {
        String[] parts = token.split("\\.");
        assertEquals(3, parts.length);
        return OBJECT_MAPPER.readTree(Base64.getUrlDecoder().decode(padBase64(parts[partIndex])));
    }

    private static boolean verifyJwtSignature(String token, JsonNode jwk) throws Exception {
        String[] parts = token.split("\\.");
        assertEquals(3, parts.length);

        BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(padBase64(jwk.path("n").asString())));
        BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(padBase64(jwk.path("e").asString())));
        RSAPublicKeySpec keySpec = new RSAPublicKeySpec(modulus, exponent);
        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(keySpec);

        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(publicKey);
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        return signature.verify(Base64.getUrlDecoder().decode(padBase64(parts[2])));
    }

    private static String initiateAuthAndGetAccessToken() throws Exception {
        JsonNode auth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": { "USERNAME": "%s", "PASSWORD": "%s" }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        return auth.path("AuthenticationResult").path("AccessToken").asString();
    }

    private static String createAdminOnlyRecoveryPool() throws Exception {
        return cognitoJson("CreateUserPool", """
                {
                  "PoolName": "AdminOnlyRecoveryPool",
                  "AccountRecoverySetting": {
                    "RecoveryMechanisms": [
                      { "Priority": 1, "Name": "admin_only" }
                    ]
                  }
                }
                """).path("UserPool").path("Id").asString();
    }

    private static final Pattern CONFIRM_USER_LINK =
            Pattern.compile("https?://[^\\s\"<>]+(/cognito-idp/confirmUser\\?[^\\s\"<>]+)");
    private static final Pattern CONFIRMATION_CODE_PARAM = Pattern.compile("confirmation_code=(\\d+)");

    private static JsonNode latestEmailTo(String recipient) {
        return latestEmail(SesMailbox.messagesTo(recipient), "expected an email to " + recipient);
    }

    /** SES stores the message in the account that sent it, which a credential-free read cannot see. */
    private static JsonNode latestEmailTo(String accountId, String recipient) {
        return latestEmail(SesMailbox.messagesTo(accountId, recipient),
                "expected an email to " + recipient + " in account " + accountId);
    }

    private static JsonNode latestEmail(JsonNode messages, String failure) {
        assertTrue(messages.size() > 0, failure);
        return messages.get(messages.size() - 1);
    }

    private static void clearSes(String accountId) {
        given()
                .header("Authorization", EnforcementFixtures.auth(accountId, "email"))
                .when()
                .delete("/_aws/ses")
                .then()
                .statusCode(200);
    }

    private static String confirmUserPath(String body) {
        Matcher matcher = CONFIRM_USER_LINK.matcher(body);
        assertTrue(matcher.find(), body);
        return matcher.group(1);
    }

    private static String confirmationCode(String link) {
        Matcher matcher = CONFIRMATION_CODE_PARAM.matcher(link);
        assertTrue(matcher.find(), link);
        return matcher.group(1);
    }

    private static String attributeValue(JsonNode user, String name) {
        for (JsonNode attribute : user.path("UserAttributes")) {
            if (name.equals(attribute.path("Name").asString())) {
                return attribute.path("Value").asString();
            }
        }
        return null;
    }

    private static String fetchLatestSesVerificationCode(String recipient) throws Exception {
        return CognitoCodes.sixDigitCode(
                SesMailbox.messagesTo(recipient).get(0).path("Body").path("text_part").asString());
    }

    private static String padBase64(String value) {
        int remainder = value.length() % 4;
        if (remainder == 0) {
            return value;
        }
        return value + "=".repeat(4 - remainder);
    }
}
