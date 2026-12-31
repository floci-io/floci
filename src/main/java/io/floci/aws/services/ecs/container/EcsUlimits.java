package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.LaunchType;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A container definition's {@code ulimits}, applied to the container it launches as ECS documents
 * them: each entry is a {@code --ulimit name=soft:hard}, which overrides the daemon's default for
 * that resource, {@code -1} meaning unlimited. Limits the definition does not name keep the
 * daemon's defaults, except that Fargate defaults both {@code nofile} limits to 65535.
 *
 * <p>RegisterTaskDefinition keeps {@code ulimits} among the definition's unparsed members, which
 * is where they are read from. An entry Docker would refuse, with a name the Ulimit reference does
 * not list, without both limits as whole numbers of -1 or more, or with a soft limit above its hard
 * limit, is skipped so the task still starts.
 */
final class EcsUlimits {

    private static final Logger LOG = Logger.getLogger(EcsUlimits.class);

    /** The names the Ulimit reference lists, which are also the ones Docker takes. */
    private static final Set<String> NAMES = Set.of(
            "core", "cpu", "data", "fsize", "locks", "memlock", "msgqueue", "nice", "nofile", "nproc",
            "rss", "rtprio", "rttime", "sigpending", "stack");

    private static final long FARGATE_NOFILE = 65_535L;
    private static final long UNLIMITED = -1L;

    private EcsUlimits() {
    }

    static void apply(ContainerBuilder.Builder spec, ContainerDefinition def, LaunchType launchType) {
        Object ulimits = def.getUnparsed() == null ? null : def.getUnparsed().get("ulimits");
        List<Map<?, ?>> entries = EcsLinuxParameters.entries(ulimits);
        boolean hasNofile = false;
        for (int i = 0; i < entries.size(); i++) {
            Map<?, ?> ulimit = entries.get(i);
            Long soft = limit(ulimit.get("softLimit"));
            Long hard = limit(ulimit.get("hardLimit"));
            if (!(ulimit.get("name") instanceof String name) || !NAMES.contains(name)) {
                LOG.warnv("Skipping ulimit {0} of container {1}: its name is not one the Ulimit reference lists",
                        i, def.getName());
            } else if (soft == null || hard == null) {
                LOG.warnv("Skipping ulimit {0} ({1}) of container {2}: softLimit and hardLimit must both be"
                        + " integers of -1 or more", i, name, def.getName());
            } else if (hard != UNLIMITED && (soft == UNLIMITED || soft > hard)) {
                LOG.warnv("Skipping ulimit {0} ({1}) of container {2}: its softLimit is above its hardLimit",
                        i, name, def.getName());
            } else {
                spec.withUlimit(name, soft, hard);
                hasNofile |= "nofile".equals(name);
            }
        }
        if (launchType == LaunchType.FARGATE && !hasNofile) {
            spec.withUlimit("nofile", FARGATE_NOFILE, FARGATE_NOFILE);
        }
    }

    /** A whole 32-bit number of -1 or more, as the Ulimit reference types it; null otherwise. */
    private static Long limit(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        try {
            int exact = new BigDecimal(number.toString()).intValueExact();
            return exact >= UNLIMITED ? (long) exact : null;
        } catch (ArithmeticException | NumberFormatException expected) {
            // A fraction, a value outside the 32-bit range, or NaN: Docker would get a limit the
            // definition does not name, so the entry is skipped by the caller.
            return null;
        }
    }
}
