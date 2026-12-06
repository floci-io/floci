package io.floci.aws.services.opensearch;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.opensearch.model.DomainStatus;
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
 * master user is enforced, and the roles and role mappings made through the plugin's API outlive the restart too.
 *
 * <p>A nightly check: it runs a real OpenSearch node, which the shared test configuration mocks, with the domain
 * records on disk, which it keeps in memory.
 */
@QuarkusTest
@TestProfile(OpenSearchDomainRestartNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the OpenSearch image's pull, then the node starting twice.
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
                HttpResponse<String> document = send(restored, "GET", DOCUMENT, null);
                assertEquals(200, document.statusCode());
                assertTrue(document.body().contains("\"kept\":true"), document.body());
            } finally {
                client.deleteDomain(request -> request.domainName(name));
            }
        }
    }

    @Test
    void anOptedInFineGrainedDomainEnforcesItsMasterUserAndKeepsItsRolesAcrossARestart() throws Exception {
        String name = "fgac-" + UUID.randomUUID().toString().substring(0, 8);
        String master = basic(MASTER, MASTER_PASSWORD);
        try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.of(REGION))) {
            client.createDomain(request -> request.domainName(name).engineVersion(OpenSearchVersions.DEFAULT_VERSION)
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

                dockerClient.removeContainerCmd(openSearchService.describeDomain(name, REGION).getContainerId())
                        .withForce(true).exec();
                storageFactory.create("opensearch", "opensearch-domains.json",
                        new TypeReference<Map<String, Domain>>() {}).load();
                openSearchService.restorePersistedRuntime().join();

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
