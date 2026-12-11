package io.floci.aws.services.elbv2;

import org.awaitility.core.ThrowingRunnable;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.concurrent.Callable;

import static org.awaitility.Awaitility.with;

final class ElbV2TlsReadiness {

    private ElbV2TlsReadiness() {}

    static void await(ThrowingRunnable assertion) {
        await(Duration.ofSeconds(10), assertion);
    }

    static void await(Duration timeout, ThrowingRunnable assertion) {
        with().atMost(timeout).pollInterval(Duration.ofMillis(100))
                .ignoreExceptionsMatching(ElbV2TlsReadiness::isRetryable)
                .untilAsserted(assertion);
    }

    static boolean isRetryable(Throwable failure) {
        return failure instanceof ConnectException
                || failure instanceof SSLHandshakeException
                || failure instanceof ConnectionNotReadyException;
    }

    static SSLSocket openTlsConnection(SSLContext context, String host, int port, int timeout,
                                      String endpointIdentificationAlgorithm) throws IOException {
        Socket transport = new Socket();
        try {
            transport.connect(new InetSocketAddress("127.0.0.1", port), timeout);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(transport, host, port, true);
            try {
                socket.setSoTimeout(timeout);
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm(endpointIdentificationAlgorithm);
                socket.setSSLParameters(parameters);
                socket.startHandshake();
                return socket;
            } catch (Exception failure) {
                try (socket) {
                    throw failure;
                }
            }
        } catch (Exception failure) {
            try (transport) {
                throw failure;
            }
        }
    }

    /*
     * A plain connection has no handshake to show that a server took it. A listener closing while its port changes
     * protocol resets the connections it accepted and never served, so a reset before the first response byte is
     * the port not being ready. One after that byte is a failed exchange.
     */
    static byte[] plainExchange(int port, int timeout, byte[] request) throws Exception {
        try (Socket socket = new Socket()) {
            InputStream response = connect(() -> {
                socket.connect(new InetSocketAddress("127.0.0.1", port), timeout);
                socket.setSoTimeout(timeout);
                socket.getOutputStream().write(request);
                socket.getOutputStream().flush();
                return socket.getInputStream();
            });
            return readServed(response);
        }
    }

    static byte[] readServed(InputStream response) throws Exception {
        int first = connect(response::read);
        ByteArrayOutputStream served = new ByteArrayOutputStream();
        if (first >= 0) {
            served.write(first);
            response.transferTo(served);
        }
        return served.toByteArray();
    }

    static <T> T connect(Callable<T> connection) throws Exception {
        try {
            return connection.call();
        } catch (SocketException failure) {
            if (failure.getClass() != SocketException.class) {
                throw failure;
            }
            throw new ConnectionNotReadyException(failure);
        } catch (SSLException failure) {
            throw new ConnectionNotReadyException(failure);
        }
    }

    private static final class ConnectionNotReadyException extends IOException {
        private ConnectionNotReadyException(IOException cause) {
            super(cause);
        }
    }
}
