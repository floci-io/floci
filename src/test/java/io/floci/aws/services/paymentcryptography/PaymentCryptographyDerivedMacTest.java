package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static io.floci.aws.services.paymentcryptography.PaymentCryptographyTestFixtures.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The MACs computed under a key the request derives: the DUKPT CMAC and the EMV MAC.
 *
 * <p>The EMV values are the HSM vectors pyemv publishes for issuer scripts. The Triple DES CMACs
 * are the ones the openemv DUKPT library holds for the X9.24-1 initial sequence. The AES ones were
 * computed apart from this code, by a derivation checked against the X9.24-3 supplement.
 */
class PaymentCryptographyDerivedMacTest {

    private static final String REGION = "us-east-1";
    private static final String DUKPT_USAGE = "TR31_B0_BASE_DERIVATION_KEY";
    private static final String EMV_USAGE = "TR31_E2_EMV_MKEY_INTEGRITY";
    private static final String TDES_KEY = "0123456789ABCDEFFEDCBA9876543210";
    private static final String AES_KEY = "FEDCBA9876543210F1F1F1F1F1F1F1F1";
    private static final String TDES_KSN = "FFFF9876543210E00001";
    private static final String AES_KSN = "123456789012345600000001";
    private static final String DATA = HexFormat.of()
            .formatHex("4012345678909D987".getBytes(StandardCharsets.US_ASCII));

    private static final String CRYPTOGRAM = "ABCDEF1234567890";
    private static final String COUNTER = "FFFF";
    /** An issuer script command with no data. */
    private static final String SCRIPT = "8424000008";

    private PaymentCryptographyService service;
    private PaymentCryptographyCryptoHandler handler;

    @BeforeEach
    void setUp() {
        service = new PaymentCryptographyService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"));
        handler = new PaymentCryptographyCryptoHandler(service);
    }

    // ---- DukptCmac -----------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"REQUEST, 211003F1D5B79DD7", "RESPONSE, 82CC2B9B9EC710A6"})
    void aTripleDesDukptCmacIsMadeAndVerified(String variant, String mac) {
        PaymentCryptographyKey key = key("TDES_2KEY", DUKPT_USAGE, TDES_KEY);
        ObjectNode attributes = dukpt(TDES_KSN, variant, null);

        assertEquals(mac, generate(key, attributes, DATA, null));
        verify(key, attributes, DATA, mac, 16);
    }

    @ParameterizedTest
    @CsvSource({
            "AES_128, REQUEST, AES_128, A2EB5C1C35809E58404E873C3C411E31",
            "AES_128, RESPONSE, AES_128, DD4E1895FD9BF53D8DAF25568ABF551D",
            "AES_128, BIDIRECTIONAL, AES_128, E2ECE7C47644929CA1F7540F777406C7",
            "AES_128, REQUEST, TDES_2KEY, 44992DECE189AEDB",
            "AES_128, REQUEST, TDES_3KEY, 462098CBD28A4CFF",
            "AES_192, RESPONSE, AES_192, 02B8679775A5D5624582E2D2F22AA3E9",
            "AES_256, REQUEST, AES_128, C94CF5495EEC750788C26C29E3BF2E3E",
            "AES_256, BIDIRECTIONAL, AES_256, 50388E8F28FB15B294FD3AA841B526AF"
    })
    void anAesDukptCmacIsMadeAndVerified(String algorithm, String variant, String type, String mac) {
        PaymentCryptographyKey key = aesKey(algorithm);
        ObjectNode attributes = dukpt(AES_KSN, variant, type);

        assertEquals(mac, generate(key, attributes, DATA, null));
        verify(key, attributes, DATA, mac, null);
        assertEquals(mac.substring(0, 8), generate(key, attributes, DATA, 8));
    }

    @Test
    void aDukptCmacThatNamesNoTypeDerivesTheTypeOfItsKey() {
        assertEquals("50388E8F28FB15B294FD3AA841B526AF",
                generate(aesKey("AES_256"), dukpt(AES_KSN, "BIDIRECTIONAL", null), DATA, null));
    }

