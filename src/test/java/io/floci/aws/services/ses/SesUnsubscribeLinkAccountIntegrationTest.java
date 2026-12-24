package io.floci.aws.services.ses;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testutil.SesMailbox;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.URI;

import static io.floci.aws.services.ses.SesV2Requests.v2;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The unsubscribe link of a list-managed send is followed without credentials, so it has to carry the
 * sending account itself. Uses a region of its own because an account holds one contact list per region.
 */
@QuarkusTest
class SesUnsubscribeLinkAccountIntegrationTest {

    private static final String REGION = "mx-central-1";
    private static final String SENDER_ACCOUNT = "111122223333";
    private static final String SENDER_AUTH = EnforcementFixtures.auth(SENDER_ACCOUNT, REGION, "ses");
    private static final String DEFAULT_AUTH = SesV2Requests.authFor(REGION);
    private static final String LIST = "unsub-account-news";
    private static final String CONFIGURATION_SET = "unsub-account-cs";
    private static final String FROM = "unsub-account-sender@floci.test";

    @BeforeEach
    void createSenderAndList() {
        v2(SENDER_AUTH).body("{\"EmailIdentity\": \"" + FROM + "\"}")
        .when().post("/v2/email/identities").then().statusCode(200);
        createList(SENDER_AUTH);
    }

    @AfterEach
    void deleteSenderAndLists() {
        v2(SENDER_AUTH).when().delete("/v2/email/identities/" + FROM);
        v2(SENDER_AUTH).when().delete("/v2/email/configuration-sets/" + CONFIGURATION_SET);
        v2(SENDER_AUTH).when().delete("/v2/email/contact-lists/" + LIST);
        v2(DEFAULT_AUTH).when().delete("/v2/email/contact-lists/" + LIST);
    }

    @Test
    void post_sameListNameInBothAccounts_optsOutOnlyInSendingAccount() {
        String recipient = "unsub-both@floci.test";
        createList(DEFAULT_AUTH);
        createContact(DEFAULT_AUTH, recipient);
        URI link = sendAndReadLink(recipient);

        given().urlEncodingEnabled(false)
        .when().post(pathAndQuery(link)).then().statusCode(200);

        assertUnsubscribeAll(SENDER_AUTH, recipient, true);
        assertUnsubscribeAll(DEFAULT_AUTH, recipient, false);
    }

    @Test
    void post_listOnlyInSendingAccount_optsOutThere() {
        String recipient = "unsub-sender-only@floci.test";
        URI link = sendAndReadLink(recipient);

        given().urlEncodingEnabled(false)
        .when().post(pathAndQuery(link)).then().statusCode(200);

        assertUnsubscribeAll(SENDER_AUTH, recipient, true);
        v2(DEFAULT_AUTH)
        .when().get("/v2/email/contact-lists/" + LIST).then().statusCode(404);
    }

    @Test
    void post_listFromConfigurationSet_optsOutOnlyInSendingAccount() {
        String recipient = "unsub-config-set@floci.test";
        createList(DEFAULT_AUTH);
        createContact(DEFAULT_AUTH, recipient);
        v2(SENDER_AUTH)
                .body("""
                    {
                      "ConfigurationSetName": "%s",
                      "ContactListOptions": {"ListManagementOptions": {"ContactListName": "%s"}}
                    }
                    """.formatted(CONFIGURATION_SET, LIST))
        .when().post("/v2/email/configuration-sets").then().statusCode(200);
        URI link = sendAndReadLink(recipient, "\"ConfigurationSetName\": \"" + CONFIGURATION_SET + "\"");

        given().urlEncodingEnabled(false)
        .when().post(pathAndQuery(link)).then().statusCode(200);

        assertUnsubscribeAll(SENDER_AUTH, recipient, true);
        assertUnsubscribeAll(DEFAULT_AUTH, recipient, false);
    }

