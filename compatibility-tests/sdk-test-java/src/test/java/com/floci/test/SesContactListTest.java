package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.BadRequestException;
import software.amazon.awssdk.services.sesv2.model.ContactAttributeType;
import software.amazon.awssdk.services.sesv2.model.ContactAttributesSchemaStatus;
import software.amazon.awssdk.services.sesv2.model.ContactListOptions;
import software.amazon.awssdk.services.sesv2.model.CreateContactListRequest;
import software.amazon.awssdk.services.sesv2.model.DeleteContactListRequest;
import software.amazon.awssdk.services.sesv2.model.FeatureStatus;
import software.amazon.awssdk.services.sesv2.model.GetContactListRequest;
import software.amazon.awssdk.services.sesv2.model.GetContactListResponse;
import software.amazon.awssdk.services.sesv2.model.NotFoundException;
import software.amazon.awssdk.services.sesv2.model.SubscriptionStatus;
import software.amazon.awssdk.services.sesv2.model.Topic;
import software.amazon.awssdk.services.sesv2.model.UpdateContactListRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SDK compatibility test for the SES v2 ContactList APIs. Verifies the AWS Java
 * SDK v2 marshalling of CreateContactList / GetContactList / ListContactLists /
 * UpdateContactList / DeleteContactList, the AWS-confirmed one-list-per-account
 * limit and input constraints (BadRequestException), and NotFoundException for
 * unknown lists, against a live Floci instance.
 */
@DisplayName("SES v2 Contact Lists")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ResourceLock("ses-account")
class SesContactListTest {

    private static final String LIST = "compat-contact-list";

    private static SesV2Client sesV2;

    @BeforeAll
    static void setup() {
        sesV2 = TestFixtures.sesV2Client();
        deleteAllContactLists();
    }

    @AfterAll
    static void cleanup() {
        if (sesV2 != null) {
            deleteAllContactLists();
            sesV2.close();
        }
    }

    private static void deleteAllContactLists() {
        // Only one contact list may exist per account, so clear whatever is present. Let failures
        // surface — a stuck list here would otherwise make later tests fail with a confusing
        // one-list-per-account error.
        sesV2.listContactLists(r -> {}).contactLists().forEach(cl ->
                sesV2.deleteContactList(DeleteContactListRequest.builder()
                        .contactListName(cl.contactListName()).build()));
    }

