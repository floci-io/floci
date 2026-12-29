package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.paymentcryptography.model.KeyAlgorithm;
import software.amazon.awssdk.services.paymentcryptography.model.KeyClass;
import software.amazon.awssdk.services.paymentcryptography.model.KeyModesOfUse;
import software.amazon.awssdk.services.paymentcryptography.model.KeyUsage;
import software.amazon.awssdk.services.paymentcryptographydata.PaymentCryptographyDataClient;
import software.amazon.awssdk.services.paymentcryptographydata.model.DerivationMethodAttributes;
import software.amazon.awssdk.services.paymentcryptographydata.model.EmvCommonAttributes;
import software.amazon.awssdk.services.paymentcryptographydata.model.EmvEncryptionMode;
import software.amazon.awssdk.services.paymentcryptographydata.model.GenerateMacEmvPinChangeResponse;
import software.amazon.awssdk.services.paymentcryptographydata.model.GeneratePinDataResponse;
import software.amazon.awssdk.services.paymentcryptographydata.model.MajorKeyDerivationMode;
import software.amazon.awssdk.services.paymentcryptographydata.model.PinBlockFormatForEmvPinChange;
import software.amazon.awssdk.services.paymentcryptographydata.model.PinBlockFormatForPinData;
import software.amazon.awssdk.services.paymentcryptographydata.model.PinBlockLengthPosition;
import software.amazon.awssdk.services.paymentcryptographydata.model.PinBlockPaddingType;
import software.amazon.awssdk.services.paymentcryptographydata.model.PinData;
import software.amazon.awssdk.services.paymentcryptographydata.model.PinGenerationAttributes;
import software.amazon.awssdk.services.paymentcryptographydata.model.PinVerificationAttributes;
import software.amazon.awssdk.services.paymentcryptographydata.model.TranslationIsoFormats;
import software.amazon.awssdk.services.paymentcryptographydata.model.TranslationPinDataIsoFormat034;
import software.amazon.awssdk.services.paymentcryptographydata.model.ValidationException;
import software.amazon.awssdk.services.paymentcryptographydata.model.VerificationFailedException;
import software.amazon.awssdk.services.paymentcryptographydata.model.VisaPin;
import software.amazon.awssdk.services.paymentcryptographydata.model.VisaPinVerification;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Payment Cryptography PIN operations")
class PaymentCryptographyPinTest {

    /** The account number the PIN belongs to. */
    private static final String PAN = "5081470082639564";

    /** The account field of the account number: its twelve right-most digits without the
     * check digit. It is what a caller that holds the PIN block holds. */
    private static final String ACCOUNT_FIELD = "147008263956";

    /** The index of the verification key the PVV is computed under. */
    private static final int VERIFICATION_KEY_INDEX = 1;

    private static PaymentCryptographyDataClient client;
    private static String pinEncryptionKeyArn;
    private static String visaVerificationKeyArn;

    @BeforeAll
    static void setup() {
        client = TestFixtures.paymentCryptographyDataClient();
        // A PIN block is protected by a PIN encryption key, and the verification value is
        // computed under a Visa PIN verification key, which is a key of its own.
        pinEncryptionKeyArn = createKeyArn(KeyAlgorithm.TDES_2_KEY,
                KeyUsage.TR31_P0_PIN_ENCRYPTION_KEY, m -> m.encrypt(true).decrypt(true));
        visaVerificationKeyArn = createKeyArn(KeyAlgorithm.TDES_2_KEY,
                KeyUsage.TR31_V2_VISA_PIN_VERIFICATION_KEY, m -> m.generate(true).verify(true));
    }

    /**
     * The ARN of a key of the given algorithm, usage and modes of use.
     *
     * <p>Every key this test needs is made the same way, so the request is written once
     * and each key only differs in the attributes it carries.
     *
     * @param algorithm the key's algorithm
     * @param usage the key's usage
     * @param modes the modes of use the key allows
     * @return the ARN of the key that was made
     */
    private static String createKeyArn(KeyAlgorithm algorithm, KeyUsage usage,
                                        Consumer<KeyModesOfUse.Builder> modes) {
        return TestFixtures.paymentCryptographyClient().createKey(r -> r
                .keyAttributes(a -> a
                        .keyAlgorithm(algorithm)
                        .keyClass(KeyClass.SYMMETRIC_KEY)
                        .keyUsage(usage)
                        .keyModesOfUse(modes))
                .exportable(true))
                .key().keyArn();
    }

