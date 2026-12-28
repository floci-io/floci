package io.floci.aws.services.emr;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.ZipFixtures;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The PEM certificates EMR's tests give a cluster's in-transit encryption, made as the guide makes them for a cluster
 * in us-east-1: a self-signed certificate for its nodes' private DNS names, which they trust too.
 */
final class EmrCertificateFixtures {

    static final CertificateGenerator.GeneratedCertificate CERTIFICATE = new CertificateGenerator()
            .generateSelfSignedCertificate("*.ec2.internal", List.of(), KeyAlgorithm.RSA_2048);

    private EmrCertificateFixtures() {
    }

    /**
     * The files of a zip file of CERTIFICATE, by name: its private key, its chain and its trusted certificates, in a
     * map the caller may change.
     */
    static Map<String, String> certificateFiles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(EmrTlsCertificates.PRIVATE_KEY, CERTIFICATE.privateKeyPem());
        files.put(EmrTlsCertificates.CERTIFICATE_CHAIN, CERTIFICATE.certificatePem());
        files.put(EmrTlsCertificates.TRUSTED_CERTIFICATES, CERTIFICATE.certificatePem());
        return files;
    }

    /** The zip file of CERTIFICATE's three files. */
    static byte[] certificatesZip() {
        return ZipFixtures.zipOf(certificateFiles());
    }
}
