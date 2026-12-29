package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ses.model.BulkEmailEntry;
import io.floci.aws.services.ses.model.BulkEmailEntryResult;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.ConfigurationSetListManagementOptions;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactListOptions;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.InsightsBounce;
import io.floci.aws.services.ses.model.ListManagementOptions;
import io.floci.aws.services.ses.model.MessageAttachment;
import io.floci.aws.services.ses.model.MessageHeader;
import io.floci.aws.services.ses.model.SendBulkEmailRequest;
import io.floci.aws.services.ses.model.SendEmailRequest;
import io.floci.aws.services.ses.model.SentEmail;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
    private InMemoryStorage<String, SentEmail> emailStore;

    @BeforeEach
    void setUp() {
        SesServiceTestBuilder builder = SesServiceTestBuilder.create().smtpRelay(smtpRelay);
        contactStore = builder.contactStore();
        emailStore = builder.emailStore();
        service = builder.build();
        contacts = builder.contactService();
        builder.identityService().verifyEmailIdentity(FROM, REGION);

        // Sports defaults OPT_IN, Promos defaults OPT_OUT.
        contacts.createContactList(LIST, "desc", List.of(
                new Topic("Sports", "Sports", "OPT_IN", "d"),
                new Topic("Promos", "Promos", "OPT_OUT", "d")), List.of(), null, REGION);
        contacts.createContact(LIST, "unsub@example.com", List.of(), true, null, null, REGION);
        contacts.createContact(LIST, "sportsout@example.com",
                List.of(new TopicPreference("Sports", "OPT_OUT")), false, null, null, REGION);
        contacts.createContact(LIST, "sportsin@example.com",
                List.of(new TopicPreference("Sports", "OPT_IN")), false, null, null, REGION);
        contacts.createContact(LIST, "noprefs@example.com", List.of(), false, null, null, REGION);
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
    void contactDefaultOptOut_isSuppressedWithoutATopic() {
        contacts.createContact(LIST, "quiet@example.com",
                List.of(new TopicPreference("Sports", "OPT_IN")), false, null, "OPT_OUT", REGION);
        send(List.of("quiet@example.com", "noprefs@example.com"), null);
        assertEquals(List.of("noprefs@example.com"), capturedRelayTo());
        assertTrue(contact("quiet@example.com").optsOutByDefault());
    }

    @Test
    void contactDefaultOptOut_isSuppressedOnATopicWithoutAnExplicitOptIn() {
        contacts.createContact(LIST, "quiet@example.com", List.of(), false, null, "OPT_OUT", REGION);
        contacts.createContact(LIST, "sportsonly@example.com",
                List.of(new TopicPreference("Sports", "OPT_IN")), false, null, "OPT_OUT", REGION);
        send(List.of("quiet@example.com", "sportsonly@example.com"), "Sports");
        assertEquals(List.of("sportsonly@example.com"), capturedRelayTo());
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
        assertTrue(html.contains("accountId=000000000000"), html);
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
    void unsubscribeContact_keepsTheContactDefaultStatus() {
        contacts.createContact(LIST, "quiet@example.com", List.of(), false, null, "OPT_OUT", REGION);
        contacts.unsubscribeContact(LIST, "quiet@example.com", "Sports", REGION);
        contacts.unsubscribeContact(LIST, "quiet@example.com", null, REGION);
        assertTrue(contact("quiet@example.com").optsOutByDefault());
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

    @Test
    void configurationSetOptions_applyToSimpleRawAndBulkSends() {
        configurationSet("cs-list", null);

        sendWith("cs-list", null, "unsub@example.com");
        service.sendEmail(SendEmailRequest.builder().source(FROM).toAddresses(List.of("unsub@example.com"))
                .configurationSetName("cs-list").region(REGION)
                .content(new EmailContent.Raw(Base64.getEncoder().encodeToString(
                        ("From: " + FROM + "\r\nTo: unsub@example.com\r\nSubject: s\r\n\r\nbody")
                                .getBytes(StandardCharsets.UTF_8)))).build());
        List<BulkEmailEntryResult> bulk = service.sendBulkEmail(SendBulkEmailRequest.builder().source(FROM)
                .configurationSetName("cs-list").region(REGION)
                .defaultContent(new EmailContent.InlineTemplate("s", "body", null, null, List.of()))
                .entries(List.of(new BulkEmailEntry(List.of("unsub@example.com"), null, null, null, null, null)))
                .build());

        assertEquals(List.of(BulkEmailEntryResult.Status.SUCCESS),
                bulk.stream().map(BulkEmailEntryResult::getStatus).toList());
        // A list opt-out is the PERMANENT/General bounce without a diagnostic code.
        InsightsBounce listOptOut = new InsightsBounce("PERMANENT", "General", null);
        List<SentEmail> sent = emailStore.scan(key -> true);
        assertEquals(3, sent.size());
        for (SentEmail email : sent) {
            assertEquals(List.of(listOptOut), email.getInsights().get(0).events().stream()
                    .filter(event -> "BOUNCE".equals(event.type())).map(event -> event.details().bounce()).toList());
        }
        verify(smtpRelay, never()).relay(any());
        verify(smtpRelay, never()).relayRaw(any());
    }

    @Test
    void sendOptions_winOverTheConfigurationSet() {
        configurationSet("cs-promos", "Promos");

        sendWith("cs-promos", new ListManagementOptions(LIST, "Sports"), "noprefs@example.com");

        assertEquals(List.of("noprefs@example.com"), capturedRelay().to());
    }

    @Test
    void noContactListOptions_leavesTheSendUnmanaged() {
        ConfigurationSet set = new ConfigurationSet("cs-none");
        set.setContactListOptions(new ContactListOptions(true, null));
        service.createConfigurationSet(set, REGION);

        sendWith("cs-none", null, "unsub@example.com");

        assertEquals(List.of("unsub@example.com"), capturedRelay().to());
    }

    @Test
    void disabledTopic_sendsToAnUnsubscribedContactWithoutAnUnsubscribeLink() {
        contacts.deleteContactList(LIST, REGION);
        Topic receipts = new Topic("Receipts", "Receipts", "OPT_OUT", "d");
        receipts.setSubscriptionManagement("DISABLED");
        contacts.createContactList(LIST, "desc", List.of(receipts), List.of(), null, REGION);
        contacts.createContact(LIST, "unsub@example.com", List.of(), true, null, "OPT_OUT", REGION);
        configurationSet("cs-receipts", "Receipts");

        sendWith("cs-receipts", null, "unsub@example.com");

        SmtpRelay.RelayMessage relayed = capturedRelay();
        assertEquals(List.of("unsub@example.com"), relayed.to());
        assertTrue(relayed.headers() == null || relayed.headers().isEmpty());
    }

    @Test
    void refusedMessage_createsNoContact() {
        configurationSet("cs-list", null);
        byte[] blocked = "x".getBytes(StandardCharsets.UTF_8);
        String mime = "From: " + FROM + "\r\nTo: new@example.com\r\nSubject: s\r\nMIME-Version: 1.0\r\n"
                + "Content-Type: application/octet-stream; name=\"run.exe\"\r\n"
                + "Content-Disposition: attachment; filename=\"run.exe\"\r\n\r\nx";
        List<EmailContent> refused = List.of(
                new EmailContent.Simple("s", "body", null, List.of(), List.of(new MessageAttachment("run.exe",
                        blocked, null, null, null, null, null))),
                new EmailContent.Raw(Base64.getEncoder().encodeToString(mime.getBytes(StandardCharsets.UTF_8))));

        for (EmailContent content : refused) {
            SendEmailRequest request = SendEmailRequest.builder().source(FROM)
                    .toAddresses(List.of("new@example.com")).configurationSetName("cs-list").region(REGION)
                    .content(content).build();
            AwsException e = assertThrows(AwsException.class, () -> service.sendEmail(request));
            assertEquals("MessageRejected", e.getErrorCode());
            assertTrue(contacts.listContacts(LIST, REGION).contacts().stream()
                    .noneMatch(contact -> "new@example.com".equals(contact.getEmailAddress())));
        }
    }

    @Test
    void blockedAttachment_isReportedBeforeAnUnknownList_forOneRecipientAndForTwo() {
        MessageAttachment blocked = new MessageAttachment("run.exe", "x".getBytes(StandardCharsets.UTF_8),
                null, null, null, null, null);

        for (List<String> to : List.of(List.of("a@example.com"), List.of("a@example.com", "b@example.com"))) {
            SendEmailRequest request = SendEmailRequest.builder().source(FROM).toAddresses(to)
                    .listManagement(new ListManagementOptions("ghost", "Sports")).region(REGION)
                    .content(new EmailContent.Simple("s", "body", null, List.of(), List.of(blocked))).build();
            AwsException e = assertThrows(AwsException.class, () -> service.sendEmail(request));
            assertEquals("MessageRejected", e.getErrorCode());
        }
    }

    @Test
    void unknownListWithATopic_failsASingleRecipientSend() {
        SendEmailRequest request = SendEmailRequest.builder().source(FROM).toAddresses(List.of("a@example.com"))
                .listManagement(new ListManagementOptions("ghost", "Sports")).region(REGION)
                .content(new EmailContent.Simple("s", "body", null, List.of())).build();

        AwsException e = assertThrows(AwsException.class, () -> service.sendEmail(request));

        assertEquals("NotFoundException", e.getErrorCode());
        assertTrue(emailStore.scan(key -> true).isEmpty());
    }

    private void configurationSet(String name, String topicName) {
        ConfigurationSet set = new ConfigurationSet(name);
        set.setContactListOptions(new ContactListOptions(false,
                new ConfigurationSetListManagementOptions(LIST, topicName)));
        service.createConfigurationSet(set, REGION);
    }

    private void sendWith(String configurationSet, ListManagementOptions listManagement, String to) {
        service.sendEmail(SendEmailRequest.builder().source(FROM).toAddresses(List.of(to))
                .configurationSetName(configurationSet).listManagement(listManagement).region(REGION)
                .content(new EmailContent.Simple("Subject", "body", null, List.of())).build());
    }
}
