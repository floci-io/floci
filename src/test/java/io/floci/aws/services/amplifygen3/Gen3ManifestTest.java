package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplifygen3.Gen3Manifest.Answer;
import io.floci.aws.services.amplifygen3.Gen3Manifest.Visit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Gen3ManifestTest {

    @Test
    void theFirstRouteWinsAndHeadersOfThoseBeforeAreKept() {
        Gen3Manifest manifest = manifest("""
                {"source": "^/a", "target": {"kind": "headers"}, "headers": {"x-a": "1", "x-b": "1"}},
                {"source": "^/a/post$", "methods": ["POST"], "target": {"kind": "compute", "computeName": "web"}},
                {"source": "^/a/(.*)$", "target": {"kind": "static"}, "headers": {"x-b": "2"},
                 "fallback": {"kind": "compute", "computeName": "web"}},
                {"source": ".*", "target": {"kind": "redirect", "statusCode": 308, "targetUri": "/"}}""");

        Answer file = manifest.answer(visit("GET", "/a/post")).orElseThrow();
        assertEquals("static", file.target().kind());
        assertEquals("web", file.fallback().orElseThrow().server());
        assertEquals(Map.of("x-a", "1", "x-b", "2"), file.headers());
        assertEquals("web", manifest.answer(visit("POST", "/a/post")).orElseThrow().target().server());
        assertEquals(308, manifest.answer(visit("GET", "/b")).orElseThrow().target().status());
    }

    @Test
    void onlyHeadersIsNotFound() {
        Gen3Manifest manifest = manifest("""
                {"source": "^/a", "target": {"kind": "headers"}, "headers": {"x-a": "1"}}""");

        Answer answer = manifest.answer(visit("GET", "/a")).orElseThrow();
        assertEquals(404, answer.status());
        assertEquals(Map.of("x-a", "1"), answer.headers());
        assertTrue(manifest.answer(visit("GET", "/b")).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"^/old/(.*)$, /new/$1, /new/a$b", "^/(x)?old/(.*)$, /$1$2, /a$b", "^/old, /$0/$3, /$0/$3"})
    void capturesGoIntoTheTarget(String source, String uri, String expected) {
        Gen3Manifest manifest = manifest("{\"source\": \"" + source + "\", \"target\": {\"kind\": \"rewrite\", "
                + "\"targetUri\": \"" + uri + "\"}}");

        assertEquals(expected, manifest.answer(visit("GET", "/old/a$b")).orElseThrow().target().uri());

        Gen3Manifest second = manifest("{\"source\": \"" + source + "\", \"target\": {\"kind\": \"static\"}, "
                + "\"fallback\": {\"kind\": \"rewrite\", \"targetUri\": \"" + uri + "\"}}");
        assertEquals(expected, second.answer(visit("GET", "/old/a$b")).orElseThrow().fallback().orElseThrow().uri());
    }

    @ParameterizedTest
    @CsvSource({"Header, Accept, html, Contains, true", "Header, Accept, text, StartsWith, true",
        "Header, X-None, '', Missing, true", "Query, q, 1, Eq, true", "Query, q, 1, NotEq, false",
        "Path, '', .js, EndsWith, false", "Query, none, 1, Contains, false"})
    void aRouteCanHaveACondition(String type, String key, String value, String operation, boolean holds) {
        String leaf = "{\"operationType\": \"" + type + "\", \"key\": \"" + key + "\", \"value\": \"" + value
                + "\", \"operation\": \"" + operation + "\"}";
        Gen3Manifest manifest = manifest("{\"source\": \"/\", \"condition\": {\"and\": [{\"or\": [" + leaf
                + "]}]}, \"target\": {\"kind\": \"static\"}, \"headers\": {\"x-a\": \"1\"}, \"fallback\": "
                + "{\"kind\": \"compute\", \"computeName\": \"web\"}}");

        Answer answer = manifest.answer(new Visit("GET", "/page", List.of(Map.entry("accept", "text/html")),
                List.of(Map.entry("q", "1"), Map.entry("q", "2")))).orElseThrow();
        assertEquals(holds ? "static" : "compute", answer.target().kind());
        assertEquals(holds ? Map.of("x-a", "1") : Map.of(), answer.headers());
    }

    @Test
    void theMiddlewareSeesWhatItsMatcherNames() {
        Gen3Manifest.Middleware middleware = Gen3Manifest.parse(text("", """
                , "middleware": {"preCache": {"computeName": "web", "includeBody": true, "matcher": [
                  {"source": "^/app", "has": [{"headers": {"^x-user$": "^a"}}],
                   "missing": [{"headers": {"^x-skip$": ".*", "^x-off$": ".*"}, "query": {"^raw$": "1"}}]}]}}"""))
                .middleware().orElseThrow();

        assertTrue(middleware.withBody());
        assertTrue(middleware.sees(visit("GET", "/app", Map.entry("x-user", "ann"))));
        assertFalse(middleware.sees(visit("GET", "/", Map.entry("x-user", "ann"))));
        assertFalse(middleware.sees(visit("GET", "/app", Map.entry("x-user", "bob"))));
        assertFalse(middleware.sees(visit("GET", "/app", Map.entry("x-user", "ann"), Map.entry("x-off", "1"))));
        assertFalse(middleware.sees(new Visit("GET", "/app", List.of(Map.entry("x-user", "ann")),
                List.of(Map.entry("raw", "1")))));
    }

    @Test
    void foldersAreThoseOfTheOutput() {
        Gen3Manifest manifest = manifest("");
        assertEquals("static/", manifest.files());
        assertEquals(new Gen3Manifest.Server("compute/web/", "server.js"), manifest.servers().get("web"));
        refused("staticAssets leads out", text("", "").replace("./static", "../static"));
    }

    @ParameterizedTest
    @CsvSource({"https://img.example/a.png, true", "https://a.cdn.example/pics/x/y.png, true",
        "http://a.cdn.example/pics/x.png, false", "https://a.b.cdn.example/pics/x.png, false",
        "https://a.cdn.example/other.png, false", "https://a.cdn.example:8443/pics/x.png, false",
        "https://img.example.evil/a.png, false", "https://user@/a, false"})
    void onlyImagesOfNamedHostsAreShown(String address, boolean shown) {
        Gen3Manifest manifest = Gen3Manifest.parse(text("", """
                , "imageSettings": {"domains": ["img.example"], "remotePatterns": [{"protocol": "https",
                  "hostname": "*.cdn.example", "port": "", "pathname": "/pics/**"}]}"""));

        assertEquals(shown, manifest.showsImage(address));
    }

    @Test
    void aServerNeedsItsFile(@TempDir Path site) throws IOException {
        Gen3Manifest.check(site);
        Files.writeString(site.resolve(Gen3Manifest.FILE), text("", ""));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Gen3Manifest.check(site)).getMessage()
                .endsWith("compute.web has no file server.js"));

        Files.createDirectories(site.resolve("compute/web"));
        Files.writeString(site.resolve("compute/web/server.js"), "");
        Gen3Manifest.check(site);

        // The server's container has only its own folder.
        String outside = "../../" + Gen3Manifest.FILE;
        Files.writeString(site.resolve(Gen3Manifest.FILE), text("", "").replace("server.js", outside));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Gen3Manifest.check(site)).getMessage()
                .endsWith("compute.web has no file " + outside));
    }

    @Test
    void whatCannotBeAppliedIsNamed() {
        refused("is not valid JSON", "{");
        refused("needs a version", "{}");
        refused("compute.web needs the runtime", text("", "").replace("NodeJs-24.x", "NodeJs-18.x"));
        refused("compute.web is a function of your own", text("", "").replace("\"runtime\"", "\"arn\""));
        refused("routes[0].target: the computeName \"api\" does not exist", text("""
                {"source": "/", "target": {"kind": "compute", "computeName": "api"}}""", ""));
        refused("routes[0].fallback has the unknown kind", text("{\"source\": \"/\", \"fallback\": {}}", ""));
        refused("routes[0].target needs a targetUri and a statusCode", text("""
                {"source": "/", "target": {"kind": "redirect", "targetUri": "/"}}""", ""));
        refused("routes[0] needs a source", text("{\"target\": {\"kind\": \"static\"}}", ""));
        refused("middleware.preCache.matcher[0] needs a source", text("", """
                , "middleware": {"preCache": {"computeName": "web", "matcher": [{}], "includeBody": false}}"""));
        refused("routes[0] has a pattern", text("{\"source\": \"(\"}", ""));
    }

    private static void refused(String reason, String text) {
        String message = assertThrows(IllegalArgumentException.class, () -> Gen3Manifest.parse(text)).getMessage();
        assertTrue(message.startsWith("deployment-manifest.json: " + reason), message);
    }

    private static Gen3Manifest manifest(String routes) {
        return Gen3Manifest.parse(text(routes, ""));
    }

    private static String text(String routes, String more) {
        return """
                {"version": 1, "staticAssets": "./static", "routes": [%s], "compute": {"web": {
                 "runtime": "NodeJs-24.x", "directory": "compute/web", "entrypoint": "server.js"}}%s}"""
                .formatted(routes, more);
    }

    @SafeVarargs
    private static Visit visit(String method, String path, Map.Entry<String, String>... headers) {
        return new Visit(method, path, List.of(headers), List.of());
    }
}
