package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Stream;

import static io.floci.aws.services.ses.SesV2Requests.getConfigurationSet;
import static io.floci.aws.services.ses.SesV2Requests.post;
import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/**
 * {@code ContactListOptions} of a configuration set and {@code SubscriptionManagement} of a contact
 * list topic. The messages and the order of the checks were probed against real SES in us-west-2 on
 * 2026-12-24.
 */
@QuarkusTest
class SesContactListOptionsV2IntegrationTest {

    private static final String LISTS = "/v2/email/contact-lists";
    private static final String LIST = LISTS + "/options-list";
    private static final String SETS = "/v2/email/configuration-sets";
    private static final String SET = "options-cs";
    private static final String UPDATE = "/v2/email/update-configuration-sets";
    private static final String NEWS = topic("news", null);
    private static final String RECEIPTS = topic("receipts", "\"DISABLED\"");
    private static final String USES_NEWS = list("\"options-list\",\"TopicName\":\"news\"");
    private static final String ONE_MEMBER = "ContactListOptions must set exactly one of "
            + "ListManagementOptions or NoContactListOptions.";
    private static final String ENUM = "1 validation error detected: Value at "
            + "'topics.1.member.subscriptionManagement' failed to satisfy constraint: "
            + "Member must satisfy enum value set: [ENABLED, DISABLED]";
    private static final String NULL_LIST = "1 validation error detected: Value at "
            + "'contactListOptions.listManagementOptions.contactListName' failed to satisfy constraint: "
            + "Member must not be null";

    @BeforeEach
    void createList() {
        post(LISTS, "{\"ContactListName\":\"options-list\",\"Topics\":[" + NEWS + "," + RECEIPTS + "]}")
                .statusCode(200);
    }

    @AfterEach
    void cleanUp() {
        v2().when().delete(SETS + "/" + SET);
        v2().when().delete(LIST);
    }

    @Test
    void getContactList_returnsSubscriptionManagementAndNoSchema() {
        getList().body("Topics.SubscriptionManagement", contains("ENABLED", "DISABLED"))
                .body("AttributesSchemaDetails", anEmptyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "disabled", "FOO"})
    void subscriptionManagement_unknownValue_isRefused(String value) {
        updateTopics(topic("news", "\"" + value + "\"")).statusCode(400)
                .body("__type", equalTo("BadRequestException")).body("message", equalTo(ENUM));
    }

