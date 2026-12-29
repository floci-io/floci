package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.CODE_CLIENT;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createClient;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createDomain;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.createPool;
import static io.floci.aws.services.cognito.CognitoHostedPageFixtures.page;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Terms documents of app clients, and the links to them on the managed login sign-up page. */
@QuarkusTest
class CognitoTermsIntegrationTest {

    /** Email sign-up, which the sign-up page needs. */
    private static final String SELF_SERVICE =
            ",\"UsernameAttributes\":[\"email\"],\"AutoVerifiedAttributes\":[\"email\"]";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aDocumentIsCreatedReadUpdatedAndDeleted() throws Exception {
        String poolId = createPool("");
        String clientId = createClient(poolId, "");
        JsonNode created = create(poolId, clientId, "terms-of-use", "https://example.com/terms").path("Terms");
        String termsId = created.path("TermsId").asString();
        assertEquals(poolId, created.path("UserPoolId").asString());
        assertEquals(clientId, created.path("ClientId").asString());
        assertEquals("https://example.com/terms", created.path("Links").path("cognito:default").asString());

        assertEquals(created, cognitoJson("DescribeTerms", byId(poolId, termsId)).path("Terms"));
        assertEquals(created, cognitoJson("DescribeTermsByClient", """
                {"UserPoolId":"%s","ClientId":"%s","TermsName":"terms-of-use"}
                """.formatted(poolId, clientId)).path("Terms"));

        JsonNode updated = cognitoJson("UpdateTerms", """
                {"UserPoolId":"%s","TermsId":"%s","TermsSource":"LINK","Enforcement":"NONE",
                 "Links":{"cognito:default":"https://example.com/v2","cognito:french":"https://example.com/fr"}}
                """.formatted(poolId, termsId)).path("Terms");
        assertEquals("terms-of-use", updated.path("TermsName").asString());
        assertEquals("https://example.com/fr", updated.path("Links").path("cognito:french").asString());

        cognitoAction("DeleteTerms", byId(poolId, termsId)).then().statusCode(200);
        for (String action : List.of("DescribeTerms", "DeleteTerms")) {
            cognitoAction(action, byId(poolId, termsId)).then().statusCode(400)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", equalTo("Terms does not exist."));
        }
    }

    @Test
    void aClientHasOneDocumentOfEachName() throws Exception {
        String poolId = createPool("");
        String clientId = createClient(poolId, "");
        create(poolId, clientId, "terms-of-use", "https://example.com/terms");
        String privacyId = create(poolId, clientId, "privacy-policy", "https://example.com/privacy")
                .path("Terms").path("TermsId").asString();
        String taken = "Terms with name terms-of-use already exists for Client " + clientId + ".";

        cognitoAction("CreateTerms", createBody(poolId, clientId, "terms-of-use", "https://example.com/again"))
                .then().statusCode(400).body("__type", equalTo("TermsExistsException")).body("message", equalTo(taken));
        cognitoAction("UpdateTerms", """
                {"UserPoolId":"%s","TermsId":"%s","TermsName":"terms-of-use","TermsSource":"LINK",
                 "Enforcement":"NONE","Links":{"cognito:default":"https://example.com/x"}}
                """.formatted(poolId, privacyId))
                .then().statusCode(400).body("__type", equalTo("TermsExistsException")).body("message", equalTo(taken));

        assertEquals("privacy-policy", cognitoJson("DescribeTerms", byId(poolId, privacyId))
                .path("Terms").path("TermsName").asString());
        create(poolId, createClient(poolId, ""), "terms-of-use", "https://example.com/other");
    }

