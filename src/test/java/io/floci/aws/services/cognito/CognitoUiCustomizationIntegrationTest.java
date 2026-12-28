package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoCustomDomainFixtures.customDomain;
import static io.floci.aws.services.cognito.CognitoCustomDomainFixtures.requestCertificate;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.CODE_CLIENT;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createClient;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createDomain;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createPool;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.page;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Classic hosted UI branding: the stored CSS and logo, and the pages they apply to. */
@QuarkusTest
class CognitoUiCustomizationIntegrationTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3};
    private static final String CSS = ".submitButton-customizable { background-color: #112233; }";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aPoolWithoutADomainIsRefused() throws Exception {
        String poolId = createPool("");
        for (String action : new String[] {"SetUICustomization", "GetUICustomization"}) {
            cognitoAction(action, "{\"UserPoolId\":\"" + poolId + "\"}")
                    .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        }
    }

    @Test
    void aClientUsesThePoolsBrandingUntilItHasItsOwn() throws Exception {
        String poolId = createPool("");
        String clientId = createClient(poolId, "");
        createDomain(poolId, 1);
        assertTrue(get(poolId, clientId).isEmpty());

        JsonNode shared = set(poolId, "\"CSS\":\"" + CSS + "\"");
        assertEquals("ALL", shared.path("ClientId").asString());
        assertTrue(shared.path("CSSVersion").asString().matches("[0-9]{14}"));
        assertFalse(shared.has("ImageUrl"));
        assertEquals(shared, get(poolId, clientId));

        JsonNode own = set(poolId, "\"ClientId\":\"" + clientId + "\",\"CSS\":\".label-customizable {}\"");
        assertEquals(clientId, own.path("ClientId").asString());
        assertEquals(own, get(poolId, clientId));
        assertEquals(shared, get(poolId, "ALL"));

        set(poolId, "\"ClientId\":\"" + clientId + "\"");
        assertEquals(shared, get(poolId, clientId));
    }

    @Test
    void theLogoIsServedAtItsUrlAndASetWithoutOneRemovesIt() throws Exception {
        String poolId = createPool("");
        createDomain(poolId, 1);
        String url = set(poolId, "\"ImageFile\":\"" + Base64.getEncoder().encodeToString(PNG) + "\"")
                .path("ImageUrl").asString();
        String path = URI.create(url).getPath();
        Response logo = given().when().get(path);
        logo.then().statusCode(200).header("Content-Type", equalTo("image/png"))
                .header("X-Content-Type-Options", equalTo("nosniff"));
        assertArrayEquals(PNG, logo.asByteArray());

        assertFalse(set(poolId, "\"CSS\":\"" + CSS + "\"").has("ImageUrl"));
        given().when().get(path).then().statusCode(404);
    }

    @Test
    void aLogoOver100KbIsRefusedAndChangesNothing() throws Exception {
        String poolId = createPool("");
        createDomain(poolId, 1);
        JsonNode before = set(poolId, "\"CSS\":\"" + CSS + "\"");
        cognitoAction("SetUICustomization", "{\"UserPoolId\":\"" + poolId + "\",\"ImageFile\":\""
                + Base64.getEncoder().encodeToString(new byte[100 * 1024 + 1]) + "\"}")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("The image must be less than 100KB."));
        assertEquals(before, get(poolId, "ALL"));
        assertTrue(set(poolId, "\"ImageFile\":\"" + Base64.getEncoder().encodeToString(new byte[100 * 1024]) + "\"")
                .has("ImageUrl"));
    }

    @Test
    void theClassicPagesCarryTheBrandingAndManagedLoginDoesNot() throws Exception {
        String css = CSS + " </style><script>alert(1)</script></STYLE><script>alert(2)</script>";
        for (int version : new int[] {1, 2}) {
            String poolId = createPool("");
            String clientId = createClient(poolId, CODE_CLIENT);
            createDomain(poolId, version);
            String logo = set(poolId, "\"CSS\":\"" + css + "\",\"ImageFile\":\""
                    + Base64.getEncoder().encodeToString(PNG) + "\"").path("ImageUrl").asString();
            Response page = page(null, "/cognito-idp/login", clientId, null);
            page.then().statusCode(200);
            String html = page.asString();
            assertFalse(html.toLowerCase(Locale.ROOT).contains("</style><script>"), html);
            assertEquals(version == 1, html.contains(CSS), html);
            assertEquals(version == 1, html.contains("src=\"" + logo + "\""), html);
            assertEquals(version == 1, html.contains("<button class=\"submitButton-customizable\""), html);
            String policy = page.header("Content-Security-Policy");
            assertEquals(version == 1, policy.contains("; style-src 'sha256-"), policy);
            assertEquals(version == 1, policy.endsWith("; img-src " + logo), policy);
        }
    }

    @Test
    void eachDomainOfAPoolHasThePagesOfItsOwnBrandingVersion() throws Exception {
        for (int version : new int[] {1, 2}) {
            String poolId = createPool("");
            String clientId = createClient(poolId, CODE_CLIENT);
            createDomain(poolId, version);
            String domain = "brand-" + UUID.randomUUID() + ".example.test";
            cognitoJson("CreateUserPoolDomain", customDomain(domain, poolId, requestCertificate(domain))
                    .replaceFirst("\\{", "{\"ManagedLoginVersion\": " + (3 - version) + ","));
            set(poolId, "\"CSS\":\"" + CSS + "\"");
            assertEquals(version == 1, page(null, "/cognito-idp/login", clientId, null).asString().contains(CSS));
            Response onCustomDomain = page(domain, "/login", clientId, null);
            onCustomDomain.then().statusCode(200);
            assertEquals(version == 2, onCustomDomain.asString().contains(CSS));
        }
    }

    @Test
    void aLogoReplacedWithinTheSecondGetsAnotherUrl() throws Exception {
        String poolId = createPool("");
        createDomain(poolId, 1);
        Set<String> urls = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            JsonNode replaced = set(poolId, "\"ImageFile\":\"" + Base64.getEncoder().encodeToString(PNG) + "\"");
            assertTrue(replaced.path("CSSVersion").asString().matches("[0-9]{14}"));
            urls.add(replaced.path("ImageUrl").asString());
        }
        assertEquals(3, urls.size());
    }

    private static JsonNode set(String poolId, String members) throws Exception {
        return cognitoJson("SetUICustomization", "{\"UserPoolId\":\"" + poolId + "\"," + members + "}")
                .path("UICustomization");
    }

    private static JsonNode get(String poolId, String clientId) throws Exception {
        return cognitoJson("GetUICustomization",
                "{\"UserPoolId\":\"" + poolId + "\",\"ClientId\":\"" + clientId + "\"}").path("UICustomization");
    }
}
