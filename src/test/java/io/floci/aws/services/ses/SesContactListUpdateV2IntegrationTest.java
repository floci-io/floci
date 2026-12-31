package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.containsString;

/**
 * UpdateContactList replaces the description and the topics, and GetContactList writes both even when
 * they are unset. The expected bodies were probed against real SES in us-west-2 on 2026-12-23.
 */
@QuarkusTest
class SesContactListUpdateV2IntegrationTest {

    private static final String LISTS = "/v2/email/contact-lists";
    private static final String LIST = LISTS + "/update-list";
    private static final String TOPICS = "[{\"TopicName\":\"news\",\"DisplayName\":\"News\","
            + "\"DefaultSubscriptionStatus\":\"OPT_IN\"}]";
    private static final String STORED_TOPICS = "\"Topics\":[{\"TopicName\":\"news\",\"DisplayName\":\"News\","
            + "\"DefaultSubscriptionStatus\":\"OPT_IN\",\"Description\":null,"
            + "\"SubscriptionManagement\":\"ENABLED\"}]";

    @AfterEach
    void deleteList() {
        v2().when().delete(LIST);
    }

    static Stream<Arguments> updates() {
        return Stream.of(
                Arguments.of("{}", "\"Description\":null", "\"Topics\":null"),
                Arguments.of("{\"Description\":null,\"Topics\":null}", "\"Description\":null", "\"Topics\":null"),
                Arguments.of("{\"Description\":\"after\"}", "\"Description\":\"after\"", "\"Topics\":null"),
                Arguments.of("{\"Description\":\"after\",\"Topics\":[]}", "\"Description\":\"after\"", "\"Topics\":[]"),
                Arguments.of("{\"Topics\":" + TOPICS + "}", "\"Description\":null", STORED_TOPICS),
                Arguments.of("{\"Description\":\"\",\"Topics\":" + TOPICS + "}", "\"Description\":null", STORED_TOPICS));
    }

    @ParameterizedTest
    @MethodSource("updates")
    void updateContactList_removesWhatTheRequestLeavesOut(String update, String description, String topics) {
        create("{\"ContactListName\":\"update-list\",\"Description\":\"before\",\"Topics\":" + TOPICS + "}");

        v2().body(update).when().put(LIST).then().statusCode(200);

        assertStored(description, topics);
    }

    @Test
    void createContactList_nameOnly_readsBackNullMembers() {
        create("{\"ContactListName\":\"update-list\"}");

        assertStored("\"Description\":null", "\"Topics\":null");
    }

    private static void create(String body) {
        v2().body(body).when().post(LISTS).then().statusCode(200);
    }

    // The raw body, because a JSON path reads a null member and an absent one alike.
    private static void assertStored(String description, String topics) {
        v2().when().get(LIST).then()
                .statusCode(200)
                .body(containsString("\"update-list\"," + description + "," + topics + ","));
    }
}
