package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.rds.model.RdsException;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An Aurora member takes its cluster's engine version: the {@code CreateDBInstance} reference says
 * {@code EngineVersion} "doesn't apply to Amazon Aurora DB instances" because the DB cluster manages it.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsClusterMemberEngineVersionIntegrationTest {

    private static final String ACCOUNT = "975318642031";
    private static final String CLUSTER = "member-version-cluster";
    private static final String MEMBER = "member-version-instance";
    private static final String VERSION = "18.6";

    @AfterEach
    void cleanUp() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            try {
                rds.deleteDBInstance(request -> request.dbInstanceIdentifier(MEMBER).skipFinalSnapshot(true));
            } catch (DbInstanceNotFoundException ignored) {
                // the test failed before it created the member
            }
            try {
                rds.deleteDBCluster(request -> request.dbClusterIdentifier(CLUSTER).skipFinalSnapshot(true));
            } catch (DbClusterNotFoundException ignored) {
                // the test failed before it created the cluster
            }
        }
    }

    @Test
    void memberReportsItsClusterVersionWhenNoneIsRequested() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            cluster(rds);
            rds.createDBInstance(request -> request.dbInstanceIdentifier(MEMBER).dbClusterIdentifier(CLUSTER)
                    .engine("aurora-postgresql").dbInstanceClass("db.t3.medium"));

            assertEquals(VERSION, rds.describeDBInstances(request -> request.dbInstanceIdentifier(MEMBER))
                    .dbInstances().getFirst().engineVersion());
        }
    }

    @Test
    void memberOfAnotherVersionIsRefused() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            cluster(rds);
            RdsException e = assertThrows(RdsException.class, () -> rds.createDBInstance(request -> request
                    .dbInstanceIdentifier(MEMBER).dbClusterIdentifier(CLUSTER)
                    .engine("aurora-postgresql").engineVersion("16.3").dbInstanceClass("db.t3.medium")));

            assertEquals("InvalidParameterCombination", e.awsErrorDetails().errorCode());
            assertEquals("The engine version that you requested for your DB instance (16.3) does not match the "
                    + "engine version of your DB cluster (" + VERSION + ").", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void memberOfAnotherEngineIsRefused() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            cluster(rds);
            RdsException e = assertThrows(RdsException.class, () -> rds.createDBInstance(request -> request
                    .dbInstanceIdentifier(MEMBER).dbClusterIdentifier(CLUSTER)
                    .engine("aurora-mysql").dbInstanceClass("db.t3.medium")));

            assertEquals("InvalidParameterCombination", e.awsErrorDetails().errorCode());
            assertEquals("The engine name requested for your DB instance (aurora-mysql) doesn't match the engine "
                    + "name of your DB cluster (aurora-postgresql).", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void unknownClusterIsReportedBeforeGroupChecks() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            assertThrows(DbClusterNotFoundException.class, () -> rds.createDBInstance(request -> request
                    .dbInstanceIdentifier(MEMBER).dbClusterIdentifier("no-such-cluster")
                    .engine("aurora-postgresql").dbInstanceClass("db.t3.medium")
                    .dbParameterGroupName("no-such-group")));
        }
    }

    private static void cluster(RdsClient rds) {
        rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engine("aurora-postgresql")
                .engineVersion(VERSION).masterUsername("dbadmin").masterUserPassword("password123"));
    }
}
