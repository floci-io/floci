package io.floci.aws.services.elbv2;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PemKeyCertOptions;

import java.util.List;

/** Makes a target's server options serve TLS. */
final class ElbV2TlsTargets {

    private ElbV2TlsTargets() {
    }

    /** Serves a self-signed certificate for {@code host}, which this returns. */
    static CertificateGenerator.GeneratedCertificate selfSigned(NetServerOptions options, String host) {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator()
                .generateSelfSignedCertificate(host, List.of(), KeyAlgorithm.RSA_2048);
        serving(options, pair.certificatePem(), pair.privateKeyPem());
        return pair;
    }

    static NetServerOptions serving(NetServerOptions options, String certificatePem, String privateKeyPem) {
        return options.setSsl(true).setKeyCertOptions(new PemKeyCertOptions()
                .setCertValue(Buffer.buffer(certificatePem))
                .setKeyValue(Buffer.buffer(privateKeyPem)));
    }
}
