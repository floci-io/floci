package io.floci.aws.config;

import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.services.bedrockruntime.backend.CliCommands;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

@ApplicationScoped
public class BedrockRuntimeStartupValidator {

    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;

    @Inject
    public BedrockRuntimeStartupValidator(EmulatorConfig config, ContainerDetector containerDetector) {
        this.config = config;
        this.containerDetector = containerDetector;
    }

    void onStart(@Observes StartupEvent ignored) {
        validateErrorBodyTimeoutMillis(config.services().bedrockRuntime().proxy().errorBodyTimeoutMillis());
        EmulatorConfig.BedrockRuntimeServiceConfig runtime = config.services().bedrockRuntime();
        if (runtime.enabled() && "cli".equalsIgnoreCase(runtime.backend())) {
            validateCliBackend(runtime.cli(), containerDetector.isRunningInContainer(), System.getenv("PATH"));
        }
    }

    public static void validateErrorBodyTimeoutMillis(int value) {
        if (value <= 0) {
            throw new IllegalArgumentException(
                    "floci.services.bedrock-runtime.proxy.error-body-timeout-millis must be positive");
        }
    }

    /**
     * The cli backend runs a command on the machine Floci runs on, so the command must resolve to an
     * executable file there. Inside a container that machine is the container: the detection only adds
     * a hint to the error, it never blocks a container that has the command installed.
     */
    static void validateCliBackend(EmulatorConfig.BedrockCliConfig cli, boolean runningInContainer, String path) {
        String command = cli.command().filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalStateException(
                        "floci.services.bedrock-runtime.cli.command is required when backend=cli"));
        if (CliCommands.resolve(command, path).isEmpty()) {
            String message = "floci.services.bedrock-runtime.cli.command \"" + command
                    + "\" is not an executable file or a command on Floci's PATH";
            if (runningInContainer) {
                message += ". Floci is running inside a container, so the command must be installed in that "
                        + "container";
            }
            throw new IllegalStateException(message);
        }
        if (cli.requestTimeoutSeconds() <= 0) {
            throw new IllegalStateException(
                    "floci.services.bedrock-runtime.cli.request-timeout-seconds must be positive");
        }
        if (cli.maxConcurrency() <= 0) {
            throw new IllegalStateException(
                    "floci.services.bedrock-runtime.cli.max-concurrency must be positive");
        }
    }
}
