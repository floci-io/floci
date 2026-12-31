package io.floci.aws.services.emr;

import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Managed scaling's evaluation over the wire: a waiting cluster with no load, in the {@code immediate} mode, shrinks to
 * its policy's minimum, task nodes first, and ListInstanceGroups says so.
 */
@QuarkusTest
class EmrManagedScalingIntegrationTest {

    @Inject
    EmrService emrService;

    @Inject
    Ec2InstanceTypeCatalog instanceTypes;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aWaitingClusterWithNoLoadShrinksToItsMinimumTaskNodesFirst() {
        String clusterId = emr("RunJobFlow", "{\"Name\":\"managed-scaling\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"ManagedScalingPolicy\":{\"ComputeLimits\":{\"UnitType\":\"Instances\","
                + "\"MinimumCapacityUnits\":2,\"MaximumCapacityUnits\":10}},"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":["
                + "{\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1},"
                + "{\"InstanceRole\":\"CORE\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":4},"
                + "{\"InstanceRole\":\"TASK\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":2}]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        try {
            new EmrManagedScaler(emrService, instanceTypes::defaultVcpus, true).evaluate();

            JsonPath groups = emr("ListInstanceGroups", "{\"ClusterId\":\"" + clusterId + "\"}")
                    .then().statusCode(200).extract().jsonPath();
            assertEquals(2, groups.getInt("InstanceGroups.find { it.InstanceGroupType == 'CORE' }"
                    + ".RequestedInstanceCount"));
            assertEquals(2, groups.getInt("InstanceGroups.find { it.InstanceGroupType == 'CORE' }"
                    + ".RunningInstanceCount"));
            assertEquals(0, groups.getInt("InstanceGroups.find { it.InstanceGroupType == 'TASK' }"
                    + ".RequestedInstanceCount"));
        } finally {
            terminateClusterAndAwaitCleanup(clusterId, emrService);
        }
    }
}
