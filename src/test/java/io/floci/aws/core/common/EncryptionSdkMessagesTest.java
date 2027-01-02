package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EncryptionSdkMessagesTest {

    private static final String KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final Map<String, String> CONTEXT = Map.of("PARAMETER_ARN",
            "arn:aws:ssm:us-east-1:000000000000:parameter/app/secret");
    private static final byte[] ENCRYPTED_DATA_KEY = {7, 7, 7};

    private final SecureRandom random = new SecureRandom();

    /**
     * Content of every length about a frame's: none, less than one frame, exactly one, and several frames with a
     * shorter final one, as an advanced parameter's 8 KB value takes.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 4095, 4096, 4097, 8192, 8193})
    void anUnsignedMessageOpensWithItsDataKeyToWhatItCarries(int length) {
        byte[] content = new byte[length];
        random.nextBytes(content);
        byte[] dataKey = dataKey();

        EncryptionSdkMessages.Writer writer = EncryptionSdkMessages.writer(
                EncryptionSdkMessages.Suite.AES_256_GCM_HKDF_SHA256, CONTEXT, random);
        assertEquals(CONTEXT, writer.encryptionContext());
        byte[] bytes = writer.write(KEY_ARN, ENCRYPTED_DATA_KEY, dataKey, content);

        assertTrue(EncryptionSdkMessages.isMessage(bytes));
        assertEquals(0x0178, Short.toUnsignedInt(ByteBuffer.wrap(bytes, 2, 2).getShort()));
        EncryptionSdkMessages.Message message = EncryptionSdkMessages.parse(bytes);
        assertEquals(EncryptionSdkMessages.Suite.AES_256_GCM_HKDF_SHA256, message.suite());
        assertEquals(CONTEXT, message.encryptionContext());
        assertEquals(List.of(EncryptionSdkMessages.KMS_PROVIDER_ID), message.dataKeys().stream()
                .map(EncryptionSdkMessages.EncryptedDataKey::providerId).toList());
        assertEquals(KEY_ARN, message.kmsDataKey().providerInfo());
        assertArrayEquals(ENCRYPTED_DATA_KEY, message.kmsDataKey().ciphertext());
        assertArrayEquals(content, message.content(dataKey));
    }

    @Test
    void aMessageDoesNotOpenWithAnotherDataKeyOrOnceChanged() {
        byte[] dataKey = dataKey();
        byte[] bytes = EncryptionSdkMessages.writer(EncryptionSdkMessages.Suite.AES_256_GCM_HKDF_SHA256, CONTEXT,
                random).write(KEY_ARN, ENCRYPTED_DATA_KEY, dataKey, "secret".getBytes());

        assertThrows(IllegalArgumentException.class, () -> EncryptionSdkMessages.parse(bytes).content(dataKey()));
        byte[] changed = Arrays.copyOf(bytes, bytes.length);
        changed[changed.length - 1] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> EncryptionSdkMessages.parse(changed).content(dataKey));
        assertThrows(IllegalArgumentException.class,
                () -> EncryptionSdkMessages.parse(Arrays.copyOf(bytes, bytes.length - 1)));
        assertThrows(IllegalArgumentException.class,
                () -> EncryptionSdkMessages.parse(Arrays.copyOf(bytes, bytes.length + 1)));
    }

    /** A signed message adds its public key to the context its data key is generated with, and is not read back. */
    @Test
    void aSignedMessageCarriesItsPublicKeyInItsContextAndIsNotRead() {
        EncryptionSdkMessages.Writer writer = EncryptionSdkMessages.writer(
                EncryptionSdkMessages.Suite.AES_256_GCM_HKDF_SHA384_ECDSA_P384, Map.of("userpool-id", "pool"), random);
        assertEquals("pool", writer.encryptionContext().get("userpool-id"));
        assertTrue(writer.encryptionContext().containsKey("aws-crypto-public-key"));
        byte[] bytes = writer.write(KEY_ARN, ENCRYPTED_DATA_KEY, dataKey(), "123456".getBytes());

        assertTrue(EncryptionSdkMessages.isMessage(bytes));
        assertThrows(IllegalArgumentException.class, () -> EncryptionSdkMessages.parse(bytes));
    }

    @Test
    void aKmsCiphertextIsNoMessage() {
        assertFalse(EncryptionSdkMessages.isMessage("kms:v2:blob".getBytes()));
        assertFalse(EncryptionSdkMessages.isMessage(new byte[] {'K', 'M', 'S', '3'}));
        assertFalse(EncryptionSdkMessages.isMessage(null));
        assertThrows(IllegalArgumentException.class, () -> EncryptionSdkMessages.parse("kms:v2:blob".getBytes()));
    }

    private byte[] dataKey() {
        byte[] key = new byte[32];
        random.nextBytes(key);
        return key;
    }
}
