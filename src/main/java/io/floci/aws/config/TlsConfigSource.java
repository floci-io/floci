package io.floci.aws.config;

import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.Pem;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import org.bouncycastle.asn1.x509.Extension;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A MicroProfile {@link ConfigSource} that dynamically provides Quarkus TLS/SSL
 * configuration when {@code floci.tls.enabled=true}.
 *
 * <p>
 * This runs <em>before</em> the Quarkus HTTP server starts, which is critical
 * because Quarkus reads {@code quarkus.http.ssl.*} properties during server
 * initialization. A CDI {@code @Startup} bean or {@code StartupEvent} observer
 * would be too late.
 *
 * <p>
 * When TLS is enabled without a user certificate, the server certificate is a leaf issued by
 * {@link FlociCertificateAuthority} and persisted under {@code {persistent-path}/tls/}. Clients
 * trust the CA ({@code floci-root-ca.crt}, or {@code GET /_floci/ca.pem}), never the leaf.
 *
 * <p>
 * It also writes {@link ContainerCaBundle}, the trust bundle every container Floci launches
 * receives, next to the certificates.
 *
 * <p>
 * Both HTTP and HTTPS are served simultaneously (LocalStack parity).
 */
public class TlsConfigSource implements ConfigSource {

    private static final Logger LOG = Logger.getLogger(TlsConfigSource.class);

    static final String NAME = "FlociTlsConfigSource";

    /**
     * Internal ports Quarkus binds when TLS is enabled. {@link TlsProxyServer} listens on the
     * public Floci port and routes to these by protocol, so the two classes must agree; they are
     * declared here, next to the properties that set them, and referenced from the proxy.
     */
    static final int HTTP_INTERNAL_PORT = 4510;
    static final int HTTPS_INTERNAL_PORT = 4511;

    private static final String SERVER_CERT_NAME = "floci-server.crt";
    private static final String SERVER_KEY_NAME = "floci-server.key";
    private static final String SERVER_METADATA_NAME = "floci-server.metadata.json";
    private static final String TLS_DIR = "tls";
    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();

    // host.docker.internal: how Lambda containers reach Floci when it runs on the host (not in a container).
    // A wildcard SAN covers one label, so every two-label service form needs its own entry.
    // Package-private so the tests assert against this list instead of copying it.
    static final List<String> DEFAULT_SAN_HOSTNAMES = defaultSanHostnames();

    private static List<String> defaultSanHostnames() {
        List<String> sans = new ArrayList<>(List.of(
                "localhost", "127.0.0.1", "0.0.0.0", "*.localhost",
                "localhost.floci.io", "*.localhost.floci.io",
                "*.execute-api.localhost.floci.io",
                "*.execute-api.localhost.localstack.cloud",
                "*.cloudfront.localhost.floci.io", "*.cloudfront.localhost",
                "*.emrappui.localhost.floci.io", "*.emrappui.localhost",
                "*.emr-trino.localhost.floci.io", "*.emr-trino.localhost",
                "*.emr-presto.localhost.floci.io", "*.emr-presto.localhost",
                "*.emr-serverless-ui.localhost.floci.io", "*.emr-serverless-ui.localhost",
                "host.docker.internal"));
        for (String region : AwsRegions.KNOWN_IDS.stream().sorted().toList()) {
            sans.add("*.dkr.ecr." + region + ".localhost.floci.io");
        }
        return List.copyOf(sans);
    }

    /** Default endpoint names shared by HTTP and service-specific TLS listeners. */
    public static List<String> defaultEndpointHostnames() {
        return DEFAULT_SAN_HOSTNAMES.stream().filter(host -> !host.contains("*")).toList();
    }

    private static volatile Path resolvedTlsDir;

    private final Map<String, String> properties = new HashMap<>();

