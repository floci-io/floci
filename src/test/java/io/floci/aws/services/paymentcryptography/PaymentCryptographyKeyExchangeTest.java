package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.paymentcryptography.crypto.Certificates;
import io.floci.aws.services.paymentcryptography.crypto.CertificatesTest;
import io.floci.aws.services.paymentcryptography.crypto.Ecdh;
import io.floci.aws.services.paymentcryptography.crypto.PaymentCryptographyTr34RoundTripTest;
import io.floci.aws.services.paymentcryptography.crypto.RsaOaep;
import io.floci.aws.services.paymentcryptography.crypto.Tr34;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import io.floci.aws.testing.ManualClock;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.macs.CMac;
import org.bouncycastle.crypto.params.KeyParameter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The certificate-based half of the key exchange.
 *
 * <p>A key that leaves the service under a certificate is wrapped for the receiver, and the
 * certificates the two sides exchange are the ones the service mints for the occasion. A key
 * that comes back is checked against the authority that signed the certificate, and against
 * the signature the sender made over it.
 */
class PaymentCryptographyKeyExchangeTest {

    private PaymentCryptographyService service;

    /** The key a key block is wrapped under. */
    private PaymentCryptographyKey protection;

    /** The variant the PIN encryption key is bound to. */
    private static final String PIN_VARIANT = "PIN_ENCRYPTION_KEY_VARIANT_28";

    /** The variant the data encryption key is bound to. */
    private static final String DATA_VARIANT = "DATA_ENCRYPTION_KEY_VARIANT_22";

    /** The variant the terminal major key is bound to. */
    private static final String MAJOR_VARIANT = "TERMINAL_MAJOR_KEY_VARIANT_00";

    /**
     * The shared information the sample passes: 32 bytes, the same bytes as the KDF's
     * other info.
     */
    private static final String SAMPLE_SHARED_INFORMATION =
            "00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF";

    @BeforeEach
    void setUp() {
        service = new PaymentCryptographyService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"));
        protection = service.createKey("us-east-1",
                Map.of("KeyAlgorithm", "AES_256",
                        "KeyClass", "SYMMETRIC_KEY",
                        "KeyUsage", "TR31_K1_KEY_BLOCK_PROTECTION_KEY",
                        "KeyModesOfUse", Map.of("Wrap", true, "Unwrap", true)),
                Map.of("Wrap", true, "Unwrap", true), true, true, Map.of());
    }


    @Test
    void theImportParametersCarryACertificateAndAToken() {
        Map<String, Object> parameters = service.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", false);

        assertNotNull(parameters.get("ImportToken"));
        assertNotNull(parameters.get("WrappingKeyCertificate"));
        assertNotNull(parameters.get("WrappingKeyCertificateChain"));
        assertEquals("RSA_2048", parameters.get("WrappingKeyAlgorithm"));
        assertNotNull(parameters.get("ParametersValidUntilTimestamp"));
        assertNotNull(Certificates
                .parseCertificate((String) parameters.get("WrappingKeyCertificate")));
    }

    @Test
    void theExportParametersCarryACertificateAndAToken() {
        Map<String, Object> parameters = service.parametersForExport("TR34_KEY_BLOCK", "RSA_2048", false);

        assertNotNull(parameters.get("ExportToken"));
        assertNotNull(parameters.get("SigningKeyCertificate"));
        assertNotNull(parameters.get("SigningKeyCertificateChain"));
        assertEquals("RSA_2048", parameters.get("SigningKeyAlgorithm"));
        assertNotNull(parameters.get("ParametersValidUntilTimestamp"));
        assertNotNull(Certificates
                .parseCertificate((String) parameters.get("SigningKeyCertificate")));
    }

    @Test
    void eachTokenIsNamedForTheOperationThatIssuedIt() {
        String importToken = (String) service.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", false)
                .get("ImportToken");
        String exportToken = (String) service.parametersForExport("TR34_KEY_BLOCK", "RSA_2048", false)
                .get("ExportToken");

        assertTrue(importToken.startsWith("import-token-"), importToken);
        assertTrue(exportToken.startsWith("export-token-"), exportToken);
    }

