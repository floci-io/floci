package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.security.interfaces.RSAPublicKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class AuthTestFixtures {

    private AuthTestFixtures() {
    }

    static Map<String, Object> signingKey(String kid, RSAPublicKey key) {
        return new HashMap<>(Map.of("kid", kid, "alg", "RS256", "use", "sig", "kty", "RSA",
                "n", Base64Url.encodeUnsigned(key.getModulus()),
                "e", Base64Url.encodeUnsigned(key.getPublicExponent())));
    }

    static TrustedCognitoPools trust(Path directory, String poolId, String issuer, List<Map<String, Object>> keys) {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        Path file = directory.resolve("pools.json");
        mapper.writeValue(file.toFile(), List.of(Map.of("userPoolId", poolId, "awsRegion", "us-east-1",
                "issuer", issuer, "keys", keys)));
        return new TrustedCognitoPools(Optional.of(file.toString()), mapper);
    }

    static JwtSignatureVerifier loopbackVerifier(ObjectMapper mapper) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.SecurityConfig security = mock(EmulatorConfig.SecurityConfig.class);
        when(config.security()).thenReturn(security);
        when(security.allowPrivateJwtTargets()).thenReturn(true);
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        return new JwtSignatureVerifier(mapper, config);
    }
}
