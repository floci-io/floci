package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Pem;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CRL;
import java.security.cert.CRLException;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CRL;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidParameterSpecException;
import java.security.spec.PSSParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static io.floci.aws.services.rolesanywhere.RolesAnywhereErrors.denied;

/**
 * Decides whether a certificate authenticates against a trust anchor, by the rules the IAM Roles Anywhere User Guide's
 * "trust model" sets: what an end-entity certificate and a certificate authority have to be, the chain between them,
 * and the imported certificate revocation lists.
 *
 * <p>Shared code: building a PKIX path from a peer's certificates to a PEM bundle has nothing of AWS in it and could
 * move to floci-core, as could {@link #revokedBy}.
 */
final class CertificateTrust {

    private static final Logger LOG = Logger.getLogger(CertificateTrust.class);

    private static final int X509_V3 = 3;
    private static final int DIGITAL_SIGNATURE = 0;
    private static final int KEY_CERT_SIGN = 5;
    private static final int MAX_COMMON_NAME_LENGTH = 256;
    private static final Set<String> STRONG_DIGESTS = Set.of("SHA256", "SHA384", "SHA512", "SHA512/256",
            "SHA3256", "SHA3384", "SHA3512");
    private static final String UNTRUSTED = "Untrusted signing certificate";
    private static final String INSUFFICIENT = "Untrusted certificate. Insufficient certificate";

    private CertificateTrust() {
    }

    /**
     * The path that authenticates {@code certificate}: itself, the intermediate certificates of {@code chain} it needs
     * and the certificate of {@code bundlePem} that issued the last of them.
     *
     * @throws AwsException {@code AccessDeniedException} when the certificate is not one the service authenticates or
     *                      no path leads to the bundle
     */
    static List<X509Certificate> authenticate(X509Certificate certificate, List<X509Certificate> chain,
                                              String bundlePem, Instant now) {
        String unsuitable = unsuitableEndEntity(certificate);
        if (unsuitable != null) {
            LOG.infov("Refusing a CreateSession certificate: {0}", unsuitable);
            throw denied(INSUFFICIENT);
        }
        Set<TrustAnchor> anchors = new HashSet<>();
        for (X509Certificate authority : authorities(bundlePem)) {
            if (isAuthority(authority, now)) {
                anchors.add(new TrustAnchor(authority, null));
            }
        }
        if (anchors.isEmpty()) {
            LOG.infov("Refusing a CreateSession certificate: the trust anchor holds no valid CA certificate with "
                    + "CA:true, the Certificate Sign key usage and a SHA-256 or stronger signature");
            throw denied(UNTRUSTED);
        }
        List<X509Certificate> path = path(certificate, chain, anchors, now);
        for (X509Certificate issued : path) {
            if (!signedStrongly(issued)) {
                LOG.infov("Refusing a CreateSession certificate: its path holds a certificate signed with {0}",
                        issued.getSigAlgName());
                throw denied(UNTRUSTED);
            }
        }
        return path;
    }

    /**
     * Refuses a path holding a certificate that {@code crl} revokes. The list counts only for the certificates of the
     * authority that "issued and signed" it, and "IAM Roles Anywhere does not check the expiration" of an imported one,
     * which is why neither its {@code thisUpdate} nor its {@code nextUpdate} is read. Data that holds no list refuses
     * every path: what it was meant to revoke is not known.
     */
    static void requireNotRevoked(List<X509Certificate> path, byte[] crlData, String crlArn) {
        Collection<? extends CRL> lists;
        try {
            lists = CertificateFactory.getInstance("X.509").generateCRLs(new ByteArrayInputStream(crlData));
        } catch (CertificateException | CRLException e) {
            throw unreadable(crlArn, e.getMessage());
        }
        if (lists.isEmpty()) {
            throw unreadable(crlArn, "it holds no list");
        }
        for (CRL list : lists) {
            for (int i = 0; i < path.size() - 1; i++) {
                if (revokedBy((X509CRL) list, path.get(i), path.get(i + 1))) {
                    LOG.infov("Refusing a CreateSession certificate revoked by the CRL {0}", crlArn);
                    throw denied("Certificate revoked");
                }
            }
        }
    }

    private static AwsException unreadable(String crlArn, String reason) {
        LOG.warnv("Refusing a CreateSession certificate: the enabled CRL {0} cannot be read: {1}", crlArn, reason);
        return denied("An enabled CRL of the trust anchor cannot be read.");
    }

    private static boolean revokedBy(X509CRL list, X509Certificate certificate, X509Certificate issuer) {
        if (!list.getIssuerX500Principal().equals(certificate.getIssuerX500Principal())
                || list.getRevokedCertificate(certificate) == null) {
            return false;
        }
        try {
            list.verify(issuer.getPublicKey());
            return true;
        } catch (GeneralSecurityException e) {
            LOG.warnv("A CRL naming the issuer {0} is not signed with its key and revokes nothing: {1}",
                    list.getIssuerX500Principal().getName(), e.getMessage());
            return false;
        }
    }

