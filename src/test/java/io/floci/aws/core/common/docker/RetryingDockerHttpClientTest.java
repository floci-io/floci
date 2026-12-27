package io.floci.aws.core.common.docker;

import com.github.dockerjava.transport.DockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient.Request;
import com.github.dockerjava.transport.DockerHttpClient.Response;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.DockerRetry;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/**
 * The docker daemon drops connections mid-call under fan-out load, and docker-java surfaces the
 * blip as {@code RuntimeException(IOException("Broken pipe"))} from inside
 * {@code DockerHttpClient.execute()}. Retrying per call site has now been fixed three separate
 * times ({@code createContainerCmd}, {@code startContainerCmd}, {@code ensureVolume}) while ~60
 * other docker call sites stayed bare. {@link RetryingDockerHttpClient} moves the retry to the
 * transport seam so every call site, present and future, is covered once.
 *
 * <p>The retry may only fire when replaying the request cannot change semantics: the request must
 * be replayable (no one-shot body stream, no hijacked stdin) and must not be an exec-start, which
 * would re-run a shell command whose first run may have executed.
 */
@ResourceLock(ParallelLocks.PORTS)
class RetryingDockerHttpClientTest {

    private static final int MAX_ATTEMPTS = 3;

    /** A delegate whose {@code execute} defers to {@code behaviour}, handed the 1-based attempt. */
    private static final class FakeTransport implements DockerHttpClient {
        final AtomicInteger calls = new AtomicInteger();
        final List<Request> seenRequests = new ArrayList<>();
        final IntFunction<Response> behaviour;

        FakeTransport(IntFunction<Response> behaviour) {
            this.behaviour = behaviour;
        }

        @Override
        public Response execute(Request request) {
            seenRequests.add(request);
            return behaviour.apply(calls.incrementAndGet());
        }

        @Override
        public void close() {
        }
    }

    private static RuntimeException brokenPipe() {
        return new RuntimeException(new IOException("Broken pipe"));
    }

    /** A monotonic clock the tests advance by hand: an attempt or a backoff takes exactly what it adds. */
    private final AtomicLong clockNanos = new AtomicLong();

