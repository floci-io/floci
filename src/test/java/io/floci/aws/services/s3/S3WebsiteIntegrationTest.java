package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3WebsiteIntegrationTest {

    private static final String BUCKET = "website-test-bucket";
    private static final String REDIRECT_BUCKET = "website-redirect-bucket";
    private static final String REDIRECT_ALL_BUCKET = "website-redirect-all-bucket";

    private String websiteHost() {
        return BUCKET + ".s3-website-us-east-1.localhost:" + RestAssured.port;
    }

    @Test
    @Order(1)
    void setupBucket() {
        given()
            .put("/" + BUCKET)
            .then()
            .statusCode(200);
    }

    @Test
    @Order(2)
    void getWebsiteConfigurationMissingReturns404() {
        given()
            .queryParam("website", "")
        .when()
            .get("/" + BUCKET)
        .then()
            .statusCode(404)
            .body(containsString("NoSuchWebsiteConfiguration"));
    }

    @Test
    @Order(3)
    void putWebsiteConfiguration() {
        String xml = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <IndexDocument>
                        <Suffix>index.html</Suffix>
                    </IndexDocument>
                    <ErrorDocument>
                        <Key>error.html</Key>
                    </ErrorDocument>
                </WebsiteConfiguration>
                """;
        given()
            .queryParam("website", "")
            .contentType("application/xml")
            .body(xml)
        .when()
            .put("/" + BUCKET)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(4)
    void getWebsiteConfiguration() {
        given()
            .queryParam("website", "")
        .when()
            .get("/" + BUCKET)
        .then()
            .statusCode(200)
            .body(containsString("<IndexDocument><Suffix>index.html</Suffix></IndexDocument>"))
            .body(containsString("<ErrorDocument><Key>error.html</Key></ErrorDocument>"));
    }

    @Test
    @Order(5)
    void uploadErrorFile() {
        given()
            .contentType("text/html")
            .body("<html><body>Custom Error</body></html>")
        .when()
            .put("/" + BUCKET + "/error.html")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(6)
    void missingIndexServesErrorDocument() {
        given()
            .header("Host", websiteHost())
        .when()
            .get("/")
        .then()
            .statusCode(404)
            .contentType("text/html")
            .header("x-amz-error-code", "NoSuchKey")
            .header("x-amz-error-message", "The specified key does not exist.")
            .body(equalTo("<html><body>Custom Error</body></html>"));
    }

    @Test
    @Order(7)
    void uploadIndexFile() {
        given()
            .contentType("text/html")
            .body("<html><body>Hello Website</body></html>")
        .when()
            .put("/" + BUCKET + "/index.html")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(8)
    void indexRedirectionWorks() {
        given()
            .header("Host", websiteHost())
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .contentType("text/html")
            .body(equalTo("<html><body>Hello Website</body></html>"));
    }

    @Test
    @Order(12)
    void indexServedForRootEvenWithQueryString() {
        // A website endpoint has no S3 REST API, so a query string on the site root (e.g. an SPA
        // OAuth callback GET /?code=...&state=...) must still serve the index document rather than
        // fall through to a ListObjects response.
        given()
            .header("Host", websiteHost())
            .queryParam("code", "abc")
            .queryParam("state", "xyz")
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .contentType("text/html")
            .body(equalTo("<html><body>Hello Website</body></html>"));
    }

    @Test
    @Order(13)
    void headWebsiteRootServesIndexMetadataWithoutBody() {
        given()
            .header("Host", websiteHost())
            .queryParam("code", "abc")
            .queryParam("state", "xyz")
        .when()
            .head("/")
        .then()
            .statusCode(200)
            .contentType("text/html")
            .header("Content-Length", equalTo("39"))
            .header("ETag", not(isEmptyOrNullString()))
            .header("Last-Modified", not(isEmptyOrNullString()))
            .header("Accept-Ranges", equalTo("bytes"))
            .body(emptyString());
    }

    @Test
    @Order(9)
    void missingKeyServesErrorDocument() {
        given()
            .header("Host", websiteHost())
        .when()
            .get("/missing-page")
        .then()
            .statusCode(404)
            .contentType("text/html")
            .header("x-amz-error-code", "NoSuchKey")
            .header("x-amz-error-message", "The specified key does not exist.")
            .body(equalTo("<html><body>Custom Error</body></html>"));
    }

    @Test
    @Order(10)
    void missingKeyReturnsXmlForRegularApiRequest() {
        given()
        .when()
            .get("/" + BUCKET + "/missing-page")
        .then()
            .statusCode(404)
            .body(containsString("NoSuchKey"));
    }

    @Test
    @Order(11)
    void missingErrorDocumentServesHtmlFallback() {
        given().delete("/" + BUCKET + "/error.html");

        given()
            .header("Host", websiteHost())
        .when()
            .get("/missing-page")
        .then()
            .statusCode(404)
            .contentType("text/html")
            .header("x-amz-error-code", "NoSuchKey")
            .header("x-amz-error-message", "The specified key does not exist.")
            .body(containsString("404 Not Found"))
            .body(containsString("NoSuchKey"));

        given()
            .contentType("text/html")
            .body("<html><body>Custom Error</body></html>")
        .when()
            .put("/" + BUCKET + "/error.html")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(14)
    void uploadSubdirectoryIndex() {
        given()
            .contentType("text/html")
            .body("<html><body>Docs Home</body></html>")
        .when()
            .put("/" + BUCKET + "/docs/index.html")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(15)
    void directoryRequestServesIndexDocumentWithQueryString() {
        // GET /docs/ on the website endpoint serves docs/index.html (AWS index-document resolution),
        // not the error document. Website endpoints expose only object GET/HEAD behavior, so a query
        // name that is an S3 REST subresource must remain an ordinary website query string.
        given()
            .header("Host", websiteHost())
            .queryParam("tagging", "")
        .when()
            .get("/docs/")
        .then()
            .statusCode(200)
            .contentType("text/html")
            .body(equalTo("<html><body>Docs Home</body></html>"));
    }

    @Test
    @Order(16)
    void directoryWithoutTrailingSlashRedirects() {
        // GET /docs (a folder, not an object) 302-redirects to /docs/ so the page's relative asset
        // URLs resolve against the correct base — matching real S3 website behavior.
        given()
            .header("Host", websiteHost())
            .redirects().follow(false)
        .when()
            .get("/docs")
        .then()
            .statusCode(302)
            .header("Location", equalTo("/docs/"));
    }

    /**
     * Real S3 drops the query string from the folder redirect: a live us-east-1 website endpoint
     * answers {@code GET /photos?code=abc&state=xyz} with a bare {@code Location: /photos/}.
     * An SPA relying on the callback parameters surviving the redirect has to handle that on AWS,
     * so the emulator matches rather than improving on it.
     */
    @Test
    @Order(17)
    void directoryRedirectDropsQueryStringLikeRealS3() {
        given()
            .header("Host", websiteHost())
            .redirects().follow(false)
        .when()
            .get("/docs?code=abc&state=xyz")
        .then()
            .statusCode(302)
            .header("Location", equalTo("/docs/"));
    }

    @Test
    @Order(18)
    void nestedDirectoryServesIndexDocument() {
        given()
            .contentType("text/html")
            .body("<html><body>Nested</body></html>")
        .when()
            .put("/" + BUCKET + "/a/b/index.html")
        .then()
            .statusCode(200);

        given()
            .header("Host", websiteHost())
        .when()
            .get("/a/b/")
        .then()
            .statusCode(200)
            .body(equalTo("<html><body>Nested</body></html>"));
    }

    @Test
    @Order(19)
    void directoryWithoutIndexServesErrorDocument() {
        // A trailing-slash request whose prefix has no index document falls back to the error document.
        given()
            .header("Host", websiteHost())
        .when()
            .get("/no-such-dir/")
        .then()
            .statusCode(404)
            .contentType("text/html")
            .header("x-amz-error-code", "NoSuchKey")
            .body(equalTo("<html><body>Custom Error</body></html>"));
    }

    @Test
    @Order(20)
    void headWebsiteDirectoryServesIndexMetadataWithoutBody() {
        given()
            .header("Host", websiteHost())
        .when()
            .head("/docs/")
        .then()
            .statusCode(200)
            .contentType("text/html")
            .header("Content-Length", equalTo("35"))
            .header("ETag", not(isEmptyOrNullString()))
            .header("Last-Modified", not(isEmptyOrNullString()))
            .header("Accept-Ranges", equalTo("bytes"))
            .body(emptyString());
    }

    @Test
    @Order(21)
    void headWebsiteDirectoryWithoutTrailingSlashRedirectsWithoutBody() {
        given()
            .header("Host", websiteHost())
            .redirects().follow(false)
        .when()
            .head("/docs?code=abc&state=xyz")
        .then()
            .statusCode(302)
            .header("Location", equalTo("/docs/"))
            .body(emptyString());
    }

    @Test
    @Order(22)
    void headWebsiteMissingKeyServesErrorMetadataWithoutBody() {
        given()
            .header("Host", websiteHost())
        .when()
            .head("/missing-page")
        .then()
            .statusCode(404)
            .contentType("text/html")
            .header("Content-Length", equalTo("38"))
            .header("x-amz-error-code", equalTo("NoSuchKey"))
            .header("x-amz-error-message", equalTo("The specified key does not exist."))
            .body(emptyString());
    }

    @Test
    @Order(23)
    void websiteWithoutCustomErrorDocumentServesDefaultHtmlForGetAndHead() {
        String xml = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <IndexDocument>
                        <Suffix>index.html</Suffix>
                    </IndexDocument>
                </WebsiteConfiguration>
                """;
        given()
            .queryParam("website", "")
            .contentType("application/xml")
            .body(xml)
        .when()
            .put("/" + BUCKET)
        .then()
            .statusCode(200);

        Response getResponse = given()
            .header("Host", websiteHost())
        .when()
            .get("/missing-page");

        getResponse.then()
            .statusCode(404)
            .contentType("text/html")
            .header("Content-Length", notNullValue())
            .header("x-amz-error-code", equalTo("NoSuchKey"))
            .header("x-amz-error-message", equalTo("The specified key does not exist."))
            .body(containsString("404 Not Found"))
            .body(containsString("NoSuchKey"));

        given()
            .header("Host", websiteHost())
        .when()
            .head("/missing-page")
        .then()
            .statusCode(404)
            .contentType("text/html")
            .header("Content-Length", equalTo(getResponse.header("Content-Length")))
            .header("x-amz-error-code", equalTo("NoSuchKey"))
            .header("x-amz-error-message", equalTo("The specified key does not exist."))
            .body(emptyString());
    }

    @Test
    @Order(24)
    void deleteWebsiteConfiguration() {
        given()
            .queryParam("website", "")
        .when()
            .delete("/" + BUCKET)
        .then()
            .statusCode(204);

        given()
            .queryParam("website", "")
        .when()
            .get("/" + BUCKET)
        .then()
            .statusCode(404);
    }

    @Test
    @Order(25)
    void cleanup() {
        given().delete("/" + BUCKET + "/index.html");
        given().delete("/" + BUCKET + "/error.html");
        given().delete("/" + BUCKET + "/docs/index.html");
        given().delete("/" + BUCKET + "/a/b/index.html");
        given().delete("/" + BUCKET);
    }

    private static String websiteHostFor(String bucket) {
        return bucket + ".s3-website-us-east-1.localhost:" + RestAssured.port;
    }

    @Test
    @Order(26)
    void createRedirectBucketsWithWebsiteConfigurations() {
        String indexConfig = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <IndexDocument><Suffix>index.html</Suffix></IndexDocument>
                </WebsiteConfiguration>
                """;
        String redirectAllConfig = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <RedirectAllRequestsTo>
                        <HostName>example.com</HostName>
                        <Protocol>https</Protocol>
                    </RedirectAllRequestsTo>
                </WebsiteConfiguration>
                """;
        given().put("/" + REDIRECT_BUCKET).then().statusCode(200);
        given().put("/" + REDIRECT_ALL_BUCKET).then().statusCode(200);
        given()
            .queryParam("website", "")
            .contentType("application/xml")
            .body(indexConfig)
        .when()
            .put("/" + REDIRECT_BUCKET)
        .then()
            .statusCode(200);
        given()
            .queryParam("website", "")
            .contentType("application/xml")
            .body(redirectAllConfig)
        .when()
            .put("/" + REDIRECT_ALL_BUCKET)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(27)
    void putObjectWithWebsiteRedirectLocation() {
        given()
            .header("x-amz-website-redirect-location", "/index.html")
            .contentType("text/html")
            .body("moved")
        .when()
            .put("/" + REDIRECT_BUCKET + "/old.html")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(28)
    void headObjectReturnsWebsiteRedirectLocation() {
        given()
        .when()
            .head("/" + REDIRECT_BUCKET + "/old.html")
        .then()
            .statusCode(200)
            .header("x-amz-website-redirect-location", "/index.html");
    }

    @Test
    @Order(29)
    void invalidWebsiteRedirectLocationIsRejected() {
        given()
            .header("x-amz-website-redirect-location", "ftp://example.com/page")
            .body("ignored")
        .when()
            .put("/" + REDIRECT_BUCKET + "/bad.html")
        .then()
            .statusCode(400)
            .body(containsString("InvalidRedirectLocation"));
    }

    @Test
    @Order(30)
    void copyObjectSetsWebsiteRedirectLocationFromRequest() {
        given()
            .header("x-amz-copy-source", "/" + REDIRECT_BUCKET + "/old.html")
            .header("x-amz-website-redirect-location", "https://example.com/copied")
        .when()
            .put("/" + REDIRECT_BUCKET + "/copied.html")
        .then()
            .statusCode(200);
        given()
            .header("Host", websiteHostFor(REDIRECT_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/copied.html")
        .then()
            .statusCode(301)
            .header("Location", equalTo("https://example.com/copied"));
    }

    @Test
    @Order(31)
    void objectRedirectAnswersWithMovedPermanentlyOnWebsiteEndpoint() {
        given()
            .header("Host", websiteHostFor(REDIRECT_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/old.html")
        .then()
            .statusCode(301)
            .header("Location", equalTo("/index.html"))
            .body(emptyString());
        given()
            .header("Host", websiteHostFor(REDIRECT_BUCKET))
            .redirects().follow(false)
        .when()
            .head("/old.html")
        .then()
            .statusCode(301)
            .header("Location", equalTo("/index.html"));
    }

    @Test
    @Order(32)
    void redirectAllRedirectsEveryWebsiteRequestKeepingPath() {
        given()
            .header("Host", websiteHostFor(REDIRECT_ALL_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/docs/page")
        .then()
            .statusCode(301)
            .header("Location", equalTo("https://example.com/docs/page"));
        given()
            .header("Host", websiteHostFor(REDIRECT_ALL_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/")
        .then()
            .statusCode(301)
            .header("Location", equalTo("https://example.com/"));
    }

    @Test
    @Order(33)
    void redirectAllConfigurationRoundTrips() {
        given()
            .queryParam("website", "")
        .when()
            .get("/" + REDIRECT_ALL_BUCKET)
        .then()
            .statusCode(200)
            .body(containsString("<RedirectAllRequestsTo><HostName>example.com</HostName><Protocol>https</Protocol></RedirectAllRequestsTo>"))
            .body(not(containsString("IndexDocument")));
    }

    @Test
    @Order(34)
    void redirectAllCannotBeCombinedWithIndexDocument() {
        String mixed = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <IndexDocument><Suffix>index.html</Suffix></IndexDocument>
                    <RedirectAllRequestsTo><HostName>example.com</HostName></RedirectAllRequestsTo>
                </WebsiteConfiguration>
                """;
        given()
            .queryParam("website", "")
            .contentType("application/xml")
            .body(mixed)
        .when()
            .put("/" + REDIRECT_ALL_BUCKET)
        .then()
            .statusCode(400)
            .body(containsString("<Code>InvalidArgument</Code>"));
    }

    @Test
    @Order(36)
    void redirectAllAnswersSubresourceRootQueriesOnWebsiteHost() {
        given()
            .header("Host", websiteHostFor(REDIRECT_ALL_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/?acl")
        .then()
            .statusCode(301)
            .header("Location", equalTo("https://example.com/"));
        given()
            .header("Host", websiteHostFor(REDIRECT_ALL_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/?website")
        .then()
            .statusCode(301)
            .header("Location", equalTo("https://example.com/"));
    }

    @Test
    @Order(37)
    void redirectAllRejectsBlankOrMalformedHostName() {
        String blankHost = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <RedirectAllRequestsTo><HostName>  </HostName></RedirectAllRequestsTo>
                </WebsiteConfiguration>
                """;
        String hostWithPath = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <RedirectAllRequestsTo><HostName>example.com/path</HostName></RedirectAllRequestsTo>
                </WebsiteConfiguration>
                """;
        Map<String, String> refusals = Map.of(blankHost, "InvalidRequest", hostWithPath, "MalformedXML");
        refusals.forEach((body, code) ->
            given()
                .queryParam("website", "")
                .contentType("application/xml")
                .body(body)
            .when()
                .put("/" + REDIRECT_ALL_BUCKET)
            .then()
                .statusCode(400)
                .body(containsString("<Code>" + code + "</Code>")));
        given()
            .header("Host", websiteHostFor(REDIRECT_ALL_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/still")
        .then()
            .statusCode(301)
            .header("Location", equalTo("https://example.com/still"));
    }

    @Test
    @Order(38)
    void redirectAllRejectsMalformedTrailingXmlInsteadOfStoringPartialConfiguration() {
        String truncated = """
                <WebsiteConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <RedirectAllRequestsTo><HostName>other.example.com</HostName></RedirectAllRequestsTo>
                    <Junk>
                """;
        given()
            .queryParam("website", "")
            .contentType("application/xml")
            .body(truncated)
        .when()
            .put("/" + REDIRECT_ALL_BUCKET)
        .then()
            .statusCode(400)
            .body(containsString("MalformedXML"));
        given()
            .queryParam("website", "")
        .when()
            .get("/" + REDIRECT_ALL_BUCKET)
        .then()
            .statusCode(200)
            .body(containsString("<HostName>example.com</HostName>"));
    }

    @Test
    @Order(39)
    void indexDocumentWithWebsiteRedirectLocationRedirectsOnRootAndHead() {
        given()
            .header("x-amz-website-redirect-location", "/old.html")
            .contentType("text/html")
            .body("index moved")
        .when()
            .put("/" + REDIRECT_BUCKET + "/index.html")
        .then()
            .statusCode(200);
        given()
            .header("Host", websiteHostFor(REDIRECT_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/")
        .then()
            .statusCode(301)
            .header("Location", equalTo("/old.html"));
        given()
            .header("Host", websiteHostFor(REDIRECT_BUCKET))
            .redirects().follow(false)
        .when()
            .head("/")
        .then()
            .statusCode(301)
            .header("Location", equalTo("/old.html"));
    }

    @Test
    @Order(40)
    void copyWithInvalidWebsiteRedirectLocationIsRejectedBeforeStoring() {
        given()
            .header("x-amz-copy-source", "/" + REDIRECT_BUCKET + "/old.html")
            .header("x-amz-website-redirect-location", "ftp://example.com/bad")
        .when()
            .put("/" + REDIRECT_BUCKET + "/copy-bad.html")
        .then()
            .statusCode(400)
            .body(containsString("InvalidRedirectLocation"));
        given()
        .when()
            .head("/" + REDIRECT_BUCKET + "/copy-bad.html")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(41)
    void formPostStoresWebsiteRedirectLocation() {
        given()
            .multiPart("key", "form.html")
            .multiPart("x-amz-website-redirect-location", "/old.html")
            .multiPart("file", "form.html", "form".getBytes(StandardCharsets.UTF_8), "text/html")
        .when()
            .post("/" + REDIRECT_BUCKET)
        .then()
            .statusCode(204);
        given()
        .when()
            .head("/" + REDIRECT_BUCKET + "/form.html")
        .then()
            .statusCode(200)
            .header("x-amz-website-redirect-location", "/old.html");
        given()
            .header("Host", websiteHostFor(REDIRECT_BUCKET))
            .redirects().follow(false)
        .when()
            .get("/form.html")
        .then()
            .statusCode(301)
            .header("Location", equalTo("/old.html"));
    }

    @Test
    @Order(45)
    void cleanupRedirectBuckets() {
        given().delete("/" + REDIRECT_BUCKET + "/old.html");
        given().delete("/" + REDIRECT_BUCKET + "/index.html");
        given().delete("/" + REDIRECT_BUCKET + "/bad.html");
        given().delete("/" + REDIRECT_BUCKET + "/copied.html");
        given().delete("/" + REDIRECT_BUCKET + "/form.html");
        given().delete("/" + REDIRECT_BUCKET);
        given().delete("/" + REDIRECT_ALL_BUCKET);
    }
}
