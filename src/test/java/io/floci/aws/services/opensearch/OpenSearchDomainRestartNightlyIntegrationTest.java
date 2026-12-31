package io.floci.aws.services.opensearch;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.opensearch.model.DomainStatus;
import software.amazon.awssdk.services.opensearch.model.PackageType;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #5664: an OpenSearch domain comes back after Floci restarts with the documents it held. Shutdown removes the
 * domain's container; the startup restore starts a new one on the domain's data, so a document indexed before is still
 * there. Removing the container stands in for the shutdown, reloading the domain records from disk for what a
 * restart reads back, and the restore is what startup calls.
 *
 * <p>With fine-grained access control opted in, a domain that enables it runs the OpenSearch Security plugin: its
 * master user is enforced, and the roles and role mappings made through the plugin's API outlive the restart too. An
 * IAM master role's signed requests reach the plugin as that role, at an endpoint the restart keeps.
 *
 * <p>An Elasticsearch domain and an OpenSearch 1.0 one also keep their documents across an upgrade to OpenSearch 1.3.
 *
 * <p>A nightly check: it runs a real OpenSearch node, which the shared test configuration mocks, with the domain
 * records on disk, which it keeps in memory.
 */
@QuarkusTest
@TestProfile(OpenSearchDomainRestartNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits, for each test: the pulls of its images, two for an upgrade, then the node starting two or three times.
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class OpenSearchDomainRestartNightlyIntegrationTest {

    /** Real OpenSearch nodes, their domain records on disk, fine-grained access control opted in. */
    public static final class Profile implements QuarkusTestProfile {
        // Its own directory, so the restore finds no domain records but this test's.
        private static final String DATA = "./target/test-data/opensearch-restart-" + UUID.randomUUID();

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.opensearch.mock", "false",
                    "floci.services.opensearch.fine-grained-access-control.enabled", "true",
                    "floci.storage.services.opensearch.mode", "persistent",
                    "floci.storage.persistent-path", DATA);
        }
    }

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DOCUMENT = "/restart-check/_doc/1";
    private static final Duration DOMAIN_TIMEOUT = Duration.ofMinutes(4);
    private static final String MASTER = "master";
    private static final String MASTER_PASSWORD = "Master-Pass1!";
    private static final String ROLE = "/_plugins/_security/api/roles/example_read_only";
    private static final String ROLE_MAPPING = "/_plugins/_security/api/rolesmapping/example_read_only";

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    @Inject
    DockerClient dockerClient;

    @Inject
    OpenSearchService openSearchService;

    @Inject
    StorageFactory storageFactory;

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for the OpenSearch restart check");
    }

    @Test
    void aDomainKeepsItsDocumentsAcrossARestart() throws Exception {
        String name = "restart-" + UUID.randomUUID().toString().substring(0, 8);
        try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.of(REGION))) {
            client.createDomain(request -> request.domainName(name).engineVersion(OpenSearchVersions.DEFAULT_VERSION));
            try {
                String endpoint = awaitReady(client, name);
                assertEquals(201, send(endpoint, "PUT", DOCUMENT + "?refresh=true", "{\"kept\":true}").statusCode());
                Domain running = openSearchService.describeDomain(name, REGION);
                String container = running.getContainerId();

                dockerClient.removeContainerCmd(container).withForce(true).exec();
                // What a restart reads back: the records on disk, not the ones in memory.
                storageFactory.create("opensearch", "opensearch-domains.json",
                        new TypeReference<Map<String, Domain>>() {}).load();
                Domain reloaded = openSearchService.describeDomain(name, REGION);
                assertNotSame(running, reloaded);
                assertEquals(container, reloaded.getContainerId());
                openSearchService.restorePersistedRuntime().join();

                String restored = awaitReady(client, name);
                assertNotEquals(container, openSearchService.describeDomain(name, REGION).getContainerId());
                assertDocumentKept(restored);
                HttpResponse<String> settings = send(restored, "GET", "/_nodes/settings", null);
                assertTrue(settings.body().contains("\"flood_stage\":\"100%\""),
                        "the node judges no domain by the Docker host's disk: " + settings.body());
            } finally {
                client.deleteDomain(request -> request.domainName(name));
            }
        }
    }

    /**
     * On 1.x too, whose images keep the plugin's configuration in another directory, and on 1.0, whose node runs
     * without its image's entrypoint.
     */
    @ParameterizedTest
    @CsvSource({OpenSearchVersions.DEFAULT_VERSION, "OpenSearch_1.3", "OpenSearch_1.0"})
    void anOptedInFineGrainedDomainEnforcesItsMasterUserAndKeepsItsRolesAcrossARestart(String engineVersion)
            throws Exception {
        String name = "fgac-" + UUID.randomUUID().toString().substring(0, 8);
        String master = basic(MASTER, MASTER_PASSWORD);
        try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.of(REGION))) {
            client.createDomain(request -> request.domainName(name).engineVersion(engineVersion)
                    .advancedSecurityOptions(options -> options.enabled(true).internalUserDatabaseEnabled(true)
                            .masterUserOptions(user -> user.masterUserName(MASTER)
                                    .masterUserPassword(MASTER_PASSWORD))));
            try {
                String endpoint = awaitReady(client, name);
                assertEquals(401, send(endpoint, "GET", "/", null, null).statusCode());
                assertEquals(401, send(endpoint, "GET", "/", null, basic(MASTER, "not-the-password")).statusCode());
                assertEquals(401, send(endpoint, "GET", "/", null, basic("admin", "FlociAdmin1!")).statusCode(),
                        "the image's demo admin user isn't there");
                assertEquals(200, send(endpoint, "GET", "/", null, master).statusCode());
                assertEquals(201, send(endpoint, "PUT", ROLE,
                        "{\"cluster_permissions\":[\"cluster_composite_ops_ro\"],\"index_permissions\":[]}", master)
                        .statusCode());
                assertEquals(201, send(endpoint, "PUT", ROLE_MAPPING, "{\"users\":[\"reader\"]}", master).statusCode());

                restart(name);

                String restored = awaitReady(client, name);
                assertEquals(401, send(restored, "GET", ROLE, null, null).statusCode());
                HttpResponse<String> role = send(restored, "GET", ROLE, null, master);
                assertEquals(200, role.statusCode());
                assertTrue(role.body().contains("cluster_composite_ops_ro"), role.body());
                HttpResponse<String> mapping = send(restored, "GET", ROLE_MAPPING, null, master);
                assertEquals(200, mapping.statusCode());
                assertTrue(mapping.body().contains("\"reader\""), mapping.body());
                assertEquals(200, send(restored, "DELETE", ROLE, null, master).statusCode());
                assertEquals(404, send(restored, "GET", ROLE, null, master).statusCode());
            } finally {
                client.deleteDomain(request -> request.domainName(name));
            }
        }
    }

    @Test
    void anOptedInDomainWithAnIamMasterRoleTakesThatRolesSignedRequestsAndRefusesAnUnmappedIdentity()
            throws Exception {
        String name = "fgac-iam-" + UUID.randomUUID().toString().substring(0, 8);
        try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.of(REGION));
             IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.of(REGION));
             StsClient sts = AwsTestClients.create(StsClient.builder(), ACCOUNT, Region.of(REGION))) {
            String roleArn = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument(
                    "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":"
                            + "{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"},\"Action\":\"sts:AssumeRole\"}]}"))
                    .role().arn();
            client.createDomain(request -> request.domainName(name).engineVersion(OpenSearchVersions.DEFAULT_VERSION)
                    .advancedSecurityOptions(options -> options.enabled(true).internalUserDatabaseEnabled(false)
                            .masterUserOptions(user -> user.masterUserARN(roleArn))));
            try {
                String endpoint = awaitReady(client, name);
                Credentials session = sts.assumeRole(request -> request.roleArn(roleArn).roleSessionName("master"))
                        .credentials();
                AwsRequestSigner master = AwsRequestSigner.signedAs(session.accessKeyId(), session.secretAccessKey(),
                        "es").inRegion(REGION).withSessionToken(session.sessionToken());
                iam.createUser(request -> request.userName(name));
                AccessKey key = iam.createAccessKey(request -> request.userName(name)).accessKey();
                AwsRequestSigner unmapped = AwsRequestSigner.signedAs(key.accessKeyId(), key.secretAccessKey(), "es")
                        .inRegion(REGION);
                String role = "{\"cluster_permissions\":[\"cluster_composite_ops_ro\"],\"index_permissions\":[]}";

                assertEquals(401, send(endpoint, "GET", "/", null, null).statusCode());
                assertEquals(200, signedSend(endpoint, master, "GET", "/_cluster/health", null).statusCode());
                assertEquals(201, signedSend(endpoint, master, "PUT", ROLE, role).statusCode());
                HttpResponse<String> refused = signedSend(endpoint, unmapped, "GET", "/", null);
                assertEquals(403, refused.statusCode(), refused.body());
                assertTrue(refused.body().contains("security_exception"), refused.body());

                restart(name);

                assertEquals(endpoint, awaitReady(client, name), "the front keeps its port");
                HttpResponse<String> kept = signedSend(endpoint, master, "GET", ROLE, null);
                assertEquals(200, kept.statusCode(), kept.body());
                assertTrue(kept.body().contains("cluster_composite_ops_ro"), kept.body());
            } finally {
                client.deleteDomain(request -> request.domainName(name));
            }
        }
    }

    /**
     * An Elasticsearch domain keeps its documents too, as does an OpenSearch 1.0 one, whose node runs without its
     * image's entrypoint, and an upgrade to OpenSearch 1.3 opens them.
     */
    @ParameterizedTest
    @CsvSource({"Elasticsearch_7.10, 7.10.", "OpenSearch_1.0, 1.0."})
    void aDomainKeepsItsDocumentsAcrossARestartAndAnUpgrade(String engineVersion, String nodeVersion)
            throws Exception {
        String name = "upgrade-" + UUID.randomUUID().toString().substring(0, 8);
        try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.of(REGION))) {
            client.createDomain(request -> request.domainName(name).engineVersion(engineVersion));
            try {
                String endpoint = awaitReady(client, name);
                assertNodeRuns(endpoint, nodeVersion);
                assertEquals(201, send(endpoint, "PUT", DOCUMENT + "?refresh=true", "{\"kept\":true}").statusCode());

                restart(name);

                assertDocumentKept(awaitReady(client, name));

                client.upgradeDomain(request -> request.domainName(name).targetVersion("OpenSearch_1.3"));
                restart(name);

                String upgraded = awaitReady(client, name);
                assertNodeRuns(upgraded, "1.3.");
                assertDocumentKept(upgraded);
            } finally {
                client.deleteDomain(request -> request.domainName(name));
            }
        }
    }

    /** An associated dictionary is a file an analyzer reads, in the version the domain uses, after a restart too. */
    @ParameterizedTest
    @CsvSource({OpenSearchVersions.DEFAULT_VERSION, "Elasticsearch_7.10"})
    void anAnalyzerReadsAnAssociatedDictionaryAcrossARestart(String engineVersion) throws Exception {
        String name = "package-" + UUID.randomUUID().toString().substring(0, 8);
        try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.of(REGION));
             S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT,
                     Region.of(REGION))) {
            try {
                s3.createBucket(request -> request.bucket(name));
                s3.putObject(request -> request.bucket(name).key("synonyms.txt"),
                        RequestBody.fromString("ice cream, gelato\n"));
                String id = client.createPackage(request -> request.packageName(name)
                        .packageType(PackageType.TXT_DICTIONARY)
                        .packageSource(source -> source.s3BucketName(name).s3Key("synonyms.txt"))).packageDetails()
                        .packageID();
                client.createDomain(request -> request.domainName(name).engineVersion(engineVersion));
                String endpoint = awaitReady(client, name);
                client.associatePackage(request -> request.packageID(id).domainName(name));
                HttpResponse<String> index = send(endpoint, "PUT", "/desserts", """
                        {"settings":{"analysis":{"analyzer":{"dessert":{"type":"custom","tokenizer":"standard",
                        "filter":["synonyms"]}},"filter":{"synonyms":{"type":"synonym","updateable":true,
                        "synonyms_path":"analyzers/%s"}}}},"mappings":{"properties":{"name":{"type":"text",
                        "analyzer":"standard","search_analyzer":"dessert"}}}}""".formatted(id));
                assertEquals(200, index.statusCode(), index.body());
                assertEquals(201, send(endpoint, "PUT", "/desserts/_doc/1?refresh=true",
                        "{\"name\":\"ice cream\"}").statusCode());
                assertFinds(endpoint, "gelato");

                restart(name);

                String restored = awaitReady(client, name);
                assertFinds(restored, "gelato");
                if (engineVersion.startsWith("OpenSearch")) {
                    s3.putObject(request -> request.bucket(name).key("synonyms.txt"),
                            RequestBody.fromString("ice cream, sorbet\n"));
                    client.updatePackage(request -> request.packageID(id)
                            .packageSource(source -> source.s3BucketName(name).s3Key("synonyms.txt")));
                    client.associatePackage(request -> request.packageID(id).domainName(name));
                    assertFinds(restored, "sorbet");
                }
            } finally {
                deletePackageAndDomain(client, name);
                s3.deleteObject(request -> request.bucket(name).key("synonyms.txt"));
                s3.deleteBucket(request -> request.bucket(name));
            }
        }
    }

    /** What the test got to create: the domain first, which ends the package's association. */
    private static void deletePackageAndDomain(OpenSearchClient client, String name) {
        client.listDomainNames(request -> { }).domainNames().stream()
                .filter(domain -> name.equals(domain.domainName()))
                .forEach(domain -> client.deleteDomain(request -> request.domainName(name)));
        client.describePackages(request -> { }).packageDetailsList().stream()
                .filter(details -> name.equals(details.packageName()))
                .forEach(details -> client.deletePackage(request -> request.packageID(details.packageID())));
    }

    private void assertFinds(String endpoint, String word) throws Exception {
        HttpResponse<String> found = send(endpoint, "GET", "/desserts/_search?q=name:" + word, null);
        assertEquals(200, found.statusCode(), found.body());
        assertTrue(found.body().contains("ice cream"), found.body());
    }

    private void assertNodeRuns(String endpoint, String versionPrefix) throws Exception {
        HttpResponse<String> node = send(endpoint, "GET", "/", null);
        assertEquals(200, node.statusCode(), node.body());
        assertTrue(node.body().contains("\"number\" : \"" + versionPrefix), node.body());
    }

    private void assertDocumentKept(String endpoint) throws Exception {
        HttpResponse<String> document = send(endpoint, "GET", DOCUMENT, null);
        assertEquals(200, document.statusCode(), document.body());
        assertTrue(document.body().contains("\"kept\":true"), document.body());
    }

    /** Removes the domain's container, reads the records back from disk and runs the restore, as a restart does. */
    private void restart(String name) {
        dockerClient.removeContainerCmd(openSearchService.describeDomain(name, REGION).getContainerId())
                .withForce(true).exec();
        storageFactory.create("opensearch", "opensearch-domains.json",
                new TypeReference<Map<String, Domain>>() {}).load();
        openSearchService.restorePersistedRuntime().join();
    }

    private HttpResponse<String> signedSend(String endpoint, AwsRequestSigner signer, String method, String path,
                                            String body) throws Exception {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = signer.headersFor(method, URI.create(endpoint + path), Map.of(), bytes);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(bytes))
                .timeout(Duration.ofSeconds(30));
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /** Waits for the domain to stop processing and returns its endpoint as DescribeDomain reports it. */
    private static String awaitReady(OpenSearchClient client, String name) {
        await("domain " + name + " ready").atMost(DOMAIN_TIMEOUT).pollInterval(Duration.ofSeconds(2))
                .until(() -> !describe(client, name).processing());
        return "http://" + describe(client, name).endpoint();
    }

    private static DomainStatus describe(OpenSearchClient client, String name) {
        return client.describeDomain(request -> request.domainName(name)).domainStatus();
    }

    private HttpResponse<String> send(String endpoint, String method, String path, String body) throws Exception {
        return send(endpoint, method, path, body, null);
    }

    private HttpResponse<String> send(String endpoint, String method, String path, String body, String authorization)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(30));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
