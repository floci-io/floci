package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateDetails;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.CertificateType;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.apigateway.model.ClientCertificate;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker.ClientIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The certificates a stage presents to its HTTP backends: the ones API Gateway generates, and those of ACM a stage
 * names by ARN.
 */
@ApplicationScoped
public class ApiGatewayClientCertificateService {

    private static final Logger LOG = Logger.getLogger(ApiGatewayClientCertificateService.class);

    private static final String INVALID_ID = "Invalid client certificate id specified";
    private static final int ID_LENGTH = 6;
    private static final Duration VALIDITY = Duration.ofDays(365);
    /** Subject and issuer of every certificate API Gateway generates. */
    private static final String DISTINGUISHED_NAME = "C=US,L=Seattle,CN=ApiGateway";
    private static final int SERIAL_BITS = 63;
    private static final int MAX_CHAIN_LENGTH = 5;
    private static final String CLIENT_AUTH = "TLS_WEB_CLIENT_AUTHENTICATION";
    /** What ACM reads from a certificate without the extension, which restricts nothing. */
    private static final String NO_EXTENDED_KEY_USAGE = "NONE";
    private static final List<String> CLIENT_KEY_USAGES = List.of("DIGITAL_SIGNATURE", "KEY_AGREEMENT", "ANY");

    private final AccountAwareStorageBackend<ClientCertificate> certificates;
    private final AcmService acmService;
    private final Clock clock;

    @Inject
    public ApiGatewayClientCertificateService(StorageFactory storageFactory, AcmService acmService, Clock clock) {
        this.certificates = storageFactory.create("apigateway", "apigateway-client-certificates.json",
                new TypeReference<Map<String, ClientCertificate>>() {});
        this.acmService = acmService;
        this.clock = clock;
    }

