package io.floci.aws.services.ec2;

import io.floci.aws.testing.Ec2Requests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** AWS names the client token and the state transition reason of every instance, empty when it has none. */
@QuarkusTest
class Ec2DescribeInstancesEmptyFieldsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "726800000002";

    @Test
    void anInstanceWithoutAClientTokenOrAReasonNamesBothEmpty() {
        String id = Ec2Requests.ec2("RunInstances", ACCOUNT, REGION)
                .formParam("ImageId", "ami-0abcdef1234567890").formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1").formParam("MaxCount", "1")
                .when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("RunInstancesResponse.instancesSet.item[0].instanceId");
        try {
            XmlPath answer = Ec2Requests.ec2("DescribeInstances", ACCOUNT, REGION).formParam("InstanceId.1", id)
                    .when().post("/").then().statusCode(200).extract().xmlPath();
            for (String field : new String[]{"clientToken", "reason"}) {
                String path = "DescribeInstancesResponse.reservationSet.item[0].instancesSet.item[0]." + field;
                assertEquals(1, answer.getInt(path + ".size()"), field);
                assertEquals("", answer.getString(path), field);
            }
        } finally {
            Ec2Requests.ec2("TerminateInstances", ACCOUNT, REGION).formParam("InstanceId.1", id)
                    .when().post("/").then().statusCode(200);
        }
    }
}
