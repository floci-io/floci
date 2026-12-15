package io.floci.aws.services.appsync.graphql.js;

import com.github.dockerjava.api.model.Container;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Answers;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * The pre-configured URL path: a server someone else is already running, with no container
 * management at all. Same contract as {@code floci.services.duck.url}.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class NodeAppSyncJsRuntimeTest {

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
    private final ContainerDetector containerDetector = mock(ContainerDetector.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.JsRuntimeConfig jsRuntime = mock(EmulatorConfig.JsRuntimeConfig.class);

    private HttpServer server;
    private final List<String> requestedPaths = new ArrayList<>();
    private NodeAppSyncJsRuntime runtime;
    private volatile boolean failEvaluate;

    @BeforeEach
    void startStubRuntime() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestedPaths.add(exchange.getRequestURI().getPath());
            if (failEvaluate && "/evaluate".equals(exchange.getRequestURI().getPath())) {
                // Dropped without a response, so the client sees a transport failure. A 500 would
                // not do: post() rethrows an AwsException before reaching the path under test.
                exchange.close();
                return;
            }
            byte[] body = ("/health".equals(exchange.getRequestURI().getPath())
                    ? "{\"ok\":true,\"runtime\":\"stub\"}"
                    : "{\"ok\":true,\"result\":\"from-the-stub\",\"stash\":{},\"earlyReturn\":false,\"errors\":[]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.AppSyncServiceConfig appsync = mock(EmulatorConfig.AppSyncServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.appsync()).thenReturn(appsync);
        when(appsync.jsRuntime()).thenReturn(jsRuntime);
        when(jsRuntime.enabled()).thenReturn(true);
        when(jsRuntime.enforceAppsyncSubset()).thenReturn(true);
        when(jsRuntime.evaluationTimeoutSeconds()).thenReturn(5);
        when(jsRuntime.url()).thenReturn(
                Optional.of("http://127.0.0.1:" + server.getAddress().getPort()));

        runtime = new NodeAppSyncJsRuntime(containerBuilder, lifecycleManager, logStreamer,
                containerDetector, config, mock(RegionResolver.class), JacksonConfig.jsonMapper());
    }

    @AfterEach
    void stopStubRuntime() {
        server.stop(0);
    }

    @Test
    void aPreConfiguredUrlIsUsedWithoutTouchingDocker() {
        JsEvaluation evaluation = runtime.evaluate("export function request() { return {}; }",
                "request", Map.of("arguments", Map.of()));

        assertEquals("from-the-stub", evaluation.result());
        // The point of the knob: no image pull, no container created, adopted or inspected.
        verifyNoInteractions(containerBuilder);
        verifyNoInteractions(lifecycleManager);
        verifyNoInteractions(logStreamer);
        assertTrue(requestedPaths.contains("/health"), "the configured URL is probed before use");
        assertTrue(requestedPaths.contains("/evaluate"), "the evaluation goes to the configured URL");
    }

    @Test
    void launchCommandCarriesOnlyTheServerWithinTheShellArgumentLimit() throws IOException {
        String command = runtime.startCommand();
        assertTrue(command.length() < 128 * 1024, "container command exceeds Linux MAX_ARG_STRLEN");

        String[] sections = command.split("echo ");
        assertEquals(2, sections.length);
        assertTrue(sections[1].contains("| base64 -d > /tmp/floci-appsync-js-runtime.mjs"));
        assertEquals(resource("appsync/appsync-js-runtime.mjs"), decode(sections[1]));
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String decode(String section) {
        String encoded = section.substring(0, section.indexOf(' '));
        return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
    }

    @Test
    void aSurvivingSidecarIsAdoptedThroughTheNetworkItWasCreatedOn() throws IOException {
        when(jsRuntime.url()).thenReturn(Optional.empty());
        when(jsRuntime.containerName()).thenReturn("appsync-js-runtime-test");
        when(jsRuntime.dockerNetwork()).thenReturn(Optional.of("js-net"));
        when(containerBuilder.resolveDockerNetwork(Optional.of("js-net"))).thenReturn(Optional.of("js-net"));
        String digest = Digests.sha256Hex(resource("appsync/appsync-js-runtime.mjs")).substring(0, 16);
        Container survivor = mock(Container.class);
        when(survivor.getId()).thenReturn("survivor");
        when(survivor.getLabels()).thenReturn(Map.of("io.floci.appsync.js-runtime.script", digest,
                "io.floci.appsync.js-runtime.init", "true"));
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(survivor));
        when(lifecycleManager.adopt("survivor", List.of(4600), Optional.of("js-net"))).thenReturn(
                new ContainerInfo("survivor", Map.of(4600,
                        new EndpointInfo("127.0.0.1", server.getAddress().getPort()))));

        runtime.ensureStarted();

        verify(lifecycleManager).adopt("survivor", List.of(4600), Optional.of("js-net"));
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void aSidecarWithAnOldScriptDigestIsReplaced() throws IOException {
        when(jsRuntime.url()).thenReturn(Optional.empty());
        when(jsRuntime.image()).thenReturn("node:22-alpine");
        when(jsRuntime.containerName()).thenReturn("appsync-js-runtime-test");
        when(jsRuntime.port()).thenReturn(0);
        when(jsRuntime.startTimeoutSeconds()).thenReturn(5);
        when(jsRuntime.dockerNetwork()).thenReturn(Optional.empty());
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        Container stale = mock(Container.class);
        when(stale.getId()).thenReturn("old-script");
        when(stale.getLabels()).thenReturn(Map.of(
                "io.floci.appsync.js-runtime.script", "old-script-digest"));
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(stale));

        ContainerBuilder.Builder builder =
                mock(ContainerBuilder.Builder.class, withSettings().defaultAnswer(Answers.RETURNS_SELF));
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("new-script",
                Map.of(4600, new EndpointInfo("127.0.0.1", server.getAddress().getPort()))));

        runtime.ensureStarted();

        verify(lifecycleManager).stopAndRemove("old-script", null);
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(lifecycleManager).createAndStart(any());
        verify(builder).withInit();
    }


    @Test
    void aSidecarStartedWithoutAnInitProcessIsReplaced() throws IOException {
        when(jsRuntime.url()).thenReturn(Optional.empty());
        when(jsRuntime.image()).thenReturn("node:22-alpine");
        when(jsRuntime.containerName()).thenReturn("appsync-js-runtime-test");
        when(jsRuntime.port()).thenReturn(0);
        when(jsRuntime.startTimeoutSeconds()).thenReturn(5);
        when(jsRuntime.dockerNetwork()).thenReturn(Optional.empty());
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        String digest = Digests.sha256Hex(resource("appsync/appsync-js-runtime.mjs")).substring(0, 16);
        Container withoutInit = mock(Container.class);
        when(withoutInit.getId()).thenReturn("without-init");
        when(withoutInit.getLabels()).thenReturn(Map.of("io.floci.appsync.js-runtime.script", digest));
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(withoutInit));

        ContainerBuilder.Builder builder =
                mock(ContainerBuilder.Builder.class, withSettings().defaultAnswer(Answers.RETURNS_SELF));
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("with-init",
                Map.of(4600, new EndpointInfo("127.0.0.1", server.getAddress().getPort()))));

        runtime.ensureStarted();

        verify(lifecycleManager).stopAndRemove("without-init", null);
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(builder).withInit();
        verify(builder).withLabel("io.floci.appsync.js-runtime.init", "true");
    }

    /**
     * The window the concurrency fix closes: a failing evaluation used to clear containerId without
     * stopping the container, so the only handle to a live sidecar was dropped and teardown could
     * not reach it. Racing failures against startup, every container this runtime creates must also
     * be stopped.
     */
    @Test
    void aFailedEvaluationRacingStartupNeverLeavesAContainerBehind() throws Exception {
        when(jsRuntime.url()).thenReturn(Optional.empty());
        when(jsRuntime.image()).thenReturn("node:22-alpine");
        when(jsRuntime.containerName()).thenReturn("appsync-js-runtime-test");
        when(jsRuntime.port()).thenReturn(0);
        when(jsRuntime.startTimeoutSeconds()).thenReturn(5);
        when(jsRuntime.keepRunningOnShutdown()).thenReturn(false);
        when(jsRuntime.dockerNetwork()).thenReturn(Optional.empty());
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.empty());

        // A fluent builder that yields a spec, and a lifecycle manager that hands out a fresh
        // container each time, pointed at the stub whose /evaluate always fails.
        ContainerBuilder.Builder builder =
                mock(ContainerBuilder.Builder.class, withSettings().defaultAnswer(Answers.RETURNS_SELF));
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        Set<String> created = ConcurrentHashMap.newKeySet();
        Set<String> stopped = ConcurrentHashMap.newKeySet();
        AtomicInteger counter = new AtomicInteger();
        when(lifecycleManager.createAndStart(any())).thenAnswer(invocation -> {
            String id = "container-" + counter.incrementAndGet();
            created.add(id);
            return new ContainerInfo(id, Map.of(4600,
                    new EndpointInfo("127.0.0.1", server.getAddress().getPort())));
        });
        Mockito.doAnswer(invocation -> {
            stopped.add(invocation.getArgument(0));
            return null;
        }).when(lifecycleManager).stopAndRemove(anyString(), any());

        failEvaluate = true;
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    runtime.evaluate("export function request() { return {}; }", "request", Map.of());
                } catch (Exception expected) {
                    // every evaluation fails; the point is what happens to the container
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "the racing evaluations did not finish");
        pool.shutdownNow();

        runtime.stopManagedContainers();

        assertTrue(created.size() > 0, "the race never started a container, so it proves nothing");
        assertEquals(created, stopped,
                "every sidecar this runtime created must also be stopped; one left in `created` "
                        + "only is a container leaked by a failed evaluation clearing its id");
    }

    @Test
    void stoppingManagedContainersLeavesAPreConfiguredServerAlone() {
        runtime.evaluate("export function request() { return {}; }", "request", Map.of());

        runtime.stopManagedContainers();

        // Not ours to stop: nothing was started, so nothing is removed.
        verifyNoInteractions(lifecycleManager);
    }
}
