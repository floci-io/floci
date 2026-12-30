package io.floci.aws.services.amplify;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Compute;
import io.floci.aws.services.amplify.RoleCredentials.Access;
import io.floci.aws.services.amplify.model.Job;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AmplifyComputeTest {

    private static final Compute NODE = new Compute("nodejs22.x", "server.js");

    private final ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
    private final ContainerBuilder builder = mock(ContainerBuilder.class);
    private final RoleCredentials credentials = mock(RoleCredentials.class,
            call -> call.getMethod().getReturnType() == Access.class ? new Access(List.of(), null) : null);
    private final AmplifyCompute compute = new AmplifyCompute(new SiteServers(builder, containers,
            mock(ContainerLogStreamer.class), mock(AmplifySiteFiles.class), credentials,
            mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));

    @ParameterizedTest
    @CsvSource({"nodejs20.x, node:20", "nodejs24.x, node:24"})
    void runtimeNamesTheImage(String runtime, String image) {
        assertEquals(image, AmplifyCompute.image(runtime));
    }

    @Test
    void jobThatIsGoneGetsNoServer() {
        IOException refused = assertThrows(IOException.class, () -> compute.serverOf(job(1), NODE, null, () -> false));

        assertEquals("arn is no longer deployed.", refused.getMessage());
        verify(containers, never()).create(any());
    }

    @Test
    void jobDeletedWhileItsServerStartsLeavesNoContainer() {
        when(builder.newContainer(any())).thenReturn(mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        when(containers.getDockerClient()).thenReturn(mock(DockerClient.class, RETURNS_DEEP_STUBS));
        when(containers.create(any())).thenAnswer(call -> {
            compute.stop(job(1).filesId());
            return "c1";
        });

        assertThrows(IOException.class, () -> compute.serverOf(job(1), NODE, null, () -> true));

        verify(containers, never()).startCreated(any(), any());
        verify(containers, timeout(5000)).stopAndRemove("c1", null, 1);
    }

    @Test
    void deploymentStopsTheServerItReplaced() {
        when(builder.newContainer(any())).thenReturn(mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        when(containers.getDockerClient()).thenReturn(mock(DockerClient.class, RETURNS_DEEP_STUBS));
        when(containers.create(any())).thenAnswer(call -> {
            compute.stopReplacedBy(job(1));
            compute.stopReplacedBy(job(2));
            return "c1";
        });

        assertEquals("arn is no longer deployed.", assertThrows(IOException.class,
                () -> compute.serverOf(job(1), NODE, null, () -> true)).getMessage());
        verify(containers, timeout(5000)).stopAndRemove("c1", null, 1);
    }

    @Test
    void failedStartIsToldAndTheNextVisitorTriesAgain() {
        when(builder.newContainer(any())).thenThrow(new IllegalStateException("no Docker"));

        for (int visitor = 0; visitor < 2; visitor++) {
            assertEquals("no Docker", assertThrows(IOException.class,
                    () -> compute.serverOf(job(1), NODE, null, () -> true)).getMessage());
        }
        verify(builder, times(2)).newContainer("node:22");
    }

    private static Job job(int number) {
        return new Job("000000000000", "us-east-1", "d1", "main", number, "arn", Job.SUCCEED, 0, true, 0.0, 0.0, null,
                null, null, "files" + number, List.of(), new Job.Build("RELEASE", null, null, null, true));
    }
}
