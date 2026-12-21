package io.floci.aws.core.common.docker;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class FlociSidecarManagerTest {

    private static final FlociSidecarManager.Sidecar SIDECAR = new FlociSidecarManager.Sidecar(
            "test", "Test", 8199, "FLOCI_SERVICES_TEST_IMAGE", "FLOCI_SERVICES_TEST_URL");
    private static final String IMAGE = "floci/floci-sidecar-test:1.1.0";

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig config = config();
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private HttpServer fakeSidecar;

    @AfterEach
    void stopFakeSidecar() {
        if (fakeSidecar != null) {
            fakeSidecar.stop(0);
            fakeSidecar = null;
        }
    }

    @Test
    void configuredUrlSkipsContainerManagement() {
        TestSidecarManager manager = configuredAt("http://test.internal:8199/");

        assertEquals("http://test.internal:8199", manager.ensureReady());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void aManagedSidecarIsStartedUnderItsNameOnItsPortWithWhatItsServiceAdds() throws Exception {
        TestSidecarManager manager = managed();

        String url = startManaged(manager, "test-1");

        assertEquals(url, manager.ensureReady());
        String name = ContainerStorageHelper.dockerName(config, "floci-test");
        verify(lifecycleManager).removeIfExists(name);
        verify(builder).withName(name);
        verify(builder).withDynamicPort(SIDECAR.port());
        verify(builder).withHostDockerInternalOnLinux();
        verify(lifecycleManager, times(1)).createAndStart(any());
    }

    @Test
    void aManagedSidecarThatStopsAnsweringIsRemovedAndForgotten() throws Exception {
        TestSidecarManager manager = managed();
        startManaged(manager, "stale-test");
        stopFakeSidecar();

        assertFalse(manager.isAvailable());
        verify(lifecycleManager).stopAndRemoveStrict("stale-test", null);

        manager.stopManagedContainers();
        verify(lifecycleManager, times(1)).stopAndRemoveStrict("stale-test", null);
        assertFalse(manager.isAvailable(), "nothing is left to probe");
    }

    @Test
    void aStaleContainerDockerCouldNotRemoveIsKeptForTheNextTeardown() throws Exception {
        TestSidecarManager manager = managed();
        startManaged(manager, "stuck-test");
        stopFakeSidecar();
        doThrow(new IllegalStateException("still running")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict("stuck-test", null);

        assertFalse(manager.isAvailable());
        manager.stopManagedContainers();

        verify(lifecycleManager, times(2)).stopAndRemoveStrict("stuck-test", null);
    }

    @Test
    void contractOneSidecarIsAvailable() throws Exception {
        String url = startFakeSidecar(200, "{\"status\":\"ok\",\"name\":\"test\",\"version\":\"1.0.0\",\"contract\":\"1\"}");

        TestSidecarManager manager = configuredAt(url);

        assertTrue(manager.isAvailable());
        assertEquals(url, manager.ensureReady());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void otherContractMajorFailsFastNamingTheFix() throws Exception {
        String url = startFakeSidecar(200, "{\"status\":\"ok\",\"name\":\"test\",\"version\":\"2.3.0\",\"contract\":\"2\"}");

        TestSidecarManager manager = configuredAt(url);

        IllegalStateException available = assertThrows(IllegalStateException.class, manager::isAvailable);
        IllegalStateException ready = assertThrows(IllegalStateException.class, manager::ensureReady);
        assertThat(available.getMessage(), containsString("Test sidecar"));
        assertThat(available.getMessage(), containsString("speaks sidecar contract 2"));
        assertThat(available.getMessage(), containsString("requires contract 1"));
        assertThat(available.getMessage(), containsString("test 2.3.0"));
        assertThat(ready.getMessage(), containsString(SIDECAR.imageEnv()));
        assertThat(ready.getMessage(), containsString(IMAGE));
        assertThat(ready.getMessage(), containsString(SIDECAR.urlEnv()));
        assertThrows(IllegalStateException.class, manager::ensureReady, "a refused sidecar is never kept");
    }

    @Test
    void preContractSidecarWithTextHealthIsAccepted() throws Exception {
        String url = startFakeSidecar(200, "ok");

        TestSidecarManager manager = configuredAt(url);

        assertTrue(manager.isAvailable());
        assertEquals(url, manager.ensureReady());
    }

    @Test
    void unhealthySidecarIsNotReadyRatherThanWrong() throws Exception {
        String url = startFakeSidecar(503, "{\"status\":\"starting\",\"contract\":\"2\"}");

        TestSidecarManager manager = configuredAt(url);

        assertFalse(manager.isAvailable());
        assertEquals(url, manager.ensureReady());
    }

    @Test
    void stopManagedContainersStopsAndForgetsTheManagedContainerOnce() throws Exception {
        TestSidecarManager manager = managed();
        startManaged(manager, "running-test");

        manager.stopManagedContainers();
        manager.stopManagedContainers();

        verify(lifecycleManager, times(1)).stopAndRemoveStrict("running-test", null);
        assertFalse(manager.isAvailable(), "the stopped container's URL is forgotten");
        manager.ensureReady();
        verify(lifecycleManager, times(2)).createAndStart(any());
    }

    @Test
    void stopManagedContainersKeepsTheIdAndDropsTheUrlWhenDockerCouldNotRemoveIt() throws Exception {
        TestSidecarManager manager = managed();
        startManaged(manager, "stuck-test");
        doThrow(new IllegalStateException("still running")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict("stuck-test", null);

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);

        assertFalse(manager.isAvailable(), "no caller is sent to a container that may be stopped");
        manager.stopManagedContainers();
        verify(lifecycleManager, times(2)).stopAndRemoveStrict("stuck-test", null);
    }

    @Test
    void stopManagedContainersLeavesAPreConfiguredUrlAlone() {
        TestSidecarManager manager = configuredAt("http://test.internal:8199/");
        manager.ensureReady();

        manager.stopManagedContainers();

        assertEquals("http://test.internal:8199", manager.ensureReady());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void postSendsJsonAndGivesBackTheStatusAndBodyAnEmptyOneAsAnObject() throws Exception {
        fakeSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeSidecar.createContext("/v1/echo", exchange -> {
            byte[] request = exchange.getRequestBody().readAllBytes();
            boolean json = "application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"));
            exchange.sendResponseHeaders(json ? 400 : 415, request.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(request);
            }
        });
        fakeSidecar.createContext("/v1/none", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        fakeSidecar.start();
        String url = "http://127.0.0.1:" + fakeSidecar.getAddress().getPort();
        HttpClient http = HttpClient.newHttpClient();

        FlociSidecarManager.Response echoed = FlociSidecarManager.post(http, mapper, url, "/v1/echo",
                mapper.createObjectNode().put("error", "bad"));
        FlociSidecarManager.Response none = FlociSidecarManager.post(http, mapper, url, "/v1/none",
                mapper.createObjectNode());

        assertEquals(400, echoed.status());
        assertEquals("bad", JsonNodes.asText(echoed.body().path("error")));
        assertEquals(204, none.status());
        assertTrue(none.body().isObject());
        assertEquals(0, none.body().size());
    }

    @Test
    void describeGivesTheMessageOrTheTypeWhenThereIsNone() {
        assertEquals("refused", FlociSidecarManager.describe(new IOException("refused")));
        assertEquals("IOException", FlociSidecarManager.describe(new IOException(" ")));
    }

    /** A manager that starts and manages its own container. */
    private TestSidecarManager managed() {
        return configuredAt(null);
    }

    /** A manager pointed at a sidecar already running at {@code url}. */
    private TestSidecarManager configuredAt(String url) {
        return new TestSidecarManager(url, containerBuilder, lifecycleManager, config, mapper);
    }

    /** A sidecar whose service adds the host route, as AppSync's GraphQL sidecar does. */
    private static final class TestSidecarManager extends FlociSidecarManager {
        private final String url;

        TestSidecarManager(String url, ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager, EmulatorConfig config, ObjectMapper mapper) {
            super(SIDECAR, containerBuilder, lifecycleManager, config, mapper);
            this.url = url;
        }

        @Override
        protected String image() {
            return IMAGE;
        }

        @Override
        protected Optional<String> configuredUrl() {
            return Optional.ofNullable(url);
        }

        @Override
        protected ContainerBuilder.Builder customize(ContainerBuilder.Builder container) {
            return container.withHostDockerInternalOnLinux();
        }
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(docker);
        when(docker.network()).thenReturn(Optional.empty());
        return config;
    }

    /** Starts {@code manager}'s container as {@code containerId}, its port mapped to a fake sidecar that is healthy. */
    private String startManaged(TestSidecarManager manager, String containerId) throws IOException {
        String url = startFakeSidecar(200, "{\"status\":\"ok\",\"name\":\"test\",\"version\":\"1.1.0\",\"contract\":\"1\"}");
        when(containerBuilder.newContainer(IMAGE)).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo(containerId,
                Map.of(SIDECAR.port(), new EndpointInfo("127.0.0.1", fakeSidecar.getAddress().getPort()))));
        assertEquals(url, manager.ensureReady());
        return url;
    }

    private String startFakeSidecar(int status, String healthBody) throws IOException {
        fakeSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeSidecar.createContext("/health", exchange -> {
            byte[] bytes = healthBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        fakeSidecar.start();
        return "http://127.0.0.1:" + fakeSidecar.getAddress().getPort();
    }
}
