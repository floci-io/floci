package io.floci.aws.services.kms;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConditionSpelling;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.cert.CertPathValidator;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reads the signed attestation document a request's {@code Recipient} carries, from an AWS Nitro Enclave or NitroTPM:
 * a COSE_Sign1 structure over a CBOR document, whose certificate chains to the AWS Nitro Attestation PKI's root. What
 * a document holds, how long it is valid and the root come from the generated {@code kms-request-shapes.json}
 * ({@link KmsRequestShapes#attestation}).
 *
 * <p>A document is read only once its chain, its signature and its age are verified, as the Nitro Enclaves and EC2 user
 * guides describe, so neither a condition key nor the key a response is encrypted under is ever taken from one that
 * is not. AWS signs with no root but its own; {@code floci.services.kms.attestation.trusted-root-certificates-path}
 * names further ones to trust, for a document made where there is no Nitro hardware.</p>
 */
@ApplicationScoped
public class KmsAttestationDocuments implements RequestConditionSpelling {

    private static final Logger LOG = Logger.getLogger(KmsAttestationDocuments.class);
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final ObjectReader ONE_VALUE = CBOR.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    // The label of the algorithm in a COSE header, and the context of a COSE_Sign1 signature (RFC 9052).
    private static final String COSE_ALGORITHM = "1";
    private static final String COSE_SIGNATURE_CONTEXT = "Signature1";
    /** The register AWS maps to the service that signed an enclave's image. */
    private static final String SERVICE_REGISTER = "8";
    /** The JCA name of each COSE signature algorithm a document may be signed with (RFC 9053). */
    private static final Map<Integer, String> SIGNATURES = Map.of(-35, "SHA384withECDSAinP1363Format");

    /**
     * A verified document: its fields as the condition key table names them, and the key a response is encrypted under,
     * null where the document holds none.
     */
    record Verified(ObjectNode fields, RSAPublicKey recipientKey) {
    }

    private final Set<TrustAnchor> trustedRoots;
    private final Map<String, String> serviceNames;
    private final Clock clock;

    @Inject
    public KmsAttestationDocuments(EmulatorConfig config) {
        this(configuredRoots(config.services().kms().attestation().trustedRootCertificatesPath()),
                config.services().kms().attestation().pcr8ServiceNames(), Clock.systemUTC());
    }

    KmsAttestationDocuments(List<X509Certificate> additionalRoots, Map<String, String> serviceNames, Clock clock) {
        List<X509Certificate> roots = new ArrayList<>(additionalRoots);
        roots.addAll(certificates(KmsRequestShapes.attestation().rootCertificate(), "the AWS Nitro root certificate"));
        this.trustedRoots = roots.stream().map(root -> new TrustAnchor(root, null)).collect(Collectors.toSet());
        Map<String, String> byRegister = new HashMap<>();
        serviceNames.forEach((register, service) -> byRegister.put(register.toLowerCase(Locale.ROOT), service));
        this.serviceNames = Map.copyOf(byRegister);
        this.clock = clock;
    }

    @Override
    public String namespace() {
        return "kms";
    }

    @Override
    public String spell(String shape, String value) {
        return value;
    }

    /** The verified attestation document {@code text} gives in base64; a missing node for one KMS refuses. */
    @Override
    public Optional<JsonNode> document(String shape, String text) {
        if (!KmsRequestShapes.attestation().shape().equals(shape)) {
            return Optional.empty();
        }
        // The longest text a document KMS takes encodes to: a longer one is not decoded.
        if (text.length() > (KmsRequestShapes.attestation().length().max() + 2) / 3 * 4) {
            return Optional.of(MissingNode.getInstance());
        }
        try {
            return Optional.of(verify(Base64.getDecoder().decode(text)).fields());
        } catch (IllegalArgumentException | AwsException e) {
            LOG.debugv("No condition key is read from an attestation document KMS refuses: {0}", e.getMessage());
            return Optional.of(MissingNode.getInstance());
        }
    }

    /**
     * The document {@code signed} holds, once its structure, certificate chain, signature and age are verified; any
     * other is refused with a ValidationException. An API request verifies a
     * document once ({@link KmsAttestationReads}).
     */
    Verified verify(byte[] signed) {
        return KmsAttestationReads.verified(signed, () -> verifyDocument(signed));
    }

    private Verified verifyDocument(byte[] signed) {
        KmsRequestShapes.Attestation rules = KmsRequestShapes.attestation();
        if (signed.length > rules.length().max()) {
            throw refused("it is too long");
        }
        JsonNode envelope = decode(signed);
        if (!envelope.isArray() || envelope.size() != 4) {
            throw refused("it is not a COSE_Sign1 structure");
        }
        byte[] header = bytes(envelope.get(0), "protected header");
        byte[] payload = bytes(envelope.get(2), "payload");
        byte[] signature = bytes(envelope.get(3), "signature");
        JsonNode document = decode(payload);
        String registers = checkFields(document, rules);
        int algorithm = JsonNodes.asInt(decode(header).path(COSE_ALGORITHM), 0);
        if (algorithm != rules.signatureAlgorithm()) {
            throw refused("it is not signed with ECDSA and SHA-384");
        }
        Instant now = clock.instant();
        X509Certificate signer = verifyChain(document, now);
        verifySignature(signer, algorithm, header, payload, signature);
        long age = age(JsonNodes.asLong(document.path("timestamp"), 0L), now, rules);
        return new Verified(fields(document, registers, age, rules), recipientKey(document.path("public_key")));
    }

    private static JsonNode decode(byte[] cbor) {
        try {
            JsonNode value = ONE_VALUE.readValue(cbor);
            if (value != null) {
                return value;
            }
        } catch (JacksonException e) {
            LOG.debugv(e, "An attestation document is not CBOR");
        }
        throw refused("it is not valid CBOR");
    }

    /** Checks the fields the guides give a document, and gives the one holding this document's registers. */
    private static String checkFields(JsonNode document, KmsRequestShapes.Attestation rules) {
        List<String> held = rules.registers().stream().filter(document::has).toList();
        if (!document.isObject() || held.size() != 1) {
            throw refused("it holds no one map of platform configuration registers");
        }
        for (String field : rules.required()) {
            if (!document.hasNonNull(field)) {
                throw refused("it has no " + field);
            }
        }
        if (!document.path("module_id").isString() || JsonNodes.asText(document.path("module_id")).isEmpty()
                || !document.path("timestamp").isIntegralNumber()
                || JsonNodes.asLong(document.path("timestamp"), 0L) <= 0
                || !rules.digest().equals(JsonNodes.asText(document.path("digest"), null))) {
            throw refused("its module_id, timestamp or digest is not valid");
        }
        JsonNode bundle = document.path("cabundle");
        if (!bundle.isArray() || bundle.isEmpty()) {
            throw refused("its cabundle holds no certificate");
        }
        bundle.forEach(certificate -> sized(certificate, rules.certificateLength(), "cabundle"));
        sized(document.path("certificate"), rules.certificateLength(), "certificate");
        for (String field : rules.optional()) {
            if (document.hasNonNull(field)) {
                sized(document.path(field), rules.dataLength(), field);
            }
        }
        JsonNode registers = document.path(held.getFirst());
        if (!registers.isObject() || registers.isEmpty()) {
            throw refused("it holds no platform configuration register");
        }
        for (Map.Entry<String, JsonNode> register : registers.properties()) {
            if (!isRegister(register.getKey(), rules.lastRegister())
                    || !rules.registerLengths().contains(bytes(register.getValue(), held.getFirst()).length)) {
                throw refused("its platform configuration register " + register.getKey() + " is not valid");
            }
        }
        return held.getFirst();
    }

    private static boolean isRegister(String index, int last) {
        return index.matches("0|[1-9][0-9]?") && Integer.parseInt(index) <= last;
    }

    private static void sized(JsonNode value, KmsRequestShapes.Range length, String field) {
        int size = bytes(value, field).length;
        if (size < length.min() || size > length.max()) {
            throw refused("its " + field + " is not of a valid length");
        }
    }

    private static byte[] bytes(JsonNode value, String field) {
        if (value == null || !value.isBinary()) {
            throw refused("its " + field + " is not a byte string");
        }
        return value.binaryValue();
    }

    /**
     * The document's certificate, once it chains to a trusted root through the document's CA bundle, which starts at
     * the root, every one valid at {@code now}. The certificate has to be one that signs data and is no CA's.
     */
    private X509Certificate verifyChain(JsonNode document, Instant now) {
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            X509Certificate signer = certificate(factory, document.path("certificate"));
            X509Certificate root = certificate(factory, document.path("cabundle").get(0));
            if (trustedRoots.stream().noneMatch(trusted -> trusted.getTrustedCert().equals(root))) {
                throw refused("its certificate chain does not start at a trusted root");
            }
            root.checkValidity(Date.from(now));
            List<X509Certificate> path = new ArrayList<>();
            path.add(signer);
            for (int i = document.path("cabundle").size() - 1; i > 0; i--) {
                path.add(certificate(factory, document.path("cabundle").get(i)));
            }
            PKIXParameters parameters = new PKIXParameters(Set.of(new TrustAnchor(root, null)));
            parameters.setRevocationEnabled(false);
            parameters.setDate(Date.from(now));
            CertPathValidator.getInstance("PKIX").validate(factory.generateCertPath(path), parameters);
            boolean[] usage = signer.getKeyUsage();
            if (usage == null || !usage[0] || signer.getBasicConstraints() != -1) {
                throw refused("its certificate is not one that signs documents");
            }
            return signer;
        } catch (GeneralSecurityException e) {
            LOG.debugv(e, "An attestation document's certificate chain is not valid");
            throw refused("its certificate chain is not valid");
        }
    }

    private static X509Certificate certificate(CertificateFactory factory, JsonNode encoded)
            throws GeneralSecurityException {
        return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(encoded.binaryValue()));
    }

    private static void verifySignature(X509Certificate signer, int algorithm, byte[] header, byte[] payload,
                                        byte[] signature) {
        // The Sig_structure a COSE_Sign1 signature covers: its context, the header, no external data, the payload.
        ArrayNode signed = CBOR.createArrayNode();
        signed.add(COSE_SIGNATURE_CONTEXT).add(header).add(new byte[0]).add(payload);
        try {
            Signature verifier = Signature.getInstance(SIGNATURES.get(algorithm));
            verifier.initVerify(signer.getPublicKey());
            verifier.update(CBOR.writeValueAsBytes(signed));
            if (verifier.verify(signature)) {
                return;
            }
        } catch (GeneralSecurityException e) {
            LOG.debugv(e, "An attestation document's signature could not be verified");
        }
        throw refused("its signature is not valid");
    }

    /**
     * The document's age in whole seconds, rounded down, and zero for one signed slightly in the future; one too far
     * in the future or too old is refused.
     */
    private static long age(long timestamp, Instant now, KmsRequestShapes.Attestation rules) {
        long age = now.toEpochMilli() - timestamp;
        if (-age > rules.allowedSkewSeconds() * 1000L) {
            throw refused("its timestamp is in the future");
        }
        if (age >= rules.refusedAgeSeconds() * 1000L) {
            throw refused("it has expired");
        }
        return Math.max(0, age) / 1000;
    }

    private ObjectNode fields(JsonNode document, String registers, long age, KmsRequestShapes.Attestation rules) {
        ObjectNode fields = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode held = fields.putObject(registers);
        document.path(registers).properties().forEach(register ->
                held.put(register.getKey(), HexFormat.of().formatHex(register.getValue().binaryValue())));
        fields.put(rules.age(), age);
        // AWS maps the values of PCR8, the hash of the certificate an enclave's image is signed with, and publishes
        // none: the mapping is the configured one.
        String service = rules.registers().getFirst().equals(registers)
                ? serviceNames.get(JsonNodes.asText(held.path(SERVICE_REGISTER), "")) : null;
        if (service != null) {
            fields.putObject(rules.serviceNames()).put(SERVICE_REGISTER, service);
        }
        return fields;
    }

    private static RSAPublicKey recipientKey(JsonNode encoded) {
        if (!encoded.isBinary()) {
            return null;
        }
        try {
            return (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(encoded.binaryValue()));
        } catch (GeneralSecurityException e) {
            LOG.debugv(e, "An attestation document's public key is not an RSA key");
            throw refused("its public_key is not a DER-encoded RSA public key");
        }
    }

    private static AwsException refused(String reason) {
        return new AwsException("ValidationException", "The attestation document is not valid: " + reason + ".", 400);
    }

    private static List<X509Certificate> configuredRoots(Optional<String> path) {
        if (path.isEmpty() || path.get().isBlank()) {
            return List.of();
        }
        try {
            return certificates(Files.readString(Path.of(path.get())), path.get());
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the trusted attestation root certificates at "
                    + path.get(), e);
        }
    }

    private static List<X509Certificate> certificates(String pem, String source) {
        try (InputStream in = new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII))) {
            List<X509Certificate> certificates = new ArrayList<>();
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                certificates.add((X509Certificate) certificate);
            }
            if (certificates.isEmpty()) {
                throw new IllegalStateException(source + " holds no certificate");
            }
            return certificates;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(source + " holds no valid certificate", e);
        }
    }
}
