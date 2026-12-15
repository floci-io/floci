package io.floci.aws.services.cognito;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CognitoUserInfoIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();

    private static String poolId;
    private static String clientId;
    private static String accessToken;
    private static final String USERNAME = "carol+" + UUID.randomUUID() + "@example.com";
    private static final String PASSWORD = "Perm1234!";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createPoolClientAndUser() throws Exception {
        JsonNode poolResponse = cognitoJson("CreateUserPool", """
                {
                  "PoolName": "UserInfoPool",
                  "Schema": [
                    { "Name": "tenant_id", "AttributeDataType": "String", "Mutable": true }
                  ]
                }
                """);
        poolId = poolResponse.path("UserPool").path("Id").asString();

        JsonNode clientResponse = cognitoJson("CreateUserPoolClient", """
                {
                  "UserPoolId": "%s",
                  "ClientName": "userinfo-client",
                  "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"]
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
                    { "Name": "phone_number", "Value": "+12065550100" },
                    { "Name": "phone_number_verified", "Value": "false" },
                    { "Name": "given_name", "Value": "Carol" },
                    { "Name": "family_name", "Value": "Example" },
                    { "Name": "preferred_username", "Value": "carol-pref" },
                    { "Name": "custom:tenant_id", "Value": "tenant-42" }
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

        JsonNode authResp = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        accessToken = authResp.path("AuthenticationResult").path("AccessToken").asString();
        assertNotNull(accessToken);
        assertFalse(accessToken.isBlank());
    }

    @Test
    @Order(2)
    void userInfoReturnsClaimsInCognitoShape() throws Exception {
        Response response = given()
                .header("Authorization", "Bearer " + accessToken)
        .when()
                .get("/cognito-idp/oauth2/userInfo");

        response.then()
                .statusCode(200)
                .contentType(containsString("application/json"))
                .header("Cache-Control", containsString("no-store"));

        JsonNode body = OBJECT_MAPPER.readTree(response.asString());

        assertEquals(USERNAME, body.path("username").asString());
        assertTrue(body.hasNonNull("sub"));
        assertEquals(USERNAME, body.path("email").asString());
        // email_verified / phone_number_verified must be JSON strings, not booleans.
        assertTrue(body.path("email_verified").isString(),
                "email_verified must be a string per AWS Cognito spec");
        assertEquals("true", body.path("email_verified").asString());
        assertTrue(body.path("phone_number_verified").isString(),
                "phone_number_verified must be a string per AWS Cognito spec");
        assertEquals("false", body.path("phone_number_verified").asString());
        assertEquals("+12065550100", body.path("phone_number").asString());
        assertEquals("Carol", body.path("given_name").asString());
        assertEquals("Example", body.path("family_name").asString());
        assertEquals("carol-pref", body.path("preferred_username").asString());
        assertEquals("tenant-42", body.path("custom:tenant_id").asString());
    }

    @Test
    @Order(3)
    void userInfoDoesNotEmitNonOidcCamelCaseAliases() throws Exception {
        Response response = given()
                .header("Authorization", "Bearer " + accessToken)
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(200)
                .extract().response();

        JsonNode body = OBJECT_MAPPER.readTree(response.asString());
        // Real AWS Cognito only returns snake_case OIDC claims.
        assertFalse(body.has("givenName"), "givenName is not part of the AWS userInfo response");
        assertFalse(body.has("familyName"), "familyName is not part of the AWS userInfo response");
        assertFalse(body.has("preferredUsername"), "preferredUsername is not part of the AWS userInfo response");
        assertFalse(body.has("enabled"), "enabled is not part of the AWS userInfo response");
    }

    @Test
    @Order(4)
    void missingAuthorizationHeaderReturns401WithBearerChallenge() {
        given()
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("error=\"invalid_token\""));
    }

    @Test
    @Order(5)
    void nonBearerAuthorizationReturns401() {
        given()
                .header("Authorization", "Basic dXNlcjpwYXNz")
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("invalid_token"));
    }

    @Test
    @Order(6)
    void malformedJwtReturns401InvalidToken() {
        given()
                .header("Authorization", "Bearer not-a-real-jwt")
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("invalid_token"));
    }

    @Test
    @Order(7)
    void undecodablePayloadReturns401InvalidToken() {
        given()
                .header("Authorization", "Bearer header.notbase64!!!.sig")
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("invalid_token"));
    }

    @Test
    @Order(8)
    void tokenWithUnknownSubReturns401() {
        // Forge a JWT payload with a sub that does not exist in this pool.
        String header = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}");
        String payload = base64Url(("{\"sub\":\"00000000-0000-0000-0000-000000000000\","
                + "\"iss\":\"http://localhost:4566/" + poolId + "\","
                + "\"token_use\":\"access\"}"));
        String forged = header + "." + payload + ".sig";

        given()
                .header("Authorization", "Bearer " + forged)
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("invalid_token"));
    }

    @Test
    @Order(9)
    void tokenWithoutIssuerOrSubReturns401() {
        String header = base64Url("{\"alg\":\"none\"}");
        String payload = base64Url("{\"foo\":\"bar\"}");
        String forged = header + "." + payload + ".sig";

        given()
                .header("Authorization", "Bearer " + forged)
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("invalid_token"));
    }

    @Test
    @Order(10)
    void openIdConfigurationAdvertisesUserInfoEndpoint() throws Exception {
        String openIdResponse = given()
        .when()
                .get("/" + poolId + "/.well-known/openid-configuration")
        .then()
                .statusCode(200)
                .extract()
                .asString();

        JsonNode document = OBJECT_MAPPER.readTree(openIdResponse);
        assertEquals(
                "http://localhost:4566/cognito-idp/oauth2/userInfo",
                document.path("userinfo_endpoint").asString());
    }

    @Test
    @Order(11)
    void userInfoFromRefreshedAccessToken() throws Exception {
        JsonNode initialAuth = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "USER_PASSWORD_AUTH",
                  "AuthParameters": {
                    "USERNAME": "%s",
                    "PASSWORD": "%s"
                  }
                }
                """.formatted(clientId, USERNAME, PASSWORD));
        String refreshToken = initialAuth.path("AuthenticationResult").path("RefreshToken").asString();
        assertNotNull(refreshToken);

        JsonNode refreshed = cognitoJson("InitiateAuth", """
                {
                  "ClientId": "%s",
                  "AuthFlow": "REFRESH_TOKEN_AUTH",
                  "AuthParameters": { "REFRESH_TOKEN": "%s" }
                }
                """.formatted(clientId, refreshToken));
        String refreshedAccess = refreshed.path("AuthenticationResult").path("AccessToken").asString();
        assertNotNull(refreshedAccess);

        String refreshedResponse = given()
                .header("Authorization", "Bearer " + refreshedAccess)
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(200)
                .extract()
                .asString();
        JsonNode refreshedBody = OBJECT_MAPPER.readTree(refreshedResponse);
        assertEquals(USERNAME, refreshedBody.path("username").asString());
        assertEquals("true", refreshedBody.path("email_verified").asString());
        assertEquals("tenant-42", refreshedBody.path("custom:tenant_id").asString());
    }

    @Test
    @Order(12)
    void issuerFromOtherPoolReturns401() {
        // Create a second pool with no users, forge a token claiming to come from it.
        String secondPoolId;
        try {
            JsonNode secondPool = cognitoJson("CreateUserPool", """
                    { "PoolName": "OtherPool" }
                    """);
            secondPoolId = secondPool.path("UserPool").path("Id").asString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        String header = base64Url("{\"alg\":\"none\"}");
        String payload = base64Url(("{\"sub\":\"unknown\","
                + "\"iss\":\"http://localhost:4566/" + secondPoolId + "\"}"));
        String forged = header + "." + payload + ".sig";

        given()
                .header("Authorization", "Bearer " + forged)
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("invalid_token"));
        // Touch the pool id so the variable is meaningful in the assertion message.
        assertNotNull(secondPoolId);
    }

    @Test
    @Order(13)
    void issuerWithoutPoolIdSegmentReturns401() {
        String header = base64Url("{\"alg\":\"none\"}");
        // iss ends in a segment without `_` — must not be parsed as a pool id.
        String payload = base64Url("{\"sub\":\"x\",\"iss\":\"http://localhost:4566/no-pool-here\"}");
        String forged = header + "." + payload + ".sig";

        given()
                .header("Authorization", "Bearer " + forged)
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(401)
                .header("WWW-Authenticate", containsString("invalid_token"));
    }

    /** AWS serves userInfo on POST as well as GET, with the same answer. */
    @Test
    @Order(14)
    void userInfoAnswersAPostAsItAnswersAGet() throws Exception {
        String get = given()
                .header("Authorization", "Bearer " + accessToken)
        .when()
                .get("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(200)
                .extract()
                .asString();

        String post = given()
                .header("Authorization", "Bearer " + accessToken)
        .when()
                .post("/cognito-idp/oauth2/userInfo")
        .then()
                .statusCode(200)
                .contentType(containsString("application/json"))
                .extract()
                .asString();

        assertEquals(OBJECT_MAPPER.readTree(get), OBJECT_MAPPER.readTree(post));
        assertEquals(USERNAME, OBJECT_MAPPER.readTree(post).path("username").asString());
    }

    private static String base64Url(String raw) {
        return Base64Url.encode(raw);
    }
}
