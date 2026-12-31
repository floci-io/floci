package io.floci.aws.services.amplify;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyVisits.Visited;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.wafv2.WafV2Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AmplifyAccessLogsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Instant NOW = Instant.parse("2026-12-27T10:00:00Z");
    private static final String URL = "http://floci.example/logs.csv";

    private final S3Service s3 = mock(S3Service.class);
    private final AmplifyVisits visits = new AmplifyVisits();
    private AmplifyService amplify;
    private AmplifyAccessLogs logs;
    private App app;
    private String appId;
    private String domain;

    @BeforeEach
    void setUp() {
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        AmplifyJobStore store = new AmplifyJobStore(AccountAwareStorageBackend.inMemory(ACCOUNT), s3, regions,
                mock(AmplifyBuilder.class), mock(AmplifyCompute.class));
        amplify = new AmplifyService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), store, visits,
                mock(AmplifyDomainStore.class), regions, mock(TlsCertificateManager.class), mock(WafV2Service.class),
                mock(RoleCredentials.class));
        when(s3.ownsBucket(anyString())).thenReturn(true);
        PreSignedUrlGenerator urls = mock(PreSignedUrlGenerator.class);
        when(urls.generatePresignedUrl(anyString(), anyString(), startsWith("accesslogs/"), eq("GET"), anyInt(),
                eq(REGION))).thenReturn(URL);
        logs = new AmplifyAccessLogs(amplify, visits, store, urls, Clock.fixed(NOW, ZoneOffset.UTC),
                "http://floci.example");
        app = amplify.createApp(json("{\"name\":\"site\"}"), REGION);
        appId = app.getAppId();
        amplify.createBranch(appId, json("{\"branchName\":\"main\"}"), REGION);
        amplify.createBranch(appId, json("{\"branchName\":\"dev\"}"), REGION);
        domain = appId + ".amplifyapp.com";
    }

    @Test
    void visitIsALineWithEveryColumn() {
        visit("main", NOW.minusSeconds(5), "/a,b.html");

        List<String> lines = csv("").lines().toList();
        assertEquals(2, lines.size());
        assertEquals(33, lines.getFirst().split(",").length);
        assertEquals("2026-12-27,09:59:55,-,12,192.0.2.1,GET,main." + domain + ",\"/a,b.html\",200,-,probe,x=1,-,Miss,"
                + "id-1,main." + domain + ",http,-,0.250,-,-,-,Miss,HTTP/1.1,-,-,5000,0.250,Miss,text/html,12,-,-",
                lines.get(1));
    }

    @Test
    void rangeIncludesBothEndsAndIsTwoWeeksWithoutTimes() {
        for (int days : List.of(15, 14, 0)) {
            visit("main", NOW.minus(Duration.ofDays(days)), "/" + days);
        }
        assertEquals(List.of("/14", "/0"), paths(csv("")));

        long end = NOW.minus(Duration.ofDays(14)).getEpochSecond();
        assertEquals(List.of("/15", "/14"),
                paths(csv(",\"startTime\":" + (end - 86_400) + ",\"endTime\":" + end)));
    }

    @Test
    void domainOfOneBranchLeavesTheOthersOut() {
        visit("main", NOW, "/main");
        visit("dev", NOW, "/dev");
        for (String host : List.of("dev." + domain, "dev." + appId + ".amplifyapp.localhost.floci.io")) {
            domain = host;
            assertEquals(List.of("/dev"), paths(csv("")));
        }
    }

    @Test
    void requestsThatCannotBeAnsweredAreRefused() {
        long now = NOW.getEpochSecond();
        assertRefused("BadRequestException", ",\"startTime\":" + (now - 15 * 86_400));
        assertRefused("BadRequestException", ",\"startTime\":\"yesterday\"");
        assertRefused("BadRequestException", ",\"startTime\":" + now + ",\"endTime\":" + (now - 1));
        for (String extreme : List.of("1e309", "-1e18", "253402300800")) {
            assertRefused("BadRequestException", ",\"startTime\":" + extreme + ",\"endTime\":" + extreme);
        }
        for (String unknown : List.of("example.com", "none." + domain)) {
            domain = unknown;
            assertRefused("NotFoundException", "");
        }
        domain = "not a domain";
        assertRefused("ValidationException", "");
        domain = "example.com";
        appId = "dnone";
        assertRefused("NotFoundException", "");
    }

    @Test
    void onlyTheLatestVisitsAreKeptAndNoneOfADeletedApp() {
        for (int i = 0; i <= AmplifyVisits.MAX_PER_APP; i++) {
            visit("main", NOW, "/" + i);
        }
        List<Visited> kept = visits.between(app, Optional.empty(), NOW, NOW);
        assertEquals(AmplifyVisits.MAX_PER_APP, kept.size());
        assertEquals("/1", kept.getFirst().path());

        amplify.deleteApp(appId, REGION);
        assertTrue(visits.between(app, Optional.empty(), NOW, NOW).isEmpty());
        verify(s3).deleteObjectsWithPrefix(anyString(), eq("accesslogs/" + appId + "/"), any());
    }

    @Test
    void appWithThePinnedIdOfADeletedOneStartsWithoutVisits() {
        JsonNode pinned = json("{\"name\":\"site\",\"tags\":{\"floci:override-id\":\"dpinned\"}}");
        app = amplify.createApp(pinned, REGION);
        amplify.deleteApp("dpinned", REGION);
        // A visit that was still being answered when its app was deleted.
        app.setCreateTime(1);
        visit("main", NOW, "/old");

        assertTrue(visits.between(amplify.createApp(pinned, REGION), Optional.empty(), NOW, NOW).isEmpty());
    }

    @Test
    void purgeOfAnAccountRemovesItsVisits() {
        visit("main", NOW, "/");
        amplify.purgeAccount("111111111111");
        assertEquals(1, visits.between(app, Optional.empty(), NOW, NOW).size());

        amplify.purgeAccount(ACCOUNT);
        assertTrue(visits.between(app, Optional.empty(), NOW, NOW).isEmpty());
    }

    private void visit(String label, Instant at, String path) {
        visits.add(app, new Visited(at, "192.0.2.1", 5000, "GET", label, label + "." + app.getDefaultDomain(), path,
                "x=1", 200, null, "probe", null, "http", "HTTP/1.1", "text/html", 12, 0.25, "id-1"));
    }

    private String csv(String times) {
        assertEquals(URL, generate(times));
        ArgumentCaptor<byte[]> stored = ArgumentCaptor.forClass(byte[].class);
        verify(s3, atLeastOnce()).putObject(anyString(), anyString(), stored.capture(), eq("text/csv"), any());
        return new String(stored.getValue(), StandardCharsets.UTF_8);
    }

    private String generate(String times) {
        return logs.generate(appId, json("{\"domainName\":\"" + domain + "\"" + times + "}"), REGION);
    }

    private static JsonNode json(String body) {
        return new ObjectMapper().readTree(body);
    }

    private void assertRefused(String code, String times) {
        assertEquals(code, assertThrows(AwsException.class, () -> generate(times)).getErrorCode());
    }

    private static List<String> paths(String csv) {
        return csv.lines().skip(1).map(line -> line.split(",")[7]).toList();
    }
}
