package io.floci.aws.core.common;

import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.jboss.logging.Logger;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * Reading PEM certificate and private-key material, and checking that the two belong together.
 *
 * <p>These are stateless and have no connection to any one AWS service: {@code config} reads the
 * emulator's own TLS material with them, IoT and the RDS proxy read device and endpoint material,
 * ACM reads what a caller imports, and IAM reads what is uploaded as a server certificate. They
 * previously lived on {@code services.acm.CertificateGenerator}, which meant unrelated packages
 * depended on ACM to parse a file. Generation is
 * {@link TlsCertificateGenerator}'s.
 */
public final class Pem {

    private static final Logger LOG = Logger.getLogger(Pem.class);

    private Pem() {
    }

    /** The certificate a PEM block holds. */
    public static X509Certificate parseCertificate(String certPem) {
        try (PEMParser parser = new PEMParser(new StringReader(certPem))) {
            Object parsed = parser.readObject();
            if (parsed instanceof X509CertificateHolder holder) {
                return new JcaX509CertificateConverter().getCertificate(holder);
            }
            throw new IllegalArgumentException("Invalid certificate PEM format");
        } catch (Exception e) {
            LOG.error("Failed to parse certificate", e);
            throw new CertificateMaterialException("Certificate parsing failed: " + e.getMessage(), e);
        }
    }

    /**
     * The PKCS#10 certificate signing request a PEM block holds. Not logged: the request is a caller's, and each
     * caller turns the failure into its own error.
     *
     * @throws CertificateMaterialException "is not a PEM CERTIFICATE REQUEST" when the text holds another PEM block
     *                                      or none, "could not be parsed: ..." when it can't be read
     */
    public static PKCS10CertificationRequest parseCertificateRequest(String csrPem) {
        Object parsed;
        try (PEMParser parser = new PEMParser(new StringReader(csrPem))) {
            parsed = parser.readObject();
        } catch (Exception e) {
            throw new CertificateMaterialException("could not be parsed: " + e.getMessage(), e);
        }
        if (parsed instanceof PKCS10CertificationRequest request) {
            return request;
        }
        throw new CertificateMaterialException("is not a PEM CERTIFICATE REQUEST");
    }

    /** The private key a PEM block holds, whether it is a key pair or a bare PKCS#8 key. */
    public static PrivateKey parsePrivateKey(String keyPem) {
        try (PEMParser parser = new PEMParser(new StringReader(keyPem))) {
            Object parsed = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
            if (parsed instanceof PEMKeyPair pemKeyPair) {
                // Only the private half is needed, and a SEC1 key may carry no public half at all.
                return converter.getPrivateKey(pemKeyPair.getPrivateKeyInfo());
            } else if (parsed instanceof PrivateKeyInfo keyInfo) {
                return converter.getPrivateKey(keyInfo);
            }
            throw new IllegalArgumentException("Invalid private key PEM format");
        } catch (Exception e) {
            LOG.error("Failed to parse private key", e);
            throw new CertificateMaterialException("Private key parsing failed: " + e.getMessage(), e);
        }
    }

    /**
     * True when {@code privateKey} signs what {@code publicKey} verifies. Done by signing a probe
     * rather than comparing key fields, so it holds for RSA and EC alike. EC keys with a provider
     * algorithm alias are re-encoded through the EC key factory before signing or verification.
     */
    public static boolean isPair(PrivateKey privateKey, PublicKey publicKey) throws Exception {
        boolean ellipticCurve = privateKey instanceof ECKey;
        String algorithm = ellipticCurve ? "SHA256withECDSA" : "SHA256withRSA";
        if (ellipticCurve && !"EC".equals(privateKey.getAlgorithm())) {
            privateKey = KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(privateKey.getEncoded()));
        }
        if (ellipticCurve && publicKey instanceof ECKey && !"EC".equals(publicKey.getAlgorithm())) {
            publicKey = KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(publicKey.getEncoded()));
        }
        byte[] probe = "floci".getBytes(StandardCharsets.US_ASCII);
        Signature signer = Signature.getInstance(algorithm);
        signer.initSign(privateKey);
        signer.update(probe);
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance(algorithm);
        verifier.initVerify(publicKey);
        verifier.update(probe);
        return verifier.verify(signature);
    }
}
