package io.floci.aws.core.common.tls;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLSession;

/** The host name a TLS client asked for with Server Name Indication. */
public final class SniHostNames {

    private SniHostNames() {
    }

    /**
     * The host name in the {@code server_name} extension of the client's handshake, as sent, or null when the client
     * sent none or the session does not keep it. RFC 6066 allows one name of each type, so there is at most one.
     */
    public static String requested(SSLSession session) {
        if (session instanceof ExtendedSSLSession extended) {
            for (SNIServerName name : extended.getRequestedServerNames()) {
                if (name instanceof SNIHostName host) {
                    return host.getAsciiName();
                }
            }
        }
        return null;
    }
}
