package io.floci.aws.services.acm;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.CertificateType;
import io.floci.aws.services.acm.model.DomainValidation;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ResourceRecord;
import io.floci.aws.services.acm.model.RevocationReason;
import io.floci.aws.services.acm.model.ValidationMethod;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The issuance path of {@link AcmService} against a real local CA and no Quarkus: every
 * certificate the service issues chains to that CA, whatever the key algorithm, type or
 * validation state, and its metadata is read from the certificate rather than from the request.
 */
class AcmServiceTest {

    private static final String REGION = "us-east-1";
    private static final String PCA_ARN =
            "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/11111111-2222-3333-4444-555555555555";
    private static final List<String> SERVER_AND_CLIENT_AUTH = List.of("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2");

    @TempDir
    Path tempDir;

    private FlociCertificateAuthority ca;
    private CertificateGenerator generator;
    private AcmService service;

    @BeforeEach
    void setUp() {
        ca = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls"));
        generator = new CertificateGenerator();
        service = newService(0);
    }

    @Test
    void aCloudFrontManagedCertificateIsValidatedOverHttpAndManagedByCloudFront() {
        Certificate issued = service.requestCloudFrontManagedCertificate("shop.example.com",
                List.of("www.shop.example.com"), "DISABLED", REGION);
        Certificate pending = newService(3600).requestCloudFrontManagedCertificate("shop.example.com", List.of(),
                "ENABLED", REGION);

        assertEquals("CLOUDFRONT", issued.getManagedBy());
        assertEquals(ValidationMethod.HTTP, issued.getValidationMethod());
        assertEquals(CertificateType.AMAZON_ISSUED, issued.getType());
        assertEquals(CertificateStatus.ISSUED, issued.getStatus());
        assertEquals(new CertificateOptions("DISABLED", "DISABLED"), issued.getCertOptions());
        assertEquals(List.of("shop.example.com", "www.shop.example.com"), issued.getSubjectAlternativeNames());
        DomainValidation www = issued.getDomainValidationOptions().get(1);
        assertEquals("www.shop.example.com", www.domainName());
        assertEquals("HTTP", www.validationMethod());
        assertEquals("SUCCESS", www.validationStatus());
        assertNull(www.resourceRecord());
        String from = www.httpRedirect().redirectFrom();
        assertTrue(from.matches("http://www\\.shop\\.example\\.com/\\.well-known/pki-validation/[0-9a-f]{32}\\.txt"),
                from);
        String to = www.httpRedirect().redirectTo();
        assertTrue(to.matches("https://validation\\.us-east-1\\.acm-validations\\.aws/[0-9a-f]{12}/.+"), to);
        assertTrue(to.endsWith(from.substring(from.indexOf("/.well-known/"))), to);
        assertEquals(CertificateStatus.PENDING_VALIDATION, pending.getStatus());
        assertEquals("PENDING_VALIDATION", pending.getDomainValidationOptions().getFirst().validationStatus());
        assertEquals("CLOUDFRONT", pending.getManagedBy());
    }

    @Test
    void theExportOptionCannotBeChangedSoACloudFrontManagedKeyStaysUnexportable() {
        Certificate managed = service.requestCloudFrontManagedCertificate("shop.example.com", List.of(), "ENABLED",
                REGION);

        AwsException refused = assertThrows(AwsException.class, () -> service.updateCertificateOptions(
                managed.getArn(), new CertificateOptions(null, "ENABLED"), REGION));
        service.updateCertificateOptions(managed.getArn(), new CertificateOptions("DISABLED", "DISABLED"), REGION);

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("Export option for certificates cannot be updated", refused.getMessage());
        assertEquals(new CertificateOptions("DISABLED", "DISABLED"),
                service.describeCertificate(managed.getArn(), REGION).getCertOptions());
    }

    @Test
    void httpValidationIsNotRequestableThroughAcm() {
        assertThrows(IllegalArgumentException.class, () -> ValidationMethod.requestable("HTTP"));
        assertEquals(ValidationMethod.EMAIL, ValidationMethod.requestable("EMAIL"));
    }

    @ParameterizedTest
    @EnumSource(value = KeyAlgorithm.class, names = {"RSA_2048", "EC_prime256v1"})
    void importRefusesAMismatchedKeyWithoutAllocatingACertificate(KeyAlgorithm algorithm) {
        CertificateGenerator.GeneratedCertificate first = generator.generateSelfSignedCertificate(
                "import.example.test", List.of(), algorithm);
        CertificateGenerator.GeneratedCertificate other = generator.generateSelfSignedCertificate(
                "other.example.test", List.of(), algorithm);
        AwsException failure = assertThrows(AwsException.class, () -> service.importCertificate(
                first.certificatePem(), other.privateKeyPem(), null, null, null, REGION));
        assertEquals("ValidationException", failure.getErrorCode());
        assertTrue(service.getResources().isEmpty());
        Certificate retry = service.importCertificate(first.certificatePem(), first.privateKeyPem(),
                null, null, null, REGION);
        assertEquals(first.certificatePem(), service.getCertificate(retry.getArn(), REGION).getCertificateBody());
        assertEquals(first.privateKeyPem(), service.getCertificate(retry.getArn(), REGION).getPrivateKey());
    }