    /**
     * The TLS directory the most recent bootstrap used, or null when that bootstrap ran with TLS
     * off. With a user-provided certificate it holds the container CA bundle and, once
     * {@code GET /_floci/ca.pem} is called, the local CA; in self-signed mode the CA and the leaf
     * as well. Reset on every construction so a later boot in the same JVM never sees a stale
     * value.
     */
    static Path resolvedTlsDir() {
        return resolvedTlsDir;
    }

    public TlsConfigSource() {
        resolvedTlsDir = null;
        String enabled = resolveProperty("floci.tls.enabled", "false");
        if (!"true".equalsIgnoreCase(enabled)) {
            LOG.debug("TLS disabled, TlsConfigSource inactive");
            return;
        }

        String certPath = resolveProperty("floci.tls.cert-path", "");
        String keyPath = resolveProperty("floci.tls.key-path", "");
        String selfSigned = resolveProperty("floci.tls.self-signed", "true");
        String persistentPath = resolveProperty("floci.storage.persistent-path", HostDataDir.persistentPathDefault());
        Path tlsDir = Path.of(persistentPath, TLS_DIR);
        resolvedTlsDir = tlsDir;

        Path trustAnchor;
        if (!certPath.isBlank() && !keyPath.isBlank()) {
            validateFileExists(certPath, "TLS certificate");
            validateFileExists(keyPath, "TLS private key");
            LOG.infov("TLS: using user-provided certificate: {0}", certPath);
            trustAnchor = Path.of(certPath);
        } else if ("true".equalsIgnoreCase(selfSigned)) {
            Path certFile = tlsDir.resolve(SERVER_CERT_NAME);
            Path keyFile = tlsDir.resolve(SERVER_KEY_NAME);
            FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(tlsDir);
            trustAnchor = ca.certificatePath();

            if (Files.exists(certFile) && Files.exists(keyFile)) {
                List<String> currentHostnames = configuredSanHostnames();

                // Regenerate when the hostname config changed, when the existing leaf was not
                // issued by the current CA (a pre-CA self-signed cert, or the CA was regenerated),
                // or when it is outside its validity window (the leaf lives 365 days, dev data
                // directories longer).
                if (hostnameConfigChanged(tlsDir, currentHostnames) || !isValidLocalLeaf(ca, certFile)) {
                    generateServerCert(tlsDir, certFile, keyFile, ca);
                } else {
                    LOG.infov("TLS: reusing existing server certificate: {0}", certFile);
                }
            } else {
                generateServerCert(tlsDir, certFile, keyFile, ca);
            }

            certPath = certFile.toAbsolutePath().toString();
            keyPath = keyFile.toAbsolutePath().toString();
        } else {
            throw new IllegalStateException(
                    "TLS enabled but no certificate provided and self-signed generation disabled. "
                            + "Set FLOCI_TLS_CERT_PATH + FLOCI_TLS_KEY_PATH, or enable FLOCI_TLS_SELF_SIGNED.");
        }

        writeContainerCaBundle(tlsDir, trustAnchor);

        // The default entry of the Quarkus TLS registry. The HTTP server reads it when no
        // quarkus.http.tls-configuration-name is set, and the registry can reload it at runtime.
        properties.put("quarkus.tls.key-store.pem.0.cert", certPath);
        properties.put("quarkus.tls.key-store.pem.0.key", keyPath);
        // When TLS is enabled, Quarkus HTTP and HTTPS run on internal ports.
        // A TlsProxyServer (NetServer) listens on the public Floci port (4566)
        // and does protocol detection to route HTTP and HTTPS to the correct backend.
        properties.put("quarkus.http.insecure-requests", "enabled");
        properties.put("quarkus.http.host", "127.0.0.1");
        properties.put("quarkus.http.port", String.valueOf(HTTP_INTERNAL_PORT));
        properties.put("quarkus.http.ssl-port", String.valueOf(HTTPS_INTERNAL_PORT));

        LOG.infov("TLS: HTTPS enabled, proxy will listen on port {0} (HTTP+HTTPS), cert={1}",
                resolveProperty("floci.port", "4566"), certPath);
    }

