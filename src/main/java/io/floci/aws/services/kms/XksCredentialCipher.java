package io.floci.aws.services.kms;

import io.floci.aws.config.EmulatorConfig;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;

/**
 * Keeps an external key store's proxy secret access key at rest. With
 * {@code floci.services.kms.xks.credential-encryption-key} set, the secret is sealed with AES-256-GCM under that key,
 * the store's id bound in as additional authenticated data so a sealed secret cannot be moved to another store.
 * Unset, the secret is stored as given, as IAM stores secret access keys. A secret stored either way is read back
 * whatever the setting is now, except that a sealed one needs the key it was sealed under.
 */
@ApplicationScoped
public class XksCredentialCipher {

    static final String SEALED_PREFIX = "aes256gcm:";
    private static final String KEY_SETTING = "floci.services.kms.xks.credential-encryption-key";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public XksCredentialCipher(EmulatorConfig config) {
        this(config.services().kms().xks().credentialEncryptionKey());
    }

    /**
     * Reads {@code encodedKey}. Quarkus gives an empty setting as absent, so a value given is a key: one that is
     * blank, not base64, or not 32 bytes is refused rather than leaving secrets unsealed.
     */
    XksCredentialCipher(Optional<String> encodedKey) {
        this.key = encodedKey.map(XksCredentialCipher::decodeKey).orElse(null);
    }

    /** Builds the bean at startup, so a malformed key stops Floci rather than the first external key store call. */
    void onStart(@Observes StartupEvent ignored) {
        // Constructing the bean has validated the key.
    }

    /** {@code secret} as it is stored for the store {@code customKeyStoreId}. */
    String seal(String customKeyStoreId, String secret) {
        if (key == null) {
            return secret;
        }
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, iv, customKeyStoreId);
            byte[] sealed = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            byte[] stored = ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
            return SEALED_PREFIX + Base64.getEncoder().encodeToString(stored);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not seal the external key store proxy credential", e);
        }
    }

    /**
     * The secret {@code stored} holds for the store {@code customKeyStoreId}.
     *
     * @throws IllegalStateException when the secret is sealed and no key, or another key, is configured
     */
    String open(String customKeyStoreId, String stored) {
        if (!stored.startsWith(SEALED_PREFIX)) {
            return stored;
        }
        if (key == null) {
            throw new IllegalStateException("The proxy credential of external key store " + customKeyStoreId
                    + " is sealed, and " + KEY_SETTING + " is not set");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(stored.substring(SEALED_PREFIX.length()));
            if (bytes.length <= IV_BYTES) {
                throw new IllegalStateException("The sealed proxy credential of external key store "
                        + customKeyStoreId + " is truncated");
            }
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(bytes, IV_BYTES), customKeyStoreId);
            byte[] plain = cipher.doFinal(bytes, IV_BYTES, bytes.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Could not open the proxy credential of external key store "
                    + customKeyStoreId + " with " + KEY_SETTING, e);
        }
    }

    private Cipher cipher(int mode, byte[] iv, String customKeyStoreId) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, iv, 0, IV_BYTES));
        cipher.updateAAD(customKeyStoreId.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private static SecretKeySpec decodeKey(String encoded) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(KEY_SETTING + " must be base64", e);
        }
        if (bytes.length != KEY_BYTES) {
            throw new IllegalStateException(KEY_SETTING + " must decode to " + KEY_BYTES + " bytes, not "
                    + bytes.length);
        }
        return new SecretKeySpec(bytes, "AES");
    }
}
