package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.NitroAttestation;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KmsAttestationDocumentsTest {

    private static final String SHAPE = "AttestationDocumentType";
    private static final Instant NOW = Instant.now();
    private static final NitroAttestation NITRO = NitroAttestation.create();
    private static final byte[] PUBLIC_KEY = rsaKey();
    private static final Map<Integer, byte[]> REGISTERS = Map.of(0, NitroAttestation.register(0xab),
            8, NitroAttestation.register(0x08), 17, NitroAttestation.register(0x17));
    private static final String SIGNED_BY_ECS = HexFormat.of().withUpperCase().formatHex(NitroAttestation.register(8));

    private final KmsAttestationDocuments documents = new KmsAttestationDocuments(List.of(NITRO.root()),
            Map.of(SIGNED_BY_ECS, "ecs.amazonaws.com"), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void anEnclavesDocumentGivesItsRegistersItsAgeItsServiceAndItsKey() {
        KmsAttestationDocuments.Verified verified = documents.verify(NITRO.sign(enclave()));

        JsonNode fields = verified.fields();
        assertEquals("ab".repeat(48), fields.path("pcrs").path("0").asString());
        assertEquals("17".repeat(48), fields.path("pcrs").path("17").asString());
        assertEquals("ecs.amazonaws.com", fields.path("service_names").path("8").asString());
        assertEquals(0, fields.path("age_in_seconds").asInt());
        assertTrue(fields.path("nitrotpm_pcrs").isMissingNode());
        assertArrayEquals(PUBLIC_KEY, verified.recipientKey().getEncoded());
    }

    @Test
    void aNitroTpmDocumentGivesRegistersOfItsOwnAndNoService() {
        JsonNode fields = documents.verify(NITRO.sign(NitroAttestation.document("nitrotpm_pcrs", REGISTERS, NOW,
                null))).fields();

        assertEquals("08".repeat(48), fields.path("nitrotpm_pcrs").path("8").asString());
        assertTrue(fields.path("pcrs").isMissingNode());
        assertTrue(fields.path("service_names").isMissingNode());
    }

    @Test
    void aDocumentWithoutAKeyIsReadAndHasNone() {
        assertNull(documents.verify(NITRO.sign(NitroAttestation.document("pcrs", REGISTERS, NOW, null)))
                .recipientKey());
    }

    /** The guide: the age is rounded down, zero for a timestamp slightly ahead, and refused at 300 s or 150 s ahead. */
    @ParameterizedTest
    @CsvSource({"30999, 30", "299999, 299", "-150000, 0", "-1, 0"})
    void theAgeIsInWholeSecondsRoundedDown(long ageMillis, int age) {
        assertEquals(age, documents.verify(NITRO.sign(aged(ageMillis))).fields().path("age_in_seconds").asInt());
    }

    @ParameterizedTest
    @CsvSource({"300000, has expired", "-150001, in the future"})
    void aDocumentTooOldOrTooFarAheadIsRefused(long ageMillis, String reason) {
        assertRefused(NITRO.sign(aged(ageMillis)), reason);
    }

    @Test
    void aDocumentOfAnotherRootIsRefused() {
        assertRefused(NitroAttestation.create().sign(enclave()), "does not start at a trusted root");
        KmsAttestationDocuments awsAlone = new KmsAttestationDocuments(List.of(), Map.of(), Clock.systemUTC());
        assertThrows(AwsException.class, () -> awsAlone.verify(NITRO.sign(enclave())));
    }

    @Test
    void aDocumentWhoseBundleNamesATrustedRootItWasNotSignedUnderIsRefused() throws GeneralSecurityException {
        Map<String, Object> document = enclave();
        document.put("cabundle", List.of(NITRO.root().getEncoded()));

        assertRefused(NitroAttestation.create().sign(document), "certificate chain is not valid");
    }

    @Test
    void aSignerThatIsACaMaySignNoDocumentOrHasExpiredIsRefused() {
        Instant later = NOW.plus(Duration.ofHours(1));

        assertRefused(NITRO.sign(enclave(), true, KeyUsage.digitalSignature, later), "not one that signs documents");
        assertRefused(NITRO.sign(enclave(), false, KeyUsage.keyAgreement, later), "not one that signs documents");
        assertRefused(NITRO.sign(enclave(), false, KeyUsage.digitalSignature, NOW.minusSeconds(60)),
                "certificate chain is not valid");
    }

    @Test
    void aDocumentChangedAfterItWasSignedIsRefused() {
        byte[] signed = NITRO.sign(enclave());
        int register = indexOf(signed, NitroAttestation.register(0xab));
        signed[register] = 0;

        assertRefused(signed, "signature is not valid");
    }

    @Test
    void whatIsNoCoseSignatureIsRefused() {
        assertRefused("{}".getBytes(StandardCharsets.UTF_8), "not");
        assertRefused(NitroAttestation.cbor(List.of("a", "b")), "not a COSE_Sign1 structure");
        assertRefused(NitroAttestation.cbor(List.of("a", Map.of(), "b", "c")), "is not a byte string");
        byte[] signed = NITRO.sign(enclave());
        byte[] trailing = Arrays.copyOf(signed, signed.length + 1);
        assertRefused(trailing, "not valid CBOR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"module_id", "timestamp", "digest", "pcrs"})
    void aDocumentWithoutAFieldItHasToHaveIsRefused(String field) {
        Map<String, Object> document = enclave();
        document.remove(field);

        assertRefused(NITRO.sign(document), "not valid");
    }

    @Test
    void aFieldOfAnotherLengthOrValueIsRefused() {
        assertRefused(NITRO.sign(with("digest", "SHA256")), "digest is not valid");
        assertRefused(NITRO.sign(with("pcrs", Map.of())), "no platform configuration register");
        assertRefused(NITRO.sign(with("pcrs", Map.of(0, new byte[20]))), "register 0 is not valid");
        assertRefused(NITRO.sign(with("pcrs", Map.of(32, new byte[48]))), "register 32 is not valid");
        assertRefused(NITRO.sign(with("nitrotpm_pcrs", REGISTERS)), "no one map");
        assertRefused(NITRO.sign(with("nonce", new byte[1025])), "nonce is not of a valid length");
        assertRefused(NITRO.sign(with("cabundle", List.of())), "holds no certificate");
        assertRefused(NITRO.sign(with("public_key", new byte[]{1, 2})), "not a DER-encoded RSA public key");
    }

    /** What the condition keys are read from: a verified document alone, of the member's shape. */
    @Test
    void aConditionKeyIsReadFromAVerifiedDocumentAlone() {
        String signed = Base64.getEncoder().encodeToString(NITRO.sign(enclave()));

        assertEquals("ab".repeat(48), documents.document(SHAPE, signed).orElseThrow().path("pcrs").path("0")
                .asString());
        assertTrue(documents.document("KeyIdType", signed).isEmpty());
        assertRefused(documents.document(SHAPE, "not base64"));
        assertRefused(documents.document(SHAPE, "{\"pcrs\":{\"0\":\"" + "ab".repeat(48) + "\"}}"));
        assertRefused(documents.document(SHAPE, Base64.getEncoder().encodeToString(NitroAttestation.create()
                .sign(enclave()))));
    }

    /** KMS takes a document of up to 262,144 bytes: a longer one gives no key, whatever it holds. */
    @Test
    void aDocumentLongerThanKmsTakesIsRefused() {
        Map<String, Object> document = with("padding", new byte[262_144]);
        byte[] tooLong = NITRO.sign(document);

        assertRefused(tooLong, "too long");
        assertRefused(documents.document(SHAPE, Base64.getEncoder().encodeToString(tooLong)));
    }

    /** Refused, not left to be read as JSON. */
    private static void assertRefused(Optional<JsonNode> document) {
        assertTrue(document.orElseThrow().isMissingNode());
    }

    private void assertRefused(byte[] document, String reason) {
        AwsException refused = assertThrows(AwsException.class, () -> documents.verify(document));
        assertEquals("ValidationException", refused.getErrorCode());
        assertThat(refused.getMessage(), containsString(reason));
    }

    private static Map<String, Object> enclave() {
        return NitroAttestation.document("pcrs", REGISTERS, NOW, PUBLIC_KEY);
    }

    private static Map<String, Object> aged(long millis) {
        return NitroAttestation.document("pcrs", REGISTERS, Instant.ofEpochMilli(NOW.toEpochMilli() - millis),
                PUBLIC_KEY);
    }

    private static Map<String, Object> with(String field, Object value) {
        Map<String, Object> document = new HashMap<>(enclave());
        document.put(field, value);
        return document;
    }

    private static int indexOf(byte[] bytes, byte[] sought) {
        return HexFormat.of().formatHex(bytes).indexOf(HexFormat.of().formatHex(sought)) / 2;
    }

    private static byte[] rsaKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair().getPublic().getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