    @Override
    public int getOrdinal() {
        // Higher than application.yml (250) so TLS properties take precedence
        return 300;
    }

    @Override
    public Set<String> getPropertyNames() {
        return properties.keySet();
    }

    @Override
    public String getValue(String propertyName) {
        return properties.get(propertyName);
    }

    @Override
    public String getName() {
        return NAME;
    }

    /**
     * Resolves a property from system properties or environment variables.
     * Environment variable names follow the MicroProfile convention:
     * {@code floci.tls.enabled} → {@code FLOCI_TLS_ENABLED}.
     */
    private static String resolveProperty(String key, String defaultValue) {
        // 1. System property (highest priority)
        String value = System.getProperty(key);
        if (value != null && !value.isBlank())
            return value;

        // 2. Environment variable (underscore + uppercase)
        String envKey = key.replace('.', '_').replace('-', '_').toUpperCase();
        value = System.getenv(envKey);
        if (value != null && !value.isBlank())
            return value;

        // 3. A LocalStack variable that means the same thing (USE_SSL, CUSTOM_SSL_CERT_PATH)
        value = LocalStackParity.forCurrentEnvironment().get(key);
        if (value != null && !value.isBlank())
            return value;

        return defaultValue;
    }

    /**
     * Whether {@code floci.dns.spoof-aws-endpoints} is set where this source can read it (system
     * property or environment variable). It cannot see application.yml, so a flag set only there
     * leaves the certificate without the AWS SANs.
     */
    public static boolean spoofAwsEndpointsVisibleToTls() {
        return "true".equalsIgnoreCase(resolveProperty("floci.dns.spoof-aws-endpoints", "false"));
    }

    /** Whether {@code floci.tls.enabled} is set where this source can read it. */
    public static boolean tlsEnabledVisibleToTls() {
        return "true".equalsIgnoreCase(resolveProperty("floci.tls.enabled", "false"));
    }

    /**
     * The full SAN list the server certificate must cover for the current configuration:
     * defaults, custom hostnames, and the AWS endpoint wildcards when
     * {@code floci.dns.spoof-aws-endpoints} is enabled. Used both for generation and for the
     * change detection that triggers regeneration, so flipping the spoof flag regenerates the
     * certificate.
     */
    private List<String> configuredSanHostnames() {
        List<String> sans = new ArrayList<>(DEFAULT_SAN_HOSTNAMES);
        sans.addAll(extractCustomHostnames());
        sans.addAll(awsSpoofSans());
        return sans;
    }

    /**
     * The suffixes floci.dns.spoof-aws-endpoints intercepts, shared by the embedded DNS server and
     * the certificate SANs: every partition's DNS and dual-stack suffix. Each covers the suffix
     * itself and its subdomains at any depth, so explicit SDK endpoints like
     * {@code sts.us-east-1.<suffix>} resolve to Floci instead of real AWS.
     */
    public static Set<String> awsEndpointSuffixes() {
        Set<String> result = new LinkedHashSet<>();
        for (AwsPartition partition : AwsPartitions.all()) {
            result.add(partition.dnsSuffix());
            result.add(partition.dualStackDnsSuffix());
        }
        return result;
    }

    /** Service infixes that AWS virtual-hosts with an extra resource-id label before the region. */
    private static final List<String> MULTI_LABEL_REGIONAL_SERVICE_INFIXES = List.of(
            "ddb", "execute-api", "dkr.ecr", "s3-control", "s3.dualstack", "s3-website",
            "s3-fips", "s3-fips.dualstack");

    /**
     * S3 endpoint prefixes that join the region with a hyphen instead of a dot: the legacy
     * {@code s3-<region>} form and its website counterpart {@code s3-website-<region>}, per
     * {@code S3VirtualHostFilter#isS3QualifierTail}, the authoritative list of endpoint forms
     * Floci itself recognizes as S3.
     */
    private static final List<String> HYPHEN_JOINED_REGIONAL_S3_PREFIXES = List.of("s3", "s3-website");