    @ParameterizedTest
    @EnumSource(value = KeyAlgorithm.class, names = {"RSA_2048", "EC_prime256v1"})
    void reimportRefusesAMismatchedKeyWithoutReplacingTheExistingMaterial(KeyAlgorithm algorithm) {
        CertificateGenerator.GeneratedCertificate original = generator.generateSelfSignedCertificate(
                "existing.example.test", List.of(), algorithm);
        Certificate existing = service.importCertificate(original.certificatePem(), original.privateKeyPem(),
                null, null, null, REGION);
        CertificateGenerator.GeneratedCertificate replacement = generator.generateSelfSignedCertificate(
                "replacement.example.test", List.of(), algorithm);
        AwsException failure = assertThrows(AwsException.class, () -> service.importCertificate(
                replacement.certificatePem(), original.privateKeyPem(), null, existing.getArn(), null, REGION));
        assertEquals("ValidationException", failure.getErrorCode());
        Certificate unchanged = service.getCertificate(existing.getArn(), REGION);
        assertEquals(original.certificatePem(), unchanged.getCertificateBody());
        assertEquals(original.privateKeyPem(), unchanged.getPrivateKey());
        assertEquals(1, service.getResources().size());
        Certificate retry = service.importCertificate(replacement.certificatePem(), replacement.privateKeyPem(),
                null, existing.getArn(), null, REGION);
        assertEquals(existing.getArn(), retry.getArn());
        assertEquals(replacement.certificatePem(), service.getCertificate(existing.getArn(), REGION).getCertificateBody());
        assertEquals(replacement.privateKeyPem(), service.getCertificate(existing.getArn(), REGION).getPrivateKey());
    }

    @Test
    void certificateIdComesFromAnArnInAnyPartitionOrABareId() {
        assertEquals("abc-123", Certificate.idFromArn("arn:aws:acm:us-east-1:000000000000:certificate/abc-123"));
        assertEquals("abc-123", Certificate.idFromArn("arn:aws-cn:acm:cn-north-1:000000000000:certificate/abc-123"));
        assertEquals("abc-123", Certificate.idFromArn("abc-123"));
    }

