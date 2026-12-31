package io.floci.aws.services.emr;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ZipFixtures;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EmrRequests.emr;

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

    /**
     * A security configuration of in-transit encryption with CERTIFICATE's PEM files, in a zip file in {@code bucket},
     * through {@code s3}, by its name, which starts with {@code prefix}; deleted with {@code cleanup}.
     */
    static String inTransitSecurityConfiguration(S3Client s3, String bucket, String prefix, PartitionCleanup cleanup) {
        String name = prefix + System.nanoTime();
        s3.putObject(request -> request.bucket(bucket).key("certificates/certs.zip"),
                RequestBody.fromBytes(certificatesZip()));
        emr("CreateSecurityConfiguration", JacksonConfig.jsonMapper().createObjectNode().put("Name", name)
                .put("SecurityConfiguration", """
                    {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": false,
                      "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                        "CertificateProviderType": "PEM", "S3Object": "s3://%s/certificates/certs.zip"}}}}"""
                        .formatted(bucket)).toString()).then().statusCode(200);
        cleanup.register(() -> emr("DeleteSecurityConfiguration", "{\"Name\":\"" + name + "\"}"));
        return name;
    }
}
