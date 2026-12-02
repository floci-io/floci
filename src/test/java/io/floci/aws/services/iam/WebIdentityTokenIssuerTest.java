package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.iam.model.WebIdentityTokenKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the wire test cannot check: that a token verifies against the key the issuer stored,
 * reached through the store the issuer is built with, and that the keys it publishes are those.
 *
 * <p>The JCA names are spelled out here rather than read off
 * {@link WebIdentityTokenIssuer.Algorithm}, which is the point of the exercise: a signature that
 * stopped being the raw {@code R || S} pair JWS defines would fail this verifier rather than
 * follow the change into it.
 */
class WebIdentityTokenIssuerTest {

    private static final String ISSUER = "https://sts.us-east-1.amazonaws.com/000000000000";
    private static final String SUBJECT = "arn:aws:iam::000000000000:user/token-holder";
    private static final Instant ISSUED_AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final WebIdentityTokenIssuer.CustomClaims CUSTOM_CLAIMS =
            new WebIdentityTokenIssuer.CustomClaims("000000000000", "us-east-1", Map.of());

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private StorageBackend<String, WebIdentityTokenKey> keyStore;
    private WebIdentityTokenIssuer issuer;

    @BeforeEach
    void setUp() {
        keyStore = new InMemoryStorage<>();
        issuer = new WebIdentityTokenIssuer(keyStore, MAPPER);
    }

    private String mint(WebIdentityTokenIssuer.Algorithm algorithm, long seconds) {
        return issuer.mint(algorithm, ISSUER, SUBJECT, List.of("app"), CUSTOM_CLAIMS,
                ISSUED_AT, ISSUED_AT.plusSeconds(seconds));
    }

    private static String segment(String jwt, int index) {
        return jwt.split("\\.", -1)[index];
    }

    private static String signingInput(String jwt) {
        return jwt.substring(0, jwt.lastIndexOf('.'));
    }

    private static byte[] signature(String jwt) {
        return Base64.getUrlDecoder().decode(segment(jwt, 2));
    }

    private static String keyId(String jwt) throws Exception {
        return MAPPER.readTree(Base64.getUrlDecoder().decode(segment(jwt, 0)))
                .path("kid").asString();
    }

    private static String keyAlgorithm(WebIdentityTokenIssuer.Algorithm algorithm) {
        return algorithm == WebIdentityTokenIssuer.Algorithm.RS256 ? "RSA" : "EC";
    }

    private static String signatureAlgorithm(WebIdentityTokenIssuer.Algorithm algorithm) {
        return algorithm == WebIdentityTokenIssuer.Algorithm.RS256
                ? "SHA256withRSA"
                : "SHA384withECDSAinP1363Format";
    }

