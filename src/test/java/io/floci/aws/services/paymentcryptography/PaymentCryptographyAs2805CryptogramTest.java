package io.floci.aws.services.paymentcryptography;

import io.floci.aws.services.paymentcryptography.crypto.Bytes;
import io.floci.aws.services.paymentcryptography.crypto.Ciphers;
import io.floci.aws.services.paymentcryptography.crypto.ConcatKdf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The AS2805 key cryptogram.
 *
 * <p>The cryptogram is this emulator's own construction, so the tests here are about the
 * rules it has to follow: a cryptogram opens under the key it was wrapped under and under
 * the variant it was bound to, and a cryptogram that was changed in any way does not open
 * at all.
 */
class PaymentCryptographyAs2805CryptogramTest {

    /** The hexadecimal the cryptograms are written in. */
    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    /** The variant the PIN encryption key is bound to. */
    private static final int PIN_VARIANT = 0x1C;

    /** The variant the data encryption key is bound to. */
    private static final int DATA_VARIANT = 0x16;

    /** The length of the marker, in bytes. */
    private static final int MARKER_BYTES = 4;

    /** The length of the initialization vector, in bytes: the Triple DES block size. */
    private static final int IV_BYTES = 8;

    /** The length of the tag, in bytes. */
    private static final int TAG_BYTES = 32;

    /** The byte the key the cryptogram carries starts at. */
    private static final int KEY_SEED = 0x00;

    /** The byte the other key the cryptogram carries starts at. */
    private static final int OTHER_KEY_SEED = 0x10;

    /** The byte the wrapping key starts at. */
    private static final int WRAPPING_KEY_SEED = 0xF0;

    /** The byte the other wrapping key starts at. */
    private static final int OTHER_WRAPPING_KEY_SEED = 0x20;

    @ParameterizedTest
    @EnumSource(value = PaymentCryptographyKeyAlgorithm.class,
            names = {"TDES_2KEY", "TDES_3KEY"})
    void aCryptogramComesBackUnderTheKeyItWasWrappedUnder(PaymentCryptographyKeyAlgorithm algorithm) {
        String key = keyOf(algorithm.bytes(), KEY_SEED);
        String wrappingKey = keyOf(algorithm.bytes(), WRAPPING_KEY_SEED);

        String cryptogram = wrap(key, PIN_VARIANT, algorithm, wrappingKey);

        byte[] clear = unwrap(cryptogram, PIN_VARIANT, algorithm, wrappingKey);

        assertArrayEquals(PaymentCryptographyCrypto.fromHex(key), clear);
    }

    @ParameterizedTest
    @ValueSource(strings = {"marker", "ciphertext", "tag"})
    void aCryptogramThatWasChangedDoesNotOpen(String part) {
        PaymentCryptographyKeyAlgorithm algorithm = PaymentCryptographyKeyAlgorithm.TDES_3KEY;
        String key = keyOf(algorithm.bytes(), KEY_SEED);
        String wrappingKey = keyOf(algorithm.bytes(), WRAPPING_KEY_SEED);
        String cryptogram = wrap(key, PIN_VARIANT, algorithm, wrappingKey);

        String changed = changed(cryptogram, atOf(part, cryptogram));

        assertThrows(IllegalArgumentException.class,
                () -> unwrap(changed, PIN_VARIANT, algorithm, wrappingKey));
    }

    @Test
    void aCryptogramThatCarriesAnotherKeysCiphertextDoesNotOpen() {
        // The check value inside the cryptogram is the check value of the key the
        // ciphertext carries, so a ciphertext of another key passes it. The tag is over the
        // ciphertext, so the substitution is caught.
        PaymentCryptographyKeyAlgorithm algorithm = PaymentCryptographyKeyAlgorithm.TDES_3KEY;
        String wrappingKey = keyOf(algorithm.bytes(), WRAPPING_KEY_SEED);
        String cryptogram = wrap(keyOf(algorithm.bytes(), KEY_SEED), PIN_VARIANT, algorithm,
                wrappingKey);
        String other = wrap(keyOf(algorithm.bytes(), OTHER_KEY_SEED), PIN_VARIANT, algorithm,
                wrappingKey);

        String spliced = splice(cryptogram, other);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> unwrap(spliced, PIN_VARIANT, algorithm, wrappingKey));

