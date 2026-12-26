package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/**
 * The {@code DefaultSubscriptionStatus} of a contact over the wire, probed against real SES in us-west-2 on
 * 2026-12-25.
 */
@QuarkusTest
class SesContactDefaultStatusV2IntegrationTest {

    private static final String LISTS = "/v2/email/contact-lists";
    private static final String LIST = LISTS + "/default-status-list";
    private static final String CONTACTS = LIST + "/contacts";
    private static final String ALICE = CONTACTS + "/alice@example.com";
    private static final String OPT_OUT = "\"DefaultSubscriptionStatus\":\"OPT_OUT\"";

    @BeforeEach
    void createList() {
        v2().body("""
                {"ContactListName":"default-status-list","Topics":[
                  {"TopicName":"news","DisplayName":"News","DefaultSubscriptionStatus":"OPT_IN"},
                  {"TopicName":"promos","DisplayName":"Promos","DefaultSubscriptionStatus":"OPT_OUT"}]}
                """).when().post(LISTS).then().statusCode(200);
    }

    @AfterEach
    void deleteList() {
        v2().when().delete(LIST);
    }

    @Test
    void omittedOrNullOnCreate_isReturnedAsInherit() {
        create("\"UnsubscribeAll\":false").statusCode(200);
        assertStatus("INHERIT").body("TopicDefaultPreferences", hasSize(2));
        list().body("Contacts[0].DefaultSubscriptionStatus", equalTo("INHERIT"));

        v2().when().delete(ALICE).then().statusCode(200);
        create("\"DefaultSubscriptionStatus\":null").statusCode(200);
        assertStatus("INHERIT");
    }

    @Test
    void optOut_isReturnedAndEmptiesTheTopicDefaults() {
        create(OPT_OUT + ",\"TopicPreferences\":[{\"TopicName\":\"news\",\"SubscriptionStatus\":\"OPT_IN\"}]")
                .statusCode(200);

        assertStatus("OPT_OUT")
                .body("TopicPreferences", hasSize(1))
                .body("TopicDefaultPreferences", empty());
        list().body("Contacts[0].DefaultSubscriptionStatus", equalTo("OPT_OUT"))
                .body("Contacts[0].TopicDefaultPreferences", empty());
    }

    @Test
    void update_keepsAnOmittedOrNullValueAndReturnsToInherit() {
        create(OPT_OUT).statusCode(200);

        update("{\"AttributesData\":\"{}\"}").statusCode(200);
        assertStatus("OPT_OUT");
        update("{\"DefaultSubscriptionStatus\":null}").statusCode(200);
        assertStatus("OPT_OUT");
        update("{\"DefaultSubscriptionStatus\":\"INHERIT\"}").statusCode(200);
        assertStatus("INHERIT").body("TopicDefaultPreferences", hasSize(2));
    }

    @Test
    void unknownValue_isReportedAfterTheTopicPreferenceViolation() {
        String statusViolation = "Value at 'defaultSubscriptionStatus' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [OPT_OUT, INHERIT]";
        String members = "\"DefaultSubscriptionStatus\":\"OPT_IN\"";
        assertRefused(create(members), "1 validation error detected: " + statusViolation);
        assertRefused(update("{" + members + "}"), "1 validation error detected: " + statusViolation);
        assertRefused(create(members + ",\"TopicPreferences\":[{\"TopicName\":\"news\",\"SubscriptionStatus\":\"X\"}]"),
                "2 validation errors detected: Value at 'topicPreferences.1.member.subscriptionStatus' failed to "
                        + "satisfy constraint: Member must satisfy enum value set: [OPT_OUT, OPT_IN]; "
                        + statusViolation);
        v2().when().get(ALICE).then().statusCode(404);
    }

    private static ValidatableResponse create(String members) {
        return v2().body("{\"EmailAddress\":\"alice@example.com\"," + members + "}").when().post(CONTACTS).then();
    }

    private static ValidatableResponse update(String body) {
        return v2().body(body).when().put(ALICE).then();
    }

    private static ValidatableResponse list() {
        return v2().body("{}").when().post(CONTACTS + "/list").then().statusCode(200).body("Contacts", hasSize(1));
    }

    private static ValidatableResponse assertStatus(String status) {
        return v2().when().get(ALICE).then().statusCode(200).body("DefaultSubscriptionStatus", equalTo(status));
    }

    private static void assertRefused(ValidatableResponse response, String message) {
        response.statusCode(400).header("x-amzn-ErrorType", equalTo("BadRequestException"))
                .body("message", equalTo(message));
    }
}
