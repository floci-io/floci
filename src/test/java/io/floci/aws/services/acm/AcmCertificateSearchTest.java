package io.floci.aws.services.acm;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.RevocationReason;
import io.floci.aws.services.acm.model.ValidationMethod;
import io.floci.core.storage.InMemoryStorage;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which certificates {@code SearchCertificates} selects, what it reports of each and in which order. */
class AcmCertificateSearchTest {

    private static final String REGION = "us-east-1";
    private static final Instant START = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(1, ChronoUnit.DAYS);

    private static final CertificateOptions EXPORTABLE = new CertificateOptions("ENABLED", "ENABLED");
    private static final String PASSPHRASE = Base64.getEncoder().encodeToString("passphrase".getBytes());

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
    private AcmService service;
    private AcmCertificateSearch search;

    @TempDir
    Path directory;

    @BeforeEach
    void setUp() {
        service = newService(-1);
        search = new AcmCertificateSearch(service, regionResolver);
    }

    @Test
    void aPendingCertificateIsReportedByTheNamesItWasRequestedFor() {
        Certificate certificate = request("pending.example.test", KeyAlgorithm.EC_prime256v1, null);

        JsonNode result = onlyResult(arnFilter(certificate));

        JsonNode expected = json("""
                {"ExtendedKeyUsages":[],"KeyUsages":[],"KeyAlgorithm":"EC_prime256v1",
                 "Subject":{"CommonName":"pending.example.test"},
                 "SubjectAlternativeNames":[{"DnsName":"pending.example.test"}]}""");
        assertEquals(expected, result.path("X509Attributes"));
        ObjectNode metadata = metadata(result);
        assertTrue(metadata.remove("CreatedAt").isNumber());
        assertEquals(json("""
                {"CertificateKeyPairOrigin":"AWS_MANAGED","ExportOption":"DISABLED","Exported":false,"InUse":false,
                 "RenewalEligibility":"INELIGIBLE","Status":"PENDING_VALIDATION","Type":"AMAZON_ISSUED",
                 "ValidationMethod":"DNS"}"""), metadata);
    }

