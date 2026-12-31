package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.amplify.AmplifyService.HostedApp;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AmplifyDomainServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String DOMAIN = "site.test";
    private static final int NEVER = -1;

    private final MutableClock clock = new MutableClock();
    private final AccountAwareStorageBackend<DomainAssociation> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final Set<String> gen3Hosts = new HashSet<>();
    private final AcmService acm = mock(AcmService.class);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private Route53Service route53;
    private AmplifyDomainStore domains;
    private AmplifyService amplify;
    private final TlsCertificateManager certificates = mock(TlsCertificateManager.class);
    private AmplifyDomainService service;
    private String appId;

    @BeforeEach
    void setUp() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        when(config.services().cloudfront().domainSuffix()).thenReturn(Optional.empty());
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().route53().defaultNameserver1()).thenReturn(Optional.empty());
        when(config.services().route53().defaultNameserver2()).thenReturn(Optional.empty());
        when(config.services().route53().defaultNameserver3()).thenReturn(Optional.empty());
        when(config.services().route53().defaultNameserver4()).thenReturn(Optional.empty());
        route53 = new Route53Service(storage, config, regions, mock(Ec2Service.class));
        when(acm.dnsValidationRecord(anyString())).thenAnswer(call ->
                new io.floci.aws.services.acm.model.ResourceRecord("_abc." + call.getArgument(0) + ".", "CNAME",
                        "_def.acm-validations.aws."));
        waiting(NEVER);
    }

    /** Starts over with ACM's validation wait at {@code seconds}. */
    private void waiting(int seconds) {
        domains = new AmplifyDomainStore(stored, gen3Hosts::contains, route53, seconds, clock);
        amplify = new AmplifyService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT),
                new AmplifyJobStore(AccountAwareStorageBackend.inMemory(ACCOUNT), mock(S3Service.class), regions,
                        mock(AmplifyBuilder.class), mock(AmplifyCompute.class)),
                new AmplifyVisits(), domains, regions, certificates, mock(WafV2Service.class),
                mock(RoleCredentials.class));
        service = new AmplifyDomainService(amplify, domains, acm, regions, config);
        appId = app();
    }

    /** What AWS answered for the same request. */
    @Test
    void newDomainKnowsNoRecordsYet() {
        JsonNode created = create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"","branchName":"main"}]}""");

        assertEquals(json("""
                {"autoSubDomainCreationPatterns":null,"autoSubDomainIAMRole":null,
                 "certificate":{"certificateVerificationDNSRecord":null,"customCertificateArn":null,
                                "type":"AMPLIFY_MANAGED"},
                 "certificateVerificationDNSRecord":null,
                 "domainAssociationArn":"arn:aws:amplify:us-east-1:000000000000:apps/%s/domains/site.test",
                 "domainName":"site.test","domainStatus":"CREATING","enableAutoSubDomain":false,"statusReason":null,
                 "subDomains":[{"dnsRecord":"* CNAME <pending>","verified":false,
                                "subDomainSetting":{"branchName":"main","prefix":""}}],
                 "updateStatus":null}""".formatted(appId)), created);
        assertTrue(get().at("/subDomains/0/subDomainSetting/prefix").isNull());
    }

    @Test
    void domainWithoutAZoneWaitsForItsRecords() {
        create(www());

        assertEquals("PENDING_VERIFICATION", status());
        assertEquals("_abc.site.test. CNAME _def.acm-validations.aws.",
                get().path("certificateVerificationDNSRecord").stringValue());
        assertTrue(amplify.hostedApp("www.site.test").isEmpty());

        // A zone made later gets the records from the caller, one after the other.
        String zone = zone(DOMAIN);
        record(zone, "_abc.site.test", "_def.acm-validations.aws");
        assertEquals("AWAITING_APP_CNAME", status());
        record(zone, "www.site.test", target());
        assertEquals("AVAILABLE", status());
        assertTrue(get().at("/subDomains/0/verified").booleanValue());
        assertEquals("main", amplify.hostedApp("WWW.site.test:4566").map(HostedApp::label).orElseThrow());
    }

    @Test
    void waitOfAcmStandsInForAnotherDnsProvider() {
        waiting(10);
        create(www());

        assertEquals("PENDING_VERIFICATION", status());
        clock.advance(Duration.ofSeconds(10));
        assertEquals("AVAILABLE", status());
    }

    @Test
    void recordsAreWrittenToTheZoneOfTheAccountAndRemovedAgain() {
        String zone = zone(DOMAIN);
        create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"","branchName":"main"},
                 {"prefix":"www","branchName":"main"},{"prefix":"*","branchName":"dev"}]}""");

        assertEquals("AVAILABLE", status());
        assertEquals(List.of("A site.test.", "CNAME *.site.test.", "CNAME _abc.site.test.", "CNAME www.site.test."),
                names(zone));

        service.update(appId, DOMAIN, json("""
                {"subDomainSettings":[{"prefix":"www","branchName":"dev"}]}"""), REGION);
        assertEquals(List.of("CNAME _abc.site.test.", "CNAME www.site.test."), names(zone));

        service.delete(appId, DOMAIN, REGION);
        assertEquals(List.of(), names(zone));
        assertEquals("NotFoundException", refused(this::get).getErrorCode());
    }

    @Test
    void recordOfTheCallerIsKept() {
        String zone = zone(DOMAIN);
        record(zone, "www.site.test", "elsewhere.test");
        create(www());

        assertEquals("AWAITING_APP_CNAME", status());
        service.delete(appId, DOMAIN, REGION);
        assertEquals(List.of("CNAME www.site.test."), names(zone));
    }

    @Test
    void nameWithAnotherRecordGetsNoCname() {
        String zone = zone(DOMAIN);
        record(zone, "TXT", "www.site.test", "\"a\"");

        create(www());

        assertEquals(List.of("CNAME _abc.site.test.", "TXT www.site.test."), names(zone));
    }

    @Test
    void automaticSubdomainLeavesAHostOfAnotherAppAlone() {
        create(www());
        String first = appId;
        appId = app();
        create("{\"domainName\":\"site.test\",\"enableAutoSubDomain\":true,\"subDomainSettings\":[]}");

        branch(appId, "www");
        branch(appId, "new");

        assertEquals(List.of("new"), get().path("subDomains").valueStream()
                .map(subDomain -> subDomain.at("/subDomainSetting/prefix").stringValue()).toList());
        assertEquals(List.of("www.site.test"), amplify.customDomains(amplify.getBranch(first, "main", REGION)));
    }

    @Test
    void hostOfItsOwnWinsOverTheWildcard() {
        waiting(0);
        create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"*","branchName":"dev"},
                 {"prefix":"www","branchName":"main"}]}""");

        assertEquals("main", label("www.site.test"));
        assertEquals("dev", label("any.site.test"));
        assertTrue(amplify.hostedApp("site.test").isEmpty());
        assertTrue(amplify.hostedApp("www.other.test").isEmpty());
    }

    @Test
    void branchesGetAndLoseTheirAutomaticSubdomain() {
        waiting(0);
        create("""
                {"domainName":"site.test","enableAutoSubDomain":true,"autoSubDomainCreationPatterns":["feature/*"],
                 "subDomainSettings":[]}""");

        branch(appId, "feature/a");
        branch(appId, "other");
        assertEquals("feature-a", label("feature-a.site.test"));
        assertTrue(amplify.hostedApp("other.site.test").isEmpty());
        assertEquals(List.of("feature-a.site.test"),
                amplify.customDomains(amplify.getBranch(appId, "feature/a", REGION)));

        amplify.deleteBranch(appId, "feature/a", REGION);
        assertTrue(get().path("subDomains").isEmpty());
    }

    @Test
    void zoneDecidesBeforeTheWait() {
        waiting(0);
        String zone = zone(DOMAIN);
        record(zone, "www.site.test", "elsewhere.test");
        create(www());

        assertEquals("AWAITING_APP_CNAME", status());
        assertTrue(amplify.hostedApp("www.site.test").isEmpty());
    }

    @Test
    void addressRecordIsNoCname() {
        create(www());
        String zone = zone(DOMAIN);
        record(zone, "_abc.site.test", "_def.acm-validations.aws");
        record(zone, "A", "www.site.test", target());

        assertEquals("AWAITING_APP_CNAME", status());
    }

    @Test
    void sameRecordOfTheCallerIsKept() {
        String zone = zone(DOMAIN);
        record(zone, "_abc.site.test", "_def.acm-validations.aws");
        create(www());

        assertEquals("AVAILABLE", status());
        service.update(appId, DOMAIN, json("{\"enableAutoSubDomain\":true}"), REGION);
        service.delete(appId, DOMAIN, REGION);
        assertEquals(List.of("CNAME _abc.site.test."), names(zone));
    }

    @Test
    void certificateRecordStaysForTheOtherAppOfTheDomain() {
        String zone = zone(DOMAIN);
        create(www());
        String first = appId;
        appId = app();
        create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"api","branchName":"main"}]}""");

        service.delete(first, DOMAIN, REGION);
        assertEquals(List.of("CNAME _abc.site.test.", "CNAME api.site.test."), names(zone));
        assertEquals("AVAILABLE", status());

        service.delete(appId, DOMAIN, REGION);
        assertEquals(List.of(), names(zone));
    }

    @Test
    void closestWildcardHasTheHost() {
        waiting(0);
        create("""
                {"domainName":"sub.site.test","subDomainSettings":[{"prefix":"*","branchName":"main"}]}""");
        create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"*","branchName":"dev"}]}""");

        assertEquals("main", label("a.sub.site.test"));
        assertEquals("dev", label("a.site.test"));
    }

    @Test
    void domainLeadsToItsBranchAmongThoseOfOneDisplayName() {
        waiting(0);
        for (String name : List.of("old", "new")) {
            amplify.createBranch(appId, MAPPER.createObjectNode().put("branchName", name).put("displayName", "shared"),
                    REGION);
        }
        create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"a","branchName":"old"},
                 {"prefix":"b","branchName":"new"}]}""");

        assertEquals("old", branchOf("a.site.test"));
        assertEquals("new", branchOf("b.site.test"));
    }

    @Test
    void deletedBranchTakesEverySubdomainAlong() {
        waiting(0);
        create("""
                {"domainName":"site.test","enableAutoSubDomain":true,"subDomainSettings":[
                 {"prefix":"*","branchName":"main"}]}""");
        branch(appId, "feature");
        service.update(appId, DOMAIN, json("{\"enableAutoSubDomain\":false}"), REGION);
        assertEquals("feature", label("feature.site.test"));

        amplify.deleteBranch(appId, "feature", REGION);

        assertEquals(1, get().path("subDomains").size());
    }

    @Test
    void customCertificateHasToBeIssuedForEverySubdomain() {
        String body = """
                {"domainName":"site.test","subDomainSettings":[{"prefix":"","branchName":"main"},
                 {"prefix":"*","branchName":"main"}],
                 "certificateSettings":{"type":"CUSTOM",
                  "customCertificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/a"}}""";
        certificate(CertificateStatus.PENDING_VALIDATION, "site.test", "*.site.test");
        assertRefused("BadRequestException", body);
        certificate(CertificateStatus.ISSUED, "*.site.test");
        assertRefused("BadRequestException", body);
        certificate(CertificateStatus.ISSUED, "SITE.test", "*.site.test");
        // ACM looks a certificate up by its id alone.
        assertRefused("BadRequestException", body.replace("000000000000", "111111111111"));
        create(body);

        assertEquals("BadRequestException", refused(() -> service.update(appId, DOMAIN, json("""
                {"subDomainSettings":[{"prefix":"a.b","branchName":"main"}]}"""), REGION)).getErrorCode());
    }

    @Test
    void hostNameOfAGen3AppIsRefused() {
        gen3Hosts.add("www.site.test");

        assertEquals("BadRequestException", refused(() -> create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"www","branchName":"main"}]}"""))
                .getErrorCode());
    }

    @Test
    void customCertificateIsInUseWhileADomainNamesIt() {
        AmplifyAcmCertificateReferences references = new AmplifyAcmCertificateReferences(
                new AmplifyDomainStore(stored, gen3Hosts::contains, route53, NEVER, clock));
        String arn = "arn:aws:acm:us-east-1:000000000000:certificate/a";
        certificate(CertificateStatus.ISSUED, "*.site.test");
        JsonNode created = create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"www","branchName":"main"}],
                 "certificateSettings":{"type":"CUSTOM","customCertificateArn":"%s"}}""".formatted(arn));
        assertEquals(List.of(new CertificateReference(arn, created.path("domainAssociationArn").stringValue())),
                references.acmCertificateReferences());

        service.update(appId, DOMAIN, json("{\"certificateSettings\":{\"type\":\"AMPLIFY_MANAGED\"}}"), REGION);

        assertEquals(List.of(), references.acmCertificateReferences());
    }

    /** What AWS answered for a name under {@code example.com}. */
    @Test
    void domainThatAcmHasToReviewFails() {
        JsonNode created = create("""
                {"domainName":"a.example.com","subDomainSettings":[{"prefix":"","branchName":"main"}]}""");
        assertEquals("CREATING", created.path("domainStatus").stringValue());

        JsonNode failed = service.get(appId, "a.example.com", REGION);

        assertEquals("FAILED", failed.path("domainStatus").stringValue());
        assertTrue(failed.path("statusReason").stringValue().startsWith("We require additional verification to "));
        assertTrue(failed.path("certificateVerificationDNSRecord").isNull());
        assertTrue(failed.path("updateStatus").isNull());
        assertFalse(failed.at("/subDomains/0/verified").booleanValue());
        create("""
                {"domainName":"notexample.com","subDomainSettings":[{"prefix":"","branchName":"main"}]}""");
        assertEquals("PENDING_VERIFICATION",
                service.get(appId, "notexample.com", REGION).path("domainStatus").stringValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            0 issue "letsencrypt.org"                             | FAILED
            0 issue ";"                                           | FAILED
            0 issue "amazon.com"                                  | AVAILABLE
            0 issue "letsencrypt.org",0 issue "AmazonTrust.com; a=b" | AVAILABLE
            0 issue "amazon.com",0 issuewild "letsencrypt.org"    | FAILED
            0 issuewild "awstrust.com"                            | AVAILABLE
            0 iodef "mailto:a@site.test"                          | AVAILABLE
            0 issue "amazon.com",128 other "x"                    | FAILED
            0 issue "amazon.com",0 other "x"                      | AVAILABLE
            128 issue "amazon.com"                                | AVAILABLE
            """)
    void certificateNeedsCaaRecordsThatAllowAmazon(String values, String status) {
        record(zone(DOMAIN), "CAA", DOMAIN, values.split(","));
        create(www());

        assertEquals(status, status());
        assertEquals("FAILED".equals(status), amplify.hostedApp("www.site.test").isEmpty());
        assertEquals("FAILED".equals(status), get().path("statusReason").isString());
    }

    @Test
    void closestCaaRecordsCount() {
        String zone = zone("test");
        record(zone, "CAA", "test", "0 issue \"letsencrypt.org\"");
        record(zone, "CAA", DOMAIN, "0 issue \"amazon.com\"");
        create(www());
        assertEquals("AVAILABLE", status());

        create("""
                {"domainName":"other.test","subDomainSettings":[{"prefix":"","branchName":"main"}]}""");
        assertEquals("FAILED", service.get(appId, "other.test", REGION).path("domainStatus").stringValue());
    }

    @Test
    void outcomeOfTheCertificateStays() {
        String zone = zone(DOMAIN);
        create(www());
        assertEquals("AVAILABLE", status());
        record(zone, "CAA", DOMAIN, "0 issue \"letsencrypt.org\"");
        assertEquals("AVAILABLE", status());

        certificate(CertificateStatus.ISSUED, "*.site.test");
        service.update(appId, DOMAIN, json("""
                {"certificateSettings":{"type":"CUSTOM",
                 "customCertificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/a"}}"""), REGION);
        assertEquals("AVAILABLE", status());
        service.update(appId, DOMAIN, json("{\"certificateSettings\":{\"type\":\"AMPLIFY_MANAGED\"}}"), REGION);
        assertEquals("FAILED", status());
        assertEquals("UPDATE_FAILED", get().path("updateStatus").stringValue());
    }

    @Test
    void domainWithoutItsRecordFailsAfterTwoDays() {
        create(www());
        clock.advance(Duration.ofHours(48).minusSeconds(1));
        assertEquals("PENDING_VERIFICATION", status());

        clock.advance(Duration.ofSeconds(1));
        assertEquals("FAILED", status());
        assertTrue(get().path("statusReason").stringValue().startsWith("[AmplifyWaitTimeout] "));

        record(zone(DOMAIN), "_abc.site.test", "_def.acm-validations.aws");
        assertEquals("FAILED", status());
    }

    @Test
    void waitLongerThanTwoDaysFailsWheneverItIsRead() {
        waiting((int) Duration.ofHours(72).toSeconds());
        create(www());

        clock.advance(Duration.ofHours(73));
        assertEquals("FAILED", status());
    }

    /** A change of a domain holds the lock while it writes records, and visitors of every site would wait for it. */
    @Test
    void visitDoesNotWaitForAChangeOfADomain() throws Exception {
        zone(DOMAIN);
        create(www());
        assertEquals("AVAILABLE", status());

        synchronized (domains) {
            assertTrue(CompletableFuture.supplyAsync(() -> amplify.hostedApp("www.site.test"))
                    .get(10, TimeUnit.SECONDS).isPresent());
        }
    }

    @Test
    void hostsAreInTheServerCertificate() {
        doAnswer(call -> {
            assertFalse(Thread.holdsLock(amplify.lock(REGION)));
            return null;
        }).when(certificates).ensureHosts(anyCollection());
        create("""
                {"domainName":"site.test","enableAutoSubDomain":true,
                 "subDomainSettings":[{"prefix":"","branchName":"main"}]}""");
        verify(certificates).ensureHosts(List.of("site.test"));

        service.update(appId, DOMAIN,
                json("{\"subDomainSettings\":[{\"prefix\":\"*\",\"branchName\":\"main\"}]}"), REGION);
        verify(certificates).ensureHosts(List.of("*.site.test"));

        branch(appId, "new");
        verify(certificates).ensureHosts(argThat(hosts -> hosts.contains("new.site.test")));
    }

    @Test
    void customCertificateNeedsNoVerification() {
        certificate(CertificateStatus.ISSUED, "*.site.test");
        create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"www","branchName":"main"}],
                 "certificateSettings":{"type":"CUSTOM",
                  "customCertificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/a"}}""");
        assertEquals("AWAITING_APP_CNAME", status());
        assertTrue(get().path("certificateVerificationDNSRecord").isNull());

        JsonNode updated = service.update(appId, DOMAIN,
                json("{\"certificateSettings\":{\"type\":\"AMPLIFY_MANAGED\"}}"), REGION);
        assertEquals("UPDATING", updated.path("domainStatus").stringValue());
        assertEquals("PENDING_VERIFICATION", get().path("updateStatus").stringValue());
        assertTrue(get().at("/certificate/customCertificateArn").isNull());
    }

    @Test
    void unusableRequestsAreRefused() {
        create(www());
        assertRefused("BadRequestException", www());
        assertRefused("ValidationException", """
                {"domainName":"not_a_valid_domain!!","subDomainSettings":[{"prefix":"","branchName":"main"}]}""");
        assertRefused("NotFoundException", """
                {"domainName":"b.test","subDomainSettings":[{"prefix":"","branchName":"none"}]}""");
        for (String prefix : List.of("*x", "a.*.b", "a..b", "a.", "-a")) {
            assertRefused("BadRequestException", """
                    {"domainName":"b.test","subDomainSettings":[{"prefix":"%s","branchName":"main"}]}"""
                    .formatted(prefix));
        }
        assertRefused("BadRequestException", """
                {"domainName":"b.test","subDomainSettings":[],"certificateSettings":{"type":"CUSTOM"}}""");
        for (int i = 0; i < 4; i++) {
            create("{\"domainName\":\"n" + i + ".test\",\"subDomainSettings\":[]}");
        }
        assertRefused("LimitExceededException", "{\"domainName\":\"n5.test\",\"subDomainSettings\":[]}");
    }

    @Test
    void hostIsOfOneDomainAtATime() {
        create(www());
        String first = appId;
        appId = app();

        assertRefused("BadRequestException", www());
        amplify.deleteApp(first, REGION);
        create(www());
    }

    @Test
    void domainOfAnotherAccountNeedsASubdomain() {
        stored.putForAccount(OTHER_ACCOUNT, REGION + "/dother/site.test.", new DomainAssociation(OTHER_ACCOUNT, REGION,
                "dother", "arn:aws:amplify:us-east-1:111111111111:apps/dother/domains/site.test", DOMAIN, false, null,
                null, "AMPLIFY_MANAGED", null, null, "dx.cloudfront.net", List.of(), List.of(), 0, false,
                null));

        assertEquals("The requested domain cannot be used by this AWS account. Please contact AWS support for "
                + "assistance.", refused(() -> create("""
                {"domainName":"site.test","subDomainSettings":[{"prefix":"","branchName":"main"}]}""")).getMessage());
        create(www());
    }

    @Test
    void domainsAreListedInPages() {
        create("{\"domainName\":\"b.test\",\"subDomainSettings\":[]}");
        create("{\"domainName\":\"a.test\",\"subDomainSettings\":[]}");

        PaginatedResult<ObjectNode> first = service.list(appId, 1, null, REGION);
        assertEquals("a.test", first.items().getFirst().path("domainName").stringValue());
        PaginatedResult<ObjectNode> second = service.list(appId, 1, first.nextToken(), REGION);
        assertEquals("b.test", second.items().getFirst().path("domainName").stringValue());
        assertNull(second.nextToken());
    }

    private static String www() {
        return "{\"domainName\":\"site.test\",\"subDomainSettings\":[{\"prefix\":\"www\",\"branchName\":\"main\"}]}";
    }

    private String app() {
        String id = amplify.createApp(json("{\"name\":\"site\"}"), REGION).getAppId();
        branch(id, "main");
        branch(id, "dev");
        return id;
    }

    private void branch(String app, String name) {
        amplify.createBranch(app, MAPPER.createObjectNode().put("branchName", name), REGION);
    }

    private JsonNode create(String body) {
        return service.create(appId, json(body), REGION);
    }

    private JsonNode get() {
        return service.get(appId, DOMAIN, REGION);
    }

    private String status() {
        return get().path("domainStatus").stringValue();
    }

    private String target() {
        return get().at("/subDomains/0/dnsRecord").stringValue().split(" ")[2];
    }

    private String label(String host) {
        return amplify.hostedApp(host).map(HostedApp::label).orElseThrow();
    }

    private String branchOf(String host) {
        return amplify.hostedApp(host).flatMap(amplify::hostedBranch).orElseThrow().branch().getBranchName();
    }

    private void certificate(CertificateStatus status, String name, String... others) {
        Certificate certificate = new Certificate();
        certificate.setStatus(status);
        certificate.setDomainName(name);
        certificate.setSubjectAlternativeNames(List.of(others));
        certificate.setArn("arn:aws:acm:us-east-1:000000000000:certificate/a");
        when(acm.describeCertificate(anyString(), anyString())).thenReturn(certificate);
    }

    private String zone(String name) {
        return route53.createHostedZone(name, name, null, null).zone().getId();
    }

    private void record(String zone, String name, String target) {
        record(zone, "CNAME", name, target);
    }

    private void record(String zone, String type, String name, String... values) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(60L);
        record.setRecords(Stream.of(values).map(ResourceRecord::new).toList());
        route53.changeResourceRecordSets(zone, List.of(Map.of("action", "CREATE", "rrs", record)), null);
    }

    /** The type and name of each record of the zone but its SOA and NS. */
    private List<String> names(String zone) {
        return route53.listResourceRecordSets(zone, null, null, 0).stream()
                .filter(record -> !Set.of("SOA", "NS").contains(record.getType()))
                .map(record -> record.getType() + " " + record.getName().replace("\\052", "*")).sorted().toList();
    }

    private void assertRefused(String code, String body) {
        assertEquals(code, refused(() -> create(body)).getErrorCode(), body);
    }

    private static AwsException refused(Executable call) {
        return assertThrows(AwsException.class, call);
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
