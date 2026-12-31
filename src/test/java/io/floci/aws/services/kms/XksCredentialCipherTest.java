package io.floci.aws.services.kms;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class XksCredentialCipherTest {

    private static final String SECRET = XksTestFixtures.SECRET;

    private static String key(int fill) {
        return XksTestFixtures.base64Key(fill);
    }

    @Test
    void withoutAKeyTheSecretIsStoredAsGiven() {
        XksCredentialCipher cipher = new XksCredentialCipher(Optional.empty());

        assertEquals(SECRET, cipher.seal("cks-1", SECRET));
        assertEquals(SECRET, cipher.open("cks-1", SECRET));
    }

    @Test
    void aBlankKeyIsRefusedRatherThanLeavingSecretsUnsealed() {
        assertThrows(IllegalStateException.class, () -> new XksCredentialCipher(Optional.of(" ")));
    }

    @Test
    void withAKeyTheSecretIsSealedAndOpened() {
        XksCredentialCipher cipher = new XksCredentialCipher(Optional.of(key(1)));

        String sealed = cipher.seal("cks-1", SECRET);

        assertTrue(sealed.startsWith(XksCredentialCipher.SEALED_PREFIX), sealed);
        assertFalse(sealed.contains(SECRET));
        assertNotEquals(sealed, cipher.seal("cks-1", SECRET));
        assertEquals(SECRET, cipher.open("cks-1", sealed));
    }

    @Test
    void aSecretStoredBeforeAKeyWasSetIsStillRead() {
        assertEquals(SECRET, new XksCredentialCipher(Optional.of(key(1))).open("cks-1", SECRET));
    }

    @Test
    void aSealedSecretIsBoundToItsStore() {
        XksCredentialCipher cipher = new XksCredentialCipher(Optional.of(key(1)));
        String sealed = cipher.seal("cks-1", SECRET);

        assertThrows(IllegalStateException.class, () -> cipher.open("cks-2", sealed));
    }

    @Test
    void aSealedSecretNeedsTheKeyItWasSealedUnder() {
        String sealed = new XksCredentialCipher(Optional.of(key(1))).seal("cks-1", SECRET);

        assertThrows(IllegalStateException.class,
                () -> new XksCredentialCipher(Optional.empty()).open("cks-1", sealed));
        assertThrows(IllegalStateException.class,
                () -> new XksCredentialCipher(Optional.of(key(2))).open("cks-1", sealed));
        assertThrows(IllegalStateException.class, () -> new XksCredentialCipher(Optional.of(key(1)))
                .open("cks-1", XksCredentialCipher.SEALED_PREFIX + "AAAA"));
    }

    @Test
    void aMalformedKeyIsRefusedNamingTheSetting() {
        IllegalStateException notBase64 = assertThrows(IllegalStateException.class,
                () -> new XksCredentialCipher(Optional.of("not base64!")));
        IllegalStateException tooShort = assertThrows(IllegalStateException.class,
                () -> new XksCredentialCipher(Optional.of(Base64.getEncoder().encodeToString(new byte[16]))));

        assertTrue(notBase64.getMessage().contains("floci.services.kms.xks.credential-encryption-key"));
        assertTrue(tooShort.getMessage().contains("32 bytes"));
    }
}
