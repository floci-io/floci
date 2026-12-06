package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.HostBlindPortAllocator;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several emulators sharing one Docker daemon and one ECR port range, whose allocators cannot see
 * each other's ports: what two starts racing between the probe and {@code docker run} look like,
 * so only Docker's bind conflict tells them apart.
 */
@QuarkusTest
class EcrRegistryPortConflictDockerIntegrationTest {

    @Inject
    DockerClient dockerClient;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @Inject
    ContainerLogStreamer logStreamer;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    CurrentContainerNetworkResolver networkResolver;

    @Inject
    RegionResolver regionResolver;

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for the ECR port conflict test");
    }

    @Test
    void registriesCompetingForOneRangeStartOnDifferentPortsUntilItIsExhausted() {
        int port = freePortPair();
        EmulatorConfig configA = config(port);
        EmulatorConfig configB = config(port);
        EmulatorConfig configC = config(port);
        PortAllocator allocatorB = new HostBlindPortAllocator();
        PortAllocator allocatorC = new HostBlindPortAllocator();
        EcrRegistryManager a = manager(configA, new HostBlindPortAllocator());
        EcrRegistryManager b = manager(configB, allocatorB);
        EcrRegistryManager c = manager(configC, allocatorC);
        try {
            a.ensureStarted();
            b.ensureStarted();

            assertEquals(port, a.effectivePort());
            assertEquals(port + 1, b.effectivePort());
            assertTrue(SidecarHealthHelper.probeHealth(a.httpClient().baseUrl(), "/v2/")
                    && SidecarHealthHelper.probeHealth(b.httpClient().baseUrl(), "/v2/"),
                    "both registries must answer on their own port");
            assertEquals(port, allocatorB.allocate(port, port + 1), "the refused port must be released");

            RuntimeException ex = assertThrows(RuntimeException.class, c::ensureStarted);
            assertTrue(ex.getMessage().contains("[" + port + ", " + (port + 1) + "]"), ex.getMessage());
            assertFalse(c.isStarted());
            assertTrue(lifecycleManager.findByName(
                    ContainerStorageHelper.dockerName(configC, "ecr-registry")).isEmpty(),
                    "a container Docker refused to start must be removed");
            assertEquals(port, allocatorC.allocate(port, port + 1), "refused ports must be released");
            assertEquals(port + 1, allocatorC.allocate(port, port + 1), "refused ports must be released");
        } finally {
            a.shutdown();
            b.shutdown();
            c.shutdown();
        }
    }

    private EcrRegistryManager manager(EmulatorConfig config, PortAllocator allocator) {
        return new EcrRegistryManager(containerBuilder, lifecycleManager, logStreamer, containerDetector,
                networkResolver, allocator, config, regionResolver);
    }

    private static EmulatorConfig config(int basePort) {
        return EcrRegistryTestConfig.memoryRegistry("ecrport", basePort, basePort + 1);
    }

    private int freePortPair() {
        PortAllocator probe = new PortAllocator(dockerClient);
        int port = probe.allocate(15100, 15899);
        for (int next = probe.allocate(port + 1, 15899); next != port + 1; next = probe.allocate(next + 1, 15899)) {
            port = next;
        }
        return port;
    }
}
