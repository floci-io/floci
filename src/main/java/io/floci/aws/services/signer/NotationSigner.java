package io.floci.aws.services.signer;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import io.floci.aws.services.signer.model.SigningJob;
import io.floci.aws.services.signer.model.SigningProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.bouncycastle.asn1.x500.X500Name;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Signs a payload into the envelope AWS Signer answers: a flattened JWS of the Notary Project's
 * {@code notary.x509.signingAuthority} scheme. The certificate chain ends at Floci's local CA, which a verifier trusts
 * in the place of AWS Signer's root.
 */
@ApplicationScoped
public class NotationSigner {

    static final String PAYLOAD_FORMAT = "application/vnd.cncf.notary.payload.v1+json";
    static final String PROFILE_VERSION = "com.amazonaws.signer.signingProfileVersion";
    static final String SIGNING_JOB = "com.amazonaws.signer.signingJob";

    private static final String EXPIRY = "io.cncf.notary.expiry";
    private static final String SIGNING_TIME = "io.cncf.notary.authenticSigningTime";
    private static final String PLUGIN = "io.cncf.notary.verificationPlugin";
    private static final String SCHEME = "io.cncf.notary.signingScheme";
    private static final List<String> CRITICAL = List.of(EXPIRY, SIGNING_TIME, PLUGIN, PROFILE_VERSION, SIGNING_JOB,
            SCHEME);
    private static final X500Name SUBJECT = new X500Name(
            "C=US,ST=WA,L=Seattle,O=AWS,OU=AWS Cryptography,CN=AWS Signer");
    /** AWS's signing certificates last three days and an hour. */
    private static final long CERTIFICATE_HOURS = 73;

    private final Supplier<FlociCertificateAuthority> authority;
    private final TlsCertificateGenerator certificates = new TlsCertificateGenerator();
    private final ObjectMapper objectMapper;

    @Inject
    public NotationSigner(Instance<FlociCertificateAuthority> authority, ObjectMapper objectMapper) {
        this(authority::get, objectMapper);
    }

    NotationSigner(Supplier<FlociCertificateAuthority> authority, ObjectMapper objectMapper) {
        this.authority = authority;
        this.objectMapper = objectMapper;
    }

    /** The two attributes AWS both signs and answers next to the signature. */
    static Map<String, String> metadata(SigningProfile profile, SigningJob job) {
        return Map.of(PROFILE_VERSION, profile.getProfileVersionArn(), SIGNING_JOB, job.getJobArn());
    }

    /** The CA the certificates come from. Its first use creates it, so get it before the job it has to be valid for. */
    FlociCertificateAuthority authority() {
        return authority.get();
    }

    /** The envelope of {@code payload}, signed by a certificate of {@code root} from the job's creation to its expiry. */
    byte[] sign(byte[] payload, SigningProfile profile, SigningJob job, FlociCertificateAuthority root) {
        ObjectNode header = objectMapper.createObjectNode();
        header.put(EXPIRY, Instant.ofEpochSecond(job.getSignatureExpiresAt()).toString());
        ArrayNode critical = header.putArray("crit");
        CRITICAL.forEach(critical::add);
        header.put(SIGNING_TIME, Instant.ofEpochSecond(job.getCreatedAt()).toString());
        header.put("cty", PAYLOAD_FORMAT);
        header.put(PLUGIN, "com.amazonaws.signer.notation.plugin");
        metadata(profile, job).forEach(header::put);
        header.put("alg", "ES384");
        header.put(SCHEME, "notary.x509.signingAuthority");
        try {
            KeyPairGenerator keys = KeyPairGenerator.getInstance("EC");
            keys.initialize(new ECGenParameterSpec("secp384r1"));
            KeyPair key = keys.generateKeyPair();
            Instant notBefore = Instant.ofEpochSecond(job.getCreatedAt());
            X509Certificate leaf = certificates.signCertificate(SUBJECT, key.getPublic(),
                    X500Name.getInstance(root.certificate().getSubjectX500Principal().getEncoded()), root.key(),
                    List.of(), false, TlsCertificateGenerator.LeafUsage.CODE_SIGNING, notBefore,
                    notBefore.plus(CERTIFICATE_HOURS, ChronoUnit.HOURS), root.certificate().getPublicKey());

            String[] parts = CompactJws.sign(objectMapper.writeValueAsBytes(header), payload, key.getPrivate(),
                    "SHA384withECDSAinP1363Format").split("\\.");
            ObjectNode envelope = objectMapper.createObjectNode();
            envelope.put("payload", parts[1]);
            envelope.put("signature", parts[2]);
            ArrayNode chain = envelope.putObject("header").putArray("x5c");
            for (X509Certificate certificate : List.of(leaf, root.certificate())) {
                chain.add(Base64.getEncoder().encodeToString(certificate.getEncoded()));
            }
            envelope.put("protected", parts[0]);
            return objectMapper.writeValueAsBytes(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the payload", e);
        }
    }
}
