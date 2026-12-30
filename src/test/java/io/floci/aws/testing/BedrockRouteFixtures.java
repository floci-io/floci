package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;

import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public final class BedrockRouteFixtures {

    private BedrockRouteFixtures() {
    }

    public static EmulatorConfig.BedrockBackendRouteConfig route(String prefix, String backend) {
        EmulatorConfig.BedrockBackendRouteConfig route = mock(EmulatorConfig.BedrockBackendRouteConfig.class);
        when(route.modelPrefix()).thenReturn(Optional.ofNullable(prefix));
        when(route.backend()).thenReturn(Optional.ofNullable(backend));
        return route;
    }
}
