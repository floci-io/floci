package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CompactJwsTest {

    // RFC 7515, Appendix A.1: the example JWS using HMAC SHA-256.
    private static final String HEADER = "eyJ0eXAiOiJKV1QiLA0KICJhbGciOiJIUzI1NiJ9";
    private static final String PAYLOAD = "eyJpc3MiOiJqb2UiLA0KICJleHAiOjEzMDA4MTkzODAsDQogImh0dHA6Ly9leGFtcGxlLmNvbS9p"
            + "c19yb290Ijp0cnVlfQ";
    private static final String KEY = "AyM1SysPpbyDfgZld3umj1qzKObwVMkoqQ-EstJQLr_T-1qS0gZH75aKtMN3Yj0iPS4hcg"
            + "UuTwjAzZr1Z9CAow";
    private static final String SIGNATURE = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";

    @Test
    void aTokenSignedWithASharedSecretIsTheRfcsHs256Example() {
        Base64.Decoder decoder = Base64.getUrlDecoder();

        String token = CompactJws.signWithSecret(decoder.decode(HEADER), decoder.decode(PAYLOAD), decoder.decode(KEY),
                "HmacSHA256");

        assertEquals(HEADER + "." + PAYLOAD + "." + SIGNATURE, token);
    }
}
