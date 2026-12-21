package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "16.3")
    void memberReportsItsClusterVersionWhateverIsRequested(String requestedVersion) {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            cluster(rds);
            rds.createDBInstance(request -> {
                request.dbInstanceIdentifier(MEMBER).dbClusterIdentifier(CLUSTER)
                        .engine("aurora-postgresql").dbInstanceClass("db.t3.medium");
                if (requestedVersion != null) {
                    request.engineVersion(requestedVersion);
                }
            });

            assertEquals(VERSION, rds.describeDBInstances(request -> request.dbInstanceIdentifier(MEMBER))
                    .dbInstances().getFirst().engineVersion());
        }
    }

    @Test
    void memberOfAnotherEngineDoesNotTakeTheClusterVersion() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            cluster(rds);
            rds.createDBInstance(request -> request.dbInstanceIdentifier(MEMBER).dbClusterIdentifier(CLUSTER)
                    .engine("aurora-mysql").dbInstanceClass("db.t3.medium"));

            assertNotEquals(VERSION, rds.describeDBInstances(request -> request.dbInstanceIdentifier(MEMBER))
                    .dbInstances().getFirst().engineVersion());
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