    @Test
    void pendingAcmExistsButCannotSupplyAnElbCertificate() {
        AcmService pending = newService(3600);
        Certificate certificate = pending.requestCertificate("pending.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, Map.of(), REGION);
        CertificateReferenceResolver resolver = new CertificateReferenceResolver(null, pending);
        assertTrue(resolver.exists(REGION, certificate.getArn()));
        assertEquals(false, resolver.isUsableAcmCertificate(REGION, certificate.getArn()));
        String owner = "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/test/one/two";
        AwsException failure = assertThrows(AwsException.class,
                () -> resolver.publishedMaterial(owner, REGION, certificate.getArn()));
        assertEquals("CertificateNotFound", failure.getErrorCode());
        assertEquals(CertificateStatus.PENDING_VALIDATION, pending.getCertificate(certificate.getArn(), REGION).getStatus());
    }

    @Test
    void attachedExportableCertificateCannotBeRevokedUntilDetached() {
        Certificate certificate = service.requestCertificate("revoke.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, new CertificateOptions(null, "ENABLED"), Map.of(), REGION);
        String owner = "arn:aws:cognito-idp:us-east-1:000000000000:userpool/revoke";
        service.addInUseBy(certificate.getArn(), owner, REGION);
        AwsException failure = assertThrows(AwsException.class,
                () -> service.revokeCertificate(certificate.getArn(), RevocationReason.KEY_COMPROMISE, REGION));
        assertAll(
                () -> assertEquals("ResourceInUseException", failure.getErrorCode()),
                () -> assertEquals(400, failure.getHttpStatus()),
                () -> assertEquals(CertificateStatus.ISSUED, service.getCertificate(certificate.getArn(), REGION).getStatus()),
                () -> assertEquals(List.of(owner), service.certificateInUseBy(certificate)));
        service.removeInUseBy(certificate.getArn(), owner, REGION);
        assertEquals(CertificateStatus.REVOKED,
                service.revokeCertificate(certificate.getArn(), RevocationReason.KEY_COMPROMISE, REGION).getStatus());
    }

    @Test
    void listPageScansLiveConsumersOnceAndRetainsPersistedUses() {
        Certificate first = service.requestCertificate("first.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, Map.of(), REGION);
        Certificate second = service.requestCertificate("second.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, Map.of(), REGION);
        service.requestCertificate("unused.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, Map.of(), REGION);
        service.addInUseBy(first.getArn(), "persisted-owner", REGION);
        AtomicInteger scans = new AtomicInteger();
        AcmCertificateReferenceProvider provider = mock();
        when(provider.acmCertificateReferences()).thenAnswer(call -> {
            scans.incrementAndGet();
            return List.of(new AcmCertificateReferenceProvider.CertificateReference(second.getArn(), "live-owner"));
        });
        Instance<AcmCertificateReferenceProvider> providers = mock();
        when(providers.iterator()).thenAnswer(call -> List.of(provider).iterator());
        service.referenceProviders = providers;
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AcmJsonHandler handler = new AcmJsonHandler(service, null, mapper);
        JsonNode response = (JsonNode) handler.handle("ListCertificates", mapper.createObjectNode(), REGION).getEntity();
        Map<String, Boolean> uses = new HashMap<>();
        response.path("CertificateSummaryList").forEach(row -> uses.put(row.path("CertificateArn").asString(),
                row.path("InUse").asBoolean()));
        assertAll(
                () -> assertEquals(1, scans.get()),
                () -> assertEquals(3, uses.size()),
                () -> assertEquals(true, uses.get(first.getArn())),
                () -> assertEquals(true, uses.get(second.getArn())),
                () -> assertEquals(1L, uses.values().stream().filter(value -> !value).count()));
        scans.set(0);
        JsonNode page = (JsonNode) handler.handle("ListCertificates", mapper.createObjectNode().put("MaxItems", 1),
                REGION).getEntity();
        assertEquals(1, page.path("CertificateSummaryList").size());
        assertTrue(page.has("NextToken"));
        assertEquals(1, scans.get());
    }

    @Test
    void capturedCertificateSummarySurvivesDeletion() {
        Certificate certificate = service.requestCertificate("list.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, Map.of(), REGION);
        service.deleteCertificate(certificate.getArn(), REGION);
        assertEquals(List.of(), service.certificateInUseBy(certificate));
        Map<String, List<String>> snapshot = service.certificateInUseBy(List.of(certificate));
        assertEquals(List.of(), snapshot.get(certificate.getArn()));
        assertThrows(UnsupportedOperationException.class, () -> snapshot.put("other", List.of()));
        assertThrows(UnsupportedOperationException.class, () -> snapshot.get(certificate.getArn()).add("other"));
    }

    @Test
    void anOlderImportNotificationReadsTheNewestCommittedMaterial() throws Exception {
        CertificateGenerator.GeneratedCertificate original = ca.issueServerCertificate(
                "rotation.example.test", List.of(), TlsKeyAlgorithm.RSA_2048, null);
        Certificate certificate = service.importCertificate(original.certificatePem(), original.privateKeyPem(),
                ca.caPem(), null, Map.of(), REGION);
        CertificateGenerator.GeneratedCertificate first = ca.issueServerCertificate(
                "rotation.example.test", List.of(), TlsKeyAlgorithm.RSA_2048, null);
        CertificateGenerator.GeneratedCertificate second = ca.issueServerCertificate(
                "rotation.example.test", List.of(), TlsKeyAlgorithm.RSA_2048, null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean pause = new AtomicBoolean(true);
        List<String> material = new CopyOnWriteArrayList<>();
        AcmCertificateReferenceProvider consumer = new AcmCertificateReferenceProvider() {
            @Override
            public List<CertificateReference> acmCertificateReferences() { return List.of(); }

            @Override
            public void certificateReimported(String arn, String region) {
                if (pause.getAndSet(false)) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(failure);
                    }
                }
                material.add(service.supplyWithCertificatesHeld(() -> service.getCertificate(arn, region).getCertificateBody()));
            }
        };
        Instance<AcmCertificateReferenceProvider> providers = mock();
        when(providers.iterator()).thenAnswer(call -> List.of(consumer).iterator());
        service.referenceProviders = providers;
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Certificate> older = worker.submit(() -> service.importCertificate(first.certificatePem(),
                    first.privateKeyPem(), ca.caPem(), certificate.getArn(), Map.of(), REGION));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            service.importCertificate(second.certificatePem(), second.privateKeyPem(), ca.caPem(),
                    certificate.getArn(), Map.of(), REGION);
            release.countDown();
            older.get(10, TimeUnit.SECONDS);
            assertEquals(List.of(second.certificatePem(), second.certificatePem()), material);
        } finally {
            release.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void aDeleteWaitsForReferencePublicationThenObservesTheConsumer() throws Exception {
        Certificate certificate = service.requestCertificate("delete.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, Map.of(), REGION);
        String consumer = "arn:aws:cognito-idp:us-east-1:000000000000:userpool/guarded";
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch deleting = new CountDownLatch(1);
        AtomicLong holder = new AtomicLong();
        AtomicLong waiter = new AtomicLong();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> publication = workers.submit(() -> service.supplyWithCertificatesHeld(() -> {
                holder.set(Thread.currentThread().threadId());
                held.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
                service.addInUseBy(certificate.getArn(), consumer, REGION);
                return null;
            }));
            assertTrue(held.await(5, TimeUnit.SECONDS));
            Future<AwsException> deletion = workers.submit(() -> {
                waiter.set(Thread.currentThread().threadId());
                deleting.countDown();
                return assertThrows(AwsException.class, () -> service.deleteCertificate(certificate.getArn(), REGION));
            });
            assertTrue(deleting.await(5, TimeUnit.SECONDS));
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiter.get());
                assertEquals(Thread.State.BLOCKED, info.getThreadState());
                assertEquals(holder.get(), info.getLockOwnerId());
            });
            release.countDown();
            publication.get(10, TimeUnit.SECONDS);
            assertEquals("ResourceInUseException", deletion.get(10, TimeUnit.SECONDS).getErrorCode());
            service.removeInUseBy(certificate.getArn(), consumer, REGION);
            service.deleteCertificate(certificate.getArn(), REGION);
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private AcmService newService(int validationWaitSeconds) {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        return new AcmService(new InMemoryStorage<>(), generator, ca, regionResolver, validationWaitSeconds);
    }

    @ParameterizedTest
    @EnumSource(value = KeyAlgorithm.class, names = {"RSA_2048", "EC_prime256v1", "EC_secp384r1"})
    void issuesALeafOfTheRequestedAlgorithmSignedByTheLocalCa(KeyAlgorithm algorithm) throws Exception {
        Certificate cert = service.requestCertificate("api.example.test", List.of("*.example.test"),
                ValidationMethod.DNS, null, algorithm, null, null, Map.of(), REGION);

        X509Certificate leaf = assertChainsToTheCa(cert);
        assertEquals(CertificateType.AMAZON_ISSUED, cert.getType());
        assertEquals(CertificateStatus.ISSUED, cert.getStatus());
        assertEquals(algorithm, cert.getKeyAlgorithm());
        assertEquals(algorithm.getAlgorithm(), leaf.getPublicKey().getAlgorithm());
        if (leaf.getPublicKey() instanceof RSAPublicKey rsa) {
            assertEquals(algorithm.getKeySize(), rsa.getModulus().bitLength());
        } else {
            assertEquals(algorithm.getKeySize(),
                    ((ECPublicKey) leaf.getPublicKey()).getParams().getCurve().getField().getFieldSize());
        }
        assertEquals(List.of("api.example.test", "*.example.test"), cert.getSubjectAlternativeNames());
        assertEquals(List.of("api.example.test", "*.example.test"),
                leaf.getSubjectAlternativeNames().stream().map(san -> san.get(1)).toList());
    }

    @Test
    void privateCertificateChainsToTheSameCaAndIsIssuedAtOnce() throws Exception {
        Certificate cert = newService(30).requestCertificate("internal.example.test", null, ValidationMethod.DNS,
                null, null, PCA_ARN, null, null, REGION);

        assertChainsToTheCa(cert);
        assertEquals(CertificateType.PRIVATE, cert.getType());
        assertEquals(CertificateStatus.ISSUED, cert.getStatus(), "a private certificate waits for no validation");
        assertEquals(KeyAlgorithm.RSA_2048, cert.getKeyAlgorithm(), "the default algorithm");
        assertEquals(List.of("SUCCESS"),
                cert.getDomainValidationOptions().stream().map(DomainValidation::validationStatus).toList());
    }

    @Test
    void pendingValidationCertificateHasSignedNothingUntilItIsIssued() throws Exception {
        AcmService pending = newService(-1);
        Certificate cert = pending.requestCertificate("pending.example.test", List.of(),
                ValidationMethod.EMAIL, null, KeyAlgorithm.RSA_2048, null, null, null, REGION);

        assertEquals(CertificateStatus.PENDING_VALIDATION, cert.getStatus());
        assertNull(cert.getIssuedAt());
        assertNull(cert.getSerial());
        assertNull(cert.getNotBefore());
        assertNull(cert.getNotAfter());
        assertNull(cert.getCertificateBody());

        pending.completeValidation(cert.getArn(), REGION);

        Certificate issued = pending.getCertificate(cert.getArn(), REGION);
        assertEquals(CertificateStatus.ISSUED, issued.getStatus());
        assertNotNull(issued.getIssuedAt());
        assertNotNull(issued.getSerial());
        assertChainsToTheCa(issued);
    }

    @Test
    void stillPendingCertificateHasLeftoverSigningMaterialRepairedOnRead() {
        AcmService pending = newService(-1);
        Certificate cert = pending.requestCertificate("legacy-pending.example.test", List.of(),
                ValidationMethod.EMAIL, null, KeyAlgorithm.RSA_2048, null, null, null, REGION);
        assertEquals(CertificateStatus.PENDING_VALIDATION, cert.getStatus());

        // Simulates a record an earlier release signed immediately regardless of status.
        cert.setSerial("ab:cd:ef");
        cert.setNotBefore(Instant.now());
        cert.setNotAfter(Instant.now().plusSeconds(100));

        Certificate repaired = pending.getCertificate(cert.getArn(), REGION);
        assertEquals(CertificateStatus.PENDING_VALIDATION, repaired.getStatus());
        assertNull(repaired.getSerial());
        assertNull(repaired.getNotBefore());
        assertNull(repaired.getNotAfter());
    }

    @Test
    void aNegativeWaitNeverIssuesAndZeroIssuesAtOnce() {
        AcmService never = newService(-1);
        Certificate pending = never.requestCertificate("never.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, null, REGION);
        pending.setCreatedAt(pending.getCreatedAt().minusSeconds(86_400));

        assertEquals(CertificateStatus.PENDING_VALIDATION, never.getCertificate(pending.getArn(), REGION).getStatus());
        assertEquals(CertificateStatus.ISSUED, newService(0).requestCertificate("now.example.test", List.of(),
                ValidationMethod.DNS, null, KeyAlgorithm.RSA_2048, null, null, null, REGION).getStatus());
    }

    @Test
    void pendingCertificateRefusesTheOperationsThatNeedAnIssuedOne() {
        AcmService pending = newService(-1);
        String arn = pending.requestCertificate("refuse.example.test", List.of(), ValidationMethod.EMAIL, null,
                KeyAlgorithm.RSA_2048, null, null, null, REGION).getArn();

        AwsException renew = assertThrows(AwsException.class, () -> pending.renewCertificate(arn, REGION));
        assertEquals("ResourceNotFoundException", renew.getErrorCode());
        assertEquals("Could not find an issued certificate " + arn, renew.getMessage());

        AwsException ct = assertThrows(AwsException.class,
                () -> pending.updateCertificateOptions(arn, new CertificateOptions("DISABLED", null), REGION));
        assertEquals("InvalidStateException", ct.getErrorCode());
        assertEquals("The selected certificate is not Issued and/or Valid.", ct.getMessage());

        AwsException method = assertThrows(AwsException.class,
                () -> pending.updateCertificateOptions(arn, new CertificateOptions(null, null), true, REGION));
        assertEquals("ValidationException", method.getErrorCode());
        assertEquals("Certificate is not issued", method.getMessage());

        AwsException export = assertThrows(AwsException.class,
                () -> pending.updateCertificateOptions(arn, new CertificateOptions(null, "ENABLED"), REGION));
        assertEquals("Export option for certificates cannot be updated", export.getMessage());

        AwsException revoke = assertThrows(AwsException.class,
                () -> pending.revokeCertificate(arn, RevocationReason.UNSPECIFIED, REGION));
        assertEquals("Export not allowed for certificate " + arn, revoke.getMessage());

        assertEquals(CertificateStatus.PENDING_VALIDATION, pending.getCertificate(arn, REGION).getStatus());
        assertEquals("ENABLED", pending.getCertificate(arn, REGION).getCertOptions()
                .certificateTransparencyLoggingPreference());
    }

    @Test
    void exportOfAPendingCertificateIsNotFoundRatherThanACrash() {
        AcmService pending = newService(-1);
        String arn = pending.requestCertificate("export.example.test", List.of(), ValidationMethod.DNS, null,
                KeyAlgorithm.RSA_2048, null, new CertificateOptions("ENABLED", "ENABLED"), null, REGION).getArn();

        AwsException failure = assertThrows(AwsException.class,
                () -> pending.exportCertificate(arn, Base64.getEncoder().encodeToString("passphrase".getBytes()), REGION));

        assertEquals("ResourceNotFoundException", failure.getErrorCode());
        assertEquals("Could not find an issued certificate " + arn, failure.getMessage());
    }

    @Test
    void listingByStatusSeparatesAPendingCertificateFromIssuedOnes() {
        AcmService pending = newService(-1);
        String arn = pending.requestCertificate("listed.example.test", List.of(), ValidationMethod.DNS, null,
                KeyAlgorithm.RSA_2048, null, null, null, REGION).getArn();

        assertTrue(pending.listCertificates(List.of(CertificateStatus.PENDING_VALIDATION), null, REGION, 100, null)
                .certificates().stream().anyMatch(c -> c.getArn().equals(arn)));
        assertTrue(pending.listCertificates(List.of(CertificateStatus.ISSUED), null, REGION, 100, null)
                .certificates().stream().noneMatch(c -> c.getArn().equals(arn)));
    }

    @Test
    void getCertificateOnAPendingCertificateIsRequestInProgress() {
        AcmService pending = newService(-1);
        String arn = pending.requestCertificate("get-pending.example.test", List.of(), ValidationMethod.DNS, null,
                KeyAlgorithm.RSA_2048, null, null, null, REGION).getArn();
        AcmJsonHandler handler = new AcmJsonHandler(pending, null, new ObjectMapper());

        AwsException failure = assertThrows(AwsException.class, () -> handler.handle("GetCertificate",
                new ObjectMapper().createObjectNode().put("CertificateArn", arn), REGION));

        assertEquals("RequestInProgressException", failure.getErrorCode());
        assertEquals("Certificate " + arn + " in account 000000000000 not yet issued", failure.getMessage());
    }

    @Test
    void repeatingTheCurrentExportValueOnAPendingCertificateIsNotAnExportChange() {
        AcmService pending = newService(-1);
        String arn = pending.requestCertificate("same-export.example.test", List.of(), ValidationMethod.EMAIL, null,
                KeyAlgorithm.RSA_2048, null, new CertificateOptions("ENABLED", "ENABLED"), null, REGION).getArn();

        AwsException failure = assertThrows(AwsException.class,
                () -> pending.updateCertificateOptions(arn, new CertificateOptions(null, "ENABLED"), REGION));

        assertEquals("InvalidStateException", failure.getErrorCode());
        assertEquals("The selected certificate is not Issued and/or Valid.", failure.getMessage());
    }

    @Test
    void revokingAnImportedCertificateIsNotAPublicCertificate() {
        CertificateGenerator.GeneratedCertificate generated = generator.generateSelfSignedCertificate(
                "imported.example.test", List.of(), KeyAlgorithm.RSA_2048);
        String arn = service.importCertificate(generated.certificatePem(), generated.privateKeyPem(), null, null,
                null, REGION).getArn();

        AwsException failure = assertThrows(AwsException.class,
                () -> service.revokeCertificate(arn, RevocationReason.UNSPECIFIED, REGION));

        assertEquals("Certificate " + arn + " is not a public certificate.", failure.getMessage());
    }

    @Test
    void subjectAlternativeNamesAreHeldToTheDomainNamePattern() {
        AwsException failure = assertThrows(AwsException.class, () -> service.requestCertificate("ok.example.test",
                List.of("a.*.example.test"), ValidationMethod.DNS, null, KeyAlgorithm.RSA_2048, null, null, null, REGION));

        assertEquals("ValidationException", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("'subjectAlternativeNames' failed to satisfy constraint"));
    }

    @Test
    void requestRejectsADomainNameThatBreaksTheModelPattern() {
        for (String bad : List.of("*.*.example.test", "a.*.example.test", "localhost", "-a.example.test")) {
            AwsException failure = assertThrows(AwsException.class, () -> service.requestCertificate(bad, List.of(),
                    ValidationMethod.DNS, null, KeyAlgorithm.RSA_2048, null, null, null, REGION), bad);
            assertEquals("ValidationException", failure.getErrorCode(), bad);
            assertTrue(failure.getMessage().startsWith("1 validation error detected: Value of the input at "
                    + "'domainName' failed to satisfy constraint: Member must satisfy regular expression pattern: "), bad);
        }
        assertEquals("*.example.test", service.requestCertificate("*.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, null, REGION).getDomainName());
    }

    @Test
    void aCertificateArnIsHeldToTheModelPatternAndAMissingOneIsNotFound() {
        AwsException malformed = assertThrows(AwsException.class,
                () -> service.describeCertificate("not-an-acm-arn-0123456789", REGION));
        assertEquals("ValidationException", malformed.getErrorCode());
        assertTrue(malformed.getMessage().startsWith("1 validation error detected: Value of the input at "
                + "'certificateArn' failed to satisfy constraint: Member must satisfy regular expression pattern: arn:"));

        String missing = "arn:aws:acm:us-east-1:000000000000:certificate/00000000-0000-0000-0000-000000000000";
        AwsException notFound = assertThrows(AwsException.class, () -> service.describeCertificate(missing, REGION));
        assertEquals("ResourceNotFoundException", notFound.getErrorCode());
        assertEquals("Could not find certificate " + missing + ".", notFound.getMessage());
        assertEquals(400, notFound.getHttpStatus());
    }

    @Test
    void dnsValidationRecordsCarryALabelAndShareOneRecordForAWildcardAndItsApex() {
        AcmService pending = newService(-1);
        Certificate cert = pending.requestCertificate("dns.example.test", List.of("*.dns.example.test", "www.dns.example.test"),
                ValidationMethod.DNS, null, KeyAlgorithm.RSA_2048, null, null, null, REGION);

        Map<String, ResourceRecord> byName = new HashMap<>();
        cert.getDomainValidationOptions().forEach(v -> byName.put(v.domainName(), v.resourceRecord()));
        assertEquals(byName.get("dns.example.test"), byName.get("*.dns.example.test"));
        assertNotEquals(byName.get("dns.example.test"), byName.get("www.dns.example.test"));
        ResourceRecord record = byName.get("dns.example.test");
        assertTrue(record.name().matches("_[0-9a-f]{32}\\.dns\\.example\\.test\\."), record.name());
        assertTrue(record.value().matches("_[0-9a-f]{32}\\.[a-z0-9]+\\.acm-validations\\.aws\\."), record.value());
    }

    @Test
    void emailValidationReportsTheApprovalMailboxesAndNoDnsRecord() {
        // Issue #3252: the CNAME under _<token>.<domain> belongs to DNS validation only; an EMAIL
        // certificate reports instead where the approval mail went.
        Certificate cert = newService(30).requestCertificate("probe.example.test", List.of("*.probe.example.test"),
                ValidationMethod.EMAIL, null, KeyAlgorithm.RSA_2048, null, null, null, REGION);

        assertEquals(CertificateStatus.PENDING_VALIDATION, cert.getStatus());
        assertNull(cert.getIssuedAt());
        assertEquals(2, cert.getDomainValidationOptions().size());
        for (DomainValidation validation : cert.getDomainValidationOptions()) {
            assertEquals("EMAIL", validation.validationMethod());
            assertEquals("PENDING_VALIDATION", validation.validationStatus());
            assertNull(validation.resourceRecord(), "no DNS record for " + validation.domainName());
            assertEquals("probe.example.test", validation.validationDomain(),
                    "the wildcard is validated through its base domain");
            assertEquals(List.of("admin@probe.example.test", "administrator@probe.example.test",
                    "hostmaster@probe.example.test", "postmaster@probe.example.test", "webmaster@probe.example.test"),
                    validation.validationEmails());
        }
    }

    @Test
    void emailValidationFollowsTheConfiguredWaitLikeDnsValidation() {
        Certificate cert = service.requestCertificate("issued.example.test", List.of(),
                ValidationMethod.EMAIL, null, KeyAlgorithm.RSA_2048, null, null, null, REGION);

        assertEquals(CertificateStatus.ISSUED, cert.getStatus());
        DomainValidation validation = cert.getDomainValidationOptions().get(0);
        assertEquals("SUCCESS", validation.validationStatus());
        assertNull(validation.resourceRecord());
        assertEquals(5, validation.validationEmails().size());
    }

    @Test
    void dnsValidationCarriesNoValidationEmails() {
        Certificate cert = service.requestCertificate("dns.example.test", List.of(), ValidationMethod.DNS,
                null, KeyAlgorithm.RSA_2048, null, null, null, REGION);

        DomainValidation validation = cert.getDomainValidationOptions().get(0);
        assertEquals("CNAME", validation.resourceRecord().type());
        assertNull(validation.validationEmails());
    }

    @Test
    void domainValidationOptionsChooseTheValidationDomain() {
        Certificate cert = service.requestCertificate("site.sub.example.test", List.of("api.sub.example.test"),
                ValidationMethod.EMAIL, null, KeyAlgorithm.RSA_2048, null, null, null,
                Map.of("site.sub.example.test", "example.test"), REGION);

        DomainValidation site = cert.getDomainValidationOptions().get(0);
        assertEquals("site.sub.example.test", site.domainName());
        assertEquals("example.test", site.validationDomain());
        assertTrue(site.validationEmails().contains("admin@example.test"));
        DomainValidation api = cert.getDomainValidationOptions().get(1);
        assertEquals("api.sub.example.test", api.validationDomain(), "no option given: the domain itself");
    }

    @Test
    void domainValidationOptionsMustNameACertificateDomainAndASuperdomain() {
        AwsException unrelated = assertThrows(AwsException.class, () -> service.requestCertificate(
                "site.example.test", List.of(), ValidationMethod.EMAIL, null, KeyAlgorithm.RSA_2048, null, null, null,
                Map.of("other.example.test", "example.test"), REGION));
        assertEquals("InvalidDomainValidationOptionsException", unrelated.getErrorCode());

        AwsException notASuperdomain = assertThrows(AwsException.class, () -> service.requestCertificate(
                "site.example.test", List.of(), ValidationMethod.EMAIL, null, KeyAlgorithm.RSA_2048, null, null, null,
                Map.of("site.example.test", "example.net"), REGION));
        assertEquals("InvalidDomainValidationOptionsException", notASuperdomain.getErrorCode());
    }

    @Test
    void anIdempotentReplayReturnsTheSameCertificateInsteadOfIssuingAnother() {
        Certificate first = service.requestCertificate("same.example.test", List.of(), ValidationMethod.DNS,
                "token-1", KeyAlgorithm.RSA_2048, null, null, null, REGION);

        Certificate replay = service.requestCertificate("same.example.test", List.of(), ValidationMethod.DNS,
                "token-1", KeyAlgorithm.RSA_2048, null, null, null, REGION);

        assertEquals(first.getArn(), replay.getArn());
        assertEquals(first.getCertificateBody(), replay.getCertificateBody(), "no second leaf is minted");
        assertEquals(1, service.listCertificates(null, null, REGION, 100, null).certificates().size());
        AwsException refused = assertThrows(AwsException.class, () -> service.requestCertificate(
                "same.example.test", List.of(), ValidationMethod.DNS, "token-1", KeyAlgorithm.EC_prime256v1,
                null, null, null, REGION));
        assertEquals("IdempotencyException", refused.getErrorCode());
    }

    @Test
    void anImportKeepsTheUploadedChainAndAnImportWithoutOneHasNone() {
        FlociCertificateAuthority otherCa = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("other-ca"));
        CertificateGenerator.GeneratedCertificate leaf = otherCa.issueServerCertificate(
                "imported.example.test", List.of(), TlsKeyAlgorithm.RSA_2048, null);

        Certificate withChain = service.importCertificate(leaf.certificatePem(), leaf.privateKeyPem(),
                otherCa.caPem(), null, null, REGION);
        Certificate withoutChain = service.importCertificate(leaf.certificatePem(), leaf.privateKeyPem(),
                null, null, null, REGION);

        assertEquals(CertificateType.IMPORTED, withChain.getType());
        assertEquals(otherCa.caPem(), withChain.getCertificateChain(), "an import keeps the chain it was given");
        assertEquals(otherCa.certificate().getSubjectX500Principal().getName(), withChain.getIssuer());
        assertEquals(leaf.certificatePem(), withChain.getCertificateBody());
        assertNull(withoutChain.getCertificateChain());
    }

    @Test
    void exportReturnsTheStoredChainForPrivateAndForExportEnabledPublicCertificates() {
        String passphrase = Base64.getEncoder().encodeToString("abcd1234".getBytes(StandardCharsets.US_ASCII));
        Certificate privateCert = service.requestCertificate("export-private.example.test", null,
                ValidationMethod.DNS, null, null, PCA_ARN, null, null, REGION);
        Certificate publicCert = service.requestCertificate("export-public.example.test", null,
                ValidationMethod.DNS, null, null, null, new CertificateOptions(null, "ENABLED"), null, REGION);
        Certificate ecCert = service.requestCertificate("export-ec.example.test", null, ValidationMethod.DNS, null,
                KeyAlgorithm.EC_prime256v1, PCA_ARN, null, null, REGION);

        Certificate exportedPrivate = service.exportCertificate(privateCert.getArn(), passphrase, REGION);
        Certificate exportedPublic = service.exportCertificate(publicCert.getArn(), passphrase, REGION);
        Certificate exportedEc = service.exportCertificate(ecCert.getArn(), passphrase, REGION);

        assertEquals(privateCert.getCertificateBody(), exportedPrivate.getCertificateBody());
        assertEquals(ca.caPem(), exportedPrivate.getCertificateChain());
        assertEquals(ca.caPem(), exportedPublic.getCertificateChain());
        assertEquals(ca.caPem(), exportedEc.getCertificateChain());
        assertTrue(exportedPrivate.getPrivateKey().startsWith("-----BEGIN ENCRYPTED PRIVATE KEY-----"));
        assertTrue(exportedEc.getPrivateKey().startsWith("-----BEGIN ENCRYPTED PRIVATE KEY-----"),
                "an EC private key is exportable too");
    }

    @ParameterizedTest
    @EnumSource(value = KeyAlgorithm.class, names = {"RSA_2048", "EC_prime256v1"})
    void renewReissuesThePrivateCertificateUnderTheSameArn(KeyAlgorithm algorithm) throws Exception {
        Certificate requested = service.requestCertificate("renew.example.test", List.of("www.renew.example.test"),
                ValidationMethod.DNS, null, algorithm, PCA_ARN, new CertificateOptions(null, "ENABLED"),
                Map.of("team", "edge"), null, REGION);
        String arn = requested.getArn();
        String originalBody = requested.getCertificateBody();
        String originalKey = requested.getPrivateKey();
        String originalSerial = requested.getSerial();

        Certificate renewed = service.renewCertificate(arn, REGION);

        Certificate stored = service.getCertificate(arn, REGION);
        assertEquals(arn, renewed.getArn());
        assertTrue(!originalBody.equals(stored.getCertificateBody()), "the renewed body is new material");
        assertTrue(!originalSerial.equals(stored.getSerial()), "the renewed leaf has its own serial");
        assertTrue(!originalKey.equals(stored.getPrivateKey()), "renewal mints a fresh key pair");
        X509Certificate leaf = assertChainsToTheCa(stored);
        assertEquals(algorithm, generator.detectKeyAlgorithm(leaf.getPublicKey()));
        assertEquals(List.of("renew.example.test", "www.renew.example.test"), stored.getSubjectAlternativeNames());
        assertEquals(List.of("renew.example.test", "www.renew.example.test"),
                leaf.getSubjectAlternativeNames().stream().map(san -> san.get(1)).toList());
        assertEquals(Map.of("team", "edge"), stored.getTags());
        assertEquals("ENABLED", stored.getCertOptions().export());
        assertEquals(CertificateStatus.ISSUED, stored.getStatus());

        String passphrase = Base64.getEncoder().encodeToString("abcd1234".getBytes(StandardCharsets.US_ASCII));
        Certificate exported = service.exportCertificate(arn, passphrase, REGION);
        assertEquals(stored.getCertificateBody(), exported.getCertificateBody());
        assertEquals(ca.caPem(), exported.getCertificateChain());
    }

    @Test
    void renewRefusesAPublicCertificateWithoutTouchingItsMaterial() {
        Certificate requested = service.requestCertificate("renew-public.example.test", null, ValidationMethod.DNS,
                null, null, null, null, null, REGION);
        String originalBody = requested.getCertificateBody();

        AwsException failure = assertThrows(AwsException.class,
                () -> service.renewCertificate(requested.getArn(), REGION));

        assertEquals("InvalidArnException", failure.getErrorCode());
        assertEquals(originalBody, service.getCertificate(requested.getArn(), REGION).getCertificateBody());
    }

    @Test
    void renewStoresANewRecordAndLeavesTheOldMaterialPaired() {
        Certificate requested = service.requestCertificate("renew-record.example.test", List.of(),
                ValidationMethod.DNS, null, KeyAlgorithm.RSA_2048, PCA_ARN, new CertificateOptions(null, "ENABLED"),
                Map.of(), null, REGION);
        String originalBody = requested.getCertificateBody();
        String originalKey = requested.getPrivateKey();
        service.addInUseBy(requested.getArn(), "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/a/b/c",
                REGION);

        Certificate renewed = service.renewCertificate(requested.getArn(), REGION);

        assertTrue(renewed != requested, "renewal replaces the stored record instead of mutating it");
        assertTrue(service.getCertificate(requested.getArn(), REGION) == renewed);
        assertEquals(originalBody, requested.getCertificateBody(), "a reader holding the old record keeps its body");
        assertEquals(originalKey, requested.getPrivateKey(), "and the key that pairs with it");
        assertEquals(requested.getInUseBy(), renewed.getInUseBy());
        assertEquals(requested.getCreatedAt(), renewed.getCreatedAt());
        Certificate described = service.describeCertificate(requested.getArn(), REGION);
        assertEquals(renewed.getCertificateBody(), described.getCertificateBody());
        assertEquals(renewed.getNotAfter(), described.getNotAfter());
        String passphrase = Base64.getEncoder().encodeToString("abcd1234".getBytes(StandardCharsets.US_ASCII));
        assertEquals(renewed.getCertificateBody(),
                service.exportCertificate(requested.getArn(), passphrase, REGION).getCertificateBody());
    }

    @Test
    void renewNotifiesAttachedConsumersOutsideTheGuard() {
        Certificate requested = service.requestCertificate("renew-consumer.example.test", List.of(),
                ValidationMethod.DNS, null, KeyAlgorithm.RSA_2048, PCA_ARN, null, Map.of(), null, REGION);
        List<String> material = new CopyOnWriteArrayList<>();
        AtomicBoolean heldGuard = new AtomicBoolean();
        AcmCertificateReferenceProvider consumer = new AcmCertificateReferenceProvider() {
            @Override
            public List<CertificateReference> acmCertificateReferences() { return List.of(); }

            @Override
            public void certificateReimported(String arn, String region) {
                heldGuard.set(Thread.holdsLock(service));
                material.add(service.getCertificate(arn, region).getCertificateBody());
            }
        };
        Instance<AcmCertificateReferenceProvider> providers = mock();
        when(providers.iterator()).thenAnswer(call -> List.of(consumer).iterator());
        service.referenceProviders = providers;

        Certificate renewed = service.renewCertificate(requested.getArn(), REGION);

        assertEquals(List.of(renewed.getCertificateBody()), material, "the consumer reloads the renewed material");
        assertTrue(!heldGuard.get(), "consumers are notified after the ACM guard is released");
    }

    @Test
    void concurrentRequestsEachGetTheirOwnCertificateChainedToTheCa() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Certificate>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                String domain = "burst-" + i + ".example.test";
                futures.add(pool.submit(() -> {
                    start.await();
                    return service.requestCertificate(domain, List.of(), ValidationMethod.DNS, null,
                            KeyAlgorithm.RSA_2048, null, null, null, REGION);
                }));
            }
            start.countDown();

            Set<String> arns = new HashSet<>();
            Set<String> serials = new HashSet<>();
            for (Future<Certificate> future : futures) {
                Certificate cert = future.get(60, TimeUnit.SECONDS);
                assertChainsToTheCa(cert);
                arns.add(cert.getArn());
                serials.add(cert.getSerial());
            }
            assertEquals(threads, arns.size(), "every request gets its own ARN");
            assertEquals(threads, serials.size(), "every leaf gets its own serial");
            assertEquals(threads, service.listCertificates(null, null, REGION, 100, null).certificates().size());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The certificate is a server leaf issued by the CA, the chain is exactly the CA's PEM, the pair
     * builds a PKIX path with that chain as the only trust anchor, the stored private key belongs to
     * the leaf, and every metadata field equals what the certificate itself says.
     */
    private X509Certificate assertChainsToTheCa(Certificate cert) throws Exception {
        X509Certificate leaf = Pem.parseCertificate(cert.getCertificateBody());
        assertEquals(ca.caPem(), cert.getCertificateChain(), "CertificateChain is the CA PEM");
        assertEquals(ca.certificate().getSubjectX500Principal(), leaf.getIssuerX500Principal());
        assertTrue(ca.isIssuedByUs(leaf), "signed by the CA key");
        assertEquals(-1, leaf.getBasicConstraints(), "a leaf, not a CA");
        assertEquals(SERVER_AND_CLIENT_AUTH, leaf.getExtendedKeyUsage());

        X509Certificate anchor = Pem.parseCertificate(cert.getCertificateChain());
        PKIXParameters params = new PKIXParameters(Set.of(new TrustAnchor(anchor, null)));
        params.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(
                CertificateFactory.getInstance("X.509").generateCertPath(List.of(leaf)), params);

        assertTrue(Pem.isPair(Pem.parsePrivateKey(cert.getPrivateKey()), leaf.getPublicKey()),
                "the stored private key matches the certificate");
        assertEquals(leaf.getSubjectX500Principal().getName(), cert.getSubject());
        assertEquals(ca.certificate().getSubjectX500Principal().getName(), cert.getIssuer());
        assertEquals(leaf.getSerialNumber(), new BigInteger(cert.getSerial().replace(":", ""), 16));
        assertEquals(leaf.getNotBefore().toInstant(), cert.getNotBefore());
        assertEquals(leaf.getNotAfter().toInstant(), cert.getNotAfter());
        assertEquals("SHA512WITHRSA", cert.getSignatureAlgorithm(), "the RSA CA's signature, whatever the leaf key");
        return leaf;
    }

    @Test
    void reimportKeepsTheTagsOfTheCertificate() {
        CertificateGenerator.GeneratedCertificate original = generator.generateSelfSignedCertificate(
                "tagged.example.test", List.of(), KeyAlgorithm.EC_prime256v1);
        Certificate existing = service.importCertificate(original.certificatePem(), original.privateKeyPem(),
                null, null, Map.of("team", "payments"), REGION);
        CertificateGenerator.GeneratedCertificate replacement = generator.generateSelfSignedCertificate(
                "tagged.example.test", List.of(), KeyAlgorithm.EC_prime256v1);

        service.importCertificate(replacement.certificatePem(), replacement.privateKeyPem(),
                null, existing.getArn(), null, REGION);

        assertEquals(Map.of("team", "payments"), service.getCertificate(existing.getArn(), REGION).getTags());
    }
}