    public synchronized ClientCertificate generate(String region, String description, Map<String, String> tags) {
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags);
        Instant created = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expires = created.plus(VALIDITY);
        String id;
        do {
            id = UUID.randomUUID().toString().substring(0, ID_LENGTH);
        } while (certificates.get(key(region, id)).isPresent());
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keys = generator.generateKeyPair();
            ClientCertificate certificate = new ClientCertificate(id, ApiGatewayService.emptyToNull(description),
                    pem("CERTIFICATE", selfSigned(keys, created, expires)),
                    pem("PRIVATE KEY", keys.getPrivate().getEncoded()),
                    created.getEpochSecond(), expires.getEpochSecond(), tags);
            certificates.put(key(region, id), certificate);
            LOG.infov("Generated client certificate {0}", id);
            return certificate;
        } catch (GeneralSecurityException | OperatorCreationException | IOException e) {
            throw new IllegalStateException("Cannot generate a client certificate", e);
        }
    }

    public ClientCertificate get(String region, String id) {
        return certificates.get(key(region, id)).orElseThrow(() -> new AwsException("NotFoundException", INVALID_ID, 404));
    }

    List<ClientCertificate> list(String region) {
        String prefix = key(region, "");
        return certificates.scan(key -> key.startsWith(prefix));
    }

    public synchronized ClientCertificate setDescription(String region, String id, String description) {
        return store(region, get(region, id).withDescription(ApiGatewayService.emptyToNull(description)));
    }

    /** Removes the certificate; the caller has made sure that no stage uses it. */
    synchronized void delete(String region, String id) {
        certificates.delete(key(region, id));
    }

    synchronized void tag(String region, String id, Map<String, String> tags) {
        Map<String, String> merged = new HashMap<>(get(region, id).tags());
        merged.putAll(tags);
        replaceTags(region, id, merged);
    }

    synchronized void untag(String region, String id, List<String> tagKeys) {
        Map<String, String> remaining = new HashMap<>(get(region, id).tags());
        tagKeys.forEach(remaining::remove);
        replaceTags(region, id, remaining);
    }

    public synchronized void replaceTags(String region, String id, Map<String, String> tags) {
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags);
        store(region, get(region, id).withTags(tags));
    }

    /** The tags of a certificate of {@code account}, none when it has no such certificate. */
    Map<String, String> storedTags(String account, String region, String id) {
        return AccountAwareStorageBackend.readInAccount(certificates, account, key(region, id))
                .map(ClientCertificate::tags).orElse(Map.of());
    }

    /**
     * Runs {@code write}, which gives a stage the certificate {@code certificateId} names, a generated one or an ACM
     * one, after refusing one a stage cannot use. An ACM certificate cannot be deleted in between.
     */
    void assign(String region, String certificateId, Runnable write) {
        if (!AwsArnUtils.looksLikeArn(certificateId)) {
            if (certificates.get(key(region, certificateId)).isEmpty()) {
                throw invalid(INVALID_ID);
            }
            write.run();
            return;
        }
        acmService.supplyWithCertificatesHeld(() -> {
            requireClientCertificate(acmCertificate(region, certificateId));
            write.run();
            return null;
        });
    }

    /** What a stage using {@code certificateId} presents to a backend that asks for a certificate. */
    ClientIdentity identity(String region, String certificateId) {
        if (!AwsArnUtils.looksLikeArn(certificateId)) {
            ClientCertificate certificate = get(region, certificateId);
            return new ClientIdentity(certificate.certificatePem(), certificate.privateKeyPem());
        }
        Certificate certificate = acmCertificate(region, certificateId);
        String chain = certificate.getCertificateChain();
        return new ClientIdentity(chain == null ? certificate.getCertificateBody()
                : certificate.getCertificateBody().stripTrailing() + "\n" + chain, certificate.getPrivateKey());
    }

    private Certificate acmCertificate(String region, String arn) {
        try {
            Certificate certificate = acmService.describeCertificate(arn, region);
            if (arn.equals(certificate.getArn())) {
                return certificate;
            }
        } catch (AwsException e) {
            LOG.debugv("ACM has no certificate {0}: {1}", arn, e.getMessage());
        }
        throw invalid("Certificate does not exist or is not owned by the caller's account.");
    }

    /** The requirements the developer guide lists for an ACM client certificate. */
    private void requireClientCertificate(Certificate certificate) {
        if (certificate.getStatus() != CertificateStatus.ISSUED) {
            throw invalid("ACM certificate must be in ISSUED status, but found " + certificate.getStatus() + ".");
        }
        if (certificate.getType() == CertificateType.AMAZON_ISSUED) {
            throw invalid("ACM public certificates are not supported for backend client authentication.");
        }
        Instant now = clock.instant();
        if (now.isBefore(certificate.getNotBefore()) || now.isAfter(certificate.getNotAfter())) {
            throw invalid("ACM certificate must be within its validity period.");
        }
        if (certificate.getKeyAlgorithm() == KeyAlgorithm.RSA_1024) {
            throw invalid("ACM certificate key algorithm " + certificate.getKeyAlgorithm().getAwsName()
                    + " is not supported.");
        }
        String chain = certificate.getCertificateChain();
        if (chain != null && Pem.parseCertificates(chain).size() + 1 > MAX_CHAIN_LENGTH) {
            throw invalid("ACM certificate chain can have at most " + MAX_CHAIN_LENGTH + " certificates.");
        }
        CertificateDetails details = CertificateDetails.of(certificate);
        List<CertificateDetails.KeyPurpose> purposes = details.extendedKeyUsages();
        if (purposes.stream().noneMatch(purpose ->
                CLIENT_AUTH.equals(purpose.name()) || NO_EXTENDED_KEY_USAGE.equals(purpose.name()))) {
            throw invalid("ACM certificate Extended Key Usage must include clientAuth when present, but found "
                    + purposes.stream().map(purpose -> "{Name: " + purpose.name() + ",OID: " + purpose.oid() + "}")
                            .collect(Collectors.joining(", ", "[", "].")));
        }
        List<String> usages = details.keyUsages();
        if (usages.stream().noneMatch(CLIENT_KEY_USAGES::contains)) {
            throw invalid("ACM certificate Key Usage must include digitalSignature or keyAgreement when present, "
                    + "but found " + usages.stream().map(usage -> "{Name: " + usage + "}")
                            .collect(Collectors.joining(", ", "[", "].")));
        }
    }

    private ClientCertificate store(String region, ClientCertificate certificate) {
        certificates.put(key(region, certificate.id()), certificate);
        return certificate;
    }

    /** Signs a certificate without extensions, as AWS's are, so a backend can trust it by itself. */
    private static byte[] selfSigned(KeyPair keys, Instant notBefore, Instant notAfter)
            throws OperatorCreationException, IOException {
        X500Name name = new X500Name(DISTINGUISHED_NAME);
        return new JcaX509v3CertificateBuilder(name, new BigInteger(SERIAL_BITS, new SecureRandom()),
                Date.from(notBefore), Date.from(notAfter), name, keys.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())).getEncoded();
    }

    private static String pem(String label, byte[] encoded) {
        String body = Base64.getMimeEncoder(64, "\r\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(encoded);
        return "-----BEGIN " + label + "-----\r\n" + body + "\r\n-----END " + label + "-----";
    }

    private static AwsException invalid(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }
}
