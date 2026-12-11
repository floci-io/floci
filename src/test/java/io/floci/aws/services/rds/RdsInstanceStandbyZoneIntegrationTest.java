package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A Multi-AZ DB instance has its standby in a second Availability Zone, and DescribeDBInstances returns it as
 * {@code SecondaryAvailabilityZone}. Without it a caller that reads the standby zone back, such as a module test
 * asserting that Multi-AZ is really in effect, waits for a field that never appears.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsInstanceStandbyZoneIntegrationTest {

    private static final String ID = "standby-zone-db-" + Long.toHexString(System.nanoTime());
    private static final String RESULT =
            "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.";
    private static final String ZONE = "[a-z]{2}-[a-z]+-\\d[a-z]";

    private static RequestSpecification create() {
        return rds("CreateDBInstance")
                .formParam("DBInstanceIdentifier", ID)
                .formParam("Engine", "postgres")
                .formParam("DBInstanceClass", "db.t3.micro")
                .formParam("MasterUsername", "adminuser")
                .formParam("MasterUserPassword", "secret123")
                .formParam("AllocatedStorage", "20");
    }

    @AfterEach
    void cleanUp() {
        rds("DeleteDBInstance").formParam("DBInstanceIdentifier", ID)
                .formParam("SkipFinalSnapshot", "true").when().post("/");
    }

    @Test
    void aMultiAzInstanceReportsAStandbyZoneOtherThanItsOwn() {
        create().formParam("MultiAZ", "true")
                .when().post("/").then().statusCode(200);

        ValidatableResponse described = rds("DescribeDBInstances").formParam("DBInstanceIdentifier", ID)
                .when().post("/").then().statusCode(200)
                .body(RESULT + "MultiAZ", equalTo("true"))
                .body(RESULT + "SecondaryAvailabilityZone", matchesPattern(ZONE));

        String zone = described.extract().path(RESULT + "AvailabilityZone");
        String standby = described.extract().path(RESULT + "SecondaryAvailabilityZone");
        assertNotEquals(zone, standby);
    }

    @Test
    void aSingleAzInstanceHasNoStandbyZone() {
        create().when().post("/").then().statusCode(200);

        rds("DescribeDBInstances").formParam("DBInstanceIdentifier", ID)
                .when().post("/").then().statusCode(200)
                .body(containsString("<MultiAZ>false</MultiAZ>"))
                .body(not(containsString("SecondaryAvailabilityZone")));
    }
}
