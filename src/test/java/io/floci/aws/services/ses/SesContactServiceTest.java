package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactList;
import io.floci.aws.services.ses.model.ListManagementOptions;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
import io.floci.aws.testing.StartGate;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Unit test for the extracted contact domain. New facet: a multi-store service
 * (contact lists + contacts) constructed with just its two stores and a clock — the two SesService
 * constructor arguments collapse into one. Also exercises the list-management behaviour the send
 * path calls into.
 */
class SesContactServiceTest {

    private static final String REGION = "us-east-1";
    private static final String LIST = "news";
    private SesContactService service;

    @BeforeEach
    void setUp() {
        service = new SesContactService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                mock(SesConfigurationSetService.class), Clock.systemUTC());
        service.createContactList(LIST, "desc",
                List.of(new Topic("Sports", "Sports", "OPT_OUT", "d")), List.of(), null, REGION);
    }

    @Test
    void secondContactList_hitsOneListLimit() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createContactList("other", "d", List.of(), List.of(), null, REGION));
        assertEquals("BadRequestException", e.getErrorCode());
    }

    @Test
    void contactOnListWithoutTopics_hasNoDefaultsAndRefusesTopicPreferences() {
        service.updateContactList(LIST, "desc", null, null, REGION);
        ContactList list = service.getContactList(LIST, REGION);
        assertNull(list.getTopics());

        Contact contact = service.getOrAutoCreateContact(list, "a@example.com", REGION);
        assertEquals(List.of(), service.deriveTopicDefaultPreferences(contact, list));
        assertNull(service.defaultTopicStatus(list, "Sports"));
        AwsException e = assertThrows(AwsException.class, () -> service.createContact(LIST, "b@example.com",
                List.of(new TopicPreference("Sports", "OPT_IN")), false, null, null, REGION));
        assertEquals("List: news doesn't contain Topic: Sports", e.getMessage());
    }

    @Test
    void updateContactList_replacesTheStoredListAndKeepsTagsAndCreation() {
        service.tag(LIST, REGION, List.of(new Tag("team", "news")));
        ContactList before = service.getContactList(LIST, REGION);

        service.updateContactList(LIST, "after", null, null, REGION);

        assertEquals("desc", before.getDescription());
        assertEquals(1, before.getTopics().size());
        ContactList after = service.getContactList(LIST, REGION);
        assertEquals("after", after.getDescription());
        assertNull(after.getTopics());
        assertEquals(List.of(new Tag("team", "news")), after.getTags());
        assertEquals(before.getCreatedTimestamp(), after.getCreatedTimestamp());
    }

    @Test
    void updateContactList_concurrentUpdatesNeverMixTheirMembers() throws Exception {
        List<Topic> topics = service.getContactList(LIST, REGION).getTopics();
        service.updateContactList(LIST, "description only", null, null, REGION);
        // The log line of each update makes the threads take turns, which hides the race.
        Logger logger = Logger.getLogger(SesContactService.class.getName());
        Level level = logger.getLevel();
        logger.setLevel(Level.OFF);
        try {
            StartGate.Results<Boolean> results = StartGate.runConcurrently(4, index -> {
                for (int i = 0; i < 50_000; i++) {
                    if (index % 2 == 0) {
                        service.updateContactList(LIST, "description only", null, null, REGION);
                    } else {
                        service.updateContactList(LIST, null, topics, null, REGION);
                    }
                    if (!hasExactlyOneMember(service.getContactList(LIST, REGION))) {
                        return false;
                    }
                }
                return true;
            });
            assertTrue(results.errors().isEmpty(), results.errors()::toString);
            assertEquals(List.of(true, true, true, true), results.values());
            assertTrue(hasExactlyOneMember(service.getContactList(LIST, REGION)));
        } finally {
            logger.setLevel(level);
        }
    }

    private static boolean hasExactlyOneMember(ContactList list) {
        return (list.getDescription() == null) != (list.getTopics() == null);
    }

    @Test
    void createContact_thenGet_roundTrips() {
        service.createContact(LIST, "a@example.com", List.of(), false, null, null, REGION);
        assertEquals("a@example.com", service.getContact(LIST, "a@example.com", REGION).contact().getEmailAddress());
    }

    @Test
    void contactStoredWithoutADefaultStatus_readsAsInherit() {
        Contact stored = JacksonConfig.jsonMapper().readValue(
                "{\"EmailAddress\":\"a@example.com\",\"TopicPreferences\":[]}", Contact.class);

        assertEquals("INHERIT", stored.effectiveDefaultSubscriptionStatus());
        assertEquals(1, service.deriveTopicDefaultPreferences(stored, service.getContactList(LIST, REGION)).size());
    }

    @Test
    void contactDefaultStatus_survivesTheStoredForm() {
        Contact contact = service.createContact(LIST, "a@example.com", List.of(), false, null, "OPT_OUT", REGION);

        Contact read = JacksonConfig.jsonMapper().readValue(
                JacksonConfig.jsonMapper().writeValueAsString(contact), Contact.class);

        assertTrue(read.optsOutByDefault());
    }

    // A send reads the stored contact without the lock, so it must never see half of an update.
    @Test
    void contactWrites_leaveTheContactAlreadyReadUnchanged() {
        service.createContact(LIST, "a@example.com", List.of(new TopicPreference("Sports", "OPT_IN")), false, "{}",
                "OPT_OUT", REGION);
        Contact read = service.getContact(LIST, "a@example.com", REGION).contact();

        service.updateContact(LIST, "a@example.com", List.of(new TopicPreference("Sports", "OPT_OUT")), true, true,
                null, "INHERIT", REGION);
        assertUnchanged(read);

        service.replaceContact(LIST, "a@example.com", List.of(new TopicPreference("Sports", "OPT_IN")), false, "{}",
                REGION);
        Contact replaced = service.getContact(LIST, "a@example.com", REGION).contact();
        service.unsubscribeContact(LIST, "a@example.com", "Sports", REGION);
        service.unsubscribeContact(LIST, "a@example.com", null, REGION);
        assertUnchanged(read);
        assertEquals("OPT_IN", replaced.getTopicPreferences().getFirst().getSubscriptionStatus());
        assertFalse(replaced.isUnsubscribeAll());

        Contact stored = service.getContact(LIST, "a@example.com", REGION).contact();
        assertEquals("OPT_OUT", stored.getTopicPreferences().getFirst().getSubscriptionStatus());
        assertTrue(stored.isUnsubscribeAll());
        assertEquals(read.getCreatedTimestamp(), stored.getCreatedTimestamp());
    }

    private static void assertUnchanged(Contact read) {
        assertTrue(read.optsOutByDefault());
        assertFalse(read.isUnsubscribeAll());
        assertEquals("{}", read.getAttributesData());
        assertEquals("OPT_IN", read.getTopicPreferences().getFirst().getSubscriptionStatus());
    }

    @Test
    void deleteContactList_purgesContacts() {
        service.createContact(LIST, "a@example.com", List.of(), false, null, null, REGION);
        service.deleteContactList(LIST, REGION);
        // The list — and its contacts — are gone.
        assertThrows(AwsException.class, () -> service.listContacts(LIST, REGION));
    }

    @Test
    void getOrAutoCreateContact_createsOnSend() {
        ContactList list = service.getContactList(LIST, REGION);
        Contact created = service.getOrAutoCreateContact(list, "auto@example.com", REGION);
        assertEquals("auto@example.com", created.getEmailAddress());
        assertTrue(service.getContact(LIST, "auto@example.com", REGION).contact() != null);
    }

    @Test
    void unsubscribeAll_thenListManagementOptedOut() {
        ContactList list = service.getContactList(LIST, REGION);
        service.unsubscribeContact(LIST, "bye@example.com", null, REGION);
        Contact c = service.getContact(LIST, "bye@example.com", REGION).contact();
        assertTrue(service.isListManagementOptedOut(c, list, null));
    }

    @Test
    void collectListManagementOptOuts_usesInjectedExtractor_flagsOptedOut() {
        // Sports defaults to OPT_OUT (see setUp), so an auto-created contact is opted out of it.
        Map<String, String> optOuts = service.collectListManagementOptOuts(
                List.of("Alice <alice@example.com>", "", "Bob <bob@example.com>"),
                new ListManagementOptions(LIST, "Sports"), REGION,
                address -> address.substring(address.indexOf('<') + 1, address.indexOf('>')));
        // The ORIGINAL envelope strings key the result; the extractor only feeds the contact lookup.
        assertEquals(Map.of("Alice <alice@example.com>", SesRecipientEvents.REASON_LIST_OPT_OUT,
                        "Bob <bob@example.com>", SesRecipientEvents.REASON_LIST_OPT_OUT),
                optOuts);

        AwsException e = assertThrows(AwsException.class, () -> service.collectListManagementOptOuts(
                List.of("alice@example.com"), new ListManagementOptions(LIST, "ghost-topic"),
                REGION, address -> address));
        assertEquals("Topic ghost-topic does not exist in contact list news.", e.getMessage());

        assertTrue(service.collectListManagementOptOuts(
                List.of("alice@example.com"), null, REGION, address -> address).isEmpty());
    }
}
