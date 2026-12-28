package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.KEM;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** ML-KEM keys: Encapsulate, Decapsulate and the ML-KEM data key pairs. */
class KmsEncapsulationTest {

    private static final String REGION = "us-east-1";
    private static final String CHINA = "cn-north-1";

    private final RegionResolver regions = new RegionResolver(REGION, "000000000000");
    private final KmsService service = new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), regions);
    private final KmsJsonHandler handler = new KmsJsonHandler(service, JacksonConfig.jsonMapper(), regions,
            mock(KmsCustomKeyStoreService.class), mock(KmsAttestationDocuments.class));

    @ParameterizedTest
    @CsvSource({"ML_KEM_512, 768", "ML_KEM_768, 1088", "ML_KEM_1024, 1568"})
    void decapsulateRecoversTheSecretEncapsulateGave(String spec, int ciphertextBytes) {
        KmsKey key = key(spec);

        JsonNode encapsulated = call("Encapsulate", request(key));
        assertEquals(key.getArn(), encapsulated.path("KeyId").asString());
        assertEquals("ML_KEM", encapsulated.path("EncapsulationAlgorithm").asString());
        assertEquals(32, bytes(encapsulated, "SharedSecret").length);
        assertEquals(ciphertextBytes, bytes(encapsulated, "SharedSecretCiphertextBlob").length);

        JsonNode decapsulated = call("Decapsulate", decapsulation(key,
                bytes(encapsulated, "SharedSecretCiphertextBlob")));
        assertEquals(encapsulated.path("SharedSecret"), decapsulated.path("SharedSecret"));
        assertEquals(key.getArn(), decapsulated.path("KeyId").asString());
        assertEquals("ML_KEM", decapsulated.path("EncapsulationAlgorithm").asString());
        assertFalse(decapsulated.has("SharedSecretCiphertextBlob"));
        assertEquals("Decapsulate", call("GetKeyLastUsage", keyRequest(key)).path("KeyLastUsage")
                .path("Operation").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ML_KEM_512", "ML_KEM_768", "ML_KEM_1024"})
    void decapsulateRecoversASecretEncapsulatedOutsideKms(String spec) throws GeneralSecurityException {
        KmsKey key = key(spec);
        JsonNode publicKey = call("GetPublicKey", keyRequest(key));
        assertEquals("ENCAPSULATE_DECAPSULATE", publicKey.path("KeyUsage").asString());
        assertEquals("ML_KEM", publicKey.path("EncapsulationAlgorithms").path(0).asString());

        KEM.Encapsulated outside = KEM.getInstance("ML-KEM").newEncapsulator(KeyFactory.getInstance("ML-KEM")
                .generatePublic(new X509EncodedKeySpec(bytes(publicKey, "PublicKey")))).encapsulate();

        assertArrayEquals(outside.key().getEncoded(),
                bytes(call("Decapsulate", decapsulation(key, outside.encapsulation())), "SharedSecret"));
    }

    @Test
    void anAlteredCiphertextOrAnotherKeysGivesAnotherSecretAndNoError() {
        KmsKey key = key("ML_KEM_768");
        JsonNode encapsulated = call("Encapsulate", request(key));
        byte[] ciphertext = bytes(encapsulated, "SharedSecretCiphertextBlob");
        JsonNode ofAnotherKey = call("Decapsulate", decapsulation(key("ML_KEM_768"), ciphertext));
        ciphertext[7] ^= 1;
        JsonNode altered = call("Decapsulate", decapsulation(key, ciphertext));

        for (JsonNode answer : List.of(ofAnotherKey, altered)) {
            assertEquals(32, bytes(answer, "SharedSecret").length);
            assertNotEquals(encapsulated.path("SharedSecret"), answer.path("SharedSecret"));
        }
        assertEquals(altered, call("Decapsulate", decapsulation(key, ciphertext)));
    }

    @Test
    void whatKmsRefuses() {
        KmsKey key = key("ML_KEM_768");
        KmsKey signing = service.createKey("signs", "SIGN_VERIFY", "ML_DSA_44", null, Map.of(), REGION);

        assertRefused("InvalidCiphertextException", "Decapsulate", decapsulation(key, new byte[1087]));
        assertRefused("InvalidCiphertextException", "Decapsulate", decapsulation(key, new byte[768]));
        assertRefused("ValidationException", "Decapsulate", decapsulation(key, new byte[6145]));
        assertRefused("ValidationException", "Decapsulate", request(key));
        assertRefused("ValidationException", "Encapsulate", request(key).put("EncapsulationAlgorithm", "ECDH"));
        assertRefused("ValidationException", "Encapsulate", keyRequest(key));
        assertRefused("InvalidKeyUsageException", "Encapsulate", request(signing));
        assertRefused("InvalidKeyUsageException", "Decapsulate", decapsulation(signing, new byte[1088]));
        assertRefused("DryRunOperationException", "Encapsulate", request(key).put("DryRun", true));

        service.disableKey(key.getKeyId(), REGION);
        assertRefused("DisabledException", "Encapsulate", request(key));
        assertRefused("DisabledException", "Decapsulate", decapsulation(key, new byte[1088]));
    }

    @Test
    void theChinaRegionsHaveNoMlKemKeys() {
        KmsKey symmetric = service.createKey("wraps", "ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT", null, Map.of(), CHINA);

        assertEquals("UnsupportedOperationException", assertThrows(AwsException.class, () -> service.createKey("key",
                "ENCAPSULATE_DECAPSULATE", "ML_KEM_512", null, Map.of(), CHINA)).getErrorCode());
        assertEquals("UnsupportedOperationException", assertThrows(AwsException.class,
                () -> service.generateDataKeyPair(symmetric.getKeyId(), "ML_KEM_512", Map.of(), CHINA))
                .getErrorCode());
    }

    @Test
    void keyMaterialIsNotImported() {
        assertEquals("UnsupportedOperationException", assertThrows(AwsException.class, () -> service.createKey("key",
                "ENCAPSULATE_DECAPSULATE", "ML_KEM_512", null, Map.of(), "EXTERNAL", REGION)).getErrorCode());
    }

    /** The private key holds the 64-byte seed, so it is of one length for the three key specs. */
    @ParameterizedTest
    @CsvSource({"ML_KEM_512, 822", "ML_KEM_768, 1206", "ML_KEM_1024, 1590"})
    void aDataKeyPairGivesItsPrivateKeyInSeedFormat(String spec, int publicKeyBytes) {
        KmsKey symmetric = service.createKey("wraps", "ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT", null, Map.of(), REGION);

        JsonNode pair = call("GenerateDataKeyPair", keyRequest(symmetric).put("KeyPairSpec", spec));

        assertEquals(86, bytes(pair, "PrivateKeyPlaintext").length);
        assertEquals(publicKeyBytes, bytes(pair, "PublicKey").length);
        assertEquals(spec, pair.path("KeyPairSpec").asString());
    }

    @Test
    void aGrantNamesTheTwoOperations() {
        ObjectNode grant = keyRequest(key("ML_KEM_512")).put("GranteePrincipal", "arn:aws:iam::000000000000:root");
        grant.putArray("Operations").add("Encapsulate").add("Decapsulate");

        assertFalse(call("CreateGrant", grant).path("GrantId").asString().isEmpty());
    }

    private void assertRefused(String code, String action, ObjectNode request) {
        assertEquals(code, assertThrows(AwsException.class, () -> call(action, request)).getErrorCode());
    }

    private KmsKey key(String spec) {
        return service.createKey("encapsulates", "ENCAPSULATE_DECAPSULATE", spec, null, Map.of(), REGION);
    }

    private JsonNode call(String action, ObjectNode request) {
        return (JsonNode) handler.handle(action, request, REGION).getEntity();
    }

    private static ObjectNode keyRequest(KmsKey key) {
        return JacksonConfig.jsonMapper().createObjectNode().put("KeyId", key.getKeyId());
    }

    private static ObjectNode request(KmsKey key) {
        return keyRequest(key).put("EncapsulationAlgorithm", "ML_KEM");
    }

    private static ObjectNode decapsulation(KmsKey key, byte[] ciphertext) {
        return request(key).put("SharedSecretCiphertextBlob", Base64.getEncoder().encodeToString(ciphertext));
    }

    private static byte[] bytes(JsonNode response, String member) {
        return Base64.getDecoder().decode(response.path(member).asString());
    }
}
