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
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * CreateDBInstance and ModifyDBInstance took the monitoring, Performance Insights, engine
 * lifecycle, log export and storage autoscaling settings and dropped them, so DescribeDBInstances
 * reported none of them and a caller saw its own configuration missing on every read.
 *
 * <p>Each member's documented default and valid values come from the RDS model.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsInstanceMonitoringFieldsIntegrationTest {

    private static final String ID = "monitoring-fields-db";
    private static final String ROLE = "arn:aws:iam::000000000000:role/rds-monitoring-role";
    private static final String RESULT =
            "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.";

    private static RequestSpecification create() {
        return rds("CreateDBInstance")
                .formParam("DBInstanceIdentifier", ID)
                .formParam("Engine", "postgres")
                .formParam("DBInstanceClass", "db.t3.micro")
                .formParam("MasterUsername", "adminuser")
                .formParam("MasterUserPassword", "secret123")
                .formParam("AllocatedStorage", "20");
    }

    private static ValidatableResponse describe() {
        return rds("DescribeDBInstances").formParam("DBInstanceIdentifier", ID)
                .when().post("/").then().statusCode(200);
    }

    @AfterEach
    void cleanUp() {
        rds("DeleteDBInstance").formParam("DBInstanceIdentifier", ID)
                .formParam("SkipFinalSnapshot", "true").when().post("/");
    }

    @Test
    void createDBInstance_roundTripsEveryMonitoringMember() {
        create()
                .formParam("MonitoringInterval", "30")
                .formParam("MonitoringRoleArn", ROLE)
                .formParam("EnablePerformanceInsights", "true")
                .formParam("PerformanceInsightsRetentionPeriod", "93")
                .formParam("EngineLifecycleSupport", "open-source-rds-extended-support-disabled")
                .formParam("MaxAllocatedStorage", "100")
                .formParam("EnableCloudwatchLogsExports.member.1", "postgresql")
                .formParam("EnableCloudwatchLogsExports.member.2", "upgrade")
                .when().post("/").then().statusCode(200);

        describe()
                .body(RESULT + "MonitoringInterval", equalTo("30"))
                .body(RESULT + "MonitoringRoleArn", equalTo(ROLE))
                .body(RESULT + "PerformanceInsightsEnabled", equalTo("true"))
                .body(RESULT + "PerformanceInsightsRetentionPeriod", equalTo("93"))
                .body(RESULT + "EngineLifecycleSupport",
                        equalTo("open-source-rds-extended-support-disabled"))
                .body(RESULT + "MaxAllocatedStorage", equalTo("100"))
                .body(RESULT + "EnabledCloudwatchLogsExports.member[0]", equalTo("postgresql"))
                .body(RESULT + "EnabledCloudwatchLogsExports.member[1]", equalTo("upgrade"));
    }

    @Test
    void createDBInstance_roundTripsThePerformanceInsightsKmsKey() {
        String key = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
        create()
                .formParam("EnablePerformanceInsights", "true")
                .formParam("PerformanceInsightsKMSKeyId", key)
                .when().post("/").then().statusCode(200);

        describe()
                .body(RESULT + "PerformanceInsightsEnabled", equalTo("true"))
                .body(RESULT + "PerformanceInsightsKMSKeyId", equalTo(key));
    }

    @Test
    void createDBInstance_withoutAPerformanceInsightsKey_reportsNone() {
        create().formParam("EnablePerformanceInsights", "true").when().post("/").then().statusCode(200);

        describe().body(not(containsString("PerformanceInsightsKMSKeyId")));
    }

    @Test
    void modifyDBInstance_changesThePerformanceInsightsKmsKey() {
        create().formParam("EnablePerformanceInsights", "true").when().post("/").then().statusCode(200);
        String key = "arn:aws:kms:us-east-1:000000000000:key/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

        rds("ModifyDBInstance").formParam("DBInstanceIdentifier", ID)
                .formParam("PerformanceInsightsKMSKeyId", key)
                .formParam("ApplyImmediately", "true")
                .when().post("/").then().statusCode(200);

        describe().body(RESULT + "PerformanceInsightsKMSKeyId", equalTo(key));
    }

    @Test
    void createDBInstance_withoutTheMembers_reportsTheirDocumentedDefaults() {
        create().when().post("/").then().statusCode(200);

        describe()
                .body(RESULT + "MonitoringInterval", equalTo("0"))
                .body(RESULT + "PerformanceInsightsEnabled", equalTo("false"))
                .body(RESULT + "EngineLifecycleSupport",
                        equalTo("open-source-rds-extended-support"));

        // AWS reports neither when storage autoscaling is off and no log type is exported.
        String body = rds("DescribeDBInstances").formParam("DBInstanceIdentifier", ID)
                .when().post("/").then().extract().asString();
        assertFalse(body.contains("MaxAllocatedStorage"));
        assertFalse(body.contains("EnabledCloudwatchLogsExports"));
    }

    @Test
    void modifyDBInstance_replacesTheStoredMonitoringMembers() {
        create().formParam("MonitoringInterval", "15").formParam("MonitoringRoleArn", ROLE)
                .when().post("/").then().statusCode(200);

        // Raising the interval without naming a role is valid, because the instance already holds
        // one. The pair is judged on what will be in effect, not on what the request carried.
        rds("ModifyDBInstance")
                .formParam("DBInstanceIdentifier", ID)
                .formParam("MonitoringInterval", "60")
                .formParam("MaxAllocatedStorage", "500")
                .when().post("/").then().statusCode(200);

        describe()
                .body(RESULT + "MonitoringInterval", equalTo("60"))
                .body(RESULT + "MaxAllocatedStorage", equalTo("500"));
    }

    @Test
    void createDBInstance_rejectsAMonitoringIntervalOutsideTheValidValues() {
        create().formParam("MonitoringInterval", "45").formParam("MonitoringRoleArn", ROLE)
                .when().post("/").then().statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(containsString("Valid values are 0, 1, 5, 10, 15, 30, 60"));
    }

    // MonitoringInterval and MonitoringRoleArn are documented as a pair, in both directions and on
    // both operations, so neither is valid alone.
    @Test
    void createDBInstance_withAnIntervalAndNoRole_isRejected() {
        create().formParam("MonitoringInterval", "30")
                .when().post("/").then().statusCode(400)
                .body(containsString("InvalidParameterCombination"))
                .body(containsString("You must supply a MonitoringRoleArn value"));
    }

    @Test
    void createDBInstance_withARoleAndAZeroInterval_isRejected() {
        create().formParam("MonitoringRoleArn", ROLE).formParam("MonitoringInterval", "0")
                .when().post("/").then().statusCode(400)
                .body(containsString("InvalidParameterCombination"))
                .body(containsString("You must set MonitoringInterval to a value other than 0"));
    }

    // ModifyDBInstance.MonitoringInterval says "To disable collection of Enhanced Monitoring
    // metrics, specify 0" and says nothing about clearing the role first. The pair rule is worded
    // with "must" only on the create message, so a modify must not be held to it.
    @Test
    void modifyDBInstance_turningMonitoringOffWhileARoleStandsIsAllowed() {
        create().formParam("MonitoringInterval", "30").formParam("MonitoringRoleArn", ROLE)
                .when().post("/").then().statusCode(200);

        rds("ModifyDBInstance")
                .formParam("DBInstanceIdentifier", ID)
                .formParam("MonitoringInterval", "0")
                .when().post("/").then().statusCode(200);

        describe().body(RESULT + "MonitoringInterval", equalTo("0"))
                .body(RESULT + "MonitoringRoleArn", equalTo(ROLE));
    }

    // ModifyDBInstance carries no EnableCloudwatchLogsExports at all. It sends
    // CloudwatchLogsExportConfiguration with EnableLogTypes and DisableLogTypes, applied to the
    // stored set as deltas. Reading the create-only key made a real modify a silent no-op.
    @Test
    void modifyDBInstance_appliesLogExportEnableAndDisableDeltas() {
        create()
                .formParam("MonitoringInterval", "0")
                .formParam("EnableCloudwatchLogsExports.member.1", "postgresql")
                .formParam("EnableCloudwatchLogsExports.member.2", "upgrade")
                .when().post("/").then().statusCode(200);

        rds("ModifyDBInstance")
                .formParam("DBInstanceIdentifier", ID)
                .formParam("CloudwatchLogsExportConfiguration.EnableLogTypes.member.1", "audit")
                .formParam("CloudwatchLogsExportConfiguration.DisableLogTypes.member.1", "upgrade")
                .when().post("/").then().statusCode(200);

        describe()
                .body(RESULT + "EnabledCloudwatchLogsExports.member[0]", equalTo("postgresql"))
                .body(RESULT + "EnabledCloudwatchLogsExports.member[1]", equalTo("audit"));

        String body = rds("DescribeDBInstances").formParam("DBInstanceIdentifier", ID)
                .when().post("/").then().extract().asString();
        assertFalse(body.contains("upgrade"), "a disabled log type is dropped from the set");
    }

    @Test
    void modifyDBInstance_withoutTheExportConfiguration_leavesTheSetAlone() {
        create()
                .formParam("EnableCloudwatchLogsExports.member.1", "postgresql")
                .when().post("/").then().statusCode(200);

        rds("ModifyDBInstance").formParam("DBInstanceIdentifier", ID)
                .formParam("MaxAllocatedStorage", "500")
                .when().post("/").then().statusCode(200);

        describe().body(RESULT + "EnabledCloudwatchLogsExports.member[0]", equalTo("postgresql"));
    }

    @Test
    void createDBInstance_rejectsAPerformanceInsightsRetentionPeriodThatIsNotAllowed() {
        create().formParam("PerformanceInsightsRetentionPeriod", "94")
                .when().post("/").then().statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(not(containsString("<DBInstance>")));
    }

    @Test
    void createDBInstance_rejectsAnUnknownEngineLifecycleSupportValue() {
        create().formParam("EngineLifecycleSupport", "open-source-rds-standard-support")
                .when().post("/").then().statusCode(400)
                .body(containsString("InvalidParameterValue"));
    }
}
