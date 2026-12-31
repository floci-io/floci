package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyEmvKeys.SessionDerivation;
import io.floci.aws.services.paymentcryptography.crypto.AesDukptCrypto;
import io.floci.aws.services.paymentcryptography.crypto.BlockMode;
import io.floci.aws.services.paymentcryptography.crypto.Ciphers;
import io.floci.aws.services.paymentcryptography.crypto.DukptCrypto;
import io.floci.aws.services.paymentcryptography.crypto.EmvCrypto;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bouncycastle.crypto.Digest;
import tools.jackson.databind.JsonNode;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.paymentcryptography.PaymentCryptographyAttributes.soleVariant;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyAttributes.text;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyEmvKeys.INTEGRITY_USAGES;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyEmvKeys.requireIssuerKey;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyEmvKeys.sessionKey;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.material;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.materialHex;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireEitherFamily;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireEnabled;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireFamily;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireMode;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyKeyRules.requireUsage;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyMembers.members;
import static io.floci.aws.services.paymentcryptography.PaymentCryptographyService.isAes;

/**
 * The data plane's encryption and its MACs: the operations that use a key to protect data.
 *
 * <p>The data plane is a service of its own, with its own host and its own sign name, and it
 * is served over rest-json rather than over the control plane's awsJson. The operations are
 * the same either way, so they live here and the protocol handler calls them.
 */
@ApplicationScoped
public class PaymentCryptographyCryptoHandler {

