package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.appsync.graphql.AppSyncTransportException;
import io.floci.aws.services.appsync.model.AuthenticationType;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoAuthValidatorTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final String POOL_ID = "us-east-1_abc";
    private static final String KEY_ID = "signing-key-1";
    private static final String EXTERNAL = "https://login.example.test/" + POOL_ID;
    private static final String ISSUER = "http://127.0.0.1:12345/us-east-1_abc";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Mock
    CognitoService cognitoService;

    private CognitoAuthValidator validator;
    private Map<String, Object> config;
    private RSAPrivateKey privateKey;
    private UserPool pool;
    private RSAPublicKey publicKey;

    @TempDir
    Path directory;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        privateKey = (RSAPrivateKey) pair.getPrivate();
        publicKey = (RSAPublicKey) pair.getPublic();

        pool = new UserPool();
        pool.setSigningKeyId(KEY_ID);
        pool.setSigningPublicKey(Base64.getEncoder().encodeToString(publicKey.getEncoded()));

        lenient().when(cognitoService.describeUserPool(POOL_ID)).thenReturn(pool);
        lenient().when(cognitoService.getIssuer(POOL_ID)).thenReturn(ISSUER);

        validator = validatorWith(new TrustedCognitoPools(Optional.empty(), mapper));
        config = new HashMap<>();
        config.put("userPoolId", POOL_ID);
        config.put("awsRegion", "us-east-1");
        config.put("defaultAction", "ALLOW");
        config.put("appIdClientRegex", "client-1");
    }

    private CognitoAuthValidator validatorWith(TrustedCognitoPools trusted) {
        return new CognitoAuthValidator(new JwtClaimsDecoder(mapper), cognitoService,
                Clock.fixed(NOW, ZoneOffset.UTC), trusted);
    }

    private Map<String, Object> signingKey() {
        return new HashMap<>(Map.of("kid", KEY_ID, "alg", "RS256", "use", "sig", "kty", "RSA",
                "n", Base64Url.encodeUnsigned(publicKey.getModulus()),
                "e", Base64Url.encodeUnsigned(publicKey.getPublicExponent())));
    }

    private TrustedCognitoPools trust(List<Map<String, Object>> keys) {
        Path file = directory.resolve("pools.json");
        mapper.writeValue(file.toFile(), List.of(Map.of("userPoolId", POOL_ID, "awsRegion", "us-east-1",
                "issuer", EXTERNAL, "keys", keys)));
        return new TrustedCognitoPools(Optional.of(file.toString()), mapper);
    }

    private void missingLocalPool() {
        when(cognitoService.describeUserPool(POOL_ID))
                .thenThrow(new AwsException("ResourceNotFoundException", "User pool not found", 400));
    }

    @Test
    void explicitlyTrustedExternalPoolPreservesIdentity() throws Exception {
        missingLocalPool();
        validator = validatorWith(trust(List.of(signingKey())));
        Map<String, Object> claims = baseClaims();
        claims.put("iss", EXTERNAL);
        claims.put("cognito:groups", List.of("Editors"));
        String token = signedJwt(claims, KEY_ID, privateKey);
        AuthMiddleware middleware = new AuthMiddleware(null, null, validator, null, null, new JwtClaimsDecoder(mapper));
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        api.setAuthenticationType(AuthenticationType.AMAZON_COGNITO_USER_POOLS);
        api.setUserPoolConfig(config);
        AuthRequestInfo info = new AuthRequestInfo("{ hello }", null, Map.of(), List.of("127.0.0.1"),
                "req", "000000000000", "us-east-1", Map.of(), "{ hello }");
        AppSyncAuthContext context = middleware.authenticate(Map.of("Authorization", token), api, info);
        assertEquals(AuthenticationType.AMAZON_COGNITO_USER_POOLS, context.authenticationType());
        assertEquals("abc", context.identity().get("sub"));
        assertEquals(EXTERNAL, context.identity().get("issuer"));
        assertEquals(List.of("Editors"), context.identity().get("groups"));
    }

    @Test
    void externalTrustRequiresExactPoolRegionIssuerAndSigningKey() throws Exception {
        missingLocalPool();
        Map<String, Object> claims = baseClaims();
        claims.put("iss", EXTERNAL);
        String token = signedJwt(claims, KEY_ID, privateKey);
        unauthorized(token);
        validator = validatorWith(trust(List.of(signingKey())));
        unauthorized(signedJwt(baseClaims(), KEY_ID, privateKey));
        unauthorized(signedJwt(claims, "unknown", privateKey));
        unauthorized(signedJwt(claims, KEY_ID,
                (RSAPrivateKey) KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate()));
        config.put("awsRegion", "eu-west-1");
        unauthorized(token);
        config.put("awsRegion", "us-east-1");
        config.put("userPoolId", "us-east-1_other");
        when(cognitoService.describeUserPool("us-east-1_other"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Missing", 400));
        unauthorized(token);
    }

    @Test
    void externalPoolCannotOverrideLocalPoolOrBypassClaimChecks() throws Exception {
        validator = validatorWith(trust(List.of(signingKey())));
        Map<String, Object> claims = baseClaims();
        claims.put("iss", EXTERNAL);
        unauthorized(signedJwt(claims, KEY_ID, privateKey));
        missingLocalPool();
        claims.put("aud", "another-client");
        unauthorized(signedJwt(claims, KEY_ID, privateKey));
        claims.put("aud", "client-1");
        claims.put("exp", NOW.getEpochSecond());
        unauthorized(signedJwt(claims, KEY_ID, privateKey));
    }

    @Test
    void externalPinDoesNotMaskLocalLookupErrors() throws Exception {
        validator = validatorWith(trust(List.of(signingKey())));
        when(cognitoService.describeUserPool(POOL_ID))
                .thenThrow(new AwsException("InternalErrorException", "Lookup failed", 500));
        Map<String, Object> claims = baseClaims();
        claims.put("iss", EXTERNAL);
        assertEquals(401, assertThrows(AppSyncTransportException.class,
                () -> validator.matchesProvider(claims, config)).getHttpStatus());
        unauthorized(signedJwt(claims, KEY_ID, privateKey));
    }

    @Test
    void rejectsKeysThatCannotVerifyRs256() {
        Map<String, Object> key = signingKey();
        key.put("key_ops", List.of("encrypt"));
        assertThrows(IllegalArgumentException.class, () -> trust(List.of(key)));
        key.put("key_ops", List.of("verify"));
        key.put("alg", "RS512");
        assertThrows(IllegalArgumentException.class, () -> trust(List.of(key)));
        key.put("alg", "RS256");
        key.put("n", "invalid!");
        assertThrows(IllegalArgumentException.class, () -> trust(List.of(key)));
    }

    @Test
    void rejectsDuplicateAndNonSigningKeysAtLoadTime() {
        Map<String, Object> key = signingKey();
        assertThrows(IllegalArgumentException.class, () -> trust(List.of(key, key)));
        key.put("use", "enc");
        assertThrows(IllegalArgumentException.class, () -> trust(List.of(key)));
    }

    private void unauthorized(String token) {
        assertEquals(401, assertThrows(AppSyncTransportException.class,
                () -> validator.validate(token, config, List.of())).getHttpStatus());
    }

    @Test
    void validSignedJwtBuildsUsernameAndAuthTypeIdentity() throws Exception {
        Map<String, Object> claims = baseClaims();
        claims.put("cognito:username", "alice");
        Map<String, Object> identity = validator.validate(
                "Bearer " + signedJwt(claims, KEY_ID, privateKey), config, List.of("127.0.0.1"));
        assertEquals("alice", identity.get("username"));
        assertEquals("abc", identity.get("sub"));
        assertNull(identity.get("cognitoUserPoolId"));
    }

    @Test
    void unsignedAlgNoneTokenIs401() {
        Map<String, Object> claims = baseClaims();
        assertThrows(AppSyncTransportException.class,
                () -> validator.validate("Bearer " + JwtClaimsDecoder.encode(claims, mapper), config, List.of()));
    }

    @Test
    void tokenSignedByAForeignKeyIs401() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        RSAPrivateKey forgedKey = (RSAPrivateKey) gen.generateKeyPair().getPrivate();
        Map<String, Object> claims = baseClaims();

        assertThrows(AppSyncTransportException.class,
                () -> validator.validate(
                        "Bearer " + signedJwt(claims, KEY_ID, forgedKey), config, List.of()));
    }

    @Test
    void tokenWithUnknownKidIs401() throws Exception {
        Map<String, Object> claims = baseClaims();
        assertThrows(AppSyncTransportException.class,
                () -> validator.validate(
                        "Bearer " + signedJwt(claims, "some-other-key", privateKey), config, List.of()));
    }

    @Test
    void tokenForAnUnregisteredPoolIs401() throws Exception {
        when(cognitoService.describeUserPool(POOL_ID))
                .thenThrow(new AwsException("ResourceNotFoundException", "User pool not found", 400));
        Map<String, Object> claims = baseClaims();

        assertThrows(AppSyncTransportException.class,
                () -> validator.validate(
                        "Bearer " + signedJwt(claims, KEY_ID, privateKey), config, List.of()));
    }

    @Test
    void expiredJwtIs401() throws Exception {
        Map<String, Object> claims = baseClaims();
        claims.put("exp", NOW.getEpochSecond() - 10);
        assertThrows(AppSyncTransportException.class,
                () -> validator.validate("Bearer " + signedJwt(claims, KEY_ID, privateKey), config, List.of()));
    }

    @Test
    void malformedTokenIs401() {
        assertThrows(AppSyncTransportException.class,
                () -> validator.validate("Bearer not-a-jwt", config, List.of()));
    }

    @Test
    void missingSubIs401() throws Exception {
        Map<String, Object> claims = baseClaims();
        claims.remove("sub");
        assertThrows(AppSyncTransportException.class,
                () -> validator.validate("Bearer " + signedJwt(claims, KEY_ID, privateKey), config, List.of()));
    }

    @Test
    void wrongIssuerIs401() throws Exception {
        Map<String, Object> claims = baseClaims();
        claims.put("iss", "https://cognito-idp.us-east-1.amazonaws.com/us-east-1_abc");
        assertThrows(AppSyncTransportException.class,
                () -> validator.validate("Bearer " + signedJwt(claims, KEY_ID, privateKey), config, List.of()));
    }

    @Test
    void groupsNullVsEmpty() throws Exception {
        Map<String, Object> missing = validator.validate(
                "Bearer " + signedJwt(baseClaims(), KEY_ID, privateKey), config, List.of());
        assertNull(missing.get("groups"));

        Map<String, Object> emptyClaims = baseClaims();
        emptyClaims.put("cognito:groups", List.of());
        Map<String, Object> empty = validator.validate(
                "Bearer " + signedJwt(emptyClaims, KEY_ID, privateKey), config, List.of());
        assertEquals(List.of(), empty.get("groups"));
    }

    private Map<String, Object> baseClaims() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", "abc");
        claims.put("iss", ISSUER);
        claims.put("aud", "client-1");
        claims.put("exp", NOW.getEpochSecond() + 3600);
        return claims;
    }

    private String signedJwt(Map<String, Object> claims, String kid, RSAPrivateKey signingKey)
            throws GeneralSecurityException {
        ObjectNode header = mapper.createObjectNode();
        header.put("alg", "RS256");
        header.put("typ", "JWT");
        header.put("kid", kid);

        ObjectNode payload = mapper.createObjectNode();
        claims.forEach((key, value) -> payload.putPOJO(key, value));

        String signingInput = base64Url(header.toString()) + "." + base64Url(payload.toString());
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signingKey);
        signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
        String encodedSignature = Base64Url.encode(signature.sign());
        return signingInput + "." + encodedSignature;
    }

    private static String base64Url(String value) {
        return Base64Url.encode(value);
    }
}
