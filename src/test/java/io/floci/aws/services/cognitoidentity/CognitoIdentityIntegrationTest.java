package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyIterable;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CognitoIdentityIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET = "AWSCognitoIdentityService";
    private static final String USER_POOL_PROVIDER = "cognito-idp.us-east-1.amazonaws.com/us-east-1_abc123";
    private static final String EU_WEST_1_AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=test/20260101/eu-west-1/cognito-identity/aws4_request";

    private static String identityPoolId;
    private static String identityPoolArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static RequestSpecification action(String name) {
        return given()
                .header("X-Amz-Target", TARGET + "." + name)
                .contentType(CONTENT_TYPE);
    }

    private static ValidatableResponse userPoolAction(String name, String body) {
        return given()
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + name)
                .contentType(CONTENT_TYPE)
                .body(body)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    @Test
    @Order(1)
    void createIdentityPool() {
        identityPoolId = action("CreateIdentityPool")
            .body("""
                {
                  "IdentityPoolName": "floci integration pool",
                  "AllowUnauthenticatedIdentities": true,
                  "AllowClassicFlow": true,
                  "DeveloperProviderName": "login.floci.test",
                  "SupportedLoginProviders": {"graph.facebook.com": "1234567890"},
                  "OpenIdConnectProviderARNs": ["arn:aws:iam::000000000000:oidc-provider/example.com"],
                  "SamlProviderARNs": ["arn:aws:iam::000000000000:saml-provider/example"],
                  "CognitoIdentityProviders": [
                    {"ProviderName": "%s", "ClientId": "client-abc", "ServerSideTokenCheck": true}
                  ],
                  "IdentityPoolTags": {"team": "identity"}
                }
                """.formatted(USER_POOL_PROVIDER))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolId", matchesPattern("us-east-1:[0-9a-f-]{36}"))
            .body("IdentityPoolName", equalTo("floci integration pool"))
            .body("AllowUnauthenticatedIdentities", equalTo(true))
            .body("AllowClassicFlow", equalTo(true))
            .body("DeveloperProviderName", equalTo("login.floci.test"))
            .body("SupportedLoginProviders.'graph.facebook.com'", equalTo("1234567890"))
            .body("OpenIdConnectProviderARNs[0]", equalTo("arn:aws:iam::000000000000:oidc-provider/example.com"))
            .body("SamlProviderARNs[0]", equalTo("arn:aws:iam::000000000000:saml-provider/example"))
            .body("CognitoIdentityProviders[0].ProviderName", equalTo(USER_POOL_PROVIDER))
            .body("CognitoIdentityProviders[0].ClientId", equalTo("client-abc"))
            .body("CognitoIdentityProviders[0].ServerSideTokenCheck", equalTo(true))
            .body("IdentityPoolTags.team", equalTo("identity"))
            .extract().path("IdentityPoolId");

        identityPoolArn = "arn:aws:cognito-identity:us-east-1:000000000000:identitypool/" + identityPoolId;
    }

    @Test
    @Order(2)
    void describeIdentityPool() {
        action("DescribeIdentityPool")
            .body("{\"IdentityPoolId\": \"" + identityPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolId", equalTo(identityPoolId))
            .body("IdentityPoolName", equalTo("floci integration pool"))
            .body("AllowUnauthenticatedIdentities", equalTo(true))
            .body("CognitoIdentityProviders[0].ClientId", equalTo("client-abc"))
            .body("IdentityPoolTags.team", equalTo("identity"));
    }

    @Test
    @Order(3)
    void describeMissingIdentityPoolReturnsResourceNotFound() {
        action("DescribeIdentityPool")
            .body("{\"IdentityPoolId\": \"us-east-1:00000000-0000-0000-0000-000000000000\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(4)
    void createIdentityPoolRejectsInvalidName() {
        action("CreateIdentityPool")
            .body("{\"IdentityPoolName\": \"bad/name\", \"AllowUnauthenticatedIdentities\": false}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(5)
    void listIdentityPools() {
        action("ListIdentityPools")
            .body("{\"MaxResults\": 60}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPools.IdentityPoolId", hasItem(identityPoolId))
            .body("IdentityPools.IdentityPoolName", hasItem("floci integration pool"));
    }

    @Test
    @Order(6)
    void listIdentityPoolsRejectsOutOfRangeMaxResults() {
        action("ListIdentityPools")
            .body("{\"MaxResults\": 500}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(7)
    void getIdentityPoolRolesBeforeSetReturnsEmptyMaps() {
        action("GetIdentityPoolRoles")
            .body("{\"IdentityPoolId\": \"" + identityPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolId", equalTo(identityPoolId))
            .body("Roles", not(nullValue()))
            .body("Roles.keySet()", emptyIterable())
            .body("RoleMappings", not(nullValue()));
    }

    @Test
    @Order(8)
    void setAndGetIdentityPoolRoles() {
        action("SetIdentityPoolRoles")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Roles": {
                    "authenticated": "arn:aws:iam::000000000000:role/authenticated",
                    "unauthenticated": "arn:aws:iam::000000000000:role/unauthenticated"
                  },
                  "RoleMappings": {
                    "%s:client-abc": {
                      "Type": "Rules",
                      "AmbiguousRoleResolution": "Deny",
                      "RulesConfiguration": {
                        "Rules": [
                          {"Claim": "isAdmin", "MatchType": "Equals", "Value": "true",
                           "RoleARN": "arn:aws:iam::000000000000:role/admin"}
                        ]
                      }
                    }
                  }
                }
                """.formatted(identityPoolId, USER_POOL_PROVIDER))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        Map<String, ?> roleMappings = action("GetIdentityPoolRoles")
            .body("{\"IdentityPoolId\": \"" + identityPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolId", equalTo(identityPoolId))
            .body("Roles.authenticated", equalTo("arn:aws:iam::000000000000:role/authenticated"))
            .body("Roles.unauthenticated", equalTo("arn:aws:iam::000000000000:role/unauthenticated"))
            .extract().path("RoleMappings");

        @SuppressWarnings("unchecked")
        Map<String, Object> mapping = (Map<String, Object>) roleMappings.get(USER_POOL_PROVIDER + ":client-abc");
        assertNotNull(mapping, "RoleMappings must round-trip the provider key sent on SetIdentityPoolRoles");
        assertEquals("Rules", mapping.get("Type"));
        assertEquals("Deny", mapping.get("AmbiguousRoleResolution"));
    }

    @Test
    @Order(9)
    void setIdentityPoolRolesRejectsUnknownRoleKey() {
        action("SetIdentityPoolRoles")
            .body("""
                {"IdentityPoolId": "%s", "Roles": {"admin": "arn:aws:iam::000000000000:role/admin"}}
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(10)
    void tagRoundTrip() {
        action("TagResource")
            .body("""
                {"ResourceArn": "%s", "Tags": {"env": "test"}}
                """.formatted(identityPoolArn))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        action("ListTagsForResource")
            .body("{\"ResourceArn\": \"" + identityPoolArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Tags.team", equalTo("identity"))
            .body("Tags.env", equalTo("test"));

        action("DescribeIdentityPool")
            .body("{\"IdentityPoolId\": \"" + identityPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolTags.env", equalTo("test"));

        action("UntagResource")
            .body("""
                {"ResourceArn": "%s", "TagKeys": ["env"]}
                """.formatted(identityPoolArn))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        action("ListTagsForResource")
            .body("{\"ResourceArn\": \"" + identityPoolArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Tags", hasKey("team"))
            .body("Tags", not(hasKey("env")));
    }

    @Test
    @Order(11)
    void listTagsForUnknownPoolReturnsResourceNotFound() {
        action("ListTagsForResource")
            .body("""
                {"ResourceArn": "arn:aws:cognito-identity:us-east-1:000000000000:identitypool/us-east-1:00000000-0000-0000-0000-000000000000"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(12)
    void principalTagAttributeMapRoundTrip() {
        action("SetPrincipalTagAttributeMap")
            .body("""
                {"IdentityPoolId": "%s", "IdentityProviderName": "%s",
                 "UseDefaults": false, "PrincipalTags": {"department": "custom:department"}}
                """.formatted(identityPoolId, USER_POOL_PROVIDER))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolId", equalTo(identityPoolId))
            .body("IdentityProviderName", equalTo(USER_POOL_PROVIDER))
            .body("UseDefaults", equalTo(false))
            .body("PrincipalTags.department", equalTo("custom:department"));

        action("GetPrincipalTagAttributeMap")
            .body("""
                {"IdentityPoolId": "%s", "IdentityProviderName": "%s"}
                """.formatted(identityPoolId, USER_POOL_PROVIDER))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("UseDefaults", equalTo(false))
            .body("PrincipalTags.department", equalTo("custom:department"));
    }

    @Test
    @Order(13)
    void getOpenIdTokenForDeveloperIdentity() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Map<String, Object> first = action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": "workload-1"},
                  "PrincipalTags": {"env": "test"},
                  "TokenDuration": 1800
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityId", matchesPattern("us-east-1:[0-9a-f-]{36}"))
            .body("Token", matchesPattern("[^.]+\\.[^.]+\\.[^.]+"))
            .extract().as(Map.class);

        String resolvedIdentityId = (String) first.get("IdentityId");
        String token = (String) first.get("Token");
        String[] parts = token.split("\\.");
        JsonNode header = mapper.readTree(Base64Url.decode(parts[0]));
        JsonNode payload = mapper.readTree(Base64Url.decode(parts[1]));
        assertEquals("RS512", header.get("alg").asString());
        assertEquals("JWT", header.get("typ").asString());
        assertEquals("https://cognito-identity.amazonaws.com", payload.get("iss").asString());
        assertEquals(identityPoolId, payload.get("aud").asString());
        assertEquals(resolvedIdentityId, payload.get("sub").asString());
        assertEquals(1800L, payload.get("exp").longValue() - payload.get("iat").longValue());
        assertEquals("authenticated", payload.get("amr").get(0).asString());
        assertEquals("login.floci.test", payload.get("amr").get(1).asString());
        assertEquals("login.floci.test:" + identityPoolId + ":workload-1", payload.get("amr").get(2).asString());
        assertEquals("test",
                payload.path("https://aws.amazon.com/tags").path("principal_tags").path("env").get(0).asString());

        // Public AWS-shaped OIDC discovery and JWKS let a relying party verify the RS512 signature
        String discoveryBody = given()
        .when()
            .get("/.well-known/openid-configuration")
        .then()
            .statusCode(200)
            .body("issuer", equalTo("https://cognito-identity.amazonaws.com"))
            .body("id_token_signing_alg_values_supported", hasItem("RS512"))
            .extract().asString();
        JsonNode discovery = mapper.readTree(discoveryBody);
        assertTrue(discovery.get("jwks_uri").asString().endsWith("/.well-known/jwks_uri"));

        // Regional discovery endpoint advertises the region-specific issuer
        given()
            .header("Host", "cognito-identity.eu-south-1.localhost")
        .when()
            .get("/.well-known/openid-configuration")
        .then()
            .statusCode(200)
            .body("issuer", equalTo("https://cognito-identity.eu-south-1.amazonaws.com"));

        given()
            .header("Host", "cognito-identity.cn-north-1.localhost")
        .when()
            .get("/.well-known/openid-configuration")
        .then()
            .statusCode(200)
            .body("issuer", equalTo("https://cognito-identity.cn-north-1.amazonaws.com.cn"));

        // Global Cognito Identity host advertises the global issuer even when request region is non-legacy
        given()
            .header("Host", "cognito-identity.amazonaws.com")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260101/eu-south-1/cognito-identity/aws4_request,"
                            + " SignedHeaders=host, Signature=deadbeef")
        .when()
            .get("/.well-known/openid-configuration")
        .then()
            .statusCode(200)
            .body("issuer", equalTo("https://cognito-identity.amazonaws.com"));

        String jwksBody = given()
        .when()
            .get("/.well-known/jwks_uri")
        .then()
            .statusCode(200)
            .extract().asString();
        String expectedKid = header.get("kid").asString();
        JsonNode jwk = null;
        for (JsonNode candidate : mapper.readTree(jwksBody).get("keys")) {
            if (expectedKid.equals(candidate.get("kid").asString())) {
                jwk = candidate;
                break;
            }
        }
        assertNotNull(jwk, "JWKS must publish the signing key for kid " + expectedKid);
        assertEquals("RS512", jwk.get("alg").asString());
        BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("n").asString()));
        BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("e").asString()));
        PublicKey publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(new RSAPublicKeySpec(modulus, exponent));
        Signature verifier = Signature.getInstance("SHA512withRSA");
        verifier.initVerify(publicKey);
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])));

        // Repeat call reuses the same IdentityId
        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": "workload-1"}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityId", equalTo(resolvedIdentityId));

        // Unknown explicit IdentityId is rejected with ResourceNotFoundException
        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "IdentityId": "us-east-1:11111111-2222-3333-4444-555555555555",
                  "Logins": {"login.floci.test": "workload-2"}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));

        // Blank IdentityId is rejected with InvalidParameterException
        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "IdentityId": "",
                  "Logins": {"login.floci.test": "workload-2"}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));

        // Linking a new developer user to an existing IdentityId succeeds; conflicting IdentityId is rejected
        String secondIdentityId = action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": "workload-2"}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("IdentityId");

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "IdentityId": "%s",
                  "Logins": {"login.floci.test": "workload-2-alias"}
                }
                """.formatted(identityPoolId, secondIdentityId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityId", equalTo(secondIdentityId));

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "IdentityId": "%s",
                  "Logins": {"login.floci.test": "workload-2"}
                }
                """.formatted(identityPoolId, resolvedIdentityId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("DeveloperUserAlreadyRegisteredException"));

        // Validation errors
        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": "workload-1"},
                  "TokenDuration": 90000
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": "workload-1"},
                  "TokenDuration": 18446744073709552516
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"));

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": 123}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"));

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": null}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"));

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "Logins": {"login.floci.test": "workload-1"},
                  "PrincipalTags": {"env": 123}
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"));

        action("GetOpenIdTokenForDeveloperIdentity")
            .body("""
                {
                  "IdentityPoolId": "us-east-1:00000000-0000-0000-0000-000000000000",
                  "Logins": {"login.floci.test": "workload-1"}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(14)
    void updateIdentityPoolReplacesTheWholePool() {
        action("UpdateIdentityPool")
            .body("""
                {
                  "IdentityPoolId": "%s",
                  "IdentityPoolName": "floci integration pool renamed",
                  "AllowUnauthenticatedIdentities": false
                }
                """.formatted(identityPoolId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolId", equalTo(identityPoolId))
            .body("IdentityPoolName", equalTo("floci integration pool renamed"))
            .body("AllowUnauthenticatedIdentities", equalTo(false))
            .body("AllowClassicFlow", nullValue())
            .body("CognitoIdentityProviders", emptyIterable())
            .body("SupportedLoginProviders.keySet()", emptyIterable())
            .body("IdentityPoolTags.keySet()", emptyIterable());

        action("GetIdentityPoolRoles")
            .body("{\"IdentityPoolId\": \"" + identityPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Roles.authenticated", equalTo("arn:aws:iam::000000000000:role/authenticated"));
    }

    @Test
    @Order(15)
    void unimplementedOperationReturnsUnknownOperation() {
        action("GetCredentialsForIdentity")
            .body("{\"IdentityId\": \"us-east-1:00000000-0000-0000-0000-000000000000\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("UnknownOperationException"));
    }

    @Test
    @Order(16)
    void identitiesAreDescribedListedAndDeleted() {
        String poolId = action("CreateIdentityPool")
                .body("{\"IdentityPoolName\": \"identities\", \"AllowUnauthenticatedIdentities\": true, "
                        + "\"DeveloperProviderName\": \"login.floci.test\"}")
                .when().post("/").then().statusCode(200).extract().path("IdentityPoolId");
        try {
            String guest = action("GetId").body("{\"IdentityPoolId\": \"" + poolId + "\"}")
                    .when().post("/").then().statusCode(200).extract().path("IdentityId");
            String guestBody = "{\"IdentityId\": \"" + guest + "\"}";
            action("DescribeIdentity").body(guestBody).when().post("/").then().statusCode(200)
                    .body("IdentityId", equalTo(guest))
                    .body("CreationDate", instanceOf(Number.class))
                    .body("LastModifiedDate", instanceOf(Number.class))
                    .body("$", not(hasKey("Logins")));

            action("GetOpenIdTokenForDeveloperIdentity")
                    .body("{\"IdentityPoolId\": \"" + poolId + "\", \"IdentityId\": \"" + guest
                            + "\", \"Logins\": {\"login.floci.test\": \"member\"}}")
                    .when().post("/").then().statusCode(200).body("IdentityId", equalTo(guest));
            action("ListIdentities").body("{\"IdentityPoolId\": \"" + poolId + "\", \"MaxResults\": 60}")
                    .when().post("/").then().statusCode(200)
                    .body("IdentityPoolId", equalTo(poolId))
                    .body("Identities.IdentityId", equalTo(List.of(guest)))
                    .body("Identities[0].Logins", equalTo(List.of("login.floci.test")))
                    .body("$", not(hasKey("NextToken")));

            action("DeleteIdentities").body("{\"IdentityIdsToDelete\": [\"" + guest + "\"]}")
                    .when().post("/").then().statusCode(200).body("UnprocessedIdentityIds", equalTo(List.of()));
            action("DescribeIdentity").body(guestBody).when().post("/").then().statusCode(400)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", equalTo("Identity '" + guest + "' not found."));
        } finally {
            action("DeleteIdentityPool").body("{\"IdentityPoolId\": \"" + poolId + "\"}")
                    .when().post("/").then().statusCode(200);
        }
    }

    @Test
    @Order(17)
    void identityOperationsRefuseWhatTheServiceModelDoes() {
        action("DescribeIdentity").body("{\"IdentityId\": \"us-east-1:0000000a-0000-4000-8000-00000000000F\"}")
                .when().post("/").then().statusCode(400).body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value "
                        + "'us-east-1:0000000a-0000-4000-8000-00000000000F' at 'identityId' failed to satisfy "
                        + "constraint: Member must satisfy regular expression pattern: [\\w-]+:[0-9a-f-]+"));
        action("DeleteIdentities").body("{\"IdentityIdsToDelete\": []}")
                .when().post("/").then().statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '[]' at 'identityIdsToDelete' failed to "
                        + "satisfy constraint: Member must have length greater than or equal to 1"));
        action("DeleteIdentities").body("{\"IdentityIdsToDelete\": [\"zz:" + "0".repeat(60) + "\"]}")
                .when().post("/").then().statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '[zz:" + "0".repeat(60) + "]' at "
                        + "'identityIdsToDelete' failed to satisfy constraint: Member must satisfy constraint: "
                        + "[Member must have length less than or equal to 55, Member must have length greater than or "
                        + "equal to 1, Member must satisfy regular expression pattern: [\\w-]+:[0-9a-f-]+]"));
        action("ListIdentities")
                .body("{\"IdentityPoolId\": \"us-east-1:00000000-0000-0000-0000-000000000000\", \"MaxResults\": 0}")
                .when().post("/").then().statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '0' at 'maxResults' failed to satisfy "
                        + "constraint: Member must have value greater than or equal to 1"));
        action("ListIdentities")
                .body("{\"IdentityPoolId\": \"us-east-1:00000000-0000-0000-0000-000000000000\", \"MaxResults\": 1}")
                .when().post("/").then().statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(18)
    void developerUsersAreLookedUpMergedAndUnlinked() {
        String poolId = action("CreateIdentityPool")
                .body("{\"IdentityPoolName\": \"links\", \"AllowUnauthenticatedIdentities\": false, "
                        + "\"DeveloperProviderName\": \"login.floci.test\"}")
                .when().post("/").then().statusCode(200).extract().path("IdentityPoolId");
        try {
            String source = developerIdentity(poolId, "source");
            String destination = developerIdentity(poolId, "destination");
            String pool = "{\"IdentityPoolId\": \"" + poolId + "\"";
            action("MergeDeveloperIdentities")
                    .body(pool + ", \"DeveloperProviderName\": \"login.floci.test\", "
                            + "\"SourceUserIdentifier\": \"source\", \"DestinationUserIdentifier\": \"destination\"}")
                    .when().post("/").then().statusCode(200).body("IdentityId", equalTo(source));
            action("LookupDeveloperIdentity")
                    .body(pool + ", \"IdentityId\": \"" + source + "\", \"MaxResults\": 10}")
                    .when().post("/").then().statusCode(200)
                    .body("IdentityId", equalTo(source))
                    .body("DeveloperUserIdentifierList", equalTo(List.of("destination", "source")))
                    .body("$", not(hasKey("NextToken")));
            action("LookupDeveloperIdentity").body(pool + ", \"DeveloperUserIdentifier\": \"source\"}")
                    .when().post("/").then().statusCode(400).body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("1 validation error detected: Value '0' at 'maxResults' failed to "
                            + "satisfy constraint: Member must have value greater than or equal to 1"));
            action("DescribeIdentity").body("{\"IdentityId\": \"" + destination + "\"}")
                    .when().post("/").then().statusCode(200)
                    .body("Logins", equalTo(List.of("DISABLED", "us-east-1")));
            action("ListIdentities").body(pool + ", \"MaxResults\": 60, \"HideDisabled\": true}")
                    .when().post("/").then().statusCode(200).body("Identities.IdentityId", equalTo(List.of(source)));

            action("UnlinkDeveloperIdentity")
                    .body(pool + ", \"IdentityId\": \"" + source + "\", \"DeveloperProviderName\": "
                            + "\"login.floci.test\", \"DeveloperUserIdentifier\": \"destination\"}")
                    .when().post("/").then().statusCode(200).body(emptyString());
            action("LookupDeveloperIdentity")
                    .body(pool + ", \"DeveloperUserIdentifier\": \"destination\", \"MaxResults\": 1}")
                    .when().post("/").then().statusCode(400).body("__type", equalTo("NotAuthorizedException"))
                    .body("message", equalTo("You do not have access to this identity"));
        } finally {
            action("DeleteIdentityPool").body("{\"IdentityPoolId\": \"" + poolId + "\"}")
                    .when().post("/").then().statusCode(200);
        }
    }

    private static String developerIdentity(String poolId, String user) {
        return action("GetOpenIdTokenForDeveloperIdentity")
                .body("{\"IdentityPoolId\": \"" + poolId + "\", \"Logins\": {\"login.floci.test\": \"" + user
                        + "\"}}")
                .when().post("/").then().statusCode(200).extract().path("IdentityId");
    }

    @Test
    @Order(19)
    void unlinkIdentityTakesAUserPoolLoginAndQuotesNoToken() {
        String userPoolId = userPoolAction("CreateUserPool", "{\"PoolName\": \"unlink\"}")
                .extract().path("UserPool.Id");
        try {
            String clientId = userPoolAction("CreateUserPoolClient", "{\"UserPoolId\": \"" + userPoolId
                    + "\", \"ClientName\": \"unlink\", \"ExplicitAuthFlows\": [\"ALLOW_ADMIN_USER_PASSWORD_AUTH\", "
                    + "\"ALLOW_REFRESH_TOKEN_AUTH\"]}").extract().path("UserPoolClient.ClientId");
            String user = "{\"UserPoolId\": \"" + userPoolId + "\", \"Username\": \"ivy\"";
            userPoolAction("AdminCreateUser", user + ", \"MessageAction\": \"SUPPRESS\"}");
            userPoolAction("AdminSetUserPassword", user + ", \"Password\": \"Unlink-Pw1!\", \"Permanent\": true}");
            String idToken = userPoolAction("AdminInitiateAuth", "{\"UserPoolId\": \"" + userPoolId
                    + "\", \"ClientId\": \"" + clientId + "\", \"AuthFlow\": \"ADMIN_USER_PASSWORD_AUTH\", "
                    + "\"AuthParameters\": {\"USERNAME\": \"ivy\", \"PASSWORD\": \"Unlink-Pw1!\"}}")
                    .extract().path("AuthenticationResult.IdToken");
            String provider = "cognito-idp.us-east-1.amazonaws.com/" + userPoolId;
            String poolId = action("CreateIdentityPool")
                    .body("{\"IdentityPoolName\": \"unlink\", \"AllowUnauthenticatedIdentities\": false, "
                            + "\"CognitoIdentityProviders\": [{\"ProviderName\": \"" + provider + "\", \"ClientId\": \""
                            + clientId + "\"}]}")
                    .when().post("/").then().statusCode(200).extract().path("IdentityPoolId");
            String logins = "\"Logins\": {\"" + provider + "\": \"" + idToken + "\"}";
            try {
                String identity = action("GetId").body("{\"IdentityPoolId\": \"" + poolId + "\", " + logins + "}")
                        .when().post("/").then().statusCode(200).extract().path("IdentityId");
                String unlink = "{\"IdentityId\": \"" + identity + "\", \"LoginsToRemove\": [\"" + provider + "\"], ";
                action("UnlinkIdentity").body(unlink + "\"Logins\": {\"" + provider + "\": \"\"}}")
                        .when().post("/").then().statusCode(400).body("__type", equalTo("ValidationException"))
                        .body("message", equalTo("1 validation error detected: Value at 'logins' failed to satisfy "
                                + "constraint: Map value must satisfy constraint: [Member must have length less than or "
                                + "equal to 50000, Member must have length greater than or equal to 1]"));
                action("UnlinkIdentity").body(unlink + logins + "}")
                        .when().post("/").then().statusCode(200).body(emptyString());
                action("DescribeIdentity").body("{\"IdentityId\": \"" + identity + "\"}")
                        .when().post("/").then().statusCode(200).body("Logins", equalTo(List.of("DISABLED")));
            } finally {
                action("DeleteIdentityPool").body("{\"IdentityPoolId\": \"" + poolId + "\"}")
                        .when().post("/").then().statusCode(200);
            }
        } finally {
            userPoolAction("DeleteUserPool", "{\"UserPoolId\": \"" + userPoolId + "\"}");
        }
    }

    @Test
    @Order(20)
    void deleteIdentityPool() {
        action("DeleteIdentityPool")
            .body("{\"IdentityPoolId\": \"" + identityPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        action("DescribeIdentityPool")
            .body("{\"IdentityPoolId\": \"" + identityPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(21)
    void createIdentityPoolRequiresAllowUnauthenticatedIdentities() {
        action("CreateIdentityPool")
            .body("{\"IdentityPoolName\": \"missing member\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value null at 'allowUnauthenticatedIdentities'"
                    + " failed to satisfy constraint: Member must not be null"));
    }

    @Test
    @Order(22)
    void tagResourceWithCrossRegionArnWritesBackToThePoolRegion() {
        String euPoolId = action("CreateIdentityPool")
            .header("Authorization", EU_WEST_1_AUTHORIZATION)
            .body("{\"IdentityPoolName\": \"eu pool\", \"AllowUnauthenticatedIdentities\": false}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolId", matchesPattern("eu-west-1:[0-9a-f-]{36}"))
            .extract().path("IdentityPoolId");
        String euPoolArn = "arn:aws:cognito-identity:eu-west-1:000000000000:identitypool/" + euPoolId;

        action("TagResource")
            .body("""
                {"ResourceArn": "%s", "Tags": {"env": "eu"}}
                """.formatted(euPoolArn))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        action("DescribeIdentityPool")
            .header("Authorization", EU_WEST_1_AUTHORIZATION)
            .body("{\"IdentityPoolId\": \"" + euPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPoolTags.env", equalTo("eu"));

        action("DescribeIdentityPool")
            .body("{\"IdentityPoolId\": \"" + euPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));

        action("ListIdentityPools")
            .body("{\"MaxResults\": 60}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("IdentityPools.IdentityPoolId", not(hasItem(euPoolId)));

        action("DeleteIdentityPool")
            .header("Authorization", EU_WEST_1_AUTHORIZATION)
            .body("{\"IdentityPoolId\": \"" + euPoolId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(23)
    void createIdentityPoolRejectsNonBooleanAllowUnauthenticatedIdentities() {
        action("CreateIdentityPool")
            .body("{\"IdentityPoolName\": \"wrong type\", \"AllowUnauthenticatedIdentities\": \"true\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo("AllowUnauthenticatedIdentities must be a boolean."));
    }

    @Test
    @Order(24)
    void getIdWithAUserPoolTokenIsRefusedOnceTheUserPoolNoLongerStandsBehindIt() {
        String userPoolId = userPoolAction("CreateUserPool", "{\"PoolName\": \"get-id-users\"}")
                .extract().path("UserPool.Id");
        String clientId = userPoolAction("CreateUserPoolClient", """
                {"UserPoolId": "%s", "ClientName": "get-id-app",
                 "ExplicitAuthFlows": ["ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"]}
                """.formatted(userPoolId)).extract().path("UserPoolClient.ClientId");
        String provider = "cognito-idp.us-east-1.amazonaws.com/" + userPoolId;
        String checked = identityPool(provider, clientId, true);
        String unchecked = identityPool(provider, clientId, false);

        Map<String, String> tokens = new LinkedHashMap<>();
        Map<String, String> accessTokens = new LinkedHashMap<>();
        Map<String, String> identities = new LinkedHashMap<>();
        for (String user : List.of("signed-out", "disabled", "deleted")) {
            userPoolAction("AdminCreateUser", """
                    {"UserPoolId": "%s", "Username": "%s", "MessageAction": "SUPPRESS"}
                    """.formatted(userPoolId, user));
            userPoolAction("AdminSetUserPassword", """
                    {"UserPoolId": "%s", "Username": "%s", "Password": "Get-Id-Passw0rd!", "Permanent": true}
                    """.formatted(userPoolId, user));
            Map<String, String> authentication = userPoolAction("AdminInitiateAuth", """
                    {"UserPoolId": "%s", "ClientId": "%s", "AuthFlow": "ADMIN_USER_PASSWORD_AUTH",
                     "AuthParameters": {"USERNAME": "%s", "PASSWORD": "Get-Id-Passw0rd!"}}
                    """.formatted(userPoolId, clientId, user)).extract().path("AuthenticationResult");
            String token = authentication.get("IdToken");
            accessTokens.put(user, authentication.get("AccessToken"));
            String identity = getId(checked, provider, token).statusCode(200)
                    .body("IdentityId", matchesPattern("us-east-1:[0-9a-f-]{36}"))
                    .extract().path("IdentityId");
            getId(checked, provider, token).statusCode(200).body("IdentityId", equalTo(identity));
            tokens.put(user, token);
            identities.put(user, getId(unchecked, provider, token).statusCode(200).extract().path("IdentityId"));
        }

        userPoolAction("AdminUserGlobalSignOut", """
                {"UserPoolId": "%s", "Username": "signed-out"}
                """.formatted(userPoolId));
        userPoolAction("AdminDisableUser", """
                {"UserPoolId": "%s", "Username": "disabled"}
                """.formatted(userPoolId));
        userPoolAction("AdminDeleteUser", """
                {"UserPoolId": "%s", "Username": "deleted"}
                """.formatted(userPoolId));

        tokens.forEach((user, token) -> {
            getId(checked, provider, token).statusCode(400)
                    .body("__type", equalTo("NotAuthorizedException"))
                    .body("message", equalTo("Token is inactive"));
            getId(unchecked, provider, token).statusCode(200).body("IdentityId", equalTo(identities.get(user)));
        });
        getId(checked, provider, "not-a-jwt-token").statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid login token. Not a valid OpenId Connect identity token."));

        // These hold whatever ServerSideTokenCheck says: a token the user pool did not sign, an access token, and an
        // ID token of an app client the pool is not configured with.
        String live = tokens.get("signed-out");
        String forged = live.substring(0, live.lastIndexOf('.') + 1) + "Zm9yZ2Vk";
        getId(unchecked, provider, forged).statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid login token. Token signature invalid."));
        getId(unchecked, provider, accessTokens.get("signed-out")).statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid login token. Missing a required claim: aud"));
        String identity = identities.get("signed-out");
        action("GetOpenIdToken").body("{\"IdentityId\": \"%s\", \"Logins\": {\"%s\": \"%s\"}}"
                        .formatted(identity, provider, live)).when().post("/").then().statusCode(200)
                .body("IdentityId", equalTo(identity)).body("Token", matchesPattern("[\\w-]+\\.[\\w-]+\\.[\\w-]+"));
        action("GetOpenIdToken").body("{\"IdentityId\": \"not-a-well-formed-identity-id\"}").when().post("/").then()
                .statusCode(400).body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value 'not-a-well-formed-identity-id' at "
                        + "'identityId' failed to satisfy constraint: Member must satisfy regular expression pattern: "
                        + "[\\w-]+:[0-9a-f-]+"));
        getId(identityPool(provider, "anotherappclient", false), provider, live).statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Token is not from a supported provider of this identity pool."));
    }

    private static String identityPool(String provider, String clientId, boolean serverSideTokenCheck) {
        return action("CreateIdentityPool")
            .body("""
                {"IdentityPoolName": "get id", "AllowUnauthenticatedIdentities": false,
                 "CognitoIdentityProviders": [
                   {"ProviderName": "%s", "ClientId": "%s", "ServerSideTokenCheck": %s}]}
                """.formatted(provider, clientId, serverSideTokenCheck))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("IdentityPoolId");
    }

    private static ValidatableResponse getId(String identityPoolId, String provider, String token) {
        return action("GetId")
            .body("""
                {"IdentityPoolId": "%s", "Logins": {"%s": "%s"}}
                """.formatted(identityPoolId, provider, token))
        .when()
            .post("/")
        .then();
    }
}
