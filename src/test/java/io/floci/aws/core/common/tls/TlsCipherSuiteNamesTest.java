package io.floci.aws.core.common.tls;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** OpenSSL's names for the JDK's suites, as its "openssl-ciphers" manual lists them. */
class TlsCipherSuiteNamesTest {

    @Test
    void aTls12SuiteTakesItsOpenSslName() {
        assertEquals("ECDHE-RSA-AES128-GCM-SHA256",
                TlsCipherSuiteNames.openSsl("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"));
        assertEquals("ECDHE-ECDSA-CHACHA20-POLY1305",
                TlsCipherSuiteNames.openSsl("TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256"));
    }

    @Test
    void aTls13SuiteKeepsItsStandardName() {
        // OpenSSL names the TLS 1.3 suites as the RFC does.
        assertEquals("TLS_AES_128_GCM_SHA256", TlsCipherSuiteNames.openSsl("TLS_AES_128_GCM_SHA256"));
    }

    @Test
    void anUnknownSuiteKeepsItsName() {
        assertEquals("TLS_SOMETHING_NEW", TlsCipherSuiteNames.openSsl("TLS_SOMETHING_NEW"));
    }
}
