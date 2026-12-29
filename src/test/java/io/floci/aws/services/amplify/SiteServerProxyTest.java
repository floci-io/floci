package io.floci.aws.services.amplify;

import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.floci.aws.services.amplify.SiteServerProxy.Unreachable;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SiteServerProxyTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final SiteServerProxy proxy = new SiteServerProxy();

    @Test
    void pathGoesOnTheWireAsItCameEvenOneThatIsNoUri() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<List<String>> head = CompletableFuture.supplyAsync(() -> answer(server));

            try (Reply reply = proxy.send(endpoint(server), new Call("GET", "site.example:4566",
                    "//a|b/../c?x=[1]&y=%zz", List.of(), null, -1, TIMEOUT))) {
                assertEquals(200, reply.status());
                assertEquals(2, reply.length());
                assertEquals("ok", new String(reply.body().readAllBytes(), StandardCharsets.UTF_8));
            }
            List<String> sent = head.get(10, TimeUnit.SECONDS);
            assertEquals("GET //a|b/../c?x=[1]&y=%zz HTTP/1.1", sent.getFirst());
            assertEquals(List.of("Host: site.example:4566"),
                    sent.stream().filter(line -> line.regionMatches(true, 0, "host:", 0, 5)).toList());
        }
    }

    @Test
    void serverThatIsGoneIsToldFromOneThatFails() throws Exception {
        EndpointInfo gone;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            gone = endpoint(server);
        }
        assertThrows(Unreachable.class, () -> proxy.send(gone, new Call("GET", "site.example", "/", List.of(), null,
                -1, TIMEOUT)));
    }

    @Test
    void silentServerIsGivenUpAfterTheTimeOfTheCall() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertThrows(SocketTimeoutException.class, () -> proxy.send(endpoint(server), new Call("GET",
                    "site.example", "/", List.of(), null, -1, Duration.ofMillis(200))));
        }
    }

    private static EndpointInfo endpoint(ServerSocket server) {
        return new EndpointInfo("127.0.0.1", server.getLocalPort());
    }

    private static List<String> answer(ServerSocket server) {
        try (Socket visitor = server.accept();
             BufferedReader reader = new BufferedReader(new InputStreamReader(visitor.getInputStream(),
                     StandardCharsets.UTF_8))) {
            List<String> head = new ArrayList<>();
            for (String line = reader.readLine(); !line.isEmpty(); line = reader.readLine()) {
                head.add(line);
            }
            visitor.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                    .getBytes(StandardCharsets.UTF_8));
            return head;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
