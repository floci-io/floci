package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.source.yaml.YamlConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class BedrockRuntimeBackendRoutesConfigTest {

    @Test
    void applicationYamlDefaultsToStubWithNoBackendRoutes() throws IOException {
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withSources(new YamlConfigSource(Path.of("src/main/resources/application.yml").toUri().toURL()))
                .build();

        EmulatorConfig.BedrockRuntimeServiceConfig runtime = config.getConfigMapping(EmulatorConfig.class)
                .services().bedrockRuntime();
        assertEquals("stub", runtime.backend());
        assertTrue(runtime.backendRoutes().isEmpty());
    }

    @Test
    void yamlRoutesPreserveOrderAndFields() {
        String yaml = """
                floci:
                  services:
                    bedrock-runtime:
                      backend: stub
                      backend-routes:
                        - model-prefix: anthropic.claude-
                          backend: cli
                        - model-prefix: meta.llama
                          backend: proxy
                        - model-prefix: openai.gpt-oss
                          backend: proxy
                """;
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withSources(new YamlConfigSource("test-yaml", yaml))
                .build();

        List<EmulatorConfig.BedrockBackendRouteConfig> routes = config.getConfigMapping(EmulatorConfig.class)
                .services().bedrockRuntime().backendRoutes();
        assertEquals(3, routes.size());
        assertEquals(Optional.of("anthropic.claude-"), routes.get(0).modelPrefix());
        assertEquals(Optional.of("cli"), routes.get(0).backend());
        assertEquals(Optional.of("meta.llama"), routes.get(1).modelPrefix());
        assertEquals(Optional.of("proxy"), routes.get(1).backend());
        assertEquals(Optional.of("openai.gpt-oss"), routes.get(2).modelPrefix());
        assertEquals(Optional.of("proxy"), routes.get(2).backend());
    }

    @Test
    void emptyYamlRoutesBindToEmptyList() {
        String yaml = """
                floci:
                  services:
                    bedrock-runtime:
                      backend: stub
                      backend-routes: []
                """;
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withSources(new YamlConfigSource("test-yaml-empty", yaml))
                .build();

        assertTrue(config.getConfigMapping(EmulatorConfig.class)
                .services().bedrockRuntime().backendRoutes().isEmpty());
    }

    @Test
    void propertiesAndEnvironmentVariablesBindOrderedRoutes() {
        SmallRyeConfig propertiesConfig = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withSources(new PropertiesConfigSource(Map.of(
                        "floci.services.bedrock-runtime.backend", "cli",
                        "floci.services.bedrock-runtime.backend-routes[0].model-prefix", "meta.llama",
                        "floci.services.bedrock-runtime.backend-routes[0].backend", "proxy",
                        "floci.services.bedrock-runtime.backend-routes[1].model-prefix", "amazon.nova",
                        "floci.services.bedrock-runtime.backend-routes[1].backend", "stub"),
                        "test-props", 400))
                .build();

        List<EmulatorConfig.BedrockBackendRouteConfig> propRoutes = propertiesConfig
                .getConfigMapping(EmulatorConfig.class).services().bedrockRuntime().backendRoutes();
        assertEquals(2, propRoutes.size());
        assertEquals(Optional.of("meta.llama"), propRoutes.get(0).modelPrefix());
        assertEquals(Optional.of("proxy"), propRoutes.get(0).backend());
        assertEquals(Optional.of("amazon.nova"), propRoutes.get(1).modelPrefix());
        assertEquals(Optional.of("stub"), propRoutes.get(1).backend());

        SmallRyeConfig envConfig = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withSources(new EnvConfigSource(Map.of(
                        "FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND", "stub",
                        "FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_0__MODEL_PREFIX", "anthropic.claude-",
                        "FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_0__BACKEND", "cli",
                        "FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_1__MODEL_PREFIX", "meta.llama",
                        "FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND_ROUTES_1__BACKEND", "proxy"), 300))
                .build();

        List<EmulatorConfig.BedrockBackendRouteConfig> envRoutes = envConfig
                .getConfigMapping(EmulatorConfig.class).services().bedrockRuntime().backendRoutes();
        assertEquals(2, envRoutes.size());
        assertEquals(Optional.of("anthropic.claude-"), envRoutes.get(0).modelPrefix());
        assertEquals(Optional.of("cli"), envRoutes.get(0).backend());
        assertEquals(Optional.of("meta.llama"), envRoutes.get(1).modelPrefix());
        assertEquals(Optional.of("proxy"), envRoutes.get(1).backend());
    }
}