    @AfterAll
    static void cleanup() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void aPinIsGeneratedAndVerifies() {
        // The service makes a random PIN, so the block and the verification value come from
        // one call: a second call would make another PIN and another value.
        GeneratePinDataResponse generated = client.generatePinData(r -> r
                .encryptionKeyIdentifier(pinEncryptionKeyArn)
                .generationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .generationAttributes(PinGenerationAttributes.builder()
                        .visaPin(VisaPin.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .build())
                        .build()));

        String block = generated.encryptedPinBlock();
        assertThat(block).isNotBlank();
        assertThat(block).hasSize(16);

        PinData pinData = generated.pinData();
        assertThat(pinData.verificationValue()).isNotBlank();
        // The model's PinData is a union, and the discriminator says which of its two
        // members the answer carries: this one carries the verification value.
        assertThat(pinData.type()).isEqualTo(PinData.Type.VERIFICATION_VALUE);

        // The block verifies against the verification value that goes with it.
        client.verifyPinData(r -> r
                .encryptionKeyIdentifier(pinEncryptionKeyArn)
                .verificationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .encryptedPinBlock(block)
                .verificationAttributes(PinVerificationAttributes.builder()
                        .visaPin(VisaPinVerification.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .verificationValue(pinData.verificationValue())
                                .build())
                        .build()));
    }

    @Test
    void aPinThatDoesNotVerifyIsRefused() {
        GeneratePinDataResponse generated = client.generatePinData(r -> r
                .encryptionKeyIdentifier(pinEncryptionKeyArn)
                .generationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .generationAttributes(PinGenerationAttributes.builder()
                        .visaPin(VisaPin.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .build())
                        .build()));
        String block = generated.encryptedPinBlock();
        String value = generated.pinData().verificationValue();
        String invalidValue = PaymentCryptographyValues.withAnotherFirstDigit(value);

        // The verification value is not the one over the PIN, so the verification fails.
        assertThatThrownBy(() -> client.verifyPinData(r -> r
                .encryptionKeyIdentifier(pinEncryptionKeyArn)
                .verificationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .encryptedPinBlock(block)
                .verificationAttributes(PinVerificationAttributes.builder()
                        .visaPin(VisaPinVerification.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .verificationValue(invalidValue)
                                .build())
                        .build())))
                .isInstanceOf(VerificationFailedException.class);
    }

    @Test
    @DisplayName("a PIN block in a format the reference does not verify is refused")
    void aBlockInAFormatTheReferenceDoesNotVerifyIsRefused() {
        // The reference's page for the operation says it supports ISO_Format_0 and
        // ISO_Format_3, so a verification that names the format 4 is refused.
        String aesKeyArn = createKeyArn(KeyAlgorithm.AES_128,
                KeyUsage.TR31_P0_PIN_ENCRYPTION_KEY, m -> m.encrypt(true).decrypt(true));

        String block4 = client.generatePinData(r -> r
                .encryptionKeyIdentifier(aesKeyArn)
                .generationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_4)
                .primaryAccountNumber(PAN)
                .generationAttributes(PinGenerationAttributes.builder()
                        .visaPin(VisaPin.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .build())
                        .build()))
                .encryptedPinBlock();

