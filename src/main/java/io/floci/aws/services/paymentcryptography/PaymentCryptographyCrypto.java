package io.floci.aws.services.paymentcryptography;


import io.floci.aws.services.paymentcryptography.crypto.BlockMode;
import io.floci.aws.services.paymentcryptography.crypto.Bytes;
import io.floci.aws.services.paymentcryptography.crypto.Ciphers;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * The cryptography a key record needs: its material, its check value, and the operations the
 * data plane performs with it.
 *
 * <p>The check value of an AES key is the leftmost three bytes of the CMAC of
 * sixteen zero bytes under the key. That is what the service computes for a
 * CMAC check value, and what the reference implementation its samples use
 * computes.
 *
 * <p>The data plane encrypts with AES or Triple DES in CBC mode and pads no data, so the
 * caller supplies whole blocks and the ciphertext is as long as the plaintext it holds, and
 * answers with the initialization vector and the ciphertext in one blob. The MAC is the CMAC of
 * the message under the key, cut to the length the caller asks for.
 */
final class PaymentCryptographyCrypto {

    private static final byte[] ZERO_BLOCK = new byte[16];

    /** The message the check value of a keyed hash key is taken over: none at all. */
    private static final byte[] EMPTY_MESSAGE = new byte[0];

    /** The hexadecimal the key material is written in. */
    private static final HexFormat HEX = HexFormat.of();

    /** The hexadecimal a check value is written in: the capitals the reference writes it in. */
    private static final HexFormat HEX_UPPER = HexFormat.of().withUpperCase();

    /** The block size of AES, in bytes. */
    private static final int BLOCK = 16;

    /** The block size of Triple DES, in bytes. */
    private static final int TDES_BLOCK = 8;

    /**
     * The reduction constant of the sixteen-byte block: the exclusive-or of the whole
     * block with the value, which is the one Rijndael's doubling uses.
     */
    private static final byte[] AES_RB = {
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0x87};

    /**
     * The reduction constant of the eight-byte block: the exclusive-or of the whole block
     * with the value, which is the one the sixty-four bit doubling uses.
     */
    private static final byte[] TDES_RB = {0, 0, 0, 0, 0, 0, 0, (byte) 0x1b};

    /** The initialization vector of a CBC encryption, in bytes. */
    private static final int IV_LENGTH = 16;

    /** The initialization vector of a Triple DES CBC encryption, in bytes. */
    private static final int TDES_IV_LENGTH = 8;

    /** The initial value of a key wrap, which the standard gives as it. */
    private static final byte[] INITIAL_VALUE = {
            (byte) 0xa6, (byte) 0xa6, (byte) 0xa6, (byte) 0xa6,
            (byte) 0xa6, (byte) 0xa6, (byte) 0xa6, (byte) 0xa6};

    private PaymentCryptographyCrypto() {
    }

    /** Fresh material of the algorithm's length, as hexadecimal. */
    static String randomMaterialHex(PaymentCryptographyKeyAlgorithm algorithm, SecureRandom random) {
        byte[] material = new byte[algorithm.bytes];
        random.nextBytes(material);
        return toHex(material);
    }

    /** Fresh AES-256 material, as hexadecimal. */
    static String randomAes256Hex(SecureRandom random) {
        return randomMaterialHex(PaymentCryptographyKeyAlgorithm.AES_256, random);
    }

    /**
     * The check value of a key of that algorithm.
     *
     * <p>A TDES key's value is the ANSI X9.24 one: the leftmost three bytes of encrypting
     * eight zero bytes with the key. An AES key's value is the leftmost three bytes of the
     * CMAC of sixteen zero bytes under it.
     */
    static String checkValue(String keyHex, PaymentCryptographyKeyAlgorithm algorithm) {
        byte[] key = fromHex(keyHex);
        return HEX_UPPER.formatHex(checkValueBytes(key, algorithm));
    }

    /**
     * The check value of a key of that algorithm, from the key's bytes.
     *
     * <p>The value is the leftmost three bytes of the mac the reference's terminology names
     * for the key's family: the CMAC of sixteen zero bytes under an AES key, the ANSI X9.24
     * value of eight zero bytes under a Triple DES one, and the keyed hash of a zero-length
     * message under a keyed hash key, whose kind of check value the reference's model names
     * as the hash.
     */
    static byte[] checkValueBytes(byte[] key, PaymentCryptographyKeyAlgorithm algorithm) {
        byte[] mac = macForCheckValue(key, algorithm);
        byte[] value = new byte[3];
        System.arraycopy(mac, 0, value, 0, 3);
        return value;
    }

