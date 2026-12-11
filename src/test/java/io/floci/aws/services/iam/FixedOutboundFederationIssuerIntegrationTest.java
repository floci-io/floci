package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code floci.services.iam.outbound-federation-issuer-id} fixes the default account's issuer, so a
 * stack can be given the issuer a relying party checks {@code iss} against, and the key set route
 * that same UUID keys, before either exists. Without it the issuer is a UUID minted on the first
 * enable, which changes with every fresh data volume.
 *
 * <p>The routes are checked as a relying party reaches them, by the configured UUID and with no AWS
 * credential, which is what makes a fixed one worth having: {@link
 * StsWebIdentityWellKnownIntegrationTest} proves the signature a token carries verifies against the
 * key set, and this proves the configured UUID is the one that leads there.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
class FixedOutboundFederationIssuerIntegrationTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    /** The UUID the shared profile configures, in the lowercase form {@code UUID.randomUUID()} prints. */
    private static final String ISSUER_ID = ScopedServiceSettingsProfile.OUTBOUND_FEDERATION_ISSUER_ID;
    private static final String ISSUER = "https://" + ISSUER_ID + ".tokens.sts.global.api.aws";

    private static final String INFO_RESPONSE = "GetOutboundWebIdentityFederationInfoResponse"
            + ".GetOutboundWebIdentityFederationInfoResult.IssuerIdentifier";
    private static final String ENABLE_RESPONSE = "EnableOutboundWebIdentityFederationResponse"
            + ".EnableOutboundWebIdentityFederationResult.IssuerIdentifier";
    private static final String TOKEN =
            "GetWebIdentityTokenResponse.GetWebIdentityTokenResult.WebIdentityToken";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** A request signed as {@code account} for {@code service}; signatures are not validated here. */
    private static RequestSpecification signed(String account, String service) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                + "/20261116/us-east-1/" + service + "/aws4_request");
    }

    private static RequestSpecification iam(String account, String action) {
        return signed(account, "iam").formParam("Action", action);
    }

    /** Turns the feature on for {@code account} if it is off, and answers with its issuer. */
    private static String enabledIssuer(String account) {
        iam(account, "EnableOutboundWebIdentityFederation").when().post("/");
        return iam(account, "GetOutboundWebIdentityFederationInfo")
                .when().post("/").then().statusCode(200).extract().path(INFO_RESPONSE);
    }

    private static String token(String account) {
        return signed(account, "sts")
                .formParam("Action", "GetWebIdentityToken")
                .formParam("Audience.member.1", "https://relying-party.example")
                .formParam("SigningAlgorithm", "RS256")
                .when().post("/").then().statusCode(200).extract().path(TOKEN);
    }

    /** One decoded segment of a JWT, read the way a relying party reads it before verifying. */
    private static JsonNode part(String token, int index) throws Exception {
        return MAPPER.readTree(Base64.getUrlDecoder().decode(token.split("\\.", -1)[index]));
    }

    /** The route a relying party fetches to resolve {@code issuerId} to a key set. */
    private static String wellKnown(String issuerId, String document) {
        return "/_floci/sts/web-identity/" + issuerId + "/.well-known/" + document;
    }

    /** The UUID an issuer URL carries as its first host label. */
    private static String issuerIdOf(String issuer) {
        String host = URI.create(issuer).getHost();
        return host.substring(0, host.indexOf('.'));
    }

    /**
     * The default account's issuer is the configured one, on the way it is reported, on the way a
     * token names it, and on the routes that key off its UUID.
     */
    @Test
    void theConfiguredIssuerIsReportedCarriedAndAnsweredFor() throws Exception {
        // The assertion below is a fresh enable, and the default account's federation outlives the
        // method that turned it on, so unwind whatever an earlier one left rather than order them.
        iam(DEFAULT_ACCOUNT, "DisableOutboundWebIdentityFederation").when().post("/");
        assertEquals(ISSUER, iam(DEFAULT_ACCOUNT, "EnableOutboundWebIdentityFederation")
                .when().post("/").then().statusCode(200)
                .extract().path(ENABLE_RESPONSE));
        assertEquals(ISSUER, enabledIssuer(DEFAULT_ACCOUNT));

        String body = given().when().get(wellKnown(ISSUER_ID, "openid-configuration"))
                .then().statusCode(200).body("issuer", equalTo(ISSUER)).extract().asString();
        String jwksUri = MAPPER.readTree(body).path("jwks_uri").asString();
        assertEquals(wellKnown(ISSUER_ID, "jwks.json"), URI.create(jwksUri).getPath());

        JsonNode keySet = MAPPER.readTree(given().when().get(wellKnown(ISSUER_ID, "jwks.json"))
                .then().statusCode(200).extract().asString());
        assertEquals(2, keySet.path("keys").size(), keySet.toString());

        String token = token(DEFAULT_ACCOUNT);
        assertEquals(ISSUER, part(token, 1).path("iss").asString(),
                "a token minted under the fixed issuer has to name it");
        assertTrue(containsKid(keySet, part(token, 0).path("kid").asString()),
                "the key set the fixed UUID keys does not publish the token's key");
    }

    /**
     * An account other than the default one mints its own issuer: the routes resolve an issuer back
     * to a single account by its UUID, so a fixed one cannot be shared between them.
     */
    @Test
    void anotherAccountStillMintsAnIssuerOfItsOwn() throws Exception {
        String other = enabledIssuer("555555555557");

        assertNotEquals(ISSUER, other);
        assertNotEquals(ISSUER_ID, issuerIdOf(other));
        assertEquals(other, part(token("555555555557"), 1).path("iss").asString());
        given().when().get(wellKnown(issuerIdOf(other), "jwks.json")).then().statusCode(200);
        assertEquals(ISSUER, enabledIssuer(DEFAULT_ACCOUNT), "the default account keeps the fixed one");
    }

    private static boolean containsKid(JsonNode keySet, String kid) {
        for (JsonNode key : keySet.path("keys")) {
            if (kid.equals(key.path("kid").asString())) {
                return true;
            }
        }
        return false;
    }
}
