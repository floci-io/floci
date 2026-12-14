package io.floci.aws.services.lambda.launcher;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.DockerExitEvents;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiServerFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A stored hot-reload function is checked against the hot-reload settings in force when it starts,
 * so one created under a wider allow-list, or before the allow-list was required, mounts nothing the
 * current settings refuse. The refusal comes before any resource is allocated.
 */
class ContainerLauncherHotReloadTest {

    private final RuntimeApiServerFactory runtimeApiServerFactory = mock(RuntimeApiServerFactory.class);

    private ContainerLauncher launcher(boolean enabled, Optional<List<String>> allowedPaths) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().lambda().codeVolumePopulateConcurrency()).thenReturn(Optional.empty());
        when(config.services().lambda().hotReload().enabled()).thenReturn(enabled);
        when(config.services().lambda().hotReload().allowedPaths()).thenReturn(allowedPaths);
        return new ContainerLauncher(null, null, null, null, null, null, runtimeApiServerFactory, null, config,
                null, null, null, null, null, null, null, mock(DockerExitEvents.class));
    }

    private static LambdaFunction hotReloadFunction(String hostPath) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("stored-hot-reload-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setHotReloadHostPath(hostPath);
        return fn;
    }

    @Test
    void aStoredPathOutsideTheAllowListIsNotMounted() {
        ContainerLauncher launcher = launcher(true, Optional.of(List.of("/home/ci/code")));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> launcher.launch(hotReloadFunction("/home/user/.ssh")));

        assertTrue(error.getMessage().contains("stored-hot-reload-fn"), error.getMessage());
        assertTrue(error.getMessage().contains("not under an allowed hot-reload mount prefix"), error.getMessage());
        verify(runtimeApiServerFactory, never()).create();
    }

    @Test
    void aStoredPathIsNotMountedWithoutAnAllowList() {
        ContainerLauncher launcher = launcher(true, Optional.empty());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> launcher.launch(hotReloadFunction("/home/ci/code")));

        assertTrue(error.getMessage().contains("FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS"), error.getMessage());
        verify(runtimeApiServerFactory, never()).create();
    }

    @Test
    void aStoredPathIsNotMountedOnceHotReloadIsDisabled() {
        ContainerLauncher launcher = launcher(false, Optional.of(List.of("/home/ci/code")));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> launcher.launchProvisioned(hotReloadFunction("/home/ci/code")));

        assertTrue(error.getMessage().contains("Hot-reload is disabled"), error.getMessage());
        verify(runtimeApiServerFactory, never()).create();
    }
}