    @Test
    void aMaterialTypeThatTakesNoParametersIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.parametersForImport("TR31_KEY_BLOCK", "RSA_2048", false));
        AwsException refusedExport = assertThrows(AwsException.class,
                () -> service.parametersForExport("KEY_CRYPTOGRAM", "RSA_2048", false));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("ValidationException", refusedExport.getErrorCode());
    }

    @Test
    void anAlgorithmThatIsNotAKeyAlgorithmIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.parametersForImport("TR34_KEY_BLOCK", "AES_256", false));
        AwsException refusedExport = assertThrows(AwsException.class,
                () -> service.parametersForExport("TR34_KEY_BLOCK", "AES_256", false));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("ValidationException", refusedExport.getErrorCode());
    }




    @Test
    void theBlockCarriesTheHeadersTheRequestNames() {
        // The optional blocks are in the clear and are authenticated with the cipher text, and
        // the exportability and the version sit in the header.
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("WrappingKeyIdentifier", protection.getKeyId());
        material.put("KeyBlockHeaders", Map.of(
                "KeyExportability", "NON_EXPORTABLE",
                "KeyVersion", "01",
                "OptionalBlocks", Map.of("AB", "0011")));

        Map<String, Object> answer = service.exportKey("us-east-1",
                createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY").getKeyId(),
                "Tr31KeyBlock", material, "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");
        String block = (String) wrapped.get("KeyMaterial");

        // The header carries the version and the exportability the request asked for.
        assertEquals("01", block.substring(9, 11), "the version of the key");
        assertEquals("N", block.substring(11, 12), "the exportability of the key");
        // The optional block sits between the header and the cipher text, and its length is
        // in hexadecimal and covers the whole block, the identifier and the length included.
        assertEquals("AB", block.substring(16, 18), "the optional block's identifier");
        assertEquals("08", block.substring(18, 20), "the optional block's length");
        // The optional blocks take up a whole number of cipher blocks, so the block carries a
        // padding block that fills the rest.
        assertEquals("02", block.substring(12, 14), "the number of optional blocks");
        assertEquals("PB080000", block.substring(24, 32), "the padding block");

        // And the block still opens, so the optional blocks are authenticated with it.
        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId(),
                        "WrappedKeyBlock", block), "", true, Map.of());
        assertEquals("TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY", imported.getKeyUsage());
    }

    /**
     * A key that leaves under a cryptogram comes back.
     *
     * <p>The import decrypts what the caller brought under the private key the parameters
     * issued, and that operation is blinded, so a wrong set of CRT values would decrypt to
     * nothing and the key would not come back.
     */
    @Test
    void aKeyThatLeavesUnderACryptogramComesBack() {        Map<String, Object> importParameters = service.parametersForImport("KEY_CRYPTOGRAM",
                "RSA_2048", false);

        PaymentCryptographyKey key = createKey("TDES_2KEY", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        PaymentCryptographyKey authority = createAuthority(
                (String) importParameters.get("WrappingKeyCertificate"));

        Map<String, Object> material = new LinkedHashMap<>();
        material.put("WrappingKeyCertificate", importParameters.get("WrappingKeyCertificate"));
        material.put("CertificateAuthorityPublicKeyIdentifier", authority.getKeyId());
        material.put("WrappingSpec", "RSA_OAEP_SHA_256");

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "KeyCryptogram",
                material, "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");
        assertEquals("KEY_CRYPTOGRAM", wrapped.get("WrappedKeyMaterialFormat"));

        Map<String, Object> incoming = new LinkedHashMap<>();
        incoming.put("ImportToken", importParameters.get("ImportToken"));
        incoming.put("WrappedKeyCryptogram", wrapped.get("KeyMaterial"));
        incoming.put("WrappingKeyIdentifier", authority.getKeyId());
        incoming.put("WrappingSpec", "RSA_OAEP_SHA_256");
        incoming.put("KeyAttributes", Map.of(
                "KeyAlgorithm", "TDES_2KEY",
                "KeyClass", "SYMMETRIC_KEY",
                "KeyUsage", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
                "KeyModesOfUse", Map.of("Encrypt", true, "Decrypt", true)));

        PaymentCryptographyKey imported = service.importKey("us-east-1", "KeyCryptogram", incoming, "", true, Map.of());

        assertEquals(key.getKeyMaterialHex(), imported.getKeyMaterialHex());
    }

    /**
     * A key that comes in under a cryptogram says what it is for, so attributes that name
     * no usage are refused rather than made into a key of no purpose.
     */
    @Test
    void aCryptogramWithoutAUsageIsRefused() {
        Map<String, Object> importParameters = service.parametersForImport("KEY_CRYPTOGRAM",
                "RSA_2048", false);

        PaymentCryptographyKey key = createKey("TDES_2KEY", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        PaymentCryptographyKey authority = createAuthority(
                (String) importParameters.get("WrappingKeyCertificate"));

        Map<String, Object> material = new LinkedHashMap<>();
        material.put("WrappingKeyCertificate", importParameters.get("WrappingKeyCertificate"));
        material.put("CertificateAuthorityPublicKeyIdentifier", authority.getKeyId());
        material.put("WrappingSpec", "RSA_OAEP_SHA_256");
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", key.getKeyId(),
                "KeyCryptogram", material, "", "").get("WrappedKey");

        Map<String, Object> incoming = new LinkedHashMap<>();
        incoming.put("ImportToken", importParameters.get("ImportToken"));
        incoming.put("WrappedKeyCryptogram", wrapped.get("KeyMaterial"));
        incoming.put("WrappingKeyIdentifier", authority.getKeyId());
        incoming.put("WrappingSpec", "RSA_OAEP_SHA_256");
        // The attributes name no usage, so the key that comes in says nothing about what
        // it is for.
        incoming.put("KeyAttributes", Map.of(
                "KeyAlgorithm", "TDES_2KEY",
                "KeyClass", "SYMMETRIC_KEY",
                "KeyModesOfUse", Map.of("Encrypt", true, "Decrypt", true)));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "KeyCryptogram", incoming, "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("KeyUsage"), refused.getMessage());
    }

    /**
     * A key that comes in under a public key certificate says what it is for, so attributes
     * that name no usage are refused rather than made into a key of no purpose.
     */
    @Test
    void aPublicKeyWithoutAUsageIsRefused() {
        SecureRandom random = new SecureRandom();
        KeyPair subject = PaymentCryptographyKeyPairs.rsa(2048, random);
        Certificates.Minted certificate = CertificatesTest.mint(subject.getPublic(), "floci root",
                subject.getPrivate(), "floci root");

        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "RSA_2048");
        attributes.put("KeyClass", "PUBLIC_KEY");
        attributes.put("KeyModesOfUse", Map.of("Verify", Boolean.TRUE));
        // The attributes name no usage, so the key that comes in says nothing about what it
        // is for.

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "RootCertificatePublicKey",
                        Map.of("PublicKeyCertificate", certificate.pem(),
                                "KeyAttributes", attributes),
                        "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("KeyUsage"), refused.getMessage());
    }



    @Test
    void aKeyLeavesUnderAKeyTheTwoPartiesAgreed() {
        // The two parties agree a key with ECDH, and the key leaves in a block under it.
        Exchange exchange = agreedExchange();

        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", exchange.material(), "", "").get("WrappedKey");

        assertEquals("TR31_KEY_BLOCK", wrapped.get("WrappedKeyMaterialFormat"));

        // The two parties agree the key again, so the block opens under it.
        Map<String, Object> incoming = new LinkedHashMap<>(exchange.material());
        incoming.put("WrappedKeyBlock", wrapped.get("KeyMaterial"));
        PaymentCryptographyKey imported = service.importKey("us-east-1",
                "DiffieHellmanTr31KeyBlock", incoming, "", true, Map.of());

        assertEquals(exchange.key().getKeyMaterialHex(), imported.getKeyMaterialHex());
        assertEquals(exchange.key().getKeyUsage(), imported.getKeyUsage());
    }


    @Test
    void aKeyIsTranslatedFromAKeyTheTwoPartiesAgreedToAnotherKey() {
        // The key comes under a key the two parties agreed with ECDH, and it goes out under
        // the key the request names.
        Exchange exchange = agreedExchange();

        // The key that leaves under the agreed key.
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", exchange.material(), "", "").get("WrappedKey");

        // The key it is translated under.
        PaymentCryptographyKey outgoing = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");

        Map<?, ?> translated = (Map<?, ?>) service.translateKeyMaterial("us-east-1",
                translateRequest(exchange.material(), (String) wrapped.get("KeyMaterial"), outgoing.getKeyId()))
                .get("WrappedKey");

        assertEquals("TR31_KEY_BLOCK", translated.get("WrappedKeyMaterialFormat"));
        // The block that goes out opens under the key the request named, and it holds the key
        // that came in.
        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", outgoing.getKeyId(),
                        "WrappedKeyBlock", translated.get("WrappedKeyMaterial")),
                "", true, Map.of());
        assertEquals(exchange.key().getKeyMaterialHex(), imported.getKeyMaterialHex());
        assertEquals(exchange.key().getKeyUsage(), imported.getKeyUsage());
    }

    @Test
    void aTranslatedBlockCarriesTheVersionAndTheOptionalBlocksOfTheBlockThatCameIn() {
        // The block that came in is authenticated with its header and its optional blocks,
        // so the block that goes out carries the same ones.
        Exchange exchange = agreedExchange();
        Map<String, Object> material = new LinkedHashMap<>(exchange.material());
        material.put("KeyBlockHeaders", Map.of(
                "KeyVersion", "01",
                "KeyExportability", "EXPORTABLE",
                "OptionalBlocks", Map.of("AB", "0011")));
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", material, "", "").get("WrappedKey");

        PaymentCryptographyKey outgoing = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");
        Map<?, ?> translated = (Map<?, ?>) service.translateKeyMaterial("us-east-1",
                translateRequest(exchange.material(), (String) wrapped.get("KeyMaterial"), outgoing.getKeyId()))
                .get("WrappedKey");

        String block = (String) translated.get("WrappedKeyMaterial");
        assertEquals("01", block.substring(9, 11), "the version of the key");
        assertEquals("AB", block.substring(16, 18), "the optional block's identifier");
        assertEquals("08", block.substring(18, 20), "the optional block's length");
    }

    @Test
    void aKeyThatMayNotLeaveIsNotTranslatedOut() {
        // The block that comes in says the key in it may not leave the service, and the
        // block that goes out is handed to the caller, so the key may not be translated
        // out of it.
        Exchange exchange = agreedExchange();
        Map<String, Object> material = new LinkedHashMap<>(exchange.material());
        material.put("KeyBlockHeaders", Map.of("KeyExportability", "NON_EXPORTABLE"));
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", material, "", "").get("WrappedKey");
        PaymentCryptographyKey outgoing = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.translateKeyMaterial("us-east-1", translateRequest(
                        exchange.material(), (String) wrapped.get("KeyMaterial"), outgoing.getKeyId())));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("may not leave the service"), refused.getMessage());
    }

    @Test
    void aKeyIsNotTranslatedUnderAKeyWeakerThanIt() {
        // The wrapping key has to be at least as strong as the key it protects, the rule
        // the export and the import enforce.
        Exchange exchange = agreedExchange("ECC_NIST_P521");
        Map<String, Object> material = new LinkedHashMap<>(exchange.material());
        material.put("DeriveKeyAlgorithm", "AES_256");
        PaymentCryptographyKey key = createKey("AES_256", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", key.getKeyId(),
                "DiffieHellmanTr31KeyBlock", material, "", "").get("WrappedKey");
        PaymentCryptographyKey outgoing = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.translateKeyMaterial("us-east-1", translateRequest(
                        material, (String) wrapped.get("KeyMaterial"), outgoing.getKeyId())));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("at least as strong"), refused.getMessage());
    }

    @Test
    void aKeyIsNotTranslatedUnderAnAgreementWeakerThanIt() throws Exception {
        // The agreed key opens the block that comes in, so it has to be as strong as the
        // key in it, the rule the import enforces.
        Exchange exchange = agreedExchange();
        Map<String, Object> material = sampleAgreement(exchange);
        byte[] derived = sampleDerivedKey(exchange);
        // The block carries an AES-256 key, and the agreement is on a curve that is
        // weaker than it.
        String incoming = PaymentCryptographyTr31.wrap(
                HexFormat.of().parseHex(
                        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"),
                derived, true, "A", "D0", "B", "E");
        PaymentCryptographyKey outgoing = createKey("AES_256", "TR31_K0_KEY_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.translateKeyMaterial("us-east-1",
                        translateRequest(material, incoming, outgoing.getKeyId())));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("at least as strong"), refused.getMessage());
    }

    @Test
    void aKeyWithAUsageItsAlgorithmDoesNotServeIsNotTranslated() throws Exception {
        // The usage binds the key to its purpose: a signature key is an asymmetric one, so an
        // AES key may not carry that usage. The block that came in says it does, and the
        // translation refuses it rather than answering with a block the import would refuse.
        Exchange exchange = agreedExchange("ECC_NIST_P521");
        Map<String, Object> material = sampleAgreement(exchange);
        byte[] derived = sampleDerivedKey(exchange);
        String incoming = PaymentCryptographyTr31.wrap(
                HexFormat.of().parseHex(
                        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"),
                derived, true, "A", "S0", "B", "E");
        PaymentCryptographyKey outgoing = createKey("AES_256", "TR31_K0_KEY_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.translateKeyMaterial("us-east-1",
                        translateRequest(material, incoming, outgoing.getKeyId())));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("may not be made of"), refused.getMessage());
    }

    @Test
    void aKeyIsTranslatedWithTheCheckValueAlgorithmTheRequestNames() {
        // The request may name the check value algorithm, and the one it names for an AES
        // key is the CMAC.
        Exchange exchange = agreedExchange();
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", exchange.material(), "", "").get("WrappedKey");
        PaymentCryptographyKey outgoing = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");
        Map<String, Object> request = translateRequest(exchange.material(),
                (String) wrapped.get("KeyMaterial"), outgoing.getKeyId());
        request.put("KeyCheckValueAlgorithm", "CMAC");

        Map<?, ?> translated = (Map<?, ?>) service.translateKeyMaterial("us-east-1", request)
                .get("WrappedKey");

        assertEquals(cmacKeyCheckValue(exchange.key().getKeyMaterialHex()),
                translated.get("KeyCheckValue"));
    }

    @Test
    void aCheckValueAlgorithmTheKeyDoesNotHaveIsRefused() {
        // The check value of an AES key is a CMAC, so a request that asks for the ANSI
        // X9.24 one asks for a value this service does not compute.
        Exchange exchange = agreedExchange();
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", exchange.material(), "", "").get("WrappedKey");
        PaymentCryptographyKey outgoing = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");
        Map<String, Object> request = translateRequest(exchange.material(),
                (String) wrapped.get("KeyMaterial"), outgoing.getKeyId());
        request.put("KeyCheckValueAlgorithm", "ANSI_X9_24");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.translateKeyMaterial("us-east-1", request));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("check value algorithm"),
                refused.getMessage());
    }

    @Test
    void aCheckValueAlgorithmThatIsNullIsAMemberTheRequestDoesNotCarry() {
        // The request carries the member as a null, which is the member it does not carry,
        // so the key is translated and it is not refused for a check value algorithm named
        // "null".
        Exchange exchange = agreedExchange();
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", exchange.material(), "", "").get("WrappedKey");
        PaymentCryptographyKey outgoing = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");
        ObjectNode request = translateBody(exchange,
                (String) wrapped.get("KeyMaterial"), outgoing);
        request.putNull("KeyCheckValueAlgorithm");

        Map<?, ?> translated = (Map<?, ?>) new PaymentCryptographyCryptoHandler(service)
                .translateKeyMaterial(request, "us-east-1").get("WrappedKey");

        assertEquals("TR31_KEY_BLOCK", translated.get("WrappedKeyMaterialFormat"));
        assertEquals(cmacKeyCheckValue(exchange.key().getKeyMaterialHex()),
                translated.get("KeyCheckValue"));
    }

    @Test
    void aKeyIsTranslatedUnderTheKeyTheSampleDerives() throws Exception {
        // The sample derives the one-time wrapping key with the Concat KDF of NIST SP
        // 800-56A over the shared secret, with SHA-512 and a 32-byte shared information,
        // and the emulator has to derive the same key from the request's parameters. The
        // agreement is on a curve as strong as the key it opens, because the agreed key
        // has to be at least as strong as the key in the block.
        Exchange exchange = agreedExchange("ECC_NIST_P521");
        Map<String, Object> material = sampleAgreement(exchange);
        byte[] derived = sampleDerivedKey(exchange);

        // The block that comes in is under the derived key, as the sample wraps it. The
        // key in it may leave the service, because the translation hands it to the
        // caller.
        String incoming = PaymentCryptographyTr31.wrap(
                HexFormat.of().parseHex(
                        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"),
                derived, true, "A", "D0", "B", "E");

        // The wrapping key has to be at least as strong as the key it carries.
        PaymentCryptographyKey outgoing = createKey("AES_256", "TR31_K0_KEY_ENCRYPTION_KEY");

        Map<?, ?> translated = (Map<?, ?>) service.translateKeyMaterial("us-east-1",
                translateRequest(material, incoming, outgoing.getKeyId())).get("WrappedKey");

        // The block that goes out holds the key that came in, and the check value is the
        // one the sample computes locally.
        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", outgoing.getKeyId(),
                        "WrappedKeyBlock", translated.get("WrappedKeyMaterial")),
                "", true, Map.of());
        assertEquals("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
                imported.getKeyMaterialHex());
        assertEquals(cmacKeyCheckValue(imported.getKeyMaterialHex()), translated.get("KeyCheckValue"));
    }

    /**
     * The request that translates a block that came in under the agreed key.
     *
     * @param material the material of the agreement
     * @param block the block that comes in
     * @param wrappingKeyIdentifier the identifier of the key the block goes out under
     * @return the request
     */
    private static Map<String, Object> translateRequest(Map<String, Object> material, String block,
                                                        String wrappingKeyIdentifier) {
        Map<String, Object> incoming = new LinkedHashMap<>(material);
        incoming.put("WrappedKeyBlock", block);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("IncomingKeyMaterial", Map.of("DiffieHellmanTr31KeyBlock", incoming));
        request.put("OutgoingKeyMaterial", Map.of(
                "Tr31KeyBlock", Map.of("WrappingKeyIdentifier", wrappingKeyIdentifier)));
        return request;
    }

    /**
     * The body of a request that translates a block that came in under the agreed key.
     *
     * <p>The body is the request of {@link #translateRequest}, and the identifiers in it are
     * the ARNs the model asks for, so the request is the one the data plane would read.
     * The request names no check value algorithm.
     *
     * @param exchange the exchange the two parties made
     * @param block the block that comes in
     * @param wrappingKey the key the block goes out under
     * @return the body of the request
     */
    private static ObjectNode translateBody(Exchange exchange, String block,
                                            PaymentCryptographyKey wrappingKey) {
        Map<String, Object> material = new LinkedHashMap<>(exchange.material());
        material.put("PrivateKeyIdentifier", exchange.agreement().getArn());
        material.put("CertificateAuthorityPublicKeyIdentifier", exchange.authority().getArn());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        return mapper.valueToTree(translateRequest(material, block, wrappingKey.getArn()));
    }

    /**
     * The material of the sample's agreement: a key derived with the Concat KDF of NIST
     * SP 800-56A.
     *
     * @param exchange the exchange the two parties made
     * @return the material of the agreement
     */
    private static Map<String, Object> sampleAgreement(Exchange exchange) {
        Map<String, Object> material = new LinkedHashMap<>(exchange.material());
        material.put("DeriveKeyAlgorithm", "AES_256");
        material.put("KeyDerivationFunction", "NIST_SP800");
        material.put("KeyDerivationHashAlgorithm", "SHA_512");
        material.put("DerivationData", Map.of("SharedInformation", SAMPLE_SHARED_INFORMATION));
        return material;
    }

    /**
     * The key the sample derives from the secret the two parties made.
     *
     * @param exchange the exchange the two parties made
     * @return the derived key
     */
    private byte[] sampleDerivedKey(Exchange exchange) throws Exception {
        return concatKdf("SHA-512", sharedSecret(exchange),
                HexFormat.of().parseHex(SAMPLE_SHARED_INFORMATION), 32);
    }

    /**
     * The Concat KDF of NIST SP 800-56A, as the standard writes it.
     *
     * <p>The key is the digest of the counter, the secret and the shared information, the
     * counter over the blocks that are needed, so the derivation here does not use the
     * service's own.
     */
    private static byte[] concatKdf(String hash, byte[] secret, byte[] otherInfo, int length)
            throws Exception {
        MessageDigest digest = MessageDigest.getInstance(hash);
        byte[] out = new byte[length];
        int at = 0;
        for (int counter = 1; at < length; counter++) {
            digest.reset();
            // The standard's order: the counter, then the secret, then the shared
            // information.
            digest.update(new byte[] {
                (byte) (counter >>> 24), (byte) (counter >>> 16), (byte) (counter >>> 8),
                (byte) counter});
            digest.update(secret);
            digest.update(otherInfo);
            byte[] block = digest.digest();
            int take = Math.min(block.length, length - at);
            System.arraycopy(block, 0, out, at, take);
            at += take;
        }
        return out;
    }

    /**
     * The check value of a key: the leftmost three bytes of the CMAC of sixteen zero bytes.
     *
     * <p>The sample computes it the same way, so the emulator's answer is held to the
     * sample's.
     */
    private static String cmacKeyCheckValue(String keyHex) {
        CMac mac = new CMac(new AESEngine());
        mac.init(new KeyParameter(HexFormat.of().parseHex(keyHex)));
        // The CMAC of sixteen zero bytes.
        mac.update(new byte[16], 0, 16);
        byte[] value = new byte[16];
        mac.doFinal(value, 0);
        return HexFormat.of().withUpperCase().formatHex(value).substring(0, 6);
    }


    /** The secret the two parties made, from the service's key and the counterparty's. */
    private byte[] sharedSecret(Exchange exchange) throws Exception {
        PaymentCryptographyKey agreement = service.findKey("us-east-1",
                (String) exchange.material().get("PrivateKeyIdentifier"));
        PrivateKey privateKey = PaymentCryptographyKeyExchange.privateKeyOf(agreement);
        X509Certificate certificate = Certificates.parseCertificate(
                (String) exchange.material().get("PublicKeyCertificate"));
        return Ecdh.agree((ECPrivateKey) privateKey, (ECPublicKey) certificate.getPublicKey());
    }

    @Test
    void aKeyLeavesUnderAKeyTheTwoPartiesAgreedCarriesTheHeadersTheRequestNames() {
        // The block headers the request names travel with the block under the agreed key,
        // the same as they do under a key the service holds.
        Exchange exchange = agreedExchange();
        Map<String, Object> material = new LinkedHashMap<>(exchange.material());
        material.put("KeyBlockHeaders", Map.of(
                "KeyExportability", "NON_EXPORTABLE",
                "KeyVersion", "01",
                "OptionalBlocks", Map.of("AB", "0011")));

        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", exchange.key().getKeyId(),
                "DiffieHellmanTr31KeyBlock", material, "", "").get("WrappedKey");
        String block = (String) wrapped.get("KeyMaterial");

        // The header carries the version and the exportability the request asked for, and
        // the optional block sits between the header and the cipher text.
        assertEquals("01", block.substring(9, 11), "the version of the key");
        assertEquals("N", block.substring(11, 12), "the exportability of the key");
        assertEquals("AB", block.substring(16, 18), "the optional block's identifier");
        assertEquals("08", block.substring(18, 20), "the optional block's length");
    }

    @Test
    void aCounterpartyCertificateTheAuthorityDidNotSignIsRefused() {
        SecureRandom random = new SecureRandom();
        KeyPair authority = PaymentCryptographyKeyPairs.rsa(2048, random);
        KeyPair other = PaymentCryptographyKeyPairs.rsa(2048, random);
        KeyPair counterparty = PaymentCryptographyKeyPairs.ec(
                PaymentCryptographyKeyAlgorithm.ECC_NIST_P256, random);
        Certificates.Minted authorityCertificate = CertificatesTest.mint(authority.getPublic(),
                "floci key-exchange CA", authority.getPrivate(), "floci key-exchange CA");
        // Signed by somebody else, so the authority cannot vouch for it.
        Certificates.Minted counterpartyCertificate = CertificatesTest.mint(counterparty.getPublic(),
                "floci counterparty", other.getPrivate(), "floci somebody else");
        Exchange exchange = agreedExchange(authorityCertificate, counterpartyCertificate,
                "ECC_NIST_P256");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", exchange.key().getKeyId(),
                        "DiffieHellmanTr31KeyBlock", exchange.material(), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("not signed by the certificate authority"),
                refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInitialKeyLeavesInsteadOfTheBaseKey(boolean baseMayLeave) {
        // The initial key of the DUKPT derivation is derived from the base
        // derivation key, and it is the derived key that leaves. The base key may not
        // leave itself and still derive that initial key, which the export guide says
        // the standards allow.
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "TDES_2KEY");
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", "TR31_B0_BASE_DERIVATION_KEY");
        PaymentCryptographyKey base = service.createKey("us-east-1", attributes,
                Map.of("DeriveKey", Boolean.TRUE), baseMayLeave, true, Map.of());

        Map<String, Object> answer = service.exportKey("us-east-1", base.getKeyId(), "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId()), "12345678900000000001", "");

        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");
        String block = (String) wrapped.get("KeyMaterial");
        // The header names the derived key: an initial derivation key of Triple DES, which
        // the receiver may derive with and may export, but not as a plain working key.
        assertEquals("B1", block.substring(5, 7), "the usage of the derived key");
        assertEquals("T", block.substring(7, 8), "the algorithm of the derived key");
        assertEquals("X", block.substring(8, 9), "the derived key is a derivable one");
        assertEquals("S", block.substring(11, 12), "the derived key is a sensitive one");
        // And the check value is the derived key's, not the base key's.
        assertNotEquals(base.getKeyCheckValue(), wrapped.get("KeyCheckValue"));
    }

    @Test
    void anInitialKeyCannotBeDerivedFromAnotherKey() {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "TDES_2KEY");
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", "TR31_P0_PIN_ENCRYPTION_KEY");
        PaymentCryptographyKey key = service.createKey("us-east-1", attributes,
                Map.of("Encrypt", Boolean.TRUE, "Decrypt", Boolean.TRUE), true, true, Map.of());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                        Map.of("WrappingKeyIdentifier", protection.getKeyId()),
                        "12345678900000000001", ""));

        assertEquals("ValidationException", refused.getErrorCode());
    }


    @Test
    void anImportTokenWorksForEveryImportUntilItExpires() {
        // A caller that asks for the parameters once may import several keys under them.
        Map<String, Object> parameters = service.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", false);
        String token = (String) parameters.get("ImportToken");
        // The cryptogram is built under the wrapping key the parameters carry, so it opens.
        X509Certificate certificate =
                Certificates.parseCertificate((String) parameters.get("WrappingKeyCertificate"));
        String cryptogram = HexFormat.of().withUpperCase().formatHex(RsaOaep.encrypt(
                certificate.getPublicKey(),
                HexFormat.of().parseHex("00112233445566778899AABBCCDDEEFF"), "SHA-256"));

        for (int i = 0; i < 2; i++) {
            PaymentCryptographyKey imported = service.importKey("us-east-1", "KeyCryptogram",
                    Map.of("ImportToken", token,
                            "WrappedKeyCryptogram", cryptogram,
                            "KeyAttributes", Map.of("KeyAlgorithm", "AES_128",
                                    "KeyClass", "SYMMETRIC_KEY",
                                    "KeyUsage", "TR31_K1_KEY_BLOCK_PROTECTION_KEY",
                                    "KeyModesOfUse", Map.of("Wrap", true, "Unwrap", true))), "", true, Map.of());
            assertNotNull(imported, "the second import was refused");
        }
    }



    @Test
    void theExpiredTokensAreSwept() {
        // A token that was issued and never quoted again would otherwise stay for the life
        // of the process, and it holds a private key. The clock moves past the token's life,
        // so the token is expired and the next issue sweeps it.
        ManualClock clock = new ManualClock(Instant.parse("2026-01-01T00:00:00Z"));
        PaymentCryptographyService timed = new PaymentCryptographyService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"),
                new SecureRandom(),
                new PaymentCryptographyRequestContext(),
                new CertificateGenerator(),
                clock);
        timed.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", false);
        clock.advance(Duration.ofDays(31));
        timed.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", false);

        assertEquals(1, timed.issuedTokenCount(),
                "the token that expired was not swept");
    }

    @Test
    void thePrivateKeyIsNotWrittenToTheStore() throws Exception {
        // The store is a file in the working directory, and a private key in clear in it is
        // a secret on disk.
        PaymentCryptographyKey pair = createKeyPair("RSA_2048");

        String written = JacksonConfig.jsonMapper().writeValueAsString(pair);

        assertFalse(written.contains(pair.getKeyPrivateKeyBase64()),
                "the private key was written to the store");
        assertFalse(written.contains("keyPrivateKeyBase64"),
                "the private key was written to the store");
    }

    @Test
    void aKeyPairHasACertificate() {
        PaymentCryptographyKey key = createKeyPair("RSA_2048");

        Map<String, Object> answer = service.publicKeyCertificate(key);

        String certificate = (String) answer.get("KeyCertificate");
        assertNotNull(certificate);
        assertNotNull(Certificates.parseCertificate(certificate));
    }

    @Test
    void aReplicatedKeyPairKeepsItsHalves() {
        // A replica is the same key in another region, so it has to hold the halves the
        // primary holds. A replica without them is a record of a key that has none.
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "RSA_2048");
        attributes.put("KeyClass", "ASYMMETRIC_KEY_PAIR");
        attributes.put("KeyUsage", "TR31_S0_ASYMMETRIC_KEY_FOR_DIGITAL_SIGNATURE");
        PaymentCryptographyKey pair = service.createKey("us-east-1", attributes,
                Map.of("Sign", Boolean.TRUE), true, true, Map.of(), List.of("us-west-2"));

        PaymentCryptographyKey replica = service.findKey("us-west-2", pair.getKeyId());

        assertNotNull(replica, "the key was not replicated");
        assertEquals(pair.getKeyPublicKeyBase64(), replica.getKeyPublicKeyBase64());
        assertEquals(pair.getKeyPrivateKeyBase64(), replica.getKeyPrivateKeyBase64());
    }

    @Test
    void aFormTheServiceDoesNotKnowIsRefused() {
        PaymentCryptographyKey key = createKey("AES_256", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Nonsense", Map.of(), "", ""));
        assertEquals("ValidationException", refused.getErrorCode());
    }
    /**
     * The exchange a TR-34 block goes through.
     *
     * <p>The parameters, the two authorities and the material of the export and of the
     * import are built here, so that a change to the TR-34 request is made in one place
     * and not in every test that makes a block.
     *
     * @param wrappingAlgorithm the algorithm of the receiver's key
     */
    private Tr34Exchange tr34Exchange(String wrappingAlgorithm) {
        Map<String, Object> exportParameters = service.parametersForExport("TR34_KEY_BLOCK",
                "RSA_2048", false);
        Map<String, Object> importParameters = service.parametersForImport("TR34_KEY_BLOCK",
                wrappingAlgorithm, false);
        // The receiver's authority vouches for the certificate the key is wrapped under; the
        // sender's authority vouches for the certificate the block was signed with.
        PaymentCryptographyKey receiver = createAuthority(
                (String) importParameters.get("WrappingKeyCertificate"));
        PaymentCryptographyKey sender = createAuthority(
                (String) exportParameters.get("SigningKeyCertificate"));

        Map<String, Object> exportMaterial = new LinkedHashMap<>();
        exportMaterial.put("ExportToken", exportParameters.get("ExportToken"));
        exportMaterial.put("WrappingKeyCertificate", importParameters.get("WrappingKeyCertificate"));
        exportMaterial.put("CertificateAuthorityPublicKeyIdentifier", receiver.getKeyId());
        exportMaterial.put("KeyBlockFormat", "X9_TR34_2012");
        exportMaterial.put("RandomNonce", "A1B2C3D4E5F60718");

        return new Tr34Exchange(exportParameters, importParameters, exportMaterial, receiver, sender);
    }

    /** The exchange a TR-34 block goes through, under the receiver's RSA-2048 key. */
    private Tr34Exchange tr34Exchange() {
        return tr34Exchange("RSA_2048");
    }

    /** The parameters, the authorities and the material of a TR-34 exchange. */
    private record Tr34Exchange(Map<String, Object> exportParameters,
                        Map<String, Object> importParameters,
                        Map<String, Object> exportMaterial,
                        PaymentCryptographyKey receiver,
                        PaymentCryptographyKey sender) {

        /** The material of a TR-34 import, for the block an export made. */
        Map<String, Object> importMaterial(String block) {
            Map<String, Object> incoming = new LinkedHashMap<>();
            incoming.put("ImportToken", importParameters.get("ImportToken"));
            incoming.put("SigningKeyCertificate", exportParameters.get("SigningKeyCertificate"));
            incoming.put("WrappedKeyBlock", block);
            incoming.put("CertificateAuthorityPublicKeyIdentifier", sender.getKeyId());
            incoming.put("KeyBlockFormat", "X9_TR34_2012");
            incoming.put("RandomNonce", "A1B2C3D4E5F60718");
            return incoming;
        }
    }

    @Test
    void aKeyThatLeavesUnderACertificateComesBack() {
        // The service that exports mints the parameters; the service that imports holds the
        // token that names the key the block is wrapped under.
        Tr34Exchange exchange = tr34Exchange();
        PaymentCryptographyKey key = createKey("TDES_2KEY",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");
        assertEquals("TR34_KEY_BLOCK", wrapped.get("WrappedKeyMaterialFormat"));

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr34KeyBlock",
                exchange.importMaterial((String) wrapped.get("KeyMaterial")), "", true, Map.of());

        assertEquals(key.getKeyMaterialHex(), imported.getKeyMaterialHex());
        assertEquals(key.getKeyUsage(), imported.getKeyUsage());
    }

    @Test
    void theTr34HeaderCarriesTheExportabilityTheRequestNames() throws Exception {
        // The request may narrow the exportability of the key, and the block carries the
        // narrowed one, so the key that comes back is one that may not leave again.
        Tr34Exchange exchange = tr34Exchange();
        PaymentCryptographyKey key = createKey("TDES_2KEY",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        exchange.exportMaterial().put("KeyBlockHeaders", Map.of("KeyExportability", "NON_EXPORTABLE"));

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr34KeyBlock",
                exchange.importMaterial((String) wrapped.get("KeyMaterial")), "", true, Map.of());

        assertFalse(imported.isExportable(),
                "the key came back exportable although the request narrowed it");
    }

    @Test
    void aTr34ExportCarriesTheOptionalBlocks() throws Exception {
        // The header of a TR-34 block carries the optional blocks the request names, the
        // way the header of a TR-31 block does, and the padding block that keeps the
        // header a whole number of cipher blocks is the last of them.
        Tr34Exchange exchange = tr34Exchange("RSA_3072");
        PaymentCryptographyKey key = createKey("AES_128",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        exchange.exportMaterial().put("KeyBlockHeaders",
                Map.of("OptionalBlocks", Map.of("AB", "0011")));

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        // The header travels in the clear, so it can be read without opening the block.
        String header = PaymentCryptographyTr34RoundTripTest.clearHeader(
                HexFormat.of().parseHex((String) wrapped.get("KeyMaterial")));
        // The version has no meaning in a TR-34 block, and the reference writes the same
        // one every time.
        assertEquals("D", header.substring(0, 1), "the version of the header");
        // The header says how many optional blocks there are, and the padding block is one
        // of them.
        assertEquals("02", header.substring(12, 14), "the number of optional blocks");
        assertTrue(header.endsWith("AB080011PB080000"), "the optional blocks are not in the header");

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr34KeyBlock",
                exchange.importMaterial((String) wrapped.get("KeyMaterial")), "", true, Map.of());

        assertEquals(key.getKeyMaterialHex(), imported.getKeyMaterialHex());
    }

    @Test
    void aTr34BlockWithoutANonceComesBack() {
        // The nonce is optional in the model, so a block the service made without one
        // comes back without one.
        Tr34Exchange exchange = tr34Exchange();
        PaymentCryptographyKey key = createKey("TDES_2KEY",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        exchange.exportMaterial().remove("RandomNonce");

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        Map<String, Object> incoming = exchange.importMaterial((String) wrapped.get("KeyMaterial"));
        incoming.remove("RandomNonce");

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr34KeyBlock", incoming,
                "", true, Map.of());

        assertEquals(key.getKeyMaterialHex(), imported.getKeyMaterialHex());
    }

    @Test
    void aTr34BlockWithANonceDoesNotComeBackWithoutIt() {
        // The nonce binds the block to the exchange, so a request that names none expects
        // a block that carries none, and a block that carries one is refused.
        Tr34Exchange exchange = tr34Exchange();
        PaymentCryptographyKey key = createKey("TDES_2KEY",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        Map<String, Object> incoming = exchange.importMaterial((String) wrapped.get("KeyMaterial"));
        incoming.remove("RandomNonce");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr34KeyBlock", incoming, "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aTr34ImportWithoutAnImportTokenIsRefused() {
        // The service imports a block under the token the import parameters issued, so a
        // request that names none is refused with the reason, not with a key that is not
        // found.
        Tr34Exchange exchange = tr34Exchange();
        PaymentCryptographyKey key = createKey("TDES_2KEY",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        Map<String, Object> incoming = exchange.importMaterial((String) wrapped.get("KeyMaterial"));
        incoming.remove("ImportToken");
        incoming.put("WrappingKeyIdentifier", exchange.receiver().getKeyId());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr34KeyBlock", incoming, "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("import token"), refused.getMessage());
    }

    @Test
    void aTr34ExportWithoutAnExportTokenIsRefused() {
        // The service signs the block with the key the export parameters issued, so a
        // request that names no token is refused with the reason, not with a key that is
        // not found.
        Tr34Exchange exchange = tr34Exchange();
        PaymentCryptographyKey key = createKey("TDES_2KEY",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        exchange.exportMaterial().remove("ExportToken");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                        exchange.exportMaterial(), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("export token"), refused.getMessage());
    }

    @Test
    void theImportParametersRefusalNamesEveryTypeItTakes() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.parametersForImport("TR31_KEY_BLOCK", "RSA_2048", false));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("KEY_CRYPTOGRAM, TR34_KEY_BLOCK"),
                refused.getMessage());
    }

    @Test
    void aTr34BlockWithAnUnknownExportabilityIsRefused() throws Exception {
        // A caller that signs its own block can put an exportability the service does not
        // read into the header, and the service refuses it rather than taking it for an
        // exportable one.
        Tr34Exchange exchange = tr34Exchange();
        Crafted crafted = craftedBlock(exchange, "B9999D0ATB00X0000",
                HexFormat.of().parseHex("000102030405060708090A0B0C0D0E0F"), false);

        Map<String, Object> incoming = exchange.importMaterial(crafted.block());
        incoming.put("SigningKeyCertificate", crafted.signingCertificate());
        incoming.put("CertificateAuthorityPublicKeyIdentifier", crafted.authority().getKeyId());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr34KeyBlock", incoming, "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("exportability"), refused.getMessage());
    }

    @Test
    void aTr34BlockUnderATooWeakTokenIsRefused() throws Exception {
        // The import token's own key protects the key that comes in, so a key stronger
        // than the token may not come in under it.
        Tr34Exchange exchange = tr34Exchange();
        Crafted crafted = craftedBlock(exchange, "D9999D0AB00E0000",
                HexFormat.of().parseHex("000102030405060708090A0B0C0D0E0F"
                        + "101112131415161718191A1B1C1D1E1F"), true);

        Map<String, Object> incoming = exchange.importMaterial(crafted.block());
        incoming.put("SigningKeyCertificate", crafted.signingCertificate());
        incoming.put("CertificateAuthorityPublicKeyIdentifier", crafted.authority().getKeyId());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr34KeyBlock", incoming, "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void anAesKeyLeavesUnderATr34BlockUnderItsOwnCipher() {
        // The key block is enciphered with the cipher the key needs, so an AES key is not
        // protected by something weaker than itself. An AES-128 key needs a receiver whose
        // certificate is RSA-3072 or RSA-4096.
        Tr34Exchange exchange = tr34Exchange("RSA_3072");
        PaymentCryptographyKey key = createKey("AES_128",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");
        // The content encryption is the AES one, and not the Triple DES one.
        assertTrue(((String) wrapped.get("KeyMaterial")).contains("608648016503040102"),
                "the block does not name the AES content encryption");

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr34KeyBlock",
                exchange.importMaterial((String) wrapped.get("KeyMaterial")), "", true, Map.of());

        assertEquals(key.getKeyMaterialHex(), imported.getKeyMaterialHex());
    }

    /** A block the test builds itself, and the authority that vouches for its signature. */
    private record Crafted(String block, PaymentCryptographyKey authority,
                           String signingCertificate) {
    }

    /**
     * A TR-34 block the test builds and signs itself.
     *
     * <p>The service signs the blocks it makes, so a block that carries something the
     * service would never write is put to it by a caller that signs its own.
     *
     * @param importParameters the import parameters, whose certificate the block is wrapped under
     * @param header the TR-31 header the block carries
     * @param clearKey the key the block carries
     * @param aes whether the key is an AES one
     * @return the block, the authority that vouches for its signature and the certificate
     */
    /**
     * A TR-34 block the test builds and signs itself.
     *
     * <p>The service signs the blocks it makes, so a block that carries something the
     * service would never write is put to it by a caller that signs its own.
     *
     * @param exchange the exchange the block travels through
     * @param header the TR-31 header the block carries
     * @param clearKey the key the block carries
     * @param aes whether the key is an AES one
     * @return the block, the authority that vouches for its signature and the certificate
     */
    private Crafted craftedBlock(Tr34Exchange exchange, String header, byte[] clearKey,
                                 boolean aes) throws Exception {
        SecureRandom random = new SecureRandom();
        KeyPair signer = PaymentCryptographyKeyPairs.rsa(2048, random);
        Certificates.Minted certificate = CertificatesTest.mint(signer.getPublic(), "floci sender",
                signer.getPrivate(), "floci sender");
        PaymentCryptographyKey authority = createAuthority(certificate.pem());
        X509Certificate wrapping = Certificates.parseCertificate(
                (String) exchange.importParameters().get("WrappingKeyCertificate"));
        byte[] block = Tr34.build(clearKey, header,
                HexFormat.of().parseHex("A1B2C3D4E5F60718"), signer.getPrivate(),
                wrapping.getPublicKey(), null, certificate.der(), aes);
        return new Crafted(HexFormat.of().withUpperCase().formatHex(block), authority,
                certificate.pem());
    }

    @Test
    void aBlockThatWasSignedByAnotherAuthorityDoesNotOpen() {
        Tr34Exchange exchange = tr34Exchange();
        PaymentCryptographyKey key = createKey("TDES_2KEY",
                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        // Another authority signs it, so the signature does not verify against this one.
        SecureRandom random = new SecureRandom();
        KeyPair other = PaymentCryptographyKeyPairs.rsa(2048, random);
        Certificates.Minted otherCertificate = CertificatesTest.mint(other.getPublic(),
                "floci other", other.getPrivate(), "floci other");

        Map<String, Object> incoming = exchange.importMaterial((String) wrapped.get("KeyMaterial"));
        incoming.put("SigningKeyCertificate", otherCertificate.pem());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr34KeyBlock", incoming, "", true, Map.of()));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    /**
     * The wrapped key an AS2805 export answers with.
     *
     * @param key the key that leaves
     * @param kek the key the cryptogram is wrapped under
     * @param variant the variant the key is bound to
     * @return the wrapped key
     */
    private Map<?, ?> as2805Export(PaymentCryptographyKey key, PaymentCryptographyKey kek,
                                   String variant) {
        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(),
                "As2805KeyCryptogram", Map.of(
                        "As2805KeyVariant", variant,
                        "WrappingKeyIdentifier", kek.getKeyId()), "", "");
        return (Map<?, ?>) answer.get("WrappedKey");
    }

    /**
     * The material of an AS2805 import.
     *
     * @param variant the variant the cryptogram is bound to
     * @param wrappingKeyId the key the cryptogram is wrapped under
     * @param cryptogram the cryptogram that comes in
     * @param algorithm the algorithm of the key that comes in
     * @param usage the usage of the key that comes in
     * @return the material
     */
    private static Map<String, Object> as2805Import(String variant, String wrappingKeyId,
                                                    String cryptogram, String algorithm, String usage) {
        Map<String, Object> incoming = new LinkedHashMap<>();
        incoming.put("As2805KeyVariant", variant);
        incoming.put("WrappingKeyIdentifier", wrappingKeyId);
        incoming.put("WrappedKeyCryptogram", cryptogram);
        incoming.put("KeyAlgorithm", algorithm);
        incoming.put("KeyAttributes", Map.of(
                "KeyAlgorithm", algorithm,
                "KeyClass", "SYMMETRIC_KEY",
                "KeyUsage", usage,
                "KeyModesOfUse", Map.of("Encrypt", true, "Decrypt", true)));
        incoming.put("Exportable", true);
        return incoming;
    }

    @Test
    void aKeyThatLeavesUnderAnAs2805CryptogramComesBack() {
        PaymentCryptographyKey kek = createKey("TDES_3KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");

        Map<?, ?> wrapped = as2805Export(key, kek, PIN_VARIANT);
        assertEquals("KEY_CRYPTOGRAM", wrapped.get("WrappedKeyMaterialFormat"));

        PaymentCryptographyKey imported = service.importKey("us-east-1", "As2805KeyCryptogram",
                as2805Import(PIN_VARIANT, kek.getKeyId(), (String) wrapped.get("KeyMaterial"),
                        "TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY"), "", true, Map.of());

        assertEquals(key.getKeyMaterialHex(), imported.getKeyMaterialHex());
        assertEquals("TR31_P0_PIN_ENCRYPTION_KEY", imported.getKeyUsage());
    }

    @Test
    void aCryptogramThatWasChangedDoesNotOpen() {
        // The cryptogram carries a tag over the whole of it, so a cryptogram that was
        // changed does not open at all, and not under a key that is wrong but plausible.
        PaymentCryptographyKey kek = createKey("TDES_3KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");

        String cryptogram = (String) as2805Export(key, kek, PIN_VARIANT).get("KeyMaterial");
        // The character is inside the ciphertext, which is where the key it carries is.
        String changed = changed(cryptogram, 50);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "As2805KeyCryptogram",
                        as2805Import(PIN_VARIANT, kek.getKeyId(), changed, "TDES_3KEY",
                                "TR31_P0_PIN_ENCRYPTION_KEY"), "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aCryptogramUnderAKeyWhoseMaterialIsNotHeldIsRefused() {
        // The material of a key is held while the emulator runs and is not written to the
        // store, so a key read back after a restart has none, and the export says so
        // rather than failing on the missing value.
        PaymentCryptographyKey kek = createKey("TDES_3KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");
        kek.setKeyMaterialHex(null);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "As2805KeyCryptogram",
                        Map.of(
                                "As2805KeyVariant", PIN_VARIANT,
                                "WrappingKeyIdentifier", kek.getKeyId()), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("material"), refused.getMessage());
    }

    /**
     * The cryptogram with one of its characters changed.
     *
     * @param cryptogram the cryptogram, in hexadecimal
     * @param at the character that is changed, counting from the front
     * @return the changed cryptogram
     */
    private static String changed(String cryptogram, int at) {
        char[] characters = cryptogram.toCharArray();
        characters[at] = characters[at] == 'A' ? 'B' : 'A';
        return new String(characters);
    }

    @Test
    void aCryptogramUnderAVariantTheServiceDoesNotServeIsRefused() {
        // The model's union names four variants, and the service serves every one of them,
        // so a variant outside the four names no variant at all.
        PaymentCryptographyKey kek = createKey("TDES_3KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "As2805KeyCryptogram",
                        Map.of(
                                "As2805KeyVariant", "TERMINAL_MINOR_KEY_VARIANT_01",
                                "WrappingKeyIdentifier", kek.getKeyId()), "", ""));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aCryptogramThatIsWrappedUnderTheWrongVariantDoesNotOpen() {
        PaymentCryptographyKey kek = createKey("TDES_3KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");

        String cryptogram = (String) as2805Export(key, kek, PIN_VARIANT).get("KeyMaterial");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "As2805KeyCryptogram",
                        as2805Import(DATA_VARIANT, kek.getKeyId(), cryptogram, "TDES_3KEY",
                                "TR31_P0_PIN_ENCRYPTION_KEY"), "", true, Map.of()));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RSA_3072", "RSA_4096", "ECC_NIST_P256", "ECC_NIST_P384", "ECC_NIST_P521"})
    void anExportSigningKeyThatIsNotRsa2048IsRefused(String algorithm) {
        // The block is signed with the key the export parameters issue, and the block's
        // signature is an RSA one, so a signing key that is not an RSA_2048 one cannot
        // sign it.
        AwsException refused = assertThrows(AwsException.class,
                () -> service.parametersForExport("TR34_KEY_BLOCK", algorithm, false));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("signed with RSA_2048"), refused.getMessage());
    }

    @Test
    void aCryptogramUnderAVariantThatIsNotTheKeysPurposeIsRefused() {
        // The variant says what the key is for, so a key exported under another variant
        // would come back with the other variant's usage, and the export would change what
        // the key is for.
        PaymentCryptographyKey kek = createKey("TDES_3KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "As2805KeyCryptogram",
                        Map.of(
                                "As2805KeyVariant", MAJOR_VARIANT,
                                "WrappingKeyIdentifier", kek.getKeyId()), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aCryptogramUnderAWeakerWrappingKeyIsRefused() {
        // The wrapping key has to be at least as strong as the key it protects, the same
        // rule the export enforces, so a cryptogram the export would refuse to write does
        // not open here either.
        // TDES_2KEY is weaker than TDES_3KEY, so a TDES_2KEY wrapping key cannot protect
        // a TDES_3KEY key.
        PaymentCryptographyKey kek = createKey("TDES_2KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        String cryptogram = PaymentCryptographyAs2805Cryptogram.wrap(
                HexFormat.of().parseHex("000102030405060708090A0B0C0D0E0F1011121314151617"),
                0x00, PaymentCryptographyKeyAlgorithm.TDES_3KEY,
                PaymentCryptographyCrypto.fromHex(kek.getKeyMaterialHex()));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "As2805KeyCryptogram",
                        as2805Import(MAJOR_VARIANT, kek.getKeyId(), cryptogram, "TDES_3KEY",
                                "TR31_K0_KEY_ENCRYPTION_KEY"), "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void anExportUnderAnAesWrappingKeyIsRefused() {
        // AS2805's cryptography is all TDES, so a key encryption key that is AES cannot
        // wrap a key cryptogram even though it is a key encryption key.
        PaymentCryptographyKey kek = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "As2805KeyCryptogram",
                        Map.of(
                                "As2805KeyVariant", PIN_VARIANT,
                                "WrappingKeyIdentifier", kek.getKeyId()), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("TDES"), refused.getMessage());
        assertTrue(refused.getMessage().contains("AES_128"), refused.getMessage());
    }

    @Test
    void anImportUnderAnAesWrappingKeyIsRefused() {
        // The export and the import refuse the same wrapping key, so a cryptogram the
        // export would not write does not open here either.
        PaymentCryptographyKey tdesKek = createKey("TDES_3KEY", "TR31_K0_KEY_ENCRYPTION_KEY");
        PaymentCryptographyKey key = createKey("TDES_3KEY", "TR31_P0_PIN_ENCRYPTION_KEY");
        String cryptogram = (String) as2805Export(key, tdesKek, PIN_VARIANT).get("KeyMaterial");
        PaymentCryptographyKey kek = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "As2805KeyCryptogram",
                        as2805Import(PIN_VARIANT, kek.getKeyId(), cryptogram, "TDES_3KEY",
                                "TR31_P0_PIN_ENCRYPTION_KEY"), "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("TDES"), refused.getMessage());
        assertTrue(refused.getMessage().contains("AES_128"), refused.getMessage());
    }

    @Test
    void aTr34BlockThatCarriesNoHeaderIsRefused() throws Exception {
        // A block that is signed correctly but whose key block names no key says nothing
        // about what it carries, so it is refused rather than read.
        Tr34Exchange exchange = tr34Exchange();
        Crafted crafted = craftedBlock(exchange, "",
                HexFormat.of().parseHex("000102030405060708090A0B0C0D0E0F"), false);

        Map<String, Object> incoming = exchange.importMaterial(crafted.block());
        incoming.put("SigningKeyCertificate", crafted.signingCertificate());
        incoming.put("CertificateAuthorityPublicKeyIdentifier", crafted.authority().getKeyId());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr34KeyBlock", incoming, "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void anInitialKeyThatLeavesUnderATr34BlockIsSensitive() throws Exception {
        // The initial key of the DUKPT derivation is sensitive, so the header that names it
        // says so, whichever form the key leaves in.
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "TDES_2KEY");
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", "TR31_B0_BASE_DERIVATION_KEY");
        PaymentCryptographyKey base = service.createKey("us-east-1", attributes,
                Map.of("DeriveKey", Boolean.TRUE), false, true, Map.of());

        Tr34Exchange exchange = tr34Exchange();

        Map<String, Object> answer = service.exportKey("us-east-1", base.getKeyId(), "Tr34KeyBlock",
                exchange.exportMaterial(), "12345678900000000001", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        // The header travels in the clear, so it can be read without opening the block.
        String header = PaymentCryptographyTr34RoundTripTest.clearHeader(
                HexFormat.of().parseHex((String) wrapped.get("KeyMaterial")));

        assertEquals("B1", header.substring(5, 7), "the usage of the derived key");
        assertEquals("S", header.substring(11, 12), "the derived key is a sensitive one");
    }

    @Test
    void anImportTokenIsRefusedForAnotherKindOfMaterial() {
        // A token is issued for one kind of material, so it cannot be spent on another.
        Map<String, Object> parameters = service.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048",
                false);
        String token = (String) parameters.get("ImportToken");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr34KeyBlock", Map.of(
                        "ImportToken", token,
                        "CertificateAuthorityPublicKeyIdentifier", protection.getKeyId(),
                        "KeyBlockFormat", "X9_TR34_2012",
                        "RandomNonce", "0102030405060708",
                        "SigningKeyCertificate", "x",
                        "WrappedKeyBlock", "00"), "", true, Map.of()));

        assertEquals("ResourceNotFoundException", refused.getErrorCode());
    }

    /** A symmetric key of the given algorithm and usage. */
    private PaymentCryptographyKey createKey(String algorithm, String usage) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", algorithm);
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", usage);
        return service.createKey("us-east-1", attributes,
                Map.of("Encrypt", Boolean.TRUE, "Decrypt", Boolean.TRUE), true, true, Map.of());
    }

    /** A key pair of the given algorithm. */
    private PaymentCryptographyKey createKeyPair(String algorithm) {
        return createKeyPair(algorithm, "TR31_S0_ASYMMETRIC_KEY_FOR_DIGITAL_SIGNATURE");
    }

    /** A key pair of the given algorithm, for the given usage. */
    private PaymentCryptographyKey createKeyPair(String algorithm, String usage) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", algorithm);
        attributes.put("KeyClass", "ASYMMETRIC_KEY_PAIR");
        attributes.put("KeyUsage", usage);
        // The modes are the ones the purpose allows: a key agreement key derives, a signing
        // key signs and verifies.
        Map<String, Boolean> modes = "TR31_K3_ASYMMETRIC_KEY_FOR_KEY_AGREEMENT".equals(usage)
                ? Map.of("DeriveKey", true)
                : Map.of("Sign", true, "Verify", true);
        return service.createKey("us-east-1", attributes, modes, true, true, Map.of());
    }

    /**
     * The authority of the exchange: the public half of the certificate the receiver brings.
     *
     * <p>A certificate that the service minted for the import is signed by the key it names,
     * so the key that holds its public half is the authority that can vouch for it.
     */
    private PaymentCryptographyKey createAuthority(String certificate) {
        return createAuthority(certificate, true);
    }

    /** An authority that vouches for a certificate, enabled or not. */
    private PaymentCryptographyKey createAuthority(String certificate, boolean enabled) {
        return service.importKey("us-east-1", "TrustedCertificatePublicKey", Map.of(
                "PublicKeyCertificate", certificate,
                "KeyAttributes", authorityAttributes()), "", enabled, Map.of());
    }

    /** The attributes an authority carries: a public key that may verify. */
    private static Map<String, Object> authorityAttributes() {
        return Map.of(
                "KeyAlgorithm", "RSA_2048",
                "KeyClass", "PUBLIC_KEY",
                "KeyUsage", "TR31_S0_ASYMMETRIC_KEY_FOR_DIGITAL_SIGNATURE",
                "KeyModesOfUse", Map.of("Verify", Boolean.TRUE));
    }

    /**
     * A key exchange under a key the two parties agreed with ECDH, on the curve the
     * cardholder-device flow uses.
     *
     * @return the material of the export, and the key that leaves under it
     */
    private Exchange agreedExchange() {
        return agreedExchange("ECC_NIST_P256");
    }

    /**
     * A key exchange under a key the two parties agreed with ECDH, on the given curve.
     *
     * <p>The authority vouches for the counterparty's certificate, so the helper mints the
     * two certificates and builds the agreement.
     *
     * @param curve the curve the agreement is made on
     * @return the material of the export, and the key that leaves under it
     */
    private Exchange agreedExchange(String curve) {
        SecureRandom random = new SecureRandom();
        KeyPair authority = PaymentCryptographyKeyPairs.rsa(2048, random);
        KeyPair counterparty = PaymentCryptographyKeyPairs.ec(
                PaymentCryptographyKeyAlgorithm.from(curve), random);
        Certificates.Minted authorityCertificate = CertificatesTest.mint(authority.getPublic(),
                "floci key-exchange CA", authority.getPrivate(), "floci key-exchange CA");
        // The counterparty's certificate is signed by the authority, which is what lets the
        // service trust it.
        Certificates.Minted counterpartyCertificate = CertificatesTest.mint(counterparty.getPublic(),
                "floci counterparty", authority.getPrivate(), "floci key-exchange CA");
        return agreedExchange(authorityCertificate, counterpartyCertificate, curve);
    }

    /**
     * A key exchange under a key the two parties agreed with ECDH.
     *
     * <p>The service trusts the certificate the counterparty brings because the authority
     * signed it, so the helper imports the authority, makes the agreement key and builds the
     * material of the export.
     *
     * @param authorityCertificate the certificate of the authority that vouches for the
     *                              counterparty
     * @param counterpartyCertificate the certificate the counterparty brings
     * @param curve the curve the agreement is made on
     * @return the material of the export, and the key that leaves under it
     */
    private Exchange agreedExchange(Certificates.Minted authorityCertificate,
                                    Certificates.Minted counterpartyCertificate, String curve) {
        PaymentCryptographyKey authority = createAuthority(authorityCertificate.pem());
        PaymentCryptographyKey agreement = createKeyPair(curve,
                "TR31_K3_ASYMMETRIC_KEY_FOR_KEY_AGREEMENT");
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("PrivateKeyIdentifier", agreement.getKeyId());
        material.put("CertificateAuthorityPublicKeyIdentifier", authority.getKeyId());
        material.put("PublicKeyCertificate", counterpartyCertificate.pem());
        material.put("DeriveKeyAlgorithm", "AES_128");
        material.put("KeyDerivationFunction", "ANSI_X963");
        material.put("KeyDerivationHashAlgorithm", "SHA_256");
        material.put("DerivationData", Map.of(
                "SharedInformation", "00112233445566778899AABBCCDDEEFF"));
        return new Exchange(material,
                createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY"),
                agreement, authority);
    }

    /**
     * The material of a key exchange, and the key that leaves under it.
     *
     * @param material the material of the agreement
     * @param key the key that leaves under it
     * @param agreement the key the two parties agreed with
     * @param authority the key that vouches for the counterparty's certificate
     */
    private record Exchange(Map<String, Object> material, PaymentCryptographyKey key,
                             PaymentCryptographyKey agreement, PaymentCryptographyKey authority) {
    }


    @Test
    void anAuthorityThatMayNotVerifyIsRefused() {
        // The authority vouches for the other party's certificate, so it has to be allowed to
        // verify.
        SecureRandom random = new SecureRandom();
        KeyPair authority = PaymentCryptographyKeyPairs.rsa(2048, random);
        // The cryptogram is wrapped under the receiver's certificate, and a certificate over
        // a 3072-bit modulus is as strong as the key it wraps.
        KeyPair counterparty = PaymentCryptographyKeyPairs.rsa(3072, random);
        Instant now = Instant.now();
        Certificates.Minted caCertificate = CertificatesTest.mint(authority.getPublic(), "floci CA", authority.getPrivate(), "floci CA");
        Certificates.Minted counterpartyCertificate = CertificatesTest.mint(counterparty.getPublic(), "floci counterparty", authority.getPrivate(), "floci CA");
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "RSA_2048");
        attributes.put("KeyClass", "PUBLIC_KEY");
        attributes.put("KeyUsage", "TR31_S0_ASYMMETRIC_KEY_FOR_DIGITAL_SIGNATURE");
        attributes.put("KeyModesOfUse", Map.of("Encrypt", Boolean.TRUE));
        PaymentCryptographyKey ca = service.importKey("us-east-1", "TrustedCertificatePublicKey",
                Map.of("PublicKeyCertificate", caCertificate.pem(), "KeyAttributes", attributes),
                "", true, Map.of());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", createKey("AES_128",
                        "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY").getKeyId(), "KeyCryptogram",
                        Map.of("WrappingKeyCertificate", counterpartyCertificate.pem(),
                                "CertificateAuthorityPublicKeyIdentifier", ca.getKeyId()), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("Verify"), refused.getMessage());
    }

    @Test
    void anExpiredCertificateIsRefused() {
        SecureRandom random = new SecureRandom();
        KeyPair authority = PaymentCryptographyKeyPairs.rsa(2048, random);
        // The cryptogram is wrapped under the receiver's certificate, and a certificate over
        // a 3072-bit modulus is as strong as the key it wraps.
        KeyPair counterparty = PaymentCryptographyKeyPairs.rsa(3072, random);
        Instant now = Instant.now();
        Certificates.Minted caCertificate = CertificatesTest.mint(authority.getPublic(), "floci CA", authority.getPrivate(), "floci CA");
        // The counterparty's certificate has expired, so it protects nothing.
        Certificates.Minted counterpartyCertificate = CertificatesTest.mint(counterparty.getPublic(),
                "floci counterparty", authority.getPrivate(), "floci CA",
                now.minusSeconds(7200), now.minusSeconds(3600));
        PaymentCryptographyKey ca = createAuthority(caCertificate.pem());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", createKey("AES_128",
                        "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY").getKeyId(), "KeyCryptogram",
                        Map.of("WrappingKeyCertificate", counterpartyCertificate.pem(),
                                "CertificateAuthorityPublicKeyIdentifier", ca.getKeyId()), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("validity window"), refused.getMessage());
    }

    @Test
    void aCertificateThatDoesNotParseIsRefused() {
        // The text is not a certificate, so it is refused rather than stored as one.
        AwsException refused = assertThrows(AwsException.class,
                () -> createAuthority("not a certificate at all"));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("not a certificate"), refused.getMessage());
    }

    @Test
    void aDisabledKeyDoesNotLeave() {
        // A disabled key does no work, so it may not be exported.
        PaymentCryptographyKey key = service.createKey("us-east-1",
                Map.of("KeyAlgorithm", "AES_128", "KeyClass", "SYMMETRIC_KEY",
                        "KeyUsage", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
                        "KeyModesOfUse", Map.of("Encrypt", true, "Decrypt", true)),
                Map.of("Encrypt", true, "Decrypt", true), true, false, Map.of());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                        Map.of("WrappingKeyIdentifier", protection.getKeyId()), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("disabled"), refused.getMessage());
    }

    @Test
    void anImportedKeyGetsEveryModeTheBlockStandsFor() {
        // The mode of use character of the block says what the key may be used for, and
        // both spellings of a direction stand for it. A block that says B gives the key all
        // four of Encrypt, Decrypt, Wrap and Unwrap, whichever use the key has.
        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        String block = blockOf(key);
        assertEquals("B", block.substring(8, 9), "the mode of use of the block");

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId(), "WrappedKeyBlock", block),
                "", true, Map.of());

        Map<String, Boolean> modes = imported.getKeyModesOfUse();
        assertEquals(Boolean.TRUE, modes.get("Encrypt"), "the imported key may encrypt");
        assertEquals(Boolean.TRUE, modes.get("Decrypt"), "the imported key may decrypt");
        assertEquals(Boolean.TRUE, modes.get("Wrap"), "the imported key may wrap");
        assertEquals(Boolean.TRUE, modes.get("Unwrap"), "the imported key may unwrap");
    }

    @Test
    void anExportMayNotGiveAKeyAPermissionItDoesNotHave() {
        // A key that may only encrypt is refused an export that says it may decrypt: the
        // modes of use a request names may only narrow the ones the key has.
        PaymentCryptographyKey key = service.createKey("us-east-1",
                Map.of("KeyAlgorithm", "AES_128", "KeyClass", "SYMMETRIC_KEY",
                        "KeyUsage", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
                        "KeyModesOfUse", Map.of("Encrypt", true)),
                Map.of("Encrypt", true), true, true, Map.of());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                        Map.of("WrappingKeyIdentifier", protection.getKeyId(),
                                "KeyBlockHeaders", Map.of("KeyModesOfUse",
                                        Map.of("Encrypt", true, "Decrypt", true))),
                        "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("Decrypt"), refused.getMessage());
    }

    @Test
    void anExportMayNotLoosenTheExportability() {
        // The exportability says what the receiver may do with the key once it has it, and
        // the model states SENSITIVE as the loosest of the three: it lets the receiver
        // export under a key block, a TR-34 block or a cryptogram, where EXPORTABLE lets it
        // export under a key block or a TR-34 block only. So an exportable key may not
        // leave as SENSITIVE, because that is looser than what the key has.
        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                        Map.of("WrappingKeyIdentifier", protection.getKeyId(),
                                "KeyBlockHeaders", Map.of("KeyExportability", "SENSITIVE")),
                        "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("looser"), refused.getMessage());
    }

    @Test
    void anExportMayTightenTheExportability() {
        // The other way round: the initial key of the DUKPT derivation is sensitive, and
        // EXPORTABLE is stricter than that, so it may leave as one.
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "TDES_2KEY");
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", "TR31_B0_BASE_DERIVATION_KEY");
        PaymentCryptographyKey base = service.createKey("us-east-1", attributes,
                Map.of("DeriveKey", Boolean.TRUE), true, true, Map.of());

        Map<String, Object> answer = service.exportKey("us-east-1", base.getKeyId(), "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId(),
                        "KeyBlockHeaders", Map.of("KeyExportability", "EXPORTABLE")),
                "12345678900000000001", "");
        String block = (String) ((Map<?, ?>) answer.get("WrappedKey")).get("KeyMaterial");

        assertEquals("E", block.substring(11, 12), "the exportability of the derived key");
    }

    @Test
    void aDisabledAuthorityDoesNotVouchForACertificate() {
        // The authority does work when it vouches for a certificate, and a disabled key does
        // no work, so a disabled authority is refused.
        SecureRandom random = new SecureRandom();
        KeyPair authority = PaymentCryptographyKeyPairs.rsa(2048, random);
        KeyPair counterparty = PaymentCryptographyKeyPairs.rsa(2048, random);
        Certificates.Minted caCertificate = CertificatesTest.mint(authority.getPublic(), "floci CA",
                authority.getPrivate(), "floci CA");
        Certificates.Minted counterpartyCertificate = CertificatesTest.mint(counterparty.getPublic(),
                "floci counterparty", authority.getPrivate(), "floci CA");
        PaymentCryptographyKey ca = createAuthority(caCertificate.pem(), false);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "TrustedCertificatePublicKey",
                        Map.of("PublicKeyCertificate", counterpartyCertificate.pem(),
                                "CertificateAuthorityPublicKeyIdentifier", ca.getKeyId(),
                                "KeyAttributes", authorityAttributes()),
                        "", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("disabled"), refused.getMessage());
    }

    @Test
    void anImportedKeySaysItCameFromOutsideTheService() {
        // A key that came in says its origin is EXTERNAL, and a key the service made says
        // it is AWS_PAYMENT_CRYPTOGRAPHY.
        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId(),
                        "WrappedKeyBlock", blockOf(createKey("AES_128",
                                "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY"))),
                "", true, Map.of());

        assertEquals("EXTERNAL", imported.getKeyOrigin(), "the origin of an imported key");
        assertEquals("AWS_PAYMENT_CRYPTOGRAPHY", protection.getKeyOrigin(),
                "the origin of a key the service made");
    }

    @Test
    void aCryptogramCarriesNoCheckValue() {
        // A key block carries the check value of the key it carries, and a cryptogram
        // carries no key block at all, so it carries no check value either.
        SecureRandom random = new SecureRandom();
        KeyPair authority = PaymentCryptographyKeyPairs.rsa(2048, random);
        KeyPair counterparty = PaymentCryptographyKeyPairs.rsa(3072, random);
        Certificates.Minted caCertificate = CertificatesTest.mint(authority.getPublic(), "floci CA",
                authority.getPrivate(), "floci CA");
        Certificates.Minted counterpartyCertificate = CertificatesTest.mint(counterparty.getPublic(),
                "floci counterparty", authority.getPrivate(), "floci CA");
        PaymentCryptographyKey ca = createAuthority(caCertificate.pem());

        Map<String, Object> answer = service.exportKey("us-east-1",
                createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY").getKeyId(),
                "KeyCryptogram",
                Map.of("WrappingKeyCertificate", counterpartyCertificate.pem(),
                        "CertificateAuthorityPublicKeyIdentifier", ca.getKeyId()), "", "");

        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");
        assertEquals("KEY_CRYPTOGRAM", wrapped.get("WrappedKeyMaterialFormat"));
        assertFalse(wrapped.containsKey("KeyCheckValue"), "the cryptogram carries a check value");
        assertFalse(wrapped.containsKey("KeyCheckValueAlgorithm"),
                "the cryptogram carries a check value algorithm");
    }

    /** The key block a key leaves under the protection key of the test. */
    private String blockOf(PaymentCryptographyKey key) {
        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId()), "", "");
        return (String) ((Map<?, ?>) answer.get("WrappedKey")).get("KeyMaterial");
    }

    @Test
    void aDataEncryptionKeyMayNotWrapAnExport() {
        // The wrapping key of a key block is a key encryption key, and a data encryption key
        // is not one.
        PaymentCryptographyKey data = service.createKey("us-east-1",
                Map.of("KeyAlgorithm", "AES_256", "KeyClass", "SYMMETRIC_KEY",
                        "KeyUsage", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
                        "KeyModesOfUse", Map.of("Encrypt", true, "Decrypt", true)),
                Map.of("Encrypt", true, "Decrypt", true), true, true, Map.of());
        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                        Map.of("WrappingKeyIdentifier", data.getKeyId()), "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("not a key encryption key"), refused.getMessage());
    }

    @Test
    void anImportedKeyThatMayNotLeaveStaysThatWay() {
        // The exportability is a member of the form, beside the attributes and not inside
        // them.
        Map<String, Object> importParameters = service.parametersForImport("KEY_CRYPTOGRAM",
                "RSA_2048", false);
        PaymentCryptographyKey key = createKey("TDES_2KEY", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        PaymentCryptographyKey authority = createAuthority(
                (String) importParameters.get("WrappingKeyCertificate"));
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("WrappingKeyCertificate", importParameters.get("WrappingKeyCertificate"));
        material.put("CertificateAuthorityPublicKeyIdentifier", authority.getKeyId());
        material.put("WrappingSpec", "RSA_OAEP_SHA_256");
        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "KeyCryptogram",
                material, "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");

        Map<String, Object> incoming = new LinkedHashMap<>();
        incoming.put("ImportToken", importParameters.get("ImportToken"));
        incoming.put("WrappedKeyCryptogram", wrapped.get("KeyMaterial"));
        incoming.put("WrappingKeyIdentifier", authority.getKeyId());
        incoming.put("WrappingSpec", "RSA_OAEP_SHA_256");
        incoming.put("Exportable", Boolean.FALSE);
        incoming.put("KeyAttributes", Map.of(
                "KeyAlgorithm", "TDES_2KEY",
                "KeyClass", "SYMMETRIC_KEY",
                "KeyUsage", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
                "KeyModesOfUse", Map.of("Encrypt", true, "Decrypt", true)));

        PaymentCryptographyKey imported = service.importKey("us-east-1", "KeyCryptogram", incoming,
                "", true, Map.of());

        assertFalse(imported.isExportable(), "the key was imported as one that may leave");
    }

    @Test
    void aKeyOfAnotherPurposeMayNotAgree() {
        // The key that agrees has to be a key agreement key.
        PaymentCryptographyKey signing = createKeyPair("ECC_NIST_P256");
        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "DiffieHellmanTr31KeyBlock",
                        Map.of("PrivateKeyIdentifier", signing.getKeyId(),
                                "CertificateAuthorityPublicKeyIdentifier", signing.getKeyId(),
                                "PublicKeyCertificate", "not a certificate",
                                "DeriveKeyAlgorithm", "AES_128",
                                "KeyDerivationFunction", "ANSI_X963",
                                "KeyDerivationHashAlgorithm", "SHA_256",
                                "DerivationData", Map.of(
                                        "SharedInformation", "00112233445566778899AABBCCDDEEFF")),
                        "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("key agreement"), refused.getMessage());
    }

    @Test
    void aKeyThatIsNotACurveKeyIsRefused() {
        // An RSA key cannot take part in an agreement, and it is refused rather than read as
        // a curve key.
        PaymentCryptographyKey rsa = createKeyPair("RSA_2048");
        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "DiffieHellmanTr31KeyBlock",
                        Map.of("PrivateKeyIdentifier", rsa.getKeyId(),
                                "CertificateAuthorityPublicKeyIdentifier", rsa.getKeyId(),
                                "PublicKeyCertificate", "not a certificate",
                                "DeriveKeyAlgorithm", "AES_128",
                                "KeyDerivationFunction", "ANSI_X963",
                                "KeyDerivationHashAlgorithm", "SHA_256",
                                "DerivationData", Map.of(
                                        "SharedInformation", "00112233445566778899AABBCCDDEEFF")),
                        "", ""));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void anExportWithAnotherCheckValueAlgorithmIsRefused() {
        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                        Map.of("WrappingKeyIdentifier", protection.getKeyId()), "", "ANSI_X9_24"));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("check value algorithm"), refused.getMessage());
    }

    @Test
    void anImportWithAnotherCheckValueAlgorithmIsRefused() {
        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        Map<String, Object> answer = service.exportKey("us-east-1", key.getKeyId(), "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId()), "", "");
        Map<?, ?> wrapped = (Map<?, ?>) answer.get("WrappedKey");
        String block = (String) wrapped.get("KeyMaterial");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.importKey("us-east-1", "Tr31KeyBlock",
                        Map.of("WrappingKeyIdentifier", protection.getKeyId(),
                                "WrappedKeyBlock", block),
                        "ANSI_X9_24", true, Map.of()));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("check value algorithm"), refused.getMessage());
    }

    @Test
    void theParametersCanBeReused() {
        // A caller that asks for the last parameters gets them, token and certificate alike.
        Map<String, Object> first = service.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", false);
        Map<String, Object> again = service.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", true);
        Map<String, Object> fresh = service.parametersForImport("KEY_CRYPTOGRAM", "RSA_2048", false);

        assertEquals(first.get("ImportToken"), again.get("ImportToken"));
        assertEquals(first.get("WrappingKeyCertificate"), again.get("WrappingKeyCertificate"));
        assertNotEquals(first.get("ImportToken"), fresh.get("ImportToken"));
    }

    @Test
    void theExportParametersOutliveTheirCertificate() {
        // The parameters are good until the certificate they carry is not.
        Map<String, Object> parameters = service.parametersForExport("TR34_KEY_BLOCK", "RSA_2048",
                false);
        String certificate = (String) parameters.get("SigningKeyCertificate");
        long validUntil = ((Number) parameters.get("ParametersValidUntilTimestamp")).longValue();
        X509Certificate parsed = Certificates.parseCertificate(certificate);

        assertTrue(parsed.getNotAfter().toInstant().getEpochSecond() >= validUntil,
                "the certificate expires before the parameters do");
    }

    @Test
    void aSensitiveKeyMayLeaveTheServiceAgain() {
        // The exportability of a block says whether the key that comes in may leave again.
        // A sensitive one may: it is only under a trusted key that it may not be worked with.
        //
        // The block is made here rather than exported, because the service writes the
        // exportability of the block it makes itself: a key it exports is exportable, and
        // the only key it exports as sensitive is the initial DUKPT key, whose usage the
        // model has no name for. A counterparty's block may carry the sensitive one all the
        // same.
        String block = PaymentCryptographyTr31.wrap(
                PaymentCryptographyKeyRules.material(
                        createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY")),
                PaymentCryptographyKeyRules.material(protection),
                true, "A", "D0", "B", "S");

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId(), "WrappedKeyBlock", block),
                "", true, Map.of());

        assertTrue(imported.isExportable(), "the sensitive key may not leave the service again");
    }

    @Test
    void aKeyThatIsNotExportableDoesNotComeBackExportable() {
        // The exportability of a block says whether the key that comes in may leave again.
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("WrappingKeyIdentifier", protection.getKeyId());
        material.put("KeyBlockHeaders", Map.of("KeyExportability", "NON_EXPORTABLE"));

        PaymentCryptographyKey key = createKey("AES_128", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", key.getKeyId(),
                "Tr31KeyBlock", material, "", "").get("WrappedKey");
        String block = (String) wrapped.get("KeyMaterial");

        PaymentCryptographyKey imported = service.importKey("us-east-1", "Tr31KeyBlock",
                Map.of("WrappingKeyIdentifier", protection.getKeyId(), "WrappedKeyBlock", block),
                "", true, Map.of());

        assertFalse(imported.isExportable(), "the key that may not leave came back exportable");
    }

    @Test
    void theModesOfUseTheRequestNamesAreReadTheWayTheKeyHasThem() {
        // A key encryption key wraps and unwraps rather than encrypting and decrypting, so
        // the modes the request names for one are read that way too.
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("WrappingKeyIdentifier", protection.getKeyId());
        material.put("KeyBlockHeaders", Map.of(
                "KeyModesOfUse", Map.of("Wrap", true, "Unwrap", true)));

        PaymentCryptographyKey key = createKey("AES_128", "TR31_K0_KEY_ENCRYPTION_KEY");
        Map<?, ?> wrapped = (Map<?, ?>) service.exportKey("us-east-1", key.getKeyId(),
                "Tr31KeyBlock", material, "", "").get("WrappedKey");
        String block = (String) wrapped.get("KeyMaterial");

        assertEquals("B", block.substring(8, 9), "the mode of use of the key");
    }

    @Test
    void theCertificateOfAKeyCarriesItsChain() {
        // The certificate the service mints is signed by the service, so the chain is the
        // certificate itself.
        PaymentCryptographyKey key = createKeyPair("RSA_2048");

        Map<String, Object> answer = service.publicKeyCertificate(key);

        assertNotNull(answer.get("KeyCertificate"), "the certificate is missing");
        assertNotNull(answer.get("KeyCertificateChain"), "the chain of the certificate is missing");
        X509Certificate parsed = Certificates.parseCertificate(
                (String) answer.get("KeyCertificate"));
        long validity = parsed.getNotAfter().toInstant().getEpochSecond()
                - parsed.getNotBefore().toInstant().getEpochSecond();
        // The certificate is good for ninety days, and it starts an hour early so that a
        // clock a little behind the service's still accepts it.
        assertEquals(90L * 24 * 3600 + 3600, validity,
                "the certificate is not valid for ninety days");
    }

    @Test
    void aNotFoundNamesTheResourceInTheMemberTheModelNames() {
        // The model names a ResourceId on the not-found and the API reference documents it,
        // so the identifier goes in that member, under the name the model gives it.
        AwsException refused = PaymentCryptographyKeyRules.notFound("Key not found: alias/nope",
                "alias/nope", 400);
        assertEquals("ResourceNotFoundException", refused.getErrorCode());
        assertEquals("alias/nope", refused.getExtendedData().get("ResourceId"));
    }

}
