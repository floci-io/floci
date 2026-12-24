package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.quarkus.runtime.Startup;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.security.PublicKey;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Operator-pinned Cognito signing keys. No request field or JWT claim selects a file or URL. */
@Startup
@Singleton
class TrustedCognitoPools {

    private record Pool(String region, String id) {}

    record Trust(String issuer, Map<String, PublicKey> keys) {}

    private final Map<Pool, Trust> pools = new HashMap<>();

    @Inject
    TrustedCognitoPools(EmulatorConfig config, ObjectMapper mapper) {
        this(config.services().appsync().trustedCognitoPoolsFile(), mapper);
    }

    TrustedCognitoPools(Optional<String> file, ObjectMapper mapper) {
        file.ifPresent(path -> {
            JsonNode entries = mapper.readTree(Path.of(path).toFile());
            if (entries == null || !entries.isArray()) {
                throw new IllegalArgumentException("Expected an array of trusted Cognito pools");
            }
            for (JsonNode entry : entries) {
                Pool pool = new Pool(required(entry, "awsRegion"), required(entry, "userPoolId"));
                String issuer = required(entry, "issuer");
                JsonNode keys = entry.path("keys");
                if (!keys.isArray() || keys.isEmpty()) {
                    throw new IllegalArgumentException("Expected Cognito signing keys for " + pool);
                }
                Map<String, PublicKey> byId = new HashMap<>();
                for (JsonNode key : keys) {
                    String kid = required(key, "kid");
                    PublicKey rsa = JwtSignatureVerifier.rs256Key(issuer, kid, key);
                    if (rsa == null || key.has("d") || byId.putIfAbsent(kid, rsa) != null) {
                        throw new IllegalArgumentException("Invalid or duplicate Cognito public key for " + pool);
                    }
                }
                if (pools.putIfAbsent(pool, new Trust(issuer, Map.copyOf(byId))) != null) {
                    throw new IllegalArgumentException("Duplicate trusted Cognito pool " + pool);
                }
            }
        });
    }

    Trust find(Map<String, Object> config, String issuer) {
        if (pools.isEmpty() || config == null || !(config.get("awsRegion") instanceof String region)
                || !(config.get("userPoolId") instanceof String id)) {
            return null;
        }
        Trust trust = pools.get(new Pool(region, id));
        return trust != null && trust.issuer().equals(issuer)
                && (config.get("issuer") == null || issuer.equals(config.get("issuer"))) ? trust : null;
    }

    private static String required(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.stringValue().isBlank()) {
            throw new IllegalArgumentException("Missing or invalid trusted Cognito " + field);
        }
        return value.stringValue();
    }
}
