package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.LocalHttpsServer;
import io.floci.aws.testing.ParallelLocks;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies {@link JwtSignatureVerifier} against a real local OIDC discovery + JWKS server
 * (following the {@code HttpProxyInvokerTest} pattern of a real {@code com.sun.net.httpserver}
 * backend rather than a mock), and a real RS256-signed token - the same shape a real IdP's would
 * take, since this class exists specifically to check tokens against a live issuer's real keys.
 */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(ParallelLocks.PORTS)
class JwtSignatureVerifierTest {

    private HttpServer server;
    private String issuer;
    private RSAPrivateKey privateKey;
    private RSAPublicKey publicKey;
    /** The keys the issuer publishes, each a JWK's members; the one key pair's key by default. */
    private String jwksKeys;
    private final AtomicInteger jwksRequests = new AtomicInteger();
    private JwtSignatureVerifier verifier;
    private JwtSignatureVerifier strictVerifier;
    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        privateKey = (RSAPrivateKey) pair.getPrivate();
        publicKey = (RSAPublicKey) pair.getPublic();
        jwksKeys = "{" + rsaMembers(publicKey) + ",\"kid\":\"test-key-1\",\"alg\":\"RS256\",\"use\":\"sig\"}";

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/.well-known/openid-configuration", discovery(issuer));
        server.createContext("/jwks", this::serveJwks);
        server.start();