    private RetryingDockerHttpClient onTheTestClock(DockerHttpClient delegate, long backoffMillis,
                                                    Duration callTimeout, long backoffOversleepMillis) {
        return new RetryingDockerHttpClient(delegate, 6, backoffMillis, callTimeout, clockNanos::get,
                millis -> clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis + backoffOversleepMillis)));
    }

    private void spend(Duration time) {
        clockNanos.addAndGet(time.toNanos());
    }

    // Catches: the call timeout bounding each attempt, so a silent daemon held a replayable call for
    // six times the setting plus backoff (30 minutes at the default) before it failed.
    @Test
    void aDaemonThatNeverAnswersFailsTheCallAtTheCallTimeoutNotAfterEveryAttempt() {
        Duration callTimeout = Duration.ofSeconds(300);
        FakeTransport delegate = new FakeTransport(attempt -> {
            spend(callTimeout);
            throw new RuntimeException(new SocketTimeoutException("Read timed out"));
        });
        RetryingDockerHttpClient client = onTheTestClock(delegate, 500L, callTimeout, 0L);
        Request inspect = Request.builder().method(Request.Method.GET).path("/containers/abc/json").build();

        RuntimeException failure = assertThrows(RuntimeException.class, () -> client.execute(inspect));

        assertInstanceOf(SocketTimeoutException.class, failure.getCause());
        assertEquals(1, delegate.calls.get(), "an attempt that times out at the limit leaves no time to retry");
    }

    @Test
    void fastTransientFailuresAreStillRetriedWithinTheCallTimeout() {
        Response ok = mock(Response.class);
        FakeTransport delegate = new FakeTransport(attempt -> {
            if (attempt < 3) {
                throw brokenPipe();
            }
            return ok;
        });
        RetryingDockerHttpClient client = onTheTestClock(delegate, 500L, Duration.ofSeconds(300), 0L);

        assertSame(ok, client.execute(Request.builder().method(Request.Method.GET).path("/_ping").build()));
        assertEquals(3, delegate.calls.get());
    }

    @Test
    void noRetryStartsWhoseBackoffWouldEndPastTheCallTimeout() {
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        RetryingDockerHttpClient client = onTheTestClock(delegate, 200L, Duration.ofMillis(500), 0L);

        assertThrows(RuntimeException.class,
                () -> client.execute(Request.builder().method(Request.Method.GET).path("/_ping").build()));

        // Backoffs of 200 then 400 ms: the second would end past 500 ms, so only two attempts run.
        assertEquals(2, delegate.calls.get());
        assertEquals(Duration.ofMillis(200).toNanos(), clockNanos.get(), "only the first backoff was slept");
    }

    // Catches: a backoff that overslept the deadline still starting the next attempt.
    @Test
    void aBackoffThatOversleepsTheCallTimeoutStartsNoFurtherAttempt() {
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        // The 200 ms backoff fits the 500 ms limit when it starts, but the wait returns 600 ms later.
        RetryingDockerHttpClient client = onTheTestClock(delegate, 200L, Duration.ofMillis(500), 400L);

        assertThrows(RuntimeException.class,
                () -> client.execute(Request.builder().method(Request.Method.GET).path("/_ping").build()));

        assertEquals(1, delegate.calls.get());
    }

    // Catches: the call timeout cutting the retries of an image pull, which has no response timeout and
    // may take longer than it to answer before a dropped connection.
    @Test
    void aLongLivedStreamKeepsItsRetriesPastTheCallTimeout() {
        Response ok = mock(Response.class);
        Duration callTimeout = Duration.ofSeconds(300);
        FakeTransport delegate = new FakeTransport(attempt -> {
            if (attempt < 3) {
                spend(callTimeout.multipliedBy(2));
                throw brokenPipe();
            }
            return ok;
        });
        RetryingDockerHttpClient client = onTheTestClock(delegate, 500L, callTimeout, 0L);
        Request pull = Request.builder().method(Request.Method.POST).path("/images/create?fromImage=alpine").build();

        assertSame(ok, client.execute(pull));
        assertEquals(3, delegate.calls.get(), "a pull is retried whatever the call timeout");
    }

    @Test
    void retriesTransientBrokenPipeOnBodylessRequestThenSucceeds() {
        Response ok = mock(Response.class);
        FakeTransport delegate = new FakeTransport(attempt -> {
            if (attempt < 3) {
                throw brokenPipe();
            }
            return ok;
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);

        Request ping = Request.builder().method(Request.Method.GET).path("/_ping").build();

        assertSame(ok, client.execute(ping));
        assertEquals(3, delegate.calls.get(),
                "a transient Broken pipe on a bodyless GET must be retried at the transport");
    }

    @Test
    void retriesByteArrayBodiedRequestReplayingIdenticalBytes() {
        Response ok = mock(Response.class);
        FakeTransport delegate = new FakeTransport(attempt -> {
            if (attempt == 1) {
                throw brokenPipe();
            }
            return ok;
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);

        byte[] body = "{\"Image\":\"busybox\"}".getBytes(StandardCharsets.UTF_8);
        Request create = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/create?name=x")
                .bodyBytes(body)
                .build();

        assertSame(ok, client.execute(create));
        assertEquals(2, delegate.calls.get(),
                "a POST whose body is a plain byte[] is replayable and must be retried");
        // This is the replay-safety proof, not a formality: the transport builds a fresh entity
        // from bodyBytes() on every execute(), so both attempts must see the very same bytes.
        assertEquals(2, delegate.seenRequests.size());
        assertEquals(Arrays.hashCode(delegate.seenRequests.get(0).bodyBytes()),
                Arrays.hashCode(delegate.seenRequests.get(1).bodyBytes()),
                "the retried attempt must carry byte-identical body content");
        assertEquals("/containers/create?name=x", delegate.seenRequests.get(1).path());
    }

    @Test
    void passesTheRequestToTheTransportUnchanged() {
        // Catches: the wrapper rebuilding requests (it once forced Connection: close on each one, which
        // stopped the pool from ever reusing a connection).
        Response ok = mock(Response.class);
        FakeTransport delegate = new FakeTransport(attempt -> ok);
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
        Request create = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/create?name=floci-x")
                .bodyBytes("{\"Image\":\"busybox\"}".getBytes(StandardCharsets.UTF_8))
                .putHeader("Content-Type", "application/json")
                .build();

        assertSame(ok, client.execute(create));
        assertSame(create, delegate.seenRequests.get(0));
    }

    @Test
    void doesNotRetryOneShotStreamBody() {
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);

        // The tar upload of copyArchiveToContainerCmd: bodyBytes is null, body() is a one-shot
        // stream that the first (failed) attempt may have partially consumed. Replaying it would
        // send a truncated archive, so the failure must surface after exactly one attempt.
        InputStream tar = new ByteArrayInputStream(new byte[]{1, 2, 3});
        Request putArchive = Request.builder()
                .method(Request.Method.PUT)
                .path("/containers/abc/archive")
                .body(tar)
                .build();

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(putArchive));
        assertEquals("Broken pipe", thrown.getCause().getMessage());
        assertEquals(1, delegate.calls.get(),
                "a one-shot stream body cannot be replayed; the transport must not retry it");
        assertSame(tar, delegate.seenRequests.get(0).body(),
                "the one-shot stream object must reach the transport");
    }

    @Test
    void doesNotRetryHijackedRequest() {
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);

        Request attach = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/abc/attach")
                .hijackedInput(new ByteArrayInputStream(new byte[0]))
                .build();

        assertThrows(RuntimeException.class, () -> client.execute(attach));
        assertEquals(1, delegate.calls.get(),
                "a hijacked (bidirectional stdin) request must never be replayed");
        assertSame(attach, delegate.seenRequests.get(0),
                "hijacked requests must reach docker-java unchanged for Connection: Upgrade");
        assertEquals(Map.of(), delegate.seenRequests.get(0).headers());
    }

    @Test
    void doesNotRetryExecPathsEvenWhenReplayable() {
        // POST /exec/{id}/start carries a small JSON body, so by the replayable-body rule alone it
        // would be retried, re-running a shell command whose first run may have executed. Exec
        // paths are excluded outright.
        FakeTransport startDelegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        RetryingDockerHttpClient startClient =
                new RetryingDockerHttpClient(startDelegate, MAX_ATTEMPTS, 0L);
        Request execStart = Request.builder()
                .method(Request.Method.POST)
                .path("/exec/deadbeef/start")
                .bodyBytes("{}".getBytes(StandardCharsets.UTF_8))
                .build();

        assertThrows(RuntimeException.class, () -> startClient.execute(execStart));
        assertEquals(1, startDelegate.calls.get(),
                "exec-start re-runs the command if replayed; it must surface after one attempt");

        // The exclusion is contains("/exec"), not startsWith: exec-create
        // (POST /containers/{id}/exec) is also excluded, and this pins that breadth so a later
        // refactor to startsWith cannot pass CI.
        FakeTransport createDelegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        RetryingDockerHttpClient createClient =
                new RetryingDockerHttpClient(createDelegate, MAX_ATTEMPTS, 0L);
        Request execCreate = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/abc/exec")
                .bodyBytes("{}".getBytes(StandardCharsets.UTF_8))
                .build();

        assertThrows(RuntimeException.class, () -> createClient.execute(execCreate));
        assertEquals(1, createDelegate.calls.get(),
                "exec-create must be excluded too, the /exec exclusion covers both spellings");
    }

    @Test
    void doesNotRetryUnnamedContainerCreate() {
        // Catches: replaying an unnamed containers/create whose first attempt landed, which
        // creates a second orphaned container nobody can adopt.
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
        Request create = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/create")
                .bodyBytes("{}".getBytes(StandardCharsets.UTF_8))
                .build();

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(create));
        assertEquals("Broken pipe", thrown.getCause().getMessage());
        assertEquals(1, delegate.calls.get());
    }

    @Test
    void doesNotRetryNetworkCreate() {
        // Catches: replaying networks/create, where the replay gets a 409 that the VPC manager
        // swallows, so the VPC silently loses its network.
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
        Request create = Request.builder()
                .method(Request.Method.POST)
                .path("/networks/create")
                .bodyBytes("{}".getBytes(StandardCharsets.UTF_8))
                .build();

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(create));
        assertEquals("Broken pipe", thrown.getCause().getMessage());
        assertEquals(1, delegate.calls.get());
    }

    @Test
    void doesNotRetryRestartOrNetworkConnectAndDisconnect() {
        // Catches: replaying a bodyless restart whose first attempt landed, which restarts the
        // container a second time, and replaying a network connect/disconnect, which the daemon
        // answers with a conflict or not-found the caller never expected.
        for (String path : List.of("/containers/abc/restart?t=10", "/networks/net1/connect",
                "/networks/net1/disconnect")) {
            FakeTransport delegate = new FakeTransport(attempt -> {
                throw brokenPipe();
            });
            RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
            Request request = Request.builder()
                    .method(Request.Method.POST)
                    .path(path)
                    .build();

            RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(request));
            assertEquals("Broken pipe", thrown.getCause().getMessage());
            assertEquals(1, delegate.calls.get(), path);
        }
    }

    @Test
    void doesNotRetryMutatingPostsOutsideTheAllowlist() {
        // Catches: replaying a commit (a second image), a pause, unpause or kill (a 409 for a state
        // that already changed) or a rename (a name conflict) after a lost response. The exclusion
        // list this replaced named none of them.
        for (String path : List.of("/commit?container=abc&repo=img", "/containers/abc/pause",
                "/containers/abc/unpause", "/containers/abc/kill?signal=SIGKILL",
                "/containers/abc/rename?name=new-name")) {
            FakeTransport delegate = new FakeTransport(attempt -> {
                throw brokenPipe();
            });
            RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
            Request request = Request.builder()
                    .method(Request.Method.POST)
                    .path(path)
                    .build();

            RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(request));
            assertEquals("Broken pipe", thrown.getCause().getMessage());
            assertEquals(1, delegate.calls.get(), path);
        }
    }

    @Test
    void retriesTheAllowlistedPosts() {
        // Catches: an allowlist too narrow to keep the replays that are safe: a start or stop (304
        // on replay), a wait and an image pull.
        for (String path : List.of("/containers/abc/start", "/containers/abc/stop?t=10",
                "/containers/abc/wait", "/images/create?fromImage=alpine&tag=3")) {
            Response ok = mock(Response.class);
            FakeTransport delegate = new FakeTransport(attempt -> {
                if (attempt == 1) {
                    throw brokenPipe();
                }
                return ok;
            });
            RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
            Request request = Request.builder()
                    .method(Request.Method.POST)
                    .path(path)
                    .build();

            assertSame(ok, client.execute(request), path);
            assertEquals(2, delegate.calls.get(), path);
        }
    }

    // Catches: a container wait on the streaming transport losing the replay the control-plane
    // transport gives it, so each stale socket spends one of the Lambda exit watcher's few re-arms.
    @Test
    void containerWaitRetrierReplaysAWaitThroughRepeatedBrokenPipes() {
        Response ok = mock(Response.class);
        FakeTransport delegate = new FakeTransport(attempt -> {
            if (attempt < 3) {
                throw brokenPipe();
            }
            return ok;
        });
        RetryingDockerHttpClient client = RetryingDockerHttpClient.forContainerWaits(delegate, MAX_ATTEMPTS, 0L);
        Request wait = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/abc/wait?condition=not-running")
                .build();

        assertSame(ok, client.execute(wait));
        assertEquals(3, delegate.calls.get());
    }

    // Catches: the wait-only decorator replaying anything else the streaming transport sends: an exec
    // start would re-run its command, and log or attach streams are never replayed there.
    @Test
    void containerWaitRetrierReplaysNothingElse() {
        for (Request request : List.of(
                Request.builder().method(Request.Method.POST).path("/exec/abc/start")
                        .bodyBytes("{}".getBytes(StandardCharsets.UTF_8)).build(),
                Request.builder().method(Request.Method.GET).path("/containers/abc/logs?follow=1").build(),
                Request.builder().method(Request.Method.POST).path("/containers/abc/attach?stream=1").build(),
                Request.builder().method(Request.Method.GET).path("/_ping").build())) {
            FakeTransport delegate = new FakeTransport(attempt -> {
                throw brokenPipe();
            });
            RetryingDockerHttpClient client =
                    RetryingDockerHttpClient.forContainerWaits(delegate, MAX_ATTEMPTS, 0L);

            assertThrows(RuntimeException.class, () -> client.execute(request), request.path());
            assertEquals(1, delegate.calls.get(), request.path());
        }
    }

    @Test
    void retriesOnlyANamedVolumeCreate() {
        // Catches: replaying an unnamed volume create, which makes a second volume and orphans the
        // first; a named one is safe because docker returns the existing volume.
        assertEquals(2, volumeCreateAttempts("{\"Name\":\"floci-aws-data\",\"Labels\":{}}"));
        assertEquals(1, volumeCreateAttempts("{\"Labels\":{}}"));
        assertEquals(1, volumeCreateAttempts("{\"Name\":\"\"}"));
        assertEquals(1, volumeCreateAttempts(null));
    }

    private static int volumeCreateAttempts(String json) {
        Response ok = mock(Response.class);
        FakeTransport delegate = new FakeTransport(attempt -> {
            if (attempt == 1) {
                throw brokenPipe();
            }
            return ok;
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
        Request.Builder builder = Request.builder().method(Request.Method.POST).path("/volumes/create");
        if (json != null) {
            builder.bodyBytes(json.getBytes(StandardCharsets.UTF_8));
        }
        try {
            client.execute(builder.build());
        } catch (RuntimeException expected) {
            // a refused replay surfaces the first attempt's failure; only the attempt count matters
        }
        return delegate.calls.get();
    }

    @Test
    void retriesNamedContainerCreate() {
        // Catches: over-broad exclusion that stops replaying named creates, which are safe
        // because the caller adopts the container on a 409.
        Response ok = mock(Response.class);
        FakeTransport delegate = new FakeTransport(attempt -> {
            if (attempt == 1) {
                throw brokenPipe();
            }
            return ok;
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
        Request create = Request.builder()
                .method(Request.Method.POST)
                .path("/containers/create?platform=linux%2Famd64&name=floci-x")
                .bodyBytes("{}".getBytes(StandardCharsets.UTF_8))
                .build();

        assertSame(ok, client.execute(create));
        assertEquals(2, delegate.calls.get());
    }

    @Test
    void doesNotRetryNonTransientFailures() {
        // Pool exhaustion: retrying re-enters another full connection-request wait and adds
        // pressure to an already-starved pool. isTransientIo deliberately excludes it.
        RuntimeException poolExhausted =
                new RuntimeException(new ConnectionRequestTimeoutException("no free lease"));
        FakeTransport exhaustedDelegate = new FakeTransport(attempt -> {
            throw poolExhausted;
        });
        RetryingDockerHttpClient exhaustedClient =
                new RetryingDockerHttpClient(exhaustedDelegate, MAX_ATTEMPTS, 0L);
        Request ping = Request.builder().method(Request.Method.GET).path("/_ping").build();

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> exhaustedClient.execute(ping));
        assertSame(poolExhausted, thrown, "pool exhaustion must surface unchanged");
        assertEquals(1, exhaustedDelegate.calls.get(), "pool exhaustion must not be retried");

        // A genuine daemon rejection (e.g. a 409 name conflict raised above the transport as a
        // DockerException) never clears on a retry either.
        IllegalStateException rejection = new IllegalStateException("Conflict: name already in use");
        FakeTransport rejectedDelegate = new FakeTransport(attempt -> {
            throw rejection;
        });
        RetryingDockerHttpClient rejectedClient =
                new RetryingDockerHttpClient(rejectedDelegate, MAX_ATTEMPTS, 0L);

        IllegalStateException surfaced =
                assertThrows(IllegalStateException.class, () -> rejectedClient.execute(ping));
        assertSame(rejection, surfaced, "a daemon rejection must surface unchanged");
        assertEquals(1, rejectedDelegate.calls.get());
    }

    @Test
    void execute_missingDockerSocket_failsWithoutRetry() {
        RuntimeException missingSocket = new RuntimeException(new SocketException("No such file or directory"));
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw missingSocket;
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
        Request list = Request.builder().method(Request.Method.GET).path("/containers/json").build();

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(list));
        assertSame(missingSocket, thrown);
        assertEquals(1, delegate.calls.get(), "a missing docker socket must not be retried");
    }

    @Test
    void execute_dockerSocketPermissionDenied_failsWithoutRetry() {
        RuntimeException denied = new RuntimeException(new BindException("Permission denied"));
        FakeTransport delegate = new FakeTransport(attempt -> {
            throw denied;
        });
        RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);
        Request inspect = Request.builder().method(Request.Method.GET).path("/volumes/data").build();

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(inspect));
        assertSame(denied, thrown);
        assertEquals(1, delegate.calls.get(), "a docker socket this process may not open must not be retried");
    }

    // Catches: the JDK or the docker client changing the text of a socket error that DockerRetry
    // matches by message, which would bring back the retries while the tests above, which build
    // the exceptions by hand, stay green. Not on Windows, where Docker uses a named pipe.
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void execute_realClientOnMissingSocket_failsWithoutRetry(@TempDir Path dir) throws IOException {
        Path missing = dir.resolve("docker.sock");

        Throwable cause = realClientFailure(missing);

        assertInstanceOf(SocketException.class, cause);
        assertEquals("No such file or directory", cause.getMessage());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void execute_realClientOnSocketItMayNotOpen_failsWithoutRetry(@TempDir Path dir) throws IOException {
        Path socketPath = dir.resolve("docker.sock");
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socketPath));
            Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("---------"));
            assumeTrue(cannotConnect(socketPath), "root can open a socket without permissions");

            Throwable cause = realClientFailure(socketPath);

            assertInstanceOf(BindException.class, cause);
            assertEquals("Permission denied", cause.getMessage());
        }
    }

    /**
     * Runs one call through a real {@link FlociDockerHttpClient} on {@code socketPath}, wrapped in
     * {@link RetryingDockerHttpClient}, asserts the transport ran once, and returns the root cause.
     */
    private static Throwable realClientFailure(Path socketPath) throws IOException {
        Request list = Request.builder().method(Request.Method.GET).path("/containers/json").build();
        try (FlociDockerHttpClient real = new FlociDockerHttpClient.Builder()
                .dockerHost(URI.create("unix://" + socketPath.toUri().getRawPath()))
                .build()) {
            FakeTransport delegate = new FakeTransport(attempt -> real.execute(list));
            RetryingDockerHttpClient client = new RetryingDockerHttpClient(delegate, MAX_ATTEMPTS, 0L);

            RuntimeException thrown = assertThrows(RuntimeException.class, () -> client.execute(list));
            assertEquals(1, delegate.calls.get(), "an unusable docker socket must not be retried");
            Throwable cause = thrown;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            return cause;
        }
    }

    private static boolean cannotConnect(Path socketPath) {
        try (SocketChannel ignored = SocketChannel.open(UnixDomainSocketAddress.of(socketPath))) {
            return false;
        } catch (IOException expected) {
            // The socket cannot be opened, which is the state the test needs.
            return true;
        }
    }

    // Catches: the control-plane transport losing its retries, the streaming transport losing the
    // container-wait replay, or the streaming transport replaying a log stream.
    @Test
    void producerWrapsEachTransportInItsOwnReplayPolicy() {
        DockerHttpClient raw = new FakeTransport(attempt -> null);
        DockerHttpClient controlPlane = DockerClientProducer.wrapForRole(raw, "control-plane", Duration.ofSeconds(30));

        assertSame(RetryingDockerHttpClient.class, controlPlane.getClass(),
                "the control-plane transport must be wrapped in the retry decorator");
        assertNotSame(raw, controlPlane);

        FakeTransport failing = new FakeTransport(attempt -> {
            throw brokenPipe();
        });
        DockerHttpClient streaming = DockerClientProducer.wrapForRole(failing, "streaming", Duration.ofSeconds(30));
        Request logs = Request.builder().method(Request.Method.GET).path("/containers/abc/logs?follow=1").build();

        assertInstanceOf(RetryingDockerHttpClient.class, streaming,
                "the streaming transport must replay container waits");
        assertThrows(RuntimeException.class, () -> streaming.execute(logs));
        assertEquals(1, failing.calls.get(), "the streaming transport must never replay a log stream");
    }
}
