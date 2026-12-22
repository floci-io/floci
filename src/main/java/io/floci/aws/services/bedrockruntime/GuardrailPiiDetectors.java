package io.floci.aws.services.bedrockruntime;

import java.math.BigInteger;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * The PII entity types whose format the Bedrock user guide, or a standard it names, pins: a pattern and a check each.
 * Types missing here need context and are not evaluated; {@code docs/services/bedrock-runtime.md} names each source.
 */
final class GuardrailPiiDetectors {

    /** {@code accepted} answers how much of a candidate is the entity, or -1 when none of it is. */
    record Detector(Pattern pattern, ToIntFunction<String> accepted) {
    }

    /** Accepts a whole candidate. */
    static final ToIntFunction<String> WHOLE = String::length;

    private static final String BEFORE = "(?<![A-Za-z0-9])";
    private static final String AFTER = "(?![A-Za-z0-9])";
    private static final String BEFORE_NUMBER = "(?<![A-Za-z0-9-])";
    private static final String AFTER_NUMBER = "(?![A-Za-z0-9]|-[0-9])";
    private static final String ATOM_CHARACTERS = "A-Za-z0-9!#$%&'*+/=?^_`{|}~-";
    private static final String ATOM = "[" + ATOM_CHARACTERS + "]";
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final String HOST_LABEL = "[A-Za-z0-9-]++";
    private static final String REG_NAME = "[A-Za-z0-9._~%!$&'()*+,;=-]";
    private static final String USER_INFO = "[A-Za-z0-9._~%!$&'()*+,;=:-]";
    private static final String URL_TRAILING = ".,;:!?)]}'\"";
    private static final String PORT_CONTINUES = "[@A-Za-z0-9_~%$&*+=-]";
    private static final String AUTHORITY_END = "(?!@|:(?![0-9]*+(?!" + PORT_CONTINUES + ")))";
    private static final int[] ABA_WEIGHTS = {3, 7, 1};
    private static final int IBAN_MIN = 15;
    private static final int IBAN_MAX = 34;
    private static final BigInteger NINETY_SEVEN = BigInteger.valueOf(97);

    private static final Map<String, Detector> DETECTORS = Map.ofEntries(
            Map.entry("EMAIL", whole("(?<![." + ATOM_CHARACTERS + "])" + ATOM + "++(?:\\." + ATOM + "++)*+@"
                    + "(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.){1,126}"
                    + "(?:[A-Za-z]{2,63}|xn--[A-Za-z0-9-]{0,57}[A-Za-z0-9])(?![A-Za-z0-9-])")),
            Map.entry("IP_ADDRESS", whole("(?<![A-Za-z0-9.])" + OCTET + "(?:\\." + OCTET + "){3}"
                    + "(?![A-Za-z0-9]|\\.[0-9])")),
            Map.entry("MAC_ADDRESS", whole("(?<![A-Za-z0-9:-])[0-9A-Fa-f]{2}([:-])[0-9A-Fa-f]{2}"
                    + "(?:\\1[0-9A-Fa-f]{2}){4}(?![A-Za-z0-9]|[:-][0-9A-Fa-f])")),
            Map.entry("URL", new Detector(Pattern.compile("(?<![A-Za-z0-9.@/-])(?:https?://(?:" + USER_INFO + "*+@)?"
                    + REG_NAME + "++|www\\." + HOST_LABEL + "(?:\\." + HOST_LABEL + ")++)" + AUTHORITY_END
                    + "(?::[0-9]*+)?(?:[/?#][^\\s<>\"]*)?"), GuardrailPiiDetectors::urlLength)),
            Map.entry("AWS_ACCESS_KEY", whole(BEFORE + "(?:AKIA|ASIA)[A-Z0-9]{16}" + AFTER)),
            Map.entry("CREDIT_DEBIT_CARD_NUMBER", checked(BEFORE_NUMBER + "(?:[0-9]{13,16}"
                    + "|[0-9]{4}([ -])[0-9]{4}\\1[0-9]{4}\\1[0-9]{1,4}|[0-9]{4}([ -])[0-9]{6}\\2[0-9]{5})"
                    + AFTER_NUMBER,
                    GuardrailPiiDetectors::luhn)),
            Map.entry("INTERNATIONAL_BANK_ACCOUNT_NUMBER", new Detector(Pattern.compile(BEFORE + "[A-Z]{2}[0-9]{2}"
                    + "(?:[A-Z0-9]{11,30}|(?: [A-Z0-9]{4}){2,7}(?: [A-Z0-9]{1,3})?)" + AFTER),
                    GuardrailPiiDetectors::ibanLength)),
            Map.entry("US_BANK_ROUTING_NUMBER", checked(BEFORE_NUMBER + "[0-9]{9}" + AFTER_NUMBER,
                    GuardrailPiiDetectors::abaRouting)),
            Map.entry("US_SOCIAL_SECURITY_NUMBER", whole(BEFORE_NUMBER + "[0-9]{3}([ -])[0-9]{2}\\1[0-9]{4}"
                    + AFTER_NUMBER)),
            Map.entry("US_INDIVIDUAL_TAX_IDENTIFICATION_NUMBER", whole(BEFORE_NUMBER + "9[0-9]{2}([ -]?)"
                    + "(?:[78][0-9]\\1[0-9]{4}|[78]\\1[0-9]{5})" + AFTER_NUMBER)),
            Map.entry("CA_SOCIAL_INSURANCE_NUMBER", whole(BEFORE_NUMBER + "[0-9]{3}([ -])[0-9]{3}\\1[0-9]{3}"
                    + AFTER_NUMBER)),
            Map.entry("UK_NATIONAL_HEALTH_SERVICE_NUMBER", whole(BEFORE_NUMBER + "[0-9]{3} [0-9]{3} [0-9]{4}"
                    + AFTER_NUMBER)),
            Map.entry("UK_NATIONAL_INSURANCE_NUMBER", whole(BEFORE + "[A-Z]{2}([ -]?)[0-9]{2}\\1[0-9]{2}\\1[0-9]{2}\\1"
                    + "[A-Z]" + AFTER)),
            Map.entry("VEHICLE_IDENTIFICATION_NUMBER", whole(BEFORE + "[A-HJ-NPR-Z0-9]{17}" + AFTER)));

