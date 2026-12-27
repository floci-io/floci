package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * The {@code AttributesSchema} of a contact list and the attribute data of its contacts, over the wire. The
 * order of the checks was probed against real SES in us-west-2 on 2026-12-25.
 */
@QuarkusTest
class SesContactAttributesV2IntegrationTest {

    private static final String LISTS = "/v2/email/contact-lists";
    private static final String LIST = LISTS + "/attributes-list";
    private static final String CONTACTS = LIST + "/contacts";
    private static final String ALICE = CONTACTS + "/alice@example.com";
    private static final String TOPIC = "{\"TopicName\":\"news\",\"DisplayName\":\"News\","
            + "\"DefaultSubscriptionStatus\":\"OPT_IN\"}";
    private static final String BAD_SCHEMA = "\"AttributesSchema\":{\"ses:x\":\"STRING\"}";
    private static final String BAD_SCHEMA_MESSAGE = "Attribute names in the attribute schema can't start with ses:";

    @AfterEach
    void deleteList() {
        v2().when().delete(LIST);
    }

    @Test
    void createContactList_returnsTheSchemaAsActive() {
        create("\"AttributesSchema\":{\"plan\":\"STRING\",\"address.zip\":\"NUMBER\"}").statusCode(200);

        v2().when().get(LIST).then().statusCode(200)
                .body("AttributesSchemaDetails", equalTo(Map.of(
                        "plan", Map.of("Type", "STRING", "Status", "ACTIVE"),
                        "address.zip", Map.of("Type", "NUMBER", "Status", "ACTIVE"))));
    }

    @Test
    void updateContactList_keepsReplacesAndRemovesTheSchema() {
        create("\"AttributesSchema\":{\"plan\":\"STRING\"}").statusCode(200);

        update("{\"Description\":\"after\"}");
        assertType("plan", "STRING");
        update("{\"AttributesSchema\":null}");
        assertType("plan", "STRING");
        update("{\"AttributesSchema\":{\"age\":\"NUMBER\"}}");
        assertType("age", "NUMBER");
        assertType("plan", null);
        update("{\"AttributesSchema\":{}}");
        v2().when().get(LIST).then().body("AttributesSchemaDetails", anEmptyMap());
    }

    @Test
    void createContactList_checksTheSchemaAfterTheOtherMembersAndBeforeTheListLimit() {
        assertRefused(create("\"Description\":\"" + "d".repeat(501) + "\"," + BAD_SCHEMA),
                "List description can contain up to 500 characters.");
        assertRefused(create("\"Tags\":[{\"Key\":\"aws:x\",\"Value\":\"v\"}]," + BAD_SCHEMA),
                "Caller is an end user and not allowed to mutate system tags");

        create("\"Topics\":[]").statusCode(200);
        assertRefused(create(BAD_SCHEMA), BAD_SCHEMA_MESSAGE);
    }

    @Test
    void createContactList_reportsTopicAndSchemaViolationsTogether() {
        assertRefused(create("\"AttributesSchema\":{\"a\":\"TEXT\"},\"Topics\":[" + TOPIC.replace("OPT_IN", "X") + "]"),
                "2 validation errors detected: Value at 'topics.1.member.defaultSubscriptionStatus' failed to satisfy "
                        + "constraint: Member must satisfy enum value set: [OPT_OUT, OPT_IN]; Value at "
                        + "'attributesSchema' failed to satisfy constraint: Map value must satisfy constraint: "
                        + "[Member must satisfy enum value set: [BOOLEAN, NUMBER, DATE, STRING]]");
    }

    @Test
    void updateContactList_looksTheListUpBeforeItChecksTheSchema() {
        v2().body("{" + BAD_SCHEMA + "}").when().put(LIST).then().statusCode(404);

        create("\"Topics\":[" + TOPIC + "]").statusCode(200);
        assertRefused(v2().body("{" + BAD_SCHEMA + "}").when().put(LIST).then(), BAD_SCHEMA_MESSAGE);
        v2().when().get(LIST).then().body("Topics[0].TopicName", equalTo("news"));
    }

    @Test
    void contactWrites_checkTheAttributesAgainstTheSchema() {
        create("\"AttributesSchema\":{\"plan\":\"STRING\"}").statusCode(200);
        String mismatch = "AttributesData doesn't match the attribute schema of list attributes-list: "
                + "not in the schema [zzz]";

        assertRefused(post("alice@example.com", "{\\\"zzz\\\":1}"), mismatch);
        v2().when().get(ALICE).then().statusCode(404);
        v2().body("{\"AttributesData\":\"{\\\"zzz\\\":1}\"}").when().put(ALICE).then().statusCode(404);

        post("alice@example.com", "{ \\\"plan\\\":\\\"pro\\\"}").statusCode(200);
        // Checked before the duplicate address.
        assertRefused(post("alice@example.com", "{\\\"zzz\\\":1}"), mismatch);
        assertRefused(v2().body("{\"AttributesData\":\"{\\\"zzz\\\":1}\"}").when().put(ALICE).then(), mismatch);
        v2().when().get(ALICE).then().body("AttributesData", equalTo("{ \"plan\":\"pro\"}"));
    }

    @Test
    void updateContactList_leavesStoredAttributesThatDoNotFitANewSchema() {
        create("\"Topics\":[]").statusCode(200);
        post("alice@example.com", "abc").statusCode(200);

        update("{\"AttributesSchema\":{\"plan\":\"STRING\"}}");

        v2().when().get(ALICE).then().body("AttributesData", equalTo("abc"));
        v2().body("{\"UnsubscribeAll\":true}").when().put(ALICE).then().statusCode(200);
        v2().when().get(ALICE).then().body("AttributesData", nullValue());
    }

    private static ValidatableResponse create(String members) {
        return v2().body("{\"ContactListName\":\"attributes-list\"," + members + "}").when().post(LISTS).then();
    }

    private static void update(String body) {
        v2().body(body).when().put(LIST).then().statusCode(200);
    }

    private static ValidatableResponse post(String address, String escapedAttributes) {
        return v2().body("{\"EmailAddress\":\"" + address + "\",\"AttributesData\":\"" + escapedAttributes + "\"}")
                .when().post(CONTACTS).then();
    }

    private static void assertType(String attribute, String type) {
        v2().when().get(LIST).then().statusCode(200)
                .body("AttributesSchemaDetails." + attribute + ".Type", equalTo(type));
    }

    private static void assertRefused(ValidatableResponse response, String message) {
        response.statusCode(400).header("x-amzn-ErrorType", equalTo("BadRequestException"))
                .body("message", equalTo(message));
    }
}
