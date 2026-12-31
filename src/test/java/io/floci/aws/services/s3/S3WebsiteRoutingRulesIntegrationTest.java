package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class S3WebsiteRoutingRulesIntegrationTest {

    private static final String RULES = "<RoutingRules>"
            + "<RoutingRule><Condition><KeyPrefixEquals>docs/</KeyPrefixEquals></Condition>"
            + "<Redirect><ReplaceKeyPrefixWith>documents/</ReplaceKeyPrefixWith></Redirect></RoutingRule>"
            + "<RoutingRule><Condition><KeyPrefixEquals>app/</KeyPrefixEquals>"
            + "<HttpErrorCodeReturnedEquals>404</HttpErrorCodeReturnedEquals></Condition>"
            + "<Redirect><Protocol>https</Protocol><HostName>example.com</HostName>"
            + "<ReplaceKeyPrefixWith>#!/</ReplaceKeyPrefixWith></Redirect></RoutingRule>"
            + "<RoutingRule><Condition><HttpErrorCodeReturnedEquals>404</HttpErrorCodeReturnedEquals></Condition>"
            + "<Redirect><ReplaceKeyWith>fallback.html</ReplaceKeyWith><HttpRedirectCode>302</HttpRedirectCode>"
            + "</Redirect></RoutingRule></RoutingRules>";

    private String bucket;

    @BeforeEach
    void createSite() {
        bucket = "routing-rules-" + UUID.randomUUID().toString().substring(0, 8);
        given().put("/" + bucket).then().statusCode(200);
        putObject("index.html");
        putObject("page.html");
        putObject("docs/guide.html");
        putWebsite(RULES).statusCode(200);
    }

    @AfterEach
    void deleteSite() {
        given().delete("/" + bucket + "/index.html");
        given().delete("/" + bucket + "/page.html");
        given().delete("/" + bucket + "/docs/guide.html");
        given().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void getBucketWebsiteReturnsTheRules() {
        given().queryParam("website", "").when().get("/" + bucket).then()
                .statusCode(200)
                .body(containsString(RULES));
    }

    @Test
    void prefixRuleRedirectsEvenAKeyThatExists() {
        for (String method : new String[] {"GET", "HEAD"}) {
            website(method, "/docs/guide.html").statusCode(301)
                    .header("Location", equalTo(siteUrl("/documents/guide.html")));
        }
        website("GET", "/docs/").statusCode(301).header("Location", equalTo(siteUrl("/documents/")));
        website("GET", "/docs/a%20b.html?q=1").statusCode(301)
                .header("Location", equalTo(siteUrl("/documents/a%20b.html")));
    }

    @Test
    void errorRuleRedirectsOnlyMissingKeys() {
        website("GET", "/missing.html").statusCode(302).header("Location", equalTo(siteUrl("/fallback.html")));
        website("HEAD", "/missing.html").statusCode(302).header("Location", equalTo(siteUrl("/fallback.html")));
        website("GET", "/missing/").statusCode(302).header("Location", equalTo(siteUrl("/fallback.html")));
        website("GET", "/app/menu/today").statusCode(301)
                .header("Location", equalTo("https://example.com/#!/menu/today"));
        website("GET", "/page.html").statusCode(200).body(equalTo("page.html"));
        website("GET", "/").statusCode(200).body(equalTo("index.html"));
    }

    @Test
    void restEndpointIgnoresTheRules() {
        given().redirects().follow(false).get("/" + bucket + "/docs/guide.html").then().statusCode(200);
        given().redirects().follow(false).get("/" + bucket + "/missing.html").then()
                .statusCode(404).body(containsString("NoSuchKey"));
    }

    @Test
    void ruleWithoutAConditionRedirectsEveryRequest() {
        putWebsite("<RoutingRules><RoutingRule><Redirect><HostName>example.com</HostName></Redirect></RoutingRule>"
                + "</RoutingRules>").statusCode(200);

        website("GET", "/").statusCode(301).header("Location", equalTo("http://example.com/"));
        website("GET", "/page.html").statusCode(301).header("Location", equalTo("http://example.com/page.html"));
    }

    @Test
    void refusedConfigurationKeepsTheStoredOneAndANewOneReplacesIt() {
        putWebsite("<RoutingRules><RoutingRule><Redirect><HttpRedirectCode>200</HttpRedirectCode></Redirect>"
                + "</RoutingRule></RoutingRules>").statusCode(400)
                .body(containsString("<Code>InvalidRequest</Code>"))
                .body(containsString("The provided HTTP redirect code (200) is not valid."));
        website("GET", "/docs/guide.html").statusCode(301);

        putWebsite("").statusCode(200);
        website("GET", "/docs/guide.html").statusCode(200);
    }

    private void putObject(String key) {
        given().contentType("text/html").body(key).put("/" + bucket + "/" + key).then().statusCode(200);
    }

    private ValidatableResponse putWebsite(String rules) {
        return given().queryParam("website", "").contentType("application/xml")
                .body("<WebsiteConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><IndexDocument>"
                        + "<Suffix>index.html</Suffix></IndexDocument>" + rules + "</WebsiteConfiguration>")
                .when().put("/" + bucket).then();
    }

    private ValidatableResponse website(String method, String path) {
        return given().urlEncodingEnabled(false).header("Host", host()).redirects().follow(false)
                .when().request(method, path).then();
    }

    private String siteUrl(String path) {
        return "http://" + host() + path;
    }

    private String host() {
        return bucket + ".s3-website-us-east-1.localhost:" + RestAssured.port;
    }
}
