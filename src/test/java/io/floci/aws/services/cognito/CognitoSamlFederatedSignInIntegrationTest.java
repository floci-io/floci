package io.floci.aws.services.cognito;

import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;

import static io.floci.aws.services.cognito.CognitoCustomDomainFixtures.customDomain;
import static io.floci.aws.services.cognito.CognitoCustomDomainFixtures.jwtPayload;
import static io.floci.aws.services.cognito.CognitoCustomDomainFixtures.requestCertificate;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.floci.aws.services.cognito.SamlTestIdentityProvider.queryParameter;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@QuarkusTest
class CognitoSamlFederatedSignInIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String CALLBACK = "https://client.example/callback";
    private static final SamlTestIdentityProvider IDP = new SamlTestIdentityProvider();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Inject
    MutableClock clock;

    /** A response at the server's time, which the test profile's clock keeps. */
    private SamlTestIdentityProvider.ResponseSpec spec(String poolId, String requestId, String assertionConsumerServiceUrl) {
        SamlTestIdentityProvider.ResponseSpec spec = new SamlTestIdentityProvider.ResponseSpec(poolId, requestId,
                assertionConsumerServiceUrl);
        spec.now = clock.instant();
        return spec;
    }

    private record Pool(String poolId, String clientId) {}

    private static Pool samlPool(String usernameConfiguration) throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"SamlFederationPool"%s}
                """.formatted(usernameConfiguration)).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"saml-client","AllowedOAuthFlowsUserPoolClient":true,
                 "AllowedOAuthFlows":["code"],"AllowedOAuthScopes":["openid","email","profile"],
                 "SupportedIdentityProviders":["samlidp"],"CallbackURLs":["%s"]}
                """.formatted(poolId, CALLBACK)).path("UserPoolClient").path("ClientId").asString();
        cognitoJson("CreateIdentityProvider", """
                {"UserPoolId":"%s","ProviderName":"samlidp","ProviderType":"SAML",
                 "ProviderDetails":{"MetadataFile":%s},
                 "AttributeMapping":{"email":"email","given_name":"firstName","custom:groups":"groups"}}
                """.formatted(poolId, quote(IDP.metadata())));
        return new Pool(poolId, clientId);
    }

    private static String authorize(Pool pool, String host, String path) {
        RequestSpecification request = given().redirects().follow(false);
        if (host != null) {
            request.header("Host", host);
        }
        return request.queryParam("client_id", pool.clientId()).queryParam("redirect_uri", CALLBACK)
                .queryParam("response_type", "code").queryParam("scope", "openid email")
                .queryParam("identity_provider", "samlidp").queryParam("state", "client-state")
                .when().get(path).then().statusCode(302).extract().header("Location");
    }

    private static ValidatableResponse postResponse(String host, String path,
                                                    String samlResponse, String relayState) {
        RequestSpecification request = given().redirects().follow(false);
        if (host != null) {
            request.header("Host", host);
        }
        return request.formParam("SAMLResponse", samlResponse).formParam("RelayState", relayState)
                .when().post(path).then();
    }

    @Test
    void samlProviderSignsInOnFlociHostAndReconcilesTheUserByNameId() throws Exception {
        Pool pool = samlPool("");
        cognitoJson("AddCustomAttributes", """
                {"UserPoolId":"%s","CustomAttributes":[{"Name":"groups","AttributeDataType":"String","Mutable":true}]}
                """.formatted(pool.poolId()));

        String idToken = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            String location = authorize(pool, null, "/cognito-idp/oauth2/authorize");
            assertEquals(SamlTestIdentityProvider.SSO_URL, location.substring(0, location.indexOf('?')));
            Element authnRequest = SamlTestIdentityProvider.authnRequestElement(location);
            String acs = authnRequest.getAttribute("AssertionConsumerServiceURL");
            assertEquals("/cognito-idp/saml2/idpresponse", URI.create(acs).getPath());
            String relayState = queryParameter(location, "RelayState");
            assertEquals("_" + relayState, authnRequest.getAttribute("ID"));

            SamlTestIdentityProvider.ResponseSpec spec = spec(
                    pool.poolId(), authnRequest.getAttribute("ID"), acs);
            spec.attributes.put("groups", List.of("admins", "auditors"));
            String callback = postResponse(null, "/cognito-idp/saml2/idpresponse", IDP.response(spec), relayState)
                    .statusCode(302).extract().header("Location");
            assertEquals(CALLBACK, callback.substring(0, callback.indexOf('?')));
            assertEquals("client-state", queryParameter(callback, "state"));

            idToken = given().formParam("grant_type", "authorization_code").formParam("client_id", pool.clientId())
                    .formParam("code", queryParameter(callback, "code")).formParam("redirect_uri", CALLBACK)
                    .when().post("/cognito-idp/oauth2/token")
                    .then().statusCode(200).body("token_type", equalTo("Bearer")).extract().path("id_token");

            // The RelayState names a transaction that the response consumed.
            postResponse(null, "/cognito-idp/saml2/idpresponse", IDP.response(spec), relayState)
                    .statusCode(400).body("error", equalTo("invalid_request"))
                    .body("error_description", equalTo("Invalid relayState from identity provider"));
        }

        JsonNode users = cognitoJson("ListUsers", "{\"UserPoolId\":\"%s\"}".formatted(pool.poolId())).path("Users");
        assertEquals(1, users.size());
        JsonNode user = users.get(0);
        assertEquals("samlidp_SamlUser@Example.com", user.path("Username").asString());
        assertEquals("EXTERNAL_PROVIDER", user.path("UserStatus").asString());
        JsonNode attributes = user.path("Attributes");
        assertEquals("saml.user@example.com", attributeValue(attributes, "email"));
        assertEquals("Saml", attributeValue(attributes, "given_name"));
        assertEquals("[admins, auditors]", attributeValue(attributes, "custom:groups"));
        JsonNode identity = OBJECT_MAPPER.readTree(attributeValue(attributes, "identities")).get(0);
        assertEquals("samlidp", identity.path("providerName").asString());
        assertEquals("SAML", identity.path("providerType").asString());
        assertEquals("SamlUser@Example.com", identity.path("userId").asString());
        assertEquals(SamlTestIdentityProvider.ENTITY_ID, identity.path("issuer").asString());
        assertEquals(OBJECT_MAPPER.readTree("""
                [{"userId":"SamlUser@Example.com","providerName":"samlidp","providerType":"SAML",
                  "issuer":"%s","primary":"true","dateCreated":"%s"}]
                """.formatted(SamlTestIdentityProvider.ENTITY_ID, identity.path("dateCreated").stringValue())),
                jwtPayload(idToken).path("identities"));
    }

    @Test
    void caseInsensitivePoolLowercasesTheWholeUsername() throws Exception {
        Pool pool = samlPool(",\"UsernameConfiguration\":{\"CaseSensitive\":false}");
        String location = authorize(pool, null, "/cognito-idp/oauth2/authorize");
        Element authnRequest = SamlTestIdentityProvider.authnRequestElement(location);
        SamlTestIdentityProvider.ResponseSpec spec = spec(pool.poolId(),
                authnRequest.getAttribute("ID"), authnRequest.getAttribute("AssertionConsumerServiceURL"));
        postResponse(null, "/cognito-idp/saml2/idpresponse", IDP.response(spec), queryParameter(location, "RelayState"))
                .statusCode(302);

        JsonNode users = cognitoJson("ListUsers", "{\"UserPoolId\":\"%s\"}".formatted(pool.poolId())).path("Users");
        assertEquals("samlidp_samluser@example.com", users.get(0).path("Username").asString());
    }

    @Test
    void customDomainServesTheAssertionConsumerService() throws Exception {
        Pool pool = samlPool("");
        String domain = "saml-" + System.nanoTime() + ".teos.localhost.floci.io";
        cognitoJson("CreateUserPoolDomain", customDomain(domain, pool.poolId(), requestCertificate(domain)));

        String location = authorize(pool, domain, "/oauth2/authorize");
        Element authnRequest = SamlTestIdentityProvider.authnRequestElement(location);
        String acs = authnRequest.getAttribute("AssertionConsumerServiceURL");
        assertEquals("https://" + domain + "/saml2/idpresponse", acs);

        SamlTestIdentityProvider.ResponseSpec spec = spec(pool.poolId(),
                authnRequest.getAttribute("ID"), acs);
        String callback = postResponse(domain, "/saml2/idpresponse", IDP.response(spec),
                queryParameter(location, "RelayState")).statusCode(302).extract().header("Location");
        assertNotNull(queryParameter(callback, "code"));

        given().redirects().follow(false).header("Host", domain).when().get("/saml2/idpresponse")
                .then().statusCode(405).header("Allow", equalTo("POST"));
    }

    @Test
    void refusedResponseReturnsToTheCallbackWithServerError() throws Exception {
        Pool pool = samlPool("");
        String location = authorize(pool, null, "/cognito-idp/oauth2/authorize");
        Element authnRequest = SamlTestIdentityProvider.authnRequestElement(location);
        SamlTestIdentityProvider.ResponseSpec spec = spec(pool.poolId(),
                authnRequest.getAttribute("ID"), authnRequest.getAttribute("AssertionConsumerServiceURL"));
        String otherKey = new SamlTestIdentityProvider().response(spec);

        String callback = postResponse(null, "/cognito-idp/saml2/idpresponse", otherKey,
                queryParameter(location, "RelayState")).statusCode(302).extract().header("Location");
        assertEquals(CALLBACK, callback.substring(0, callback.indexOf('?')));
        assertEquals("server_error", queryParameter(callback, "error"));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": SAML Response signature is invalid. ",
                queryParameter(callback, "error_description"));
        assertEquals("client-state", queryParameter(callback, "state"));
        JsonNode users = cognitoJson("ListUsers", "{\"UserPoolId\":\"%s\"}".formatted(pool.poolId())).path("Users");
        assertEquals(0, users.size());
    }

    @Test
    void responseWithoutRelayStateIsRefused() {
        postResponse(null, "/cognito-idp/saml2/idpresponse", "PHJlc3BvbnNlLz4=", "")
                .statusCode(400).body("error_description", equalTo("SAMLResponse and RelayState are required"));
    }

    private static String attributeValue(JsonNode attributes, String name) {
        for (JsonNode attribute : attributes) {
            if (name.equals(attribute.path("Name").asString())) {
                return attribute.path("Value").asString();
            }
        }
        return null;
    }

    private static String quote(String value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
