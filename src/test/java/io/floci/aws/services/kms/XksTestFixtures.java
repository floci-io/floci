package io.floci.aws.services.kms;

import java.util.Arrays;
import java.util.Base64;

/** The proxy credential and encryption keys the external key store tests share. */
final class XksTestFixtures {

    /** An access key ID the model's pattern, {@code ^[A-Z2-7]+$}, and its 20 to 30 characters admit. */
    static final String ACCESS_KEY_ID = "ABCDEFGHIJKLMNOPQRST";
    /** A secret access key the model's pattern and its 43 to 64 characters admit. */
    static final String SECRET = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG";
    static final XksProxyClient.Credential CREDENTIAL = new XksProxyClient.Credential(ACCESS_KEY_ID, SECRET);

    private XksTestFixtures() {
    }

    /** A base64 encoded 32 byte key, every byte {@code fill}, as {@code credential-encryption-key} takes one. */
    static String base64Key(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
