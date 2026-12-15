package io.floci.aws.core.common.docker;

import org.jboss.logging.Logger;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Which configured address containers Floci starts use to reach it.
 *
 * <p>{@code floci.docker.host-override} is the key. The former
 * {@code floci.services.lambda.docker-host-override} still works when that key is unset, and a
 * deprecation warning is logged the first time it is used. When both are set the new key wins.
 * The configuration reads both keys and asks this class which one applies, see
 * {@code EmulatorConfig.effectiveDockerHostOverride()}.
 */
public final class DockerHostOverride {

    private static final Logger LOG = Logger.getLogger(DockerHostOverride.class);

    static final String KEY = "floci.docker.host-override";
    static final String LEGACY_KEY = "floci.services.lambda.docker-host-override";

    private static final AtomicBoolean LEGACY_KEY_WARNED = new AtomicBoolean();

    private DockerHostOverride() {
    }

    /**
     * The override that applies, given the value of each key (null when unset). A blank value is
     * returned as it was configured; callers treat it as unset.
     */
    public static Optional<String> resolve(String override, String legacyOverride) {
        return resolve(override, legacyOverride, LEGACY_KEY_WARNED);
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
