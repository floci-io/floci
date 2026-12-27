package io.floci.aws.services.amplify;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.AmplifySite.Answer;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.CustomRule;
import io.floci.aws.services.amplify.model.Job;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AmplifySiteTest {

    private static final String HOST = "main.dabc.amplifyapp.com";
    private static final String SITE = "files/dabc/main/0000000001/SITE/";
    private static final String SPA = "</^[^.]+$|\\.(?!(css|gif|ico|jpg|js|png|txt|svg|woff|woff2|ttf|map|json|webp)$)"
            + "([^.]+$)/>";

    private final AmplifySiteFiles files = mock(AmplifySiteFiles.class);
    private final AmplifySite site = new AmplifySite(files);
    private final App app = new App();
    private final Branch branch = new Branch();

    @BeforeEach
    void setUp() {
        app.setAppId("dabc");
        branch.setBranchName("main");
        deployed("index.html", "about.html", "docs/index.html", "styles/main.css", "a b.txt", "404.html");
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "/, 200, index.html, -",
        "/about, 200, about.html, -",
        "/about.html, 200, about.html, -",
        "/docs/, 200, docs/index.html, -",
        "/docs, 301, -, /docs/",
        "/a%20b.txt, 200, a b.txt, -",
        "/missing.css, 404, -, -",
        "/missing, 301, -, /missing/",
        "/missing/, 404, -, -",
        "//evil, 301, -, /evil/",
        "/../DEPLOY/artifacts.zip, 404, -, -",
        "/%2e%2e/DEPLOY/artifacts.zip, 404, -, -",
        "/%zz.css, 404, -, -",
        "/missing%2Ecss, 404, -, -",
        "/about%2Ehtml, 200, about.html, -"})
    void pathsAreServedWithCleanUrls(String path, int status, String file, String location) {
        assertAnswer(get(path, null), status, file, location);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", delimiter = '|', value = {
        "/original.html | /destination.html | 301 | /original.html | - | 301 | - | /destination.html",
        "/docs/<*> | /documents/<*> | 301 | /docs/a/b.html | x=1 | 301 | - | /documents/a/b.html?x=1",
        "/docs/<*> | /documents/<*> | 302 | /docs/a | - | 302 | - | /documents/a",
        "/old | https://example.com?q=set | 301 | /old | x=1 | 301 | - | https://example.com?q=set",
        "/docs/<year>/<month> | /d/<month>/<year> | 301 | /docs/2026/12 | - | 301 | - | /d/12/2026",
        "/docs/<year>/<month> | /d/<month>/<year> | 301 | /docs/2026/12/1.x | - | 404 | - | -",
        "/docs?id=<blog> | /documents/<blog> | 301 | /docs | id=7&x=1 | 301 | - | /documents/7",
        "/docs?id=<blog> | /documents/<blog> | 301 | /docs | x=1 | 301 | - | /docs/?x=1",
        "/assets/<*> | /styles/<*> | 200 | /assets/main.css | - | 200 | styles/main.css | -",
        "/<*> | /index.html | 200 | /styles/main.css | - | 200 | index.html | -",
        "/<*> | /404.html | 404 | /missing.css | - | 404 | 404.html | -",
        "/<*> | /404.html | 404 | /styles/main.css | - | 200 | styles/main.css | -",
        "/<*> | /index.html | 404-200 | /route | - | 200 | index.html | -",
        "/<*> | /gone.html | 404 | /missing.css | - | 404 | - | -",
        "/<*>/x | /index.html | 200 | /a/x | - | 301 | - | /a/x/",
        "https://main.dabc.amplifyapp.com | https://www.example.com | 302 | /a.html | - | 302 | - "
                + "| https://www.example.com/a.html",
        "https://main.dabc.amplifyapp.com/a | https://www.example.com | 302 | /a.css | - | 404 | - | -",
        "/api/<*> | https://api.example.com/<*> | 200 | /api/x | - | 502 | - | -"})
    void rulesOfTheUserGuideApply(String source, String target, String status, String path, String query, int answered,
                                  String file, String location) {
        app.setCustomRules(List.of(new CustomRule(source, target, status, null)));

        assertAnswer(get(path, query), answered, file, location);
    }

    @Test
    void singlePageAppRuleLeavesItsFilesAlone() {
        app.setCustomRules(List.of(new CustomRule(SPA, "/index.html", "200", null)));

        assertAnswer(get("/users/7", null), 200, "index.html", null);
        assertAnswer(get("/styles/main.css", null), 200, "styles/main.css", null);
    }

    @Test
    void firstRuleThatMatchesWinsAndAConditionIsNotMet() {
        app.setCustomRules(List.of(new CustomRule("/docs/<*>", "/us/<*>", "302", "<US>"),
                new CustomRule("</(/>", "/broken", "301", null),
                new CustomRule("/docs/<*>", "/first/<*>", "301", null),
                new CustomRule("/docs/a.html", "/second.html", "301", null)));

        assertAnswer(get("/docs/a.html", null), 301, null, "/first/a.html");
    }

    @Test
    void ruleThatCannotBeAppliedIsSkipped() {
        app.setCustomRules(List.of(new CustomRule("</^/(a+)+$/>", "/slow", "301", null),
                new CustomRule("/<*>", "/x\r\nSet-Cookie: a=b", "301", null)));

        assertAnswer(get("/" + "a".repeat(60) + "!.css", null), 404, null, null);
    }

    @Test
    void folderRedirectKeepsTheQuery() {
        assertAnswer(get("/docs", "x=1"), 301, null, "/docs/?x=1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\n", "# no rules\n", "customHeaders:\n", "just text"})
    void headersFileWithoutRulesAddsNone(String document) throws IOException {
        app.setCustomHeaders(document);
        assertEquals(Map.of(), get("/", null).headers());
        deployed("index.html", "customHttp.yml");
        when(files.head(anyString(), eq(SITE + "customHttp.yml"), anyInt()))
                .thenReturn(document.getBytes(StandardCharsets.UTF_8));
        assertEquals(200, get("/", null).status());
        assertEquals(Map.of(), get("/", null).headers());
    }

    @Test
    void headerThatIsNotOneHttpLineIsNotSent() {
        app.setCustomHeaders("[{\"pattern\":\"**\",\"headers\":[{\"key\":\"X Bad\",\"value\":\"a\"},"
                + "{\"key\":\"X-Split\",\"value\":\"a\\r\\nX-Other: b\"},{\"key\":\"X-Good\",\"value\":\"a\"}]}]");

        assertEquals(Map.of("X-Good", "a"), get("/", null).headers());
    }

    @Test
    void branchCredentialsWinOverTheApps() {
        app.setEnableBasicAuth(true);
        app.setBasicAuthCredentials(kept("app:secret"));
        assertEquals(401, get("/", null).status());
        assertEquals(200, get("/", null, "app:secret").status());

        branch.setEnableBasicAuth(true);
        branch.setBasicAuthCredentials(kept("branch:secret"));
        assertEquals(401, get("/", null, "app:secret").status());
        assertEquals(200, get("/", null, "branch:secret").status());
        assertEquals(401, site.answer(hosted(), "GET", HOST, "/", null, "Basic %%%").status());
    }

    @Test
    void customHeadersFollowTheirPatternAndCacheControlOnlyA200() {
        app.setCustomHeaders("""
                [{"pattern":"**/*","headers":[{"key":"X-All","value":"on"},{"key":"Cache-Control","value":"no-cache"},
                 {"key":"Content-Length","value":"1"}]},
                 {"pattern":"/styles/*","headers":[{"key":"X-Style","value":"on"}]}]""");

        assertEquals(Map.of("X-All", "on", "Cache-Control", "no-cache", "X-Style", "on"),
                get("/styles/main.css", null).headers());
        assertEquals(Map.of("X-All", "on"), get("/missing.css", null).headers());
    }

    @Test
    void deployedHeadersFileWinsOverTheApps() throws IOException {
        app.setCustomHeaders("[{\"pattern\":\"**\",\"headers\":[{\"key\":\"X-From\",\"value\":\"app\"}]}]");
        deployed("index.html", "customHttp.yml");
        when(files.head(anyString(), eq(SITE + "customHttp.yml"), anyInt())).thenReturn("""
                customHeaders:
                  - pattern: '*.html'
                    headers:
                      - key: X-From
                        value: file
                """.getBytes(StandardCharsets.UTF_8));

        assertEquals(Map.of("X-From", "file"), get("/index.html", null).headers());
    }

    @ParameterizedTest
    @CsvSource({"**/*, /a/b/c.css, true", "**, /, true", "*.json, /a.json, true", "*.json, /a/b.json, false",
        "/path/*, /path/a, true", "/path/*, /path/a/b, false", "a/**/z, /a/z, true", "a/**/z, /a/b/c/z, true"})
    void headerPatternsMatchBySegment(String pattern, String path, boolean matches) {
        assertEquals(matches, AmplifyHeaderRules.matches(pattern, path));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "GET, /, -, 0, -, /, -",
        "GET, /blog/1, a=b, 0, -, /blog/1?a=b, -",
        "POST, /api/a%20b, -, 0, -, /api/a%20b, -",
        "GET, /_app/main.js, -, 200, _app/main.js, -, -",
        "GET, /_app/missing.js, -, 404, -, -, -",
        "GET, /_app/missing, -, 404, -, -, -",
        "GET, /_app/page, -, 404, -, -, -",
        "GET, /_app/, -, 200, _app/index.html, -, -",
        "POST, /_app/main.js, -, 405, -, -, -",
        "GET, /favicon.ico, -, 200, favicon.ico, -, -",
        "GET, /feed.xml, x=1, 0, -, /feed.xml?x=1, -",
        "HEAD, /feed.xml, -, 404, -, -, -",
        "GET, /_image, -, 501, -, -, -",
        "GET, /docs/a.html, -, 0, -, /docs/a.html, docs/a.html",
        "HEAD, /docs/a, -, 0, -, /docs/a, -",
        "GET, /old/1, x=1, 0, -, /blog/1?x=1, -",
        "GET, /compute/default/server.js, -, 0, -, /compute/default/server.js, -",
        "GET, /_app/../../compute/default/server.js, -, 404, -, -, -"})
    void manifestRoutesARequestToAFileOrTheServer(String method, String path, String query, int status, String file,
                                                  String serverUri, String notFound) throws IOException {
        serverSide();
        app.setCustomRules(List.of(new CustomRule("/old/<*>", "/blog/<*>", "200", null)));

        Answer answer = site.answer(built(), method, HOST, path, query, null);

        assertAnswer(answer, status, file == null ? null : "static/" + file, null);
        assertEquals(serverUri, answer.server() == null ? null : answer.server().uri());
        assertEquals("/feed.xml".equals(path) && serverUri != null,
                answer.server() != null && answer.server().fallback());
        if (notFound != null) {
            assertAnswer(answer.server().notFound().orElseThrow(), 200, "static/" + notFound, null);
        } else if (answer.server() != null) {
            assertEquals(Optional.empty(), answer.server().notFound());
        }
    }

    @Test
    void ruleForMissingPathsLeavesTheServersPathsAlone() throws IOException {
        serverSide();
        app.setCustomRules(List.of(new CustomRule("/<*>", "/favicon.ico", "404", null)));

        assertEquals("/blog/1", site.answer(built(), "GET", HOST, "/blog/1", null, null).server().uri());
        assertAnswer(site.answer(built(), "GET", HOST, "/_app/missing.js", null, null), 404, "static/favicon.ico",
                null);
    }

    @Test
    void cacheControlOfARouteYieldsToTheSitesOwnHeaders() throws IOException {
        serverSide();
        assertEquals(Map.of("Cache-Control", "max-age=9"),
                site.answer(built(), "GET", HOST, "/_app/main.js", null, null).headers());

        app.setCustomHeaders("[{\"pattern\":\"**\",\"headers\":[{\"key\":\"Cache-Control\",\"value\":\"no-store\"}]}]");
        assertEquals(Map.of("Cache-Control", "no-store"),
                site.answer(built(), "GET", HOST, "/_app/main.js", null, null).headers());
        assertEquals(Map.of(), site.answer(built(), "GET", HOST, "/", null, null).server().headers().apply(404));
    }

    @Test
    void onlyABuildOfAServerSideAppHasAServer() throws IOException {
        serverSide();
        assertNull(site.answer(hosted(), "GET", HOST, "/", null, null).server());
        assertEquals(405, site.answer(hosted(), "POST", HOST, "/", null, null).status());

        HostedBranch hosted = built();
        Job job = hosted.deployed().orElseThrow();
        assertNull(site.answer(new HostedBranch(hosted.accountId(), hosted.region(), app, branch,
                Optional.of(job.withBuild(new Job.Build("RELEASE", null, null, null, false)))), "GET", HOST, "/", null,
                null).server());
        // The platform of the app is that of its next job.
        app.setPlatform("WEB");
        assertEquals("/", site.answer(hosted, "GET", HOST, "/", null, null).server().uri());
    }

    /** Deploys a server-side rendered app with a route of each kind. */
    private void serverSide() throws IOException {
        deployed("deploy-manifest.json", "static/_app/main.js", "static/_app/page.html",
                "static/_app/index.html", "static/favicon.ico", "static/docs/a.html",
                "compute/default/server.js");
        when(files.head(anyString(), eq(SITE + "deploy-manifest.json"), anyInt())).thenReturn("""
                {"version": 1, "framework": {"name": "any", "version": "1"}, "imageSettings": {},
                 "computeResources": [{"name": "default", "runtime": "nodejs22.x", "entrypoint": "server.js"}],
                 "routes": [
                  {"path": "/_app/*", "target": {"kind": "Static", "cacheControl": "max-age=9"}},
                  {"path": "/_image", "target": {"kind": "ImageOptimization"}},
                  {"path": "/docs/*", "target": {"kind": "Compute", "src": "default"}, "fallback": {"kind": "Static"}},
                  {"path": "/compute/*", "target": {"kind": "Compute", "src": "default"}},
                  {"path": "/*.*", "target": {"kind": "Static"}, "fallback": {"kind": "Compute", "src": "default"}},
                  {"path": "/*", "target": {"kind": "Compute", "src": "default"}}]}
                """.getBytes(StandardCharsets.UTF_8));
    }

    private HostedBranch built() {
        HostedBranch manual = hosted();
        return new HostedBranch(manual.accountId(), manual.region(), app, branch,
                manual.deployed().map(job -> job.withBuild(new Job.Build("RELEASE", null, null, null, true))));
    }

    @Test
    void branchWithoutADeploymentIsNotFound() {
        assertEquals(404, site.answer(new HostedBranch("000000000000", "us-east-1", app, branch, Optional.empty()),
                "GET", HOST, "/", null, null).status());
    }

    @ParameterizedTest
    @CsvSource({"a.css, text/css", "a.mjs, text/javascript", "a.WOFF2, font/woff2",
        "LICENSE, application/octet-stream"})
    void filesGetTheTypeABrowserNeeds(String name, String type) {
        assertEquals(type, AmplifySiteFiles.contentType(name));
    }

    private void deployed(String... names) {
        Set<String> keys = Set.copyOf(Arrays.stream(names).map(name -> SITE + name).toList());
        when(files.exists(anyString(), anyString())).thenAnswer(call -> keys.contains(call.<String>getArgument(1)));
    }

    private Answer get(String path, String query) {
        return site.answer(hosted(), "GET", HOST, path, query, null);
    }

    private Answer get(String path, String query, String credentials) {
        return site.answer(hosted(), "GET", HOST, path, query,
                "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
    }

    private HostedBranch hosted() {
        Job job = new Job("000000000000", "us-east-1", "dabc", "main", 1, "arn", Job.SUCCEED, 0, true, 0.0, 0.0, null,
                null, null, "files", List.of(), null);
        return new HostedBranch("000000000000", "us-east-1", app, branch, Optional.of(job));
    }

    private static String kept(String credentials) {
        return Base64.getEncoder().encodeToString(Digests.sha256(credentials.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertAnswer(Answer answer, int status, String file, String location) {
        assertEquals(status, answer.status());
        assertEquals(location, answer.location());
        if (file == null) {
            assertNull(answer.key());
        } else {
            assertEquals(SITE + file, answer.key());
        }
    }
}