        verifier = new JwtSignatureVerifier(objectMapper, SystemDefaultDnsResolver.INSTANCE, true);
        strictVerifier = new JwtSignatureVerifier(objectMapper, SystemDefaultDnsResolver.INSTANCE, false);
    }

    @BeforeEach
    @AfterEach
    void forgetBootstrapTlsDir() {
        // TlsConfigSource.resolvedTlsDir is static: a TLS-on bootstrap run by another test class
        // in this JVM would otherwise steer the bundle lookup at that test's directory.
        System.setProperty("floci.tls.enabled", "false");
        new TlsConfigSource();
        System.clearProperty("floci.tls.enabled");
    }

    @AfterEach
    void tearDown() {
        verifier.close();
        strictVerifier.close();
        server.stop(0);
    }

    @Test
    void verifiesATokenSignedWithTheMatchingKey() throws Exception {
        String token = signToken("test-key-1", privateKey);
        verifier.verify(token, issuer); // does not throw
    }

    @Test
    void signingKeyIsThePublishedKeyWithTheTokensKid() throws Exception {
        Optional<RSAPublicKey> key = verifier.signingKey(issuer, "test-key-1");

        assertEquals(publicKey.getModulus(), key.orElseThrow().getModulus());
    }

    @Test
    void signingKeyIsEmptyWhenNoPublishedKeyHasTheKid() throws Exception {
        assertTrue(verifier.signingKey(issuer, "unknown-kid").isEmpty());
    }

    @Test
    void rejectsATokenSignedWithADifferentKey() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        RSAPrivateKey forgedKey = (RSAPrivateKey) gen.generateKeyPair().getPrivate();

        // kid still names the real key, but the signature was produced by an unrelated keypair -
        // this is exactly what a forged token looks like on the wire.
        String token = signToken("test-key-1", forgedKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verify(token, issuer));
    }

    @Test
    void rejectsATokenWithNoMatchingKid() throws Exception {
        String token = signToken("unknown-kid", privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verify(token, issuer));
    }

    @Test
    void rejectsATokenNamingNoKeyWhereItMustNameOne() throws Exception {
        String token = signToken(null, privateKey);

        JwtSignatureVerifier.JwtVerificationException ex = assertThrows(
                JwtSignatureVerifier.JwtVerificationException.class, () -> verifier.verify(token, issuer));
        assertEquals("Token header has no kid", ex.getMessage());
    }

    @Test
    void verifiesATokenNamingNoKeyWithTheOneKeyTheIssuerPublishes() throws Exception {
        verifier.verifyAllowingNoKid(signToken(null, privateKey), issuer); // does not throw

        assertEquals(publicKey.getModulus(), verifier.signingKey(issuer, null).orElseThrow().getModulus());
    }

    @Test
    void verifiesATokenNamingNoKeyWithTheOneKeyTheIssuerPublishesWithoutAKid() throws Exception {
        jwksKeys = "{" + rsaMembers(publicKey) + "}";

        verifier.verifyAllowingNoKid(signToken(null, privateKey), issuer); // does not throw
    }

    @Test
    void rejectsATokenNamingNoKeyWhenTheIssuerPublishesSeveral() throws Exception {
        RSAPublicKey other = (RSAPublicKey) KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();
        jwksKeys = "{" + rsaMembers(publicKey) + ",\"kid\":\"test-key-1\"},{" + rsaMembers(other)
                + ",\"kid\":\"test-key-2\"}";
        String token = signToken(null, privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verifyAllowingNoKid(token, issuer));
        assertTrue(verifier.signingKey(issuer, null).isEmpty());
        verifier.verifyAllowingNoKid(signToken("test-key-1", privateKey), issuer); // a named key still verifies
    }

    /**
     * A key the set declares for encryption, for other operations than verifying or for another algorithm than RS256
     * verifies nothing, the token naming it or not (RFC 7517, sections 4.2 to 4.4).
     */
    @ParameterizedTest
    @ValueSource(strings = {"\"use\":\"enc\"", "\"key_ops\":[\"encrypt\",\"wrapKey\"]", "\"key_ops\":\"verify\"",
            "\"alg\":\"RSA-OAEP\"", "\"alg\":\"RS512\""})
    void rejectsATokenSignedWithAKeyDeclaredForAnotherPurpose(String declaration) throws Exception {
        jwksKeys = "{" + rsaMembers(publicKey) + ",\"kid\":\"test-key-1\"," + declaration + "}";
        String named = signToken("test-key-1", privateKey);
        String unnamed = signToken(null, privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class, () -> verifier.verify(named, issuer));
        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verifyAllowingNoKid(unnamed, issuer));
    }

    /** A key declaring each member as a signing key would, or declaring it null, still verifies. */
    @Test
    void verifiesWithAKeyDeclaredForSigningOrDeclaringNothing() throws Exception {
        jwksKeys = "{" + rsaMembers(publicKey) + ",\"kid\":\"test-key-1\",\"use\":\"sig\",\"key_ops\":[\"verify\"],"
                + "\"alg\":\"RS256\"},{" + rsaMembers(publicKey) + ",\"kid\":\"test-key-2\",\"use\":null,"
                + "\"key_ops\":null,\"alg\":null}";

        verifier.verify(signToken("test-key-1", privateKey), issuer); // does not throw
        verifier.verify(signToken("test-key-2", privateKey), issuer); // does not throw
    }

    /**
     * OpenID Connect Core 1.0 (section 10.1) requires a {@code kid} "If there are multiple keys in the referenced JWK
     * Set document", so a token naming none is refused where the set holds an encryption key beside its signing key.
     */
    @Test
    void rejectsATokenNamingNoKeyWhenTheSetHoldsAnotherKeyBesideItsSigningKey() throws Exception {
        RSAPublicKey encryption = (RSAPublicKey) KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();
        jwksKeys = "{" + rsaMembers(encryption) + ",\"kid\":\"enc-key\",\"use\":\"enc\"},{" + rsaMembers(publicKey)
                + ",\"kid\":\"test-key-1\",\"use\":\"sig\"}";
        String unnamed = signToken(null, privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verifyAllowingNoKid(unnamed, issuer));
        verifier.verifyAllowingNoKid(signToken("test-key-1", privateKey), issuer); // a named key still verifies
    }

    /** Only a header without a {@code kid}, or with a null one, names no key: any other kid that is no key id does. */
    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "\"\"", "\" \""})
    void rejectsATokenWhoseKidIsNoKeyIdEvenWhereNoKidWouldDo(String kid) throws Exception {
        String token = signTokenWithKid(objectMapper.readTree(kid), privateKey);

        JwtSignatureVerifier.JwtVerificationException ex = assertThrows(
                JwtSignatureVerifier.JwtVerificationException.class, () -> verifier.verifyAllowingNoKid(token, issuer));
        assertEquals("Token header's kid is no key id", ex.getMessage());
        verifier.verifyAllowingNoKid(signTokenWithKid(objectMapper.nullNode(), privateKey), issuer); // does not throw
    }

    /**
     * Where several keys share a {@code kid}, the last that may verify an RS256 signature is the one it names, as when
     * the set was read into a map by id.
     */
    @Test
    void aKidSharedBySeveralKeysNamesTheLastSigningKey() throws Exception {
        RSAPublicKey other = (RSAPublicKey) KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();
        jwksKeys = "{" + rsaMembers(other) + ",\"kid\":\"test-key-1\"},{" + rsaMembers(publicKey)
                + ",\"kid\":\"test-key-1\"},{" + rsaMembers(other) + ",\"kid\":\"test-key-1\",\"use\":\"enc\"}";

        verifier.verify(signToken("test-key-1", privateKey), issuer); // does not throw
    }

    /**
     * A token naming a key the cached set publishes for another purpose gives no sign the issuer rotated its keys, so
     * refusing it again fetches nothing.
     */
    @Test
    void aTokenNamingAKeyPublishedForAnotherPurposeDoesNotFetchTheKeysAgain() throws Exception {
        jwksKeys = "{" + rsaMembers(publicKey) + ",\"kid\":\"test-key-1\",\"use\":\"enc\"}";
        String token = signToken("test-key-1", privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class, () -> verifier.verify(token, issuer));
        assertThrows(JwtSignatureVerifier.JwtVerificationException.class, () -> verifier.verify(token, issuer));
        assertEquals(1, jwksRequests.get());
        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verify(signToken("an-unfamiliar-key", privateKey), issuer));
        assertEquals(2, jwksRequests.get());
    }

    @Test
    void rejectsAnUnsignedAlgNoneToken() {
        String header = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}");
        String payload = base64Url("{\"sub\":\"user1\"}");
        String token = header + "." + payload + ".";

        JwtSignatureVerifier.JwtVerificationException ex = assertThrows(
                JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verify(token, issuer));
        assertTrue(ex.getMessage().toLowerCase().contains("alg") || ex.getMessage().toLowerCase().contains("none"));
    }

    @Test
    void rejectsWhenIssuerHasNoDiscoveryDocument() throws Exception {
        String token = signToken("test-key-1", privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verify(token, "http://127.0.0.1:1")); // nothing listening
    }

    @Test
    void rejectsWhenIssuerIsMissing() throws Exception {
        String token = signToken("test-key-1", privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verify(token, null));
    }

    @Test
    void rejectsNonPublicIssuerAddressesWithoutExplicitOptIn() throws Exception {
        String token = signToken("test-key-1", privateKey);

        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> strictVerifier.verify(token, issuer));
        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> strictVerifier.verify(token, "https://127.0.0.1:443"));
        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> strictVerifier.verify(token, "https://10.0.0.1"));
        assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                () -> strictVerifier.verify(token, "https://169.254.169.254"));
    }

    @Test
    void privateNetworkOptInDoesNotAllowPublicPlaintextIssuer() throws Exception {
        String token = signToken("test-key-1", privateKey);

        JwtSignatureVerifier.JwtVerificationException exception = assertThrows(
                JwtSignatureVerifier.JwtVerificationException.class,
                () -> verifier.verify(token, "http://example.invalid"));

        assertTrue(exception.getMessage().contains("must use HTTPS"));
    }

    /** No issuer lives on a link-local or instance metadata address, so allowing private targets opens neither. */
    @Test
    void privateNetworkOptInStillRefusesMetadataAddresses() throws Exception {
        String token = signToken("test-key-1", privateKey);

        for (String metadata : new String[] {"http://169.254.169.254", "https://169.254.170.2",
                "http://[fd00:ec2::254]", "https://[fe80::1]"}) {
            JwtSignatureVerifier.JwtVerificationException exception = assertThrows(
                    JwtSignatureVerifier.JwtVerificationException.class, () -> verifier.verify(token, metadata));
            assertTrue(exception.getMessage().contains("private or local address"), exception.getMessage());
        }
        JwtSignatureVerifier.JwtDnsResolver resolver = new JwtSignatureVerifier.JwtDnsResolver(
                dnsResolver(host -> new InetAddress[]{InetAddress.ofLiteral("127.0.0.1"),
                        InetAddress.ofLiteral("169.254.169.254")}), true);
        assertThrows(UnknownHostException.class, () -> resolver.resolve("issuer.example.com"));
    }

    @Test
    void rejectsMalformedIssuerScheme() throws Exception {
        String token = signToken("test-key-1", privateKey);

        JwtSignatureVerifier.JwtVerificationException exception = assertThrows(
                JwtSignatureVerifier.JwtVerificationException.class,
                () -> strictVerifier.verify(token, "ftp://issuer.example.com"));

        assertTrue(exception.getMessage().contains("must use HTTPS"));
    }

    @Test
    void rejectsPrivateJwksTargetReturnedByDiscovery() throws Exception {
        String token = signToken("test-key-1", privateKey);
        try (JwtSignatureVerifier privateJwksVerifier = new JwtSignatureVerifier(
                objectMapper, SystemDefaultDnsResolver.INSTANCE, false) {
            @Override
            String fetchJwksUri(String ignoredIssuer) {
                return "https://169.254.169.254/latest/meta-data";
            }
        }) {
            assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                    () -> privateJwksVerifier.verify(token, "https://issuer.example.com"));
        }
    }

    @Test
    void rejectsMalformedJwksSchemeReturnedByDiscovery() throws Exception {
        String token = signToken("test-key-1", privateKey);
        try (JwtSignatureVerifier malformedJwksVerifier = new JwtSignatureVerifier(
                objectMapper, SystemDefaultDnsResolver.INSTANCE, false) {
            @Override
            String fetchJwksUri(String ignoredIssuer) {
                return "ftp://issuer.example.com/jwks.json";
            }
        }) {
            assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                    () -> malformedJwksVerifier.verify(token, "https://issuer.example.com"));
        }
    }

    @Test
    void validatesResolvedAddressesAtTheConnectionBoundary() throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        DnsResolver changingResolver = dnsResolver(host -> resolutions.incrementAndGet() == 1
                ? new InetAddress[]{InetAddress.ofLiteral("8.8.8.8")}
                : new InetAddress[]{InetAddress.ofLiteral("127.0.0.1")});
        JwtSignatureVerifier.JwtDnsResolver resolver =
                new JwtSignatureVerifier.JwtDnsResolver(changingResolver, false);

        assertEquals("8.8.8.8", resolver.resolve("issuer.example.com")[0].getHostAddress());
        assertThrows(UnknownHostException.class, () -> resolver.resolve("issuer.example.com"));
        assertEquals(2, resolutions.get());
    }

    @Test
    void cachedKeyVerificationDoesNotResolveDnsAgain() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        AtomicInteger resolutions = new AtomicInteger();
        DnsResolver countingResolver = dnsResolver(host -> {
            resolutions.incrementAndGet();
            return new InetAddress[]{InetAddress.ofLiteral("127.0.0.1")};
        });
        try (JwtSignatureVerifier cachingVerifier = new JwtSignatureVerifier(
                objectMapper, countingResolver, false) {
            @Override
            List<JwtSignatureVerifier.PublishedKey> fetchJwks(String ignoredIssuer) {
                fetches.incrementAndGet();
                return List.of(new JwtSignatureVerifier.PublishedKey("test-key-1", publicKey));
            }
        }) {
            String token = signToken("test-key-1", privateKey);

            assertDoesNotThrow(() -> cachingVerifier.verify(token, "https://issuer.example.com"));
            assertDoesNotThrow(() -> cachingVerifier.verify(token, "https://issuer.example.com"));

            assertEquals(1, fetches.get());
            assertEquals(0, resolutions.get());
        }
    }

    private static DnsResolver dnsResolver(Function<String, InetAddress[]> lookup) {
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) {
                return lookup.apply(host);
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
    }

    /**
     * With TLS on, the verifier Floci injects trusts the CA bundle it writes for its containers, so
     * an issuer served with a certificate of Floci's CA, as a Floci Cognito pool's is, verifies,
     * where the JVM's roots alone refuse it. Goes through the configuration and the bundle writer,
     * as production does.
     */
    @Test
    void trustsAnIssuerCertificateFromTheCaBundleFlociWrites(@TempDir Path dir) throws Exception {
        Path tlsDir = dir.resolve("tls");
        FlociCertificateAuthority authority = FlociCertificateAuthority.loadOrCreate(tlsDir);
        ContainerCaBundle.write(tlsDir, authority.certificatePath());

        assertOnlyTheInjectedVerifierTrusts(authority, httpsIssuerConfig(dir, true));
    }

    /**
     * The JWT issuer fetch shares Floci's outbound SSL context, so an issuer whose certificate chains to a CA in
     * floci.tls.extra-ca-path verifies too, with TLS off.
     */
    @Test
    void trustsAnIssuerCertificateFromAnExtraCaWithTlsOff(@TempDir Path dir) throws Exception {
        FlociCertificateAuthority privateCa = FlociCertificateAuthority.loadOrCreate(dir.resolve("private-ca"));
        EmulatorConfig config = httpsIssuerConfig(dir, false);
        when(config.tls().extraCaPath()).thenReturn(Optional.of(privateCa.certificatePath().toString()));

        assertOnlyTheInjectedVerifierTrusts(privateCa, config);
    }

    // A configuration with TLS as tlsEnabled says, persisting under dir, that lets the verifier reach localhost.
    private static EmulatorConfig httpsIssuerConfig(Path dir, boolean tlsEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.tls().enabled()).thenReturn(tlsEnabled);
        when(config.storage().persistentPath()).thenReturn(dir.toString());
        when(config.security().allowPrivateJwtTargets()).thenReturn(true);
        return config;
    }

    // Asserts that an issuer serving a certificate ca issued is refused with the JVM's roots alone and verified by
    // the verifier Floci injects with config.
    private void assertOnlyTheInjectedVerifierTrusts(FlociCertificateAuthority ca, EmulatorConfig config)
            throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        HttpsServer httpsServer = LocalHttpsServer.issuedBy(ca);
        String httpsIssuer = "https://localhost:" + httpsServer.getAddress().getPort();
        httpsServer.createContext("/.well-known/openid-configuration", discovery(httpsIssuer));
        httpsServer.createContext("/jwks", this::serveJwks);
        httpsServer.start();
        try (JwtSignatureVerifier trustingVerifier = new JwtSignatureVerifier(objectMapper, config)) {
            String token = signToken("test-key-1", privateKey);

            assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                    () -> verifier.verify(token, httpsIssuer));
            assertDoesNotThrow(() -> trustingVerifier.verify(token, httpsIssuer));
        } finally {
            httpsServer.stop(0);
        }
    }

    @Test
    void doesNotFollowDiscoveryRedirects() throws Exception {
        AtomicInteger redirectedRequests = new AtomicInteger();
        HttpServer redirectServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectServer.createContext("/.well-known/openid-configuration", exchange -> {
            exchange.getResponseHeaders().add("Location", "/discovery");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        redirectServer.createContext("/discovery", exchange -> {
            redirectedRequests.incrementAndGet();
            exchange.sendResponseHeaders(200, 0);
            exchange.close();
        });
        redirectServer.start();
        try {
            String redirectIssuer = "http://127.0.0.1:" + redirectServer.getAddress().getPort();
            String token = signToken("test-key-1", privateKey);

            assertThrows(JwtSignatureVerifier.JwtVerificationException.class,
                    () -> verifier.verify(token, redirectIssuer));
            assertEquals(0, redirectedRequests.get());
        } finally {
            redirectServer.stop(0);
        }
    }

    private static HttpHandler discovery(String issuerUrl) {
        return exchange -> respond(exchange,
                "{\"issuer\":\"" + issuerUrl + "\",\"jwks_uri\":\"" + issuerUrl + "/jwks\"}");
    }

    private void serveJwks(HttpExchange exchange) throws IOException {
        jwksRequests.incrementAndGet();
        respond(exchange, "{\"keys\":[" + jwksKeys + "]}");
    }

    /** The members a JWK gives {@code key}: its type, modulus and exponent. */
    private static String rsaMembers(RSAPublicKey key) {
        return "\"kty\":\"RSA\",\"n\":\"" + base64UrlUnsigned(key.getModulus()) + "\",\"e\":\""
                + base64UrlUnsigned(key.getPublicExponent()) + "\"";
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private String signToken(String kid, RSAPrivateKey signingKey) throws GeneralSecurityException {
        return signTokenWithKid(kid == null ? null : StringNode.valueOf(kid), signingKey);
    }

    /** A token whose header gives {@code kid} as its {@code kid}, whatever JSON it is, or none for a null one. */
    private String signTokenWithKid(JsonNode kid, RSAPrivateKey signingKey) throws GeneralSecurityException {
        ObjectNode header = objectMapper.createObjectNode();
        header.put("alg", "RS256");
        header.put("typ", "JWT");
        if (kid != null) {
            header.set("kid", kid);
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("sub", "user1");
        payload.put("iss", issuer);
        payload.put("exp", System.currentTimeMillis() / 1000 + 3600);

        String signingInput = base64Url(header.toString()) + "." + base64Url(payload.toString());
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signingKey);
        signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
        String encodedSignature = Base64Url.encode(signature.sign());

        return signingInput + "." + encodedSignature;
    }

    private static String base64Url(String s) {
        return Base64Url.encode(s);
    }

    private static String base64UrlUnsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64Url.encode(bytes);
    }
}
