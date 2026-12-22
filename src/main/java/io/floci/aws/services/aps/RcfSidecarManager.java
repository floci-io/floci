package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

/**
 * The Random Cut Forest sidecar that scores AMP's anomaly detectors: the {@code floci/floci-sidecar-rcf} image, which
 * runs AWS's random-cut-forest-by-aws library, the algorithm the AMP user guide names.
 */
@ApplicationScoped
public class RcfSidecarManager extends FlociSidecarManager {
    static final String IMAGE_ENV = "FLOCI_SERVICES_APS_RCF_IMAGE";
    static final String URL_ENV = "FLOCI_SERVICES_APS_RCF_URL";
    static final Sidecar SIDECAR = new Sidecar("rcf", "Random Cut Forest", 8182, IMAGE_ENV, URL_ENV);

    private final EmulatorConfig config;

    @Inject
    public RcfSidecarManager(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             EmulatorConfig config,
                             ObjectMapper objectMapper) {
        super(SIDECAR, containerBuilder, lifecycleManager, config, objectMapper);
        this.config = config;
    }

    @Override
    protected String image() {
        return config.services().aps().rcfImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().aps().rcfUrl();
    }
}