    @Test
    void subscriptionManagement_wrongType_isASerializationError() {
        updateTopics(topic("news", "1")).statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"omitted", "null", "\"DISABLED\""})
    void updateContactList_keepsTheSubscriptionManagementOfATopic(String value) {
        updateTopics(NEWS + "," + topic("receipts", "omitted".equals(value) ? null : value)).statusCode(200);

        getList().body("Topics.SubscriptionManagement", contains("ENABLED", "DISABLED"));
    }

    @Test
    void updateContactList_changedSubscriptionManagement_isRefusedAfterTheTopicChecks() {
        String changed = topic("receipts", "\"ENABLED\"");

        updateTopics(changed).statusCode(400).body("message", equalTo("Topic: receipts has "
                + "SubscriptionManagement: DISABLED, which cannot change after the topic is created"));
        updateTopics(changed + "," + changed).statusCode(400)
                .body("message", equalTo("Duplicate topic names are not allowed within a List."));
    }

    @Test
    void updateContactList_topicRemovedAndAddedAgain_takesANewValue() {
        updateTopics(NEWS).statusCode(200);
        updateTopics(NEWS + "," + topic("receipts", null)).statusCode(200);

        getList().body("Topics.SubscriptionManagement", contains("ENABLED", "ENABLED"));
    }

    @Test
    void disabledTopic_isLeftOutOfPreferencesButFoundByTheFilter() {
        post(LIST + "/contacts", "{\"EmailAddress\":\"alice@example.com\",\"TopicPreferences\":["
                + "{\"TopicName\":\"receipts\",\"SubscriptionStatus\":\"OPT_OUT\"}]}").statusCode(200);

        v2().when().get(LIST + "/contacts/alice@example.com").then().statusCode(200)
                .body("TopicPreferences", empty())
                .body("TopicDefaultPreferences.TopicName", contains("news"));
        post(LIST + "/contacts/list", "{\"Filter\":{\"FilteredStatus\":\"OPT_OUT\","
                + "\"TopicFilter\":{\"TopicName\":\"receipts\"}}}").statusCode(200)
                .body("Contacts.EmailAddress", contains("alice@example.com"))
                .body("Contacts[0].TopicPreferences", empty());
    }

    static Stream<Arguments> refusedOptions() {
        return Stream.of(
                Arguments.of("{}", 400, ONE_MEMBER),
                Arguments.of("{\"NoContactListOptions\":null}", 400, ONE_MEMBER),
                Arguments.of("{\"ListManagementOptions\":null}", 400, ONE_MEMBER),
                Arguments.of("{\"NoContactListOptions\":{},\"ListManagementOptions\":"
                        + "{\"ContactListName\":\"options-list\"}}", 400, ONE_MEMBER),
                Arguments.of("{\"ListManagementOptions\":{}}", 400, NULL_LIST),
                Arguments.of(list("null"), 400, NULL_LIST),
                Arguments.of(list("\" \""), 400,
                        "The ContactListName must be specified in ListManagementOptions."),
                Arguments.of(list("\"bad name!\""), 400, "Invalid ContactListName: only alphanumeric ASCII "
                        + "characters, '_', and '-' are allowed, with a maximum length of 64."),
                Arguments.of(list("\"options-list\",\"TopicName\":\"\""), 400, "The TopicName in "
                        + "ListManagementOptions must not be empty. Omit TopicName to use no topic."),
                Arguments.of(list("\"options-list\",\"TopicName\":\"bad name!\""), 400, "Invalid TopicName: only "
                        + "alphanumeric ASCII characters, '_', and '-' are allowed, with a maximum length of 64."),
                Arguments.of(list("\"ghost\",\"TopicName\":\"news\""), 404, "ContactList <ghost> doesn't exist"),
                Arguments.of(list("\"options-list\",\"TopicName\":\"ghost\""), 404,
                        "Topic <ghost> doesn't exist in ContactList <options-list>"));
    }

    @ParameterizedTest
    @MethodSource("refusedOptions")
    void refusedOptions_storeNothing(String options, int status, String message) {
        createSet(options).statusCode(status).body("message", equalTo(message));
        v2().when().get(SETS + "/" + SET).then().statusCode(404);

        createSet(USES_NEWS).statusCode(200);
        updateSet("\"MessageSecurityOptions\":{\"SigningScheme\":{\"DefaultScheme\":{}}},"
                + "\"ContactListOptions\":" + options)
                .statusCode(status).body("message", equalTo(message));
        getConfigurationSet(SET).body("ContactListOptions.ListManagementOptions.TopicName", equalTo("news"))
                .body("$", not(hasKey("MessageSecurityOptions")));
    }

    @Test
    void createConfigurationSet_checksItsOwnNameBeforeTheContactListExists() {
        createSet(USES_NEWS).statusCode(200);

        createSet(list("\"ghost\"")).statusCode(400).body("__type", equalTo("AlreadyExistsException"));
        post(UPDATE, "{\"ConfigurationSetName\":\"no-such-cs\",\"ContactListOptions\":" + list("\"ghost\"") + "}")
                .statusCode(404).body("message", equalTo("Configuration set <no-such-cs> does not exist."));
    }

    @Test
    void contactListOptions_areReplacedOnlyWhenGiven() {
        post(SETS, "{\"ConfigurationSetName\":\"" + SET + "\"}").statusCode(200);
        getConfigurationSet(SET).body("$", not(hasKey("ContactListOptions")));

        updateSet("\"ContactListOptions\":" + USES_NEWS).statusCode(200);
        updateSet("\"ContactListOptions\":null").statusCode(200);
        getConfigurationSet(SET)
                .body("ContactListOptions.ListManagementOptions.ContactListName", equalTo("options-list"))
                .body("ContactListOptions.ListManagementOptions.TopicName", equalTo("news"))
                .body("ContactListOptions", not(hasKey("NoContactListOptions")));

        updateSet("\"ContactListOptions\":" + list("\"options-list\"")).statusCode(200);
        getConfigurationSet(SET).body("ContactListOptions.ListManagementOptions", not(hasKey("TopicName")));

        updateSet("\"ContactListOptions\":{\"NoContactListOptions\":{}}").statusCode(200);
        getConfigurationSet(SET).body("ContactListOptions.NoContactListOptions", anEmptyMap())
                .body("ContactListOptions", not(hasKey("ListManagementOptions")));
    }

    @Test
    void usedTopicAndList_cannotBeRemovedUntilReleased() {
        createSet(USES_NEWS).statusCode(200);
        String topicUsed = "Topic <news> of ContactList <options-list> is used by ConfigurationSet <options-cs>. "
                + "Keep the topic in Topics, or set NoContactListOptions on each configuration set that uses it "
                + "or point it at another topic, then try again.";
        String listUsed = "ContactList <options-list> is used by ConfigurationSet <options-cs>. Set "
                + "NoContactListOptions on each configuration set that uses this list, point it at another list, "
                + "or delete those configuration sets, then try again.";

        // Ahead of the duplicate topic, as on SES.
        updateTopics(RECEIPTS + "," + RECEIPTS).statusCode(400).body("message", equalTo(topicUsed));
        v2().body("{}").when().put(LIST).then().statusCode(400).body("message", equalTo(topicUsed));
        updateTopics(NEWS).statusCode(200);
        v2().when().delete(LIST).then().statusCode(400)
                .body("__type", equalTo("BadRequestException")).body("message", equalTo(listUsed));

        updateSet("\"ContactListOptions\":" + list("\"options-list\"")).statusCode(200);
        updateTopics("").statusCode(200);
        v2().when().delete(LIST).then().statusCode(400).body("message", equalTo(listUsed));

        v2().when().delete(SETS + "/" + SET).then().statusCode(200);
        v2().when().delete(LIST).then().statusCode(200);
    }

    private static String topic(String name, String subscriptionManagement) {
        return "{\"TopicName\":\"" + name + "\",\"DisplayName\":\"" + name
                + "\",\"DefaultSubscriptionStatus\":\"OPT_IN\""
                + (subscriptionManagement == null ? "" : ",\"SubscriptionManagement\":" + subscriptionManagement) + "}";
    }

    private static String list(String nameAndMore) {
        return "{\"ListManagementOptions\":{\"ContactListName\":" + nameAndMore + "}}";
    }

    private static ValidatableResponse updateTopics(String topics) {
        return v2().body("{\"Topics\":[" + topics + "]}").when().put(LIST).then();
    }

    private static ValidatableResponse getList() {
        return v2().when().get(LIST).then().statusCode(200);
    }

    private static ValidatableResponse createSet(String options) {
        return post(SETS, "{\"ConfigurationSetName\":\"" + SET + "\",\"ContactListOptions\":" + options + "}");
    }

    private static ValidatableResponse updateSet(String members) {
        return post(UPDATE, "{\"ConfigurationSetName\":\"" + SET + "\"," + members + "}");
    }
}