    @Test
    void namesAndUsagesComeFromTheImportedCertificate() throws Exception {
        Certificate certificate = imported("CN=www.example.test,O=Floci,OU=Tests,L=Santo Domingo,ST=DN,C=DO,"
                        + "DC=example,DC=test,E=ops@example.test", 0x2ABCDEF012L, START.plus(30, ChronoUnit.DAYS),
                builder -> {
                    builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[] {
                            new GeneralName(GeneralName.dNSName, "www.example.test"),
                            new GeneralName(GeneralName.iPAddress, "192.0.2.10"),
                            new GeneralName(GeneralName.rfc822Name, "ops@example.test"),
                            new GeneralName(GeneralName.uniformResourceIdentifier, "spiffe://example.test/web"),
                            new GeneralName(GeneralName.registeredID, "1.2.3.4"),
                            new GeneralName(new X500Name("CN=directory"))}));
                    builder.addExtension(Extension.keyUsage, true,
                            new KeyUsage(KeyUsage.keyAgreement | KeyUsage.digitalSignature));
                    builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(new KeyPurposeId[] {
                            KeyPurposeId.id_kp_serverAuth,
                            KeyPurposeId.getInstance(new ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"))}));
                });

        JsonNode attributes = onlyResult(arnFilter(certificate)).path("X509Attributes");

        assertEquals(json("""
                {"CommonName":"www.example.test","Organization":"Floci","OrganizationalUnit":"Tests",
                 "Locality":"Santo Domingo","State":"DN","Country":"DO","DomainComponents":["example","test"],
                 "CustomAttributes":[{"ObjectIdentifier":"1.2.840.113549.1.9.1","Value":"ops@example.test"}]}"""),
                attributes.path("Subject"));
        assertEquals(json("""
                [{"DnsName":"www.example.test"},{"IpAddress":"192.0.2.10"},{"Rfc822Name":"ops@example.test"},
                 {"UniformResourceIdentifier":"spiffe://example.test/web"},{"RegisteredId":"1.2.3.4"},
                 {"DirectoryName":{"CommonName":"directory"}}]"""), attributes.path("SubjectAlternativeNames"));
        assertEquals(json("[\"DIGITAL_SIGNATURE\",\"KEY_AGREEMENT\"]"), attributes.path("KeyUsages"));
        assertEquals(json("[\"TLS_WEB_SERVER_AUTHENTICATION\",\"CUSTOM\"]"), attributes.path("ExtendedKeyUsages"));
        assertEquals("2a:bc:de:f0:12", attributes.path("SerialNumber").asString());

        assertEquals(1, arns(attribute("\"KeyUsage\":\"KEY_AGREEMENT\"")).size());
        assertEquals(0, arns(attribute("\"KeyUsage\":\"KEY_ENCIPHERMENT\"")).size());
        assertEquals(1, arns(attribute("\"ExtendedKeyUsage\":\"CUSTOM\"")).size());
        assertEquals(0, arns(attribute("\"ExtendedKeyUsage\":\"CODE_SIGNING\"")).size());
        assertEquals(1, arns(attribute("\"SerialNumber\":" + attributes.path("SerialNumber"))).size());
    }

    @Test
    void aCertificateWithoutUsageExtensionsAllowsAnyUsage() throws Exception {
        Certificate certificate = imported("bare.example.test", 30);

        JsonNode attributes = onlyResult(arnFilter(certificate)).path("X509Attributes");
        assertEquals(json("[\"ANY\"]"), attributes.path("KeyUsages"));
        assertEquals(json("[\"NONE\"]"), attributes.path("ExtendedKeyUsages"));

        JsonNode described = ((JsonNode) new AcmJsonHandler(service, search, mapper).handle("DescribeCertificate",
                mapper.createObjectNode().put("CertificateArn", certificate.getArn()), REGION).getEntity())
                .path("Certificate");
        assertEquals(json("[{\"Name\":\"ANY\"}]"), described.path("KeyUsages"));
        assertEquals(json("[{\"Name\":\"NONE\",\"OID\":\"\"}]"), described.path("ExtendedKeyUsages"));
    }

    @Test
    void namesMatchWholeOrByAFragment() throws Exception {
        String web = imported("CN=www.zone.example.test", 1, START.plus(30, ChronoUnit.DAYS), builder ->
                builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[] {
                        new GeneralName(GeneralName.dNSName, "www.zone.example.test"),
                        new GeneralName(GeneralName.dNSName, "api.zone.example.test")}))).getArn();
        String mail = request("mail.zone.example.test", KeyAlgorithm.RSA_2048, null).getArn();

