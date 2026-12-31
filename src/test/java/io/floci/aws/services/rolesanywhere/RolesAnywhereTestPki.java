package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.Pem;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CRLReason;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.security.auth.x500.X500Principal;
import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * A certificate authority for the CreateSession tests, and a signer that follows the User Guide's "authentication
 * signing process" on its own, without the code under test. Beside them, the trust policy of a role they may take.
 */
final class RolesAnywhereTestPki {

    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"rolesanywhere.amazonaws.com"},
              "Action":["sts:AssumeRole","sts:TagSession","sts:SetSourceIdentity"]%s}]}""";
    private static final AtomicLong SERIALS = new AtomicLong(0xA1B2C3D4L);
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private RolesAnywhereTestPki() {
    }

    /** The trust policy the User Guide gives a role for IAM Roles Anywhere. */
    static String trustPolicy() {
        return TRUST_POLICY.formatted("");
    }

    /** {@link #trustPolicy()} with a condition on one key. */
    static String trustPolicyOn(String operator, String key, String value) {
        return TRUST_POLICY.formatted(",\"Condition\":{\"" + operator + "\":{\"" + key + "\":\"" + value + "\"}}");
    }

    /** A certificate with its key, and the intermediate certificates its holder sends beside it. */
    record Identity(X509Certificate certificate, PrivateKey key, List<X509Certificate> chain) {

        Identity withChain(X509Certificate... intermediates) {
            return new Identity(certificate, key, List.of(intermediates));
        }

        String pem() {
            try {
                return Pem.encode(certificate);
            } catch (CertificateEncodingException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** What to certify; {@link #endEntity} is one the service accepts, which each test changes in one respect. */
    record Template(String subject, String keyType, String signatureAlgorithm, Boolean ca, int keyUsage,
                    Instant notBefore, Instant notAfter, GeneralNames alternativeNames) {

        static Template endEntity(String subject) {
            return new Template(subject, "EC", null, false, KeyUsage.digitalSignature,
                    Instant.now().minus(Duration.ofDays(1)), Instant.now().plus(Duration.ofDays(30)), null);
        }

        static Template authority(String subject) {
            return endEntity(subject).withCa(true).withKeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign);
        }

        Template withKeyType(String type) {
            return new Template(subject, type, signatureAlgorithm, ca, keyUsage, notBefore, notAfter,
                    alternativeNames);
        }

        Template withSignatureAlgorithm(String algorithm) {
            return new Template(subject, keyType, algorithm, ca, keyUsage, notBefore, notAfter, alternativeNames);
        }

        Template withCa(Boolean authority) {
            return new Template(subject, keyType, signatureAlgorithm, authority, keyUsage, notBefore, notAfter,
                    alternativeNames);
        }

        Template withKeyUsage(int usage) {
            return new Template(subject, keyType, signatureAlgorithm, ca, usage, notBefore, notAfter,
                    alternativeNames);
        }

        Template valid(Instant from, Instant to) {
            return new Template(subject, keyType, signatureAlgorithm, ca, keyUsage, from, to, alternativeNames);
        }

        Template withAlternativeNames(GeneralNames names) {
            return new Template(subject, keyType, signatureAlgorithm, ca, keyUsage, notBefore, notAfter, names);
        }
    }

    static Identity authority(String subject) {
        return issue(null, Template.authority(subject));
    }

    static Identity endEntity(Identity issuer, String subject) {
        return issue(issuer, Template.endEntity(subject));
    }

    /** A certificate made from {@code template} and signed by {@code issuer}, or by itself for none. */
    static Identity issue(Identity issuer, Template template) {
        try {
            KeyPair keys = keyPair(template.keyType());
            X500Name subject = X500Name.getInstance(new X500Principal(template.subject()).getEncoded());
            PrivateKey signingKey = issuer == null ? keys.getPrivate() : issuer.key();
            X500Name issuerName = issuer == null ? subject
                    : X500Name.getInstance(issuer.certificate().getSubjectX500Principal().getEncoded());
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(issuerName,
                    BigInteger.valueOf(SERIALS.incrementAndGet()), Date.from(template.notBefore()),
                    Date.from(template.notAfter()), subject, keys.getPublic());
            if (template.ca() != null) {
                builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(template.ca()));
            }
            if (template.keyUsage() != 0) {
                builder.addExtension(Extension.keyUsage, true, new KeyUsage(template.keyUsage()));
            }
            if (template.alternativeNames() != null) {
                builder.addExtension(Extension.subjectAlternativeName, template.subject().isEmpty(),
                        template.alternativeNames());
            }
            String algorithm = template.signatureAlgorithm() != null ? template.signatureAlgorithm()
                    : signatureAlgorithm(signingKey);
            X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                    builder.build(new JcaContentSignerBuilder(algorithm).build(signingKey)));
            return new Identity(certificate, keys.getPrivate(), List.of());
        } catch (Exception e) {
            throw new IllegalStateException("Could not issue a test certificate for " + template.subject(), e);
        }
    }

    /** A DER list of {@code issuer}, signed with {@code signer}'s key, that expired yesterday. */
    static byte[] crl(Identity issuer, Identity signer, X509Certificate... revoked) {
        try {
            Instant issued = Instant.now().minus(Duration.ofDays(2));
            X509v2CRLBuilder builder = new JcaX509v2CRLBuilder(issuer.certificate().getSubjectX500Principal(),
                    Date.from(issued));
            builder.setNextUpdate(Date.from(issued.plus(Duration.ofDays(1))));
            for (X509Certificate certificate : revoked) {
                builder.addCRLEntry(certificate.getSerialNumber(), Date.from(issued), CRLReason.keyCompromise);
            }
            return builder.build(new JcaContentSignerBuilder(signatureAlgorithm(signer.key()))
                    .build(signer.key())).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("Could not issue a test CRL", e);
        }
    }

    static String crlPem(byte[] der) {
        return "-----BEGIN X509 CRL-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
                + "\n-----END X509 CRL-----\n";
    }

    static byte[] der(X509Certificate certificate) {
        try {
            return certificate.getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The headers of a signed {@code POST /sessions}, by lowercase name, its {@code authorization} among them.
     *
     * @param query the query parameters, which the caller sends as {@link #queryString} writes them
     */
    static Map<String, String> sign(Identity identity, String host, String region, Map<String, String> query,
                                    byte[] body, Instant signedAt) {
        try {
            String amzDate = AMZ_DATE.format(signedAt);
            TreeMap<String, String> headers = new TreeMap<>();
            headers.put("content-type", "application/json");
            headers.put("host", host);
            headers.put("x-amz-date", amzDate);
            headers.put("x-amz-x509", Base64.getEncoder().encodeToString(der(identity.certificate())));
            if (!identity.chain().isEmpty()) {
                headers.put("x-amz-x509-chain", identity.chain().stream()
                        .map(certificate -> Base64.getEncoder().encodeToString(der(certificate)))
                        .collect(Collectors.joining(",")));
            }
            String signedHeaders = String.join(";", headers.keySet());
            StringBuilder canonical = new StringBuilder("POST\n/sessions\n").append(queryString(query)).append('\n');
            headers.forEach((name, value) -> canonical.append(name).append(':').append(value).append('\n'));
            canonical.append('\n').append(signedHeaders).append('\n').append(Digests.sha256Hex(body));

            String scope = amzDate.substring(0, 8) + "/" + region + "/rolesanywhere/aws4_request";
            String algorithm = switch (identity.key().getAlgorithm()) {
                case "RSA" -> "AWS4-X509-RSA-SHA256";
                case "EC" -> "AWS4-X509-ECDSA-SHA256";
                default -> "AWS4-X509-MLDSA";
            };
            String stringToSign = algorithm + "\n" + amzDate + "\n" + scope + "\n"
                    + Digests.sha256Hex(canonical.toString());
            Signature signature = Signature.getInstance(signatureAlgorithm(identity.key()));
            signature.initSign(identity.key());
            signature.update(stringToSign.getBytes(StandardCharsets.UTF_8));
            headers.put("authorization", algorithm + " Credential=" + identity.certificate().getSerialNumber() + "/"
                    + scope + ", SignedHeaders=" + signedHeaders + ", Signature="
                    + HexFormat.of().formatHex(signature.sign()));
            return headers;
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign a test request", e);
        }
    }

    static String queryString(Map<String, String> query) {
        return new TreeMap<>(query).entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static KeyPair keyPair(String type) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(type);
        if ("RSA".equals(type)) {
            generator.initialize(2048);
        } else if ("EC".equals(type)) {
            generator.initialize(new ECGenParameterSpec("secp256r1"));
        }
        return generator.generateKeyPair();
    }

    private static String signatureAlgorithm(PrivateKey key) {
        return switch (key.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            default -> "ML-DSA";
        };
    }
}
