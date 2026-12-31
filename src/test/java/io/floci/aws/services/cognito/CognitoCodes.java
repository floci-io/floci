package io.floci.aws.services.cognito;

import io.floci.aws.testutil.SesMailbox;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The emails Cognito sends, and the codes that its emails and SMS messages carry, as the tests read them. */
final class CognitoCodes {

    private static final Pattern SIX_DIGITS = Pattern.compile("\\b(\\d{6})\\b");
    private static final Pattern EIGHT_DIGITS = Pattern.compile("\\b(\\d{8})\\b");

    private CognitoCodes() {
    }

    /** A sign-up, forgotten-password, attribute verification or MFA code: six digits. */
    static String sixDigitCode(String message) {
        return code(SIX_DIGITS, message, "a six-digit code");
    }

    /** The {@linkplain #sixDigitCode six-digit code} in the latest email to {@code recipient}. */
    static String latestMailedCode(String recipient) {
        return sixDigitCode(latestText(recipient));
    }

    /** The {@linkplain #emailSignInCode sign-in code} in the latest email to {@code recipient}. */
    static String latestMailedSignInCode(String recipient) {
        return emailSignInCode(latestText(recipient));
    }

    /** An email sign-in code, USER_AUTH's EMAIL_OTP: eight digits, as on AWS. */
    static String emailSignInCode(String message) {
        return code(EIGHT_DIGITS, message, "an eight-digit code");
    }

    /** The latest email to {@code recipient}, as Floci's SES holds it. */
    static JsonNode latestEmail(String recipient) {
        return latest(SesMailbox.messagesTo(recipient), recipient);
    }

    /** The latest email to {@code recipient} that Cognito sent in {@code accountId}, whose mailbox holds it. */
    static JsonNode latestEmail(String accountId, String recipient) {
        return latest(SesMailbox.messagesTo(accountId, recipient), recipient + " in account " + accountId);
    }

    private static JsonNode latest(ArrayNode messages, String recipient) {
        assertFalse(messages.isEmpty(), "an email should have been sent to " + recipient);
        return messages.get(messages.size() - 1);
    }

    private static String latestText(String recipient) {
        return latestEmail(recipient).path("Body").path("text_part").asString();
    }

    private static String code(Pattern pattern, String message, String what) {
        Matcher matcher = pattern.matcher(message);
        assertTrue(matcher.find(), "the message should carry " + what + ": " + message);
        return matcher.group(1);
    }
}
