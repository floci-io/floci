package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * An operation needs an action the Service Reference lists for it beside its own where botocore's documentation of the
 * operation says the request asks for it through a member: Aurora DSQL's CreateCluster needs dsql:AddPeerCluster on
 * its cluster and on each peer its {@code multiRegionProperties.clusters} lists, and dsql:PutWitnessRegion where its
 * {@code multiRegionProperties.witnessRegion} sets one; ElastiCache's and MemoryDB's deletes need their snapshot
 * action where the request asks for a final snapshot ("CreateSnapshot permission is required to create a final
 * snapshot"). A request not giving the member needs only its own action. The checks run before the handler, so a
 * caller they allow gets the handler's answer for a resource that does not exist.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamDocumentedActionEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ACCOUNT = "000000000000";
    private static final String PEER = "arn:aws:dsql:us-east-2:" + ACCOUNT + ":cluster/peerpeerpeerpeerpeerpeer01";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aMultiRegionClusterNeedsAddPeerClusterOnEachClusterAndPutWitnessRegion() {
        String user = uniqueName("dsql");
        String accessKeyId = createUser(user);
        String local = "arn:aws:dsql:us-east-1:" + ACCOUNT + ":cluster/*";
        String own = statement("Allow", "dsql:CreateCluster", "*");
        // Deletion protection off, so the clusters the test makes can be deleted after it.
        String body = "{\"deletionProtectionEnabled\":false,\"multiRegionProperties\":{\"witnessRegion\":"
                + "\"us-west-2\",\"clusters\":[\"" + PEER + "\"]}}";

        userPolicy(user, own + "," + statement("Allow", "dsql:PutWitnessRegion", "*") + ","
                + statement("Allow", "dsql:AddPeerCluster", local));
        dsql(accessKeyId).body(body).when().post("/cluster").then().statusCode(403)
                .body(containsString("dsql:AddPeerCluster"));
        userPolicy(user, own + "," + statement("Allow", "dsql:AddPeerCluster", "*"));
        dsql(accessKeyId).body(body).when().post("/cluster").then().statusCode(403)
                .body(containsString("dsql:PutWitnessRegion"));

        userPolicy(user, own + "," + statement("Allow", "dsql:AddPeerCluster", "*") + ","
                + statement("Allow", "dsql:PutWitnessRegion", "*"));
        String created = dsql(accessKeyId).body(body).when().post("/cluster").then().statusCode(200)
                .extract().path("identifier");
        deleteCluster(created);
        userPolicy(user, own);
        created = dsql(accessKeyId).body("{\"deletionProtectionEnabled\":false}").when().post("/cluster").then()
                .statusCode(200)
                .extract().path("identifier");
        deleteCluster(created);
    }

    @Test
    void aReplicationGroupDeleteAskingForAFinalSnapshotNeedsCreateSnapshot() {
        String user = uniqueName("ec");
        String accessKeyId = createUser(user);
        String group = uniqueName("group");
        userPolicy(user, statement("Allow", "elasticache:DeleteReplicationGroup", "*"));

        elastiCache(accessKeyId, "DeleteReplicationGroup").formParam("ReplicationGroupId", group)
                .formParam("FinalSnapshotIdentifier", "final").when().post("/").then().statusCode(403)
                .body(containsString("AccessDenied"));
        notFound(elastiCache(accessKeyId, "DeleteReplicationGroup").formParam("ReplicationGroupId", group),
                404, "ReplicationGroupNotFoundFault");

        userPolicy(user, statement("Allow", "elasticache:DeleteReplicationGroup", "*") + ","
                + statement("Allow", "elasticache:CreateSnapshot", "*"));
        notFound(elastiCache(accessKeyId, "DeleteReplicationGroup").formParam("ReplicationGroupId", group)
                .formParam("FinalSnapshotIdentifier", "final"), 404, "ReplicationGroupNotFoundFault");
    }

    @Test
    void aServerlessCacheDeleteAskingForAFinalSnapshotNeedsCreateServerlessCacheSnapshot() {
        String user = uniqueName("ecs");
        String accessKeyId = createUser(user);
        String cache = uniqueName("cache");
        userPolicy(user, statement("Allow", "elasticache:DeleteServerlessCache", "*"));

        elastiCache(accessKeyId, "DeleteServerlessCache").formParam("ServerlessCacheName", cache)
                .formParam("FinalSnapshotName", "final").when().post("/").then().statusCode(403)
                .body(containsString("AccessDenied"));

        userPolicy(user, statement("Allow", "elasticache:DeleteServerlessCache", "*") + ","
                + statement("Allow", "elasticache:CreateServerlessCacheSnapshot", "*"));
        // Past the check, the handler refuses a final snapshot it does not take.
        notFound(elastiCache(accessKeyId, "DeleteServerlessCache").formParam("ServerlessCacheName", cache)
                .formParam("FinalSnapshotName", "final"), 400, "Final snapshots are not supported locally.");
    }

    @Test
    void aMemoryDbClusterDeleteAskingForAFinalSnapshotNeedsCreateSnapshot() {
        String user = uniqueName("mdb");
        String accessKeyId = createUser(user);
        String cluster = uniqueName("cluster");
        String withSnapshot = "{\"ClusterName\":\"" + cluster + "\",\"FinalSnapshotName\":\"final\"}";
        userPolicy(user, statement("Allow", "memorydb:DeleteCluster", "*"));

        memoryDb(accessKeyId).body(withSnapshot).when().post("/").then().statusCode(400)
                .body(containsString("AccessDenied"));
        notFound(memoryDb(accessKeyId).body("{\"ClusterName\":\"" + cluster + "\"}"), 400, "ClusterNotFoundFault");

        userPolicy(user, statement("Allow", "memorydb:DeleteCluster", "*") + ","
                + statement("Allow", "memorydb:CreateSnapshot", "*"));
        notFound(memoryDb(accessKeyId).body(withSnapshot), 400, "ClusterNotFoundFault");
    }

    private static RequestSpecification dsql(String accessKeyId) {
        return given().header("Authorization", auth(accessKeyId, "dsql")).contentType("application/json");
    }

    private void deleteCluster(String identifier) {
        given().header("Authorization", auth(ADMIN, "dsql")).when().delete("/cluster/" + identifier).then()
                .statusCode(200);
    }

    private static RequestSpecification elastiCache(String accessKeyId, String action) {
        return given()
                .header("Authorization", auth(accessKeyId, "elasticache"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("Version", "2015-02-02");
    }

    private static RequestSpecification memoryDb(String accessKeyId) {
        return given()
                .header("Authorization", auth(accessKeyId, "memorydb"))
                .header("X-Amz-Target", "AmazonMemoryDB.DeleteCluster")
                .contentType("application/x-amz-json-1.1");
    }

    private static ValidatableResponse notFound(RequestSpecification request, int status, String answer) {
        return request.when().post("/").then().statusCode(status).body(containsString(answer));
    }

    private String createUser(String user) {
        return EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), user).accessKeyId();
    }

    private void userPolicy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p", policyOf(statements));
    }
}
