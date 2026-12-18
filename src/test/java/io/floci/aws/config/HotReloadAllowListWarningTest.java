package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.TLS_CONFIG)
class HotReloadAllowListWarningTest {

    private static EmulatorConfig configWith(boolean enabled, List<String> allowedPaths) {
        EmulatorConfig.LambdaServiceConfig.HotReload hotReload =
                mock(EmulatorConfig.LambdaServiceConfig.HotReload.class);
        when(hotReload.enabled()).thenReturn(enabled);
        when(hotReload.allowedPaths()).thenReturn(Optional.ofNullable(allowedPaths));
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(lambda.hotReload()).thenReturn(hotReload);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(services.lambda()).thenReturn(lambda);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.services()).thenReturn(services);
        return config;
    }

    @Test
    void warnsWhenHotReloadIsEnabledWithNoAllowList() {
        assertTrue(HotReloadAllowListWarning.hotReloadRefusesEveryPath(configWith(true, null)));
    }

    @Test
    void warnsWhenTheAllowListIsEmpty() {
        assertTrue(HotReloadAllowListWarning.hotReloadRefusesEveryPath(configWith(true, List.of())));
    }

    @Test
    void staysQuietWhenAnAllowListIsSet() {
        assertFalse(HotReloadAllowListWarning.hotReloadRefusesEveryPath(configWith(true, List.of("/home/ci/code"))));
    }

    @Test
    void staysQuietWhenHotReloadIsDisabled() {
        assertFalse(HotReloadAllowListWarning.hotReloadRefusesEveryPath(configWith(false, null)));
    }
}
