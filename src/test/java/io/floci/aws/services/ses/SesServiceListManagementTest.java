package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.ListManagementOptions;
import io.floci.aws.services.ses.model.MessageHeader;
import io.floci.aws.services.ses.model.SendEmailRequest;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for SES V2 {@code SendEmail} {@code ListManagementOptions} suppression: opted-out
 * contacts on the named list are dropped from the SMTP relay (surfaced here via the relay mock),
 * absent recipients are auto-created, and an unknown contact list fails the send. Uses the relay
 * mock to observe exactly which recipients survive suppression.
 */
@ExtendWith(MockitoExtension.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SesServiceListManagementTest {

    private static final String REGION = "us-east-1";
    private static final String LIST = "newsletter";
    private static final String FROM = "from@example.com";

    @Mock SmtpRelay smtpRelay;

    private SesService service;
    private SesContactService contacts;
    private InMemoryStorage<String, Contact> contactStore;

    @BeforeEach
    void setUp() {
        SesServiceTestBuilder builder = SesServiceTestBuilder.create().smtpRelay(smtpRelay);
        contactStore = builder.contactStore();
        service = builder.build();
        contacts = builder.contactService();
        builder.identityService().verifyEmailIdentity(FROM, REGION);

        // Sports defaults OPT_IN, Promos defaults OPT_OUT.
        contacts.createContactList(LIST, "desc", List.of(
                new Topic("Sports", "Sports", "OPT_IN", "d"),
                new Topic("Promos", "Promos", "OPT_OUT", "d")), List.of(), REGION);
        contacts.createContact(LIST, "unsub@example.com", List.of(), true, null, REGION);
        contacts.createContact(LIST, "sportsout@example.com",
                List.of(new TopicPreference("Sports", "OPT_OUT")), false, null, REGION);
        contacts.createContact(LIST, "sportsin@example.com",
                List.of(new TopicPreference("Sports", "OPT_IN")), false, null, REGION);
        contacts.createContact(LIST, "noprefs@example.com", List.of(), false, null, REGION);
    }

    private void send(List<String> to, String topicName) {
        service.sendEmail(SendEmailRequest.builder()
                .source(FROM)
                .toAddresses(to)
                .listManagement(new ListManagementOptions(LIST, topicName))
                .region(REGION)
                .content(new EmailContent.Simple("Subject", "body", null, List.of()))
                .build());
    }

    private SmtpRelay.RelayMessage capturedRelay() {
        ArgumentCaptor<SmtpRelay.RelayMessage> captor =
                ArgumentCaptor.forClass(SmtpRelay.RelayMessage.class);
        verify(smtpRelay).relay(captor.capture());
        return captor.getValue();
    }

    private List<String> capturedRelayTo() {
        return capturedRelay().to();
    }

    @Test
    void unsubscribeAll_isSuppressed_evenWithNoTopic() {
        send(List.of("unsub@example.com", "sportsin@example.com"), null);
        assertEquals(List.of("sportsin@example.com"), capturedRelayTo());
    }

    @Test
    void noTopic_onlyUnsubscribeAllSuppressed_topicOptOutStillSent() {
        // Without a topic, a contact opted out of a single topic (but not UnsubscribeAll) still gets it.
        send(List.of("unsub@example.com", "sportsout@example.com"), null);
        assertEquals(List.of("sportsout@example.com"), capturedRelayTo());
    }

    @Test
    void topicExplicitOptOut_isSuppressed() {
        send(List.of("sportsout@example.com", "sportsin@example.com"), "Sports");
        assertEquals(List.of("sportsin@example.com"), capturedRelayTo());
    }

    @Test
    void topicDefaultOptOut_suppressesContactWithNoExplicitPreference() {
        // Promos defaults OPT_OUT and noprefs has no explicit Promos preference -> suppressed.
        send(List.of("noprefs@example.com"), "Promos");
        verify(smtpRelay, never()).relay(any(SmtpRelay.RelayMessage.class));
    }

    @Test
    void topicDefaultOptIn_sendsContactWithNoExplicitPreference() {
        send(List.of("noprefs@example.com"), "Sports");
        assertEquals(List.of("noprefs@example.com"), capturedRelayTo());
    }

    @Test
    void recipientNotAContact_isAutoCreatedAndSent() {
        send(List.of("brandnew@example.com"), null);
        assertEquals(List.of("brandnew@example.com"), capturedRelayTo());
        assertTrue(contactStore.get("contact::" + REGION + "::" + LIST + "::brandnew@example.com").isPresent(),
                "an absent recipient must be auto-created as a contact on the list");
    }

    @Test
    void nonExistentContactList_failsTheSend() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.sendEmail(SendEmailRequest.builder()
                        .source(FROM)
                        .toAddresses(List.of("sportsin@example.com"))
                        .listManagement(new ListManagementOptions("ghost-list", null))
                        .region(REGION)
                        .content(new EmailContent.Simple("Subject", "body", null, List.of()))
                        .build()));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void unknownTopic_failsTheSend() {
        // A TopicName not defined on the list is rejected rather than silently skipping suppression.
        AwsException ex = assertThrows(AwsException.class, () ->
                service.sendEmail(SendEmailRequest.builder()
                        .source(FROM)
                        .toAddresses(List.of("sportsin@example.com"))
                        .listManagement(new ListManagementOptions(LIST, "GhostTopic"))
                        .region(REGION)
                        .content(new EmailContent.Simple("Subject", "body", null, List.of()))
                        .build()));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void noListManagementOptions_leavesRecipientsUntouched() {
        // Without ListManagementOptions the contact list is never consulted: an unsubscribed contact
        // is not suppressed and no contact is auto-created.
        service.sendEmail(SendEmailRequest.builder()
                .source(FROM)
                .toAddresses(List.of("unsub@example.com"))
                .region(REGION)
                .content(new EmailContent.Simple("Subject", "body", null, List.of()))
                .build());
        assertEquals(List.of("unsub@example.com"), capturedRelayTo());
    }

    @Test
    void singleRecipient_replacesUnsubscribePlaceholder() {
        // newbie is not a contact (auto-created, Sports defaults OPT_IN) so the send reaches the relay.
        service.sendEmail(SendEmailRequest.builder()
                .source(FROM)
                .toAddresses(List.of("newbie@example.com"))
                .listManagement(new ListManagementOptions(LIST, "Sports"))
                .region(REGION)
                .content(new EmailContent.Simple("Subject", "text", "<p>Unsub: {{amazonSESUnsubscribeUrl}}</p>",
                        List.of()))
                .build());
        String html = capturedRelayBodyHtml();
        assertTrue(html.contains("http://localhost:4566/_aws/ses/unsubscribe?"), html);
        assertTrue(html.contains("contactList=" + LIST), html);
        assertTrue(html.contains("topic=Sports"), html);
        assertFalse(html.contains("{{amazonSESUnsubscribeUrl}}"), "placeholder must be replaced");
    }

    @Test
    void multiRecipient_doesNotReplacePlaceholder() {
        service.sendEmail(SendEmailRequest.builder()
                .source(FROM)
                .toAddresses(List.of("newbie@example.com", "sportsin@example.com"))
                .listManagement(new ListManagementOptions(LIST, "Sports"))
                .region(REGION)
                .content(new EmailContent.Simple("Subject", "text", "<p>Unsub: {{amazonSESUnsubscribeUrl}}</p>",
                        List.of()))
                .build());
        assertTrue(capturedRelayBodyHtml().contains("{{amazonSESUnsubscribeUrl}}"),
                "multi-recipient send must not inject the unsubscribe link");
    }

    @Test
    void unsubscribeContact_withTopic_setsOptOut() {
        contacts.unsubscribeContact(LIST, "sportsin@example.com", "Sports", REGION);
        Contact c = contact("sportsin@example.com");
        assertTrue(c.getTopicPreferences().stream()
                .anyMatch(p -> "Sports".equals(p.getTopicName()) && "OPT_OUT".equals(p.getSubscriptionStatus())));
    }

    @Test
    void unsubscribeContact_withoutTopic_setsUnsubscribeAll() {
        contacts.unsubscribeContact(LIST, "sportsin@example.com", null, REGION);
        assertTrue(contact("sportsin@example.com").isUnsubscribeAll());
    }

    @Test
    void unsubscribeContact_absentContact_autoCreatesAndOptsOut() {
        contacts.unsubscribeContact(LIST, "ghost@example.com", null, REGION);
        assertTrue(contact("ghost@example.com").isUnsubscribeAll());
    }

    @Test
    void unsubscribeContact_withImmutablePreferences_addsTopicWithoutThrowing() {
        Contact c = new Contact("immutable@example.com");
        c.setTopicPreferences(List.of(new TopicPreference("Sports", "OPT_IN")));
        contactStore.put("contact::" + REGION + "::" + LIST + "::immutable@example.com", c);

        contacts.unsubscribeContact(LIST, "immutable@example.com", "Promos", REGION);

        assertTrue(contact("immutable@example.com").getTopicPreferences().stream()
                .anyMatch(p -> "Promos".equals(p.getTopicName()) && "OPT_OUT".equals(p.getSubscriptionStatus())));
    }

    private Contact contact(String email) {
        return contactStore.get("contact::" + REGION + "::" + LIST + "::" + email).orElseThrow();
    }

    private String capturedRelayBodyHtml() {
        return capturedRelay().bodyHtml();
    }

    private List<MessageHeader> capturedRelayHeaders() {
        return capturedRelay().headers();
    }

    @Test
    void singleRecipient_addsListUnsubscribeHeadersToRelay() {
        service.sendEmail(SendEmailRequest.builder()
                .source(FROM)
                .toAddresses(List.of("newbie@example.com"))
                .listManagement(new ListManagementOptions(LIST, "Sports"))
                .region(REGION)
                .content(new EmailContent.Simple("Subject", "text", "<p>x</p>", List.of()))
                .build());
        List<MessageHeader> headers = capturedRelayHeaders();
        assertTrue(headers.stream().anyMatch(h -> "List-Unsubscribe".equals(h.name())
                && h.value().contains("/_aws/ses/unsubscribe")), "List-Unsubscribe header must reach the relay");
        assertTrue(headers.stream().anyMatch(h -> "List-Unsubscribe-Post".equals(h.name())
                && "List-Unsubscribe=One-Click".equals(h.value())));
    }

    @Test
    void callerSuppliedUnsubscribeHeader_isOverriddenNotDuplicated() {
        service.sendEmail(SendEmailRequest.builder()
                .source(FROM)
                .toAddresses(List.of("newbie@example.com"))
                .listManagement(new ListManagementOptions(LIST, "Sports"))
                .region(REGION)
                .content(new EmailContent.Simple("Subject", "text", "<p>x</p>",
                        List.of(new MessageHeader("List-Unsubscribe", "<https://caller.example/u>"))))
                .build());
        long count = capturedRelayHeaders().stream()
                .filter(h -> "List-Unsubscribe".equalsIgnoreCase(h.name())).count();
        assertEquals(1L, count);
    }

    @Test
    void applyTemplateData_leavesUnsubscribePlaceholderIntact() {
        String rendered = SesTemplateService.applyTemplateData("<p>{{amazonSESUnsubscribeUrl}} {{name}}</p>",
                JacksonConfig.jsonMapper().createObjectNode().put("name", "Bob"));
        assertEquals("<p>{{amazonSESUnsubscribeUrl}} Bob</p>", rendered);
    }
}
