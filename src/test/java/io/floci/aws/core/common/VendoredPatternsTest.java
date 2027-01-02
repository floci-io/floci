package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VendoredPatternsTest {

    /** STS's {@code arnType}, as botocore writes it and as the vendored file carries it. */
    private static final String ARN_PATTERN = "[\\u0009\\u000A\\u000D\\u0020-\\u007E\\u0085"
            + "\\u00A0-\\uD7FF\\uE000-\\uFFFD\\u10000-\\u10FFFF]+";

    private static final String ARN = "arn:aws:iam::000000000000:role/r";

    /**
     * STS reads {@code arnType}'s five-digit escape as Java does, four digits and a literal, which
     * gives the class a range from {@code 0} to U+10FF. AWS's evaluation suite records an ARN ending
     * in U+0084 and one holding DEL passing the pattern, and ARNs ending in U+000B, U+0001 and the
     * noncharacter U+FFFE refused by it; the pattern compiled as written answers all five so.
     */
    @Test
    void theArnPatternAnswersTheCharactersAsTheSuiteRecordsStsAnsweringThem() {
        Pattern compiled = VendoredPatterns.compile(ARN_PATTERN);

        assertTrue(compiled.matcher(ARN + Character.toString(0x84)).matches(),
                "an ARN ending in U+0084 passes the character check");
        assertTrue(compiled.matcher(ARN + Character.toString(0x7F)).matches(), "and one ending in DEL");
        for (int refused : new int[] {0x0B, 0x01, 0xFFFE}) {
            assertFalse(compiled.matcher(ARN + Character.toString(refused)).matches(),
                    "an ARN ending in U+" + Integer.toHexString(refused) + " is refused by the pattern");
        }
    }

    /**
     * Which text a violation quotes is this object's other answer. It is the pattern the model
     * declares, except for a member whose message AWS gives a pattern of its own for, where the
     * vendored shape records both: what is matched on stays the model's either way.
     */
    @Test
    void theQuotedTextIsTheCapturedPatternWhereTheShapeRecordsOneAndTheModelsOtherwise() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();

        assertEquals("[\\w+=.@-]*", VendoredPatterns.quoted(mapper.readTree("""
                {"type": "string", "min": 1, "max": 128,
                 "pattern": "[\\\\w+=,.@-]+", "quotedPattern": "[\\\\w+=.@-]*"}
                """)));
        assertEquals("[\\w+=,.@-]+", VendoredPatterns.quoted(mapper.readTree("""
                {"type": "string", "pattern": "[\\\\w+=,.@-]+"}
                """)),
                "a shape recording no captured text quotes the one it declares");
        assertNull(VendoredPatterns.quoted(mapper.readTree("""
                {"type": "string", "min": 1}
                """)),
                "and a shape with no pattern at all quotes none");
    }
}