    /** Regionless S3 transfer-acceleration endpoints, with and without dualstack. */
    private static final List<String> REGIONLESS_S3_INFIXES = List.of("s3-accelerate", "s3-accelerate.dualstack");

    /**
     * SANs covering AWS endpoint hostnames spoofed by the embedded DNS server.
     * Wildcards match a single label, so {@code *.amazonaws.com} covers global
     * endpoints ({@code sts.amazonaws.com}) but not regional ones
     * ({@code sts.us-east-1.amazonaws.com}), which need their own
     * {@code *.<region>.amazonaws.com} entry. A client can hit an explicit endpoint outside
     * {@code floci.default-region} (a cross-region call, a Lambda whose own AWS_REGION differs
     * from the emulator default, or a published region this emulator doesn't advertise via
     * DescribeRegions); DNS spoofing routes it to Floci regardless of region, so every
     * {@link AwsRegions#KNOWN_IDS published region id} gets a SAN, not just the configured default.
     *
     * <p>A single wildcard label also cannot cover multi-label endpoints, where a resource id
     * contributes an extra label before the service name:
     * {@code <api-id>.execute-api.<region>.amazonaws.com},
     * {@code <account>.dkr.ecr.<region>.amazonaws.com},
     * {@code <account>.s3-control.<region>.amazonaws.com}, and
     * {@code <bucket>.s3.dualstack.<region>.amazonaws.com}. Each needs its own
     * {@code *.<infix>.<region>.amazonaws.com} SAN.
     *
     * <p>S3 publishes several more forms: some join the region with a hyphen
     * ({@code <bucket>.s3-<region>.amazonaws.com}, {@code <bucket>.s3-website-<region>.amazonaws.com}),
     * and two are regionless transfer-acceleration endpoints
     * ({@code <bucket>.s3-accelerate.amazonaws.com},
     * {@code <bucket>.s3-accelerate.dualstack.amazonaws.com}). The set follows
     * {@code S3VirtualHostFilter#isS3QualifierTail}, which documents every S3 endpoint form Floci
     * itself routes; keep the two in sync so the SAN list does not drift from what gets spoofed.
     *
     * <p>The suffix is never fixed: global names use every partition's DNS suffix from
     * {@link AwsPartitions#all()}, and each region's names use {@link AwsRegions#dnsSuffixFor}, so
     * {@code cn-north-1} is named under the China suffix and never under the commercial one. Lambda
     * function URLs ({@code <url-id>.lambda-url.<region>.on.aws}) live outside the partition suffix
     * and are not intercepted, so they get no SAN.
     */
    private List<String> awsSpoofSans() {
        if (!spoofAwsEndpointsVisibleToTls()) {
            return List.of();
        }
        List<String> sans = new ArrayList<>();
        for (String suffix : awsEndpointSuffixes()) {
            sans.add("*." + suffix);
            sans.add("*.s3." + suffix);
            for (String infix : REGIONLESS_S3_INFIXES) {
                sans.add("*." + infix + "." + suffix);
            }
        }
        for (String region : AwsRegions.KNOWN_IDS.stream().sorted().toList()) {
            String suffix = AwsRegions.dnsSuffixFor(region);
            // A wildcard matches exactly one label (RFC 6125 6.4.3), so the two broad
            // wildcards miss virtual-hosted addressing, where the bucket adds a label:
            // my-bucket.s3.<suffix> and my-bucket.s3.<region>.<suffix>. The DNS
            // spoof does route those, so without these the handshake fails on a hostname
            // mismatch rather than the request reaching Floci.
            sans.add("*." + region + "." + suffix);
            sans.add("*.s3." + region + "." + suffix);
            sans.add("*." + region + "." + AwsPartitions.forRegionOrCommercial(region).dualStackDnsSuffix());
            for (String infix : MULTI_LABEL_REGIONAL_SERVICE_INFIXES) {
                sans.add("*." + infix + "." + region + "." + suffix);
            }
            for (String prefix : HYPHEN_JOINED_REGIONAL_S3_PREFIXES) {
                sans.add("*." + prefix + "-" + region + "." + suffix);
            }
        }
        return sans;
    }