        assertEquals(sorted(web, mail), arns(dnsName("zone.example", "CONTAINS")));
        assertEquals(List.of(web), arns(dnsName("api.zone.example.test", "EQUALS")));
        assertEquals(List.of(), arns(dnsName("zone.example.test", "EQUALS")));
        assertEquals(List.of(mail), arns(commonName("mail.zone.example.test", "EQUALS")));
        assertEquals(List.of(), arns(commonName("api.zone.example.test", "EQUALS")));
    }

    @Test
    void statementsCombine() {
        String rsa = request("rsa.example.test", KeyAlgorithm.RSA_2048, null).getArn();
        String ec = request("ec.example.test", KeyAlgorithm.EC_prime256v1, null).getArn();
        String both = "{\"Or\":[" + arnFilter(rsa) + "," + arnFilter(ec) + "]}";
        String isRsa = attribute("\"KeyAlgorithm\":\"RSA_2048\"");

        assertEquals(sorted(rsa, ec), arns(both));
        assertEquals(List.of(rsa), arns("{\"And\":[" + both + "," + isRsa + "]}"));
        assertEquals(List.of(ec), arns("{\"And\":[" + both + ",{\"Not\":" + isRsa + "}]}"));
        assertEquals(sorted(rsa, ec), arns(metadataFilter("\"Status\":\"PENDING_VALIDATION\"")));
        assertEquals(List.of(), arns(metadataFilter("\"Status\":\"ISSUED\"")));
        assertEquals(List.of(), arns(metadataFilter("\"RenewalStatus\":\"SUCCESS\"")));
    }

    @Test
    void aRangeIncludesBothItsEndsAndExpiryOrdersTheResults() throws Exception {
        String late = imported("late.example.test", 49).getArn();
        String soon = imported("soon.example.test", 21).getArn();
        String middle = imported("middle.example.test", 35).getArn();
        request("pending.example.test", KeyAlgorithm.RSA_2048, null);
        long middleEnd = START.plus(35, ChronoUnit.DAYS).getEpochSecond();

        assertEquals(List.of(middle), arns(notAfter("\"Start\":" + middleEnd + ",\"End\":" + middleEnd)));
        assertEquals(sorted(middle, late), arns(notAfter("\"Start\":" + middleEnd)));
        assertEquals(List.of(soon), arns(notAfter("\"End\":" + (middleEnd - 1))));

        String imported = metadataFilter("\"Type\":\"IMPORTED\"");
        assertEquals(List.of(soon, middle, late), arns(imported, "\"SortBy\":\"NOT_AFTER\""));
        assertEquals(List.of(late, middle, soon),
                arns(imported, "\"SortBy\":\"NOT_AFTER\",\"SortOrder\":\"DESCENDING\""));
        assertEquals(List.of(late, middle, soon), arns(imported, "\"SortBy\":\"COMMON_NAME\""));
    }

    @Test
    void pagesFollowTheOrderAndSurviveADeletion() {
        List<String> names = List.of("a.example.test", "b.example.test", "c.example.test");
        List<String> created = names.stream().map(name -> request(name, KeyAlgorithm.RSA_2048, null).getArn()).toList();
        String order = "\"SortBy\":\"COMMON_NAME\",\"MaxResults\":1";

        JsonNode first = search.search(json("{" + order + "}"), REGION);
        assertEquals(created.get(0), first.path("Results").path(0).path("CertificateArn").asString());
        String token = first.path("NextToken").asString();
        service.deleteCertificate(created.get(0), REGION);
        JsonNode second = search.search(json("{" + order + ",\"NextToken\":\"" + token + "\"}"), REGION);
        assertEquals(created.get(1), second.path("Results").path(0).path("CertificateArn").asString());
        JsonNode third = search.search(json("{" + order + ",\"NextToken\":" + second.path("NextToken") + "}"), REGION);
        assertEquals(created.get(2), third.path("Results").path(0).path("CertificateArn").asString());
        assertFalse(third.has("NextToken"));

        refused("Invalid Next Token received", "{\"NextToken\":\"" + token + "\"}");
    }

    @Test
    void exportAndRevocationAreReported() {
        service = newService(0);
        search = new AcmCertificateSearch(service, regionResolver);
        String arn = request("export.example.test", KeyAlgorithm.RSA_2048,
                EXPORTABLE).getArn();
        assertEquals(List.of(), arns(metadataFilter("\"Exported\":true")));

        service.exportCertificate(arn, PASSPHRASE, REGION);
        assertEquals(List.of(arn), arns(metadataFilter("\"Exported\":true")));
        assertEquals(List.of(arn), arns(metadataFilter("\"ExportOption\":\"ENABLED\"")));

        service.revokeCertificate(arn, RevocationReason.UNSPECIFIED, REGION);
        ObjectNode metadata = metadata(onlyResult(metadataFilter("\"Status\":\"REVOKED\"")));
        assertTrue(metadata.path("RevokedAt").isNumber());
    }

    @Test
    void aRevokedCertificateStaysRevokedPastItsEndDate() {
        service = newService(0);
        search = new AcmCertificateSearch(service, regionResolver);
        String arn = request("revoked.example.test", KeyAlgorithm.EC_prime256v1, EXPORTABLE).getArn();
        service.exportCertificate(arn, PASSPHRASE, REGION);
        service.revokeCertificate(arn, RevocationReason.UNSPECIFIED, REGION);
        service.getCertificate(arn, REGION).setNotAfter(START);

        assertEquals(List.of(arn), arns(metadataFilter("\"Status\":\"REVOKED\"")));
        assertEquals(List.of(), arns(metadataFilter("\"Status\":\"EXPIRED\"")));
        assertEquals(CertificateStatus.REVOKED, service.describeCertificate(arn, REGION).getStatus());
    }

    @Test
    void aListingReportsAnExpiredCertificateAsExpired() throws Exception {
        String expired = imported("expired.example.test", 30).getArn();
        String current = imported("current.example.test", 60).getArn();
        service.getCertificate(expired, REGION).setNotAfter(START);

        assertEquals(List.of(expired), listed(CertificateStatus.EXPIRED));
        assertEquals(List.of(current), listed(CertificateStatus.ISSUED));
        assertEquals(CertificateStatus.EXPIRED, service.getCertificate(expired, REGION).getStatus());
    }

    @Test
    void aSearchDoesNotBringBackACertificateDeletedWhileItReads() {
        AtomicReference<String> deleted = new AtomicReference<>();
        service = newService(0, new CertificateGenerator(), new InMemoryStorage<>() {
            @Override
            public List<Certificate> scan(Predicate<String> keyFilter) {
                List<Certificate> scanned = super.scan(keyFilter);
                String arn = deleted.getAndSet(null);
                if (arn != null) {
                    service.deleteCertificate(arn, REGION);
                }
                return scanned;
            }
        });
        search = new AcmCertificateSearch(service, regionResolver);
        String arn = request("gone.example.test", KeyAlgorithm.EC_prime256v1, null).getArn();
        service.getCertificate(arn, REGION).setNotAfter(START);
        deleted.set(arn);

        arns(arnFilter(arn));

        assertEquals(List.of(), arns(arnFilter(arn)));
    }

    @Test
    void anExportDoesNotMarkTheCertificateThatReplacedItsOwn() {
        AtomicReference<String> renewed = new AtomicReference<>();
        service = newService(0, new CertificateGenerator() {
            @Override
            public String encryptPrivateKey(String privateKeyPem, String passphrase) {
                service.renewCertificate(renewed.get(), REGION);
                return super.encryptPrivateKey(privateKeyPem, passphrase);
            }
        }, new InMemoryStorage<>());
        search = new AcmCertificateSearch(service, regionResolver);
        String authority = "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/none";
        String arn = service.requestCertificate("renewed.example.test", List.of(), ValidationMethod.DNS, null,
                KeyAlgorithm.EC_prime256v1, authority, null, null, REGION).getArn();
        renewed.set(arn);

        String body = service.exportCertificate(arn, PASSPHRASE, REGION).getCertificateBody();

        assertNotEquals(body, service.getCertificate(arn, REGION).getCertificateBody());
        assertEquals(List.of(), arns(metadataFilter("\"Exported\":true")));
    }

    @Test
    void aStatementSetsExactlyOneMember() {
        String filter = arnFilter("arn:aws:acm:us-east-1:000000000000:certificate/none");
        String two = "{\"And\":[" + filter + "],\"Or\":[" + filter + "]}";
        String message = "Each CertificateFilterStatement must contain exactly one member. "
                + "A CertificateFilterStatement in your request contains the members [And, Or].";
        refused(message, "{\"FilterStatement\":" + two + "}");
        refused(message, "{\"FilterStatement\":{\"Not\":" + two + "}}");
        refused("Each CertificateFilterStatement must contain exactly one member.", "{\"FilterStatement\":{}}");
        refused("Each CertificateFilter must contain exactly one member.", "{\"FilterStatement\":{\"Filter\":{}}}");
    }

    @Test
    void constraintsAreWordedAsAcmDoes() {
        String filter = arnFilter("arn:aws:acm:us-east-1:000000000000:certificate/none");
        refused("1 validation error detected: Value of the input at 'filterStatement.and' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 15",
                "{\"FilterStatement\":{\"And\":[" + String.join(",", Collections.nCopies(16, filter)) + "]}}");
        refused("1 validation error detected: Value of the input at "
                        + "'filterStatement.filter.acmCertificateMetadataFilter.type' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [PRIVATE, IMPORTED, AMAZON_ISSUED]",
                "{\"FilterStatement\":" + metadataFilter("\"Type\":\"OTHER\"") + "}");
        refused("1 validation error detected: Value of the input at 'maxResults' failed to satisfy constraint: "
                + "Member must have value less than or equal to 500", "{\"MaxResults\":501}");
        assertThrows(AwsException.class, () -> arns(notAfter("\"Start\":\"soon\"")));
    }

    // ============ Fixtures ============

    private AcmService newService(int validationWaitSeconds) {
        return newService(validationWaitSeconds, new CertificateGenerator(), new InMemoryStorage<>());
    }

    private AcmService newService(int validationWaitSeconds, CertificateGenerator generator,
                                  InMemoryStorage<String, Certificate> store) {
        return new AcmService(store, generator,
                FlociCertificateAuthority.loadOrCreate(directory.resolve("tls")), regionResolver,
                validationWaitSeconds);
    }

    @FunctionalInterface
    private interface Extensions {
        void addTo(X509v3CertificateBuilder builder) throws Exception;
    }

    private List<String> listed(CertificateStatus status) {
        return service.listCertificates(List.of(status), List.of(), REGION, 100, null).certificates().stream()
                .map(Certificate::getArn)
                .toList();
    }

    private Certificate request(String domain, KeyAlgorithm algorithm, CertificateOptions options) {
        return service.requestCertificate(domain, List.of(), ValidationMethod.DNS, null, algorithm, null, options, null,
                REGION);
    }

    private Certificate imported(String domain, int days) throws Exception {
        return imported("CN=" + domain, days, START.plus(days, ChronoUnit.DAYS), builder -> { });
    }

    private Certificate imported(String subject, long serial, Instant notAfter, Extensions extensions)
            throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair keys = generator.generateKeyPair();
        X500Name name = new X500Name(subject);
        X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(serial),
                Date.from(START), Date.from(notAfter), name, keys.getPublic());
        extensions.addTo(builder);
        return service.importCertificate(
                pem(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate()))),
                pem(new PemObject("PRIVATE KEY", keys.getPrivate().getEncoded())), null, null, Map.of(), REGION);
    }

    private static String pem(Object value) throws Exception {
        StringWriter text = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(text)) {
            writer.writeObject(value);
        }
        return text.toString();
    }

    private static String arnFilter(Certificate certificate) {
        return arnFilter(certificate.getArn());
    }

    private static String arnFilter(String arn) {
        return "{\"Filter\":{\"CertificateArn\":\"" + arn + "\"}}";
    }

    private static String attribute(String condition) {
        return "{\"Filter\":{\"X509AttributeFilter\":{" + condition + "}}}";
    }

    private static String metadataFilter(String condition) {
        return "{\"Filter\":{\"AcmCertificateMetadataFilter\":{" + condition + "}}}";
    }

    private static String dnsName(String value, String operator) {
        return attribute("\"SubjectAlternativeName\":{\"DnsName\":" + comparison(value, operator) + "}");
    }

    private static String commonName(String value, String operator) {
        return attribute("\"Subject\":{\"CommonName\":" + comparison(value, operator) + "}");
    }

    private static String comparison(String value, String operator) {
        return "{\"Value\":\"" + value + "\",\"ComparisonOperator\":\"" + operator + "\"}";
    }

    private static String notAfter(String bounds) {
        return attribute("\"NotAfter\":{" + bounds + "}");
    }

    private static List<String> sorted(String... arns) {
        return Stream.of(arns).sorted().toList();
    }

    private static ObjectNode metadata(JsonNode result) {
        return (ObjectNode) result.path("CertificateMetadata").path("AcmCertificateMetadata").deepCopy();
    }

    private JsonNode onlyResult(String statement) {
        JsonNode results = search.search(json("{\"FilterStatement\":" + statement + "}"), REGION).path("Results");
        assertEquals(1, results.size());
        return results.get(0);
    }

    private List<String> arns(String statement) {
        return arns(statement, "\"MaxResults\":100");
    }

    private List<String> arns(String statement, String members) {
        List<String> arns = new ArrayList<>();
        search.search(json("{\"FilterStatement\":" + statement + "," + members + "}"), REGION).path("Results")
                .forEach(result -> arns.add(result.path("CertificateArn").asString()));
        return arns;
    }

    private void refused(String message, String request) {
        AwsException failure = assertThrows(AwsException.class, () -> search.search(json(request), REGION));
        assertEquals("ValidationException", failure.getErrorCode());
        assertEquals(message, failure.getMessage());
    }

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }
}
