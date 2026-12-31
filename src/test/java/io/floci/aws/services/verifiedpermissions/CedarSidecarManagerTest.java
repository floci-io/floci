package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What Verified Permissions gives the shared manager; the manager itself is FlociSidecarManagerTest's. */
class CedarSidecarManagerTest {

    @Test
    void theCedarImageAndUrlComeFromVerifiedPermissionsSettings() {
        EmulatorConfig.VerifiedPermissionsServiceConfig verifiedPermissions =
                mock(EmulatorConfig.VerifiedPermissionsServiceConfig.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.verifiedpermissions()).thenReturn(verifiedPermissions);
        when(verifiedPermissions.cedarImage()).thenReturn("floci/floci-sidecar-cedar:1.1.0");
        when(verifiedPermissions.cedarUrl()).thenReturn(Optional.of("http://cedar.internal:8180"));

        CedarSidecarManager manager = new CedarSidecarManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), config, JacksonConfig.jsonMapper());

        assertEquals("floci/floci-sidecar-cedar:1.1.0", manager.image());
        assertEquals(Optional.of("http://cedar.internal:8180"), manager.configuredUrl());
        assertEquals(new FlociSidecarManager.Sidecar("cedar", "Cedar", 8180,
                "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_IMAGE", "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_URL"),
                CedarSidecarManager.SIDECAR);
    }
}
