package io.floci.aws.config;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.bedrockruntime.backend.CliCommands;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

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
        boolean cliRoute = validateBackendRoutes(runtime.backendRoutes());
        if (semanticChecks || "cli".equalsIgnoreCase(runtime.backend()) || cliRoute) {
            validateCliBackend(runtime.cli(), containerDetector.isRunningInContainer(), System.getenv("PATH"));
        }
    }

    /** Validates configured model-prefix routes and returns whether any route targets the {@code cli} backend. */
    static boolean validateBackendRoutes(List<EmulatorConfig.BedrockBackendRouteConfig> routes) {
        if (routes == null || routes.isEmpty()) {
            return false;
        }
        boolean usesCli = false;
        for (int i = 0; i < routes.size(); i++) {
            EmulatorConfig.BedrockBackendRouteConfig route = routes.get(i);
            String prefixPath = "floci.services.bedrock-runtime.backend-routes[" + i + "]";
            if (route == null) {
                throw new IllegalStateException(prefixPath + " must not be null");
            }
            Optional<String> modelPrefix = route.modelPrefix();
            if (modelPrefix == null || modelPrefix.isEmpty() || modelPrefix.get().isBlank()) {
                throw new IllegalStateException(prefixPath + ".model-prefix is required and must not be blank");
            }
            Optional<String> backend = route.backend();
            if (backend == null || backend.isEmpty() || backend.get().isBlank()) {
                throw new IllegalStateException(
                        prefixPath + ".backend is required and must be stub, proxy, or cli");
            }
            String backendValue = backend.get();
            if ("cli".equalsIgnoreCase(backendValue)) {
                usesCli = true;
            } else if (!"stub".equalsIgnoreCase(backendValue) && !"proxy".equalsIgnoreCase(backendValue)) {
                throw new IllegalStateException(
                        prefixPath + ".backend must be stub, proxy, or cli, not \"" + backendValue + "\"");
            }
        }
        return usesCli;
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
