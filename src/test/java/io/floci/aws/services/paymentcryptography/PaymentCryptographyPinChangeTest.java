package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.paymentcryptography.crypto.Bytes;
import io.floci.aws.services.paymentcryptography.crypto.Ciphers;
import io.floci.aws.services.paymentcryptography.crypto.EmvCrypto;
import io.floci.aws.services.paymentcryptography.crypto.PinBlockFormat;
import io.floci.aws.services.paymentcryptography.crypto.PinCrypto;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import static io.floci.aws.services.paymentcryptography.PaymentCryptographyCrypto.fromHex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The EMV PIN change. The keys, the card and the enciphered blocks are the HSM vectors pyemv
 * publishes for the Visa, Mastercard and Common Core Definitions issuer scripts.
 */
class PaymentCryptographyPinChangeTest {

    private static final String REGION = "us-east-1";
    private static final String PAN = "1234567890123456";
    private static final String PSN = "01";
    private static final String ATC = "FFFF";
    private static final String CRYPTOGRAM = "ABCDEF1234567890";
    private static final String SMI = "0123456789ABCDEFFEDCBA9876543210";
    private static final String SMC = "11111111111111112222222222222222";
    private static final String AC = "FEDCBA98765432100123456789ABCDEF";
    private static final String MESSAGE = "00A4040008A000000004101080D80500000001010A04000000000000";

    private PaymentCryptographyService service;
    private PaymentCryptographyPinOperations operations;
    private PaymentCryptographyKey pek;
    private PaymentCryptographyKey integrityKey;
    private PaymentCryptographyKey confidentialityKey;
    private PaymentCryptographyKey cryptogramKey;

    @BeforeEach
    void setUp() {
        service = new PaymentCryptographyService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"));
        operations = new PaymentCryptographyPinOperations(service);
        pek = key("TDES_2KEY", "TR31_P0_PIN_ENCRYPTION_KEY", "Decrypt", "00112233445566778899AABBCCDDEEFF");
        integrityKey = key("TDES_2KEY", "TR31_E2_EMV_MKEY_INTEGRITY", "DeriveKey", SMI);
        confidentialityKey = key("TDES_2KEY", "TR31_E1_EMV_MKEY_CONFIDENTIALITY", "DeriveKey", SMC);
        cryptogramKey = key("TDES_2KEY", "TR31_E0_EMV_MKEY_APP_CRYPTOGRAMS", "DeriveKey", AC);
    }

    @Test
    void visaSendsTheLengthAndThePaddingWithTheBlock() {
        Map<String, Object> answer = change("Visa", visaCard());

        assertEquals("D421231A6FD2F0FAEE671384F0D3A7B9", answer.get("EncryptedPinBlock"));
        assertMac(answer, EmvCrypto.deriveVisaSecureMessagingKey(cardIntegrityKey(), fromHex(ATC)));
        assertEquals(Map.of("AuthorizationRequestKeyArn", cryptogramKey.getArn(),
                "AuthorizationRequestKeyCheckValue", cryptogramKey.getKeyCheckValue()),
                answer.get("VisaAmexDerivationOutputs"));
    }

    @Test
    void theCurrentPinGoesIntoTheVisaBlock() {
        ObjectNode card = visaCard();
        ObjectNode current = card.putObject("CurrentPinAttributes");
        current.put("CurrentPinPekIdentifier", pek.getArn());
        current.put("CurrentEncryptedPinBlock", block(PinBlockFormat.ISO_FORMAT_0, "8888"));

        Map<String, Object> answer = change("Visa", card);

        assertEquals("C29371CC36BA70C1EE671384F0D3A7B9", answer.get("EncryptedPinBlock"));
        assertEquals(Map.of("AuthorizationRequestKeyArn", cryptogramKey.getArn(),
                "AuthorizationRequestKeyCheckValue", cryptogramKey.getKeyCheckValue(),
                "CurrentPinPekArn", pek.getArn(),
                "CurrentPinPekKeyCheckValue", pek.getKeyCheckValue()),
                answer.get("VisaAmexDerivationOutputs"));
    }

