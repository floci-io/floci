package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.model.LambdaFunction;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

/**
 * The host directories a hot-reload function may mount: hot reload must be on, and the path must be
 * one of the directories {@code floci.services.lambda.hot-reload.allowed-paths} lists or inside one.
 * With no allow-list every path is refused. {@code CreateFunction} and {@code UpdateFunctionCode}
 * check the {@code S3Key} with {@link #dockerHostPath}, and every launcher checks the stored path
 * again with {@link #launchPath}, so a function stored under an earlier configuration mounts nothing
 * the current one refuses.
 */
public final class HotReloadPathPolicy {

    private static final String ALLOWED_PATHS_VARIABLE = "FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS";

    private HotReloadPathPolicy() {
    }

    /** The Docker host path a hot-reload {@code S3Key} mounts, once hot reload is on and the path may be mounted. */
    public static String dockerHostPath(EmulatorConfig config, String hostPath) {
        if (config == null || !config.services().lambda().hotReload().enabled()) {
            throw new AwsException("InvalidParameterValueException",
                    "Hot-reload is disabled. Set FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ENABLED=true to enable it.", 400);
        }
        if (hostPath == null || !hostPath.startsWith("/")) {
            throw new AwsException("InvalidParameterValueException",
                    "Hot-reload S3Key must be an absolute path on the Docker host, got: " + hostPath, 400);
        }
        if (hostPath.contains(":")) {
            throw new AwsException("InvalidParameterValueException",
                    "Hot-reload S3Key must not contain ':', got: " + hostPath, 400);
        }
        Path normalized;
        try {
            normalized = Path.of(hostPath).normalize();
        } catch (InvalidPathException e) {
            throw new AwsException("InvalidParameterValueException",
                    "Hot-reload S3Key is not a valid path: " + hostPath, 400);
        }
        List<String> allowed = config.services().lambda().hotReload().allowedPaths().orElse(List.of());
        if (allowed.isEmpty()) {
            throw new AwsException("InvalidParameterValueException",
                    "Hot-reload needs an allow-list: set " + ALLOWED_PATHS_VARIABLE
                            + " to the directories functions may mount.", 400);
        }
        if (reachesDockerSocketDirectory(normalized)) {
            throw new AwsException("InvalidParameterValueException",
                    "Path '" + hostPath + "' can expose the Docker socket, so hot-reload never mounts it.", 400);
        }
        if (allowed.stream().noneMatch(prefix -> isUnderPrefix(normalized, prefix))) {
            throw new AwsException("InvalidParameterValueException",
                    "Path '" + hostPath + "' is not under an allowed hot-reload mount prefix ("
                            + ALLOWED_PATHS_VARIABLE + ").", 400);
        }
        return toDockerHostPath(normalized);
    }

    /**
     * The path a hot-reload function mounts when it starts, checked against the configuration in force
     * now rather than the one it was created under. A refusal fails the launch and names the function.
     */
    public static String launchPath(EmulatorConfig config, LambdaFunction fn) {
        try {
            return dockerHostPath(config, fn.getHotReloadHostPath());
        } catch (AwsException e) {
            throw new IllegalStateException("Function '" + fn.getFunctionName()
                    + "' cannot mount its hot-reload directory: " + e.getMessage(), e);
        }
    }

    /**
     * Docker on the host expects a POSIX path, whatever separator the JVM running Floci uses.
     * Public because the CloudFormation provisioner keys its hot-reload identity on the same form,
     * so change detection agrees with what Lambda stored.
     */
    public static String toDockerHostPath(Path normalized) {
        StringBuilder path = new StringBuilder();
        for (Path name : normalized) {
            path.append('/').append(name);
        }
        return path.length() == 0 ? "/" : path.toString();
    }

    /**
     * True for the host root, {@code /var}, and anything in {@code /run} or {@code /var/run}, where the
     * Docker socket lives. {@code /proc} counts too: {@code /proc/1/root/var/run} is a different string
     * for the same directory, and no code directory lives there either. Refused whatever the allow-list
     * says, so an allow-list of {@code /} still refuses these names. Only the names: Docker follows a
     * symbolic link on its host when it mounts, which Floci cannot see, so the allow-list is the boundary.
     */
    static boolean reachesDockerSocketDirectory(Path normalized) {
        return normalized.getNameCount() == 0
                || normalized.equals(Path.of("/var"))
                || normalized.startsWith(Path.of("/run"))
                || normalized.startsWith(Path.of("/var/run"))
                || normalized.startsWith(Path.of("/proc"));
    }

    private static boolean isUnderPrefix(Path normalizedPath, String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return false;
        }
        try {
            return normalizedPath.startsWith(Path.of(prefix).normalize());
        } catch (InvalidPathException ignored) {
            // A malformed prefix can never contain a path, so it does not allow anything.
            return false;
        }
    }
}
