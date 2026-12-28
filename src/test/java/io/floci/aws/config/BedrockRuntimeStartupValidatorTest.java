package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.TLS_CONFIG)
class BedrockRuntimeStartupValidatorTest {

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    void nonPositiveErrorBodyTimeoutIsRejectedByStartupObserver(int value) {
        BedrockRuntimeStartupValidator validator = validator(value);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> validator.onStart(new StartupEvent()));
        assertEquals("floci.services.bedrock-runtime.proxy.error-body-timeout-millis must be positive",
                error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10, 1000, Integer.MAX_VALUE})
    void positiveErrorBodyTimeoutIsAcceptedByStartupObserver(int value) {
        BedrockRuntimeStartupValidator validator = validator(value);
        assertDoesNotThrow(() -> validator.onStart(new StartupEvent()));
    }

    private static BedrockRuntimeStartupValidator validator(int value) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().bedrockRuntime().proxy().errorBodyTimeoutMillis()).thenReturn(value);
        return new BedrockRuntimeStartupValidator(config, mock(ContainerDetector.class));
    }

    private static BedrockRuntimeStartupValidator semanticValidator(String mode, String modelId, String command) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        EmulatorConfig.BedrockRuntimeServiceConfig runtime = config.services().bedrockRuntime();
        when(runtime.enabled()).thenReturn(true);
        when(runtime.backend()).thenReturn("stub");
        when(runtime.proxy().errorBodyTimeoutMillis()).thenReturn(1000);
        when(runtime.guardrails().semanticChecks()).thenReturn(mode);
        when(runtime.guardrails().semanticChecksModelId()).thenReturn(Optional.ofNullable(modelId));
        when(runtime.cli().command()).thenReturn(Optional.ofNullable(command));
        when(runtime.cli().requestTimeoutSeconds()).thenReturn(30);
        when(runtime.cli().maxConcurrency()).thenReturn(1);
        return new BedrockRuntimeStartupValidator(config, mock(ContainerDetector.class));
    }

    private static String startupError(BedrockRuntimeStartupValidator validator) {
        return assertThrows(IllegalStateException.class, () -> validator.onStart(new StartupEvent())).getMessage();
    }

    @Test
    void semanticChecksNoneNeedsNothingElse() {
        assertDoesNotThrow(() -> semanticValidator("none", null, null).onStart(new StartupEvent()));
    }

    @Test
    void semanticChecksCliNeedsAModelId() {
        assertEquals("floci.services.bedrock-runtime.guardrails.semantic-checks-model-id is required when "
                + "semantic-checks=cli", startupError(semanticValidator("cli", null, "/bin/sh")));
        assertTrue(startupError(semanticValidator("cli", " ", "/bin/sh")).contains("is required"));
    }

    @Test
    void semanticChecksModelIdMustNotBeAnArn() {
        String error = startupError(semanticValidator("cli",
                "arn:aws:bedrock:us-east-1:000000000000:application-inference-profile/abc123", "/bin/sh"));

        assertEquals("floci.services.bedrock-runtime.guardrails.semantic-checks-model-id must be a model id, "
                + "not an ARN", error);
    }

    @Test
    void semanticChecksCliNeedsTheCommand() {
        String error = startupError(semanticValidator("cli", "judge", null));

        assertTrue(error.contains("cli.command is required"), error);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void semanticChecksCliWorksWithAnyBackend() {
        assertDoesNotThrow(() -> semanticValidator("cli", "judge", "/bin/sh").onStart(new StartupEvent()));
    }

    @Test
    void semanticChecksOtherThanNoneOrCliAreRefused() {
        assertEquals("floci.services.bedrock-runtime.guardrails.semantic-checks must be none or cli, not \"false\"",
                startupError(semanticValidator("false", null, null)));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void validBackendRoutesAreAccepted() {
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(
                route("anthropic.claude-", "cli"),
                route("meta.llama", "PROXY"),
                route("amazon.nova", "Stub"));

        assertDoesNotThrow(() -> routeValidator("stub", routes, "/bin/sh").onStart(new StartupEvent()));
    }

    @Test
    void emptyAndNullBackendRoutesAreAccepted() {
        assertDoesNotThrow(() -> routeValidator("stub", List.of(), null).onStart(new StartupEvent()));
        assertDoesNotThrow(() -> routeValidator("stub", null, null).onStart(new StartupEvent()));
    }

    @Test
    void nonCliRoutesDoNotRequireCliCommand() {
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(
                route("meta.llama", "proxy"),
                route("amazon.nova", "stub"));

        assertDoesNotThrow(() -> routeValidator("stub", routes, null).onStart(new StartupEvent()));
    }

    @Test
    void cliRouteRequiresCliCommandEvenWhenGlobalBackendIsStub() {
        List<EmulatorConfig.BedrockBackendRouteConfig> routes = List.of(route("anthropic.claude-", "CLI"));

        String error = startupError(routeValidator("stub", routes, null));

        assertTrue(error.contains("cli.command is required"), error);
    }

    @Test
    void blankOrMissingRouteModelPrefixIsRejected() {
        assertEquals("floci.services.bedrock-runtime.backend-routes[0].model-prefix is required and must not be blank",
                startupError(routeValidator("stub", List.of(route("   ", "proxy")), null)));
        assertEquals("floci.services.bedrock-runtime.backend-routes[0].model-prefix is required and must not be blank",
                startupError(routeValidator("stub", List.of(route("", "proxy")), null)));
        assertEquals("floci.services.bedrock-runtime.backend-routes[0].model-prefix is required and must not be blank",
                startupError(routeValidator("stub", List.of(route(null, "proxy")), null)));
    }

    @Test
    void missingOrUnsupportedRouteBackendIsRejected() {
        assertEquals("floci.services.bedrock-runtime.backend-routes[0].backend is required and must be stub, proxy, or cli",
                startupError(routeValidator("stub", List.of(route("meta.llama", null)), null)));
        assertEquals("floci.services.bedrock-runtime.backend-routes[0].backend is required and must be stub, proxy, or cli",
                startupError(routeValidator("stub", List.of(route("meta.llama", "  ")), null)));
        assertEquals("floci.services.bedrock-runtime.backend-routes[1].backend must be stub, proxy, or cli, not \"unknown\"",
                startupError(routeValidator("stub",
                        List.of(route("meta.llama", "proxy"), route("anthropic.claude-", "unknown")), null)));
    }

    private static BedrockRuntimeStartupValidator routeValidator(String globalBackend,
            List<EmulatorConfig.BedrockBackendRouteConfig> routes, String cliCommand) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        EmulatorConfig.BedrockRuntimeServiceConfig runtime = config.services().bedrockRuntime();
        when(runtime.enabled()).thenReturn(true);
        when(runtime.backend()).thenReturn(globalBackend);
        when(runtime.backendRoutes()).thenReturn(routes);
        when(runtime.proxy().errorBodyTimeoutMillis()).thenReturn(1000);
        when(runtime.guardrails().semanticChecks()).thenReturn("none");
        when(runtime.cli().command()).thenReturn(Optional.ofNullable(cliCommand));
        when(runtime.cli().requestTimeoutSeconds()).thenReturn(30);
        when(runtime.cli().maxConcurrency()).thenReturn(1);
        return new BedrockRuntimeStartupValidator(config, mock(ContainerDetector.class));
    }

    private static EmulatorConfig.BedrockBackendRouteConfig route(String prefix, String backend) {
        EmulatorConfig.BedrockBackendRouteConfig route = mock(EmulatorConfig.BedrockBackendRouteConfig.class);
        when(route.modelPrefix()).thenReturn(Optional.ofNullable(prefix));
        when(route.backend()).thenReturn(Optional.ofNullable(backend));
        return route;
    }
}