    private void generateServerCert(Path tlsDir, Path certFile, Path keyFile, FlociCertificateAuthority ca) {
        try {
            Files.createDirectories(tlsDir);
            List<String> configured = configuredSanHostnames();
            List<String> learned = readLearnedHostnames(tlsDir, certFile);
            List<String> allSans = new ArrayList<>(configured);
            for (String name : learned) {
                if (!allSans.contains(name)) {
                    allSans.add(name);
                }
            }

            CertificateGenerator.GeneratedCertificate generated = ca.issueServerCertificate("localhost", allSans,
                    KeyAlgorithm.RSA_2048, null);

            Files.writeString(certFile, generated.certificatePem());
            FlociCertificateAuthority.writePrivateKey(keyFile, generated.privateKeyPem());

            LOG.infov("TLS: generated server certificate {0} issued by {1}", certFile,
                    ca.certificate().getSubjectX500Principal().getName());
            persistMetadata(tlsDir, configured, learned);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write TLS server certificate", e);
        }
    }

    /**
     * Hostnames {@link TlsCertificateManager} added at runtime. A boot that regenerates the
     * certificate (changed configuration, expired or foreign leaf) must keep serving them. The
     * served certificate is the source of truth: a SAN it carries beyond the metadata's configured
     * list was learned by a reissue whose metadata write did not complete, and is kept too.
     */
    private List<String> readLearnedHostnames(Path tlsDir, Path certFile) {
        Path metadataFile = tlsDir.resolve(SERVER_METADATA_NAME);
        if (!Files.exists(metadataFile)) {
            return List.of();
        }
        try {
            CertificateMetadata metadata = OBJECT_MAPPER.readValue(Files.readString(metadataFile), CertificateMetadata.class);
            Set<String> learned = new LinkedHashSet<>(metadata.getLearnedHostnames());
            if (metadata.getHostnames() != null && Files.exists(certFile)) {
                Set<String> configured = new LinkedHashSet<>(metadata.getHostnames());
                for (String san : servedSans(certFile)) {
                    if (!configured.contains(san)) {
                        learned.add(san);
                    }
                }
            }
            return new ArrayList<>(learned);
        } catch (JacksonException | IOException e) {
            LOG.warnv("TLS: could not read learned hostnames from {0} ({1}); the new certificate starts without them",
                    metadataFile, e.getMessage());
            return List.of();
        }
    }

    private static List<String> servedSans(Path certFile) {
        List<String> sans = new ArrayList<>();
        try {
            X509Certificate cert = Pem.parseCertificate(Files.readString(certFile));
            if (cert.getSubjectAlternativeNames() != null) {
                for (List<?> entry : cert.getSubjectAlternativeNames()) {
                    sans.add(String.valueOf(entry.get(1)));
                }
            }
        } catch (Exception e) {
            LOG.debugv("TLS: could not read the SAN list of {0} ({1}); learned names come from the metadata only",
                    certFile, e.getMessage());
        }
        return sans;
    }

    /**
     * Containers Floci launches get this bundle copied in (Docker) or mounted (Kubernetes), and
     * those whose workload is Java its trust store too. A failure here must not stop Floci: log it,
     * and containers simply will not trust Floci HTTPS until a boot manages to write it.
     */
    private static void writeContainerCaBundle(Path tlsDir, Path trustAnchor) {
        Path bundle;
        try {
            bundle = ContainerCaBundle.write(tlsDir, trustAnchor);
        } catch (Exception e) {
            LOG.warnv(e, "TLS: could not write the container CA bundle under {0}: {1}", tlsDir, e.getMessage());
            return;
        }
        try {
            ContainerCaBundle.writeJavaTrustStore(bundle);
        } catch (Exception e) {
            LOG.warnv(e, "TLS: could not write the containers'' Java trust store under {0}: {1}", tlsDir,
                    e.getMessage());
        }
    }

