package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplifygen3.Gen3SiteRules.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The examples are those of the Amplify User Guide, "Redirects and rewrites". */
class Gen3SiteRulesTest {

    @ParameterizedTest
    @CsvSource({"/blog/*, /blog/2026/post, true", "/blog/*, /blog, false", "/user/:id, /user/42, true",
            "/user/:id, /user/42/settings, false", "/old-page, /old-page/, false", "/a.b, /axb, false"})
    void patternMatchesTheWholePath(String pattern, String path, boolean matches) {
        Gen3SiteRules rules = parse("{\"routes\":{\"" + pattern + "\":{\"to\":\"/x\"}}}");

        assertEquals(matches, rules.routeOf(path).isPresent());
    }

    @Test
    void theFirstRouteThatMatchesWins() {
        Route route = parse("""
                {
                  // Comments and trailing commas are JSONC.
                  "routes": {
                    "/docs": { "status": 302, "to": "https://docs.example.com/" },
                    "/*": { "to": "/index.html" },
                  },
                }""").routeOf("/docs").orElseThrow();

        assertEquals(302, route.status());
        assertEquals("https://docs.example.com/", route.to());
    }

    @Test
    void routesOfTheEnvironmentReplaceTheOthers() {
        String config = "{\"routes\":{\"/a\":{\"to\":\"/b\"}},\"env\":{\"preview\":{\"routes\":{}}}}";

        assertTrue(Gen3SiteRules.parse(config, "preview").routes().isEmpty());
        assertEquals(1, Gen3SiteRules.parse(config, "production").routes().size());
    }

    @Test
    void aWrongFileIsRefusedWithTheReason() {
        assertEquals("routes./gone: \"to\" is required; a status-only route is not supported",
                refusal("{\"routes\":{\"/gone\":{\"status\":301}}}"));
        assertEquals("routes./see: \"status\" 303 is not supported; use 200, 301, 302, 307, or 308",
                refusal("{\"routes\":{\"/see\":{\"status\":303,\"to\":\"/x\"}}}"));
        assertTrue(refusal("{\"routes\":{\"/x\":{\"to\":\"https://example.com/\"}}}").startsWith("routes./x: "));
        assertTrue(refusal("{\"spa_fallback\":\"index.html\"}").startsWith("spa_fallback: "));
        assertTrue(refusal("{").startsWith("amplify.jsonc is not valid JSONC"));
    }

    private static Gen3SiteRules parse(String text) {
        return Gen3SiteRules.parse(text, "production");
    }

    private static String refusal(String text) {
        return assertThrows(IllegalArgumentException.class, () -> parse(text)).getMessage();
    }
}