    @Test
    void amexSendsTheVisaBlockAlone() {
        Map<String, Object> answer = change("Amex", visaCard());

        byte[] sessionKey = EmvCrypto.deriveVisaSecureMessagingKey(
                EmvCrypto.deriveIccMasterKey(fromHex(SMC), PAN, PSN), fromHex(ATC));
        assertArrayEquals(fromHex("049999FFC4B001F1"),
                Ciphers.tdesEcbDecrypt(fromHex((String) answer.get("EncryptedPinBlock")), sessionKey));
        assertMac(answer, EmvCrypto.deriveVisaSecureMessagingKey(cardIntegrityKey(), fromHex(ATC)));
        assertTrue(answer.containsKey("VisaAmexDerivationOutputs"));
    }

    @Test
    void mastercardSendsTheBlockWithoutPadding() {
        ObjectNode card = card();
        card.put("ApplicationCryptogram", CRYPTOGRAM);

        Map<String, Object> answer = change("Mastercard", card);

        assertEquals("28367E05DE3381C2", answer.get("EncryptedPinBlock"));
        assertMac(answer, EmvCrypto.deriveSecureMessagingKey(cardIntegrityKey(), fromHex(CRYPTOGRAM)));
        assertFalse(answer.containsKey("VisaAmexDerivationOutputs"));
        assertEquals(pek.getArn(), answer.get("NewPinPekArn"));
        assertEquals(pek.getKeyCheckValue(), answer.get("NewPinPekKeyCheckValue"));
        assertEquals(integrityKey.getArn(), answer.get("SecureMessagingIntegrityKeyArn"));
        assertEquals(confidentialityKey.getArn(), answer.get("SecureMessagingConfidentialityKeyArn"));
    }

    @ParameterizedTest
    @CsvSource({
            "CBC, NO_PADDING, NONE, 28367E05DE3381C2",
            "CBC, ISO_IEC_7816_4, NONE, 28367E05DE3381C29D30A6055A8DEB86"})
    void emvCommonFollowsTheRequest(String mode, String padding, String length, String encrypted) {
        assertEquals(encrypted, change("EmvCommon", emvCommonCard(mode, padding, length))
                .get("EncryptedPinBlock"));
    }

    @Test
    void aLengthBeforeTheBlockNeedsPadding() {
        assertEquals(32, ((String) change("EmvCommon",
                emvCommonCard("ECB", "ISO_IEC_7816_4", "FRONT_OF_PIN_BLOCK")).get("EncryptedPinBlock")).length());
        assertRefused("PinBlockPaddingType", () -> change("EmvCommon",
                emvCommonCard("ECB", "NO_PADDING", "FRONT_OF_PIN_BLOCK")));
    }

    @Test
    void emv2000DerivesItsKeysFromTheTree() {
        ObjectNode card = card();
        card.put("ApplicationTransactionCounter", ATC);

        Map<String, Object> answer = change("Emv2000", card);

        byte[] sessionKey = EmvCrypto.deriveEmv2000SessionKey(
                EmvCrypto.deriveIccMasterKey(fromHex(SMC), PAN, PSN), fromHex(ATC));
        assertArrayEquals(fromHex("249999FFFFFFFFFF"),
                Ciphers.tdesEcbDecrypt(fromHex((String) answer.get("EncryptedPinBlock")), sessionKey));
        assertMac(answer, EmvCrypto.deriveEmv2000SessionKey(cardIntegrityKey(), fromHex(ATC)));
    }

    @ParameterizedTest
    @EnumSource(value = PinBlockFormat.class, names = {"ISO_FORMAT_0", "ISO_FORMAT_1", "ISO_FORMAT_3"})
    void theNewPinIsReadFromEveryFormatTheModelNames(PinBlockFormat format) {
        assertEquals("D421231A6FD2F0FAEE671384F0D3A7B9",
                change("Visa", visaCard(), format, block(format, "9999")).get("EncryptedPinBlock"));
    }