        assertEquals("the cryptogram did not open under the wrapping key", refused.getMessage());
    }

    @Test
    void aCryptogramUnderOneVariantDoesNotOpenUnderAnother() {
        // The tag is over the variant, so a cryptogram bound to one purpose does not open
        // under another even though the key it carries is the same.
        PaymentCryptographyKeyAlgorithm algorithm = PaymentCryptographyKeyAlgorithm.TDES_3KEY;
        String key = keyOf(algorithm.bytes(), KEY_SEED);
        String wrappingKey = keyOf(algorithm.bytes(), WRAPPING_KEY_SEED);
        String cryptogram = wrap(key, PIN_VARIANT, algorithm, wrappingKey);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> unwrap(cryptogram, DATA_VARIANT, algorithm, wrappingKey));

        assertEquals("the cryptogram did not open under the wrapping key", refused.getMessage());
    }

    @Test
    void aCryptogramWhoseAlgorithmWasChangedDoesNotOpen() {
        // The tag is over the algorithm as well, so a cryptogram that names another
        // algorithm does not open under it.
        PaymentCryptographyKeyAlgorithm algorithm = PaymentCryptographyKeyAlgorithm.TDES_3KEY;
        String key = keyOf(algorithm.bytes(), KEY_SEED);
        String wrappingKey = keyOf(algorithm.bytes(), WRAPPING_KEY_SEED);
        String cryptogram = wrap(key, PIN_VARIANT, algorithm, wrappingKey);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> unwrap(cryptogram, PIN_VARIANT, PaymentCryptographyKeyAlgorithm.TDES_2KEY,
                        wrappingKey));

        assertEquals("the cryptogram did not open under the wrapping key", refused.getMessage());
    }

    @Test
    void aCryptogramUnderOneWrappingKeyDoesNotOpenUnderAnother() {
        PaymentCryptographyKeyAlgorithm algorithm = PaymentCryptographyKeyAlgorithm.TDES_3KEY;
        String key = keyOf(algorithm.bytes(), KEY_SEED);
        String wrappingKey = keyOf(algorithm.bytes(), WRAPPING_KEY_SEED);
        String cryptogram = wrap(key, PIN_VARIANT, algorithm, wrappingKey);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> unwrap(cryptogram, PIN_VARIANT, algorithm,
                        keyOf(algorithm.bytes(), OTHER_WRAPPING_KEY_SEED)));

        assertEquals("the cryptogram did not open under the wrapping key", refused.getMessage());
    }

    @Test
    void twoCryptogramsOfTheSameKeyAreNotTheSameBytes() {
        // The vector is fresh for every cryptogram, so the same key under the same wrapping
        // key does not give the same bytes twice.
        PaymentCryptographyKeyAlgorithm algorithm = PaymentCryptographyKeyAlgorithm.TDES_3KEY;
        String key = keyOf(algorithm.bytes(), KEY_SEED);
        String wrappingKey = keyOf(algorithm.bytes(), WRAPPING_KEY_SEED);

        String first = wrap(key, PIN_VARIANT, algorithm, wrappingKey);
        String second = wrap(key, PIN_VARIANT, algorithm, wrappingKey);

        assertNotEquals(first, second);
    }

    @Test
    void aCryptogramThatIsNotHexadecimalIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> unwrap("not hexadecimal", PIN_VARIANT, PaymentCryptographyKeyAlgorithm.TDES_3KEY,
                        keyOf(PaymentCryptographyKeyAlgorithm.TDES_3KEY.bytes(), WRAPPING_KEY_SEED)));
    }

    /**
     * The cryptogram of a key under a wrapping key.
     *
     * <p>The cryptogram is written under Triple DES, the cipher AS2805 uses.
     *
     * @param key the key that is carried, in hexadecimal
     * @param variant the variant the key is bound to
     * @param algorithm the algorithm of the key
     * @param wrappingKey the key the cryptogram is wrapped under, in hexadecimal
     * @return the cryptogram, in hexadecimal
     */
    private static String wrap(String key, int variant, PaymentCryptographyKeyAlgorithm algorithm,
                               String wrappingKey) {
        return PaymentCryptographyAs2805Cryptogram.wrap(
                PaymentCryptographyCrypto.fromHex(key), variant, algorithm,
                PaymentCryptographyCrypto.fromHex(wrappingKey));
    }

    /**
     * The key a cryptogram opens under.
     *
     * @param cryptogram the cryptogram, in hexadecimal
     * @param variant the variant the key is bound to
     * @param algorithm the algorithm of the key
     * @param wrappingKey the key the cryptogram is wrapped under, in hexadecimal
     * @return the clear key
     */
    private static byte[] unwrap(String cryptogram, int variant,
                                 PaymentCryptographyKeyAlgorithm algorithm, String wrappingKey) {
        return PaymentCryptographyAs2805Cryptogram.unwrap(cryptogram, variant, algorithm,
                PaymentCryptographyCrypto.fromHex(wrappingKey));
    }

    /**
     * A key of the given length, in hexadecimal.
     *
     * <p>The seed tells the key apart from the other keys of the same length, so a key and
     * the wrapping key that carries it are never the same bytes.
     *
     * @param length the length of the key, in bytes
     * @param seed the byte the key starts at
     * @return the key
     */
    private static String keyOf(int length, int seed) {
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < length; i++) {
            hex.append(String.format("%02X", (seed + i) & 0xFF));
        }
        return hex.toString();
    }

    /**
     * The layout the service publishes is the layout the cryptogram has.
     *
     * <p>The service publishes the bytes of the cryptogram, so that another producer can
     * match them: the marker, the vector, the body and the tag, and the two labels the
     * derived keys are made under. The test reads the cryptogram the way another producer
     * would, so that the published layout and the bytes cannot drift apart.
     */
    @Test
    void theCryptogramHasThePublishedLayout() throws GeneralSecurityException {
        String key = keyOf(PaymentCryptographyKeyAlgorithm.TDES_2KEY.bytes(), KEY_SEED);
        String wrappingKey = keyOf(PaymentCryptographyKeyAlgorithm.TDES_3KEY.bytes(),
                WRAPPING_KEY_SEED);

        String cryptogram = PaymentCryptographyAs2805Cryptogram.wrap(
                PaymentCryptographyCrypto.fromHex(key), DATA_VARIANT,
                PaymentCryptographyKeyAlgorithm.TDES_2KEY,
                PaymentCryptographyCrypto.fromHex(wrappingKey));

        // "HDC2" || IV (8 bytes) || body || tag (32 bytes), in upper-case hexadecimal: the
        // marker is the four bytes of the text, so the cryptogram opens with their hex.
        assertTrue(cryptogram.startsWith("48444332"), cryptogram);
        assertEquals(cryptogram.toUpperCase(), cryptogram);
        byte[] bytes = HEX.parseHex(cryptogram);
        byte[] iv = Arrays.copyOfRange(bytes, MARKER_BYTES, MARKER_BYTES + IV_BYTES);
        byte[] body = Arrays.copyOfRange(bytes, MARKER_BYTES + IV_BYTES, bytes.length - TAG_BYTES);
        byte[] tag = Arrays.copyOfRange(bytes, bytes.length - TAG_BYTES, bytes.length);
        // The body is the padded key and its check value, so it is a whole number of
        // Triple DES blocks.
        assertEquals(0, body.length % 8);

        // The tag is an HMAC over the marker, the algorithm, the variant, the vector and
        // the body, under the key derived with the published label.
        byte[] authenticationKey = ConcatKdf.derive("SHA_256",
                PaymentCryptographyCrypto.fromHex(wrappingKey),
                "floci AS2805 authentication".getBytes(StandardCharsets.US_ASCII), TAG_BYTES);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(authenticationKey, "HmacSHA256"));
        byte[] authenticated = Bytes.concat("HDC2".getBytes(StandardCharsets.US_ASCII),
                "TDES_2KEY".getBytes(StandardCharsets.US_ASCII), new byte[] {(byte) DATA_VARIANT},
                iv, body);
        assertArrayEquals(mac.doFinal(authenticated), tag);

        // The body is the padded key and its check value, under the key derived with the
        // other published label.
        byte[] encryptionKey = ConcatKdf.derive("SHA_256",
                PaymentCryptographyCrypto.fromHex(wrappingKey),
                "floci AS2805 encryption".getBytes(StandardCharsets.US_ASCII),
                PaymentCryptographyKeyAlgorithm.TDES_3KEY.bytes());
        byte[] plain = Ciphers.tdesCbcDecrypt(body,
                Ciphers.widenTdesKey(encryptionKey), iv);
        byte[] carried = Bytes.pkcs7Unpad(plain, 8);
        assertEquals(key.length() / 2 + 3, carried.length);
        // The key the cryptogram carries is the key with the variant exclusive-ored into
        // its first byte, and the rest of it is untouched.
        byte[] clear = PaymentCryptographyCrypto.fromHex(key);
        byte[] bound = clear.clone();
        bound[0] ^= (byte) DATA_VARIANT;
        assertArrayEquals(bound, Arrays.copyOfRange(carried, 0, bound.length));
        // The check value inside the cryptogram is the key's own, the one before the
        // variant was exclusive-ored into it.
        assertEquals(PaymentCryptographyCrypto.checkValue(key,
                PaymentCryptographyKeyAlgorithm.TDES_2KEY),
                HEX.formatHex(Arrays.copyOfRange(carried, carried.length - 3, carried.length)));
    }

    /**
     * The byte a part of the cryptogram is at.
     *
     * @param part the part of the cryptogram
     * @param cryptogram the cryptogram, in hexadecimal
     * @return the byte, counting from the front
     */
    private static int atOf(String part, String cryptogram) {
        return switch (part) {
            case "marker" -> 0;
            case "ciphertext" -> MARKER_BYTES + IV_BYTES;
            case "tag" -> HEX.parseHex(cryptogram).length - 1;
            default -> throw new IllegalArgumentException("no part named " + part);
        };
    }

    /**
     * The cryptogram with one of its bytes changed.
     *
     * @param cryptogram the cryptogram, in hexadecimal
     * @param at the byte that is changed, counting from the front
     * @return the changed cryptogram
     */
    private static String changed(String cryptogram, int at) {
        byte[] bytes = HEX.parseHex(cryptogram);
        bytes[at] = (byte) (bytes[at] ^ 0x01);
        return HEX.formatHex(bytes);
    }

    /**
     * One cryptogram with the encrypted part of another one.
     *
     * <p>The marker and the tag are the first one's, and the vector and the ciphertext are
     * the second one's, so the ciphertext is not the one the tag was made over. The
     * ciphertext decrypts under the first cryptogram's own vector, because the second
     * cryptogram carries its own.
     *
     * @param cryptogram the cryptogram the marker and the tag come from
     * @param other the cryptogram the vector and the ciphertext come from
     * @return the spliced cryptogram
     */
    private static String splice(String cryptogram, String other) {
        byte[] first = HEX.parseHex(cryptogram);
        byte[] second = HEX.parseHex(other);
        byte[] spliced = new byte[first.length];
        System.arraycopy(first, 0, spliced, 0, MARKER_BYTES);
        System.arraycopy(second, MARKER_BYTES, spliced, MARKER_BYTES,
                second.length - MARKER_BYTES - TAG_BYTES);
        System.arraycopy(first, first.length - TAG_BYTES, spliced, spliced.length - TAG_BYTES,
                TAG_BYTES);
        return HEX.formatHex(spliced);
    }
}
