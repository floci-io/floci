package io.floci.aws.services.aps;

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

/** What AMP gives the shared manager; the manager itself is FlociSidecarManagerTest's. */
class RcfSidecarManagerTest {

    @Test
    void theRcfImageAndUrlComeFromAmpsSettings() {
        EmulatorConfig.ApsServiceConfig aps = mock(EmulatorConfig.ApsServiceConfig.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.aps()).thenReturn(aps);
        when(aps.rcfImage()).thenReturn("floci/floci-sidecar-rcf:0.2.0");
        when(aps.rcfUrl()).thenReturn(Optional.of("http://rcf.internal:8182"));

        RcfSidecarManager manager = new RcfSidecarManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), config, JacksonConfig.jsonMapper());

        assertEquals("floci/floci-sidecar-rcf:0.2.0", manager.image());
        assertEquals(Optional.of("http://rcf.internal:8182"), manager.configuredUrl());
        assertEquals(new FlociSidecarManager.Sidecar("rcf", "Random Cut Forest", 8182,
                "FLOCI_SERVICES_APS_RCF_IMAGE", "FLOCI_SERVICES_APS_RCF_URL"), RcfSidecarManager.SIDECAR);
    }
}
