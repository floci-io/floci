package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifygen3.Gen3EmailTemplates.Email;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Gen3EmailTemplatesTest {

    private static final Map<String, String> LINK =
            Map.of("confirmationUrl", "http://b.test/v?a=1&b=2", "appName", "Shop <1>");

    static Stream<JsonNode> cases() throws IOException {
        try (InputStream in = Gen3EmailTemplatesTest.class
                .getResourceAsStream("/amplifygen3/email-template-vectors.json")) {
            return new ObjectMapper().readTree(in).path("cases").valueStream().toList().stream();
        }
    }

    /** The cases of the AWS CLI, whose answers are those of the service. */
    @ParameterizedTest
    @MethodSource("cases")
    void aTemplateIsReadAsTheServiceReadsIt(JsonNode test) {
        String template = test.path("template").stringValue();
        String name = test.path("name").stringValue();
        List<String> problems = Gen3EmailTemplates.problems(test.path("flow").stringValue(), template);

        assertEquals(test.path("accepted").booleanValue(), problems.isEmpty(), name + ": " + problems);
        assertEquals(test.path("subject").stringValue(null), Gen3EmailTemplates.subject(template), name);
        assertEquals(Set.copyOf(JsonNodes.asTexts(test.path("placeholders"))),
                Gen3EmailTemplates.placeholdersOf(template), name);
    }

    @Test
    void theBuiltInEmailIsSentWithoutATemplate() {
        Email email = Gen3EmailTemplates.render("verification", Map.of(), "es", LINK);

        assertEquals("Verify your email", email.subject());
        assertTrue(email.html().contains("<a href=\"http://b.test/v?a=1&amp;b=2\">Verify email</a>"), email.html());
        assertTrue(email.html().contains("Sent by Shop &lt;1&gt;."), email.html());
        assertTrue(email.text().contains("Verify email: http://b.test/v?a=1&b=2\n"), email.text());
        assertTrue(email.text().contains("Sent by Shop <1>."), email.text());
        assertFalse(email.text().contains("</"), email.text());
    }

    @ParameterizedTest
    @CsvSource({"fr, fr", "fr-CA, fr", "de, all", "zh, zh", "zh-CN, zh", "zh-TW, all", "zh-Hant, all", ", all"})
    void theLanguageChoosesTheTemplate(String language, String chosen) {
        Map<String, String> own = Map.of("verification", "{{!subject: all}}\n{{confirmationUrl}}",
                "verification.fr", "{{!subject: fr}}\n{{confirmationUrl}}",
                "verification.zh", "{{!subject: zh}}\n{{confirmationUrl}}");

        assertEquals(chosen, Gen3EmailTemplates.render("verification", own, language, LINK).subject());
    }

    @Test
    void aSubjectIsOneLineOfPlainText() {
        Email email = Gen3EmailTemplates.render("verification",
                Map.of("verification", "{{!subject: Hi from {{appName}}}}\n{{confirmationUrl}}"), null,
                Map.of("confirmationUrl", "u", "appName", "A & B\r\nBcc: c@example.com"));

        assertEquals("Hi from A & B Bcc: c@example.com", email.subject());
    }

    @Test
    void theTemplatesOfAnAppAreItsHtmlFiles(@TempDir Path folder) throws IOException {
        assertNull(Gen3EmailTemplates.read(null));
        assertNull(Gen3EmailTemplates.read(folder.resolve("none")));
        Files.writeString(folder.resolve("README.md"), "no template");
        assertNull(Gen3EmailTemplates.read(folder));

        Files.writeString(folder.resolve("emailOtp.html"), "{{otp}}");
        Files.writeString(folder.resolve("emailOtp.FR.html"), "fr {{otp}}");
        assertEquals(Map.of("emailOtp", "{{otp}}", "emailOtp.fr", "fr {{otp}}"), Gen3EmailTemplates.read(folder));
    }

    @ParameterizedTest
    @ValueSource(strings = {"welcome.html", "emailOtp.xx.html", "emailOtp.fr.ca.html", "emailOtp.HTML",
        "magicLink.html"})
    void aFileThatIsNoTemplateIsRefused(String name, @TempDir Path folder) throws IOException {
        Files.writeString(folder.resolve(name), "{{otp}}");

        assertThrows(IllegalArgumentException.class, () -> Gen3EmailTemplates.read(folder));
    }
}