    /**
     * The mac the check value of a key is taken from.
     *
     * <p>The reference's terminology names the message each family's check value is taken
     * over: sixteen zero bytes for the CMAC of an AES key, eight zero bytes for the ANSI
     * X9.24 value of a Triple DES one, and a zero-length message for the keyed hash of a
     * keyed hash key.
     */
    private static byte[] macForCheckValue(byte[] key, PaymentCryptographyKeyAlgorithm algorithm) {
        if (algorithm.hmac()) {
            return Ciphers.hmac(key, EMPTY_MESSAGE, Ciphers.digestOf(algorithm.hash));
        }
        return algorithm.aes
                ? cmac(key, ZERO_BLOCK)
                : tdesEcbEncrypt(new byte[8], key);
    }

    /** The check value of a key of that algorithm, from the key's bytes. */
    static String checkValue(byte[] key, PaymentCryptographyKeyAlgorithm algorithm) {
        return HEX_UPPER.formatHex(checkValueBytes(key, algorithm));
    }

    /** The check value of an AES key: the leftmost three bytes of the CMAC of sixteen zero bytes. */
    static String checkValue(String keyHex) {
        byte[] mac = cmac(fromHex(keyHex), ZERO_BLOCK);
        byte[] value = new byte[3];
        System.arraycopy(mac, 0, value, 0, 3);
        return HEX_UPPER.formatHex(value);
    }

    /**
     * The Triple DES encryption of one block under a key, in ECB mode.
     *
     * <p>The check value of a Triple DES key is the leftmost three bytes of the encrypted
     * zeroes, so the block is encrypted and the first three bytes are taken.
     *
     * <p>BouncyCastle's cipher is used rather than the JCE's, whose Triple DES is not
     * registered in the native image: a request that needs it there hangs until the job
     * is cancelled at its timeout.
     *
     * @param block8 the eight-byte block to encrypt
     * @param key the key, sixteen or twenty-four bytes
     * @return the encrypted bytes
     */
    private static byte[] tdesEcbEncrypt(byte[] block8, byte[] key) {
        return Ciphers.tdes2Encrypt(block8, key);
    }

    /**
     * The AES-CMAC of a message under a key, as RFC 4493 computes it.
     *
     * <p>The message is split into blocks of sixteen bytes. The last block is the one that is
     * padded, unless the message fills it exactly, and it is exclusive-ored with the first
     * subkey when it is whole and with the second when it is padded.
     */
    static byte[] cmac(byte[] key, byte[] message) {
        return cmac(key, message, BLOCK, AES_RB, Ciphers::aesEcbEncrypt);
    }

    /**
     * The CMAC of a message under a Triple DES key.
     *
     * <p>The same algorithm over the eight-byte block of Triple DES, with the reduction
     * constant that goes with a sixty-four bit block, so the mac is eight bytes long.
     */
    static byte[] cmacTdes(byte[] key, byte[] message) {
        return cmac(key, message, TDES_BLOCK, TDES_RB, Ciphers::tdes2Encrypt);
    }

    /**
     * The CMAC of a message under a key, over the block of the cipher the key is for.
     *
     * <p>The message is split into blocks of the cipher's own size. The last block is the one
     * that is padded, unless the message fills it exactly, and it is exclusive-ored with the
     * first subkey when it is whole and with the second when it is padded.
     *
     * @param key the key the mac is computed under
     * @param message the message the mac is computed over
     * @param blockSize the block of the cipher, in bytes
     * @param rb the reduction constant that goes with the block
     * @param encrypt the encryption of one block under a key
     * @return the mac
     */
    private static byte[] cmac(byte[] key, byte[] message, int blockSize, byte[] rb,
            BlockEncrypt encrypt) {
        byte[][] subkeys = cmacSubkeys(key, blockSize, rb, encrypt);
        byte[] k1 = subkeys[0];
        byte[] k2 = subkeys[1];
        int blocks = Math.max(1, (message.length + blockSize - 1) / blockSize);
        byte[] last = new byte[blockSize];
        int lastLength = message.length - (blocks - 1) * blockSize;
        System.arraycopy(message, (blocks - 1) * blockSize, last, 0, lastLength);
        if (lastLength == blockSize) {
            last = Ciphers.xor(last, k1);
        } else {
            // The padding of a partial block is a one bit and zeroes, as the standard says.
            last[lastLength] = (byte) 0x80;
            last = Ciphers.xor(last, k2);
        }
        byte[] state = new byte[blockSize];
        for (int i = 0; i < blocks - 1; i++) {
            byte[] block = new byte[blockSize];
            System.arraycopy(message, i * blockSize, block, 0, blockSize);
            state = encrypt.encrypt(Ciphers.xor(state, block), key);
        }
        return encrypt.encrypt(Ciphers.xor(state, last), key);
    }

