package io.floci.aws.core.common.tls;

import io.floci.aws.core.common.CertificateMaterialException;
import io.floci.aws.core.common.Pem;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x9.ECNamedCurveTable;
import org.bouncycastle.asn1.x9.X962Parameters;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.jboss.logging.Logger;

import java.io.StringWriter;
import java.math.BigInteger;
import java.net.InetAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Generates key pairs and X.509 certificates: CA certificates, CA-issued leaves, and the one
 * signing routine every certificate goes through. The TLS layer uses it for Floci's local CA and
 * its server and device leaves; services that hand out certificates of their own build on it.
 *
 * <p>Plain class with a public no-argument constructor, so it works before CDI exists
 * ({@code TlsConfigSource} issues the server leaf while configuration is still being read).
 */
public class TlsCertificateGenerator {

    private static final Logger LOG = Logger.getLogger(TlsCertificateGenerator.class);
    protected static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * A dotted quad with every octet in range. Deliberately strict: a loose pattern lets a
     * value like {@code 1234} reach {@link InetAddress#getByName}, which happily decodes it as
     * {@code 0.0.4.210} and bakes a nonsense address into the certificate.
     */
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)"
                    + "(\\.(25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)){3}$"
    );

    public record GeneratedCertificate(
        String certificatePem,
        String privateKeyPem,
        String serial,
        Instant notBefore,
        Instant notAfter,
        String subject,
        String issuer,
        String signatureAlgorithm
    ) {}

    /**
     * What an issued leaf is for. Decides the Extended Key Usage. A CA passes {@code null}.
     * {@code SERVER} carries both serverAuth and clientAuth, as ACM-issued certificates do;
     * {@code CLIENT} is clientAuth only, and {@code CODE_SIGNING} is codeSigning only, critical as AWS Signer has it.
     */
    public enum LeafUsage { SERVER, CLIENT, CODE_SIGNING }

    /** A signer: the issuer's certificate (for its DN) and its private key. */
    public record Issuer(X509Certificate certificate, PrivateKey key) {}

    /** A root CA with an explicit end of validity: self-signed, {@code cA=true}, {@code keyCertSign}, RSA 2048. */
    public GeneratedCertificate generateCaCertificate(String commonName, Instant notAfter) {
        try {
            KeyPair keyPair = generateKeyPair(TlsKeyAlgorithm.RSA_2048);
            X500Name dn = new X500Name("CN=" + commonName);
            X509Certificate cert = signCertificate(dn, keyPair.getPublic(), dn, keyPair.getPrivate(),
                    List.of(), true, null, Instant.now(), notAfter);
            return toGenerated(cert, keyPair.getPrivate(), dn.toString(), dn.toString());
        } catch (Exception e) {
            LOG.error("Failed to generate CA certificate", e);
            throw new CertificateMaterialException("CA generation failed: " + e.getMessage(), e);
        }
    }

    /**
     * A leaf signed by {@code issuer}, valid for a year. {@code subjectKeyPair} may be
     * {@code null} to mint a new one of {@code keyAlgorithm}; pass the previous pair to reissue
     * with an updated SAN list and an unchanged public key, in which case it must be of
     * {@code keyAlgorithm}. The result is checked before it is returned: the leaf must verify
     * against the issuer's certificate, and a supplied key pair must be a pair of the requested
     * algorithm, so a caller can never get back a certificate its own issuer rejects, a private key
     * that does not fit it, or a key type it did not ask for.
     */
    public GeneratedCertificate generateIssuedCertificate(String domainName, List<String> sans,
                                                          TlsKeyAlgorithm keyAlgorithm, KeyPair subjectKeyPair,
                                                          Issuer issuer, LeafUsage usage) {
        return generateIssuedCertificate(domainName, sans, keyAlgorithm, subjectKeyPair, issuer, usage,
                Instant.now().plus(365, ChronoUnit.DAYS));
    }

    /** Same as {@link #generateIssuedCertificate(String, List, TlsKeyAlgorithm, KeyPair, Issuer, LeafUsage)} with an explicit end of validity. */
    public GeneratedCertificate generateIssuedCertificate(String domainName, List<String> sans,
                                                          TlsKeyAlgorithm keyAlgorithm, KeyPair subjectKeyPair,
                                                          Issuer issuer, LeafUsage usage, Instant notAfter) {
        try {
            if (subjectKeyPair != null && !isOfAlgorithm(subjectKeyPair.getPublic(), keyAlgorithm)) {
                throw new IllegalArgumentException("supplied key pair is not the requested " + keyAlgorithm);
            }
            if (subjectKeyPair != null && !Pem.isPair(subjectKeyPair.getPrivate(), subjectKeyPair.getPublic())) {
                throw new IllegalArgumentException("supplied private key does not match its public key");
            }
            KeyPair keyPair = subjectKeyPair != null ? subjectKeyPair : generateKeyPair(keyAlgorithm);
            X500Name subject = new X500Name("CN=" + domainName);
            X500Name issuerDn = X500Name.getInstance(issuer.certificate().getSubjectX500Principal().getEncoded());
            X509Certificate cert = signCertificate(subject, keyPair.getPublic(), issuerDn, issuer.key(),
                    withDomainFirst(domainName, sans), false, usage, Instant.now(), notAfter,
                    issuer.certificate().getPublicKey());
            cert.verify(issuer.certificate().getPublicKey());
            return toGenerated(cert, keyPair.getPrivate(), subject.toString(),
                    issuer.certificate().getSubjectX500Principal().getName());
        } catch (Exception e) {
            LOG.error("Failed to generate issued certificate", e);
            throw new CertificateMaterialException("Certificate generation failed: " + e.getMessage(), e);
        }
    }

    /**
     * True when {@code key} is exactly what {@code keyAlgorithm} names: the RSA size, or for EC the
     * named curve read from the key's encoding, so a curve that only shares a field size
     * (secp256k1 for {@code EC_prime256v1}) does not pass.
     */
    protected boolean isOfAlgorithm(PublicKey key, TlsKeyAlgorithm keyAlgorithm) {
        if ("EC".equals(keyAlgorithm.getAlgorithm())) {
            if (!(key instanceof ECKey)) {
                return false;
            }
            X962Parameters parameters = X962Parameters.getInstance(
                    SubjectPublicKeyInfo.getInstance(key.getEncoded()).getAlgorithm().getParameters());
            return parameters.isNamedCurve()
                    && ECNamedCurveTable.getOID(keyAlgorithm.getCurveName()).equals(parameters.getParameters());
        }
        return !(key instanceof ECKey) && keyAlgorithmOf(key) == keyAlgorithm;
    }

    /**
     * The one place a certificate is signed, with an explicit validity window. For a self-signed
     * CA the subject key is also written as the authority key identifier.
     *
     * @param sans  DNS names or IP addresses, written once each in order; empty for a CA
     * @param asCa  sets {@code BasicConstraints(cA)}, {@code keyCertSign} and {@code cRLSign}
     * @param usage EKU for a leaf, {@code null} for a CA or a leaf without one
     */
    public X509Certificate signCertificate(X500Name subject, PublicKey subjectKey, X500Name issuerDn,
                                           PrivateKey issuerKey, List<String> sans, boolean asCa,
                                           LeafUsage usage, Instant notBefore, Instant notAfter) throws Exception {
        PublicKey issuerPublicKey = asCa && subject.equals(issuerDn) ? subjectKey : null;
        return signCertificate(subject, subjectKey, issuerDn, issuerKey, sans, asCa, usage,
                notBefore, notAfter, issuerPublicKey);
    }

    /** Supply the issuer's public key for CA-signed leaves so their AKI matches the CA's SKI. */
    public X509Certificate signCertificate(X500Name subject, PublicKey subjectKey, X500Name issuerDn,
                                           PrivateKey issuerKey, List<String> sans, boolean asCa,
                                           LeafUsage usage, Instant notBefore, Instant notAfter,
                                           PublicKey issuerPublicKey) throws Exception {
        BigInteger serial = new BigInteger(128, SECURE_RANDOM);
        X509v3CertificateBuilder certBuilder = new JcaX509v3CertificateBuilder(
                issuerDn, serial, Date.from(notBefore), Date.from(notAfter), subject, subjectKey);

        JcaX509ExtensionUtils extensionUtils = new JcaX509ExtensionUtils();
        certBuilder.addExtension(Extension.subjectKeyIdentifier, false,
                extensionUtils.createSubjectKeyIdentifier(subjectKey));
        if (issuerPublicKey != null) {
            certBuilder.addExtension(Extension.authorityKeyIdentifier, false,
                    extensionUtils.createAuthorityKeyIdentifier(issuerPublicKey));
        }

        if (sans != null && !sans.isEmpty()) {
            List<GeneralName> sanList = new ArrayList<>();
            for (String san : new LinkedHashSet<>(sans)) {
                sanList.add(toGeneralName(san));
            }
            certBuilder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(sanList.toArray(new GeneralName[0])));
        }

        // keyEncipherment is an RSA key-transport bit; EC keys sign (and agree), they never encipher.
        int keyUsageBits = KeyUsage.digitalSignature;
        if ("RSA".equals(subjectKey.getAlgorithm())) {
            keyUsageBits |= KeyUsage.keyEncipherment;
        }
        if (asCa) {
            keyUsageBits |= KeyUsage.keyCertSign | KeyUsage.cRLSign;
        }
        certBuilder.addExtension(Extension.keyUsage, true, new KeyUsage(keyUsageBits));
        certBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(asCa));
        if (usage == LeafUsage.SERVER) {
            certBuilder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(
                    new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));
        } else if (usage == LeafUsage.CLIENT) {
            certBuilder.addExtension(Extension.extendedKeyUsage, false,
                    new ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth));
        } else if (usage == LeafUsage.CODE_SIGNING) {
            certBuilder.addExtension(Extension.extendedKeyUsage, true,
                    new ExtendedKeyUsage(KeyPurposeId.id_kp_codeSigning));
        }

        String signatureAlgorithm = issuerKey instanceof ECKey ? "SHA512withECDSA" : "SHA512WithRSA";
        ContentSigner signer = new JcaContentSignerBuilder(signatureAlgorithm).build(issuerKey);
        X509CertificateHolder holder = certBuilder.build(signer);
        return new JcaX509CertificateConverter().getCertificate(holder);
    }

    /** {@code domainName} followed by {@code sans}, the SAN order every generated certificate uses. */
    protected static List<String> withDomainFirst(String domainName, List<String> sans) {
        List<String> allSans = new ArrayList<>();
        allSans.add(domainName);
        if (sans != null) {
            allSans.addAll(sans);
        }
        return allSans;
    }

    /**
     * Metadata comes from the certificate, not from the arguments: the signature algorithm is the
     * issuer's (an RSA CA signing an EC leaf yields SHA512WITHRSA, spelled in upper case as ACM
     * does), and the serial is colon-separated hex ({@code 07:71:71:f4:...}).
     */
    protected GeneratedCertificate toGenerated(X509Certificate cert, PrivateKey key, String subjectDn,
                                               String issuerDn) throws Exception {
        return new GeneratedCertificate(
                toPem(cert),
                toPem(key),
                colonHex(cert.getSerialNumber()),
                cert.getNotBefore().toInstant(),
                cert.getNotAfter().toInstant(),
                subjectDn,
                issuerDn,
                cert.getSigAlgName().toUpperCase(Locale.ROOT));
    }

    /** A serial number as colon-separated lower-case hex byte pairs. */
    public static String colonHex(BigInteger serial) {
        String hex = serial.toString(16);
        if (hex.length() % 2 == 1) {
            hex = "0" + hex;
        }
        return String.join(":", hex.split("(?<=\\G..)"));
    }

    /** A new key pair of {@code keyAlgorithm}. */
    protected KeyPair generateKeyPair(TlsKeyAlgorithm keyAlgorithm) throws Exception {
        KeyPairGenerator keyGen;
        if ("EC".equals(keyAlgorithm.getAlgorithm())) {
            keyGen = KeyPairGenerator.getInstance("EC");
            keyGen.initialize(new ECGenParameterSpec(keyAlgorithm.getCurveName()), SECURE_RANDOM);
        } else {
            keyGen = KeyPairGenerator.getInstance("RSA");
            keyGen.initialize(keyAlgorithm.getKeySize(), SECURE_RANDOM);
        }
        return keyGen.generateKeyPair();
    }

    /**
     * Creates the appropriate {@link GeneralName} for a SAN entry.
     * IP addresses (IPv4 and IPv6) use {@code GeneralName.iPAddress},
     * all other values use {@code GeneralName.dNSName}.
     */
    private static GeneralName toGeneralName(String san) {
        if (isIpAddress(san)) {
            try {
                String raw = stripBrackets(san);
                byte[] addr = InetAddress.getByName(raw).getAddress();
                return new GeneralName(GeneralName.iPAddress,
                        new DEROctetString(addr));
            } catch (Exception e) {
                // Only a malformed IPv6 literal reaches this: IPv4 is range-checked before it
                // gets here, and a value only arrives with a colon and a literal-shaped first
                // character, which the JDK rejects outright rather than resolving. Emitting it as a DNS
                // name keeps the name covered; dropping it would silently stop the server
                // serving that host, which fails a handshake with nothing to point at.
                LOG.debugv("Could not parse ''{0}'' as IP address, treating as DNS name", san);
                return new GeneralName(GeneralName.dNSName, san);
            }
        }
        return new GeneralName(GeneralName.dNSName, san);
    }

    /**
     * Whether a SAN value has the shape of an IP address literal. Wildcard entries are never
     * IP addresses.
     *
     * <p>This has to match the set {@link InetAddress#getByName} parses as a literal rather than
     * resolving, because anything outside that set is sent to the name service, and certificate
     * generation must not make network calls. That set is narrower than "contains a colon":
     * {@code getAllByName} only attempts a literal parse when the <em>first</em> character is an
     * ASCII hex digit or a colon, and otherwise resolves. So {@code z:1} holds a colon and is
     * still looked up.
     *
     * <p>Both halves of the colon test are load-bearing. Inside the JDK's literal branch a failed
     * IPv6 parse only throws when the value contains a colon; without one it falls through to a
     * lookup. So the value must both contain a colon and begin like a literal for the parse to be
     * guaranteed to fail closed.
     */
    public static boolean isIpAddress(String value) {
        if (value == null || value.isBlank() || value.startsWith("*")) {
            return false;
        }
        String raw = stripBrackets(value);
        return IPV4_PATTERN.matcher(raw).matches()
                || (raw.indexOf(':') >= 0 && startsLikeAnIpLiteral(raw.charAt(0)));
    }

    /**
     * The JDK's own leading-character test for "try to parse this as a literal", spelled out
     * rather than delegated.
     *
     * <p>Deliberately not {@code Character.digit(c, 16)}. {@code IPAddressUtil.digit} resolves to
     * an ASCII-only parser unless {@code jdk.net.allowAmbiguousIPAddressLiterals} is set, and its
     * own comment gives the accepted set as {@code [0-9,A-F,a-f]}. {@code Character.digit} is
     * wider: it answers 1 for the Arabic-Indic digit one, so a value like {@code ١:1} would
     * pass this check, be handed to the resolver, and be looked up after the JDK declined to read
     * it as a literal.
     *
     * <p>Being stricter than the JDK is safe in both directions. If that property ever is set,
     * this check simply routes the value to the dNSName fallback instead of the resolver.
     */
    private static boolean startsLikeAnIpLiteral(char first) {
        return first == ':'
                || (first >= '0' && first <= '9')
                || (first >= 'a' && first <= 'f')
                || (first >= 'A' && first <= 'F');
    }

    /** Unwraps the brackets an IPv6 literal may carry, e.g. {@code [::1]} to {@code ::1}. */
    private static String stripBrackets(String value) {
        return value.length() > 1 && value.startsWith("[") && value.endsWith("]")
                ? value.substring(1, value.length() - 1)
                : value;
    }

    /**
     * PEM for a certificate or key. A JDK EC private key goes out as PKCS#8 ({@code PRIVATE KEY}):
     * {@link JcaPEMWriter} would write it as a bare SEC1 structure without the curve, which neither
     * OpenSSL nor {@link Pem#parsePrivateKey} can read. RSA keys stay PKCS#1 ({@code RSA PRIVATE KEY}),
     * the form AWS IoT hands out.
     */
    public String toPem(Object obj) throws Exception {
        StringWriter sw = new StringWriter();
        try (JcaPEMWriter pemWriter = new JcaPEMWriter(sw)) {
            if (obj instanceof PrivateKey key && key instanceof ECKey) {
                pemWriter.writeObject(new PemObject("PRIVATE KEY", key.getEncoded()));
            } else {
                pemWriter.writeObject(obj);
            }
        }
        return sw.toString();
    }

    /**
     * The key algorithm of {@code publicKey}: RSA by modulus size (an unlisted size reads as
     * RSA 2048), EC by field size (an unlisted size reads as P-256). Anything else reads as RSA 2048.
     */
    public TlsKeyAlgorithm keyAlgorithmOf(PublicKey publicKey) {
        String algorithm = publicKey.getAlgorithm();
        if ("RSA".equals(algorithm)) {
            try {
                RSAPublicKey rsaKey = (RSAPublicKey) publicKey;
                int keySize = rsaKey.getModulus().bitLength();
                return switch (keySize) {
                    case 1024 -> TlsKeyAlgorithm.RSA_1024;
                    case 3072 -> TlsKeyAlgorithm.RSA_3072;
                    case 4096 -> TlsKeyAlgorithm.RSA_4096;
                    default -> TlsKeyAlgorithm.RSA_2048;
                };
            } catch (Exception e) {
                return TlsKeyAlgorithm.RSA_2048;
            }
        } else if ("EC".equals(algorithm)) {
            try {
                ECPublicKey ecKey = (ECPublicKey) publicKey;
                int fieldSize = ecKey.getParams().getCurve().getField().getFieldSize();
                return switch (fieldSize) {
                    case 384 -> TlsKeyAlgorithm.EC_secp384r1;
                    case 521 -> TlsKeyAlgorithm.EC_secp521r1;
                    default -> TlsKeyAlgorithm.EC_prime256v1;
                };
            } catch (Exception e) {
                return TlsKeyAlgorithm.EC_prime256v1;
            }
        }
        return TlsKeyAlgorithm.RSA_2048;
    }
}
