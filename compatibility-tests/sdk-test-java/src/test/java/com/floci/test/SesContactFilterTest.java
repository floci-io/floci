package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Contact;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeExpression;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeFilter;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeFilterGroup;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeLogicalOperator;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeNumberExpression;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeNumberOperator;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeStringExpression;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeStringOperator;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeType;
import software.amazon.awssdk.services.sesv2.model.CreateContactListRequest;
import software.amazon.awssdk.services.sesv2.model.CreateContactRequest;
import software.amazon.awssdk.services.sesv2.model.DeleteContactListRequest;
import software.amazon.awssdk.services.sesv2.model.ListContactsFilter;
import software.amazon.awssdk.services.sesv2.model.ListContactsRequest;
import software.amazon.awssdk.services.sesv2.model.SubscriptionStatus;
import software.amazon.awssdk.services.sesv2.model.Topic;
import software.amazon.awssdk.services.sesv2.model.TopicFilter;
import software.amazon.awssdk.services.sesv2.model.TopicPreference;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

// Runs as its own account, so the one contact list it needs leaves every other test's list alone.
@DisplayName("SES v2 ListContacts filter")
@ResourceLock("ses-account")
class SesContactFilterTest {

    private static final String ACCOUNT_ID = "777788880000";
    private static final String LIST = "compat-filter-list";

    private static SesV2Client sesV2;

    @BeforeAll
    static void setup() {
        assumeFalse(TestFixtures.isRealAws(), "Uses an emulator account picked by the access key");
        sesV2 = TestFixtures.sesV2Client(ACCOUNT_ID);
        deleteList();
        sesV2.createContactList(CreateContactListRequest.builder().contactListName(LIST)
                .attributesSchema(Map.of("plan", ContactAttributeType.STRING, "age", ContactAttributeType.NUMBER))
                .topics(Topic.builder().topicName("news").displayName("News")
                        .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN).build())
                .build());
        sesV2.createContact(CreateContactRequest.builder().contactListName(LIST)
                .emailAddress("opted-out@example.com")
                .topicPreferences(TopicPreference.builder().topicName("news")
                        .subscriptionStatus(SubscriptionStatus.OPT_OUT).build())
                .build());
        sesV2.createContact(CreateContactRequest.builder().contactListName(LIST)
                .emailAddress("no-preference@example.com")
                .attributesData("{\"plan\":\"Gold\",\"age\":30}").build());
    }

    @AfterAll
    static void cleanup() {
        if (sesV2 != null) {
            deleteList();
            sesV2.close();
        }
    }

    private static void deleteList() {
        try {
            sesV2.deleteContactList(DeleteContactListRequest.builder().contactListName(LIST).build());
        } catch (Exception ignored) {
            // Absent on a clean run; a list left by an interrupted run is the only other case.
        }
    }

    @Test
    @DisplayName("Topic filter falls back to the topic default only when asked to")
    void topicFilterUsesTheDefaultOnlyWhenAsked() {
        assertThat(optedIn(false)).isEmpty();
        assertThat(optedIn(true)).containsExactly("no-preference@example.com");
    }

    @Test
    @DisplayName("Attribute filter selects by value and AttributesToGet returns the named attributes")
    void attributeFilterSelectsByValue() {
        ContactAttributeExpression gold = ContactAttributeExpression.builder()
                .stringExpression(ContactAttributeStringExpression.builder().attributeName("plan")
                        .operator(ContactAttributeStringOperator.EQUALS).values("gold").build()).build();
        ContactAttributeExpression adult = ContactAttributeExpression.builder()
                .numberExpression(ContactAttributeNumberExpression.builder().attributeName("age")
                        .operator(ContactAttributeNumberOperator.GREATER_THAN).value(20.0).build()).build();

        List<Contact> contacts = sesV2.listContacts(ListContactsRequest.builder().contactListName(LIST)
                        .attributesToGet("age")
                        .filter(ListContactsFilter.builder().attributeFilter(ContactAttributeFilter.builder()
                                .logicalOperator(ContactAttributeLogicalOperator.AND)
                                .filterGroups(ContactAttributeFilterGroup.builder()
                                        .logicalOperator(ContactAttributeLogicalOperator.AND)
                                        .expressions(gold, adult).build())
                                .build()).build())
                        .build())
                .contacts();

        assertThat(contacts).extracting(Contact::emailAddress).containsExactly("no-preference@example.com");
        assertThat(contacts.getFirst().attributesData()).isEqualTo("{\"age\":30}");
    }

    private static List<String> optedIn(boolean useDefault) {
        return sesV2.listContacts(ListContactsRequest.builder().contactListName(LIST)
                        .filter(ListContactsFilter.builder().filteredStatus(SubscriptionStatus.OPT_IN)
                                .topicFilter(TopicFilter.builder().topicName("news")
                                        .useDefaultIfPreferenceUnavailable(useDefault).build())
                                .build())
                        .build())
                .contacts().stream().map(Contact::emailAddress).toList();
    }
}
