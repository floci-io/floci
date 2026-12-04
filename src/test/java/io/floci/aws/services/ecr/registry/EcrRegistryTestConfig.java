package io.floci.aws.services.ecr.registry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.TestImages;
import org.mockito.Mockito;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.when;

/** Config for a real backing registry started by a Docker test, in its own resource namespace. */
final class EcrRegistryTestConfig {

    private EcrRegistryTestConfig() {
    }

    static EmulatorConfig memoryRegistry(String namespacePrefix, int basePort, int maxPort) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace())
                .thenReturn(Optional.of(namespacePrefix + UUID.randomUUID().toString().substring(0, 8)));
        // Empty host-persistent-path selects a named volume, which memory mode removes on shutdown.
        when(config.storage().hostPersistentPath()).thenReturn("");
        when(config.storage().mode()).thenReturn("memory");
        when(config.services().ecr().enabled()).thenReturn(true);
        when(config.services().ecr().registryContainerName()).thenReturn("ecr-registry");
        when(config.services().ecr().registryImage()).thenReturn(TestImages.REGISTRY);
        when(config.services().ecr().registryBasePort()).thenReturn(basePort);
        when(config.services().ecr().registryMaxPort()).thenReturn(maxPort);
        when(config.services().ecr().dockerNetwork()).thenReturn(Optional.empty());
        return config;
    }
}
