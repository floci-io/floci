package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.HostBlindPortAllocator;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/** Commands Floci execs into the backing registry, such as the lifecycle sweep's manifest listing, must not outlive it. */
@QuarkusTest
class EcrRegistryExecReapingDockerIntegrationTest {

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
        Assumptions.assumeTrue(isDockerAvailable(), "Docker daemon must be available for the ECR registry exec test");
    }

    @Test
    void manifestListingsLeaveNoZombieInTheRegistry() {
        EmulatorConfig config = config(freePort());
        EcrRegistryManager manager = new EcrRegistryManager(containerBuilder, lifecycleManager, logStreamer,
                containerDetector, networkResolver, new HostBlindPortAllocator(), config, regionResolver);
        try {
            manager.ensureStarted();
            for (int i = 0; i < 5; i++) {
                manager.heldManifestDigests("000000000000/us-east-1/missing-" + i);
            }
            String registry = lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "ecr-registry"))
                    .orElseThrow().getId();

            // busybox timeout leaves its watchdog running for up to a second after the command; the
            // watchdog is what exits as a zombie, so count once none is left running.
            ContainerExec.Result processes = ContainerExec.run(dockerClient, registry, new String[] {"sh", "-c",
                    "for i in $(seq 50); do ps -o stat=,comm= | grep -q '^[^Z].*timeout' || break; sleep 0.2; done;"
                            + " ps -o stat=,comm="}, 20);

            assertEquals(0, processes.exitCode(), processes.summary());
            assertTrue(processes.stdout().contains("registry"), processes.summary());
            assertEquals(0, processes.stdout().lines().filter(line -> line.startsWith("Z")).count(),
                    processes.summary());
        } finally {
            manager.shutdown();
        }
    }

    private static EmulatorConfig config(int port) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace())
                .thenReturn(Optional.of("ecrreap" + UUID.randomUUID().toString().substring(0, 8)));
        // Empty host-persistent-path selects a named volume, which memory mode removes on shutdown.
        when(config.storage().hostPersistentPath()).thenReturn("");
        when(config.storage().mode()).thenReturn("memory");
        when(config.services().ecr().enabled()).thenReturn(true);
        when(config.services().ecr().registryContainerName()).thenReturn("ecr-registry");
        when(config.services().ecr().registryImage()).thenReturn(TestImages.REGISTRY);
        when(config.services().ecr().registryBasePort()).thenReturn(port);
        when(config.services().ecr().registryMaxPort()).thenReturn(port);
        when(config.services().ecr().dockerNetwork()).thenReturn(Optional.empty());
        return config;
    }

    private int freePort() {
        return new PortAllocator(dockerClient).allocate(15900, 16099);
    }

    private boolean isDockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception ignored) {
            // The assumption in requireDocker reports Docker as unavailable.
            return false;
        }
    }
}