    /**
     * The two CMAC subkeys of a key: the first and the second.
     *
     * <p>The first is the block cipher's output over a zero block, shifted left by one bit,
     * with the reduction constant exclusive-ored in when the shift carried out of the top,
     * and the second is the first shifted the same way.
     *
     * @param key the key the subkeys are of
     * @param blockSize the block of the cipher, in bytes
     * @param rb the reduction constant that goes with the block
     * @param encrypt the encryption of one block under a key
     * @return the two subkeys
     */
    private static byte[][] cmacSubkeys(byte[] key, int blockSize, byte[] rb, BlockEncrypt encrypt) {
        byte[] k1 = shiftLeft(encrypt.encrypt(new byte[blockSize], key), rb);
        return new byte[][] {k1, shiftLeft(k1, rb)};
    }

    /**
     * The two CMAC subkeys of an AES key: the first and the second.
     *
     * <p>The key derivation of a TR-31 block is seeded with one of them, so they are
     * wanted on their own.
     */
    static byte[][] cmacSubkeys(byte[] key) {
        return cmacSubkeys(key, BLOCK, AES_RB, Ciphers::aesEcbEncrypt);
    }

    /**
     * The two CMAC subkeys of a Triple DES key: the first and the second.
     *
     * <p>The same rule over the eight-byte block of Triple DES, with the reduction
     * constant that goes with a sixty-four bit block.
     */
    static byte[][] cmacSubkeysTdes(byte[] key) {
        return cmacSubkeys(key, TDES_BLOCK, TDES_RB, Ciphers::tdes2Encrypt);
    }

    /** The encryption of one block under a key. */
    interface BlockEncrypt {
        /**
         * The encryption of one block.
         *
         * @param block the block to encrypt
         * @param key the key to encrypt it under
         * @return the encrypted block
         */
        byte[] encrypt(byte[] block, byte[] key);
    }

    /**
     * A block shifted left by one bit, with Rijndael's Rb exclusive-ored in when the shift
     * carried out of the top.
     */
    private static byte[] shiftLeft(byte[] block, byte[] rb) {
        byte[] out = new byte[block.length];
        int carry = 0;
        for (int i = block.length - 1; i >= 0; i--) {
            // The bit that falls off the top of the block comes from the
            // byte above it, so the carry travels down the block.
            int nextCarry = (block[i] & 0x80) != 0 ? 1 : 0;
            out[i] = (byte) (((block[i] << 1) | carry) & 0xff);
            carry = nextCarry;
        }
        if ((block[0] & 0x80) != 0) {
            for (int i = 0; i < out.length; i++) {
                out[i] ^= rb[i % rb.length];
            }
        }
        return out;
    }

    /**
     * The ciphertext of a plaintext under a key, in the chaining mode.
     *
     * @param key the key
     * @param plaintext the bytes to encrypt
     * @param initializationVector the vector to encrypt under, or null for the zero vector
     * @return the encrypted bytes
     */
    static byte[] encryptCbc(byte[] key, byte[] plaintext, byte[] initializationVector) {
        return encrypt(key, plaintext, initializationVector, BlockMode.CBC);
    }

    /**
     * The plaintext of a ciphertext the service encrypted, in the chaining mode.
     *
     * @param key the key
     * @param ciphertext the encrypted bytes
     * @param initializationVector the vector to decrypt under, or null for the zero vector
     * @return the plaintext
     */
    static byte[] decryptCbc(byte[] key, byte[] ciphertext, byte[] initializationVector) {
        return decrypt(key, ciphertext, initializationVector, BlockMode.CBC);
    }