    /** The usages a key may have for the data encryption operations. */
    private static final List<String> DATA_ENCRYPTION_USAGES = List.of(
            "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

    /** The usage a key may have for the ISO 9797-1 algorithm 1 MAC. */
    private static final List<String> ISO9797_1_USAGES = List.of("TR31_M1_ISO_9797_1_MAC_KEY");

    /** The usage a key may have for the ISO 9797-1 algorithm 3 MAC. */
    private static final List<String> ISO9797_3_USAGES = List.of("TR31_M3_ISO_9797_3_MAC_KEY");

    /** The usage a key may have for the CMAC. */
    private static final List<String> CMAC_USAGES = List.of("TR31_M6_ISO_9797_5_CMAC_KEY");

    /** The usage a key may have for the keyed hash. */
    private static final List<String> HMAC_USAGES = List.of("TR31_M7_HMAC_KEY");

    /** The usages a key may have for the derivation a DUKPT MAC key is made by. */
    private static final List<String> DERIVATION_USAGES = List.of(
            "TR31_B0_BASE_DERIVATION_KEY");

    /** The hexadecimal the blobs of the protocol carry themselves in. */
    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    /** The block size of AES, in bytes: the block the cipher works in. */
    private static final int AES_BLOCK = 16;

    /** The block size of Triple DES, in bytes: the block the cipher works in. */
    private static final int TDES_BLOCK = 8;

    /** The shortest MAC the service computes, in bytes. */
    private static final int SHORTEST_MAC = 4;

    /** The longest MAC the ISO 9797 algorithms give, in bytes. */
    private static final int LONGEST_MAC = 8;

    /** The longest MAC the CMAC gives over an AES key, in bytes: a whole AES block. */
    private static final int LONGEST_CMAC = 16;

    /** The longest MAC the CMAC gives over a Triple DES key, in bytes: a whole TDES block. */
    private static final int LONGEST_CMAC_TDES = 8;

    private final PaymentCryptographyService service;

    @Inject
    public PaymentCryptographyCryptoHandler(PaymentCryptographyService service) {
        this.service = service;
    }

    /**
     * Encrypts the plaintext under the key the request names.
     *
     * <p>The service encrypts with the cipher the key's algorithm names, in CBC mode, and
     * pads no data, so the plaintext fills whole blocks, and answers with the ciphertext
     * alone: the initialization vector travels in the request's attributes.
     */
    public Map<String, Object> encryptData(JsonNode request, String region) {
        // The request is checked against the constraints the model states for it.
        PaymentCryptographyDataRequestShapes.check("EncryptData", request);
        PaymentCryptographyAttributes.refuseWrappedKey(request, "WrappedKey");
        PaymentCryptographyKey key = requiredKey(request, region, "KeyIdentifier");
        requireMode(key, "Encrypt", "encrypt");
        Encryption encryption = encryptionAttributes(request.get("EncryptionAttributes"));
        requireEitherFamily(key, "encrypting");
        requireUsage(key, DATA_ENCRYPTION_USAGES, "encrypt data");
        byte[] plaintext = blob(request, "PlainText");
        requireModeOfCipher(encryption, key, "encrypting");
        requireBlockAligned(plaintext, key, "PlainText");
        byte[] ciphertext = encrypt(material(key), plaintext,
                initializationVector(encryption, key, "encrypting"), encryption.mode(), key);
        return answer(key, Map.of("CipherText", encode(ciphertext)));
    }

    /**
     * Decrypts a blob the service encrypted.
     */
    public Map<String, Object> decryptData(JsonNode request, String region) {
        // The request is checked against the constraints the model states for it.
        PaymentCryptographyDataRequestShapes.check("DecryptData", request);
        PaymentCryptographyAttributes.refuseWrappedKey(request, "WrappedKey");
        PaymentCryptographyKey key = requiredKey(request, region, "KeyIdentifier");
        requireMode(key, "Decrypt", "decrypt");
        Encryption encryption = encryptionAttributes(request.get("DecryptionAttributes"));
        requireEitherFamily(key, "decrypting");
        requireUsage(key, DATA_ENCRYPTION_USAGES, "decrypt data");
        byte[] ciphertext = blob(request, "CipherText");
        requireModeOfCipher(encryption, key, "decrypting");
        requireBlockAligned(ciphertext, key, "CipherText");
        byte[] plaintext = decrypt(material(key), ciphertext,
                initializationVector(encryption, key, "decrypting"), encryption.mode(), key);
        return answer(key, Map.of("PlainText", encode(plaintext)));
    }

    /**
     * Decrypts under one key and encrypts under another.
     */
    public Map<String, Object> reEncryptData(JsonNode request, String region) {
        // The request is checked against the constraints the model states for it.
        PaymentCryptographyDataRequestShapes.check("ReEncryptData", request);
        PaymentCryptographyAttributes.refuseWrappedKey(request, "IncomingWrappedKey");
        PaymentCryptographyAttributes.refuseWrappedKey(request, "OutgoingWrappedKey");
        PaymentCryptographyKey incoming = requiredKey(request, region, "IncomingKeyIdentifier");
        requireMode(incoming, "Decrypt", "decrypt");
        PaymentCryptographyKey outgoing = requiredKey(request, region, "OutgoingKeyIdentifier");
        requireMode(outgoing, "Encrypt", "encrypt");
        Encryption incomingEncryption =
                encryptionAttributes(request.get("IncomingEncryptionAttributes"));
        Encryption outgoingEncryption =
                encryptionAttributes(request.get("OutgoingEncryptionAttributes"));
        requireEitherFamily(incoming, "decrypting");
        requireEitherFamily(outgoing, "encrypting");
        requireUsage(incoming, DATA_ENCRYPTION_USAGES, "decrypt data");
        requireUsage(outgoing, DATA_ENCRYPTION_USAGES, "encrypt data");
        byte[] ciphertext = blob(request, "CipherText");
        requireModeOfCipher(incomingEncryption, incoming, "decrypting");
        requireModeOfCipher(outgoingEncryption, outgoing, "encrypting");
        requireBlockAligned(ciphertext, incoming, "CipherText");
        byte[] plaintext = decrypt(material(incoming), ciphertext,
                initializationVector(incomingEncryption, incoming, "decrypting"),
                incomingEncryption.mode(), incoming);
        requireBlockAligned(plaintext, outgoing, "the plaintext");
        byte[] reEncrypted = encrypt(material(outgoing), plaintext,
                initializationVector(outgoingEncryption, outgoing, "encrypting"),
                outgoingEncryption.mode(), outgoing);
        return answer(outgoing, Map.of("CipherText", encode(reEncrypted)));
    }

    /**
     * The MAC of a message under the key: the CMAC of the message, cut to the length the
     * caller asks for.
     */
    public Map<String, Object> generateMac(JsonNode request, String region) {
        // The request is checked against the constraints the model states for it.
        PaymentCryptographyDataRequestShapes.check("GenerateMac", request);
        PaymentCryptographyKey key = requiredKey(request, region, "KeyIdentifier");
        MacLeg leg = resolveMacLeg(request.get("GenerationAttributes"), key, "Generate",
                "generating a MAC with");
        byte[] message = blob(request, "MessageData");
        int length = macLength(request, leg, leg.longest);
        byte[] mac = leg.mac.apply(leg.keyBytes, message);
        byte[] answer = new byte[length];
        System.arraycopy(mac, 0, answer, 0, length);
        return answer(key, Map.of("Mac", encode(answer)));
    }

    /**
     * The verdict of a MAC over a message.
     */
    public Map<String, Object> verifyMac(JsonNode request, String region) {
        // The request is checked against the constraints the model states for it.
        PaymentCryptographyDataRequestShapes.check("VerifyMac", request);
        PaymentCryptographyKey key = requiredKey(request, region, "KeyIdentifier");
        MacLeg leg = resolveMacLeg(request.get("VerificationAttributes"), key, "Verify",
                "verifying a MAC with");
        byte[] message = blob(request, "MessageData");
        byte[] mac = blob(request, "Mac");
        int length = macLength(request, leg, mac.length);
        if (length != mac.length) {
            throw new AwsException("ValidationException",
                    "MacLength does not match the length of Mac", 400);
        }
        byte[] expected = leg.mac.apply(leg.keyBytes, message);
        byte[] cut = new byte[length];
        System.arraycopy(expected, 0, cut, 0, Math.min(length, expected.length));
        if (!MessageDigest.isEqual(cut, mac)) {
            // The service does not answer that a MAC is not valid: it fails, because a caller
            // that asks whether a MAC is good gets an error rather than a false.
            throw new AwsException("VerificationFailedException",
                    "This request failed verification.", 400, Map.of("Reason", "INVALID_MAC"));
        }
        return answer(key, Map.of());
    }


    /** The PIN data of a card account, verified against a generation key. */

    /** The PIN data of one scheme translated into another. */

    /** The card validation value of a card account. */

    /** The card validation value of a card account, verified. */

    /** The cryptogram of an authorization request, verified. */

    /** The cryptogram of an authorization request, generated. */

    /**
     * The material of a key translated into another form.
     *
     * <p>The key material never leaves the service: the block comes in under the key the two
     * parties agreed with ECDH, it is opened there, and it is wrapped again under the key the
     * request names.
     */
    public Map<String, Object> translateKeyMaterial(JsonNode request, String region) {
        // The request is checked against the constraints the model states for it.
        PaymentCryptographyDataRequestShapes.check("TranslateKeyMaterial", request);
        return service.translateKeyMaterial(region, members(request));
    }

    /**
     * The operation is not served, and says so.
     */
    private static void refused(String operation) {
        throw new AwsException("ValidationException",
                operation + " is not served: its algorithm belongs to the payment scheme, and this "
                        + "service does not make one up", 400);
    }

    /** The answer of an operation: what the operation made, and which key it made it with. */
    private static Map<String, Object> answer(PaymentCryptographyKey key, Map<String, Object> made) {
        Map<String, Object> out = new LinkedHashMap<>(made);
        out.put("KeyArn", key.getArn());
        out.put("KeyCheckValue", key.getKeyCheckValue());
        return out;
    }

    /**
     * The cipher the request asks for.
     *
     * <p>The attributes name the mode and, for a symmetric cipher, the initialization vector.
     * The reference names eight modes, and this service makes them all.
     *
     * @param attributes the attributes of the request, which may be absent
     * @return the cipher the request asks for
     */
    private static Encryption encryptionAttributes(JsonNode attributes) {
        if (attributes == null || attributes.isNull()) {
            throw new AwsException("ValidationException",
                    "the encryption attributes are required", 400);
        }
        String variant = soleVariant(attributes);
        if (variant == null) {
            throw new AwsException("ValidationException",
                    "the encryption attributes must specify exactly one variant", 400);
        }
        if (!"Symmetric".equals(variant)) {
            throw new AwsException("ValidationException",
                    "the encryption variant '" + variant + "' is not supported by this service "
                            + "(Symmetric)", 400);
        }
        JsonNode symmetric = attributes.get(variant);
        String modeName = symmetric == null ? "" : JsonNodes.asText(symmetric.path("Mode"));
        BlockMode mode = BlockMode.from(modeName);
        if (mode == null) {
            throw new AwsException("ValidationException",
                    "the encryption mode '" + (modeName.isEmpty() ? "(missing)" : modeName)
                            + "' is not supported by this service (" + BlockMode.supported() + ")",
                    400);
        }
        if (symmetric != null && symmetric.hasNonNull("PaddingType")) {
            throw new AwsException("ValidationException",
                    "PaddingType applies to RSA only; the symmetric cipher does not pad", 400);
        }
        byte[] iv = null;
        if (symmetric != null && symmetric.hasNonNull("InitializationVector")) {
            String hex = JsonNodes.asText(symmetric.path("InitializationVector"));
            if (!hex.isEmpty()) {
                // The model's pattern says the vector is hexadecimal, so it only decodes here.
                iv = HexFormat.of().parseHex(hex);
            }
        }
        return new Encryption(mode, iv);
    }

    /**
     * The initialization vector of a request, checked against the cipher's block size.
     *
     * <p>The length follows the key: an AES key takes a sixteen-byte vector and a Triple DES
     * one an eight-byte one, so a vector for one is not a vector for the other. A vector of
     * the wrong length is refused here, where the caller can act on it, and not by the
     * cipher, where it would be a server error.
     *
     * @param encryption the attributes of the request
     * @param key the key the cipher runs under
     * @param what the operation that is refused, for the message
     * @return the vector, or null when the request names none
     */
    private static byte[] initializationVector(Encryption encryption, PaymentCryptographyKey key,
                                               String what) {
        if (!encryption.mode().takesVector()) {
            // The mode enciphers every block on its own, so it has no vector to start from.
            return null;
        }
        byte[] iv = encryption.initializationVector();
        if (iv == null) {
            return null;
        }
        int length = isAes(key) ? 16 : 8;
        if (iv.length != length) {
            throw new AwsException("ValidationException",
                    "the initialization vector is " + iv.length + " bytes; " + what + " under a "
                            + (isAes(key) ? "AES" : "Triple DES") + " key takes " + length, 400);
        }
        return iv;
    }

    /**
     * The mode the request names, when the cipher the key's algorithm gives it can take it.
     *
     * <p>The feedback of the feedback modes is as wide as the cipher's own block at the
     * widest, so a request that asks a Triple DES key for the mode whose feedback is a
     * hundred and twenty-eight bits is refused here, where the caller can act on it, and
     * not by the cipher, where it would be a server error.
     *
     * @param encryption the attributes of the request
     * @param key the key the cipher runs under
     * @param what the operation that is refused, for the message
     */
    private static void requireModeOfCipher(Encryption encryption, PaymentCryptographyKey key,
                                            String what) {
        int block = isAes(key) ? 16 : 8;
        int feedback = encryption.mode().feedbackBits(block * 8);
        if (feedback > block * 8) {
            throw new AwsException("ValidationException",
                    "the encryption mode " + encryption.mode() + " is not a mode " + what
                            + " under a " + (isAes(key) ? "AES" : "Triple DES") + " key takes",
                    400);
        }
    }

    /**
     * The ciphertext of a plaintext under the key, in the cipher the key's family runs.
     *
     * @param key the key's material
     * @param plaintext the bytes to encrypt
     * @param initializationVector the vector to encrypt under
     * @param record the key the cipher runs under, whose family names the cipher
     * @return the encrypted bytes
     */
    private byte[] encrypt(byte[] key, byte[] plaintext, byte[] initializationVector,
                           BlockMode mode, PaymentCryptographyKey record) {
        return isAes(record)
                ? PaymentCryptographyCrypto.encrypt(key, plaintext, initializationVector, mode)
                : PaymentCryptographyCrypto.tdesEncrypt(key, plaintext, initializationVector, mode);
    }

    /**
     * The plaintext of a ciphertext the service encrypted under the key.
     *
     * @param key the key's material
     * @param ciphertext the encrypted bytes
     * @param initializationVector the vector to decrypt under
     * @param record the key the cipher runs under, whose family names the cipher
     * @return the plaintext
     */
    private static byte[] decrypt(byte[] key, byte[] ciphertext, byte[] initializationVector,
                                  BlockMode mode, PaymentCryptographyKey record) {
        return isAes(record)
                ? PaymentCryptographyCrypto.decrypt(key, ciphertext, initializationVector, mode)
                : PaymentCryptographyCrypto.tdesDecrypt(key, ciphertext, initializationVector, mode);
    }

    /** The cipher a request asks for. */
    private record Encryption(BlockMode mode, byte[] initializationVector) {
    }

    /** The key the request names, in the member the operation names it in. */
    private PaymentCryptographyKey requiredKey(JsonNode request, String region, String member) {
        String identifier = JsonNodes.asText(request.path(member));
        if (identifier.isEmpty()) {
            throw new AwsException("ValidationException", member + " is required", 400);
        }
        PaymentCryptographyKey key = service.findKey(region, identifier);
        if (key == null) {
            throw PaymentCryptographyKeyRules.keyNotFound(identifier, 404);
        }
        requireEnabled(key);
        return key;
    }

    /**
     * The block the key's cipher works in: sixteen bytes for AES and eight for Triple DES, as
     * the reference says.
     *
     * @param key the key the cipher runs under
     * @return the block size, in bytes
     */
    private static int blockOf(PaymentCryptographyKey key) {
        return isAes(key) ? AES_BLOCK : TDES_BLOCK;
    }

    /**
     * The data must fill whole blocks of the key's cipher.
     *
     * <p>The cipher pads no data, so the caller supplies whole blocks: a plaintext that does
     * not fill them is refused, rather than padded into a ciphertext that is longer than the
     * data it holds. The block follows the key's cipher, as the reference says: sixteen bytes
     * for AES and eight for Triple DES.
     *
     * @param data the data the request names
     * @param key the key the cipher runs under, whose cipher sets the block size
     * @param member the member the data is, for the message
     */
    private static void requireBlockAligned(byte[] data, PaymentCryptographyKey key, String member) {
        int block = blockOf(key);
        if (data.length % block != 0) {
            throw new AwsException("ValidationException",
                    member + " must be a multiple of " + block + " bytes (one "
                            + (isAes(key) ? "AES" : "TDES") + " block)", 400);
        }
    }

    /**
     * The keyed hash leg of a MAC request.
     *
     * <p>The reference's guide settles the two forms the request takes: "Because the key
     * algorithm is an HMAC algorithm, set {@code Algorithm} to {@code HMAC}, and the key
     * sets the hash", and "Use {@code HMAC_SHA224}, {@code HMAC_SHA256},
     * {@code HMAC_SHA384}, or {@code HMAC_SHA512} only with a TDES or AES key that has
     * KeyUsage set to {@code TR31_M7_HMAC_KEY}". So a key that carries a hash is asked for
     * by name, and a key of the hash usage that does not carry one is asked for by the hash
     * the request names.
     *
     * @param algorithm the algorithm the request names
     * @param key the key the mac is computed under
     * @param mode the mode of use the operation needs
     * @param what the operation, for the message
     * @return the leg of the request
     */
    private MacLeg hmacLeg(String algorithm, PaymentCryptographyKey key, String mode, String what) {
        requireMode(key, mode, what);
        requireUsage(key, HMAC_USAGES, what);
        PaymentCryptographyKeyAlgorithm keyAlgorithm =
                PaymentCryptographyKeyAlgorithm.from(key.getKeyAlgorithm());
        if (keyAlgorithm == null) {
            throw new AwsException("ValidationException",
                    "the key " + key.getArn() + " is of the algorithm " + key.getKeyAlgorithm()
                            + ", which this service does not make", 400);
        }
        // The hash the mac is computed with: the one the key carries, or the one the
        // request names.
        String hash = keyAlgorithm.hmac() ? keyAlgorithm.hash : null;
        if ("HMAC".equals(algorithm)) {
            if (hash == null) {
                throw new AwsException("ValidationException",
                        "the key " + key.getArn() + " does not carry a hash, so the request has "
                                + "to name one (HMAC_SHA224, HMAC_SHA256, HMAC_SHA384 or "
                                + "HMAC_SHA512)", 400);
            }
        } else {
            // The reference's guide settles the two forms the request takes: a key whose
            // algorithm is one of the HMAC ones sets the hash itself, so the request names
            // the family, and a named hash is for a Triple DES or an AES key of the hash
            // usage only. So a named hash under a key that carries one is refused, whether
            // it is the hash the key carries or another one.
            if (keyAlgorithm.hmac()) {
                throw new AwsException("ValidationException",
                        "the key " + key.getArn() + " carries the hash " + keyAlgorithm.hash
                                + ", so the request names the family and the key sets the hash", 400);
            }
            // The model names the algorithm HMAC_SHA256 and the digest is called SHA-256, so
            // the name is looked up among the key algorithms, which carry the name of the
            // digest they use. A name that is not one of them is refused here, rather than
            // looked up and answered with an internal error.
            PaymentCryptographyKeyAlgorithm asked = PaymentCryptographyKeyAlgorithm.from(algorithm);
            if (asked == null || !asked.hmac()) {
                throw new AwsException("ValidationException",
                        "the algorithm " + algorithm + " is not one this service makes (HMAC, "
                                + "HMAC_SHA224, HMAC_SHA256, HMAC_SHA384, HMAC_SHA512)", 400);
            }
            hash = asked.hash;
        }
        Digest digest = Ciphers.digestOf(hash);
        int size = digest.getDigestSize();
        return new MacLeg((keyBytes, message) -> Ciphers.hmac(keyBytes, message, digest),
                material(key), size, LengthUnit.IGNORED);
    }

    /**
     * The MAC a request asks for, and the key it is computed under.
     *
     * <p>The attributes name the algorithm: the ISO 9797-1 algorithms 1 and 3 for the
     * {@code Algorithm} variant, the DUKPT derivations of the same two and of the CMAC for the
     * DUKPT variants, and the EMV secure messaging MAC for the EMV one. A DUKPT MAC key is
     * derived from the base derivation key, so that is what the key has to allow.
     */
    private MacLeg resolveMacLeg(JsonNode attributes, PaymentCryptographyKey key, String mode,
                                 String what) {
        String variant = soleVariant(attributes);
        if (variant == null) {
            throw new AwsException("ValidationException",
                    "MacAttributes must specify exactly one variant", 400);
        }
        if ("Algorithm".equals(variant)) {
            // The algorithm is a member of the attributes themselves, not of the variant.
            String algorithm = text(attributes, "Algorithm");
            if ("ISO9797_ALGORITHM1".equals(algorithm)) {
                requireMode(key, mode, what);
                requireUsage(key, ISO9797_1_USAGES, what);
                // The ISO 9797 MACs are defined over Triple DES, so the key is one.
                requireFamily(key, false, what);
                return new MacLeg(Ciphers::iso9797Alg1, material(key), LONGEST_MAC);
            }
            if ("ISO9797_ALGORITHM3".equals(algorithm)) {
                requireMode(key, mode, what);
                requireUsage(key, ISO9797_3_USAGES, what);
                requireFamily(key, false, what);
                return new MacLeg(Ciphers::iso9797Alg3, material(key), LONGEST_MAC);
            }
            if (algorithm.startsWith("HMAC")) {
                return hmacLeg(algorithm, key, mode, what);
            }
            if ("CMAC".equals(algorithm)) {
                // The CMAC is the CMAC of RFC 4493 over the block of the cipher the key is
                // for, which is a whole block wide, so it is cut to a length the caller
                // asks for. The guide lets the key of the CMAC usage be a Triple DES one
                // or an AES one.
                requireMode(key, mode, what);
                requireUsage(key, CMAC_USAGES, what);
                requireEitherFamily(key, what);
                boolean aes = PaymentCryptographyService.isAes(key);
                return new MacLeg(aes ? PaymentCryptographyCrypto::cmac
                        : PaymentCryptographyCrypto::cmacTdes, material(key),
                        aes ? LONGEST_CMAC : LONGEST_CMAC_TDES);
            }
            throw new AwsException("ValidationException",
                    "Algorithm '" + algorithm + "' not supported by this service "
                            + "(ISO9797_ALGORITHM1, ISO9797_ALGORITHM3, CMAC, HMAC, "
                            + "HMAC_SHA224, HMAC_SHA256, HMAC_SHA384, HMAC_SHA512)", 400);
        }
        if ("DukptIso9797Algorithm1".equals(variant) || "DukptIso9797Algorithm3".equals(variant)) {
            // A DUKPT MAC key is derived from the base derivation key, so that is what the key
            // has to allow, and the derivation is over Triple DES, so the key is one.
            requireMode(key, "DeriveKey", "deriving a MAC key");
            requireUsage(key, DERIVATION_USAGES, "deriving a MAC key");
            requireFamily(key, false, "deriving a MAC key");
            JsonNode variantAttributes = attributes.get(variant);
            // The model's pattern says the serial number is hexadecimal, so it only decodes here.
            String ksn = text(variantAttributes, "KeySerialNumber");
            String keyVariant = text(variantAttributes, "DukptKeyVariant");
            if (!keyVariant.isEmpty() && !"REQUEST".equals(keyVariant)) {
                throw new AwsException("ValidationException",
                        variant + ".DukptKeyVariant '" + keyVariant
                                + "' not supported by this service (REQUEST)", 400);
            }
            String derivationType = text(variantAttributes, "DukptDerivationType");
            if (!derivationType.isEmpty() && !"TDES_2KEY".equals(derivationType)) {
                throw new AwsException("ValidationException",
                        variant + ".DukptDerivationType '" + derivationType
                                + "' not supported by this service (TDES_2KEY)", 400);
            }
            byte[] derived;
            try {
                derived = DukptCrypto.macKey(materialHex(key), ksn);
            } catch (IllegalArgumentException e) {
                // The derivation refuses what the request names, so the refusal is the
                // caller's to act on. Anything else is a fault of the service and is
                // left to travel as one.
                throw new AwsException("ValidationException",
                        "DUKPT derivation failed: " + e.getMessage(), 400);
            }
            return new MacLeg("DukptIso9797Algorithm1".equals(variant)
                    ? Ciphers::iso9797Alg1 : Ciphers::iso9797Alg3, derived, LONGEST_MAC);
        }
        if ("DukptCmac".equals(variant)) {
            return dukptCmacLeg(attributes.get(variant), key);
        }
        if ("EmvMac".equals(variant)) {
            return emvMacLeg(attributes.get(variant), key);
        }
        throw new AwsException("ValidationException",
                "MacAttributes." + variant + " not supported by this service", 400);
    }

    /**
     * The CMAC under a DUKPT working key.
     *
     * <p>The base derivation key's family picks the derivation: ANSI X9.24-1 for Triple DES and
     * X9.24-3 for AES. The working key's own type then picks the cipher of the CMAC, because an
     * AES base derivation key may derive a Triple DES working key. A request that names no type
     * gets the base derivation key's own.
     */
    private static MacLeg dukptCmacLeg(JsonNode attributes, PaymentCryptographyKey key) {
        requireMode(key, "DeriveKey", "deriving a MAC key");
        requireUsage(key, DERIVATION_USAGES, "deriving a MAC key");
        requireEitherFamily(key, "deriving a MAC key");
        String ksn = text(attributes, "KeySerialNumber");
        String keyVariant = text(attributes, "DukptKeyVariant");
        String named = text(attributes, "DukptDerivationType");
        String type = named.isEmpty() ? key.getKeyAlgorithm() : named;
        if (!PaymentCryptographyKeyStrength.mayProtect(key.getKeyAlgorithm(), type)) {
            throw new AwsException("ValidationException",
                    "DukptCmac.DukptDerivationType '" + type + "' is stronger than the "
                            + key.getKeyAlgorithm() + " base derivation key", 400);
        }
        boolean aesBase = isAes(key);
        if (!aesBase && "BIDIRECTIONAL".equals(keyVariant)) {
            throw new AwsException("ValidationException",
                    "DukptCmac.DukptKeyVariant 'BIDIRECTIONAL' needs an AES base derivation key "
                            + "(REQUEST, RESPONSE)", 400);
        }
        if (!aesBase && !"TDES_2KEY".equals(type)) {
            throw new AwsException("ValidationException",
                    "DukptCmac.DukptDerivationType '" + type + "' not supported by this service for "
                            + "a Triple DES base derivation key (TDES_2KEY)", 400);
        }
        byte[] derived;
        try {
            if (aesBase) {
                derived = AesDukptCrypto.macKey(material(key), ksn, macUsage(keyVariant),
                        AesDukptCrypto.KeyType.valueOf(type));
            } else if ("RESPONSE".equals(keyVariant)) {
                derived = DukptCrypto.macResponseKey(materialHex(key), ksn);
            } else {
                derived = DukptCrypto.macKey(materialHex(key), ksn);
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationException",
                    "DUKPT derivation failed: " + e.getMessage(), 400);
        }
        return type.startsWith("AES_")
                ? new MacLeg(PaymentCryptographyCrypto::cmac, derived, LONGEST_CMAC)
                : new MacLeg(PaymentCryptographyCrypto::cmacTdes, derived, LONGEST_CMAC_TDES);
    }

    /** The usage X9.24-3 gives the working key of a key variant. */
    private static AesDukptCrypto.MacUsage macUsage(String keyVariant) {
        return switch (keyVariant) {
            case "REQUEST" -> AesDukptCrypto.MacUsage.GENERATION;
            case "RESPONSE" -> AesDukptCrypto.MacUsage.VERIFICATION;
            default -> AesDukptCrypto.MacUsage.BOTH;
        };
    }

    /**
     * The MAC of EMV secure messaging: the ISO 9797-1 algorithm 3 MAC under a session key of the
     * card's integrity key.
     *
     * <p>The guide's page on the EMV MAC says the service pads the message, by ISO 9797-1 method
     * 2, so the caller sends the script unpadded.
     */
    private static MacLeg emvMacLeg(JsonNode attributes, PaymentCryptographyKey key) {
        requireIssuerKey(key, INTEGRITY_USAGES);
        String mode = text(attributes, "SessionKeyDerivationMode");
        SessionDerivation derivation = switch (mode) {
            case "EMV_COMMON_SESSION_KEY", "MASTERCARD_SESSION_KEY" -> SessionDerivation.COMMON;
            case "EMV2000" -> SessionDerivation.EMV2000;
            case "VISA", "AMEX" -> SessionDerivation.VISA;
            default -> throw new AwsException("ValidationException",
                    "EmvMac.SessionKeyDerivationMode '" + mode + "' not supported by this service "
                            + "(EMV_COMMON_SESSION_KEY, MASTERCARD_SESSION_KEY, EMV2000, VISA, AMEX)", 400);
        };
        JsonNode value = attributes.get("SessionKeyDerivationValue");
        if (!derivation.member.equals(soleVariant(value))) {
            throw new AwsException("ValidationException",
                    "EmvMac.SessionKeyDerivationValue must specify " + derivation.member + " alone for "
                            + mode, 400);
        }
        return new MacLeg((sessionKey, message) -> EmvCrypto.retailMac(sessionKey, message, EmvCrypto.Padding.METHOD2),
                sessionKey(derivation, attributes, key, blob(value, derivation.member)),
                LONGEST_MAC, LengthUnit.BYTES);
    }

    /** What the MacLength of a request counts, which depends on the algorithm. */
    private enum LengthUnit {
        HEX_CHARACTERS,
        BYTES,
        /** The keyed hash is always whole, whatever length the request asks for. */
        IGNORED
    }

    /** The MAC a request asks for, and the key it is computed under. */
    private static final class MacLeg {
        final MacFunction mac;
        final byte[] keyBytes;
        /** The longest MAC this algorithm gives, in bytes. */
        final int longest;
        /** What the length the request asks for counts. */
        final LengthUnit lengthUnit;

        MacLeg(MacFunction mac, byte[] keyBytes, int longest) {
            this(mac, keyBytes, longest, LengthUnit.HEX_CHARACTERS);
        }

        MacLeg(MacFunction mac, byte[] keyBytes, int longest, LengthUnit lengthUnit) {
            this.mac = mac;
            this.keyBytes = keyBytes;
            this.longest = longest;
            this.lengthUnit = lengthUnit;
        }
    }

    /** A MAC over a message under a key. */
    private interface MacFunction {
        byte[] apply(byte[] key, byte[] message);
    }

    /**
     * A blob of the request.
     *
     * <p>The data plane carries its blobs as hexadecimal, which is what the reference says it
     * does. The request has already been checked against the model, which says that the
     * member is there, that it is a string and what it holds, so this only decodes it.
     */
    private static byte[] blob(JsonNode request, String member) {
        return PaymentCryptographyCrypto.fromHex(request.get(member).stringValue(null));
    }

    /**
     * The length of the MAC the caller asks for, which the service computes, in bytes.
     *
     * <p>The reference counts the length in hexadecimal characters: "The unit of mac-length
     * depends on the MAC algorithm: ISO 9797-1, CMAC, AS2805, and DUKPT – number of hex
     * characters. For example, a length of 8 refers to 8 hex characters (4 bytes)". The
     * reference names the lengths that hold for each algorithm: eight or sixteen characters
     * for the Triple DES macs, and eight, sixteen or thirty-two for the cmac of an aes key,
     * so the length is a whole number of four, eight or sixteen bytes and no longer than
     * what the algorithm gives. The EMV mac alone counts it in bytes, four or eight.
     *
     * <p>The keyed hash ignores the length: "The mac-length parameter has no effect for
     * HMAC. The output MAC is always the full hash output".
     *
     * <p>A request that names no length carries a mac whose length is the one the algorithm
     * gives, and a mac of another length is refused: the service compares the mac it
     * computes with the mac the caller sends, so a mac that is a part of the right one would
     * pass if only the part of it the caller sent were compared.
     *
     * @param request the request, whose MacLength member may be absent
     * @param leg the algorithm the mac is computed with
     * @param fallback the length to use when the request names none
     * @return the length of the mac, in bytes
     */
    private static int macLength(JsonNode request, MacLeg leg, int fallback) {
        JsonNode declared = request.get("MacLength");
        if (declared == null || declared.isNull() || leg.lengthUnit == LengthUnit.IGNORED) {
            return macLengthOf(leg, fallback);
        }
        int characters = JsonNodes.asInt(declared, -1);
        if (characters < 0) {
            throw new AwsException("ValidationException", "MacLength must be a number", 400);
        }
        if (leg.lengthUnit == LengthUnit.BYTES) {
            return macLengthOf(leg, characters);
        }
        if (characters % 2 != 0) {
            throw new AwsException("ValidationException",
                    "MacLength is a number of hexadecimal characters, so it is a whole number "
                            + "of bytes", 400);
        }
        return macLengthOf(leg, characters / 2);
    }

    /**
     * The length of a mac the algorithm gives, in bytes.
     *
     * @param leg the algorithm the mac is computed with
     * @param bytes the length of the mac, in bytes
     * @return the length of the mac, in bytes
     */
    private static int macLengthOf(MacLeg leg, int bytes) {
        if (leg.lengthUnit == LengthUnit.BYTES) {
            if (bytes != SHORTEST_MAC && bytes != leg.longest) {
                throw new AwsException("ValidationException",
                        "The EMV mac must be " + SHORTEST_MAC + " or " + leg.longest + " bytes", 400);
            }
            return bytes;
        }
        if (leg.lengthUnit == LengthUnit.IGNORED) {
            // The keyed hash gives the whole hash, so the mac of one is the whole hash.
            if (bytes != leg.longest) {
                throw new AwsException("ValidationException",
                        "The mac of a keyed hash is the whole hash, so it is " + (leg.longest * 2)
                                + " hexadecimal characters", 400);
            }
            return bytes;
        }
        if (bytes < SHORTEST_MAC || bytes > leg.longest) {
            throw new AwsException("ValidationException",
                    "The mac must be between " + (SHORTEST_MAC * 2) + " and "
                            + (leg.longest * 2) + " hexadecimal characters", 400);
        }
        if (bytes != 4 && bytes != 8 && bytes != 16) {
            throw new AwsException("ValidationException",
                    "The mac must be 8, 16 or 32 hexadecimal characters", 400);
        }
        return bytes;
    }

    /** A blob as the protocol carries it: hexadecimal. */
    private static String encode(byte[] bytes) {
        return HEX.formatHex(bytes);
    }
}
