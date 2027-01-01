package io.floci.aws.services.redshift;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * A CreateScheduledAction whose {@code TargetAction} names an action needs that action on the cluster the target
 * names, beside redshift:CreateScheduledAction: the Service Reference lists redshift:PauseCluster,
 * redshift:ResumeCluster, and redshift:ResizeCluster for the operation, and botocore names the target's members
 * after them. The checks run before the cluster lookup, so a caller they allow gets {@code ClusterNotFound} for a
 * cluster that does not exist, and the tests need no Docker.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftScheduledActionIamEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String CLUSTER_PREFIX = "arn:aws:redshift:us-east-1:000000000000:cluster:";
    private static final String ROLE = "arn:aws:iam::000000000000:role/scheduler";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"PauseCluster", "ResumeCluster", "ResizeCluster"})
    void aTargetActionNeedsItsActionOnTheClusterItNames(String target) {
        String cluster = uniqueName("scheduled");
        String user = uniqueName("scheduled");
        String accessKeyId = createUser(user);
        String own = statement("Allow", "redshift:CreateScheduledAction", "*") + ","
                + statement("Allow", "iam:PassRole", ROLE);

        userPolicy(user, own + "," + statement("Allow", "redshift:" + target, CLUSTER_PREFIX + "other"));
        create(accessKeyId, target, cluster).when().post("/").then()
                .statusCode(403).body(containsString("AccessDenied"));

        userPolicy(user, own + "," + statement("Allow", "redshift:" + target, CLUSTER_PREFIX + cluster));
        create(accessKeyId, target, cluster).when().post("/").then()
                .statusCode(404).body(containsString("ClusterNotFound"));

        String modifyOwn = statement("Allow", "redshift:ModifyScheduledAction", "*") + ","
                + statement("Allow", "iam:PassRole", ROLE);
        userPolicy(user, modifyOwn + "," + statement("Allow", "redshift:" + target, CLUSTER_PREFIX + "other"));
        modify(accessKeyId, target, cluster).when().post("/").then()
                .statusCode(403).body(containsString("AccessDenied"));

        userPolicy(user, modifyOwn + "," + statement("Allow", "redshift:" + target, CLUSTER_PREFIX + cluster));
        modify(accessKeyId, target, cluster).when().post("/").then()
                .statusCode(400).body(containsString("ScheduledActionNotFound"));
    }

    private static RequestSpecification create(String accessKeyId, String target, String cluster) {
        return given()
                .header("Authorization", auth(accessKeyId, "redshift"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateScheduledAction")
                .formParam("Version", "2012-12-01")
                .formParam("ScheduledActionName", uniqueName("action"))
                .formParam("Schedule", "cron(0 3 * * ? *)")
                .formParam("IamRole", ROLE)
                .formParam("TargetAction." + target + ".ClusterIdentifier", cluster);
    }

    private static RequestSpecification modify(String accessKeyId, String target, String cluster) {
        return given()
                .header("Authorization", auth(accessKeyId, "redshift"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ModifyScheduledAction")
                .formParam("Version", "2012-12-01")
                .formParam("ScheduledActionName", uniqueName("action"))
                .formParam("IamRole", ROLE)
                .formParam("TargetAction." + target + ".ClusterIdentifier", cluster);
    }

    private String createUser(String user) {
        return EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), user).accessKeyId();
    }

    private void userPolicy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p", policyOf(statements));
    }
}