    /**
     * The ciphertext of a plaintext under a Triple DES key, in the chaining mode.
     *
     * @param key the key
     * @param plaintext the bytes to encrypt
     * @param initializationVector the vector to encrypt under, or null for the zero vector
     * @return the encrypted bytes
     */
    static byte[] tdesCbcEncrypt(byte[] key, byte[] plaintext, byte[] initializationVector) {
        return tdesEncrypt(key, plaintext, initializationVector, BlockMode.CBC);
    }

    /**
     * The plaintext of a ciphertext the service encrypted under a Triple DES key, in the
     * chaining mode.
     *
     * @param key the key
     * @param ciphertext the encrypted bytes
     * @param initializationVector the vector to decrypt under, or null for the zero vector
     * @return the plaintext
     */
    static byte[] tdesCbcDecrypt(byte[] key, byte[] ciphertext, byte[] initializationVector) {
        return tdesDecrypt(key, ciphertext, initializationVector, BlockMode.CBC);
    }

    /**
     * The ciphertext of a plaintext under a key, with the initialization vector the request
     * names.
     *
     * <p>A request that names a vector gets the ciphertext under it, so two parties that
     * agree on the vector can read each other's ciphertext. A request that names none gets a
     * zero vector, which is what the reference uses.
     *
     * @param key the key
     * @param plaintext the bytes to encrypt
     * @param initializationVector the vector to encrypt under, or null for the zero vector
     * @param mode the block cipher mode the request names
     * @return the encrypted bytes
     */
    static byte[] encrypt(byte[] key, byte[] plaintext, byte[] initializationVector,
                          BlockMode mode) {
        return Ciphers.aesEncrypt(plaintext, key,
                vector(initializationVector, IV_LENGTH, mode), mode);
    }

    /**
     * The plaintext of a ciphertext the service encrypted.
     *
     * <p>The ciphertext is decrypted under the vector the request names. The cipher pads no
     * data, so a ciphertext that is not a whole number of blocks does not decrypt, and a
     * ciphertext that is not the key's does not decrypt either.
     *
     * @param key the key
     * @param ciphertext the encrypted bytes
     * @param initializationVector the vector to decrypt under, or null for the zero vector
     * @param mode the block cipher mode the request names
     * @return the plaintext
     */
    static byte[] decrypt(byte[] key, byte[] ciphertext, byte[] initializationVector,
                          BlockMode mode) {
        return Ciphers.aesDecrypt(ciphertext, key,
                vector(initializationVector, IV_LENGTH, mode), mode);
    }

    /**
     * The ciphertext of a plaintext under a Triple DES key, with the initialization vector the
     * request names.
     *
     * <p>The cipher pads no data, so the caller supplies whole blocks of eight bytes, and the
     * ciphertext is as long as the plaintext it holds. A two-key key is used under the three keys
     * it holds, as the cipher takes them.
     *
     * @param key the key
     * @param plaintext the bytes to encrypt
     * @param initializationVector the vector to encrypt under, or null for the zero vector
     * @param mode the block cipher mode the request names
     * @return the encrypted bytes
     */
    static byte[] tdesEncrypt(byte[] key, byte[] plaintext, byte[] initializationVector,
                              BlockMode mode) {
        return Ciphers.tdesEncrypt(plaintext, key,
                vector(initializationVector, TDES_IV_LENGTH, mode), mode);
    }

    /**
     * The plaintext of a ciphertext the service encrypted under a Triple DES key.
     *
     * @param key the key
     * @param ciphertext the encrypted bytes
     * @param initializationVector the vector to decrypt under, or null for the zero vector
     * @param mode the block cipher mode the request names
     * @return the plaintext
     */
    static byte[] tdesDecrypt(byte[] key, byte[] ciphertext, byte[] initializationVector,
                              BlockMode mode) {
        return Ciphers.tdesDecrypt(ciphertext, key,
                vector(initializationVector, TDES_IV_LENGTH, mode), mode);
    }

    /**
     * The AES encryption of data under a key and an initialization vector, without
     * padding: the vector is the length of the data's block size already.
     */
    static byte[] aesCbcEncrypt(byte[] key, byte[] iv, byte[] data) {
        return Ciphers.aesCbcEncrypt(data, key, iv);
    }

