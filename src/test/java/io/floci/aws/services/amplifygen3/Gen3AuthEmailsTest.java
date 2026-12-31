package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendEmailRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Gen3AuthEmailsTest {

    private static final String SMTP = "{\"appName\":\"Shop\",\"platform\":{\"customEmail\":{\"smtp\":{"
            + "\"host\":\"smtp.shop.test\",\"from\":\"Shop <hi@shop.test>\",\"replyTo\":\"help@shop.test\"}}}}";

    private final SesService ses = mock(SesService.class);
    private final Gen3AuthEmails emails = new Gen3AuthEmails(ses, new ObjectMapper());
    private final Gen3Branch branch = new Gen3Branch("000000000000", "eu-west-1", "shop", "preview", "dev", "arn", "b1",
            "dev", 0, Gen3Branch.READY, null, List.of(), "{\"appName\":\"My \\\"Shop\\\"\"}",
            Map.of("emailOtp", "{{!subject: Yours}}\n{{otp}}", "emailOtp.fr", "{{!subject: Le tien}}\n{{otp}}"),
            null, null);

    @Test
    void anEmailGoesOutThroughSesAndNotToTheCaller() {
        Reply reply = emails.send(branch, List.of(Map.entry("Accept-Language", "fr")), reply("1234"));

        assertEquals(List.of(Map.entry("Set-Cookie", "a=b")), reply.headers());
        SendEmailRequest sent = sent();
        assertEquals("\"My \\\"Shop\\\"\" <noreply@amplifygen3.local>", sent.source());
        assertEquals(List.of("ann@example.com"), sent.toAddresses());
        assertEquals("eu-west-1", sent.region());
        // The templates of the app are for its own SMTP server only.
        EmailContent.Simple content = (EmailContent.Simple) sent.content();
        assertEquals("Your one-time code", content.subject());
        assertTrue(content.bodyText().contains("1234"), content.bodyText());
        assertTrue(content.bodyHtml().contains(">1234</p>"), content.bodyHtml());
    }

    @Test
    void anSmtpServerDecidesOnTheSenderAndTheTemplates() {
        emails.send(branch.withAuth(SMTP, Map.of()), List.of(Map.entry("x-amplifygen3-locale", "fr-CA"),
                Map.entry("Accept-Language", "de")), reply("1234"));

        SendEmailRequest sent = sent();
        assertEquals("Shop <hi@shop.test>", sent.source());
        assertEquals(List.of("help@shop.test"), sent.replyToAddresses());
        assertEquals("Le tien", ((EmailContent.Simple) sent.content()).subject());
    }

    @Test
    void anEmailThatCannotBeSentChangesNothing() {
        when(ses.sendServiceEmail(any())).thenThrow(new AwsException("MessageRejected", "no", 400));

        assertEquals(1, emails.send(branch, List.of(), reply("1234")).headers().size());
    }

    @Test
    void anAnswerWithoutEmailsStaysAsItIs() {
        Reply reply = new Reply(200, List.of(), 0, null, null);

        assertSame(reply, emails.send(branch, List.of(), reply));
        verifyNoInteractions(ses);
    }

    @ParameterizedTest
    @CsvSource(value = {"'de;q=0.5, fr-CA'|fr-ca", "'*'|", "'!'|", "''|"}, delimiter = '|')
    void aBrowserListsItsLanguages(String accepted, String first) {
        assertEquals(first, Gen3AuthEmails.language(List.of(Map.entry("Accept-Language", accepted))));
    }

    @ParameterizedTest
    @CsvSource({"es, true", "pt-BR, true", "ES, true", "xx, false", "'es, zh', false"})
    void aClientNamesALanguageOfTheBackend(String named, boolean supported) {
        assertEquals(supported,
                Gen3AuthEmails.unsupported(List.of(Map.entry("X-AmplifyGen3-Locale", named))).isEmpty());
    }

    private SendEmailRequest sent() {
        ArgumentCaptor<SendEmailRequest> sent = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses).sendServiceEmail(sent.capture());
        return sent.getValue();
    }

    private static Reply reply(String otp) {
        String made = "[{\"flow\":\"emailOtp\",\"to\":\"ann@example.com\",\"variables\":{\"otp\":\"" + otp + "\"}}]";
        return new Reply(200, List.of(Map.entry("Set-Cookie", "a=b"), Map.entry("X-Emails",
                Base64.getEncoder().encodeToString(made.getBytes(StandardCharsets.UTF_8)))), 0, null, null);
    }
}
