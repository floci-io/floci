package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.ses.model.BulkEmailEntry;
import io.floci.aws.services.ses.model.BulkEmailEntryResult;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendBulkEmailRequest;
import io.floci.aws.services.ses.model.SendEmailRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The configuration set a send naming none uses, as IAM asks SES of it: the default of the identity it sends from,
 * which the developer guide's transactional email page says SES checks permission for on every send, and its page on
 * configuration sets applies "to all messages that you send from the email identity", v1's sends as v2's. An address's
 * default overrides its domain's, as the guide's page on configuration sets gives it, and the send itself picks it the
 * same way. A raw message naming a set in its {@code X-SES-CONFIGURATION-SET} header is sent with that set, as SES
 * "only defaults to the assigned configuration set when no other set is specified at the time of sending". A delegate
 * sender's send uses no default: "A default configuration set isn't applied to email sent by a delegate sender".
 */
class SesStoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String DOMAIN = "example.com";
    private static final String ADDRESS = "sender@" + DOMAIN;
    private static final String PREFIX = "arn:aws:ses:us-east-1:000000000000:configuration-set/";
    private static final ObjectMapper JSON = new ObjectMapper();

    private SesService service;
    private SesStoredResourceArns stored;

    @BeforeEach
    void setUp() {
        SesServiceTestBuilder builder = SesServiceTestBuilder.create();
        service = builder.build();
        stored = new SesStoredResourceArns(service);
        builder.identityService().verifyEmailIdentity(ADDRESS, REGION);
        builder.identityService().verifyDomainIdentity(DOMAIN, REGION);
        for (String name : new String[] {"address-set", "domain-set"}) {
            service.createConfigurationSet(new ConfigurationSet(name), REGION);
        }
    }

    @Test
    void aSendNamingNoSetUsesTheDefaultOfTheAddressItSendsFrom() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);
        service.setEmailIdentityConfigurationSet(DOMAIN, "domain-set", REGION);

        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted("Sender <" + ADDRESS + ">"));
    }

    @Test
    void anAddressWithNoDefaultUsesItsDomains() {
        service.setEmailIdentityConfigurationSet(DOMAIN, "domain-set", REGION);

        assertEquals(Optional.of(PREFIX + "domain-set"), defaulted(ADDRESS));
        assertEquals(Optional.of(PREFIX + "domain-set"), defaulted("other@" + DOMAIN));
    }

    @Test
    void anIdentityWithNoDefaultNamesNoSet() {
        assertEquals(Optional.empty(), defaulted(ADDRESS));
        assertEquals(Optional.empty(), defaulted("nobody@elsewhere.example"));
        assertEquals(Optional.empty(), defaulted(" "));
        assertEquals(Optional.empty(), defaulted("sender@ example.com"));
    }

    /**
     * A default whose set was deleted is still the one a send naming none uses, so it is checked on it; the send
     * itself is then refused, as AWS refuses it.
     */
    @Test
    void aDeletedDefaultIsStillTheSetASendUses() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);
        service.deleteConfigurationSet("address-set", REGION);

        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS));
    }

    @Test
    void aRawMessageNamingASetInItsHeaderUsesNoDefault() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);

        assertEquals(Optional.empty(), defaulted(ADDRESS, raw("X-SES-CONFIGURATION-SET: domain-set\r\n")));
        assertEquals(Optional.empty(), defaulted(ADDRESS, plain("x-ses-configuration-set:  domain-set \r\n")));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, raw("")));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, raw("X-SES-CONFIGURATION-SET: \r\n")));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, raw("X-Other: domain-set\r\n")));
        // A header line in the body is no header of the message.
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS,
                body("Subject: s\r\n\r\nX-SES-CONFIGURATION-SET: domain-set\r\n")));
    }

    /**
     * Only a send naming no set, or an empty one, uses the default, as the request-resources table reads a send naming
     * none, which IAM checks on the default: a name of whitespace alone is a name, so the send does not fall back to a
     * default IAM did not check it on, and is refused as any send naming a set by a name SES allows no set. A deleted
     * default shows which sends use it, as it refuses them naming it.
     */
    @Test
    void onlyASendNamingNoSetOrAnEmptyOneUsesTheDefault() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);
        service.deleteConfigurationSet("address-set", REGION);

        for (EmailContent content : List.of(new EmailContent.Simple("s", "b", null, List.of()),
                new EmailContent.Raw(message(""), true))) {
            assertEquals("Configuration set <address-set> does not exist.", assertThrows(AwsException.class,
                    () -> service.sendEmail(send(content, null))).getMessage());
            assertEquals("Configuration set <address-set> does not exist.", assertThrows(AwsException.class,
                    () -> service.sendEmail(send(content, ""))).getMessage());
            assertEquals("Invalid configuration set name < >: only alphanumeric ASCII characters, '_', and '-' are "
                    + "allowed.", assertThrows(AwsException.class, () -> service.sendEmail(send(content, " ")))
                    .getMessage());
        }
    }

    /**
     * A send naming another account's identity by its sending-authorization ARN is a delegate sender's, from "a
     * verified identity he doesn't own", and uses no default, whether the ARN is the member or a raw message's
     * {@code X-SES-SOURCE-ARN} header; one naming the caller's own identity, or one with no account, uses the default.
     * The send picks it the same way: a deleted default refuses the caller's own send and not the delegate's.
     */
    @Test
    void aDelegateSendersSendUsesNoDefault() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);
        String delegated = "arn:aws:ses:us-east-1:111111111111:identity/" + ADDRESS;
        String own = "arn:aws:ses:us-east-1:000000000000:identity/" + ADDRESS;

        assertEquals(Optional.empty(), defaulted(ADDRESS, JSON.createObjectNode()
                .put("FromEmailAddressIdentityArn", delegated)));
        assertEquals(Optional.empty(), defaulted(ADDRESS, raw("X-SES-SOURCE-ARN: " + delegated + "\r\n")));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, JSON.createObjectNode()
                .put("FromEmailAddressIdentityArn", own)));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, JSON.createObjectNode()
                .put("FromEmailAddressIdentityArn", "arn:aws:ses:us-east-1::identity/" + ADDRESS)));

        service.deleteConfigurationSet("address-set", REGION);
        EmailContent simple = new EmailContent.Simple("s", "b", null, List.of());
        assertEquals("Configuration set <address-set> does not exist.", assertThrows(AwsException.class,
                () -> service.sendEmail(send(simple, null).toBuilder().sourceArn(own).build())).getMessage());
        assertDoesNotThrow(() -> service.sendEmail(send(simple, null).toBuilder().sourceArn(delegated).build()));
    }

    /**
     * Either ARN authorizing an address the send sends from makes it a delegate's: a v2 raw message naming another
     * account's identity in its {@code X-SES-FROM-ARN} header uses no default, as does a v1 raw send of the caller's
     * own Source and SourceArn whose FromArn names one, and a delegate's bulk send uses none for any entry. An ARN given
     * as the member wins over its header, as the send reads them.
     */
    @Test
    void aSendEitherOfWhoseSenderArnsIsAnotherAccountsUsesNoDefault() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);
        String delegated = "arn:aws:ses:us-east-1:111111111111:identity/" + ADDRESS;
        String own = "arn:aws:ses:us-east-1:000000000000:identity/" + ADDRESS;

        assertEquals(Optional.empty(), defaulted(ADDRESS, raw("X-SES-FROM-ARN: " + delegated + "\r\n")));
        assertEquals(Optional.empty(), defaulted(ADDRESS,
                raw("X-SES-SOURCE-ARN: " + own + "\r\nX-SES-FROM-ARN: " + delegated + "\r\n")));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS,
                ((ObjectNode) raw("X-SES-SOURCE-ARN: " + delegated + "\r\n")).put("FromEmailAddressIdentityArn", own)));

        service.deleteConfigurationSet("address-set", REGION);
        SendEmailRequest rawSend = SendEmailRequest.builder().source(ADDRESS).sourceArn(own).fromArn(delegated)
                .toAddresses(List.of("to@example.net")).region(REGION).content(new EmailContent.Raw(message("")))
                .build();
        assertDoesNotThrow(() -> service.sendEmail(rawSend));
        assertEquals("Configuration set <address-set> does not exist.", assertThrows(AwsException.class,
                () -> service.sendEmail(rawSend.toBuilder().fromArn(own).build())).getMessage());

        List<BulkEmailEntryResult> results = service.sendBulkEmail(SendBulkEmailRequest.builder()
                .source(ADDRESS).sourceArn(delegated).region(REGION)
                .defaultContent(new EmailContent.InlineTemplate("s", "t", null, null, List.of()))
                .entries(List.of(new BulkEmailEntry(List.of("to@example.net"), null, null, null, null, null)))
                .build());
        assertEquals(List.of(BulkEmailEntryResult.Status.SUCCESS),
                results.stream().map(BulkEmailEntryResult::getStatus).toList());
    }

    /**
     * A v1 send's form is read as its v2 body is: its Source's identity's default, none where its {@code SourceArn} or
     * {@code FromArn}, or its raw message's {@code X-SES-SOURCE-ARN} or {@code X-SES-FROM-ARN} header, names another
     * account's identity, or where the message names a set in its {@code X-SES-CONFIGURATION-SET} header; the caller's
     * own ARN keeps the default.
     */
    @Test
    void aV1SendsFormIsReadForTheDefaultItsIdentityRecords() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);
        String delegated = "arn:aws:ses:us-east-1:111111111111:identity/" + ADDRESS;
        String own = "arn:aws:ses:us-east-1:000000000000:identity/" + DOMAIN;

        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, form(Map.of("Source", ADDRESS))));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, form(Map.of("SourceArn", own))));
        assertEquals(Optional.empty(), defaulted(ADDRESS, form(Map.of("SourceArn", delegated))));
        assertEquals(Optional.empty(), defaulted(ADDRESS, form(Map.of("SourceArn", own, "FromArn", delegated))));
        assertEquals(Optional.empty(), defaulted(ADDRESS, form(Map.of("RawMessage.Data",
                encoded("X-SES-FROM-ARN: " + delegated + "\r\n")))));
        assertEquals(Optional.empty(), defaulted(ADDRESS, form(Map.of("RawMessage.Data",
                encoded("X-SES-CONFIGURATION-SET: domain-set\r\n")))));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, form(Map.of("RawMessage.Data",
                encoded("X-SES-SOURCE-ARN: " + delegated + "\r\n"), "SourceArn", own))));
        assertEquals(Optional.of(PREFIX + "address-set"), defaulted(ADDRESS, form(Map.of("RawMessage.Data",
                encoded("")))));
    }

    @Test
    void anotherDescriptionIsNotRead() {
        service.setEmailIdentityConfigurationSet(ADDRESS, "address-set", REGION);

        assertEquals(Optional.empty(), stored.describedByKey(null, ADDRESS, "TemplateName", SentRequest.json(null),
                REGION));
        assertEquals(Optional.empty(), stored.described("FromEmailAddress", ADDRESS, "ConfigurationSetName", null,
                REGION));
    }

    private Optional<String> defaulted(String from) {
        return defaulted(from, (JsonNode) null);
    }

    /** What a v2 send of {@code request} from {@code from} uses by default, the key's name SES reads not. */
    private Optional<String> defaulted(String from, JsonNode request) {
        return defaulted(from, SentRequest.json(request));
    }

    private Optional<String> defaulted(String from, SentRequest request) {
        return stored.describedByKey(null, from, "ConfigurationSetName", request, REGION);
    }

    /** A v1 send's form of {@code members}. */
    private static SentRequest form(Map<String, String> members) {
        return new SentRequest(null, members);
    }

    /** A message with {@code headers}, base64-encoded as an SDK sends it. */
    private static String encoded(String headers) {
        return Base64.getEncoder().encodeToString(message(headers).getBytes(StandardCharsets.UTF_8));
    }

    /** A v2 SendEmail body whose Raw content is a message with {@code headers}, base64-encoded as an SDK sends it. */
    private static JsonNode raw(String headers) {
        return body(encoded(headers));
    }

    /** As {@link #raw}, the message sent as plain text. */
    private static JsonNode plain(String headers) {
        return body(message(headers));
    }

    private static SendEmailRequest send(EmailContent content, String configurationSetName) {
        return SendEmailRequest.builder().source(ADDRESS).toAddresses(List.of("to@example.net"))
                .configurationSetName(configurationSetName).region(REGION).content(content).build();
    }

    private static String message(String headers) {
        return headers + "From: " + ADDRESS + "\r\nTo: to@example.net\r\nSubject: s\r\n\r\nbody\r\n";
    }

    private static JsonNode body(String data) {
        return JSON.createObjectNode().set("Content", JSON.createObjectNode().set("Raw",
                JSON.createObjectNode().put("Data", data)));
    }
}