    @ParameterizedTest
    @CsvSource({
            "TDES_2KEY, FFFF9876543210E00001, BIDIRECTIONAL, TDES_2KEY, needs an AES base derivation key",
            "TDES_2KEY, FFFF9876543210E00001, REQUEST, AES_128, is stronger than",
            "AES_128, 123456789012345600000001, REQUEST, AES_256, is stronger than",
            "AES_128, FFFF9876543210E00001, REQUEST, AES_128, must be 24 hex characters",
            "AES_128, 123456789012345600000000, REQUEST, AES_128, counter must be non-zero",
            "TDES_2KEY, 123456789012345600000001, REQUEST, TDES_2KEY, at most 20 hex characters"
    })
    void aDukptCmacTheKeyCannotDeriveIsRefused(String algorithm, String ksn, String variant, String type,
                                               String message) {
        PaymentCryptographyKey key = "TDES_2KEY".equals(algorithm)
                ? key(algorithm, DUKPT_USAGE, TDES_KEY) : aesKey(algorithm);

        assertRefused(message, () -> generate(key, dukpt(ksn, variant, type), DATA, null));
    }

    @Test
    void aThreeKeyBaseDerivationKeyIsRefused() {
        PaymentCryptographyKey key = key("TDES_3KEY", DUKPT_USAGE, TDES_KEY + "0011223344556677");

        assertRefused("not supported", () -> generate(key, dukpt(TDES_KSN, "REQUEST", "TDES_3KEY"), DATA, null));
        assertRefused("BDK must be", () -> generate(key, dukpt(TDES_KSN, "REQUEST", "TDES_2KEY"), DATA, null));
    }

    @Test
    void aDukptCmacUnderAKeyOfAnotherUsageIsRefused() {
        PaymentCryptographyKey key = key("TDES_2KEY", EMV_USAGE, TDES_KEY);

        assertRefused(DUKPT_USAGE, () -> generate(key, dukpt(TDES_KSN, "REQUEST", null), DATA, null));
    }

