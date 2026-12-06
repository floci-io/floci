package io.floci.aws.services.acm;

import io.floci.aws.core.common.CertificateMaterialException;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import jakarta.enterprise.context.ApplicationScoped;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.pkcs.EncryptedPrivateKeyInfo;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo;
import org.jboss.logging.Logger;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.PBEParameterSpec;
import java.io.StringWriter;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * ACM's certificate generator: everything {@link TlsCertificateGenerator} does, spoken in ACM's
 * {@link KeyAlgorithm}, plus what only ACM and the services around it need (self-signed trust
 * anchors, validity in days, encrypted private key export, key algorithm detection for imports).
 * Key generation, signing, SAN encoding and PEM output are the shared ones, so an ACM certificate
 * and a TLS-layer certificate of the same kind come out the same.
 */
@ApplicationScoped
public class CertificateGenerator extends TlsCertificateGenerator {

    private static final Logger LOG = Logger.getLogger(CertificateGenerator.class);
    private static final String PBE_ALGORITHM = "PBEWithHmacSHA256AndAES_256";
    private static final int PBE_SALT_BYTES = 16;
    private static final int PBE_ITERATIONS = 4096;

    /**
     * Generates a genuinely self-signed certificate (issuer == subject, marked as a CA) suitable
     * for use as a <em>trust anchor</em>: a client that adds this certificate to its CA store can
     * verify a TLS connection that presents it.
     */
    public GeneratedCertificate generateSelfSignedCertificate(String domainName, List<String> sans, KeyAlgorithm keyAlgorithm) {
        return buildSelfSignedCertificate(domainName, sans, keyAlgorithm, null);
    }

    /**
     * Same as {@link #generateSelfSignedCertificate(String, List, KeyAlgorithm)}, but signs the
     * certificate with a caller-supplied key pair instead of minting a new one. Use this to reissue
     * a trust anchor with an updated SAN list without changing its key: a client that already
     * trusts a certificate sharing this key will still validate the new one, since the reissued
     * certificate's signature verifies against the same public key.
     */
    public GeneratedCertificate generateSelfSignedCertificate(String domainName, List<String> sans,
                                                              KeyAlgorithm keyAlgorithm, KeyPair keyPair) {
        return buildSelfSignedCertificate(domainName, sans, keyAlgorithm, keyPair);
    }

    /**
     * A root CA: self-signed, {@code cA=true}, {@code keyCertSign}, ten years. RSA 2048 because
     * every client in the emulator's reach accepts it and it keeps key generation under a second.
     */
    public GeneratedCertificate generateCaCertificate(String commonName) {
        return generateCaCertificate(commonName, Instant.now().plus(3650, ChronoUnit.DAYS));
    }

    /** {@link TlsCertificateGenerator#generateIssuedCertificate(String, List, TlsKeyAlgorithm, KeyPair, Issuer, LeafUsage)} for an ACM key algorithm. */
    public GeneratedCertificate generateIssuedCertificate(String domainName, List<String> sans,
                                                          KeyAlgorithm keyAlgorithm, KeyPair subjectKeyPair,
                                                          Issuer issuer, LeafUsage usage) {
        return generateIssuedCertificate(domainName, sans, keyAlgorithm.toCore(), subjectKeyPair, issuer, usage);
    }

    /** Same as {@link #generateIssuedCertificate(String, List, KeyAlgorithm, KeyPair, Issuer, LeafUsage)} with an explicit end of validity. */
    public GeneratedCertificate generateIssuedCertificate(String domainName, List<String> sans,
                                                          KeyAlgorithm keyAlgorithm, KeyPair subjectKeyPair,
                                                          Issuer issuer, LeafUsage usage, Instant notAfter) {
        return generateIssuedCertificate(domainName, sans, keyAlgorithm.toCore(), subjectKeyPair, issuer, usage,
                notAfter);
    }

    /**
     * True when {@code key} is exactly what {@code keyAlgorithm} names: the RSA size, or for EC the
     * named curve read from the key's encoding.
     */
    boolean isOfAlgorithm(PublicKey key, KeyAlgorithm keyAlgorithm) {
        return isOfAlgorithm(key, keyAlgorithm.toCore());
    }

