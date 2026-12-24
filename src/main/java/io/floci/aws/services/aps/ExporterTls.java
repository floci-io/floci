package io.floci.aws.services.aps;

import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * The certificates by which a managed exporter answers its collector's job and nothing else: the exporter's server,
 * listening on the loopback of the collector's network namespace alone, asks for a client certificate of an authority
 * minted for one collector's start, whose key only the job's TLS settings hold, so no other job of the scrape
 * configuration, which shares that namespace, can present it. Floci's managed Kafka exporter reads the broker beyond
 * what the cluster's policy allows and its job keeps only what the policy allows ({@link ManagedExporter#pointJob});
 * AWS's exporter reads only that from the broker, so no job could read more of it. The authority is none of Floci's
 * own, whose certificates others hold keys for. The job holds its certificate and key inline, each a double-quoted
 * scalar on one line as {@link CortexYaml} writes it, so a job naming the configuration's file as its own certificate
 * or key finds no PEM block there: a block's {@code -----BEGIN} line must end at its type's {@code -----}.
 *
 * @param host the name the job reaches the exporter by, which the server certificate is for
 */
record ExporterTls(String host, String authorityPem, String serverCertificatePem, String serverKeyPem,
                   String clientCertificatePem, String clientKeyPem) {

    /** Where the exporter's container holds the authority, its certificate and its key. */
    static final String AUTHORITY_FILE = "etc/floci/exporter/ca.pem";
    static final String CERTIFICATE_FILE = "etc/floci/exporter/server.pem";
    static final String KEY_FILE = "etc/floci/exporter/server-key.pem";

    /**
     * New certificates for an exporter of {@code kind}, the server's for the host its job reaches it at and the
     * client's named as that job, RSA, which the TLS 1.2 cipher suites kafka_exporter offers all need, valid for a
     * year, longer than a collector runs without a restart.
     */
    static ExporterTls mint(ManagedExporter.Kind kind) {
        String host = kind.host();
        TlsCertificateGenerator generator = new TlsCertificateGenerator();
        Instant notAfter = Instant.now().plus(365, ChronoUnit.DAYS);
        TlsCertificateGenerator.GeneratedCertificate authority = generator.generateCaCertificate(
                "Floci managed exporter", notAfter);
        TlsCertificateGenerator.Issuer issuer = new TlsCertificateGenerator.Issuer(
                Pem.parseCertificate(authority.certificatePem()), Pem.parsePrivateKey(authority.privateKeyPem()));
        TlsCertificateGenerator.GeneratedCertificate server = generator.generateIssuedCertificate(host, List.of(),
                TlsKeyAlgorithm.RSA_2048, null, issuer, TlsCertificateGenerator.LeafUsage.SERVER, notAfter);
        TlsCertificateGenerator.GeneratedCertificate client = generator.generateIssuedCertificate(kind.job(),
                List.of(), TlsKeyAlgorithm.RSA_2048, null, issuer, TlsCertificateGenerator.LeafUsage.CLIENT, notAfter);
        return new ExporterTls(host, authority.certificatePem(), server.certificatePem(), server.privateKeyPem(),
                client.certificatePem(), client.privateKeyPem());
    }

    /**
     * The exporter's flags serving it at the port of {@code target} on the loopback alone, over TLS that asks for a
     * client certificate of the authority.
     */
    static List<String> serverFlags(String target) {
        return List.of("--web.listen-address=127.0.0.1" + target.substring(target.lastIndexOf(':')),
                "--server.tls.enabled", "--server.tls.mutual-auth-enabled",
                "--server.tls.ca-file=/" + AUTHORITY_FILE, "--server.tls.cert-file=/" + CERTIFICATE_FILE,
                "--server.tls.key-file=/" + KEY_FILE);
    }

    @Override
    public String toString() {
        return "ExporterTls[" + host + "]";
    }
}
