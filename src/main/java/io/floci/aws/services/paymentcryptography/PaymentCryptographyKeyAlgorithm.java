package io.floci.aws.services.paymentcryptography;

import java.util.List;
import java.util.stream.Stream;

/**
 * The key algorithms this service makes, with each one's key length.
 *
 * <p>The length is what tells the two families apart: a TDES key is 16 or 24 bytes and an
 * AES key is 16, 24 or 32 bytes. The PIN block formats need the family, because a format 0
 * or 3 block is a TDES block and a format 4 block is an AES one.
 *
 * <p>A real enum rather than a list of names, so the service, the check value and the
 * operations all read the same definition.
 */
enum PaymentCryptographyKeyAlgorithm {

    TDES_2KEY(16, false, false, false),
    TDES_3KEY(24, false, false, false),
    AES_128(16, true, false, false),
    AES_192(24, true, false, false),
    AES_256(32, true, false, false),
    /**
     * A keyed hash key of SHA-224.
     *
     * <p>The reference names these four algorithms for the hash based message
     * authentication code, and the hash a key carries is fixed at its creation, so the
     * algorithm is the hash. The length is the length of the hash's own output.
     */
    HMAC_SHA224(28, false, false, false, "SHA-224"),
    /** A keyed hash key of SHA-256. */
    HMAC_SHA256(32, false, false, false, "SHA-256"),
    /** A keyed hash key of SHA-384. */
    HMAC_SHA384(48, false, false, false, "SHA-384"),
    /** A keyed hash key of SHA-512. */
    HMAC_SHA512(64, false, false, false, "SHA-512"),
    /**
     * An EC key agreement key on NIST P-256, the curve the cardholder-device flow uses.
     * The length is the size of the curve, not of a key block.
     */
    ECC_NIST_P256(32, false, true, false),
    /** An EC key agreement key on NIST P-384. */
    ECC_NIST_P384(48, false, true, false),
    /** An EC key agreement key on NIST P-521. */
    ECC_NIST_P521(66, false, true, false),
    /**
     * An RSA key pair with a 2048-bit modulus.
     *
     * <p>A TR-34 exchange needs one: the authority that certifies the signing key is an RSA
     * certificate.
     */
    RSA_2048(256, false, false, true),
    /** An RSA key pair with a 3072-bit modulus. */
    RSA_3072(384, false, false, true),
    /** An RSA key pair with a 4096-bit modulus. */
    RSA_4096(512, false, false, true);

    /** How many bytes of material the key holds. */
    final int bytes;

    /** Whether the key is an AES key rather than a TDES one. */
    final boolean aes;

    /** Whether the key is an EC key, which has a key pair rather than key material. */
    final boolean ecc;

    /** Whether the key is an RSA key, which has a key pair and no symmetric material. */
    final boolean rsa;

    /** The hash the key carries, for a keyed hash key, and null for the others. */
    final String hash;

    PaymentCryptographyKeyAlgorithm(int bytes, boolean aes, boolean ecc, boolean rsa) {
        this(bytes, aes, ecc, rsa, null);
    }

    PaymentCryptographyKeyAlgorithm(int bytes, boolean aes, boolean ecc, boolean rsa, String hash) {
        this.bytes = bytes;
        this.aes = aes;
        this.ecc = ecc;
        this.rsa = rsa;
        this.hash = hash;
    }

    /**
     * Whether the key is a keyed hash key, whose algorithm is the hash it carries.
     *
     * @return whether the key is a keyed hash key
     */
    boolean hmac() {
        return hash != null;
    }

    /** Whether the key holds material a symmetric cipher can use. */
    boolean symmetric() {
        return !ecc && !rsa;
    }

    /**
     * The kind of check value a key of this algorithm carries.
     *
     * <p>An AES key's check value is a CMAC, and a TDES key's is the ANSI X9.24 one. An
     * asymmetric key has no material a check value could be computed from, so it reports the
     * fixed placeholder and the same kind as a TDES key.
     *
     * <p>The service and the request that asks for a key agree on this, so a request is
     * never refused for a kind the service would have answered with.
     */
    String checkValueAlgorithm() {
        if (hmac()) {
            // The reference's model names the hash as a kind of check value, so the value of
            // a keyed hash key is computed with the hash the key carries.
            return "HMAC";
        }
        return aes ? "CMAC" : "ANSI_X9_24";
    }

    /** The generated key length in bytes. */
    int bytes() {
        return bytes;
    }

    /** Whether the key is an AES key rather than a TDES one. */
    boolean isAes() {
        return aes;
    }

    /**
     * Whether the key is a Triple DES key rather than an AES one.
     *
     * <p>A symmetric key is an AES one or a Triple DES one, so the family follows from the
     * two. A keyed hash key is neither: the hash is what runs under it.
     */
    boolean isTdes() {
        return symmetric() && !aes && !hmac();
    }

    /** Whether the key is an EC key, which has a key pair rather than key material. */
    boolean isEcc() {
        return ecc;
    }

    /** Whether the key is an RSA key, which has a key pair and no symmetric material. */
    boolean isRsa() {
        return rsa;
    }

    /** The algorithm of that name, or null when the service does not make it. */
    static PaymentCryptographyKeyAlgorithm from(String name) {
        if (name == null) {
            return null;
        }
        for (PaymentCryptographyKeyAlgorithm algorithm : values()) {
            if (algorithm.name().equals(name)) {
                return algorithm;
            }
        }
        return null;
    }

