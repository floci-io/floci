package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * The sidecar that runs the sign-in of all backends: a Node.js image with the script {@code auth-server.mjs}, which
 * installs Better Auth, the library Amplify's own runs on (Amplify User Guide, "Auth"), from the npm registry.
 */
@ApplicationScoped
public class Gen3AuthSidecar extends FlociSidecarManager {

    private static final String SCRIPT = "amplifygen3/auth-server.mjs";
    private static final Sidecar SIDECAR = new Sidecar("better-auth", "Better Auth", 3000,
            "FLOCI_SERVICES_AMPLIFYGEN3_AUTH_IMAGE", "FLOCI_SERVICES_AMPLIFYGEN3_AUTH_URL");

    private final EmulatorConfig config;

    @Inject
    public Gen3AuthSidecar(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                           EmulatorConfig config, ObjectMapper objectMapper) {
        super(SIDECAR, containerBuilder, lifecycleManager, config, objectMapper);
        this.config = config;
    }

    @Override
    protected String image() {
        return config.services().amplifygen3().authImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().amplifygen3().authUrl();
    }

    /** On the network of the databases, which it connects to, as it does to Floci's user pools. */
    @Override
    protected ContainerBuilder.Builder customize(ContainerBuilder.Builder container) {
        return container.withDockerNetwork(config.services().amplify().dockerNetwork())
                .withHostDockerInternalOnLinux()
                .withWorkingDir("/auth")
                .withEntrypoint(List.of("node"))
                .withCmd(List.of("--input-type=module", "-e", script()))
                .withInit();
    }

    private static String script() {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(SCRIPT)) {
            if (in == null) {
                throw new IllegalStateException(SCRIPT + " is missing from the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
