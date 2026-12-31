package io.floci.aws.core.common.tls;

import org.junit.jupiter.api.Test;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLSession;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SniHostNamesTest {

    @Test
    void theHostNameTheClientSentIsReturnedAsSent() {
        ExtendedSSLSession session = mock(ExtendedSSLSession.class);
        when(session.getRequestedServerNames()).thenReturn(List.of(new SNIHostName("Api.Example.com")));

        assertEquals("Api.Example.com", SniHostNames.requested(session));
    }

    @Test
    void noHostNameGivesNull() {
        ExtendedSSLSession session = mock(ExtendedSSLSession.class);
        when(session.getRequestedServerNames()).thenReturn(List.of());

        assertNull(SniHostNames.requested(session));
        assertNull(SniHostNames.requested(mock(SSLSession.class)));
        assertNull(SniHostNames.requested(null));
    }

    @Test
    void aNameOfAnotherTypeIsNotAHostName() {
        ExtendedSSLSession session = mock(ExtendedSSLSession.class);
        SNIServerName other = new SNIServerName(1, new byte[] {1}) {
        };
        when(session.getRequestedServerNames()).thenReturn(List.of(other, new SNIHostName("example.com")));

        assertEquals("example.com", SniHostNames.requested(session));
    }
}
