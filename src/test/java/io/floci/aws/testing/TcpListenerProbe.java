package io.floci.aws.testing;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

public final class TcpListenerProbe {

    private TcpListenerProbe() {
    }

    /** Tries one connection to a test listener with a one-second timeout. */
    public static boolean accepts(InetSocketAddress endpoint) {
        return accepts(endpoint, 1_000);
    }

    public static boolean accepts(InetSocketAddress endpoint, int timeoutMillis) {
        try (Socket socket = new Socket()) {
            socket.connect(endpoint, timeoutMillis);
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }
}