    /** Why the guide's constraints on end-entity certificates exclude {@code certificate}; null when they do not. */
    private static String unsuitableEndEntity(X509Certificate certificate) {
        boolean[] keyUsage = certificate.getKeyUsage();
        if (certificate.getVersion() != X509_V3) {
            return "it is not an X.509v3 certificate";
        }
        if (certificate.getBasicConstraints() >= 0) {
            return "it is a certificate authority's";
        }
        if (keyUsage == null || !keyUsage[DIGITAL_SIGNATURE]) {
            return "its key usage does not include Digital Signature";
        }
        if (!signedStrongly(certificate)) {
            return "it is signed with " + certificate.getSigAlgName();
        }
        if (certificate.getSubjectX500Principal().getName().isEmpty()) {
            return "it has no subject";
        }
        if (hasLongCommonName(certificate)) {
            return "its common name is longer than " + MAX_COMMON_NAME_LENGTH + " characters";
        }
        return null;
    }

    private static boolean hasLongCommonName(X509Certificate certificate) {
        X500Name subject = X500Name.getInstance(certificate.getSubjectX500Principal().getEncoded());
        return Arrays.stream(subject.getRDNs(BCStyle.CN))
                .flatMap(names -> Arrays.stream(names.getTypesAndValues()))
                .anyMatch(name -> BCStyle.CN.equals(name.getType()) && name.getValue() instanceof ASN1String text
                        && text.getString().length() > MAX_COMMON_NAME_LENGTH);
    }

    private static List<X509Certificate> authorities(String bundlePem) {
        try {
            return Pem.certificatesIn(bundlePem);
        } catch (IOException | CertificateException e) {
            LOG.warnv("The certificate bundle of a trust anchor cannot be read: {0}", e.getMessage());
            return List.of();
        }
    }

    private static boolean isAuthority(X509Certificate certificate, Instant now) {
        boolean[] keyUsage = certificate.getKeyUsage();
        Date date = Date.from(now);
        return certificate.getBasicConstraints() >= 0 && keyUsage != null && keyUsage[KEY_CERT_SIGN]
                && signedStrongly(certificate)
                && !date.before(certificate.getNotBefore()) && !date.after(certificate.getNotAfter());
    }

    private static List<X509Certificate> path(X509Certificate certificate, List<X509Certificate> chain,
                                              Set<TrustAnchor> anchors, Instant now) {
        try {
            X509CertSelector target = new X509CertSelector();
            target.setCertificate(certificate);
            PKIXBuilderParameters parameters = new PKIXBuilderParameters(anchors, target);
            List<X509Certificate> candidates = new ArrayList<>(chain);
            candidates.add(certificate);
            parameters.addCertStore(CertStore.getInstance("Collection",
                    new CollectionCertStoreParameters(candidates)));
            parameters.setRevocationEnabled(false);
            parameters.setDate(Date.from(now));
            PKIXCertPathBuilderResult built =
                    (PKIXCertPathBuilderResult) CertPathBuilder.getInstance("PKIX").build(parameters);
            List<X509Certificate> path = new ArrayList<>();
            for (Certificate step : built.getCertPath().getCertificates()) {
                path.add((X509Certificate) step);
            }
            path.add(built.getTrustAnchor().getTrustedCert());
            return path;
        } catch (CertPathBuilderException e) {
            LOG.infov("Refusing a CreateSession certificate: {0}", e.getMessage());
            throw denied(UNTRUSTED);
        } catch (InvalidAlgorithmParameterException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("PKIX path building is not available", e);
        }
    }

    /**
     * "The signing algorithm MUST include SHA256 or stronger. MD5 and SHA1 signing algorithms are rejected." An
     * algorithm that names no digest, as ML-DSA does not, brings its own and is taken.
     */
    private static boolean signedStrongly(X509Certificate certificate) {
        String algorithm = certificate.getSigAlgName().toUpperCase(Locale.ROOT);
        String digest;
        if (algorithm.startsWith("RSASSA-PSS")) {
            digest = pssDigest(certificate);
        } else if (algorithm.contains("WITH")) {
            digest = algorithm.substring(0, algorithm.indexOf("WITH"));
        } else {
            return true;
        }
        return STRONG_DIGESTS.contains(digest.replace("-", ""));
    }

    private static String pssDigest(X509Certificate certificate) {
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("RSASSA-PSS");
            parameters.init(certificate.getSigAlgParams());
            return parameters.getParameterSpec(PSSParameterSpec.class).getDigestAlgorithm().toUpperCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException | InvalidParameterSpecException | IOException e) {
            LOG.debugv("The RSASSA-PSS parameters of a certificate cannot be read: {0}", e.getMessage());
            return "SHA1";
        }
    }
}
