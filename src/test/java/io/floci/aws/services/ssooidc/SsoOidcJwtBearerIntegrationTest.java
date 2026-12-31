package io.floci.aws.services.ssooidc;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.testing.LocalOidcIssuer;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code CreateTokenWithIAM}'s JWT Bearer grant takes only an assertion its trusted token issuer signed, verified with
 * the keys the issuer publishes, and carrying the claims the IAM Identity Center User Guide requires.
 */
@QuarkusTest
class SsoOidcJwtBearerIntegrationTest {

    private static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    private static final String AUDIENCE = "floci-app";
    private static final String NOT_AUTHORIZED = "assertion issuer, audience or signature is not authorized";
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/sso-oauth/aws4_request";

    @Inject
    SsoAdminService ssoAdminService;

    @Inject
    ObjectMapper mapper;

    private LocalOidcIssuer issuer;
    private String trustedIssuerArn;
    private String applicationArn;

    @BeforeEach
    void trustTheIssuer() throws Exception {
        issuer = LocalOidcIssuer.start();
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        ObjectNode trusted = mapper.createObjectNode();
        trusted.put("InstanceArn", ssoAdminService.getInstanceArn());
        trusted.put("Name", "issuer-" + suffix);
        trusted.put("TrustedTokenIssuerType", "OIDC_JWT");
        trusted.putObject("TrustedTokenIssuerConfiguration").putObject("OidcJwtConfiguration")
                .put("IssuerUrl", issuer.url())
                .put("ClaimAttributePath", "sub")
                .put("IdentityStoreAttributePath", "userName")
                .put("JwksRetrievalOption", "OPEN_ID_DISCOVERY");
        trustedIssuerArn = ssoAdminService.createTrustedTokenIssuer(trusted, "000000000000").trustedTokenIssuerArn();

        ObjectNode application = mapper.createObjectNode();
        application.put("InstanceArn", ssoAdminService.getInstanceArn());
        application.put("ApplicationProviderArn", "arn:aws:sso::aws:applicationProvider/custom");
        application.put("Name", "JWT Bearer " + suffix);
        applicationArn = ssoAdminService.createApplication(application, "000000000000", "us-east-1").applicationArn();

        ObjectNode authentication = mapper.createObjectNode();
        authentication.put("ApplicationArn", applicationArn);
        authentication.put("AuthenticationMethodType", "IAM");
        ObjectNode policy = authentication.putObject("AuthenticationMethod").putObject("Iam").putObject("ActorPolicy");
        policy.put("Version", "2012-10-17");
        policy.putArray("Statement").addObject().put("Effect", "Allow").put("Principal", "*")
                .put("Action", "sso-oauth:CreateTokenWithIAM").put("Resource", "*");
        ssoAdminService.putApplicationAuthenticationMethod(authentication);

        ObjectNode grant = mapper.createObjectNode();
        grant.put("ApplicationArn", applicationArn);
        grant.put("GrantType", GRANT_TYPE);
        ObjectNode authorized = grant.putObject("Grant").putObject("JwtBearer").putArray("AuthorizedTokenIssuers")
                .addObject();
        authorized.put("TrustedTokenIssuerArn", trustedIssuerArn);
        authorized.putArray("AuthorizedAudiences").add(AUDIENCE);
        ssoAdminService.putApplicationGrant(grant);
    }

    @AfterEach
    void removeTheIssuer() {
        issuer.close();
        if (applicationArn != null) {
            ssoAdminService.deleteApplication(applicationArn);
        }
        if (trustedIssuerArn != null) {
            ssoAdminService.deleteTrustedTokenIssuer(
                    mapper.createObjectNode().put("TrustedTokenIssuerArn", trustedIssuerArn));
        }
    }

    @Test
    void anAssertionTheTrustedIssuerSignedIsExchanged() throws Exception {
        exchange(issuer.sign(claims().toString())).statusCode(200)
                .body("accessToken", matchesPattern("[0-9a-f]{64}"))
                .body("awsAdditionalDetails.identityContext", not(blankOrNullString()));
    }

