package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.testing.NitroAttestation;
import io.floci.core.storage.InMemoryStorage;
import org.bouncycastle.cms.CMSEnvelopedData;
import org.bouncycastle.cms.CMSException;
import org.bouncycastle.cms.KeyTransRecipientInformation;
import org.bouncycastle.cms.jcajce.JceKeyTransEnvelopedRecipient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.KeyAgreement;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** What the operations taking a {@code Recipient} answer it, and DeriveSharedSecret, which is one of them. */
class KmsRecipientTest {

    private static final String REGION = "us-east-1";
    private static final NitroAttestation NITRO = NitroAttestation.create();
    private static KeyPair enclave;

    private final RegionResolver regions = new RegionResolver(REGION, "000000000000");
    private final KmsService service = new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), regions);
    private final KmsJsonHandler handler = new KmsJsonHandler(service, JacksonConfig.jsonMapper(), regions,
            mock(KmsCustomKeyStoreService.class),
            new KmsAttestationDocuments(List.of(NITRO.root()), Map.of(), Clock.systemUTC()));

    @BeforeAll
    static void createEnclaveKey() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        enclave = generator.generateKeyPair();
    }

    @Test
    void decryptAnswersTheEnclaveAloneWithThePlaintext() throws CMSException {
        String key = key("ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT").getKeyId();
        byte[] plaintext = "for the enclave".getBytes(StandardCharsets.UTF_8);
        String ciphertext = call("Encrypt", request().put("KeyId", key).put("Plaintext", base64(plaintext)))
                .path("CiphertextBlob").asString();

        JsonNode response = call("Decrypt", attested(request().put("CiphertextBlob", ciphertext)));

        assertArrayEquals(plaintext, opened(response));
        assertFalse(response.has("Plaintext"));
        assertEquals("SYMMETRIC_DEFAULT", response.path("EncryptionAlgorithm").asString());
    }

    @Test
    void aDataKeyIsAnsweredToTheEnclaveBesideItsCiphertext() throws CMSException {
        String key = key("ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT").getKeyId();

        JsonNode response = call("GenerateDataKey", attested(request().put("KeyId", key).put("KeySpec", "AES_256")));

        assertFalse(response.has("Plaintext"));
        JsonNode decrypted = call("Decrypt", request().put("CiphertextBlob",
                response.path("CiphertextBlob").asString()));
        assertEquals(decrypted.path("Plaintext").asString(), base64(opened(response)));
    }

    @Test
    void aDataKeyPairsPrivateKeyIsAnsweredToTheEnclave() throws CMSException {
        String key = key("ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT").getKeyId();

        JsonNode response = call("GenerateDataKeyPair", attested(request().put("KeyId", key)
                .put("KeyPairSpec", "RSA_2048")));

        assertFalse(response.has("PrivateKeyPlaintext"));
        assertTrue(response.has("PublicKey"));
        JsonNode decrypted = call("Decrypt", request().put("CiphertextBlob",
                response.path("PrivateKeyCiphertextBlob").asString()));
        assertEquals(decrypted.path("Plaintext").asString(), base64(opened(response)));
    }

    @Test
    void randomBytesAreAnsweredToTheEnclave() throws CMSException {
        JsonNode response = call("GenerateRandom", attested(request().put("NumberOfBytes", 24)));

        assertFalse(response.has("Plaintext"));
        assertEquals(24, opened(response).length);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ECC_NIST_P256", "ECC_NIST_P384", "ECC_NIST_P521"})
    void twoKeysDeriveOneSecretFromEachOthersPublicKeys(String spec) throws CMSException {
        KmsKey alice = key("KEY_AGREEMENT", spec);
        KmsKey bob = key("KEY_AGREEMENT", spec);

        JsonNode ofAlice = call("DeriveSharedSecret", agreement(alice, bob.getPublicKeyEncoded()));
        JsonNode ofBob = call("DeriveSharedSecret", attested(agreement(bob, alice.getPublicKeyEncoded())));

        assertEquals(alice.getArn(), ofAlice.path("KeyId").asString());
        assertEquals("ECDH", ofAlice.path("KeyAgreementAlgorithm").asString());
        assertEquals("AWS_KMS", ofAlice.path("KeyOrigin").asString());
        assertFalse(ofBob.has("SharedSecret"));
        assertEquals(ofAlice.path("SharedSecret").asString(), base64(opened(ofBob)));
        assertEquals("DeriveSharedSecret", call("GetKeyLastUsage", request().put("KeyId", alice.getKeyId()))
                .path("KeyLastUsage").path("Operation").asString());
    }

    /** An SM2 key agrees on a secret too, in the China Regions that have them, with a key on its own curve alone. */
    @Test
    void twoSm2KeysDeriveOneSecret() {
        String china = "cn-north-1";
        KmsKey alice = service.createKey("alice", "KEY_AGREEMENT", "SM2", null, Map.of(), null, false, china);
        KmsKey bob = service.createKey("bob", "KEY_AGREEMENT", "SM2", null, Map.of(), null, false, china);

        byte[] secret = service.deriveSharedSecret(alice.getKeyId(), "ECDH",
                Base64.getDecoder().decode(bob.getPublicKeyEncoded()), china).secret();

        assertEquals(32, secret.length);
        assertArrayEquals(secret, service.deriveSharedSecret(bob.getKeyId(), "ECDH",
                Base64.getDecoder().decode(alice.getPublicKeyEncoded()), china).secret());
        byte[] otherCurve = Base64.getDecoder().decode(key("KEY_AGREEMENT", "ECC_NIST_P256").getPublicKeyEncoded());
        for (byte[] refused : List.of(otherCurve, new byte[]{1, 2, 3})) {
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> service.deriveSharedSecret(alice.getKeyId(), "ECDH", refused, china)).getErrorCode());
        }
    }

    @Test
    void aSecretIsTheOneAPeerOutsideKmsDerives() throws GeneralSecurityException {
        KmsKey key = key("KEY_AGREEMENT", "ECC_NIST_P256");
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair peer = generator.generateKeyPair();
        PublicKey published = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(
                Base64.getDecoder().decode(call("GetPublicKey", request().put("KeyId", key.getKeyId()))
                        .path("PublicKey").asString())));
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(peer.getPrivate());
        agreement.doPhase(published, true);

        JsonNode response = call("DeriveSharedSecret", agreement(key, base64(peer.getPublic().getEncoded())));

        assertEquals(base64(agreement.generateSecret()), response.path("SharedSecret").asString());
    }

    @Test
    void aKeyAgreementKeyNamesItsAlgorithm() {
        KmsKey key = key("KEY_AGREEMENT", "ECC_NIST_P256");

        assertEquals("ECDH", call("GetPublicKey", request().put("KeyId", key.getKeyId()))
                .path("KeyAgreementAlgorithms").path(0).asString());
        assertEquals("ECDH", call("DescribeKey", request().put("KeyId", key.getKeyId())).path("KeyMetadata")
                .path("KeyAgreementAlgorithms").path(0).asString());
    }

    @Test
    void aSecretIsRefusedAKeyThatCannotAgreeOnOne() {
        KmsKey key = key("KEY_AGREEMENT", "ECC_NIST_P256");
        String otherCurve = key("KEY_AGREEMENT", "ECC_NIST_P384").getPublicKeyEncoded();
        KmsKey signing = key("SIGN_VERIFY", "ECC_NIST_P256");

        assertRefused("ValidationException", "DeriveSharedSecret", agreement(key, otherCurve));
        assertRefused("ValidationException", "DeriveSharedSecret", agreement(key, base64(new byte[]{1, 2, 3})));
        assertRefused("ValidationException", "DeriveSharedSecret", agreement(key,
                base64(enclave.getPublic().getEncoded())));
        assertRefused("InvalidKeyUsageException", "DeriveSharedSecret", agreement(signing,
                key.getPublicKeyEncoded()));
        assertRefused("ValidationException", "DeriveSharedSecret", agreement(key, key.getPublicKeyEncoded())
                .put("KeyAgreementAlgorithm", "X25519"));
        assertRefused("DryRunOperationException", "DeriveSharedSecret", agreement(key, key.getPublicKeyEncoded())
                .put("DryRun", true));
        service.disableKey(key.getKeyId(), REGION);
        assertRefused("DisabledException", "DeriveSharedSecret", agreement(key, key.getPublicKeyEncoded()));
    }

    /** A Recipient KMS cannot answer is refused, never answered in plaintext. */
    @Test
    void aRecipientWithoutAUsableDocumentIsRefused() {
        ObjectNode random = request().put("NumberOfBytes", 8);

        random.putObject("Recipient");
        assertRefused("ValidationException", "GenerateRandom", random);
        random.putObject("Recipient").put("AttestationDocument", base64(new byte[]{1}));
        assertRefused("ValidationException", "GenerateRandom", random);
        random.putObject("Recipient").put("AttestationDocument", base64(NITRO.sign(NitroAttestation.document("pcrs",
                Map.of(0, NitroAttestation.register(1)), Instant.now(), null))));
        assertRefused("ValidationException", "GenerateRandom", random);
        attested(random);
        ((ObjectNode) random.get("Recipient")).put("KeyEncryptionAlgorithm", "RSAES_OAEP_SHA_1");
        assertRefused("ValidationException", "GenerateRandom", random);
    }

    private void assertRefused(String code, String action, ObjectNode request) {
        assertEquals(code, assertThrows(AwsException.class, () -> call(action, request)).getErrorCode());
    }

    private KmsKey key(String usage, String spec) {
        return service.createKey("attested", usage, spec, null, Map.of(), null, false, REGION);
    }

    private JsonNode call(String action, ObjectNode request) {
        return (JsonNode) handler.handle(action, request, REGION).getEntity();
    }

    private static ObjectNode request() {
        return JacksonConfig.jsonMapper().createObjectNode();
    }

    private static ObjectNode agreement(KmsKey key, String peerPublicKey) {
        return request().put("KeyId", key.getKeyId()).put("KeyAgreementAlgorithm", "ECDH")
                .put("PublicKey", peerPublicKey);
    }

    private static ObjectNode attested(ObjectNode request) {
        request.putObject("Recipient").put("KeyEncryptionAlgorithm", "RSAES_OAEP_SHA_256")
                .put("AttestationDocument", base64(NITRO.sign(NitroAttestation.document("pcrs",
                        Map.of(0, NitroAttestation.register(1)), Instant.now(), enclave.getPublic().getEncoded()))));
        return request;
    }

    /** The plaintext the enclave reads in {@code CiphertextForRecipient}, by a CMS reader of its own. */
    private static byte[] opened(JsonNode response) throws CMSException {
        CMSEnvelopedData enveloped = new CMSEnvelopedData(Base64.getDecoder().decode(
                response.path("CiphertextForRecipient").asString()));
        KeyTransRecipientInformation recipient =
                (KeyTransRecipientInformation) enveloped.getRecipientInfos().getRecipients().iterator().next();
        assertEquals("2.16.840.1.101.3.4.1.42", enveloped.getEncryptionAlgOID());
        return recipient.getContent(new JceKeyTransEnvelopedRecipient(enclave.getPrivate()));
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
