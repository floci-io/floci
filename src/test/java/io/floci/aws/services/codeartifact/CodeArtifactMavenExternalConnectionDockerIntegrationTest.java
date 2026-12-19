package io.floci.aws.services.codeartifact;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static io.floci.aws.testing.CodeArtifactRequests.putPackageOriginConfiguration;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Retains a real Maven package version from the real, live {@code public:maven-central}
 * repository (not a local fake), through the native per-format route, the way a real {@code mvn}/
 * Gradle build would. junit 4.13.2 is picked because AWS's own User Guide uses it as its worked
 * example and it's small, stable, and unlikely to ever be pulled from Maven Central. A genuine
 * network dependency, unlike every other sidecar-backed test here, which only ever talks to a
 * container Floci itself started; see {@code CodeArtifactMavenExternalConnectionImporterTest}
 * for the mocked, deterministic coverage of the asset-selection and mixed-origin logic this test
 * does not re-exercise, and {@code ReposiliteSidecarClientTest} for the same of the
 * {@code maven-metadata.xml} merge a Maven version range or Gradle dynamic version actually relies
 * on to resolve at all.
 *
 * <p>Maven Central itself sometimes refuses a CI runner, with a 429 rate limit above all. Floci answers a fetch the
 * real repository refused as not found, as AWS describes for an external repository that is not available ("The only
 * workaround is to try again later"), and lets a publish through that it could not check. A test whose answer
 * depends on the live repository therefore asks Maven Central directly when its answer is wrong, and is skipped, not
 * failed, when Maven Central refuses; every later test that depends on it is skipped too.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CodeArtifactMavenExternalConnectionDockerIntegrationTest {

    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=AKID/20260904/us-east-1/codeartifact/aws4_request";
    private static final String DOMAIN = "maven-external-connection-domain";
    private static final String REPO = "maven-external-connection-repo";
    private static final String BLOCKED_REPO = "maven-external-connection-blocked-repo";
    private static final String DYNAMIC_REPO = "maven-external-connection-dynamic-repo";
    private static final String JUNIT_JAR = "junit/junit/4.13.2/junit-4.13.2.jar";
    private static final String JUNIT_POM = "junit/junit/4.13.2/junit-4.13.2.pom";
    private static final String JUNIT_METADATA = "junit/junit/maven-metadata.xml";

    private static final String MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2/";
    private static final HttpClient MAVEN_CENTRAL_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build();

    private static String bearerToken;
    /** Why Maven Central could not be checked against, once it refused; null while it serves. */
    private static volatile String mavenCentralRefusal;

    @BeforeAll
    static void setUp() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.codeartifact.maven-image");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(0)
    void createDomainRepositoriesConnectionAndToken() {
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/domain?domain=" + DOMAIN)
                .then().statusCode(200);
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/repository?domain=" + DOMAIN + "&repository=" + REPO)
                .then().statusCode(200);
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/repository?domain=" + DOMAIN + "&repository=" + BLOCKED_REPO)
                .then().statusCode(200);
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/repository?domain=" + DOMAIN + "&repository=" + DYNAMIC_REPO)
                .then().statusCode(200);
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/repository/external-connection?domain=" + DOMAIN + "&repository=" + REPO
                        + "&external-connection=public:maven-central")
                .then().statusCode(200);
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/repository/external-connection?domain=" + DOMAIN + "&repository=" + BLOCKED_REPO
                        + "&external-connection=public:maven-central")
                .then().statusCode(200);
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/repository/external-connection?domain=" + DOMAIN + "&repository=" + DYNAMIC_REPO
                        + "&external-connection=public:maven-central")
                .then().statusCode(200);

        bearerToken = given().header("Authorization", AUTH)
                .post("/v1/authorization-token?domain=" + DOMAIN)
                .then().statusCode(200)
                .extract().jsonPath().getString("authorizationToken");
    }

    @Test
    @Order(1)
    void fetchingAMissingJarRetainsItFromTheRealMavenCentralConnectionAndCountsItsBytes() {
        requireMavenCentral();
        long assetSizeBytesBefore = given().header("Authorization", AUTH)
                .get("/v1/domain?domain=" + DOMAIN)
                .then().statusCode(200)
                .extract().jsonPath().getLong("domain.assetSizeBytes");
        assertEquals(0L, assetSizeBytesBefore);

        Response retained = given().header("Authorization", "Bearer " + bearerToken)
                .get("/codeartifact/maven/" + DOMAIN + "/" + REPO + "/" + JUNIT_JAR);
        if (retained.statusCode() != 200) {
            skipIfMavenCentralRefuses(JUNIT_JAR);
        }
        byte[] fetched = retained.then().statusCode(200).extract().asByteArray();

        // A real jar is a real zip: "PK" magic bytes, not asserting exact content since the real
        // artifact is out of this test's control.
        assertEquals('P', (char) fetched[0]);
        assertEquals('K', (char) fetched[1]);
        assertThat(fetched.length, greaterThan(1000));

        // Proves the retained bytes are actually counted toward DescribeDomain's assetSizeBytes,
        // the same way a direct mvn deploy already is: at least the jar's own length, since the
        // standard-asset import also retains the pom (and possibly javadoc/sources) alongside it.
        long assetSizeBytesAfter = given().header("Authorization", AUTH)
                .get("/v1/domain?domain=" + DOMAIN)
                .then().statusCode(200)
                .extract().jsonPath().getLong("domain.assetSizeBytes");
        assertThat(assetSizeBytesAfter, greaterThan((long) fetched.length));
    }

    @Test
    @Order(2)
    void theStandardPomSiblingWasRetainedInTheSameAttemptNotJustTheRequestedJar() {
        requireMavenCentral();
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .delete("/v1/repository/external-connection?domain=" + DOMAIN + "&repository=" + REPO
                        + "&external-connection=public:maven-central")
                .then().statusCode(200);

        // With the external connection now gone, a fresh retention attempt is impossible: this can
        // only succeed because the standard-asset import on order(1)'s own jar request already
        // retained the pom alongside it.
        given().header("Authorization", "Bearer " + bearerToken)
                .get("/codeartifact/maven/" + DOMAIN + "/" + REPO + "/" + JUNIT_POM)
                .then().statusCode(200);
    }

    @Test
    @Order(3)
    void republishingAVersionAlreadyPresentInTheExternalConnectionIsRejected() {
        requireMavenCentral();
        Response published = given().header("Authorization", "Bearer " + bearerToken)
                .body("not-the-real-bytes".getBytes(StandardCharsets.UTF_8))
                .put("/codeartifact/maven/" + DOMAIN + "/" + BLOCKED_REPO + "/" + JUNIT_JAR);
        if (published.statusCode() != 409) {
            // The version's presence is checked against its POM.
            skipIfMavenCentralRefuses(JUNIT_POM);
        }
        published.then().statusCode(409);
    }

    @Test
    @Order(4)
    void upstreamBlockPreventsRetentionEvenThoughTheRealArtifactExists() {
        requireMavenCentral();
        putPackageOriginConfiguration(AUTH, DOMAIN, BLOCKED_REPO, "maven", "junit", "junit", "ALLOW", "BLOCK");

        given().header("Authorization", "Bearer " + bearerToken)
                .get("/codeartifact/maven/" + DOMAIN + "/" + BLOCKED_REPO + "/" + JUNIT_JAR)
                .then().statusCode(404);
    }

    @Test
    @Order(5)
    void aSnapshotVersionIsNeverRetainedFromAnExternalConnection() {
        given().header("Authorization", "Bearer " + bearerToken)
                .get("/codeartifact/maven/" + DOMAIN + "/" + REPO
                        + "/com/example/does-not-exist/1.0-SNAPSHOT/does-not-exist-1.0-SNAPSHOT.jar")
                .then().statusCode(404);
    }

    /**
     * The sequence a real Maven version range or Gradle dynamic version actually produces: a bare
     * {@code maven-metadata.xml} request first, merging in the real release versions {@code
     * public:maven-central} names for junit, then a request for whichever exact version got picked
     * (4.13.2, the real latest). Runs against its own repository, never touched by an earlier
     * {@code @Order}, so the metadata request here is genuinely this package's first contact with
     * the sidecar: merging metadata before any version is ever retained once made {@code
     * packageExists} see the group/artifact directory as already present and permanently refuse to
     * ever retain a real version for it, since no claim could get recorded to prove the package's
     * origin was external rather than directly published. This is the regression test for that.
     */
    @Test
    @Order(6)
    void aVersionRangeResolvesThroughAMetadataRequestThenRetainsTheChosenVersion() {
        requireMavenCentral();
        Response merged = given().header("Authorization", "Bearer " + bearerToken)
                .get("/codeartifact/maven/" + DOMAIN + "/" + DYNAMIC_REPO + "/" + JUNIT_METADATA);
        if (merged.statusCode() != 200) {
            skipIfMavenCentralRefuses(JUNIT_METADATA);
        }
        byte[] metadata = merged.then().statusCode(200).extract().asByteArray();
        String metadataXml = new String(metadata, StandardCharsets.UTF_8);
        assertThat(metadataXml, containsString("<version>4.13.2</version>"));

        Response chosen = given().header("Authorization", "Bearer " + bearerToken)
                .get("/codeartifact/maven/" + DOMAIN + "/" + DYNAMIC_REPO + "/" + JUNIT_JAR);
        if (chosen.statusCode() != 200) {
            skipIfMavenCentralRefuses(JUNIT_JAR);
        }
        byte[] jar = chosen.then().statusCode(200).extract().asByteArray();
        assertEquals('P', (char) jar[0]);
        assertEquals('K', (char) jar[1]);
        assertThat(jar.length, greaterThan(1000));
    }

    /** Skips a test that needs the live repository once Maven Central has refused an earlier one. */
    private static void requireMavenCentral() {
        Assumptions.assumeTrue(mavenCentralRefusal == null,
                () -> mavenCentralRefusal + ", so the live public:maven-central checks are skipped");
    }

    /**
     * Skips the calling test when Maven Central itself refuses {@code path} now: a status other than 200, such as a
     * 429 rate limit or a 5xx, or no answer at all. When Maven Central serves it, this returns, and the test's own
     * assertion decides.
     */
    private static void skipIfMavenCentralRefuses(String path) {
        String refusal;
        try {
            HttpRequest head = HttpRequest.newBuilder(URI.create(MAVEN_CENTRAL + path))
                    .timeout(Duration.ofSeconds(20)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
            int status = MAVEN_CENTRAL_CLIENT.send(head, HttpResponse.BodyHandlers.discarding()).statusCode();
            refusal = status == 200 ? null : "Maven Central answered " + status + " for " + path;
        } catch (IOException e) {
            refusal = "Maven Central could not be reached for " + path + ": " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            refusal = "Interrupted while asking Maven Central for " + path;
        }
        if (refusal != null) {
            mavenCentralRefusal = refusal;
            Assumptions.abort(refusal + ", so the live public:maven-central checks are skipped");
        }
    }
}