    @Test
    void aBlockThatCarriesNoPinIsRefused() {
        assertRefused("Pin block provided is invalid", () -> change("Visa", visaCard(),
                PinBlockFormat.ISO_FORMAT_0, "0000000000000000"));
    }

    @Test
    void theKeysAreTheOnesTheGuideAllows() {
        PaymentCryptographyKey unrestricted = key("TDES_2KEY", "TR31_E1_EMV_MKEY_CONFIDENTIALITY",
                "NoRestrictions", SMC);
        PaymentCryptographyKey allowed = confidentialityKey;

        confidentialityKey = unrestricted;
        assertRefused("DeriveKey", () -> change("Visa", visaCard()));
        confidentialityKey = integrityKey;
        assertRefused("TR31_E1_EMV_MKEY_CONFIDENTIALITY", () -> change("Visa", visaCard()));

        confidentialityKey = allowed;
        integrityKey = key("TDES_2KEY", "TR31_E2_EMV_MKEY_INTEGRITY", "NoRestrictions", SMI);
        assertEquals("D421231A6FD2F0FAEE671384F0D3A7B9",
                change("Visa", visaCard()).get("EncryptedPinBlock"));
    }

    private Map<String, Object> change(String method, ObjectNode card) {
        return change(method, card, PinBlockFormat.ISO_FORMAT_0, block(PinBlockFormat.ISO_FORMAT_0, "9999"));
    }

    private Map<String, Object> change(String method, ObjectNode card, PinBlockFormat format,
                                       String newBlock) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        request.put("NewPinPekIdentifier", pek.getArn());
        request.put("NewEncryptedPinBlock", newBlock);
        request.put("PinBlockFormat", format.name());
        request.put("SecureMessagingIntegrityKeyIdentifier", integrityKey.getArn());
        request.put("SecureMessagingConfidentialityKeyIdentifier", confidentialityKey.getArn());
        request.put("MessageData", MESSAGE);
        request.putObject("DerivationMethodAttributes").set(method, card);
        return operations.generateMacEmvPinChange(request, REGION);
    }

    private static ObjectNode card() {
        ObjectNode card = JacksonConfig.jsonMapper().createObjectNode();
        card.put("MajorKeyDerivationMode", "EMV_OPTION_A");
        card.put("PrimaryAccountNumber", PAN);
        card.put("PanSequenceNumber", PSN);
        return card;
    }

    private ObjectNode visaCard() {
        ObjectNode card = card();
        card.put("ApplicationTransactionCounter", ATC);
        card.put("AuthorizationRequestKeyIdentifier", cryptogramKey.getArn());
        return card;
    }

    private static ObjectNode emvCommonCard(String mode, String padding, String length) {
        ObjectNode card = card();
        card.put("ApplicationCryptogram", CRYPTOGRAM);
        card.put("Mode", mode);
        card.put("PinBlockPaddingType", padding);
        card.put("PinBlockLengthPosition", length);
        return card;
    }

    private String block(PinBlockFormat format, String pin) {
        return PinCrypto.encipherPinBlock(format, pin, PAN, fromHex(pek.getKeyMaterialHex()), new Random(1));
    }

    private static byte[] cardIntegrityKey() {
        return EmvCrypto.deriveIccMasterKey(fromHex(SMI), PAN, PSN);
    }

    /** The MAC covers the message data followed by the enciphered block. */
    private static void assertMac(Map<String, Object> answer, byte[] sessionKey) {
        byte[] script = Bytes.concat(fromHex(MESSAGE), fromHex((String) answer.get("EncryptedPinBlock")));
        assertEquals(HexFormat.of().withUpperCase().formatHex(
                EmvCrypto.retailMac(sessionKey, script, EmvCrypto.Padding.METHOD2)), answer.get("Mac"));
    }

    private static void assertRefused(String message, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private PaymentCryptographyKey key(String algorithm, String usage, String mode, String material) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", algorithm);
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", usage);
        PaymentCryptographyKey key = service.createKey(REGION, attributes,
                Map.of(mode, Boolean.TRUE), true, true, Map.of());
        key.setKeyMaterialHex(material);
        return key;
    }
}
