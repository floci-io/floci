package io.floci.aws.config;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.config.CoreDockerConfig;
import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(ParallelLocks.TLS_CONFIG)
class ApplicationDefaultsTest {

    private static JsonNode productionConfig() throws IOException {
        return JacksonConfig.yamlMapper().readTree(Path.of("src/main/resources/application.yml").toFile());
    }

    @Test
    void productionConfigEnablesCloudTrailByDefault() throws IOException {
        try (InputStream configStream = getClass().getClassLoader().getResourceAsStream("application.yml")) {
            assertNotNull(configStream, "application.yml should be available on the test classpath");
            JsonNode config = JacksonConfig.yamlMapper().readTree(configStream);

            assertTrue(config.path("floci")
                            .path("services")
                            .path("cloudtrail")
                            .path("enabled")
                            .asBoolean(false),
                    "application.yml should enable CloudTrail by default");
        }
    }

    @Test
    void productionConfigUsesExpectedRequestSizeLimit() throws IOException {
        JsonNode config = productionConfig();

        assertEquals(2048,
                config.path("floci").path("protocols").path("max-request-size").asInt(),
                "production application.yml should allow 2048 MB request bodies by default");
    }

    @Test
    void productionConfigUsesTheAwsSqsMaximumMessageSize() throws IOException, NoSuchMethodException {
        JsonNode config = productionConfig();

        assertEquals(1048576,
                config.path("floci").path("services").path("sqs").path("max-message-size").asInt(),
                "production application.yml should use the AWS SQS maximum of 1048576 bytes");

        WithDefault fallback = EmulatorConfig.SqsServiceConfig.class
                .getMethod("maxMessageSize")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "maxMessageSize should declare a fallback default");
        assertEquals("1048576", fallback.value(),
                "the EmulatorConfig fallback should match the AWS SQS maximum too");
    }

    @Test
    void productionConfigStoresInMemoryByDefault() throws IOException, NoSuchMethodException {
        JsonNode config = productionConfig();

        assertEquals("memory", config.path("floci").path("storage").path("mode").asString(),
                "production application.yml should store in memory by default");

        WithDefault fallback = EmulatorConfig.StorageConfig.class
                .getMethod("mode")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "storage mode should declare a fallback default");
        assertEquals("memory", fallback.value(),
                "the EmulatorConfig fallback should match the shipped storage mode");
    }

    @Test
    void productionConfigListensOnLoopbackWithoutNetworkExposureConsent() throws IOException, NoSuchMethodException {
        JsonNode config = productionConfig();

        assertEquals("127.0.0.1", config.path("quarkus").path("http").path("host").asString(),
                "production application.yml should listen on loopback by default");
        assertFalse(config.path("floci").path("security").path("allow-unsafe-network-exposure").asBoolean(true),
                "production application.yml should not allow a non-loopback listener by default");

        WithDefault fallback = EmulatorConfig.SecurityConfig.class
                .getMethod("allowUnsafeNetworkExposure")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "allowUnsafeNetworkExposure should declare a fallback default");
        assertEquals("false", fallback.value(), "the EmulatorConfig fallback should refuse exposure too");
    }

    @Test
    void productionConfigDoesNotSeedIamDeployerPrincipalByDefault() throws IOException {
        JsonNode config = productionConfig();

        assertFalse(config.path("floci")
                        .path("services")
                        .path("iam")
                        .path("seed-deployer-principal")
                        .asBoolean(true),
                "production application.yml should not create default admin credentials unless enabled");
    }

    @Test
    void productionConfigRejectsPrivateJwtTargetsByDefault() throws Exception {
        JsonNode config = productionConfig();

        assertFalse(config.path("floci")
                        .path("security")
                        .path("allow-private-jwt-targets")
                        .asBoolean(true),
                "production application.yml should reject private JWT issuer and JWKS targets");

        WithDefault fallback = EmulatorConfig.SecurityConfig.class
                .getMethod("allowPrivateJwtTargets")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "allowPrivateJwtTargets should declare a fallback default");
        assertEquals("false", fallback.value());
    }

    @Test
    void productionConfigBindsRdsIamTokensToTheEndpointByDefault() throws NoSuchMethodException {
        WithDefault fallback = EmulatorConfig.RdsServiceConfig.class
                .getMethod("iamTokenEndpointBinding")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "iamTokenEndpointBinding should declare a fallback default");
        assertEquals("true", fallback.value(),
                "a stock Floci should refuse a PostgreSQL IAM token generated for another endpoint, as RDS does");
    }

    // Catches: a max-connections in application.yml that silently disagrees with the @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheDockerPoolAtItsDefault() throws IOException, NoSuchMethodException {
        int maxConnections = productionConfig()
                .path("floci").path("docker").path("max-connections").asInt();

        WithDefault fallback = EmulatorConfig.DockerConfig.class
                .getMethod("maxConnections")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "maxConnections should declare a fallback default");
        assertEquals(String.valueOf(maxConnections), fallback.value(),
                "the @WithDefault must match application.yml, which wins over it");
    }

    // Catches: a streaming pool too small for the Lambda containers the runtime API port range allows,
    // so log streams, exit watchers and extensions fail to get a connection well before that limit.
    @Test
    void productionConfigSizesTheStreamingDockerPoolForTheLambdaRuntimeApiPortRange() throws IOException {
        JsonNode floci = productionConfig()
                .path("floci");
        int streamingMaxConnections = floci.path("docker").path("streaming-max-connections").asInt();
        JsonNode lambda = floci.path("services").path("lambda");
        int runtimeApiPorts = lambda.path("runtime-api-max-port").asInt()
                - lambda.path("runtime-api-base-port").asInt() + 1;

        assertTrue(streamingMaxConnections >= 4 * runtimeApiPorts,
                "each live Lambda container holds a streaming connection for its log follow, its exit watcher "
                        + "and each extension, so streaming-max-connections " + streamingMaxConnections
                        + " should cover the " + runtimeApiPorts
                        + " containers the runtime API port range allows with two extensions each");
    }

    // Catches: streaming-max-connections declared and documented but absent from the shipped
    // application.yml, or a yml value that silently disagrees with the @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheStreamingDockerPoolAtItsDefault() throws IOException, NoSuchMethodException {
        JsonNode streamingMaxConnections = productionConfig()
                .path("floci").path("docker").path("streaming-max-connections");

        assertFalse(streamingMaxConnections.isMissingNode(),
                "streaming-max-connections should be declared in application.yml");
        assertEquals(3072, streamingMaxConnections.asInt());

        WithDefault fallback = EmulatorConfig.DockerConfig.class
                .getMethod("streamingMaxConnections")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "streamingMaxConnections should declare a fallback default");
        assertEquals("3072", fallback.value(),
                "the @WithDefault must match application.yml, which wins over it");
    }

    // Catches: connection-request-timeout-seconds missing from the shipped application.yml, or a yml
    // value that silently disagrees with the @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheDockerLeaseTimeoutAtItsDefault() throws IOException, NoSuchMethodException {
        JsonNode leaseTimeout = productionConfig()
                .path("floci").path("docker").path("connection-request-timeout-seconds");

        assertFalse(leaseTimeout.isMissingNode(),
                "connection-request-timeout-seconds should be declared in application.yml");
        assertEquals(30, leaseTimeout.asInt());

        WithDefault fallback = EmulatorConfig.DockerConfig.class
                .getMethod("connectionRequestTimeoutSeconds")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "connectionRequestTimeoutSeconds should declare a fallback default");
        assertEquals("30", fallback.value(),
                "the @WithDefault must match application.yml, which wins over it");
    }

    // Catches: connect-timeout missing from the shipped application.yml, a value that is not a
    // duration Quarkus can read, or a default that differs from the 30 seconds the Docker transports
    // were built with when it was hard-coded.
    @Test
    void productionConfigDeclaresTheDockerConnectTimeoutAtItsDefault() throws IOException, NoSuchMethodException {
        JsonNode connectTimeout = productionConfig()
                .path("floci").path("docker").path("connect-timeout");

        assertFalse(connectTimeout.isMissingNode(), "connect-timeout should be declared in application.yml");
        assertEquals(Duration.ofSeconds(30), DurationConverter.parseDuration(connectTimeout.asString()));

        WithDefault fallback = EmulatorConfig.DockerConfig.class
                .getMethod("connectTimeout")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "connectTimeout should declare a fallback default");
        assertEquals(Duration.ofSeconds(30), DurationConverter.parseDuration(fallback.value()),
                "the @WithDefault must match application.yml, which wins over it");
    }

    // Catches: api-timeout missing from the shipped application.yml, or a yml value that silently
    // disagrees with floci-core's @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheDockerApiTimeoutAtItsDefault() throws IOException, NoSuchMethodException {
        JsonNode apiTimeout = productionConfig()
                .path("floci").path("docker").path("api-timeout");

        assertFalse(apiTimeout.isMissingNode(), "api-timeout should be declared in application.yml");
        assertEquals(Duration.ofSeconds(300), DurationConverter.parseDuration(apiTimeout.asString()));

        WithDefault fallback = CoreDockerConfig.class
                .getMethod("apiTimeout")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "apiTimeout should declare a fallback default");
        assertEquals(Duration.ofSeconds(300), DurationConverter.parseDuration(fallback.value()),
                "the @WithDefault must match application.yml, which wins over it");
    }

    // Catches: pool-gauge-interval-seconds missing from the shipped application.yml, or a yml value
    // that silently disagrees with the @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheDockerPoolGaugeIntervalAtItsDefault() throws IOException, NoSuchMethodException {
        JsonNode interval = productionConfig()
                .path("floci").path("docker").path("pool-gauge-interval-seconds");

        assertFalse(interval.isMissingNode(), "pool-gauge-interval-seconds should be declared in application.yml");
        assertEquals(60, interval.asInt());

        WithDefault fallback = EmulatorConfig.DockerConfig.class
                .getMethod("poolGaugeIntervalSeconds")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "poolGaugeIntervalSeconds should declare a fallback default");
        assertEquals("60", fallback.value(),
                "the @WithDefault must match application.yml, which wins over it");
    }

    // Catches: the Docker circuit breaker keys missing from the shipped application.yml, or a yml value
    // that silently disagrees with its @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheDockerBreakerAtItsDefaults() throws IOException, NoSuchMethodException {
        JsonNode docker = productionConfig().path("floci").path("docker");

        assertEquals(3, docker.path("breaker-failure-threshold").asInt(-1));
        assertEquals(5, docker.path("breaker-probe-interval-seconds").asInt(-1));
        assertEquals("3", EmulatorConfig.DockerConfig.class.getMethod("breakerFailureThreshold")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
        assertEquals("5", EmulatorConfig.DockerConfig.class.getMethod("breakerProbeIntervalSeconds")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
    }

    // Catches: max-concurrent-launches missing from the shipped application.yml, or a yml value that
    // silently disagrees with its @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheContainerLaunchBoundAtItsDefault() throws IOException, NoSuchMethodException {
        JsonNode launches = productionConfig().path("floci").path("docker").path("max-concurrent-launches");

        assertFalse(launches.isMissingNode(), "max-concurrent-launches should be declared in application.yml");
        assertEquals(0, launches.asInt(-1));
        assertEquals("0", EmulatorConfig.DockerConfig.class.getMethod("maxConcurrentLaunches")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
    }

    // Catches: events-based exit detection switched on by default before it has proven itself, or the
    // yml and the @WithDefault disagreeing.
    @Test
    void productionConfigKeepsEventsBasedExitDetectionOff() throws IOException, NoSuchMethodException {
        JsonNode flag = productionConfig().path("floci").path("docker").path("events-exit-detection");

        assertFalse(flag.isMissingNode(), "events-exit-detection should be declared in application.yml");
        assertFalse(flag.asBoolean(true));
        assertEquals("false", EmulatorConfig.DockerConfig.class.getMethod("eventsExitDetection")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
    }

    // Catches: log-poll-interval-millis missing from the shipped application.yml, or a yml value that
    // silently disagrees with its @WithDefault fallback.
    @Test
    void productionConfigDeclaresTheContainerLogPollIntervalAtItsDefault() throws IOException, NoSuchMethodException {
        JsonNode interval = productionConfig().path("floci").path("docker").path("log-poll-interval-millis");

        assertFalse(interval.isMissingNode(), "log-poll-interval-millis should be declared in application.yml");
        assertEquals(1000, interval.asInt());
        assertEquals("1000", EmulatorConfig.DockerConfig.class.getMethod("logPollIntervalMillis")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
    }

    // Catches: warm-pool-max-total shipped unbounded again, so a stack of many functions keeps one
    // warm container per function touched, or a yml value that disagrees with the @WithDefault.
    @Test
    void productionConfigBoundsTheLambdaWarmPoolTotalByDefault() throws IOException, NoSuchMethodException {
        JsonNode maxTotal = productionConfig()
                .path("floci").path("services").path("lambda").path("warm-pool-max-total");

        assertFalse(maxTotal.isMissingNode(), "warm-pool-max-total should be declared in application.yml");
        assertEquals(128, maxTotal.asInt());

        WithDefault fallback = EmulatorConfig.LambdaServiceConfig.class
                .getMethod("warmPoolMaxTotal")
                .getAnnotation(WithDefault.class);
        assertNotNull(fallback, "warmPoolMaxTotal should declare a fallback default");
        assertEquals("128", fallback.value(),
                "the @WithDefault must match application.yml, which wins over it");
    }

    // Catches: the log-driver mode switched on by default, which breaks Docker-in-Docker and remote
    // daemons, or the yml and the @WithDefault disagreeing.
    @Test
    void productionConfigKeepsTheLogDriverModeOff() throws IOException, NoSuchMethodException {
        JsonNode mode = productionConfig().path("floci").path("docker").path("log-driver-mode");

        assertFalse(mode.isMissingNode(), "log-driver-mode should be declared in application.yml");
        assertFalse(mode.asBoolean(true));
        assertEquals("false", EmulatorConfig.DockerConfig.class.getMethod("logDriverMode")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
    }

    // Catches: the log listener's port made ephemeral again, so a container created in the log-driver
    // mode can no longer start after Floci restarts, or the yml and the @WithDefault disagreeing.
    @Test
    void productionConfigFixesTheLogDriverPort() throws IOException, NoSuchMethodException {
        JsonNode port = productionConfig().path("floci").path("docker").path("log-driver-port");

        assertFalse(port.isMissingNode(), "log-driver-port should be declared in application.yml");
        assertEquals(12201, port.asInt());
        assertEquals("12201", EmulatorConfig.DockerConfig.class.getMethod("logDriverPort")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
    }

    // Catches: allow-ssh-host switched on by default so Floci spawns ssh processes without opt-in,
    // or the yml and the @WithDefault disagreeing.
    @Test
    void productionConfigKeepsAllowSshHostOff() throws IOException, NoSuchMethodException {
        JsonNode flag = productionConfig().path("floci").path("docker").path("allow-ssh-host");

        assertFalse(flag.isMissingNode(), "allow-ssh-host should be declared in application.yml");
        assertFalse(flag.asBoolean(true));
        assertEquals("false", EmulatorConfig.DockerConfig.class.getMethod("allowSshHost")
                .getAnnotation(WithDefault.class).value(), "the @WithDefault must match application.yml");
    }
}
