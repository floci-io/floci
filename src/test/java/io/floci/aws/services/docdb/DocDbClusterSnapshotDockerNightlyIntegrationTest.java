package io.floci.aws.services.docdb;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.docdb.DocDbTestShell.mongosh;
import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AWS Query control requests with real authenticated MongoDB documents and mongodump/mongorestore. */
@QuarkusTest
@Tag("docker")
@TestProfile(SidecarContainersProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DocDbClusterSnapshotDockerNightlyIntegrationTest {
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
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
    private boolean createAttempted;

    @Test
    void storedArchiveRestoresOriginalDocumentsAfterSourceMutationAndDeletion() throws Exception {
        assumeDocker();
        createAttempted = true;
        call("CreateDBCluster", Map.of("DBClusterIdentifier", source, "Engine", "docdb",
                "MasterUsername", "archiveadmin", "MasterUserPassword", UUID.randomUUID().toString()))
                .then().statusCode(200);
        String sourceContainer = trackBackend(source);
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> assertEquals(0L, mongosh(containers.getDockerClient(), sourceContainer,
                        "quit(db.hello().isWritablePrimary ? 0 : 3)").exitCode()));
        seedCollections(sourceContainer);
        assertEquals(JSON.readTree(ORIGINAL), documents(sourceContainer));
        assertEquals(JSON.readTree(ORIGINAL), readerDocuments(sourceContainer));

        String snapshotArn = createSnapshot(source, snapshot);
        assertFalse(service.getDbClusterSnapshot(snapshot).isMetadataOnly());
        assertTrue(service.getDbClusterSnapshot(snapshot).getSizeBytes() > 0);

        execute(sourceContainer, """
                const c = db.getSiblingDB('snapshot_test').documents;
                c.deleteOne({_id: 'alpha'});
                c.updateOne({_id: 'beta'}, {$set: {counter: 999, labels: ['later']}});
                c.insertOne({_id: 'gamma', counter: 3});
                """);
        assertEquals(JSON.readTree(CHANGED), documents(sourceContainer));
        deleteCluster(source).then().statusCode(200);
        assertGone(sourceContainer);

        call("RestoreDBClusterFromSnapshot", Map.of("DBClusterIdentifier", target,
                "SnapshotIdentifier", snapshotArn, "Engine", "docdb")).then().statusCode(200);
        String targetContainer = trackBackend(target);
        assertNotEquals(sourceContainer, targetContainer);
        assertEquals(JSON.readTree(ORIGINAL), documents(targetContainer));
        JsonNode counterIndex = indexDefinition(targetContainer, "snapshot_test", "documents", "by_counter");
        assertEquals(JSON.createObjectNode().put("counter", -1), counterIndex.path("key"));
        assertTrue(counterIndex.path("unique").asBoolean(), "by_counter must remain unique after restore");
        assertEquals(JSON.readTree("[{\"_id\":\"note\",\"value\":5}]"),
                JSON.readTree(execute(targetContainer, ADMIN_DOCUMENTS)));
        JsonNode valueIndex = indexDefinition(targetContainer, "admin", "snapshot_notes", "by_value");
        assertEquals(JSON.createObjectNode().put("value", 1), valueIndex.path("key"));
        assertEquals(JSON.readTree(ORIGINAL), readerDocuments(targetContainer));

        // A fresh authenticated dump also proves the restored master credentials remain usable.
        createSnapshot(target, secondSnapshot);
        deleteSnapshot(snapshot).then().statusCode(200);
        assertEquals(JSON.readTree(ORIGINAL), documents(targetContainer));
    }

    @AfterEach
    void removeSnapshotsAndClusters() {
        if (!createAttempted) {
            return;
        }
        assertAll(() -> assertDeletedOrMissing(deleteSnapshot(secondSnapshot), "DBClusterSnapshotNotFoundFault"),
                () -> assertDeletedOrMissing(deleteSnapshot(snapshot), "DBClusterSnapshotNotFoundFault"),
                () -> assertDeletedOrMissing(deleteCluster(target), "DBClusterNotFoundFault"),
                () -> assertDeletedOrMissing(deleteCluster(source), "DBClusterNotFoundFault"),
                () -> assertAll(ownedContainers.stream().map(id -> () -> assertGone(id))),
                () -> assertAll(ownedVolumes.stream().map(volume -> () -> containers.removeVolumeStrict(volume))));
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
                app.documents.createIndex({counter: -1}, {name: 'by_counter', unique: true});
                const notes = db.getSiblingDB('admin').snapshot_notes;
                notes.insertOne({_id: 'note', value: 5});
                notes.createIndex({value: 1}, {name: 'by_value'});
                app.createRole({role: 'archive_reader', privileges: [
                    {resource: {db: 'snapshot_test', collection: 'documents'}, actions: ['find']}
                ], roles: []});
                app.createUser({user: 'archive_reader', pwd: '%s', roles: ['archive_reader']});
                """.formatted(ORIGINAL, readerPassword));
    }

    private JsonNode indexDefinition(String containerId, String database, String collection, String name) throws Exception {
        String script = """
                const indexes = db.getSiblingDB('%s').getCollection('%s').getIndexes();
                print(JSON.stringify(indexes.find(index => index.name === '%s') ?? null));
                """.formatted(database, collection, name);
        JsonNode index = JSON.readTree(execute(containerId, script));
        assertTrue(index.isObject(), () -> "Missing index " + database + "." + collection + "." + name);
        return index;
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

    private String execute(String containerId, String script) {
        ContainerExec.Result result = mongosh(containers.getDockerClient(), containerId, script);
        assertEquals(0L, result.exitCode(), result::summary);
        assertFalse(result.timedOut());
        return result.stdout().trim();
    }

    private void assertGone(String containerId) {
        assertThrows(NotFoundException.class, () -> containers.getDockerClient().inspectContainerCmd(containerId).exec());
    }

    private static Response call(String action, Map<String, String> params) {
        return QueryRequests.request("000000000000", "rds", action).formParams(params).post("/");
    }

    private static String createSnapshot(String clusterId, String snapshotId) {
        String body = call("CreateDBClusterSnapshot", Map.of("DBClusterIdentifier", clusterId,
                "DBClusterSnapshotIdentifier", snapshotId)).then().statusCode(200).extract().asString();
        assertEquals("available", XmlParser.extractFirst(body, "Status", null));
        String arn = XmlParser.extractFirst(body, "DBClusterSnapshotArn", null);
        assertNotNull(arn, body);
        return arn;
    }

    private static Response deleteCluster(String id) {
        return call("DeleteDBCluster", Map.of("DBClusterIdentifier", id, "SkipFinalSnapshot", "true"));
    }

    private static Response deleteSnapshot(String id) {
        return call("DeleteDBClusterSnapshot", Map.of("DBClusterSnapshotIdentifier", id));
    }

    private static void assertDeletedOrMissing(Response response, String notFoundCode) {
        if (response.statusCode() == 404) {
            assertEquals(notFoundCode, XmlParser.extractFirst(response.asString(), "Code", null));
        } else {
            response.then().statusCode(200);
        }
    }
}