    @Test
    @Order(1)
    void createContactList_thenGetReturnsTopicsAndDescription() {
        sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName(LIST)
                .description("newsletter")
                .topics(Topic.builder()
                        .topicName("weekly")
                        .displayName("Weekly")
                        .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN)
                        .description("weekly digest")
                        .build())
                .build());

        GetContactListResponse response = sesV2.getContactList(
                GetContactListRequest.builder().contactListName(LIST).build());
        assertThat(response.contactListName()).isEqualTo(LIST);
        assertThat(response.description()).isEqualTo("newsletter");
        assertThat(response.topics()).hasSize(1);
        assertThat(response.topics().get(0).topicName()).isEqualTo("weekly");
        assertThat(response.topics().get(0).defaultSubscriptionStatus())
                .isEqualTo(SubscriptionStatus.OPT_IN);
        assertThat(response.createdTimestamp()).isNotNull();
        assertThat(response.lastUpdatedTimestamp()).isNotNull();
    }

    @Test
    @Order(2)
    void createSecondContactList_throwsBadRequestPerAccountLimit() {
        assertThatThrownBy(() -> sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName("compat-contact-list-2").build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("A maximum of 1 Lists allowed per account");
    }

    @Test
    @Order(3)
    void createDuplicateName_throwsPerAccountLimit() {
        // A duplicate name hits the one-list-per-account limit before any "already exists" check,
        // so AWS returns BadRequestException here, not AlreadyExistsException.
        assertThatThrownBy(() -> sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName(LIST).build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("A maximum of 1 Lists allowed per account");
    }

    @Test
    @Order(4)
    void getContactList_unknown_throwsNotFound() {
        assertThatThrownBy(() -> sesV2.getContactList(
                GetContactListRequest.builder().contactListName("compat-contact-ghost").build()))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("List with name: compat-contact-ghost doesn't exist.");
    }

    @Test
    @Order(5)
    void listContactLists_includesCreatedList() {
        assertThat(sesV2.listContactLists(r -> {}).contactLists())
                .anyMatch(cl -> LIST.equals(cl.contactListName()));
    }

    @Test
    @Order(6)
    void updateContactList_replacesTopicsAndDescription() {
        sesV2.updateContactList(UpdateContactListRequest.builder()
                .contactListName(LIST)
                .description("updated")
                .topics(Topic.builder()
                        .topicName("monthly")
                        .displayName("Monthly")
                        .defaultSubscriptionStatus(SubscriptionStatus.OPT_OUT)
                        .build())
                .build());

        GetContactListResponse response = sesV2.getContactList(
                GetContactListRequest.builder().contactListName(LIST).build());
        assertThat(response.description()).isEqualTo("updated");
        assertThat(response.topics()).hasSize(1);
        assertThat(response.topics().get(0).topicName()).isEqualTo("monthly");
        assertThat(response.topics().get(0).defaultSubscriptionStatus())
                .isEqualTo(SubscriptionStatus.OPT_OUT);
    }

    @Test
    @Order(7)
    void deleteContactList_removesIt() {
        sesV2.deleteContactList(DeleteContactListRequest.builder().contactListName(LIST).build());

        assertThatThrownBy(() -> sesV2.getContactList(
                GetContactListRequest.builder().contactListName(LIST).build()))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @Order(8)
    void deleteContactList_unknown_throwsNotFound() {
        assertThatThrownBy(() -> sesV2.deleteContactList(
                DeleteContactListRequest.builder().contactListName("compat-contact-ghost").build()))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @Order(9)
    void createContactList_tooManyTopics_throwsBadRequest() {
        List<Topic> manyTopics = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            manyTopics.add(Topic.builder().topicName("t" + i).displayName("D" + i)
                    .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN).build());
        }
        assertThatThrownBy(() -> sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName("compat-many").topics(manyTopics).build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("Maximum of <20> topics allowed per ContactList");
    }

    @Test
    @Order(10)
    void createContactList_duplicateTopicNames_throwsBadRequest() {
        assertThatThrownBy(() -> sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName("compat-dup")
                .topics(Topic.builder().topicName("x").displayName("A")
                                .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN).build(),
                        Topic.builder().topicName("x").displayName("B")
                                .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN).build())
                .build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("Duplicate topic names are not allowed within a List.");
    }

    @Test
    @Order(11)
    void createContactList_invalidNameChars_throwsBadRequest() {
        assertThatThrownBy(() -> sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName("bad name!").build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("ContactListName can contain up to 64 characters");
    }

    @Test
    @Order(12)
    void createContactList_descriptionTooLong_throwsBadRequest() {
        assertThatThrownBy(() -> sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName("compat-desc").description("a".repeat(501)).build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("List description can contain up to 500 characters.");
    }

    @Test
    @Order(13)
    void getContactList_invalidName_throwsBadRequestNotNotFound() {
        // Real AWS validates the name on read/delete too, returning 400 (not 404).
        assertThatThrownBy(() -> sesV2.getContactList(
                GetContactListRequest.builder().contactListName("a".repeat(65)).build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("ContactListName can contain up to 64 characters");
    }

    @Test
    @Order(14)
    void updateContactList_removesWhatTheRequestLeavesOut() {
        Topic weekly = Topic.builder().topicName("weekly").displayName("Weekly")
                .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN).build();
        sesV2.createContactList(CreateContactListRequest.builder()
                .contactListName(LIST).description("newsletter").topics(weekly).build());

        sesV2.updateContactList(UpdateContactListRequest.builder()
                .contactListName(LIST).description("updated").build());
        GetContactListResponse withoutTopics = sesV2.getContactList(
                GetContactListRequest.builder().contactListName(LIST).build());
        assertThat(withoutTopics.description()).isEqualTo("updated");
        assertThat(withoutTopics.hasTopics()).isFalse();

        sesV2.updateContactList(UpdateContactListRequest.builder()
                .contactListName(LIST).topics(weekly).build());
        GetContactListResponse withoutDescription = sesV2.getContactList(
                GetContactListRequest.builder().contactListName(LIST).build());
        assertThat(withoutDescription.description()).isNull();
        assertThat(withoutDescription.topics()).extracting(Topic::topicName).containsExactly("weekly");
    }

    @Test
    @Order(15)
    void attributesSchema_roundTripsAndGuardsContactAttributes() {
        deleteAllContactLists();
        sesV2.createContactList(r -> r.contactListName(LIST)
                .attributesSchema(Map.of("plan", ContactAttributeType.STRING, "address.zip", ContactAttributeType.NUMBER)));
        assertThat(sesV2.getContactList(r -> r.contactListName(LIST)).attributesSchemaDetails())
                .containsOnlyKeys("plan", "address.zip")
                .hasEntrySatisfying("address.zip", detail -> {
                    assertThat(detail.type()).isEqualTo(ContactAttributeType.NUMBER);
                    assertThat(detail.status()).isEqualTo(ContactAttributesSchemaStatus.ACTIVE);
                });

        assertThatThrownBy(() -> sesV2.createContact(r -> r.contactListName(LIST).emailAddress("alice@example.com")
                .attributesData("{\"plan\":1}")))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("not of the declared type [plan]");
        sesV2.createContact(r -> r.contactListName(LIST).emailAddress("alice@example.com")
                .attributesData("{\"plan\":\"pro\"}"));

        sesV2.updateContactList(r -> r.contactListName(LIST).description("schema kept"));
        assertThat(sesV2.getContactList(r -> r.contactListName(LIST)).attributesSchemaDetails()).hasSize(2);
        sesV2.updateContactList(r -> r.contactListName(LIST).attributesSchema(Map.of()));
        assertThat(sesV2.getContactList(r -> r.contactListName(LIST)).attributesSchemaDetails()).isEmpty();
    }

    @Test
    @Order(20)
    void contactListOptions_roundTripAndGuardTheListAndTopic() {
        deleteAllContactLists();
        String configSet = TestFixtures.uniqueName("compat-list-options");
        sesV2.createContactList(CreateContactListRequest.builder().contactListName(LIST)
                .topics(Topic.builder().topicName("receipts").displayName("Receipts")
                        .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN)
                        .subscriptionManagement(FeatureStatus.DISABLED).build())
                .build());
        GetContactListResponse list = sesV2.getContactList(r -> r.contactListName(LIST));
        assertThat(list.topics().get(0).subscriptionManagement()).isEqualTo(FeatureStatus.DISABLED);
        assertThat(list.attributesSchemaDetails()).isEmpty();

        sesV2.createConfigurationSet(r -> r.configurationSetName(configSet)
                .contactListOptions(o -> o.listManagementOptions(l -> l.contactListName(LIST).topicName("receipts"))));
        try {
            ContactListOptions stored = sesV2.getConfigurationSet(r -> r.configurationSetName(configSet))
                    .contactListOptions();
            assertThat(stored.type()).isEqualTo(ContactListOptions.Type.LIST_MANAGEMENT_OPTIONS);
            assertThat(stored.listManagementOptions().topicName()).isEqualTo("receipts");
            assertThatThrownBy(() -> sesV2.updateContactList(r -> r.contactListName(LIST)))
                    .isInstanceOfSatisfying(BadRequestException.class,
                            e -> assertThat(e.awsErrorDetails().errorMessage()).isEqualTo("Topic <receipts> of "
                                    + "ContactList <" + LIST + "> is used by ConfigurationSet <" + configSet
                                    + ">. Keep the topic in Topics, or set NoContactListOptions on each "
                                    + "configuration set that uses it or point it at another topic, then try again."));
            assertThatThrownBy(() -> sesV2.deleteContactList(r -> r.contactListName(LIST)))
                    .isInstanceOfSatisfying(BadRequestException.class,
                            e -> assertThat(e.awsErrorDetails().errorMessage()).isEqualTo("ContactList <" + LIST
                                    + "> is used by ConfigurationSet <" + configSet + ">. Set NoContactListOptions "
                                    + "on each configuration set that uses this list, point it at another list, or "
                                    + "delete those configuration sets, then try again."));

            sesV2.updateConfigurationSet(r -> r.configurationSetName(configSet)
                    .contactListOptions(o -> o.noContactListOptions(n -> { })));
            assertThat(sesV2.getConfigurationSet(r -> r.configurationSetName(configSet)).contactListOptions().type())
                    .isEqualTo(ContactListOptions.Type.NO_CONTACT_LIST_OPTIONS);
            sesV2.deleteContactList(r -> r.contactListName(LIST));
        } finally {
            sesV2.deleteConfigurationSet(r -> r.configurationSetName(configSet));
            deleteAllContactLists();
        }
    }
}
