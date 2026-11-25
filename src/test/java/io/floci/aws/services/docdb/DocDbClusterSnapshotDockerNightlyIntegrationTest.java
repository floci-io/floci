package io.floci.aws.services.docdb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.docdb.DocDbClient;
import software.amazon.awssdk.services.docdb.model.DBClusterSnapshot;
import software.amazon.awssdk.services.docdb.model.DocDbException;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SDK control requests with real authenticated MongoDB documents and mongodump/mongorestore. */
@QuarkusTest
@Tag("docker")
@TestProfile(SidecarContainersProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DocDbClusterSnapshotDockerNightlyIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ORIGINAL = """
            [{"_id":"alpha","counter":7,"active":true,"nested":{"city":"Oslo"},"labels":["a","b"]},
             {"_id":"beta","counter":12,"active":false,"nested":{"city":"Lima"},"labels":["c"]}]
            """;
    private static final String CHANGED = """
            [{"_id":"beta","counter":999,"active":false,"nested":{"city":"Lima"},"labels":["later"]},
             {"_id":"gamma","counter":3}]
            """;
    private static final String DOCUMENTS =
            "print(JSON.stringify(db.getSiblingDB('snapshot_test').documents.find().sort({_id:1}).toArray()))";
    private static final String ADMIN_DOCUMENTS =
            "print(JSON.stringify(db.getSiblingDB('admin').snapshot_notes.find().sort({_id:1}).toArray()))";

    @Inject
    DocDbService service;

    @Inject
    ContainerLifecycleManager containers;

    private final String source = "docdb-data-" + UUID.randomUUID().toString().substring(0, 12);
    private final String target = source + "-restored";
    private final String snapshot = source + "-snapshot";
    private final String secondSnapshot = source + "-second";
    private final String readerPassword = UUID.randomUUID().toString();
    private final List<String> ownedContainers = new ArrayList<>();
    private final List<String> ownedVolumes = new ArrayList<>();
    private DocDbClient client;

    @Test
    void storedArchiveRestoresOriginalDocumentsAfterSourceMutationAndDeletion() throws Exception {
        assumeDocker();
        client = newClient();
        client.createDBCluster(request -> request.dbClusterIdentifier(source).engine("docdb")
                .masterUsername("archiveadmin").masterUserPassword(UUID.randomUUID().toString()));
        String sourceContainer = trackBackend(source);
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> assertEquals(0L, mongo(sourceContainer,
                        "quit(db.hello().isWritablePrimary ? 0 : 3)").exitCode()));
        seedCollections(sourceContainer);
        assertEquals(JSON.readTree(ORIGINAL), documents(sourceContainer));
        assertEquals(JSON.readTree(ORIGINAL), readerDocuments(sourceContainer));

        DBClusterSnapshot created = client.createDBClusterSnapshot(request -> request
                .dbClusterIdentifier(source).dbClusterSnapshotIdentifier(snapshot)).dbClusterSnapshot();
        assertEquals("available", created.status());
        assertFalse(service.getDbClusterSnapshot(snapshot).isMetadataOnly());
        assertTrue(service.getDbClusterSnapshot(snapshot).getSizeBytes() > 0);

        execute(sourceContainer, """
                const c = db.getSiblingDB('snapshot_test').documents;
                c.deleteOne({_id: 'alpha'});
                c.updateOne({_id: 'beta'}, {$set: {counter: 999, labels: ['later']}});
                c.insertOne({_id: 'gamma', counter: 3});
                """);
        assertEquals(JSON.readTree(CHANGED), documents(sourceContainer));
        client.deleteDBCluster(request -> request.dbClusterIdentifier(source).skipFinalSnapshot(true));
        assertGone(sourceContainer);

        client.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier(target)
                .snapshotIdentifier(created.dbClusterSnapshotArn()).engine("docdb"));
        String targetContainer = trackBackend(target);
        assertNotEquals(sourceContainer, targetContainer);
        assertEquals(JSON.readTree(ORIGINAL), documents(targetContainer));
        assertIndex(targetContainer, "snapshot_test", "documents", "by_counter");
        assertEquals(JSON.readTree("[{\"_id\":\"note\",\"value\":5}]"),
                JSON.readTree(execute(targetContainer, ADMIN_DOCUMENTS)));
        assertIndex(targetContainer, "admin", "snapshot_notes", "by_value");
        assertEquals(JSON.readTree(ORIGINAL), readerDocuments(targetContainer));

        // A fresh authenticated dump also proves the restored master credentials remain usable.
        assertEquals("available", client.createDBClusterSnapshot(request -> request
                .dbClusterIdentifier(target).dbClusterSnapshotIdentifier(secondSnapshot))
                .dbClusterSnapshot().status());
        client.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(snapshot));
        assertEquals(JSON.readTree(ORIGINAL), documents(targetContainer));
    }

    @AfterEach
    void removeSnapshotsAndClusters() {
        if (client == null) {
            return;
        }
        try (DocDbClient cleanup = client) {
            assertAll(() -> deleteSnapshot(cleanup, secondSnapshot),
                    () -> deleteSnapshot(cleanup, snapshot),
                    () -> deleteCluster(cleanup, target),
                    () -> deleteCluster(cleanup, source),
                    () -> assertAll(ownedContainers.stream().map(id -> () -> assertGone(id))),
                    () -> assertAll(ownedVolumes.stream().map(volume -> () -> containers.removeVolumeStrict(volume))));
        }
    }

    private String trackBackend(String clusterId) {
        String id = service.getDbCluster(clusterId).getContainerId();
        assertNotNull(id, "This test requires a real MongoDB backend");
        ownedContainers.add(id);
        InspectContainerResponse container = containers.getDockerClient().inspectContainerCmd(id).exec();
        for (InspectContainerResponse.Mount mount : container.getMounts()) {
            String path = mount.getDestination().getPath();
            if (mount.getName() != null && ("/data/db".equals(path) || "/data/configdb".equals(path))) {
                ownedVolumes.add(mount.getName());
            }
        }
        return id;
    }

    private void seedCollections(String containerId) {
        execute(containerId, """
                const app = db.getSiblingDB('snapshot_test');
                app.documents.insertMany(%s);
                app.documents.createIndex({counter: 1}, {name: 'by_counter'});
                const notes = db.getSiblingDB('admin').snapshot_notes;
                notes.insertOne({_id: 'note', value: 5});
                notes.createIndex({value: 1}, {name: 'by_value'});
                app.createRole({role: 'archive_reader', privileges: [
                    {resource: {db: 'snapshot_test', collection: 'documents'}, actions: ['find']}
                ], roles: []});
                app.createUser({user: 'archive_reader', pwd: '%s', roles: ['archive_reader']});
                """.formatted(ORIGINAL, readerPassword));
    }

    private void assertIndex(String containerId, String database, String collection, String index) throws Exception {
        String script = "print(JSON.stringify(db.getSiblingDB('%s').getCollection('%s').getIndexes().map(i => i.name)))"
                .formatted(database, collection);
        List<String> names = JSON.readerForListOf(String.class).readValue(execute(containerId, script));
        assertTrue(names.contains(index), () -> "Expected " + index + " in " + names);
    }

    private JsonNode documents(String containerId) throws Exception {
        return JSON.readTree(execute(containerId, DOCUMENTS));
    }

    private JsonNode readerDocuments(String containerId) throws Exception {
        ContainerExec.Result result = ContainerExec.run(containers.getDockerClient(), containerId, new String[]{
                "mongosh", "--quiet", "--host", "127.0.0.1", "--port", "27017", "--username", "archive_reader",
                "--password", readerPassword, "--authenticationDatabase", "snapshot_test",
                "--eval", DOCUMENTS}, 30);
        assertEquals(0L, result.exitCode(), result::summary);
        assertFalse(result.timedOut());
        return JSON.readTree(result.stdout());
    }

    private ContainerExec.Result mongo(String containerId, String script) {
        return ContainerExec.run(containers.getDockerClient(), containerId, new String[]{
                "bash", "-c", "exec mongosh --quiet --host 127.0.0.1 --port 27017 "
                + "--username \"$MONGO_INITDB_ROOT_USERNAME\" --password \"$MONGO_INITDB_ROOT_PASSWORD\" "
                + "--authenticationDatabase admin --eval \"$1\"", "snapshot-test", script}, 30);
    }

    private String execute(String containerId, String script) {
        ContainerExec.Result result = mongo(containerId, script);
        assertEquals(0L, result.exitCode(), result::summary);
        assertFalse(result.timedOut());
        return result.stdout().trim();
    }

    private void assertGone(String containerId) {
        assertThrows(NotFoundException.class, () -> containers.getDockerClient().inspectContainerCmd(containerId).exec());
    }

    private static DocDbClient newClient() {
        return DocDbClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder().socketTimeout(Duration.ofMinutes(5)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("000000000000", "test"))).build();
    }

    private static void deleteCluster(DocDbClient client, String id) {
        try {
            client.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
        } catch (DocDbException exception) {
            assertEquals("DBClusterNotFoundFault", exception.awsErrorDetails().errorCode());
        }
    }

    private static void deleteSnapshot(DocDbClient client, String id) {
        try {
            client.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(id));
        } catch (DocDbException exception) {
            assertEquals("DBClusterSnapshotNotFoundFault", exception.awsErrorDetails().errorCode());
        }
    }
}
