package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A container port published by a natively running Floci that listens on loopback lands on the host's loopback only,
 * and Floci still reaches it there.
 */
@ResourceLock(value = ParallelLocks.DOCKER_ACTIVE_STREAMS, mode = ResourceAccessMode.READ)
@ResourceLock(ParallelLocks.CONFIG_MAPPING)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PublishedPortAddressDockerIntegrationTest {

    private static final int CONTAINER_PORT = 8080;

    // Catches: a publish that binds every host interface while Floci itself listens on loopback, which hands the LAN
    // an engine or console the API withholds; and a loopback bind Floci then fails to reach.
    @Test
    void aLoopbackFlocisPublishedPortIsBoundOnLoopbackAndStillReached() throws Exception {
        ContainerDetector containerDetector = new ContainerDetector();
        Assumptions.assumeFalse(containerDetector.isRunningInContainer(), "Floci reaches published ports natively");
        EmulatorConfig config = new SmallRyeConfigBuilder().withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);
        try (DockerClient docker = new DockerClientProducer(config).dockerClient()) {
            Assumptions.assumeTrue(DockerAvailability.answers(docker), "Docker daemon is unavailable");
            DockerAvailability.assumeLinuxDocker(docker);
            try (PullImageResultCallback pulled = new PullImageResultCallback()) {
                assertTrue(docker.pullImageCmd(TestImages.BUSYBOX).exec(pulled).awaitCompletion(120, TimeUnit.SECONDS));
            }
            ImageProvider images = mock(ImageProvider.class);
            when(images.ensureImageExists(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
            PublishedPortAddress loopbackFloci = new PublishedPortAddress(config, () -> "127.0.0.1", config::port,
                    containerDetector, mock(OwnPortPublications.class), SshDockerEndpoint.none());
            ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, images, containerDetector,
                    config, GelfLogListener.disabled(), loopbackFloci);
            ContainerSpec spec = new ContainerBuilder(config, mock(DockerHostResolver.class),
                    mock(EmbeddedDnsServer.class))
                    .newContainer(TestImages.BUSYBOX)
                    .withName("floci-published-port-" + UUID.randomUUID())
                    .withCmd(List.of("sh", "-c", "mkdir -p /www && echo published > /www/index.html"
                            + " && exec httpd -f -p " + CONTAINER_PORT + " -h /www"))
                    .withDynamicPort(CONTAINER_PORT)
                    .build();

            ContainerInfo info = manager.createAndStart(spec);
            try {
                Ports.Binding[] bindings = docker.inspectContainerCmd(info.containerId()).exec()
                        .getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(CONTAINER_PORT));
                assertTrue(bindings != null && bindings.length > 0, "the port is published");
                assertEquals(List.of("127.0.0.1"),
                        Arrays.stream(bindings).map(Ports.Binding::getHostIp).distinct().toList());

                EndpointInfo endpoint = info.getEndpoint(CONTAINER_PORT);
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://" + endpoint.host() + ":" + endpoint.port() + "/index.html"))
                        .timeout(Duration.ofSeconds(5)).build();
                await().atMost(Duration.ofSeconds(30)).ignoreExceptions().untilAsserted(() -> assertEquals(
                        "published", http.send(request, HttpResponse.BodyHandlers.ofString()).body().strip()));
            } finally {
                docker.removeContainerCmd(info.containerId()).withForce(true).exec();
            }
        }
    }
}
