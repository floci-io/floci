package io.floci.aws.services.kms.keytype;

import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.kms.model.KmsMessageType;

import java.io.IOException;
import java.security.GeneralSecurityException;

public interface KmsKeyType {

    /** A shared secret, and the ciphertext the private key recovers it from. */
    record Encapsulated(byte[] secret, byte[] ciphertext) {}

    void generateKeyMaterial(KmsKey key, String region) throws GeneralSecurityException;

    default byte[] sign(KmsKey key, byte[] message, KmsKeySpec.Algorithm algorithm, KmsMessageType messageType)
            throws Exception {
        throw new IllegalStateException(key.getKeySpec() + " does not sign");
    }

    default boolean verify(KmsKey key, byte[] message, byte[] signature, KmsKeySpec.Algorithm algorithm,
                           KmsMessageType messageType) throws Exception {
        throw new IllegalStateException(key.getKeySpec() + " does not verify");
    }

    default byte[] encrypt(KmsKey key, KmsKeySpec.Algorithm algorithm, byte[] plaintext) {
        throw new IllegalStateException(key.getKeySpec() + " does not encrypt with " + algorithm);
    }

    default byte[] decrypt(KmsKey key, KmsKeySpec.Algorithm algorithm, byte[] ciphertext) {
        throw new IllegalStateException(key.getKeySpec() + " does not decrypt with " + algorithm);
    }

    default byte[] generateMac(KmsKey key, byte[] message, String algorithm) throws GeneralSecurityException {
        throw new IllegalStateException(key.getKeySpec() + " does not generate MACs");
    }

    /** The raw secret {@code key} and the holder of {@code peerPublicKey}, a DER-encoded public key, share by ECDH. */
    default byte[] deriveSharedSecret(KmsKey key, byte[] peerPublicKey) throws GeneralSecurityException {
        throw new IllegalStateException(key.getKeySpec() + " does not agree on keys");
    }

    /** A new shared secret, encapsulated with the public key of {@code key}. */
    default Encapsulated encapsulate(KmsKey key) throws IOException {
        throw new IllegalStateException(key.getKeySpec() + " does not encapsulate");
    }

    /** The shared secret {@code ciphertext} holds, recovered with the private key of {@code key}. */
    default byte[] decapsulate(KmsKey key, byte[] ciphertext) throws IOException {
        throw new IllegalStateException(key.getKeySpec() + " does not decapsulate");
    }

    /**
     * Validates and stores imported key material for the specified KMS key.
     *
     * @param key target KMS key
     * @param material key material after transport wrapping has been removed
     */
    default void importKeyMaterial(KmsKey key, byte[] material) {
        throw new IllegalStateException(key.getKeySpec() + " does not import key material");
    }
}
