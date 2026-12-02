package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import org.jboss.logging.Logger;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The configured address containers Floci starts use to reach it, the one place that reads it.
 *
 * <p>{@code floci.docker.host-override} is the key. The former
 * {@code floci.services.lambda.docker-host-override} still works when that key is unset, and a
 * deprecation warning is logged the first time it is used. When both are set the new key wins.
 */
public final class DockerHostOverride {

    private static final Logger LOG = Logger.getLogger(DockerHostOverride.class);

    static final String KEY = "floci.docker.host-override";
    static final String LEGACY_KEY = "floci.services.lambda.docker-host-override";

    private static final AtomicBoolean LEGACY_KEY_WARNED = new AtomicBoolean();

    private DockerHostOverride() {
    }

    /**
     * The configured override, empty when neither key is set. A blank value is returned as it was
     * configured; callers treat it as unset.
     */
    public static Optional<String> of(EmulatorConfig config) {
        return resolve(config.docker().hostOverride().orElse(null),
                config.services().lambda().dockerHostOverride().orElse(null), LEGACY_KEY_WARNED);
    }

    static Optional<String> resolve(String override, String legacyOverride, AtomicBoolean legacyKeyWarned) {
        if (override != null && !override.isBlank()) {
            return Optional.of(override);
        }
        if (legacyOverride != null) {
            if (!legacyOverride.isBlank() && legacyKeyWarned.compareAndSet(false, true)) {
                LOG.warnv("{0} is deprecated and will be removed in a future release; set {1} "
                        + "(env FLOCI_DOCKER_HOST_OVERRIDE) instead", LEGACY_KEY, KEY);
            }
            return Optional.of(legacyOverride);
        }
        return Optional.ofNullable(override);
    }
}
