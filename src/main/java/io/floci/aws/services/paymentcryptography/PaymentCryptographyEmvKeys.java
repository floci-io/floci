package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.paymentcryptography.crypto.EmvCrypto;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static io.floci.aws.services.paymentcryptography.PaymentCryptographyAttributes.text;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.material;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireAlgorithm;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireMode;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireUsage;

/**
 * The keys of EMV secure messaging, which the EMV MAC and GenerateMacEmvPinChange derive alike: a
 * card's master key from the issuer's, then a session key from the card's.
 */
final class PaymentCryptographyEmvKeys {

    /** The usages a key may have for the MAC of an issuer script. */
    static final List<String> INTEGRITY_USAGES = List.of("TR31_E2_EMV_MKEY_INTEGRITY");

    private PaymentCryptographyEmvKeys() {
    }

    /** How a session key is derived, and the member of the request that diversifies it. */
    enum SessionDerivation {
        COMMON("ApplicationCryptogram"),
        EMV2000("ApplicationTransactionCounter"),
        VISA("ApplicationTransactionCounter");

        final String member;

        SessionDerivation(String member) {
            this.member = member;
        }
    }

    /** Refuses a key that is not an issuer master key of one of the usages. */
    static void requireIssuerKey(PaymentCryptographyKey key, List<String> usages) {
        requireMode(key, "DeriveKey", "derive a card key");
        requireUsage(key, usages, "derive a card key");
        requireAlgorithm(key, "TDES_2KEY", "deriving a card key");
    }

    /** The card's own master key, derived from the issuer's by the option the request names. */
    static byte[] cardMasterKey(JsonNode card, PaymentCryptographyKey issuerKey) {
        try {
            return EmvCrypto.deriveIccMasterKey(material(issuerKey), text(card, "PrimaryAccountNumber"),
                    text(card, "PanSequenceNumber"),
                    "EMV_OPTION_B".equals(text(card, "MajorKeyDerivationMode")));
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    /**
     * The secure messaging session key of a card.
     *
     * @param diversifier the value of the derivation's {@link SessionDerivation#member}
     */
    static byte[] sessionKey(SessionDerivation derivation, JsonNode card, PaymentCryptographyKey issuerKey,
                             byte[] diversifier) {
        byte[] masterKey = cardMasterKey(card, issuerKey);
        return switch (derivation) {
            case COMMON -> EmvCrypto.deriveSecureMessagingKey(masterKey, diversifier);
            case EMV2000 -> EmvCrypto.deriveEmv2000SessionKey(masterKey, diversifier);
            case VISA -> EmvCrypto.deriveVisaSecureMessagingKey(masterKey, diversifier);
        };
    }
}
