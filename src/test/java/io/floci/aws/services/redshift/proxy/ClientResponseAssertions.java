package io.floci.aws.services.redshift.proxy;

import java.io.IOException;
import java.net.Socket;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class ClientResponseAssertions {
    private ClientResponseAssertions() {
    }

    static void assertNoMoreClientBytes(Socket simClient, Socket testClient) throws IOException {
        // Half-close after the simulator returns so EOF follows any buffered response bytes.
        simClient.shutdownOutput();
        assertEquals(-1, testClient.getInputStream().read(), "unexpected data after the client response");
    }
}