    private static void validateFileExists(String path, String description) {
        if (!Files.isReadable(Path.of(path))) {
            throw new IllegalStateException(
                    description + " file not found or not readable: " + path);
        }
    }

    /**
     * Returns {@code true} if the certificate at {@code certFile} was issued by the current local
     * CA and is inside its validity window. A pre-CA self-signed leaf, a leaf from a regenerated
     * CA, an expired leaf or an unreadable file all return {@code false} and are replaced.
     */
    private boolean isValidLocalLeaf(FlociCertificateAuthority ca, Path certFile) {
        try {
            X509Certificate cert = Pem.parseCertificate(Files.readString(certFile));
            if (!ca.isIssuedByUs(cert)) {
                LOG.infov("TLS: existing server certificate was not issued by the local CA; regenerating");
                return false;
            }
            if (cert.getExtensionValue(Extension.subjectKeyIdentifier.getId()) == null
                    || cert.getExtensionValue(Extension.authorityKeyIdentifier.getId()) == null) {
                LOG.info("TLS: existing server certificate lacks key identifiers; regenerating");
                return false;
            }
            cert.checkValidity();
            return true;
        } catch (Exception e) {
            LOG.warnv("TLS: existing server certificate unusable ({0}); regenerating", e.getMessage());
            return false;
        }
    }

    /**
     * Extracts custom hostnames from FLOCI_HOSTNAME, FLOCI_BASE_URL and
     * FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS configuration.
     * Filters out default values like "localhost" and "127.0.0.1".
     * Returns a deduplicated list of custom hostnames.
     *
     * @return List of custom hostnames (may be empty if no custom hostnames configured)
     */
    private List<String> extractCustomHostnames() {
        Set<String> hostnames = new LinkedHashSet<>();

        // Extract from FLOCI_HOSTNAME
        String hostname = resolveProperty("floci.hostname", "");
        if (!hostname.isBlank() && !isDefaultHostname(hostname)) {
            hostnames.add(hostname);
            LOG.debugv("TLS: extracted hostname from floci.hostname: {0}", hostname);
        }

        // Extract from FLOCI_BASE_URL
        String baseUrl = resolveProperty("floci.base-url", "http://localhost:4566");
        try {
            URI uri = new URI(baseUrl);
            String host = uri.getHost();
            if (host != null && !isDefaultHostname(host)) {
                hostnames.add(host);
                LOG.debugv("TLS: extracted hostname from floci.base-url: {0}", host);
            }
        } catch (URISyntaxException e) {
            LOG.warnv("TLS: failed to parse base URL for hostname extraction: {0}", baseUrl);
        }

        // Extract from FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS: devices verify that name on 8883 and 443
        String iotEndpoint = resolveProperty("floci.services.iot.endpoint-address", "").strip();
        if (!iotEndpoint.isEmpty()) {
            try {
                String host = iotEndpointHost(iotEndpoint);
                if (host == null) {
                    LOG.warnv("TLS: floci.services.iot.endpoint-address is not a host or host:port, not added to the certificate: {0}",
                            iotEndpoint);
                } else if (!isDefaultHostname(host)) {
                    hostnames.add(host);
                    LOG.debugv("TLS: extracted hostname from floci.services.iot.endpoint-address: {0}", host);
                }
            } catch (URISyntaxException e) {
                LOG.warnv("TLS: failed to parse floci.services.iot.endpoint-address for hostname extraction: {0}",
                        iotEndpoint);
            }
        }

        List<String> result = new ArrayList<>(hostnames);
        if (!result.isEmpty()) {
            LOG.infov("TLS: detected custom hostnames: {0}", result);
        }
        return result;
    }

