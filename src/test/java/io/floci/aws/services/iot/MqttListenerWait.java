package io.floci.aws.services.iot;

import io.floci.aws.testing.TcpListenerProbe;

import java.net.InetSocketAddress;
import java.time.Duration;

import static org.awaitility.Awaitility.await;

final class MqttListenerWait {

    private MqttListenerWait() {
    }

    // The broker can finish stop() before the OS releases its listening socket.
    static void awaitClosed(int port) {
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        await("MQTT listener on port " + port + " to close").atMost(Duration.ofSeconds(5))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50))
                .until(() -> !TcpListenerProbe.accepts(endpoint, 100));
    }
}