    private GeneratedCertificate buildSelfSignedCertificate(String domainName, List<String> sans,
                                                            KeyAlgorithm keyAlgorithm, KeyPair suppliedKeyPair) {
        try {
            KeyPair keyPair = suppliedKeyPair != null ? suppliedKeyPair : generateKeyPair(keyAlgorithm.toCore());
            String dn = "CN=" + domainName;
            // Signed with the subject's own key: issuer == subject, and a CA so it can be a trust anchor.
            X509Certificate cert = signCertificate(new X500Name(dn), keyPair.getPublic(),
                    new X500Name(dn), keyPair.getPrivate(), withDomainFirst(domainName, sans), true, null, 365);
            return toGenerated(cert, keyPair.getPrivate(), dn, dn);
        } catch (Exception e) {
            LOG.error("Failed to generate certificate", e);
            throw new CertificateMaterialException("Certificate generation failed: " + e.getMessage(), e);
        }
    }

    /**
     * Signs a certificate valid for {@code validityDays} from now, through the shared signing
     * routine. ACM's self-signed certificates and {@code CloudHsmV2Service} go through here.
     *
     * @param sans  DNS names or IP addresses, written once each in order; empty for a CA
     * @param asCa  sets {@code BasicConstraints(cA)}, {@code keyCertSign} and {@code cRLSign}
     * @param usage EKU for a leaf, {@code null} for a CA or a leaf without one
     */
    public X509Certificate signCertificate(X500Name subject, PublicKey subjectKey, X500Name issuerDn,
                                           PrivateKey issuerKey, List<String> sans, boolean asCa,
                                           LeafUsage usage, int validityDays) throws Exception {
        Instant now = Instant.now();
        return signCertificate(subject, subjectKey, issuerDn, issuerKey, sans, asCa, usage, now,
                now.plus(validityDays, ChronoUnit.DAYS));
    }

    /**
     * Encrypts a private key using AES-256-CBC (replacing deprecated Triple-DES).
     *
     * @param privateKeyPem The private key in PEM format
     * @param passphrase The passphrase for encryption
     * @return Encrypted private key in PEM format
     */
    public String encryptPrivateKey(String privateKeyPem, String passphrase) {
        try {
            PrivateKey privateKey = Pem.parsePrivateKey(privateKeyPem);

            // PBES2 with AES-256-CBC, run through the JDK so no JCE provider has to be
            // registered. The algorithm name fixes the PBKDF2 PRF to HMAC-SHA256, and the
            // salt and iteration count are passed explicitly so the output does not depend
            // on provider defaults. The ASN.1 below only wraps the result, so it needs no
            // provider either.
            SecretKey secretKey = SecretKeyFactory.getInstance(PBE_ALGORITHM)
                .generateSecret(new PBEKeySpec(passphrase.toCharArray()));
            byte[] salt = new byte[PBE_SALT_BYTES];
            SECURE_RANDOM.nextBytes(salt);
            Cipher cipher = Cipher.getInstance(PBE_ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new PBEParameterSpec(salt, PBE_ITERATIONS));
            byte[] ciphertext = cipher.doFinal(privateKey.getEncoded());

            AlgorithmIdentifier scheme = new AlgorithmIdentifier(
                PKCSObjectIdentifiers.id_PBES2,
                ASN1Primitive.fromByteArray(cipher.getParameters().getEncoded()));
            PKCS8EncryptedPrivateKeyInfo encryptedInfo =
                new PKCS8EncryptedPrivateKeyInfo(new EncryptedPrivateKeyInfo(scheme, ciphertext));

            StringWriter sw = new StringWriter();
            try (JcaPEMWriter pemWriter = new JcaPEMWriter(sw)) {
                pemWriter.writeObject(encryptedInfo);
            }
            return sw.toString();

        } catch (Exception e) {
            LOG.error("Failed to encrypt private key", e);
            throw new CertificateMaterialException("Private key encryption failed: " + e.getMessage(), e);
        }
    }

    public void validateCertificate(X509Certificate cert) {
        try {
            cert.checkValidity();
        } catch (Exception e) {
            throw new IllegalArgumentException("Certificate validation failed: " + e.getMessage(), e);
        }
    }

    public KeyAlgorithm detectKeyAlgorithm(PublicKey publicKey) {
        return KeyAlgorithm.fromCore(keyAlgorithmOf(publicKey));
    }
}
