package io.floci.aws.services.paymentcryptography.crypto;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * ANSI X9.24-3 AES DUKPT, the derivation of the MAC working keys.
 *
 * <pre>
 *   1. Initial key       BDK + initial key id            -&gt; IK
 *   2. Transaction key   IK + each set counter bit       -&gt; derivation key
 *   3. Working key       derivation key + usage and type -&gt; MAC key
 * </pre>
 *
 * <p>Every step enciphers a derivation block that names the usage, the algorithm and the length
 * of the key it makes, so one transaction gives a different key for each of them.
 */
public final class AesDukptCrypto {

    /** The key serial number: the eight byte initial key id and the four byte counter. */
    private static final int KSN_LENGTH = 12;

    private static final int INITIAL_KEY_ID_LENGTH = 8;

    private static final int USAGE_KEY_DERIVATION = 0x8000;
    private static final int USAGE_INITIAL_KEY = 0x8001;

    /** What the MAC working key is for, with the usage indicator the standard gives it. */
    public enum MacUsage {
        GENERATION(0x2000),
        VERIFICATION(0x2001),
        BOTH(0x2002);

        private final int indicator;

        MacUsage(int indicator) {
            this.indicator = indicator;
        }
    }

    /** The type of a derived key, with the algorithm indicator the standard gives it. */
    public enum KeyType {
        TDES_2KEY(0, 16),
        TDES_3KEY(1, 24),
        AES_128(2, 16),
        AES_192(3, 24),
        AES_256(4, 32);

        private final int indicator;
        private final int length;

        KeyType(int indicator, int length) {
            this.indicator = indicator;
            this.length = length;
        }

        private static KeyType ofAesKey(byte[] key) {
            return switch (key.length) {
                case 16 -> AES_128;
                case 24 -> AES_192;
                case 32 -> AES_256;
                default -> throw new IllegalArgumentException("BDK must be a 16, 24 or 32-byte AES key");
            };
        }
    }

    private AesDukptCrypto() {
    }

    /** The initial key of the device the key serial number names. */
    public static byte[] deriveInitialKey(byte[] bdk, String ksnHex) {
        byte[] initialKeyId = Arrays.copyOf(ksn(ksnHex), INITIAL_KEY_ID_LENGTH);
        return deriveKey(bdk, USAGE_INITIAL_KEY, KeyType.ofAesKey(bdk), initialKeyId);
    }

    /**
     * The derivation key of the transaction, by walking the set counter bits from the most to
     * the least significant.
     */
    public static byte[] deriveTransactionKey(byte[] bdk, String ksnHex) {
        byte[] ksn = ksn(ksnHex);
        int counter = ByteBuffer.wrap(ksn).getInt(INITIAL_KEY_ID_LENGTH);
        if (counter == 0) {
            throw new IllegalArgumentException("KSN transaction counter must be non-zero");
        }
        KeyType type = KeyType.ofAesKey(bdk);
        byte[] key = deriveInitialKey(bdk, ksnHex);
        int walked = 0;
        for (int mask = 1 << 31; mask != 0; mask >>>= 1) {
            if ((counter & mask) != 0) {
                walked |= mask;
                key = deriveKey(key, USAGE_KEY_DERIVATION, type, transactionId(ksn, walked));
            }
        }
        return key;
    }

    /** The MAC working key of the transaction, of the usage and the type the caller names. */
    public static byte[] macKey(byte[] bdk, String ksnHex, MacUsage usage, KeyType type) {
        byte[] ksn = ksn(ksnHex);
        int counter = ByteBuffer.wrap(ksn).getInt(INITIAL_KEY_ID_LENGTH);
        return deriveKey(deriveTransactionKey(bdk, ksnHex), usage.indicator, type,
                transactionId(ksn, counter));
    }

    /** Enciphers one derivation block for every sixteen bytes of the key, and cuts to its length. */
    private static byte[] deriveKey(byte[] key, int usage, KeyType type, byte[] id) {
        byte[] derived = new byte[0];
        for (int block = 1; derived.length < type.length; block++) {
            byte[] data = ByteBuffer.allocate(16)
                    .put((byte) 1)
                    .put((byte) block)
                    .putShort((short) usage)
                    .putShort((short) type.indicator)
                    .putShort((short) (type.length * 8))
                    .put(id)
                    .array();
            derived = Bytes.concat(derived, Ciphers.aesEcbEncrypt(data, key));
        }
        return Arrays.copyOf(derived, type.length);
    }

    /** The right half of the initial key id, and the counter. */
    private static byte[] transactionId(byte[] ksn, int counter) {
        return ByteBuffer.allocate(8).put(ksn, 4, 4).putInt(counter).array();
    }

    private static byte[] ksn(String ksnHex) {
        if (ksnHex == null || ksnHex.length() != KSN_LENGTH * 2) {
            throw new IllegalArgumentException(
                    "the KSN of an AES BDK must be 24 hex characters (12 bytes)");
        }
        return HexFormat.of().parseHex(ksnHex);
    }
}