    /**
     * The trusted token issuer requirements name no {@code kid}, and OpenID Connect Core 1.0 asks for one only where
     * the issuer publishes several keys, so an assertion naming none is verified with the one key the issuer publishes.
     * The named assertion first refreshes any key set cached for an earlier issuer on the same port.
     */
    @Test
    void anAssertionNamingNoKeyIsVerifiedWithTheOneKeyTheIssuerPublishes() throws Exception {
        exchange(issuer.sign(claims().toString())).statusCode(200);

        exchange(issuer.signNamingNoKey(claims().toString())).statusCode(200)
                .body("accessToken", matchesPattern("[0-9a-f]{64}"));
    }

    @Test
    void anAssertionWhoseClaimsWereChangedAfterSigningIsRefused() throws Exception {
        String[] signed = issuer.sign(claims().toString()).split("\\.");
        String forged = Base64Url.encode(claims().put("sub", "someone-else").toString());

        refused(exchange(signed[0] + "." + forged + "." + signed[2]), NOT_AUTHORIZED);
    }

    @Test
    void anUnsignedAssertionIsRefused() {
        String unsigned = Base64Url.encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "."
                + Base64Url.encode(claims().toString()) + ".";

        refused(exchange(unsigned), NOT_AUTHORIZED);
    }

    @Test
    void anAssertionAnotherKeySignedIsRefusedWhicheverKeyItNames() throws Exception {
        for (String kid : new String[] {issuer.keyId(), "a-key-the-issuer-does-not-publish", null}) {
            refused(exchange(LocalOidcIssuer.sign(claims().toString(), kid, LocalOidcIssuer.rsaKeys().getPrivate())),
                    NOT_AUTHORIZED);
        }
    }

    @Test
    void anAssertionIsRefusedWhenTheIssuersKeysCannotBeRead() throws Exception {
        String assertion = issuer.sign(claims().toString());
        issuer.close();

        refused(exchange(assertion), NOT_AUTHORIZED);
    }

    @Test
    void anAssertionForAnotherAudienceOrIssuerIsRefusedWithoutReadingTheIssuersKeys() throws Exception {
        refused(exchange(issuer.sign(claims().put("aud", "another-app").toString())), NOT_AUTHORIZED);
        refused(exchange(issuer.sign(claims().put("iss", issuer.url() + "/other").toString())), NOT_AUTHORIZED);

        assertEquals(0, issuer.requests());
    }

    @ParameterizedTest
    @ValueSource(strings = {"iss", "sub", "aud", "exp"})
    void anAssertionWithoutAClaimTheGuideRequiresIsRefused(String claim) throws Exception {
        ObjectNode claims = claims();
        claims.remove(claim);

        refused(exchange(issuer.sign(claims.toString())), "assertion must contain " + claim);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "\"claims\""})
    void anAssertionWhosePayloadIsNoObjectIsRefused(String payload) throws Exception {
        refused(exchange(issuer.sign(payload)), "assertion must contain exp");
    }

    @Test
    void anAssertionOutsideItsValidityIsRefused() throws Exception {
        long now = Instant.now().getEpochSecond();

        exchange(issuer.sign(claims().put("exp", now - 60).toString())).statusCode(400)
                .header("x-amzn-ErrorType", "ExpiredTokenException").body("error", equalTo("expired_token"));
        refused(exchange(issuer.sign(claims().put("nbf", now + 600).toString())), "assertion is not valid yet");
    }

    private ObjectNode claims() {
        return mapper.createObjectNode().put("iss", issuer.url()).put("sub", "jane").put("aud", AUDIENCE)
                .put("exp", Instant.now().getEpochSecond() + 600);
    }

    private ValidatableResponse exchange(String assertion) {
        ObjectNode request = mapper.createObjectNode().put("clientId", applicationArn).put("grantType", GRANT_TYPE)
                .put("assertion", assertion);
        request.putArray("scope").add("openid");
        return given().contentType("application/json").header("Authorization", AUTH_HEADER).body(request.toString())
                .when().post("/token?aws_iam=t").then();
    }

    private static void refused(ValidatableResponse response, String description) {
        response.statusCode(400).header("x-amzn-ErrorType", "InvalidGrantException")
                .body("error", equalTo("invalid_grant")).body("error_description", equalTo(description));
    }
}