    /** Verifies a signature over the bytes given, against the stored public half of the key. */
    private boolean verifies(WebIdentityTokenIssuer.Algorithm algorithm, String signingInput,
                             byte[] signature) throws Exception {
        WebIdentityTokenKey key = keyStore.get(algorithm.name()).orElseThrow();
        PublicKey publicKey = KeyFactory.getInstance(keyAlgorithm(algorithm)).generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(key.getPublicKey())));
        Signature verifier = Signature.getInstance(signatureAlgorithm(algorithm));
        verifier.initVerify(publicKey);
        verifier.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return verifier.verify(signature);
    }

    /** The token is signed over its own header and claims by the key stored for its algorithm. */
    @ParameterizedTest
    @EnumSource(WebIdentityTokenIssuer.Algorithm.class)
    void aTokenVerifiesAgainstTheKeyTheIssuerStored(WebIdentityTokenIssuer.Algorithm algorithm)
            throws Exception {
        String jwt = mint(algorithm, 300);

        assertTrue(verifies(algorithm, signingInput(jwt), signature(jwt)),
                algorithm + " must verify against the key the issuer stored");
    }

    /**
     * The signature covers the claims it was made over, so one token's signature does not carry
     * another's claim set. A signature of the right length but over the wrong bytes passes a
     * length check and fails here.
     */
    @ParameterizedTest
    @EnumSource(WebIdentityTokenIssuer.Algorithm.class)
    void aSignatureDoesNotCoverAnotherTokensClaims(WebIdentityTokenIssuer.Algorithm algorithm)
            throws Exception {
        String jwt = mint(algorithm, 300);
        String longer = mint(algorithm, 3600);
        assertNotEquals(segment(jwt, 1), segment(longer, 1));

        String swapped = segment(jwt, 0) + "." + segment(longer, 1);

        assertFalse(verifies(algorithm, swapped, signature(jwt)),
                algorithm + " must not verify a claim set it did not sign");
    }

    /**
     * One key per algorithm, minted on first use and stored rather than held in memory, so a
     * restart does not invalidate a token already handed out.
     */
    @Test
    void theKeyIsMintedOncePerAlgorithmAndStored() throws Exception {
        String first = mint(WebIdentityTokenIssuer.Algorithm.RS256, 300);
        String second = mint(WebIdentityTokenIssuer.Algorithm.RS256, 300);
        String other = mint(WebIdentityTokenIssuer.Algorithm.ES384, 300);

        assertEquals(keyId(first), keyId(second));
        assertNotEquals(keyId(first), keyId(other));
        assertEquals(keyId(first), keyStore.get("RS256").orElseThrow().getKeyId());
        assertEquals(keyId(other), keyStore.get("ES384").orElseThrow().getKeyId());
    }

    /**
     * The keys a relying party is handed are the ones tokens are signed with: one per algorithm,
     * under the {@code kid} the token names, and a token verifies against the published half.
     */
    @Test
    void thePublishedKeysAreTheOnesTokensAreSignedWith() throws Exception {
        String rs256 = mint(WebIdentityTokenIssuer.Algorithm.RS256, 300);

        List<WebIdentityTokenIssuer.PublishedKey> published = issuer.publishedKeys(null);

        assertEquals(List.of(WebIdentityTokenIssuer.Algorithm.RS256, WebIdentityTokenIssuer.Algorithm.ES384),
                published.stream().map(WebIdentityTokenIssuer.PublishedKey::algorithm).toList());
        WebIdentityTokenIssuer.PublishedKey key = published.get(0);
        assertEquals(keyId(rs256), key.keyId(), "the key minted for the token is the one published");
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(key.publicKey());
        verifier.update(signingInput(rs256).getBytes(StandardCharsets.US_ASCII));
        assertTrue(verifier.verify(signature(rs256)));

        String es384 = mint(WebIdentityTokenIssuer.Algorithm.ES384, 300);
        assertEquals(keyId(es384), published.get(1).keyId(),
                "a key published before any token signed with it is the one the token then uses");
    }

    /**
     * The key set is read for a named account, since the request asking for it carries none, and
     * reading or minting one account's keys never touches another's.
     */
    @Test
    void publishedKeysAreTheNamedAccountsOwn() {
        AccountAwareStorageBackend<WebIdentityTokenKey> scoped =
                AccountAwareStorageBackend.inMemory("000000000000");
        WebIdentityTokenIssuer accounts = new WebIdentityTokenIssuer(scoped, MAPPER);

        List<WebIdentityTokenIssuer.PublishedKey> first = accounts.publishedKeys("111111111111");
        List<WebIdentityTokenIssuer.PublishedKey> second = accounts.publishedKeys("222222222222");

        assertNotEquals(first.get(0).keyId(), second.get(0).keyId());
        assertNotEquals(first.get(1).keyId(), second.get(1).keyId());
        assertEquals(first.get(0).keyId(), accounts.publishedKeys("111111111111").get(0).keyId(),
                "a second read publishes the keys the first one minted");
        assertEquals(first.get(0).keyId(),
                scoped.getForAccount("111111111111", "RS256").orElseThrow().getKeyId());
        assertTrue(scoped.getForAccount("000000000000", "RS256").isEmpty(),
                "naming an account does not fall through to the default one");
    }
}
