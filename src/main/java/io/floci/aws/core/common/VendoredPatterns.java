package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.regex.Pattern;

/**
 * Compiles a pattern a vendored AWS model declares, as AWS reads it, and answers which text a
 * violation on it quotes.
 *
 * <p>A pattern is compiled as the model writes it, which is how AWS reads it where the two could
 * differ. STS's {@code arnType} ends in the U+10000 to U+10FFFF range written as backslash-u
 * escapes of five and six hex digits, where such an escape is read as exactly four digits and the
 * rest as literals: the class gains a range from {@code 0} to U+10FF, which takes in DEL and the
 * C1 controls, and holds no supplementary character. AWS's evaluation suite records STS reading it
 * that way three times. An entry of {@code PolicyArns} ending in U+0084 "passes the character
 * check" ({@code wire/sts/assume-role-policy-arns-arn-character-pattern.json}), a
 * {@code TaskPolicyArn} holding DEL "passes the pattern"
 * ({@code wire/sts/assume-root-task-policy-arn-character-pattern.json}), and a
 * {@code PrincipalArn} ending in DEL is refused as "Principal ARN is invalid" rather than for the
 * pattern
 * ({@code behavioral/sts/check_assume_role_with_saml_principal_arn_control_character_rejected.py}).
 * Read as the code point it spells, the escape would refuse all three. {@code arnType} is the only
 * shape of any vendored file that carries such an escape.
 */
public final class VendoredPatterns {

    private VendoredPatterns() {
    }

    /** {@code pattern} compiled as the model writes it. */
    public static Pattern compile(String pattern) {
        return Pattern.compile(pattern);
    }

    /**
     * The pattern a violation on {@code shape} quotes: the text AWS quotes for that member where
     * the vendored shape records one, and the pattern the model declares everywhere else, which is
     * also what a value is matched against either way.
     *
     * <p>The two differ where AWS's message gives a pattern of its own for a member botocore
     * aliases to a shape it shares, IAM's {@code AWSServiceName} on {@code CreateServiceLinkedRole}
     * being the one such member vendored today: AWS quotes a class without the comma the shape
     * admits. Only the message is in hand rather than the shape, so the generator records AWS's
     * text beside the model's and what the request is held to stays the model's own.
     */
    public static String quoted(JsonNode shape) {
        return JsonNodes.asText(shape.path("quotedPattern"), JsonNodes.asText(shape.path("pattern"), null));
    }
}
