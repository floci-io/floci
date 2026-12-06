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
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for the ECR registry exec test");
    }

    @Test
    void manifestListingsLeaveNoZombieInTheRegistry() {
        int port = new PortAllocator(dockerClient).allocate(15900, 16099);
        EmulatorConfig config = EcrRegistryTestConfig.memoryRegistry("ecrreap", port, port);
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
}
