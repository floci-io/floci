package io.floci.aws.config;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.bedrockruntime.backend.CliCommands;
import io.floci.core.docker.ContainerDetector;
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
        if (!runtime.enabled()) {
            return;
        }
        boolean semanticChecks = validateSemanticChecks(runtime.guardrails());
        boolean cliRoute = BedrockBackendRoutes.validate(runtime.backendRoutes()).stream()
                .anyMatch(route -> route.backend() == BedrockBackendRoutes.Backend.CLI);
        if (semanticChecks || "cli".equalsIgnoreCase(runtime.backend()) || cliRoute) {
            validateCliBackend(runtime.cli(), containerDetector.isRunningInContainer(), System.getenv("PATH"));
        }
    }

    /** Whether the semantic checks are on; when they are, their model id must be set and must name a model. */
    static boolean validateSemanticChecks(EmulatorConfig.BedrockGuardrailsConfig guardrails) {
        String mode = guardrails.semanticChecks();
        if ("none".equals(mode)) {
            return false;
        }
        if (!"cli".equals(mode)) {
            throw new IllegalStateException("floci.services.bedrock-runtime.guardrails.semantic-checks must be none "
                    + "or cli, not \"" + mode + "\"");
        }
        String modelId = guardrails.semanticChecksModelId().filter(value -> !value.isBlank()).orElseThrow(
                () -> new IllegalStateException("floci.services.bedrock-runtime.guardrails.semantic-checks-model-id "
                        + "is required when semantic-checks=cli"));
        if (AwsArnUtils.looksLikeArn(modelId)) {
            throw new IllegalStateException("floci.services.bedrock-runtime.guardrails.semantic-checks-model-id "
                    + "must be a model id, not an ARN");
        }
        return true;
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
                        "floci.services.bedrock-runtime.cli.command is required when backend=cli, "
                                + "a backend-routes entry uses cli, or guardrails.semantic-checks=cli"));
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