    /** Extracts the host from an IoT endpoint address in host[:port] form. */
    static String iotEndpointHost(String endpointAddress) throws URISyntaxException {
        String authority = endpointAddress.strip();
        URI uri = new URI("//" + authority);
        return uri.getUserInfo() == null && authority.equals(uri.getRawAuthority()) ? uri.getHost() : null;
    }

    /**
     * Checks if a hostname is a default value that should be filtered out.
     *
     * @param hostname The hostname to check
     * @return true if the hostname is a default value (localhost, 127.0.0.1, 0.0.0.0)
     */
    private boolean isDefaultHostname(String hostname) {
        return hostname.equals("localhost") 
            || hostname.equals("127.0.0.1") 
            || hostname.equals("0.0.0.0");
    }

    /**
     * Persists certificate metadata to enable change detection on restart.
     * Writes metadata to {tls-dir}/floci-server.metadata.json.
     * 
     * @param tlsDir The TLS directory where metadata should be written
     * @param hostnames List of configured hostnames included in the certificate SANs
     * @param learnedHostnames Hostnames added at runtime, also in the SANs but kept apart so a
     *                         configuration change is still detected by comparing {@code hostnames}
     */
    private void persistMetadata(Path tlsDir, List<String> hostnames, List<String> learnedHostnames) {
        Path metadataFile = tlsDir.resolve(SERVER_METADATA_NAME);
        try {
            String version = FlociVersion.current();
            CertificateMetadata metadata = CertificateMetadata.create(hostnames, version);
            metadata.setLearnedHostnames(learnedHostnames);

            String json = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(metadata);
            
            Files.writeString(metadataFile, json);
            LOG.debugv("TLS: persisted certificate metadata: {0}", metadataFile);
        } catch (JacksonException | IOException e) {
            // Log warning but don't fail startup - metadata is for optimization, not critical
            LOG.warnv("TLS: failed to write certificate metadata (will regenerate on next restart): {0}", e.getMessage());
        }
    }

    /**
     * Checks if the hostname configuration has changed since the last certificate generation.
     * Loads the metadata file and compares the hostnames with the current configuration.
     * 
     * @param tlsDir The TLS directory where metadata file is stored
     * @param currentHostnames List of hostnames from current configuration
     * @return true if configuration changed or metadata missing, false if same
     */
    private boolean hostnameConfigChanged(Path tlsDir, List<String> currentHostnames) {
        Path metadataFile = tlsDir.resolve(SERVER_METADATA_NAME);
        
        // If metadata doesn't exist, trigger regeneration
        if (!Files.exists(metadataFile)) {
            LOG.infov("TLS: metadata file missing, regenerating certificate to ensure correctness");
            return true;
        }
        
        try {
            // Load and parse metadata file
            String json = Files.readString(metadataFile);
            CertificateMetadata metadata = OBJECT_MAPPER.readValue(json, CertificateMetadata.class);
            
            List<String> previousHostnames = metadata.getHostnames();
            if (previousHostnames == null) {
                LOG.warnv("TLS: metadata file has no hostnames field, regenerating certificate");
                return true;
            }
            
            // Compare hostnames (order-independent)
            Set<String> previousSet = new LinkedHashSet<>(previousHostnames);
            Set<String> currentSet = new LinkedHashSet<>(currentHostnames);
            
            if (!previousSet.equals(currentSet)) {
                LOG.infov("TLS: hostname configuration changed, regenerating certificate");
                LOG.debugv("TLS: previous hostnames: {0}", previousHostnames);
                LOG.debugv("TLS: current hostnames: {0}", currentHostnames);
                return true;
            }
            
            // Configuration unchanged
            LOG.debugv("TLS: hostname configuration unchanged, reusing certificate");
            return false;
            
        } catch (JacksonException | IOException e) {
            // Handle read/parse failures gracefully - trigger regeneration
            LOG.warnv("TLS: failed to read metadata file (will regenerate certificate): {0}", e.getMessage());
            return true;
        }
    }
}
