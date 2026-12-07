package io.floci.aws.services.elbv2;

import org.awaitility.core.ThrowingRunnable;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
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
                .ignoreExceptionsMatching(failure -> failure instanceof ConnectException
                        || failure instanceof SSLHandshakeException
                        || failure instanceof ConnectionNotReadyException)
                .untilAsserted(assertion);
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
