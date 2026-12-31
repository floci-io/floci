package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each format-checked PII type, and the definition of each other, found through {@link GuardrailTextMatcher} as
 * {@code ApplyGuardrail} finds it.
 */
class GuardrailPiiDetectorsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final long NO_DEADLINE = Long.MAX_VALUE / 2;

    /** The matches one entity of {@code type}, detected without action, reports in {@code text}. */
    private static List<String> found(String type, String text) {
        ObjectNode policy = MAPPER.createObjectNode();
        policy.putArray("piiEntities").addObject().put("type", type).put("action", "NONE");
        GuardrailTextMatcher matcher = new GuardrailTextMatcher(null, policy, "OUTPUT", false,
                System.nanoTime() + NO_DEADLINE);
        matcher.match(text);
        ObjectNode assessment = MAPPER.createObjectNode();
        matcher.report(assessment);
        return assessment.path("sensitiveInformationPolicy").path("piiEntities").valueStream()
                .map(entity -> entity.path("match").stringValue()).toList();
    }

    /** {@code text} with each match of one entity of {@code type}, anonymized on OUTPUT, masked. */
    private static String masked(String type, String text) {
        ObjectNode policy = MAPPER.createObjectNode();
        policy.putArray("piiEntities").addObject().put("type", type).put("action", "ANONYMIZE");
        return new GuardrailTextMatcher(null, policy, "OUTPUT", false, System.nanoTime() + NO_DEADLINE).match(text);
    }

    @Test
    void anEmailIsFoundWithoutTheSentencesPunctuation() {
        assertEquals(List.of("casey.jones@example.com"), found("EMAIL", "Mail casey.jones@example.com."));
        assertEquals(List.of("a+b@mail.example.co.uk"), found("EMAIL", "(a+b@mail.example.co.uk)"));
        assertEquals(List.of(), found("EMAIL", "user@localhost and @example.com and a@b."));
        assertEquals(List.of("casey@example.xn--p1ai"), found("EMAIL", "Mail casey@example.xn--p1ai today."));
        assertEquals(List.of(), found("EMAIL", "a@b.xn--p1ai- and a@b.xn--"));
    }

    @Test
    void aLongDottedRunBeforeAnEmailDoesNotExhaustTheStack() {
        assertEquals(List.of("casey@example.com"), found("EMAIL",
                "a.".repeat(100_000) + " x@" + "a.".repeat(100_000) + " casey@example.com"));
    }

    @Test
    void anIpv4AddressNeedsFourOctetsUpTo255() {
        assertEquals(List.of("198.51.100.0"), found("IP_ADDRESS", "Host 198.51.100.0, port 80."));
        assertEquals(List.of(), found("IP_ADDRESS", "256.1.1.1 or 1.2.3.4.5 or 10.0.0 or v1.2.3.4a"));
    }

    @Test
    void aMacAddressIsSixHexPairsWithOneSeparator() {
        assertEquals(List.of("00:1A:2B:3C:4D:5E", "00-1a-2b-3c-4d-5e"),
                found("MAC_ADDRESS", "NIC 00:1A:2B:3C:4D:5E and 00-1a-2b-3c-4d-5e."));
        assertEquals(List.of(), found("MAC_ADDRESS", "00:1A-2B:3C:4D:5E or 00:1A:2B:3C:4D or 00:1A:2B:3C:4D:5E:6F"));
    }

    @Test
    void aUrlStartsWithItsSchemeOrWwwAndDropsTrailingPunctuation() {
        assertEquals(List.of("https://example.com/a?b=1", "www.example.com"),
                found("URL", "See https://example.com/a?b=1, or www.example.com."));
        assertEquals(List.of(), found("URL", "example.com and www. and ftp://example.com"));
    }

    @Test
    void aUrlIsMaskedWithItsWholeAuthority() {
        assertEquals("Open {URL} now", masked("URL", "Open https://alice:secret@example.com/path now"));
        assertEquals("{URL}, {URL}.", masked("URL", "http://example.com:1234567/a, http://bob@example.com:8080."));
        assertEquals(List.of("https://example.com"), found("URL", "Visit https://example.com: it is up."));
        assertEquals(List.of(), found("URL", "https://alice:secret and https://alice:secret@ and https://a@b@c"));
    }

    @Test
    void aUrlEndsAtAnyCharacterButAtOrANonPortColon() {
        assertEquals("Run `{URL}` now", masked("URL", "Run `https://example.com` now"));
        assertEquals(List.of("https://example.com", "https://example.com", "https://example.com",
                        "https://example.com", "https://example.com"),
                found("URL", "https://example.com\u3002 https://example.com\u00a0x https://example.com\u2014x "
                        + "[https://example.com](https://example.com)"));
        assertEquals(List.of("http://status.example.com:8080"),
                found("URL", "https://example.com:8080abc, https://alice:1%41 and http://status.example.com:8080: up"));
    }

    @Test
    void anAccessKeyIdHasItsPrefixAndTwentyCharacters() {
        assertEquals(List.of("AKIAIOSFODNN7EXAMPLE", "ASIAIOSFODNN7EXAMPLE"),
                found("AWS_ACCESS_KEY", "Keys AKIAIOSFODNN7EXAMPLE and ASIAIOSFODNN7EXAMPLE."));
        assertEquals(List.of(),
                found("AWS_ACCESS_KEY", "AKIAIOSFODNN7EXAMPL AKIAIOSFODNN7EXAMPLEX AIDAIOSFODNN7EXAMPLE"));
    }

    @Test
    void aCardNumberPassesTheLuhnCheck() {
        assertEquals(List.of("4111111111111111", "4111 1111 1111 1111", "3782-822463-10005"),
                found("CREDIT_DEBIT_CARD_NUMBER",
                        "Cards 4111111111111111, 4111 1111 1111 1111 and 3782-822463-10005."));
        assertEquals(List.of(),
                found("CREDIT_DEBIT_CARD_NUMBER", "4111111111111112 or 411111111111 or 41111111111111111"));
    }

    @Test
    void anIbanPassesTheMod97CheckAndLeavesTheNextWordOut() {
        assertEquals(List.of("GB82 WEST 1234 5698 7654 32", "BE68 5390 0754 7034", "DE89370400440532013000"),
                found("INTERNATIONAL_BANK_ACCOUNT_NUMBER",
                        "Pay GB82 WEST 1234 5698 7654 32, BE68 5390 0754 7034 THEN DE89370400440532013000."));
        assertEquals(List.of(), found("INTERNATIONAL_BANK_ACCOUNT_NUMBER", "GB82WEST12345698765433 or GB82WEST"));
    }

    @Test
    void anIbanAfterAnotherIbanOrARejectedTokenIsStillFound() {
        String iban = "INTERNATIONAL_BANK_ACCOUNT_NUMBER";
        for (String second : List.of("BE68 5390 0754 7034", "FR14 2004 1010 0505 0001 3M02 606",
                "NO93 8601 1117 947")) {
            assertEquals(List.of("BE68 5390 0754 7034", second), found(iban, "BE68 5390 0754 7034 " + second));
            assertEquals("{" + iban + "} {" + iban + "}", masked(iban, "BE68 5390 0754 7034 " + second));
        }
        assertEquals(List.of("BE68 5390 0754 7034"), found(iban, "AB12 CDEF BE68 5390 0754 7034"));
    }

    @Test
    void aRoutingNumberPassesTheAbaCheck() {
        assertEquals(List.of("021000021"), found("US_BANK_ROUTING_NUMBER", "Routing 021000021."));
        assertEquals(List.of(), found("US_BANK_ROUTING_NUMBER", "021000022 or 0210000210"));
    }

    @Test
    void anSsnIsAnyNineDigitsGroupedThreeTwoFour() {
        assertEquals(List.of("123-45-6789", "123 45 6789", "000-00-0000", "912-45-6789"),
                found("US_SOCIAL_SECURITY_NUMBER", "SSN 123-45-6789, 123 45 6789, 000-00-0000, 912-45-6789."));
        assertEquals(List.of(), found("US_SOCIAL_SECURITY_NUMBER", "123-45 6789 123456789 123-45-67890 12-345-6789"));
    }

    @Test
    void anItinStartsWithNineAndHasSevenOrEightFourth() {
        String itin = "US_INDIVIDUAL_TAX_IDENTIFICATION_NUMBER";
        assertEquals(List.of("912-78-1234", "912 81 1234", "912781234", "912-7-81234"),
                found(itin, "ITIN 912-78-1234, 912 81 1234, 912781234, 912-7-81234."));
        assertEquals(List.of(), found(itin, "812-78-1234 912-68-1234 912-78 1234"));
    }

    @Test
    void aSinIsThreeGroupsOfThreeDigitsAsInTheUserGuide() {
        assertEquals(List.of("123-456-789", "046 454 286"), found("CA_SOCIAL_INSURANCE_NUMBER",
                "SIN 123-456-789 or 046 454 286."));
        assertEquals(List.of(), found("CA_SOCIAL_INSURANCE_NUMBER", "046454286 or 046-454 286 or 046-454-2867"));
    }

    @Test
    void anNhsNumberIsSpacedThreeThreeFourAsInTheUserGuide() {
        assertEquals(List.of("485 777 3456", "943 476 5918"), found("UK_NATIONAL_HEALTH_SERVICE_NUMBER",
                "NHS 485 777 3456 or 943 476 5918."));
        assertEquals(List.of(), found("UK_NATIONAL_HEALTH_SERVICE_NUMBER", "4857773456 or 485-777-3456 or 485 777 34567"));
    }

    @Test
    void aNinoIsTwoLettersSixDigitsAndALetter() {
        assertEquals(List.of("QQ123456C", "QQ 12 34 56 C", "QQ-12-34-56-C"), found("UK_NATIONAL_INSURANCE_NUMBER",
                "NINO QQ123456C, QQ 12 34 56 C, QQ-12-34-56-C."));
        assertEquals(List.of(), found("UK_NATIONAL_INSURANCE_NUMBER", "QQ12345C QQ 12-34 56 C qq123456c"));
    }

    @Test
    void aVinIsSeventeenCharactersWithoutIOOrQ() {
        assertEquals(List.of("1M8GDM9AXKP042788", "WVWZZZ1JZXW000001"), found("VEHICLE_IDENTIFICATION_NUMBER",
                "VIN 1M8GDM9AXKP042788 or WVWZZZ1JZXW000001."));
        assertEquals(List.of(), found("VEHICLE_IDENTIFICATION_NUMBER", "1M8GDM9AXKP04278 or 1M8GDM9AXKPO42788 or "
                + "1M8GDM9AXKP0427881"));
    }

    @Test
    void aTypeWhoseFormatNeedsContextIsNotEvaluated() {
        for (String type : List.of("NAME", "ADDRESS", "PHONE", "AGE", "USERNAME", "PASSWORD", "PIN", "SWIFT_CODE")) {
            assertEquals(List.of(), found(type, "John Smith, 100 Main Street, 555-0100, 40 years, PIN 1234."));
        }
    }

    @Test
    void everyPiiTypeOfTheModelHasADetectorOrADefinitionButNotBoth() {
        JsonNode shapes = VendoredResources.read("aws/bedrock-request-shapes.json", "Bedrock request shapes",
                input -> MAPPER.readTree(input)).path("shapes");

        for (JsonNode type : shapes.path("GuardrailPiiEntityType").path("enum")) {
            boolean detected = GuardrailPiiDetectors.of(type.stringValue()) != null;
            boolean defined = GuardrailPiiDetectors.definition(type.stringValue()) != null;
            assertTrue(detected ^ defined, type.stringValue());
        }
    }
}