    /** The AES-CBC decryption of data under a key and an initialization vector, without padding. */
    static byte[] aesCbcDecrypt(byte[] key, byte[] iv, byte[] data) {
        try {
            return Ciphers.aesCbcDecrypt(data, key, iv);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the data did not decrypt under the key", e);
        }
    }

    /** The vector a cipher starts from, the zero vector when the request names none. */
    private static byte[] vector(byte[] initializationVector, int length, BlockMode mode) {
        if (!mode.takesVector()) {
            // The mode enciphers every block on its own, so it has no vector to start from.
            return null;
        }
        if (initializationVector == null) {
            return new byte[length];
        }
        if (initializationVector.length != length) {
            throw new IllegalArgumentException("the initialization vector is "
                    + initializationVector.length + " bytes; it is " + length);
        }
        return initializationVector.clone();
    }

    /** The vector a cipher starts from, the zero vector when the request names none. */
    private static byte[] vector(byte[] initializationVector, int length) {
        return vector(initializationVector, length, BlockMode.CBC);
    }

    /**
     * The key wrap of RFC 3394: a plaintext wrapped under a key, with the check that says the
     * key was the right one.
     */
    static byte[] keyWrap(byte[] key, byte[] plaintext) {
        byte[] a = INITIAL_VALUE.clone();
        byte[][] r = split(plaintext, 8);
        int n = r.length;
        for (int j = 0; j < 6; j++) {
            for (int i = 0; i < n; i++) {
                byte[] block = Bytes.concat(a, r[i]);
                byte[] encrypted = Ciphers.aesEcbEncrypt(block, key);
                a = Arrays.copyOfRange(encrypted, 0, 8);
                r[i] = Arrays.copyOfRange(encrypted, 8, encrypted.length);
                a = Ciphers.xor(a, counter(j, n, i));
            }
        }
        byte[] out = new byte[8 + plaintext.length];
        System.arraycopy(a, 0, out, 0, 8);
        for (int i = 0; i < n; i++) {
            System.arraycopy(r[i], 0, out, 8 + i * 8, 8);
        }
        return out;
    }

    /**
     * The plaintext of a key wrap, or null when the wrapping key was not the right one.
     */
    static byte[] keyUnwrap(byte[] key, byte[] wrapped) {
        if (wrapped.length < 16 || (wrapped.length - 8) % 8 != 0) {
            return null;
        }
        byte[] a = Arrays.copyOfRange(wrapped, 0, 8);
        byte[][] r = split(Arrays.copyOfRange(wrapped, 8, wrapped.length), 8);
        int n = r.length;
        for (int j = 5; j >= 0; j--) {
            for (int i = n - 1; i >= 0; i--) {
                byte[] block = Bytes.concat(Ciphers.xor(a, counter(j, n, i)), r[i]);
                byte[] decrypted = Ciphers.aesEcbDecrypt(block, key);
                a = Arrays.copyOfRange(decrypted, 0, 8);
                r[i] = Arrays.copyOfRange(decrypted, 8, decrypted.length);
            }
        }
        byte[] check = INITIAL_VALUE;
        byte[] out = new byte[wrapped.length - 8];
        for (int i = 0; i < n; i++) {
            System.arraycopy(r[i], 0, out, i * 8, 8);
        }
        return Arrays.equals(a, check) ? out : null;
    }

    /**
     * The wrap counter of the block at {@code index} of a wrap of {@code n} blocks: the
     * standard's {@code t}, which is the round times the number of blocks and the block.
     */
    private static byte[] counter(int round, int n, int index) {
        byte[] value = new byte[8];
        value[7] = (byte) (round * n + index + 1);
        return value;
    }

    private static byte[][] split(byte[] bytes, int size) {
        int count = bytes.length / size;
        byte[][] out = new byte[count][];
        for (int i = 0; i < count; i++) {
            out[i] = Arrays.copyOfRange(bytes, i * size, (i + 1) * size);
        }
        return out;
    }

    /** One block of AES in ECB mode. */
    static byte[] aesEcbEncrypt(byte[] input, byte[] key) {
        return Ciphers.aesEcbEncrypt(input, key);
    }

    static String toHex(byte[] bytes) {
        return HEX.formatHex(bytes);
    }

    static byte[] fromHex(String hex) {
        return HEX.parseHex(hex);
    }
}
