package io.floci.aws.core.common.docker;

import com.github.dockerjava.transport.DockerHttpClient;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.DockerRetry;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.util.TimeValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class FlociDockerHttpClientTest {

    @Test
    void staleConnectionValidationOnlyUsesSocketsThatHonorReadTimeouts() {
        assertEquals(TimeValue.ofSeconds(1), FlociDockerHttpClient.staleConnectionValidationFor(
                URI.create("unix:///var/run/docker.sock")));
        assertEquals(TimeValue.ofSeconds(1), FlociDockerHttpClient.staleConnectionValidationFor(
                URI.create("tcp://127.0.0.1:2375")));
        assertEquals(TimeValue.NEG_ONE_MILLISECOND, FlociDockerHttpClient.staleConnectionValidationFor(
                URI.create("npipe:////./pipe/docker_engine")));
    }

    // Catches: a full pool making a call wait out httpclient5's three-minute default instead of
    // failing after the configured lease timeout.
    @Test
    void aCallThatCannotLeaseAConnectionFailsAfterTheLeaseTimeout() throws Exception {
        List<Socket> accepted = new CopyOnWriteArrayList<>();
        CountDownLatch firstConnected = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        accepted.add(server.accept());
                        firstConnected.countDown();
                    }
                } catch (IOException expected) {
                    // The server socket closed at the end of the test.
                }
            });
            try (FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                    .dockerHost(URI.create("tcp://127.0.0.1:" + server.getLocalPort()))
                    .maxConnections(1)
                    .responseTimeout(Duration.ofSeconds(30))
                    .connectionRequestTimeout(Duration.ofSeconds(1))
                    .build()) {
                // The one pooled connection is held by a request the server never answers.
                Thread.ofVirtual().start(() -> {
                    try (DockerHttpClient.Response ignored = client.execute(get("/containers/held/wait"))) {
                        // Never reached: the server does not answer before the test ends.
                    } catch (RuntimeException expected) {
                        // The client closed when the test ended.
                    }
                });
                assertTrue(firstConnected.await(5, TimeUnit.SECONDS), "the first request should connect");

                long start = System.nanoTime();
                RuntimeException failure = assertThrows(RuntimeException.class,
                        () -> client.execute(get("/_ping")));
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

                assertTrue(failure.getCause() instanceof ConnectionRequestTimeoutException,
                        "a full pool should fail with ConnectionRequestTimeoutException, got " + failure.getCause());
                assertTrue(elapsedMillis < 10_000,
                        "should fail near the 1 s lease timeout, took " + elapsedMillis + " ms");
            } finally {
                for (Socket socket : accepted) {
                    socket.close();
                }
                acceptor.interrupt();
            }
        }
    }

    // Catches: a named-pipe host whose JNA cannot load throwing an Error out of execute(), past
    // every caller's catch (Exception); at startup that took down the Windows binary. A directory
    // stands in for a busy pipe: it exists but cannot be opened for writing, so the open fails with
    // a plain FileSystemException and docker-java's wait loop reaches for Kernel32, which cannot
    // load off Windows. Not on Windows, where Kernel32 loads and a directory is access-denied.
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aNamedPipeTransportThatCannotLoadItsNativeLibraryFailsTheCallWithAnException(@TempDir Path dir)
            throws Exception {
        try (FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                .dockerHost(URI.create("npipe://" + dir.toUri().getPath()))
                .build()) {
            for (int attempt = 1; attempt <= 2; attempt++) {
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> client.execute(get("/_ping")));
                assertTrue(failure.getCause() instanceof LinkageError,
                        "attempt " + attempt + " should wrap the LinkageError, got " + failure.getCause());
            }
        }
    }

    // Catches: a named pipe that does not exist (Windows without Docker running) spending the whole
    // connect timeout in docker-java's wait loop, and DockerRetry retrying it, so every Docker call
    // took 30 s per attempt and the binary never answered its health check. Not on Windows, where
    // a temp-directory path is not a pipe name.
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(10)
    void aNamedPipeThatDoesNotExistFailsAtOnceAndIsNotRetried(@TempDir Path dir) throws Exception {
        try (FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                .dockerHost(URI.create("npipe://" + dir.resolve("no_such_pipe").toUri().getPath()))
                .connectionTimeout(Duration.ofSeconds(30))
                .build()) {
            long start = System.nanoTime();
            RuntimeException failure = assertThrows(RuntimeException.class, () -> client.execute(get("/_ping")));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 5_000, "a missing pipe should fail at once, took " + elapsedMs + " ms");
            assertTrue(hasCause(failure, NoSuchFileException.class), "expected a NoSuchFileException, got " + failure);
            assertFalse(DockerRetry.isTransientIo(failure), "a missing pipe must not be retried");
        }
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) {
                return true;
            }
        }
        return false;
    }

    private static DockerHttpClient.Request get(String path) {
        return DockerHttpClient.Request.builder().method(DockerHttpClient.Request.Method.GET).path(path).build();
    }

    // Catches: on a unix:// host, a call to a silent daemon blocking forever because the socket ignored
    // the response timeout, and a long-lived stream (a container wait) cut off by that timeout once it
    // applies.
    @Test
    @Timeout(60)
    void overAUnixSocketOrdinaryCallsTimeOutWhileLongLivedStreamsStayOpen(@TempDir Path dir) throws Exception {
        Path socketPath = dir.resolve("docker.sock");
        List<SocketChannel> accepted = new CopyOnWriteArrayList<>();
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socketPath));
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        accepted.add(server.accept());
                    }
                } catch (IOException expected) {
                    // The server channel closed at the end of the test.
                }
            });
            try (FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                    .dockerHost(URI.create("unix://" + socketPath))
                    .responseTimeout(Duration.ofSeconds(1))
                    .build()) {
                long start = System.nanoTime();
                RuntimeException failure = assertThrows(RuntimeException.class,
                        () -> client.execute(get("/containers/abc/json")));
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertTrue(failure.getCause() instanceof SocketTimeoutException,
                        "an ordinary call should time out, got " + failure.getCause());
                assertTrue(elapsedMillis < 10_000, "timed out after " + elapsedMillis + " ms");

                CompletableFuture<Integer> wait = CompletableFuture.supplyAsync(() -> {
                    try (DockerHttpClient.Response response = client.execute(DockerHttpClient.Request.builder()
                            .method(DockerHttpClient.Request.Method.POST).path("/containers/abc/wait").build())) {
                        return response.getStatusCode();
                    }
                });
                assertThrows(TimeoutException.class, () -> wait.get(2_500, TimeUnit.MILLISECONDS),
                        "a container wait must outlive the response timeout");

                SocketChannel waitConnection = accepted.get(accepted.size() - 1);
                waitConnection.write(ByteBuffer.wrap(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                        + "Content-Length: 15\r\n\r\n{\"StatusCode\":0}").getBytes(StandardCharsets.UTF_8)));
                assertEquals(200, wait.get(10, TimeUnit.SECONDS));
            } finally {
                for (SocketChannel channel : accepted) {
                    channel.close();
                }
                acceptor.interrupt();
            }
        }
    }

    // Catches: a call that opens a new connection every time (as Connection: close forced) instead of
    // reusing the pooled one.
    @Test
    @Timeout(60)
    void consecutiveCallsReuseOnePooledConnection(@TempDir Path dir) throws Exception {
        try (KeepAliveServer server = new KeepAliveServer(dir.resolve("docker.sock"), false);
             FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                     .dockerHost(URI.create("unix://" + server.path))
                     .responseTimeout(Duration.ofSeconds(5))
                     .build()) {
            for (int i = 0; i < 3; i++) {
                try (DockerHttpClient.Response response = client.execute(get("/_ping"))) {
                    assertEquals("ok", new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            assertEquals(1, server.connections.get(), "three calls should share one connection");
        }
    }

    // Catches: leasing a pooled connection the daemon closed while it sat idle, which then fails on
    // its next write; the validation after a second of inactivity must replace it.
    @Test
    @Timeout(60)
    void aConnectionTheDaemonClosedWhileIdleIsReplacedBeforeReuse(@TempDir Path dir) throws Exception {
        try (KeepAliveServer server = new KeepAliveServer(dir.resolve("docker.sock"), true);
             FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                     .dockerHost(URI.create("unix://" + server.path))
                     .responseTimeout(Duration.ofSeconds(5))
                     .build()) {
            try (DockerHttpClient.Response response = client.execute(get("/_ping"))) {
                response.getBody().readAllBytes();
            }
            Thread.sleep(1_500);
            // A POST, which httpclient5 never re-sends by itself, so only the validation can save it.
            try (DockerHttpClient.Response response = client.execute(DockerHttpClient.Request.builder()
                    .method(DockerHttpClient.Request.Method.POST).path("/containers/abc/stop").build())) {
                assertEquals("ok", new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            assertEquals(2, server.connections.get(), "the closed connection should have been replaced");
        }
    }

    /** Answers every request with a keep-alive 200 "ok"; optionally closes each connection after one answer. */
    private static final class KeepAliveServer implements AutoCloseable {

        private final Path path;
        private final ServerSocketChannel server;
        private final AtomicInteger connections = new AtomicInteger();
        private final List<SocketChannel> channels = new CopyOnWriteArrayList<>();

        KeepAliveServer(Path path, boolean closeAfterOneAnswer) throws IOException {
            this.path = path;
            this.server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            server.bind(UnixDomainSocketAddress.of(path));
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        SocketChannel channel = server.accept();
                        connections.incrementAndGet();
                        channels.add(channel);
                        Thread.ofVirtual().start(() -> serve(channel, closeAfterOneAnswer));
                    }
                } catch (IOException expected) {
                    // The server channel closed at the end of the test.
                }
            });
        }

        private static void serve(SocketChannel channel, boolean closeAfterOneAnswer) {
            try {
                ByteBuffer buffer = ByteBuffer.allocate(4096);
                StringBuilder pending = new StringBuilder();
                while (channel.read(buffer) != -1) {
                    buffer.flip();
                    pending.append(StandardCharsets.UTF_8.decode(buffer));
                    buffer.clear();
                    int end;
                    while ((end = pending.indexOf("\r\n\r\n")) >= 0) {
                        pending.delete(0, end + 4);
                        channel.write(ByteBuffer.wrap(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
                                .getBytes(StandardCharsets.UTF_8)));
                        if (closeAfterOneAnswer) {
                            channel.close();
                            return;
                        }
                    }
                }
            } catch (IOException expected) {
                // The client or the test closed the connection.
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (SocketChannel channel : channels) {
                channel.close();
            }
        }
    }

    @Test
    void streamingEndpointsAreRecognisedAndOrdinaryCallsAreNot() {
        for (String streaming : List.of("POST /v1.43/containers/abc/wait", "POST /exec/xyz/start",
                "POST /containers/abc/attach?stream=1", "GET /events?since=1", "GET /containers/abc/logs?follow=true",
                "GET /containers/abc/stats", "POST /images/create?fromImage=alpine", "POST /build")) {
            assertTrue(FlociDockerHttpClient.isLongLivedStream(request(streaming)), streaming);
        }
        for (String ordinary : List.of("GET /containers/abc/json", "GET /containers/abc/logs?tail=100",
                "GET /containers/abc/stats?stream=0", "POST /containers/abc/start", "POST /containers/create",
                "DELETE /containers/abc", "GET /_ping")) {
            assertFalse(FlociDockerHttpClient.isLongLivedStream(request(ordinary)), ordinary);
        }
    }

    @Test
    void streamKindNamesEachLongLivedStream() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("POST /containers/abc/wait", "wait");
        expected.put("POST /containers/abc/attach?stream=1", "attach");
        expected.put("POST /exec/abc/start", "exec");
        expected.put("POST /build?t=x", "build");
        expected.put("POST /images/create?fromImage=alpine", "pull");
        expected.put("GET /events", "events");
        expected.put("GET /containers/abc/logs?follow=1&stdout=1", "logs");
        expected.put("GET /containers/abc/stats", "stats");
        expected.forEach((methodAndPath, kind) ->
                assertEquals(kind, FlociDockerHttpClient.streamKind(request(methodAndPath)), methodAndPath));
        assertNull(FlociDockerHttpClient.streamKind(request("GET /containers/abc/logs?stdout=1")));
        assertNull(FlociDockerHttpClient.streamKind(request("GET /containers/abc/stats?stream=0")));
        assertNull(FlociDockerHttpClient.streamKind(request("POST /containers/abc/start")));
    }

    // Catches: gauges that do not follow the pool, so a held stream reads as idle or a closed one
    // stays counted, and the pool log line would report the wrong pressure.
    @Test
    @Timeout(30)
    void gaugesCountALeaseAndItsOpenStreamUntilTheResponseCloses() throws Exception {
        List<Socket> accepted = new CopyOnWriteArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket socket = server.accept();
                        accepted.add(socket);
                        // Answer the headers of a chunked body that never ends, as a container wait does.
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().flush();
                    }
                } catch (IOException expected) {
                    // The server socket closed at the end of the test.
                }
            });
            try (FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                    .dockerHost(URI.create("tcp://127.0.0.1:" + server.getLocalPort()))
                    .maxConnections(4)
                    .responseTimeout(Duration.ofSeconds(30))
                    .connectionRequestTimeout(Duration.ofSeconds(5))
                    .build()) {
                assertTrue(client.gauges().idle(), "a new pool should be idle: " + client.gauges());

                DockerHttpClient.Response wait = client.execute(request("POST /containers/held/wait"));
                FlociDockerHttpClient.PoolGauges held = client.gauges();
                assertEquals(1, held.leased(), held.toString());
                assertEquals(4, held.max(), held.toString());
                assertEquals(Map.of("wait", 1), held.openStreams());
                assertFalse(held.idle());

                wait.close();
                wait.close();
                FlociDockerHttpClient.PoolGauges released = client.gauges();
                assertEquals(0, released.leased(), released.toString());
                assertEquals(Map.of(), released.openStreams(), "a closed stream, closed twice, counts once");
                assertTrue(released.idle(), released.toString());
            } finally {
                for (Socket socket : accepted) {
                    socket.close();
                }
                acceptor.interrupt();
            }
        }
    }

    @Test
    void streamContainerNamesTheContainerAStreamFollows() {
        assertEquals("abc", FlociDockerHttpClient.streamContainer(request("POST /v1.43/containers/abc/wait")));
        assertEquals("abc", FlociDockerHttpClient.streamContainer(request("GET /containers/abc/logs?follow=1")));
        assertEquals("fn-1", FlociDockerHttpClient.streamContainer(request("POST /containers/fn-1/attach?stream=1")));
        assertEquals("abc", FlociDockerHttpClient.streamContainer(request("GET /containers/abc/stats")));
        // A container may be named like a collection route.
        assertEquals("create", FlociDockerHttpClient.streamContainer(request("GET /containers/create/logs?follow=1")));
        assertEquals("json", FlociDockerHttpClient.streamContainer(request("POST /v1.43/containers/json/wait")));
        for (String noContainer : List.of("POST /exec/abc/start", "POST /images/create?fromImage=alpine",
                "POST /build", "GET /events", "GET /containers/json", "GET /containers//", "DELETE /containers//",
                "GET /images/quay.io/containers/podman/json")) {
            assertNull(FlociDockerHttpClient.streamContainer(request(noContainer)), noContainer);
        }
    }

    // Catches: streams reported under the wrong service, or a removed container whose id is still
    // attributed to its old service (and kept in memory) after the remove succeeded.
    @Test
    @Timeout(30)
    void gaugesCountOpenStreamsByTheServiceOfTheContainerTheyFollow() throws Exception {
        List<Socket> accepted = new CopyOnWriteArrayList<>();
        List<DockerHttpClient.Response> open = new CopyOnWriteArrayList<>();
        DockerContainerServices.record("fn-1", "floci-lambda-fn",
                ContainerStorageHelper.resourceIdentityLabels("lambda", "fn", "000000000000", "us-east-1"));
        DockerContainerServices.record("task-1", null,
                ContainerStorageHelper.resourceIdentityLabels("ecs", "task", "000000000000", "us-east-1"));
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket socket = server.accept();
                        accepted.add(socket);
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().flush();
                    }
                } catch (IOException expected) {
                    // The server socket closed at the end of the test.
                }
            });
            try (FlociDockerHttpClient client = new FlociDockerHttpClient.Builder()
                    .dockerHost(URI.create("tcp://127.0.0.1:" + server.getLocalPort()))
                    .maxConnections(8)
                    .responseTimeout(Duration.ofSeconds(30))
                    .connectionRequestTimeout(Duration.ofSeconds(5))
                    .build()) {
                for (String stream : List.of("POST /containers/fn-1/wait",
                        "GET /containers/floci-lambda-fn/logs?follow=1",
                        "POST /containers/task-1/wait", "POST /exec/e-1/start")) {
                    open.add(client.execute(request(stream)));
                }

                FlociDockerHttpClient.PoolGauges held = client.gauges();
                assertEquals(Map.of("lambda", 2, "ecs", 1, DockerContainerServices.UNATTRIBUTED, 1),
                        held.openStreamsByService(), held.toString());
                assertEquals(Map.of("wait", 2, "logs", 1, "exec", 1), held.openStreams(), held.toString());

                // An image whose name has containers/ in it is not a container remove.
                open.add(client.execute(request("DELETE /images/quay.io/containers/fn-1")));
                assertEquals("lambda", DockerContainerServices.serviceOf("fn-1"));

                open.add(client.execute(request("DELETE /containers/fn-1")));
                assertEquals(DockerContainerServices.UNATTRIBUTED, DockerContainerServices.serviceOf("fn-1"));
                assertEquals(DockerContainerServices.UNATTRIBUTED, DockerContainerServices.serviceOf("floci-lambda-fn"),
                        "removing a container by its id forgets its name too");
                assertEquals("ecs", DockerContainerServices.serviceOf("task-1"));

                for (DockerHttpClient.Response response : open) {
                    response.close();
                }
                assertEquals(Map.of(), client.gauges().openStreamsByService());
            } finally {
                for (Socket socket : accepted) {
                    socket.close();
                }
                acceptor.interrupt();
            }
        } finally {
            DockerContainerServices.forget("fn-1");
            DockerContainerServices.forget("task-1");
        }
    }

    private static DockerHttpClient.Request request(String methodAndPath) {
        String[] parts = methodAndPath.split(" ", 2);
        return DockerHttpClient.Request.builder().method(parts[0]).path(parts[1]).build();
    }
}