        assertThatThrownBy(() -> client.verifyPinData(r -> r
                .encryptionKeyIdentifier(aesKeyArn)
                .verificationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_4)
                .primaryAccountNumber(PAN)
                .encryptedPinBlock(block4)
                .verificationAttributes(PinVerificationAttributes.builder()
                        .visaPin(VisaPinVerification.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .verificationValue("1234")
                                .build())
                        .build())))
                .isInstanceOf(ValidationException.class);
    }

    @Test
    void aPinBlockTranslatesFromTheAesFormatToTheTdesOne() {
        String aesKeyArn = createKeyArn(KeyAlgorithm.AES_128,
                KeyUsage.TR31_P0_PIN_ENCRYPTION_KEY, m -> m.encrypt(true).decrypt(true));

        String block4 = client.generatePinData(r -> r
                .encryptionKeyIdentifier(aesKeyArn)
                .generationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_4)
                .primaryAccountNumber(PAN)
                .generationAttributes(PinGenerationAttributes.builder()
                        .visaPin(VisaPin.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .build())
                        .build()))
                .encryptedPinBlock();

        assertThat(block4).hasSize(32);

        String block0 = client.translatePinData(r -> r
                .encryptedPinBlock(block4)
                .incomingKeyIdentifier(aesKeyArn)
                .outgoingKeyIdentifier(pinEncryptionKeyArn)
                .incomingTranslationAttributes(TranslationIsoFormats.builder()
                        .isoFormat4(TranslationPinDataIsoFormat034.builder()
                                .primaryAccountNumber(PAN)
                                .build())
                        .build())
                .outgoingTranslationAttributes(TranslationIsoFormats.builder()
                        .isoFormat0(TranslationPinDataIsoFormat034.builder()
                                .primaryAccountNumber(PAN)
                                .build())
                        .build()))
                .pinBlock();

        assertThat(block0).isNotBlank();
        assertThat(block0).hasSize(16);
    }

    @Test
    @DisplayName("a PIN block bound to the account field translates")
    void aPinBlockBoundToTheAccountFieldTranslates() {
        // The account field is the twelve right-most digits of the account number without
        // its check digit, and a caller that holds the PIN block holds the field: the
        // translation attributes carry it, and the service reads it as the field.
        String outgoingKeyArn = createKeyArn(KeyAlgorithm.TDES_2_KEY,
                KeyUsage.TR31_P0_PIN_ENCRYPTION_KEY, m -> m.encrypt(true).decrypt(true));

        // The block the acquirer sends is bound to the account field of the account number.
        GeneratePinDataResponse generated = client.generatePinData(r -> r
                .encryptionKeyIdentifier(pinEncryptionKeyArn)
                .generationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .generationAttributes(PinGenerationAttributes.builder()
                        .visaPin(VisaPin.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .build())
                        .build()));
        String block0 = generated.encryptedPinBlock();
        String value = generated.pinData().verificationValue();

        String translated = client.translatePinData(r -> r
                .encryptedPinBlock(block0)
                .incomingKeyIdentifier(pinEncryptionKeyArn)
                .outgoingKeyIdentifier(outgoingKeyArn)
                .incomingTranslationAttributes(TranslationIsoFormats.builder()
                        .isoFormat0(TranslationPinDataIsoFormat034.builder()
                                .primaryAccountNumber(ACCOUNT_FIELD)
                                .build())
                        .build())
                .outgoingTranslationAttributes(TranslationIsoFormats.builder()
                        .isoFormat0(TranslationPinDataIsoFormat034.builder()
                                .primaryAccountNumber(ACCOUNT_FIELD)
                                .build())
                        .build()))
                .pinBlock();

        assertThat(translated).isNotBlank();
        assertThat(translated).hasSize(16);

        // The translated block still verifies against the verification value that goes
        // with it: the PIN survived the translation, bound to the same account.
        client.verifyPinData(r -> r
                .encryptionKeyIdentifier(outgoingKeyArn)
                .verificationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .encryptedPinBlock(translated)
                .verificationAttributes(PinVerificationAttributes.builder()
                        .visaPin(VisaPinVerification.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .verificationValue(value)
                                .build())
                        .build()));
    }

    @Test
    @DisplayName("an EMV PIN change answers the enciphered PIN block and the script MAC")
    void anEmvPinChangeAnswersTheBlockAndTheMac() {
        String integrityKeyArn = createKeyArn(KeyAlgorithm.TDES_2_KEY,
                KeyUsage.TR31_E2_EMV_MKEY_INTEGRITY, m -> m.deriveKey(true));
        String confidentialityKeyArn = createKeyArn(KeyAlgorithm.TDES_2_KEY,
                KeyUsage.TR31_E1_EMV_MKEY_CONFIDENTIALITY, m -> m.deriveKey(true));
        String newBlock = client.generatePinData(r -> r
                .encryptionKeyIdentifier(pinEncryptionKeyArn)
                .generationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .generationAttributes(PinGenerationAttributes.builder()
                        .visaPin(VisaPin.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .build())
                        .build()))
                .encryptedPinBlock();

        GenerateMacEmvPinChangeResponse changed = client.generateMacEmvPinChange(r -> r
                .newPinPekIdentifier(pinEncryptionKeyArn)
                .newEncryptedPinBlock(newBlock)
                .pinBlockFormat(PinBlockFormatForEmvPinChange.ISO_FORMAT_0)
                .secureMessagingIntegrityKeyIdentifier(integrityKeyArn)
                .secureMessagingConfidentialityKeyIdentifier(confidentialityKeyArn)
                .messageData("00A4040008A000000004101080D80500000001010A04000000000000")
                .derivationMethodAttributes(DerivationMethodAttributes.builder()
                        .emvCommon(EmvCommonAttributes.builder()
                                .majorKeyDerivationMode(MajorKeyDerivationMode.EMV_OPTION_A)
                                .primaryAccountNumber(PAN)
                                .panSequenceNumber("00")
                                .applicationCryptogram("1234567890123457")
                                .mode(EmvEncryptionMode.CBC)
                                .pinBlockPaddingType(PinBlockPaddingType.NO_PADDING)
                                .pinBlockLengthPosition(PinBlockLengthPosition.NONE)
                                .build())
                        .build()));

        assertThat(changed.encryptedPinBlock()).hasSize(16).isNotEqualTo(newBlock);
        assertThat(changed.mac()).hasSize(16);
        assertThat(changed.newPinPekArn()).isEqualTo(pinEncryptionKeyArn);
        assertThat(changed.secureMessagingIntegrityKeyArn()).isEqualTo(integrityKeyArn);
        assertThat(changed.secureMessagingConfidentialityKeyArn()).isEqualTo(confidentialityKeyArn);
    }

    @Test
    void aKeyThatMayNotEncryptIsRefused() {
        String readOnlyKeyArn = createKeyArn(KeyAlgorithm.TDES_2_KEY,
                KeyUsage.TR31_P0_PIN_ENCRYPTION_KEY, m -> m.decrypt(true));

        assertThatThrownBy(() -> client.generatePinData(r -> r
                .encryptionKeyIdentifier(readOnlyKeyArn)
                .generationKeyIdentifier(visaVerificationKeyArn)
                .pinBlockFormat(PinBlockFormatForPinData.ISO_FORMAT_0)
                .primaryAccountNumber(PAN)
                .generationAttributes(PinGenerationAttributes.builder()
                        .visaPin(VisaPin.builder()
                                .pinVerificationKeyIndex(VERIFICATION_KEY_INDEX)
                                .build())
                        .build())))
                .isInstanceOf(ValidationException.class);
    }
}