    @Test
    void get_formActionCarriesAccount() {
        String recipient = "unsub-form@floci.test";
        URI link = sendAndReadLink(recipient);

        String page = given().urlEncodingEnabled(false)
        .when().get(pathAndQuery(link)).then().statusCode(200).extract().asString();
        assertUnsubscribeAll(SENDER_AUTH, recipient, false);

        String action = new XmlPath(XmlPath.CompatibilityMode.HTML, page).getString("html.body.form.@action");
        given().urlEncodingEnabled(false)
        .when().post(link.getRawPath() + action).then().statusCode(200);

        assertUnsubscribeAll(SENDER_AUTH, recipient, true);
    }

    @Test
    void post_withoutAccount_appliesToDefaultAccount() {
        String recipient = "unsub-legacy@floci.test";
        createList(DEFAULT_AUTH);
        createContact(DEFAULT_AUTH, recipient);
        createContact(SENDER_AUTH, recipient);

        given().queryParam("region", REGION).queryParam("contactList", LIST).queryParam("address", recipient)
        .when().post("/_aws/ses/unsubscribe").then().statusCode(200);

        assertUnsubscribeAll(DEFAULT_AUTH, recipient, true);
        assertUnsubscribeAll(SENDER_AUTH, recipient, false);
    }

    @Test
    void malformedAccount_isRejectedWithoutOptingOut() {
        String recipient = "unsub-malformed@floci.test";
        createList(DEFAULT_AUTH);
        createContact(DEFAULT_AUTH, recipient);

        for (String accountId : new String[] {"12345", "11112222333a"}) {
            given().queryParam("region", REGION).queryParam("contactList", LIST)
                    .queryParam("address", recipient).queryParam("accountId", accountId)
            .when().post("/_aws/ses/unsubscribe").then().statusCode(400).body(containsString("accountId"));
            given().queryParam("region", REGION).queryParam("contactList", LIST)
                    .queryParam("address", recipient).queryParam("accountId", accountId)
            .when().get("/_aws/ses/unsubscribe").then().statusCode(400);
        }

        assertUnsubscribeAll(DEFAULT_AUTH, recipient, false);
    }

    private static void createList(String authorization) {
        v2(authorization).body("{\"ContactListName\": \"" + LIST + "\"}")
        .when().post("/v2/email/contact-lists").then().statusCode(200);
    }

    private static void createContact(String authorization, String address) {
        v2(authorization).body("{\"EmailAddress\": \"" + address + "\"}")
        .when().post("/v2/email/contact-lists/" + LIST + "/contacts").then().statusCode(200);
    }

    private static URI sendAndReadLink(String recipient) {
        return sendAndReadLink(recipient, "\"ListManagementOptions\": {\"ContactListName\": \"" + LIST + "\"}");
    }

    /**
     * Sends to {@code recipient} from the sending account, with {@code listSource} as the request member that
     * selects the contact list, and returns the message's List-Unsubscribe URL.
     */
    private static URI sendAndReadLink(String recipient, String listSource) {
        v2(SENDER_AUTH)
                .body("""
                    {
                      "FromEmailAddress": "%s",
                      "Destination": {"ToAddresses": ["%s"]},
                      "Content": {"Simple": {"Subject": {"Data": "hi"}, "Body": {"Text": {"Data": "b"}}}},
                      %s
                    }
                    """.formatted(FROM, recipient, listSource))
        .when().post("/v2/email/outbound-emails").then().statusCode(200);

        JsonNode messages = SesMailbox.messagesTo(SENDER_ACCOUNT, recipient);
        assertEquals(1, messages.size());
        for (JsonNode header : messages.get(0).path("Headers")) {
            if ("List-Unsubscribe".equals(header.path("Name").asString())) {
                String value = header.path("Value").asString();
                return URI.create(value.substring(1, value.length() - 1));
            }
        }
        throw new AssertionError("No List-Unsubscribe header in " + messages);
    }

    /** The link's path and query as sent, since its host is the configured base URL, not the test port. */
    private static String pathAndQuery(URI link) {
        return link.getRawPath() + "?" + link.getRawQuery();
    }

    private static void assertUnsubscribeAll(String authorization, String address, boolean expected) {
        v2(authorization)
        .when().get("/v2/email/contact-lists/" + LIST + "/contacts/" + address)
        .then().statusCode(200).body("UnsubscribeAll", equalTo(expected));
    }
}
