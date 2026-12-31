package io.floci.aws.core.common;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8EncryptorBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reading half of certificate handling, which previously had no test of its own: it was only
 * ever exercised through ACM's generator. Generated material is the input here because that is what
 * every caller feeds it, and what a round trip has to survive.
 */
class PemTest {

    private static final CertificateGenerator GENERATOR = new CertificateGenerator();

    private static CertificateGenerator.GeneratedCertificate generated() {
        return GENERATOR.generateSelfSignedCertificate("pem.test.local", List.of(),
                KeyAlgorithm.RSA_2048);
    }

    @Test
    void readsBackACertificateItWasGiven() {
        CertificateGenerator.GeneratedCertificate material = generated();
        X509Certificate certificate = Pem.parseCertificate(material.certificatePem());
        assertEquals("CN=pem.test.local", certificate.getSubjectX500Principal().getName());
    }

    @Test
    void readsBackAPrivateKeyItWasGiven() {
        CertificateGenerator.GeneratedCertificate material = generated();
        PrivateKey key = Pem.parsePrivateKey(material.privateKeyPem());
        assertEquals("RSA", key.getAlgorithm());
    }

    /** The check IAM's server-certificate upload and the CA's startup both depend on. */
    @Test
    void recognisesAMatchingKeyPair() throws Exception {
        CertificateGenerator.GeneratedCertificate material = generated();
        assertTrue(Pem.isPair(Pem.parsePrivateKey(material.privateKeyPem()),
                Pem.parseCertificate(material.certificatePem()).getPublicKey()));
    }

    @Test
    void rejectsAKeyFromADifferentCertificate() throws Exception {
        CertificateGenerator.GeneratedCertificate one = generated();
        CertificateGenerator.GeneratedCertificate other = generated();
        assertFalse(Pem.isPair(Pem.parsePrivateKey(one.privateKeyPem()),
                Pem.parseCertificate(other.certificatePem()).getPublicKey()));
    }

    /** EC keys take the other signature algorithm, so the pair check has to hold for them too. */
    @Test
    void recognisesAMatchingEcKeyPair() throws Exception {
        CertificateGenerator.GeneratedCertificate material = GENERATOR.generateSelfSignedCertificate(
                "ec.pem.test.local", List.of(), KeyAlgorithm.EC_prime256v1);
        assertTrue(Pem.isPair(Pem.parsePrivateKey(material.privateKeyPem()),
                Pem.parseCertificate(material.certificatePem()).getPublicKey()));
    }

    @Test
    void recognisesAnEcPrivateKeyWithAProviderAlgorithmAlias() throws Exception {
        CertificateGenerator.GeneratedCertificate material = GENERATOR.generateSelfSignedCertificate(
                "provider.pem.test.local", List.of(), KeyAlgorithm.EC_prime256v1);
        PrivateKey original = Pem.parsePrivateKey(material.privateKeyPem());
        PrivateKey providerKey = new JcaPEMKeyConverter().setProvider(new BouncyCastleProvider())
                .getPrivateKey(PrivateKeyInfo.getInstance(original.getEncoded()));
        assertEquals("ECDSA", providerKey.getAlgorithm());
        assertTrue(Pem.isPair(providerKey, Pem.parseCertificate(material.certificatePem()).getPublicKey()));
    }

    @Test
    void recognisesAnEcPublicKeyWithAProviderAlgorithmAlias() throws Exception {
        CertificateGenerator.GeneratedCertificate material = GENERATOR.generateSelfSignedCertificate(
                "provider.pem.test.local", List.of(), KeyAlgorithm.EC_prime256v1);
        PublicKey original = Pem.parseCertificate(material.certificatePem()).getPublicKey();
        PublicKey providerKey = new JcaPEMKeyConverter().setProvider(new BouncyCastleProvider())
                .getPublicKey(SubjectPublicKeyInfo.getInstance(original.getEncoded()));
        assertEquals("ECDSA", providerKey.getAlgorithm());
        assertTrue(Pem.isPair(Pem.parsePrivateKey(material.privateKeyPem()), providerKey));
    }

    @Test
    void rejectsAnUnrelatedEcKeyWithAProviderAlgorithmAlias() throws Exception {
        CertificateGenerator.GeneratedCertificate one = GENERATOR.generateSelfSignedCertificate(
                "one.pem.test.local", List.of(), KeyAlgorithm.EC_prime256v1);
        CertificateGenerator.GeneratedCertificate other = GENERATOR.generateSelfSignedCertificate(
                "other.pem.test.local", List.of(), KeyAlgorithm.EC_prime256v1);
        PrivateKey original = Pem.parsePrivateKey(one.privateKeyPem());
        PrivateKey providerKey = new JcaPEMKeyConverter().setProvider(new BouncyCastleProvider())
                .getPrivateKey(PrivateKeyInfo.getInstance(original.getEncoded()));
        assertFalse(Pem.isPair(providerKey, Pem.parseCertificate(other.certificatePem()).getPublicKey()));
    }

