package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import static io.floci.aws.services.ses.SesV2Requests.post;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.nullValue;

/**
 * ListContacts {@code AttributeFilter} and {@code AttributesToGet} on the wire. The matching rules and
 * the messages are covered by {@code SesContactAttributeFilterServiceTest}.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SesContactAttributeFilterV2IntegrationTest {

    private static final String AUTH = SesV2Requests.authFor("me-south-1");
    private static final String LIST = "attribute-filter-wire";
    private static final String CONTACTS = "/v2/email/contact-lists/" + LIST + "/contacts";

    private boolean created;

    // Not @BeforeAll: the Quarkus test port is only bound once the first test starts.
    @BeforeEach
    void createContacts() {
        if (created) {
            return;
        }
        post(AUTH, "/v2/email/contact-lists", """
                {"ContactListName": "%s", "AttributesSchema": {"plan": "STRING", "age": "NUMBER", "joined": "DATE"}}
                """.formatted(LIST)).statusCode(200);
        contact("a", "INHERIT", "{\\\"plan\\\":\\\"Gold\\\",\\\"age\\\":30,\\\"joined\\\":\\\"2026-01-02\\\"}");
        contact("b", "OPT_OUT", "{\\\"plan\\\":\\\"gold\\\",\\\"age\\\":40}");
        contact("c", "INHERIT", "{\\\"plan\\\":\\\"free\\\"}");
        created = true;
    }

    @Test
    void attributeFilter_pagesTheMatchesAndLeavesOutTheInheritStatus() {
        String filter = "\"Filter\": " + filter("StringExpression", "plan", "EQUALS", "\"Values\": [\"GOLD\"]");
        String token = list("{" + filter + ", \"PageSize\": 1}").statusCode(200)
                .body("Contacts.EmailAddress", contains("a@example.com"))
                .body("Contacts[0]", hasKey("DefaultSubscriptionStatus"))
                .body("Contacts[0].DefaultSubscriptionStatus", nullValue())
                .body("Contacts[0]", hasKey("AttributesData"))
                .body("Contacts[0].AttributesData", nullValue())
                .extract().path("NextToken");
        list("{" + filter + ", \"PageSize\": 1, \"AttributesToGet\": [\"age\"], \"NextToken\": \"" + token + "\"}")
                .statusCode(200)
                .body("Contacts.EmailAddress", contains("b@example.com"))
                .body("Contacts[0].DefaultSubscriptionStatus", equalTo("OPT_OUT"))
                .body("Contacts[0].AttributesData", equalTo("{\"age\":40}"))
                .body("NextToken", nullValue());
        assertRefused(list("{\"PageSize\": 1, \"NextToken\": \"" + token + "\"}"), "Invalid nextToken parameter.");
    }

    @Test
    void attributesToGet_worksWithoutAFilter() {
        list("{\"AttributesToGet\": [\"*\"]}").statusCode(200)
                .body("Contacts.AttributesData", contains("{\"age\":30,\"joined\":\"2026-01-02\",\"plan\":\"Gold\"}",
                        "{\"age\":40,\"plan\":\"gold\"}", "{\"plan\":\"free\"}"))
                .body("Contacts.DefaultSubscriptionStatus", contains("INHERIT", "OPT_OUT", "INHERIT"));
        list("{\"AttributesToGet\": null}").statusCode(200)
                .body("Contacts.AttributesData", contains(nullValue(), nullValue(), nullValue()));
    }

    @Test
    void numbersAndDates_areReadFromTheWire() {
        list("{\"Filter\": " + filter("NumberExpression", "age", "GREATER_THAN", "\"Value\": 30.5") + "}")
                .statusCode(200).body("Contacts.EmailAddress", contains("b@example.com"));
        list("{\"Filter\": " + filter("DateExpression", "joined", "BEFORE", "\"Value\": 1767312001") + "}")
                .statusCode(200).body("Contacts.EmailAddress", contains("a@example.com"));
    }

    @Test
    void violationsOfEveryMember_areReportedTogether() {
        assertRefused(list("{\"AttributesToGet\": [\"\"], \"Filter\": {\"FilteredStatus\": \"X\", "
                        + "\"AttributeFilter\": {\"LogicalOperator\": \"AND\"}}}"),
                "3 validation errors detected: Value at 'filter.filteredStatus' failed to satisfy constraint: Member "
                        + "must satisfy enum value set: [OPT_OUT, OPT_IN]; Value at 'filter.attributeFilter."
                        + "filterGroups' failed to satisfy constraint: Member must not be null; Value at "
                        + "'attributesToGet' failed to satisfy constraint: Member must satisfy constraint: [Member "
                        + "must have length less than or equal to 64, Member must have length greater than or equal "
                        + "to 1, Member must satisfy regular expression pattern: \\A[^\\p{C}\\p{Z}$]+\\z]");
    }

    @Test
    void wrongJsonTypes_areSerializationExceptions() {
        assertSerializationError(filter("NumberExpression", "age", "GREATER_THAN", "\"Value\": \"1\""),
                "STRING_VALUE is not an expected Json type");
        assertSerializationError(filter("DateExpression", "joined", "AFTER", "\"Value\": \"2026-01-01T00:00:00Z\""),
                "STRING_VALUE can not be converted to milliseconds since epoch");
        assertSerializationError(filter("DateExpression", "joined", "AFTER", "\"Value\": []"),
                "Start of list found where not expected");
        assertSerializationError("{\"AttributeFilter\": []}", "Start of list found where not expected");
    }

    private static void assertSerializationError(String filter, String message) {
        list("{\"Filter\": " + filter + "}").statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo(message));
    }

    private static void assertRefused(ValidatableResponse response, String message) {
        response.statusCode(400).header("x-amzn-ErrorType", equalTo("BadRequestException"))
                .body("message", equalTo(message));
    }

    private static ValidatableResponse list(String body) {
        return post(AUTH, CONTACTS + "/list", body);
    }

    private static void contact(String name, String defaultStatus, String escapedAttributes) {
        post(AUTH, CONTACTS, """
                {"EmailAddress": "%s@example.com", "DefaultSubscriptionStatus": "%s", "AttributesData": "%s"}
                """.formatted(name, defaultStatus, escapedAttributes)).statusCode(200);
    }

    private static String filter(String type, String name, String operator, String operands) {
        return """
                {"AttributeFilter": {"LogicalOperator": "AND", "FilterGroups": [{"LogicalOperator": "AND",
                "Expressions": [{"%s": {"AttributeName": "%s", "Operator": "%s", %s}}]}]}}
                """.formatted(type, name, operator, operands);
    }
}
