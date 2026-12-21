package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.floci.core.config.LegacyKeysInterceptor;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static java.util.stream.StreamSupport.stream;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(ParallelLocks.TLS_CONFIG)
/** floci-aws's legacy keys ({@link AwsIdentity#legacyKeys()}) through floci-core's interceptor. */
class AwsLegacyKeysTest {

    private static SmallRyeConfig config(Map<String, String> properties) {
        return new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withInterceptors(new LegacyKeysInterceptor())
                .withSources(new PropertiesConfigSource(properties, "test", 250))
                .withDefaultValue("floci.protocols.max-request-size", "2048")
                .withDefaultValue("floci.services.lambda.ecr-base-uri", "public.ecr.aws")
                .build();
    }

    @Test
    void legacyMaxRequestSizeKeyResolvesToTheRelocatedKey() {
        SmallRyeConfig config = config(Map.of("floci.max-request-size", "4096"));

        assertEquals(4096, config.getValue("floci.protocols.max-request-size", Integer.class));
    }

    @Test
    void legacyEcrBaseUriKeyResolvesToTheRelocatedKey() {
        SmallRyeConfig config = config(Map.of("floci.ecr-base-uri", "my.registry.example/mirror"));

        assertEquals("my.registry.example/mirror",
                config.getValue("floci.services.lambda.ecr-base-uri", String.class));
    }

    @Test
    void theRelocatedKeyWinsOverTheLegacyKeyFromTheSameSource() {
        SmallRyeConfig config = config(Map.of(
                "floci.max-request-size", "4096",
                "floci.protocols.max-request-size", "8192"));

        assertEquals(8192, config.getValue("floci.protocols.max-request-size", Integer.class));
    }

    @Test
    void theWithDefaultValueAppliesWhenNeitherKeyIsSet() {
        SmallRyeConfig config = config(Map.of());

        assertEquals(2048, config.getValue("floci.protocols.max-request-size", Integer.class));
        assertEquals("public.ecr.aws",
                config.getValue("floci.services.lambda.ecr-base-uri", String.class));
    }

    @Test
    void nameIterationPresentsOnlyTheRelocatedKey() {
        SmallRyeConfig config = config(Map.of("floci.max-request-size", "4096"));

        List<String> names = stream(config.getPropertyNames().spliterator(), false).toList();
        assertTrue(names.contains("floci.protocols.max-request-size"));
        assertFalse(names.contains("floci.max-request-size"));
    }

    @Test
    void expressionExpansionSeesTheLegacyKeyWhenResolvingTheRelocatedKey() {
        SmallRyeConfig config = config(Map.of(
                "quarkus.http.limits.max-body-size", "${floci.protocols.max-request-size}M",
                "floci.max-request-size", "4096"));
        assertEquals("4096M", config.getValue("quarkus.http.limits.max-body-size", String.class));
    }

    @Test
    void awsSpellingsOfCoreKeysAnswerTheCanonicalKeys() {
        SmallRyeConfig config = config(Map.of(
                "floci.tls.aws-https-port", "8443",
                "floci.services.lambda.docker-host-override", "10.0.0.5",
                "floci.docker.api-timeout-seconds", "120"));

        assertEquals(8443, config.getValue("floci.tls.https-port", Integer.class));
        assertEquals("10.0.0.5", config.getValue("floci.docker.host-override", String.class));
        assertEquals(Duration.ofMinutes(2), config.getValue("floci.docker.api-timeout", Duration.class));
    }

    @Test
    void theDockerKeyWinsOverTheLambdaKeyFromTheSameSource() {
        SmallRyeConfig config = config(Map.of(
                "floci.docker.host-override", "floci.docker",
                "floci.services.lambda.docker-host-override", "floci.lambda"));

        assertEquals("floci.docker", config.getValue("floci.docker.host-override", String.class));
    }
    @Test
    void sharedNetworkAliasResolvesAndCanonicalKeyWins() {
        assertEquals("legacy", config(Map.of("floci.services.docker-network", "legacy"))
                .getValue("floci.docker.network", String.class));
        assertEquals("canonical", config(Map.of("floci.services.docker-network", "legacy",
                "floci.docker.network", "canonical")).getValue("floci.docker.network", String.class));
    }
}