    @Test
    void refusesSomethingThatIsNotACertificate() {
        assertThrows(CertificateMaterialException.class, () -> Pem.parseCertificate("not a pem at all"));
        assertThrows(CertificateMaterialException.class, () -> Pem.parseCertificate(""));
    }

    @Test
    void readsBackACertificateRequestItWasGiven() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair key = generator.generateKeyPair();
        PKCS10CertificationRequest request = new JcaPKCS10CertificationRequestBuilder(
                new X500Name("CN=pem.test.local"), key.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(key.getPrivate()));
        StringWriter pem = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(pem)) {
            writer.writeObject(request);
        }

        assertEquals(request, Pem.parseCertificateRequest(pem.toString()));
    }

    @Test
    void refusesSomethingThatIsNotACertificateRequest() {
        // A certificate is valid PEM, but it is not a certificate request; nor is text without a PEM block.
        String certificatePem = generated().certificatePem();
        for (String notARequest : List.of(certificatePem, "", "not a pem at all")) {
            assertEquals("is not a PEM CERTIFICATE REQUEST", assertThrows(CertificateMaterialException.class,
                    () -> Pem.parseCertificateRequest(notARequest)).getMessage());
        }
        String corrupt = "-----BEGIN CERTIFICATE REQUEST-----\nAAAA\n-----END CERTIFICATE REQUEST-----\n";
        assertTrue(assertThrows(CertificateMaterialException.class, () -> Pem.parseCertificateRequest(corrupt))
                .getMessage().startsWith("could not be parsed: "));
    }

    @Test
    void refusesSomethingThatIsNotAPrivateKey() {
        assertThrows(CertificateMaterialException.class, () -> Pem.parsePrivateKey("not a pem at all"));
        // A certificate is valid PEM, but it is not a private key.
        String certificatePem = generated().certificatePem();
        assertThrows(CertificateMaterialException.class, () -> Pem.parsePrivateKey(certificatePem));
    }

    @Test
    void readsBackEachCertificateOfAFileInItsOrder() {
        String first = generated().certificatePem();
        String second = GENERATOR.generateSelfSignedCertificate("second.test.local", List.of(),
                KeyAlgorithm.RSA_2048).certificatePem();
        List<X509Certificate> certificates = Pem.parseCertificates(first + second);
        assertEquals(List.of("CN=pem.test.local", "CN=second.test.local"),
                certificates.stream().map(certificate -> certificate.getSubjectX500Principal().getName()).toList());
    }

    @Test
    void refusesAFileOfCertificatesThatHoldsNoneOrAnotherBlock() {
        assertEquals("holds no PEM CERTIFICATE",
                assertThrows(CertificateMaterialException.class, () -> Pem.parseCertificates("")).getMessage());
        CertificateGenerator.GeneratedCertificate material = generated();
        assertEquals("holds a block that is not a PEM CERTIFICATE", assertThrows(CertificateMaterialException.class,
                () -> Pem.parseCertificates(material.certificatePem() + material.privateKeyPem())).getMessage());
    }

    @Test
    void encodesTheCertificateItReads() throws Exception {
        String pem = generated().certificatePem().replace("\r\n", "\n");
        assertEquals(pem.strip() + "\n", Pem.encode(Pem.parseCertificate(pem)));
    }

    @Test
    void readsAPrivateKeyItWasGivenButNotOneAPassphraseEncrypts() throws Exception {
        CertificateGenerator.GeneratedCertificate material = generated();
        assertEquals("RSA", Pem.readPrivateKey(material.privateKeyPem()).getAlgorithm());
        PrivateKey key = Pem.readPrivateKey(material.privateKeyPem());
        StringWriter encrypted = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(encrypted)) {
            writer.writeObject(new JcaPKCS8Generator(key, new JceOpenSSLPKCS8EncryptorBuilder(
                    JcaPKCS8Generator.AES_256_CBC).setProvider(new BouncyCastleProvider())
                    .setPassword("secret".toCharArray()).build()));
        }
        assertTrue(encrypted.toString().startsWith("-----BEGIN ENCRYPTED PRIVATE KEY-----"), encrypted::toString);
        String message = assertThrows(CertificateMaterialException.class,
                () -> Pem.readPrivateKey(encrypted.toString())).getMessage();
        assertTrue(message.startsWith("Private key parsing failed: "), message);
    }
}
