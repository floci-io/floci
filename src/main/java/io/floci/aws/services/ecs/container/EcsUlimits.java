package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.Set;

/**
 * A container definition's {@code ulimits}, applied to the container it launches as ECS documents
 * them: each entry is a {@code --ulimit name=soft:hard}, which overrides the daemon's default for
 * that resource, {@code -1} meaning unlimited. Limits the definition does not name keep the
 * daemon's defaults.
 *
 * <p>RegisterTaskDefinition keeps {@code ulimits} among the definition's unparsed members, which
 * is where they are read from. An entry Docker would refuse, with a name the Ulimit reference does
 * not list or without both integer limits, is skipped so the task still starts.
 */
final class EcsUlimits {

    private static final Logger LOG = Logger.getLogger(EcsUlimits.class);

    /** The names the Ulimit reference lists, which are also the ones Docker takes. */
    private static final Set<String> NAMES = Set.of(
            "core", "cpu", "data", "fsize", "locks", "memlock", "msgqueue", "nice", "nofile", "nproc",
            "rss", "rtprio", "rttime", "sigpending", "stack");

    private EcsUlimits() {
    }

    static void apply(ContainerBuilder.Builder spec, ContainerDefinition def) {
        Object ulimits = def.getUnparsed() == null ? null : def.getUnparsed().get("ulimits");
        for (Map<?, ?> ulimit : EcsLinuxParameters.entries(ulimits)) {
            Integer soft = EcsLinuxParameters.integer(ulimit.get("softLimit"));
            Integer hard = EcsLinuxParameters.integer(ulimit.get("hardLimit"));
            if (ulimit.get("name") instanceof String name && NAMES.contains(name) && soft != null && hard != null) {
                spec.withUlimit(name, soft, hard);
            } else {
                LOG.warnv("Skipping ulimit {0} of container {1}: it needs a listed name and integer"
                        + " softLimit and hardLimit", ulimit, def.getName());
            }
        }
    }
}