    private GuardrailPiiDetectors() {
    }

    /** The detector for a {@code GuardrailPiiEntityType} name, or null when Floci does not evaluate that type. */
    static Detector of(String type) {
        return DETECTORS.get(type);
    }

    private static Detector whole(String regex) {
        return new Detector(Pattern.compile(regex), WHOLE);
    }

    /** A candidate whose characters, separators dropped, pass {@code check}. */
    private static Detector checked(String regex, Predicate<String> check) {
        return new Detector(Pattern.compile(regex), candidate -> check.test(compact(candidate))
                ? candidate.length() : -1);
    }

    private static String compact(String candidate) {
        return candidate.replace(" ", "").replace("-", "");
    }

    /** The ISO/IEC 7812-1 (Luhn) check digit of a card number. */
    private static boolean luhn(String digits) {
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            if (i % 2 == 1) {
                digit = digit * 2 > 9 ? digit * 2 - 9 : digit * 2;
            }
            sum += digit;
        }
        return sum % 10 == 0;
    }

    /** The ABA routing number check digit. */
    private static boolean abaRouting(String digits) {
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            sum += (digits.charAt(i) - '0') * ABA_WEIGHTS[i % ABA_WEIGHTS.length];
        }
        return sum % 10 == 0;
    }

    /** The longest prefix, dropping one trailing group at a time, that passes ISO 13616's mod-97 check. */
    private static int ibanLength(String candidate) {
        String iban = candidate;
        while (true) {
            String compact = compact(iban);
            if (compact.length() >= IBAN_MIN && compact.length() <= IBAN_MAX && mod97(compact)) {
                return iban.length();
            }
            int space = iban.lastIndexOf(' ');
            if (space < 0) {
                return -1;
            }
            iban = iban.substring(0, space);
        }
    }

    private static boolean mod97(String iban) {
        String rearranged = iban.substring(4) + iban.substring(0, 4);
        StringBuilder number = new StringBuilder();
        for (int i = 0; i < rearranged.length(); i++) {
            number.append(Character.digit(rearranged.charAt(i), Character.MAX_RADIX));
        }
        return new BigInteger(number.toString()).mod(NINETY_SEVEN).intValue() == 1;
    }

    /** A URL without the sentence punctuation after it; {@code AUTHORITY_END} refuses a host before @ or a non-port. */
    private static int urlLength(String candidate) {
        int end = candidate.length();
        while (end > 0 && URL_TRAILING.indexOf(candidate.charAt(end - 1)) >= 0) {
            end--;
        }
        return end;
    }
}
