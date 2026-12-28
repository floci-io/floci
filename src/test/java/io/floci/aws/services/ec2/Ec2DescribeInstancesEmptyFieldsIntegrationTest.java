package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Requests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class Ec2DescribeInstancesEmptyFieldsIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;
    private static final String ACCOUNT = "726800000002";
    private static final String AMI = "ami-0abcdef1234567890";

    @Test
    void launchAndDescribeIncludeEmptyElementsWhenNoTokenOrReasonExists() {
        XmlPath launch = Ec2Requests.ec2("RunInstances", ACCOUNT, REGION.id())
                .formParam("ImageId", AMI).formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1").formParam("MaxCount", "1")
                .post("/").then().statusCode(200).extract().xmlPath();
        String launched = "RunInstancesResponse.instancesSet.item[0]";
        String id = launch.getString(launched + ".instanceId");
        try {
            assertEmptyFields(launch, launched);
            XmlPath describe = Ec2Requests.ec2("DescribeInstances", ACCOUNT, REGION.id()).formParam("InstanceId.1", id)
                    .post("/").then().statusCode(200).extract().xmlPath();
            assertEmptyFields(describe, "DescribeInstancesResponse.reservationSet.item[0].instancesSet.item[0]");
        } finally {
            Ec2Requests.ec2("TerminateInstances", ACCOUNT, REGION.id()).formParam("InstanceId.1", id)
                    .post("/").then().statusCode(200);
        }
    }

    @Test
    void sdkReadsTheSuppliedTokenOnLaunchAndDescribe() {
        String token = UUID.randomUUID().toString();
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION)) {
            Instance launched = client.runInstances(request -> request.imageId(AMI).instanceType("t3.micro")
                    .minCount(1).maxCount(1).clientToken(token)).instances().getFirst();
            String id = launched.instanceId();
            try {
                assertEquals(token, launched.clientToken());
                Instance described = client.describeInstances(request -> request.instanceIds(id))
                        .reservations().getFirst().instances().getFirst();
                assertEquals(token, described.clientToken());
            } finally {
                client.terminateInstances(request -> request.instanceIds(id));
            }
        }
    }

    private static void assertEmptyFields(XmlPath response, String instancePath) {
        for (String field : new String[]{"clientToken", "reason"}) {
            String path = instancePath + "." + field;
            assertEquals(1, response.getInt(path + ".size()"), path);
            assertEquals("", response.getString(path), path);
        }
    }
}
