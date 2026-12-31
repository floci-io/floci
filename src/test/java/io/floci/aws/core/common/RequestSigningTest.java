package io.floci.aws.core.common;

import io.vertx.core.http.HttpServerRequest;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSession;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RequestSigningTest {

    private static final Instant NOW = Instant.parse("2026-12-21T12:00:00Z");

    @Test
    void aRequestSignedInItsHeaderGivesTheHeadersAlgorithmDateAndContentHash() {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.getHeader("Authorization")).thenReturn("AWS4-HMAC-SHA256 Credential=AKIA/20261221/us-east-1/s3/"
                + "aws4_request, SignedHeaders=host, Signature=abc");
        when(request.getHeader("X-Amz-Date")).thenReturn("20261221T115900Z");
        when(request.getHeader("x-amz-content-sha256")).thenReturn("UNSIGNED-PAYLOAD");

        RequestSigning signing = RequestSigning.of(request, NOW);

        assertEquals(RequestSigning.AUTHORIZATION_HEADER, signing.method());
        assertEquals("AWS4-HMAC-SHA256", signing.algorithm());
        assertEquals(Duration.ofMinutes(1), signing.signatureAge());
        assertEquals(Map.of("x-amz-content-sha256", "UNSIGNED-PAYLOAD"), signing.headers());
    }

    @Test
    void aPresignedUrlGivesItsQueryStringsAlgorithmAndDate() {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.getParam("X-Amz-Algorithm")).thenReturn("AWS4-ECDSA-P256-SHA256");
        when(request.getParam("X-Amz-Credential")).thenReturn("AKIA/20261221/s3/aws4_request");
        when(request.getParam("X-Amz-Date")).thenReturn("20261221T115000Z");

        RequestSigning signing = RequestSigning.of(request, NOW);

        assertEquals(RequestSigning.QUERY_STRING, signing.method());
        assertEquals("AWS4-ECDSA-P256-SHA256", signing.algorithm());
        assertEquals(Duration.ofMinutes(10), signing.signatureAge());
    }

    @Test
    void aRequestSignedInNeitherHasNoSigningAndAFormItsOwn() {
        assertNull(RequestSigning.of(mock(HttpServerRequest.class), NOW));

        RequestSigning form = RequestSigning.postForm("AWS4-HMAC-SHA256", "not a date", NOW);
        assertEquals(RequestSigning.POST_FORM, form.method());
        assertNull(form.signatureAge());
    }

    /** S3 reads a request naming no SigV4 or SigV4A credential as anonymous, so it was signed in no way. */
    @Test
    void aRequestNamingNoCredentialFlociReadsIsSignedInNoWay() {
        assertNull(RequestSigning.of(withHeader("Bearer not-an-aws-credential"), NOW));
        assertNull(RequestSigning.of(withHeader("AWS4-HMAC-SHA256 SignedHeaders=host, Signature=abc"), NOW));
        assertNull(RequestSigning.of(withHeader("AWS AKIA:c2lnbmF0dXJl"), NOW));

        HttpServerRequest unknownAlgorithm = mock(HttpServerRequest.class);
        when(unknownAlgorithm.getParam("X-Amz-Algorithm")).thenReturn("bogus");
        when(unknownAlgorithm.getParam("X-Amz-Credential")).thenReturn("AKIA/20261221/us-east-1/s3/aws4_request");
        assertNull(RequestSigning.of(unknownAlgorithm, NOW));
        HttpServerRequest noCredential = mock(HttpServerRequest.class);
        when(noCredential.getParam("X-Amz-Algorithm")).thenReturn("AWS4-HMAC-SHA256");
        assertNull(RequestSigning.of(noCredential, NOW));

        assertNull(RequestSigning.postForm(null, "20261221T115900Z", NOW));
        assertNull(RequestSigning.postForm("bogus", "20261221T115900Z", NOW));
    }

    @Test
    void theTlsVersionIsTheProtocolsNumber() {
        assertEquals("1.3", RequestConnection.tlsVersion(session("TLSv1.3")));
        assertEquals("1.2", RequestConnection.tlsVersion(session("TLSv1.2")));
        assertEquals("1.0", RequestConnection.tlsVersion(session("TLSv1")));
        assertNull(RequestConnection.tlsVersion(session("SSLv3")));
        assertNull(RequestConnection.tlsVersion(null));
    }

    private static HttpServerRequest withHeader(String authorization) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.getHeader("Authorization")).thenReturn(authorization);
        return request;
    }

    private static SSLSession session(String protocol) {
        SSLSession session = mock(SSLSession.class);
        when(session.getProtocol()).thenReturn(protocol);
        return session;
    }
}
