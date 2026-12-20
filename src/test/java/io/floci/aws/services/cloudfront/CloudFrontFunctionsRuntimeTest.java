package io.floci.aws.services.cloudfront;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.HostConfig;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Answers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** The runtime against a server someone else is running, configured by URL, so no container is managed. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CloudFrontFunctionsRuntimeTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.CloudFrontFunctionsRuntimeConfig runtimeConfig =
            mock(EmulatorConfig.CloudFrontFunctionsRuntimeConfig.class);
    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
    private final ContainerDetector containerDetector = mock(ContainerDetector.class);
    private final AtomicReference<String> runBody = new AtomicReference<>();
    private final AtomicReference<String> runAnswer = new AtomicReference<>();
    private HttpServer server;
    private CloudFrontFunctionsRuntime runtime;

    @BeforeEach
    void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = "{\"ok\":true}";
            if ("/run".equals(exchange.getRequestURI().getPath())) {
                runBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                body = runAnswer.get();
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.CloudFrontServiceConfig cloudfront = mock(EmulatorConfig.CloudFrontServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.cloudfront()).thenReturn(cloudfront);
        when(cloudfront.functionsRuntime()).thenReturn(runtimeConfig);
        when(runtimeConfig.enabled()).thenReturn(true);
        when(runtimeConfig.functionTimeoutMillis()).thenReturn(1000);
        when(runtimeConfig.url()).thenReturn(Optional.of("http://127.0.0.1:" + server.getAddress().getPort()));
        runtime = new CloudFrontFunctionsRuntime(containerBuilder, lifecycleManager, logStreamer, containerDetector,
                config, mock(RegionResolver.class), JacksonConfig.jsonMapper());
    }

    @AfterEach
    void stopStubServer() {
        server.stop(0);
    }

    @Test
    void runSendsTheCodeAndEventAndAnswersTheResult() {
        runAnswer.set("{\"ok\":true,\"result\":{\"uri\":\"/index.html\"}}");

        assertEquals("/index.html", runtime.run("function handler(e) { return e; }",
                Map.of("request", Map.of("uri", "/"))).path("uri").asString());
        assertTrue(runBody.get().contains("\"code\":\"function handler(e) { return e; }\""));
        assertTrue(runBody.get().contains("\"timeoutMs\":1000"));
    }

    @Test
    void aFunctionErrorIsACloudFrontFunctionException() {
        runAnswer.set("{\"ok\":false,\"error\":{\"message\":\"Script execution timed out after 1000ms\"}}");

        CloudFrontFunctionException error = assertThrows(CloudFrontFunctionException.class,
                () -> runtime.run("function handler(e) { while (true) {} }", Map.of()));
        assertEquals("Script execution timed out after 1000ms", error.getMessage());
    }

    @Test
    void launchCommandCarriesTheServerScript() throws IOException {
        String command = runtime.startCommand();

        String[] sections = command.split("echo ");
        assertEquals(2, sections.length);
        assertTrue(sections[1].contains("| base64 -d > /tmp/floci-cloudfront-functions-runtime.mjs"));
        String encoded = sections[1].substring(0, sections[1].indexOf(' '));
        assertEquals(resource("cloudfront/cloudfront-functions-runtime.mjs"),
                new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8));
    }

    @Test
    void failedHealthProbeRemovesTheStartedContainer() {
        managedContainer();
        when(runtimeConfig.startTimeoutSeconds()).thenReturn(0);

        AwsException error = assertThrows(AwsException.class, () -> runtime.ensureStarted());

        assertTrue(error.getMessage().contains("did not become healthy"));
        verify(lifecycleManager).stopAndRemove("started", null);
    }

    @Test
    void survivorStartedFromAnotherImageIsReplaced() throws IOException {
        ContainerBuilder.Builder builder = managedContainer();
        String digest = Digests.sha256Hex(resource("cloudfront/cloudfront-functions-runtime.mjs"))
                .substring(0, 16);
        Container survivor = mock(Container.class);
        when(survivor.getId()).thenReturn("survivor");
        when(survivor.getLabels()).thenReturn(Map.of(
                "io.floci.cloudfront.functions-runtime.script", digest,
                "io.floci.cloudfront.functions-runtime.image", "node:20-alpine",
                "io.floci.cloudfront.functions-runtime.init", "true"));
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(survivor));

        runtime.ensureStarted();

        verify(lifecycleManager).stopAndRemove("survivor", null);
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(lifecycleManager).createAndStart(any());
        verify(builder).withLabel("io.floci.cloudfront.functions-runtime.image", "node:22-alpine");
    }

    @Test
    void matchingSurvivorIsAdopted() throws IOException {
        managedContainer();
        when(runtimeConfig.dockerNetwork()).thenReturn(Optional.of("functions-net"));
        when(containerBuilder.resolveDockerNetwork(Optional.of("functions-net")))
                .thenReturn(Optional.of("functions-net"));
        String digest = Digests.sha256Hex(resource("cloudfront/cloudfront-functions-runtime.mjs"))
                .substring(0, 16);
        Container survivor = mock(Container.class);
        when(survivor.getId()).thenReturn("survivor");
        when(survivor.getLabels()).thenReturn(Map.of(
                "io.floci.cloudfront.functions-runtime.script", digest,
                "io.floci.cloudfront.functions-runtime.image", "node:22-alpine",
                "io.floci.cloudfront.functions-runtime.init", "true"));
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(survivor));
        stubExistingNetworkMode("survivor", "functions-net");
        when(lifecycleManager.adopt("survivor", List.of(4600), Optional.of("functions-net")))
                .thenReturn(new ContainerInfo("survivor", Map.of(4600,
                        new EndpointInfo("127.0.0.1", server.getAddress().getPort()))));

        runtime.ensureStarted();

        verify(lifecycleManager).adopt("survivor", List.of(4600), Optional.of("functions-net"));
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void hostNetworkModeIsRefusedBeforeCreatingTheSidecar() {
        managedContainer();
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.of("host"));

        AwsException error = assertThrows(AwsException.class, () -> runtime.ensureStarted());

        assertTrue(error.getMessage().contains("host"));
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void containerNetworkModeIsRefusedBeforeCreatingTheSidecar() {
        managedContainer();
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.of("container:other"));

        AwsException error = assertThrows(AwsException.class, () -> runtime.ensureStarted());

        assertTrue(error.getMessage().contains("container:other"));
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void survivorOnHostNetworkIsReplaced() throws IOException {
        assertSurvivorReplaced("host");
    }

    @Test
    void survivorOnContainerNetworkIsReplaced() throws IOException {
        assertSurvivorReplaced("container:other");
    }

    @Test
    void resetStopsTheSidecarEvenWhenKeepRunningOnShutdown() {
        managedContainer();
        when(runtimeConfig.keepRunningOnShutdown()).thenReturn(true);
        runtime.ensureStarted();

        runtime.stopManagedContainers();

        verify(lifecycleManager).stopAndRemove("started", null);
    }

    @Test
    void shutdownKeepsTheSidecarWhenConfigured() {
        managedContainer();
        when(runtimeConfig.keepRunningOnShutdown()).thenReturn(true);
        runtime.ensureStarted();

        runtime.beginShutdown();
        runtime.stopManagedContainers();

        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
    }

    private ContainerBuilder.Builder managedContainer() {
        when(runtimeConfig.url()).thenReturn(Optional.empty());
        when(runtimeConfig.image()).thenReturn("node:22-alpine");
        when(runtimeConfig.containerName()).thenReturn("cloudfront-functions-runtime-test");
        when(runtimeConfig.port()).thenReturn(0);
        when(runtimeConfig.startTimeoutSeconds()).thenReturn(5);
        when(runtimeConfig.keepRunningOnShutdown()).thenReturn(false);
        when(runtimeConfig.dockerNetwork()).thenReturn(Optional.empty());
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class,
                withSettings().defaultAnswer(Answers.RETURNS_SELF));
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("node:22-alpine"));
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.empty());
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("started",
                Map.of(4600, new EndpointInfo("127.0.0.1", server.getAddress().getPort()))));
        return builder;
    }

    private void assertSurvivorReplaced(String networkMode) throws IOException {
        managedContainer();
        String digest = Digests.sha256Hex(resource("cloudfront/cloudfront-functions-runtime.mjs"))
                .substring(0, 16);
        Container survivor = mock(Container.class);
        when(survivor.getId()).thenReturn("survivor");
        when(survivor.getLabels()).thenReturn(Map.of(
                "io.floci.cloudfront.functions-runtime.script", digest,
                "io.floci.cloudfront.functions-runtime.image", "node:22-alpine",
                "io.floci.cloudfront.functions-runtime.init", "true"));
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(survivor));
        stubExistingNetworkMode("survivor", networkMode);

        runtime.ensureStarted();

        verify(lifecycleManager).stopAndRemove("survivor", null);
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(lifecycleManager).createAndStart(any());
    }

    private void stubExistingNetworkMode(String containerId, String networkMode) {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        HostConfig hostConfig = mock(HostConfig.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectContainerCmd(containerId)).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getNetworkMode()).thenReturn(networkMode);
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