    /** The algorithms of that family, for a message that names the family. */
    static String supportedOf(boolean aes) {
        StringBuilder sb = new StringBuilder();
        for (PaymentCryptographyKeyAlgorithm algorithm : values()) {
            if (algorithm.aes != aes || !algorithm.symmetric()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(algorithm.name());
        }
        return sb.toString();
    }

    /** Every algorithm the service makes, for a message that names them all. */
    static String supportedAll() {
        StringBuilder sb = new StringBuilder();
        for (PaymentCryptographyKeyAlgorithm algorithm : values()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(algorithm.name());
        }
        return sb.toString();
    }

    /** The usage of the keyed hash keys. */
    static final String HMAC_USAGE = "TR31_M7_HMAC_KEY";

    /** The usages a key pair is made of, and the symmetric ones are the rest. */
    private static final List<String> ASYMMETRIC_USAGES = List.of(
            "TR31_D1_ASYMMETRIC_KEY_FOR_DATA_ENCRYPTION",
            "TR31_K2_TR34_ASYMMETRIC_KEY",
            "TR31_K3_ASYMMETRIC_KEY_FOR_KEY_AGREEMENT",
            "TR31_S0_ASYMMETRIC_KEY_FOR_DIGITAL_SIGNATURE");

    /** The usages a key may have, as the reference lists them. */
    static final List<String> ALLOWED_KEY_USAGES = Stream.concat(
            Stream.concat(
                    Stream.of(
                            "TR31_B0_BASE_DERIVATION_KEY", "TR31_C0_CARD_VERIFICATION_KEY",
                            "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
                            "TR31_E0_EMV_MKEY_APP_CRYPTOGRAMS", "TR31_E1_EMV_MKEY_CONFIDENTIALITY",
                            "TR31_E2_EMV_MKEY_INTEGRITY", "TR31_E4_EMV_MKEY_DYNAMIC_NUMBERS",
                            "TR31_E5_EMV_MKEY_CARD_PERSONALIZATION", "TR31_E6_EMV_MKEY_OTHER",
                            "TR31_K0_KEY_ENCRYPTION_KEY", "TR31_K1_KEY_BLOCK_PROTECTION_KEY",
                            "TR31_M1_ISO_9797_1_MAC_KEY", "TR31_M3_ISO_9797_3_MAC_KEY",
                            "TR31_M6_ISO_9797_5_CMAC_KEY", "TR31_P0_PIN_ENCRYPTION_KEY",
                            "TR31_V1_IBM3624_PIN_VERIFICATION_KEY",
                            "TR31_V2_VISA_PIN_VERIFICATION_KEY"),
                    ASYMMETRIC_USAGES.stream()),
            Stream.of(HMAC_USAGE))
            .toList();

    /**
     * The algorithms a key of a usage may be made of.
     *
     * <p>The service refuses a key whose algorithm its usage does not allow, because the usage
     * is what binds the key to its purpose, and a MAC key made of AES is a key whose purpose
     * its own algorithm does not serve.
     *
     * @param usage the TR-31 usage name of the key
     * @return the algorithms the usage allows
     */
    static List<PaymentCryptographyKeyAlgorithm> allowedOf(String usage) {
        if (ASYMMETRIC_USAGES.contains(usage)) {
            // The asymmetric usages are the ones a key pair is made of: the data
            // encryption key, the key agreement key, the TR-34 key and the signing key.
            return List.of(RSA_2048, RSA_3072, RSA_4096, ECC_NIST_P256, ECC_NIST_P384,
                    ECC_NIST_P521);
        }
        if ("TR31_M1_ISO_9797_1_MAC_KEY".equals(usage)
                || "TR31_M3_ISO_9797_3_MAC_KEY".equals(usage)
                || "TR31_M0_ISO_16609_MAC_KEY".equals(usage)) {
            // The ISO 9797 MACs are defined over Triple DES.
            return List.of(TDES_2KEY, TDES_3KEY);
        }
        if (HMAC_USAGE.equals(usage)) {
            // The reference's guide: the hash usage takes the keyed hash keys, whose
            // algorithm is the hash they carry, and the Triple DES and AES keys a request
            // may ask for a hash of by name.
            return List.of(TDES_2KEY, TDES_3KEY, AES_128, AES_192, AES_256,
                    HMAC_SHA224, HMAC_SHA256, HMAC_SHA384, HMAC_SHA512);
        }
        // Every other usage takes every symmetric algorithm but the keyed hash ones, which
        // are for the hash usage alone.
        return List.of(TDES_2KEY, TDES_3KEY, AES_128, AES_192, AES_256);
    }

    /**
     * The reason an algorithm is refused for a usage, in words a caller can act on.
     *
     * <p>An algorithm is refused for a usage the usage does not allow, whether it is symmetric
     * or not: a key pair has no material a symmetric usage would bind it to, and a symmetric
     * key has no pair a key pair's usage would bind it to. A key that claims a purpose its own
     * material cannot serve is not a key the service makes.
     *
     * @param usage the TR-31 usage name of the key
     * @param algorithm the algorithm of the key
     * @return the message, or null when the combination is allowed
     */
    static String refusal(String usage, PaymentCryptographyKeyAlgorithm algorithm) {
        if (algorithm == null) {
            return null;
        }
        if (allowedOf(usage).contains(algorithm)) {
            return null;
        }
        return "a key of the usage " + usage + " may not be made of " + algorithm.name()
                + ": the usage allows " + allowedOf(usage);
    }
}
