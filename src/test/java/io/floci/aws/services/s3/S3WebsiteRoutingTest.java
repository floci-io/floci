package io.floci.aws.services.s3;

import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class S3WebsiteRoutingTest {

    private static final String SITE = "site.s3-website-us-east-1.amazonaws.com/";

    @ParameterizedTest
    @CsvSource(nullValues = "-", textBlock = """
            docs/,   documents/, -,          docs/a%20b/c.html,  documents/a%20b/c.html
            -,       report-404/, -,         ExamplePage.html,   report-404/ExamplePage.html
            -,       #!/,        -,          menu/today,         #!/menu/today
            -,       resize?key=, -,         300x200/photo.jpg,  resize?key=300x200/photo.jpg
            café/,   bar/,       -,          caf%C3%A9/menu,     bar/menu
            café/,   bar/,       -,          café/menu,          bar/menu
            images/, -,          gone.html,  images/a.jpg,       gone.html
            images/, -,          two words,  images/a.jpg,       two%20words
            images/, -,          100%off.html, images/a.jpg,     100%25off.html
            images/, a%20b/,     -,          images/a.jpg,       a%20b/a.jpg
            images/, -,          -,          images/a%2Bb.jpg,   images/a%2Bb.jpg
            """)
    void redirectReplacesTheKeyOrItsPrefix(String prefix, String prefixWith, String keyWith, String rawKey,
                                           String expectedKey) {
        WebsiteRoutingRule rule = new WebsiteRoutingRule(new WebsiteRoutingRule.Condition(prefix, null),
                new WebsiteRoutingRule.Redirect(null, null, prefixWith, keyWith, null));

        assertEquals("http://" + SITE + expectedKey, S3WebsiteRouting.location(rule, "http", SITE, rawKey));
    }

    @Test
    void hostNameAndProtocolReplaceTheOnesOfTheRequest() {
        WebsiteRoutingRule host = redirect(null, "example.com");
        WebsiteRoutingRule protocol = redirect("https", null);

        assertEquals("http://example.com/a.html", S3WebsiteRouting.location(host, "http", SITE, "a.html"));
        assertEquals("https://" + SITE + "a.html", S3WebsiteRouting.location(protocol, "http", SITE, "a.html"));
    }

    @Test
    void firstMatchingRuleAppliesAndErrorRulesWaitForTheError() {
        WebsiteRoutingRule onMissing = rule("docs/", "404");
        WebsiteRoutingRule nested = rule("docs/old/", null);
        WebsiteRoutingRule docs = rule("docs/", null);
        List<WebsiteRoutingRule> rules = List.of(onMissing, nested, docs);

        assertSame(nested, S3WebsiteRouting.beforeLookup(rules, "docs/old/a.html"));
        assertSame(docs, S3WebsiteRouting.beforeLookup(rules, "docs/a.html"));
        assertNull(S3WebsiteRouting.beforeLookup(rules, "docs"));
        assertSame(onMissing, S3WebsiteRouting.afterError(rules, "docs/a.html", 404));
        assertNull(S3WebsiteRouting.afterError(List.of(onMissing), "docs/a.html", 403));
        assertNull(S3WebsiteRouting.afterError(List.of(onMissing), "a.html", 404));
        assertNull(S3WebsiteRouting.beforeLookup(null, "a.html"));
    }

    private static WebsiteRoutingRule redirect(String protocol, String hostName) {
        return new WebsiteRoutingRule(null, new WebsiteRoutingRule.Redirect(protocol, hostName, null, null, null));
    }

    private static WebsiteRoutingRule rule(String prefix, String errorCode) {
        return new WebsiteRoutingRule(new WebsiteRoutingRule.Condition(prefix, errorCode),
                new WebsiteRoutingRule.Redirect(null, "example.com", null, null, null));
    }
}
