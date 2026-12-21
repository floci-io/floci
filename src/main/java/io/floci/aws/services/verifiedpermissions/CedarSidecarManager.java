package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

/** The Cedar 4 sidecar used by Amazon Verified Permissions: the {@code floci/floci-sidecar-cedar} image. */
@ApplicationScoped
public class CedarSidecarManager extends FlociSidecarManager {
    static final String IMAGE_ENV = "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_IMAGE";
    static final String URL_ENV = "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_URL";
    static final Sidecar SIDECAR = new Sidecar("cedar", "Cedar", 8180, IMAGE_ENV, URL_ENV);

    private final EmulatorConfig config;

    @Inject
    public CedarSidecarManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               EmulatorConfig config,
                               ObjectMapper objectMapper) {
        super(SIDECAR, containerBuilder, lifecycleManager, config, objectMapper);
        this.config = config;
    }

    @Override
    protected String image() {
        return config.services().verifiedpermissions().cedarImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().verifiedpermissions().cedarUrl();
    }
}
