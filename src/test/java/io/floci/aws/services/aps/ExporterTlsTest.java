package io.floci.aws.services.aps;

import io.floci.aws.core.common.Pem;
import org.junit.jupiter.api.Test;

import java.security.cert.CertPathValidator;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExporterTlsTest {

    private static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";
    private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";

    // Catches: an exporter refusing its own job, as with a client certificate its authority did not sign, one not for
    // client authentication or a key not its own; or the job refusing the exporter, as with a server certificate not
    // for the host the job reaches it at.
    @Test
    void theJobsCertificateAndTheExportersChainToTheAuthorityForWhatEachDoes() throws Exception {
        ExporterTls tls = ExporterTls.mint(ManagedExporter.Kind.KAFKA);
        X509Certificate authority = Pem.parseCertificate(tls.authorityPem());
        X509Certificate server = Pem.parseCertificate(tls.serverCertificatePem());
        X509Certificate client = Pem.parseCertificate(tls.clientCertificatePem());

        validate(server, authority);
        validate(client, authority);
        assertTrue(server.getExtendedKeyUsage().contains(SERVER_AUTH));
        assertEquals(List.of(CLIENT_AUTH), client.getExtendedKeyUsage());
        assertEquals("localhost", ManagedExporter.Kind.KAFKA.host());
        assertTrue(server.getSubjectAlternativeNames().contains(List.of(2, ManagedExporter.Kind.KAFKA.host())));
        assertTrue(Pem.isPair(Pem.parsePrivateKey(tls.serverKeyPem()), server.getPublicKey()));
        assertTrue(Pem.isPair(Pem.parsePrivateKey(tls.clientKeyPem()), client.getPublicKey()));
    }

    // Catches: an authority shared between starts or scrapers, whose client certificate one job holds and so reaches
    // another collector's exporter with.
    @Test
    void eachStartHasAnAuthorityOfItsOwn() throws Exception {
        ExporterTls first = ExporterTls.mint(ManagedExporter.Kind.KAFKA);
        ExporterTls second = ExporterTls.mint(ManagedExporter.Kind.KAFKA);

        assertNotEquals(first.authorityPem(), second.authorityPem());
        assertThrows(CertPathValidatorException.class, () -> validate(
                Pem.parseCertificate(second.clientCertificatePem()), Pem.parseCertificate(first.authorityPem())));
    }

    // Catches: an exporter served over plain http, without asking for a client certificate, on an address other
    // containers reach, or reading its certificates where the manager does not put them.
    @Test
    void theExporterServesItsJobAloneOnTheLoopbackWithTheFilesTheManagerCopies() {
        assertEquals(List.of("--web.listen-address=127.0.0.1:930", "--server.tls.enabled",
                        "--server.tls.mutual-auth-enabled", "--server.tls.ca-file=/" + ExporterTls.AUTHORITY_FILE,
                        "--server.tls.cert-file=/" + ExporterTls.CERTIFICATE_FILE,
                        "--server.tls.key-file=/" + ExporterTls.KEY_FILE),
                ExporterTls.serverFlags("exporter:930"));
        assertTrue(ManagedExporter.Kind.KAFKA.answersOverTls());
        assertFalse(ManagedExporter.Kind.OPENSEARCH.answersOverTls());
    }

    // Catches: the job's key written to a log line through the record's text.
    @Test
    void itsTextNamesTheHostAlone() {
        assertEquals("ExporterTls[localhost]", ExporterTls.mint(ManagedExporter.Kind.KAFKA).toString());
    }

    private static void validate(X509Certificate leaf, X509Certificate authority) throws Exception {
        PKIXParameters parameters = new PKIXParameters(Set.of(new TrustAnchor(authority, null)));
        parameters.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(
                CertificateFactory.getInstance("X.509").generateCertPath(List.of(leaf)), parameters);
    }
}