    // ---- EmvMac --------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({
            "EMV_COMMON_SESSION_KEY, ApplicationCryptogram, ABCDEF1234567890, 8424000008, CF323F09A0F6AB9E",
            "MASTERCARD_SESSION_KEY, ApplicationCryptogram, ABCDEF1234567890, "
                    + "842400021028367E05DE3381C2, 8C4D10091A093B5B",
            "VISA, ApplicationTransactionCounter, FFFF, "
                    + "8424000210D421231A6FD2F0FAEE671384F0D3A7B9, F67E37E67B06AB99",
            "AMEX, ApplicationTransactionCounter, FFFF, "
                    + "8424000210D421231A6FD2F0FAEE671384F0D3A7B9, F67E37E67B06AB99"
    })
    void anEmvMacIsMadeAndVerified(String mode, String member, String value, String script, String mac) {
        PaymentCryptographyKey key = emvKey();
        ObjectNode attributes = emv(mode, member, value);

        assertEquals(mac, generate(key, attributes, script, null));
        verify(key, attributes, script, mac, 8);
    }

    @Test
    void theEmv2000MacIsTheOneUnderTheTreeKey() {
        PaymentCryptographyKey key = emvKey();
        ObjectNode attributes = emv("EMV2000", "ApplicationTransactionCounter", COUNTER);

        assertEquals("9F81CF6D7C5C7176", generate(key, attributes, SCRIPT, null));
    }

    @Test
    void anEmvScriptOfWholeBlocksIsPaddedByAnotherBlock() {
        ObjectNode attributes = emv("EMV_COMMON_SESSION_KEY", "ApplicationCryptogram", CRYPTOGRAM);

        assertEquals("C2BFB1473788DD82", generate(emvKey(), attributes, "8424000008800000", null));
    }

    @ParameterizedTest
    @CsvSource({"DukptCmac, DukptKeyVariant", "EmvMac, MajorKeyDerivationMode"})
    void aDerivationThatIsMissingOrUnknownIsRefused(String variant, String member) {
        boolean dukpt = "DukptCmac".equals(variant);
        PaymentCryptographyKey key = dukpt ? key("TDES_2KEY", DUKPT_USAGE, TDES_KEY) : emvKey();
        ObjectNode attributes = dukpt ? dukpt(TDES_KSN, "REQUEST", null)
                : emv("EMV_COMMON_SESSION_KEY", "ApplicationCryptogram", CRYPTOGRAM);
        ObjectNode members = (ObjectNode) attributes.get(variant);

        members.put(member, "OTHER");
        assertRefused("enum value set", () -> generate(key, attributes, SCRIPT, null));
        members.remove(member);
        assertRefused("must not be null", () -> generate(key, attributes, SCRIPT, null));
    }

    @Test
    void theLengthOfAnEmvMacIsANumberOfBytes() {
        PaymentCryptographyKey key = emvKey();
        ObjectNode attributes = emv("EMV_COMMON_SESSION_KEY", "ApplicationCryptogram", CRYPTOGRAM);

        assertEquals("CF323F09", generate(key, attributes, SCRIPT, 4));
        assertEquals("CF323F09A0F6AB9E", generate(key, attributes, SCRIPT, 8));
        verify(key, attributes, SCRIPT, "CF323F09", 4);
        assertRefused("4 or 8 bytes", () -> generate(key, attributes, SCRIPT, 16));
        assertRefused("4 or 8 bytes", () -> verify(key, attributes, SCRIPT, "CF323F09A0", null));
        assertRefused("does not match", () -> verify(key, attributes, SCRIPT, "CF323F09", 8));
    }

    @Test
    void anotherEmvMacDoesNotVerify() {
        ObjectNode attributes = emv("EMV_COMMON_SESSION_KEY", "ApplicationCryptogram", CRYPTOGRAM);
        PaymentCryptographyKey key = emvKey();

        AwsException refused = assertThrows(AwsException.class,
                () -> verify(key, attributes, SCRIPT, "CF323F09A0F6AB9F", null));

        assertEquals("VerificationFailedException", refused.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({
            "EMV_COMMON_SESSION_KEY, ApplicationTransactionCounter, FFFF, must specify ApplicationCryptogram",
            "VISA, ApplicationCryptogram, ABCDEF1234567890, must specify ApplicationTransactionCounter",
            "UNION_PAY, ApplicationTransactionCounter, FFFF, UNION_PAY"
    })
    void anEmvSessionKeyThatCannotBeDerivedIsRefused(String mode, String member, String value, String message) {
        PaymentCryptographyKey key = emvKey();

        assertRefused(message, () -> generate(key, emv(mode, member, value), SCRIPT, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TR31_E0_EMV_MKEY_APP_CRYPTOGRAMS", "TR31_E1_EMV_MKEY_CONFIDENTIALITY"})
    void anEmvMacUnderAKeyOfAnotherUsageIsRefused(String usage) {
        PaymentCryptographyKey key = key("TDES_2KEY", usage, TDES_KEY);

        assertRefused(EMV_USAGE, () -> generate(key,
                emv("EMV_COMMON_SESSION_KEY", "ApplicationCryptogram", CRYPTOGRAM), SCRIPT, null));
    }

    // ---- the parts -----------------------------------------------------------

    private PaymentCryptographyKey emvKey() {
        return key("TDES_2KEY", EMV_USAGE, TDES_KEY);
    }

    private PaymentCryptographyKey aesKey(String algorithm) {
        int digits = PaymentCryptographyKeyAlgorithm.valueOf(algorithm).bytes() * 2;
        return key(algorithm, DUKPT_USAGE, (AES_KEY + AES_KEY).substring(0, digits));
    }

    private PaymentCryptographyKey key(String algorithm, String usage, String material) {
        PaymentCryptographyKey key =
                PaymentCryptographyTestFixtures.createKey(service, algorithm, usage, "DeriveKey");
        key.setKeyMaterialHex(material);
        return key;
    }

    private static ObjectNode dukpt(String ksn, String variant, String type) {
        ObjectNode attributes = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode dukpt = attributes.putObject("DukptCmac");
        dukpt.put("KeySerialNumber", ksn);
        dukpt.put("DukptKeyVariant", variant);
        if (type != null) {
            dukpt.put("DukptDerivationType", type);
        }
        return attributes;
    }

    private static ObjectNode emv(String mode, String member, String value) {
        ObjectNode attributes = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode emv = attributes.putObject("EmvMac");
        emv.put("MajorKeyDerivationMode", "EMV_OPTION_A");
        emv.put("PrimaryAccountNumber", "1234567890123456");
        emv.put("PanSequenceNumber", "01");
        emv.put("SessionKeyDerivationMode", mode);
        emv.putObject("SessionKeyDerivationValue").put(member, value);
        return attributes;
    }

    private String generate(PaymentCryptographyKey key, ObjectNode attributes, String message, Integer length) {
        ObjectNode request = request(key, message, length);
        request.set("GenerationAttributes", attributes);
        return (String) handler.generateMac(request, REGION).get("Mac");
    }

    private void verify(PaymentCryptographyKey key, ObjectNode attributes, String message, String mac,
                        Integer length) {
        ObjectNode request = request(key, message, length);
        request.set("VerificationAttributes", attributes);
        request.put("Mac", mac);
        assertEquals(key.getArn(), handler.verifyMac(request, REGION).get("KeyArn"));
    }

    private static ObjectNode request(PaymentCryptographyKey key, String message, Integer length) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        request.put("KeyIdentifier", key.getArn());
        request.put("MessageData", message);
        if (length != null) {
            request.put("MacLength", length);
        }
        return request;
    }
}
