package io.floci.aws.config;

import io.floci.core.config.LegacyKey;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * floci-aws as floci-core sees it. Listed in {@code META-INF/services/io.floci.core.identity.EmulatorIdentity}.
 *
 * <p>The legacy keys are the names floci-aws still accepts, with a deprecation warning once per key: keys that moved
 * inside floci-aws ({@code max-request-size}, {@code ecr-base-uri}) and floci-aws's spelling of keys core now names
 * (the HTTPS port, the Docker host override, the Docker API timeout).
 */
// Found with ServiceLoader: its constructor must survive the native image.
@RegisterForReflection(methods = false, fields = false)
public final class AwsIdentity implements EmulatorIdentity {

    @Override
    public String configPrefix() {
        return "floci";
    }

    @Override
    public Path defaultInitHookRoot() {
        return Path.of("/etc/floci/init");
    }

    @Override
    public List<Path> compatInitHookRoots() {
        return List.of(Path.of("/etc/localstack/init"));
    }

    /** Hook scripts read the LocalStack settings as {@code FLOCI_*} variables, as the entrypoint once exported them. */
    @Override
    public Map<String, String> initHookEnvironment(Map<String, String> environment) {
        return LocalStackParity.environment(environment);
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.AWS_CBOR;
    }

    @Override
    public List<LegacyKey> legacyKeys() {
        return List.of(
                new LegacyKey("max-request-size", "protocols.max-request-size"),
                new LegacyKey("ecr-base-uri", "services.lambda.ecr-base-uri"),
                new LegacyKey("tls.aws-https-port", "tls.https-port"),
                new LegacyKey("services.lambda.docker-host-override", "docker.host-override"),
                new LegacyKey("docker.api-timeout-seconds", "docker.api-timeout",
                        LegacyKey.Conversion.SECONDS_TO_DURATION));
    }
}