    @Test
    void linksNeedADefaultAndAKnownLanguage() throws Exception {
        String poolId = createPool("");
        String clientId = createClient(poolId, "");
        cognitoAction("CreateTerms", createBody(poolId, clientId, "terms-of-use", "https://example.com/a")
                .replace("cognito:default", "cognito:french"))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("'cognito:default' entry is required"));
        cognitoAction("CreateTerms", createBody(poolId, clientId, "terms-of-use", "https://example.com/a")
                .replace("cognito:default", "cognito:klingon"))
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        assertEquals(0, cognitoJson("ListTerms", "{\"UserPoolId\":\"" + poolId + "\"}").path("Terms").size());
    }

    @Test
    void listPagesThroughEveryClientsDocuments() throws Exception {
        String poolId = createPool("");
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            created.add(create(poolId, createClient(poolId, ""), "terms-of-use", "https://example.com/" + i)
                    .path("Terms").path("TermsId").asString());
        }
        JsonNode first = cognitoJson("ListTerms", "{\"UserPoolId\":\"" + poolId + "\",\"MaxResults\":2}");
        JsonNode second = cognitoJson("ListTerms", "{\"UserPoolId\":\"" + poolId
                + "\",\"MaxResults\":2,\"NextToken\":\"" + first.path("NextToken").asString() + "\"}");
        List<String> listed = new ArrayList<>();
        first.path("Terms").forEach(item -> listed.add(item.path("TermsId").asString()));
        second.path("Terms").forEach(item -> listed.add(item.path("TermsId").asString()));
        assertEquals(2, first.path("Terms").size());
        assertFalse(second.has("NextToken"));
        assertEquals(created.stream().sorted().toList(), listed.stream().sorted().toList());

        cognitoAction("ListTerms", "{\"UserPoolId\":\"" + poolId + "\",\"NextToken\":\"bogus\"}")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("message", equalTo("Invalid pagination token provided"));
    }

    @Test
    void deletingTheClientDeletesItsDocuments() throws Exception {
        String poolId = createPool("");
        String clientId = createClient(poolId, "");
        String termsId = create(poolId, clientId, "terms-of-use", "https://example.com/terms")
                .path("Terms").path("TermsId").asString();
        cognitoAction("DeleteUserPoolClient",
                "{\"UserPoolId\":\"" + poolId + "\",\"ClientId\":\"" + clientId + "\"}")
                .then().statusCode(200);
        cognitoAction("DescribeTerms", byId(poolId, termsId))
                .then().statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void theSignUpPageLinksBothDocumentsInTheRequestedLanguage() throws Exception {
        String poolId = createPool(SELF_SERVICE);
        String clientId = createClient(poolId, CODE_CLIENT);
        createDomain(poolId, 2);
        create(poolId, clientId, "terms-of-use",
                "https://example.com/terms\",\"cognito:french\":\"https://example.com/fr");
        assertFalse(page(null, "/cognito-idp/signup", clientId, null).asString().contains("you agree to our"));
        create(poolId, clientId, "privacy-policy", "https://example.com/privacy");

        String page = page(null, "/cognito-idp/signup", clientId, null).asString();
        assertTrue(page.contains("<p>By signing up, you agree to our "
                + "<a href=\"https://example.com/terms\">Terms of use</a>"
                + " and <a href=\"https://example.com/privacy\">Privacy policy</a>.</p>"), page);
        String french = page(null, "/cognito-idp/signup", clientId, "fr").asString();
        assertTrue(french.contains("href=\"https://example.com/fr\""), french);
        assertTrue(french.contains("href=\"https://example.com/privacy\""), french);
        assertFalse(page(null, "/cognito-idp/login", clientId, null).asString().contains("you agree to our"));
    }

    @Test
    void theClassicSignUpPageShowsNoTerms() throws Exception {
        String poolId = createPool(SELF_SERVICE);
        String clientId = createClient(poolId, CODE_CLIENT);
        createDomain(poolId, 1);
        create(poolId, clientId, "terms-of-use", "https://example.com/terms");
        create(poolId, clientId, "privacy-policy", "https://example.com/privacy");
        Response page = page(null, "/cognito-idp/signup", clientId, null);
        page.then().statusCode(200);
        assertFalse(page.asString().contains("you agree to our"));
    }

    private static JsonNode create(String poolId, String clientId, String name, String link) throws Exception {
        return cognitoJson("CreateTerms", createBody(poolId, clientId, name, link));
    }

    private static String createBody(String poolId, String clientId, String name, String link) {
        return """
                {"UserPoolId":"%s","ClientId":"%s","TermsName":"%s","TermsSource":"LINK","Enforcement":"NONE",
                 "Links":{"cognito:default":"%s"}}
                """.formatted(poolId, clientId, name, link);
    }

    private static String byId(String poolId, String termsId) {
        return "{\"UserPoolId\":\"" + poolId + "\",\"TermsId\":\"" + termsId + "\"}";
    }
}
